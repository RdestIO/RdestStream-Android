package info.dvkr.screenstream.auth

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal interface SecretBox {
    fun seal(plain: ByteArray): ByteArray

    /** Null when [sealed] is not a record of this box's key; [KeyUnavailableException] when the key cannot be loaded or used now. */
    fun open(sealed: ByteArray): ByteArray?
}

/** The key could not be loaded or used, so whether a record is good is unknown. */
internal class KeyUnavailableException(cause: Throwable) : Exception("key unavailable: ${cause.javaClass.simpleName}", cause)

/** AES-GCM: the 12-byte IV the cipher drew for this record, then the ciphertext with its 128-bit tag. */
internal class AesGcmBox(private val key: () -> SecretKey) : SecretBox {

    override fun seal(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        check(iv != null && iv.size == IV_BYTES) { "GCM IV is not $IV_BYTES bytes" }
        return iv + cipher.doFinal(plain)
    }

    /** Only a record that is too short or fails authentication is not a record of this key; any other failure is the key's. */
    override fun open(sealed: ByteArray): ByteArray? {
        if (sealed.size < IV_BYTES + TAG_BITS / 8) return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES))
            cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
        } catch (cause: AEADBadTagException) {
            null
        } catch (cause: Exception) {
            throw KeyUnavailableException(cause)
        }
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}

/**
 * Seals with [box]. When a seal fails with a [GeneralSecurityException] or [ProviderException] (how the Android Keystore reports a key
 * it cannot load, create or use), [replaceKey] puts a new key in its place and the seal is tried once more; a second failure is thrown.
 * Records sealed with the old key no longer open. Opening never replaces the key.
 */
internal class KeyReplacingBox(private val box: SecretBox, private val replaceKey: () -> Unit) : SecretBox {

    @Synchronized
    override fun seal(plain: ByteArray): ByteArray = try {
        box.seal(plain)
    } catch (cause: Exception) {
        if (cause !is GeneralSecurityException && cause !is ProviderException) throw cause
        replaceKey()
        box.seal(plain)
    }

    override fun open(sealed: ByteArray): ByteArray? = box.open(sealed)
}

/** [AesGcmBox] with an AES-256 key under [alias] in the Android Keystore, loaded or created on first use and replaced by [KeyReplacingBox]. */
internal fun keystoreSecretBox(alias: String = "rdest_auth_session_v1"): SecretBox {
    val key = KeystoreKey(alias)
    return KeyReplacingBox(AesGcmBox(key::get), key::replace)
}

private const val ANDROID_KEYSTORE = "AndroidKeyStore"

private class KeystoreKey(private val alias: String) {

    private var key: SecretKey? = null

    @Synchronized
    fun get(): SecretKey = key ?: ((keyStore().getKey(alias, null) as? SecretKey) ?: generate()).also { key = it }

    @Synchronized
    fun replace() {
        key = null
        keyStore().deleteEntry(alias)
        key = generate()
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun generate(): SecretKey {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(spec)
            generateKey()
        }
    }
}
