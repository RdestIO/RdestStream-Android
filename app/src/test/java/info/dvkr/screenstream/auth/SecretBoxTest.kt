package info.dvkr.screenstream.auth

import java.security.InvalidKeyException
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.IllegalBlockSizeException
import javax.crypto.KeyGenerator
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame

class SecretBoxTest {

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val otherKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val box = AesGcmBox { key }
    private val plain = """{"session":{"accessToken":"ACCESS-1"}}""".encodeToByteArray()

    @Test fun aSealedRecordOpens() = assertContentEquals(plain, box.open(box.seal(plain)))

    @Test fun twoSealsOfOneRecordDiffer() = assertFalse(box.seal(plain).contentEquals(box.seal(plain)))

    @Test fun aTamperedRecordDoesNotOpen() { val s = box.seal(plain); s[s.size - 1] = (s.last() + 1).toByte(); assertNull(box.open(s)) }

    @Test fun anotherKeyOrATruncatedRecordDoesNotOpen() { assertNull(AesGcmBox { otherKey }.open(box.seal(plain))); assertNull(box.open(ByteArray(5))) }

    @Test fun aRecordIsAFreshTwelveByteIvTheCiphertextAndA16ByteTag() {
        val (a, b) = box.seal(plain) to box.seal(plain)
        assertEquals(12 + plain.size + 16, a.size); assertFalse(a.copyOf(12).contentEquals(b.copyOf(12)))
        assertFalse(a.decodeToString().contains("ACCESS-1"))
    }

    @Test fun aChangeInTheIvOrTheCiphertextStopsTheRecordOpening() {
        val s = box.seal(plain)
        listOf(0, 11, 12, s.size / 2, s.size - 17).forEach { i -> val t = s.copyOf(); t[i] = (t[i] + 1).toByte(); assertNull(box.open(t), "$i") }
    }

    @Test fun aKeyThatCannotBeLoadedOrUsedIsUnavailableNotABadRecord() {
        assertFailsWith<KeyUnavailableException> { AesGcmBox { throw KeyStoreException("key lost") }.open(box.seal(plain)) }
        val notAnAesKey = KeyGenerator.getInstance("HmacSHA256").generateKey()
        assertFailsWith<KeyUnavailableException> { AesGcmBox { notAnAesKey }.open(box.seal(plain)) }
    }

    /** Seals by reversing; each seal first throws the next of [failures], if any is left. */
    private class FakeBox(vararg failures: Exception) : SecretBox {
        private val failures = failures.toMutableList()
        var seals = 0
        var opens = 0
        override fun seal(plain: ByteArray): ByteArray { seals++; failures.removeFirstOrNull()?.let { throw it }; return plain.reversedArray() }
        override fun open(sealed: ByteArray): ByteArray? { opens++; return null }
    }

    @Test fun aKeyThatCannotBeUsedIsReplacedOnceAndTheSealSucceeds() =
        listOf(UnrecoverableKeyException("x"), KeyStoreException("x"), InvalidKeyException("x"), IllegalBlockSizeException("x"), ProviderException("x")).forEach { failure ->
            val fake = FakeBox(failure); var replaced = 0
            assertContentEquals(plain.reversedArray(), KeyReplacingBox(fake) { replaced++ }.seal(plain), "$failure")
            assertEquals(1, replaced, "$failure"); assertEquals(2, fake.seals, "$failure")
        }

    @Test fun aSecondFailureSurfacesWithoutAnotherReplacement() {
        val second = KeyStoreException("second")
        val fake = FakeBox(UnrecoverableKeyException("first"), second, KeyStoreException("third")); var replaced = 0
        assertSame(second, assertFailsWith<KeyStoreException> { KeyReplacingBox(fake) { replaced++ }.seal(plain) })
        assertEquals(1, replaced); assertEquals(2, fake.seals)
    }

    @Test fun aReplacementThatFailsSurfaces() {
        val fake = FakeBox(UnrecoverableKeyException("first"))
        assertFailsWith<KeyStoreException> { KeyReplacingBox(fake) { throw KeyStoreException("no keystore") }.seal(plain) }
        assertEquals(1, fake.seals)
    }

    @Test fun aFailureThatIsNotAboutTheKeyKeepsTheKey() {
        val fake = FakeBox(IllegalStateException("GCM IV is not 12 bytes")); var replaced = 0
        assertFailsWith<IllegalStateException> { KeyReplacingBox(fake) { replaced++ }.seal(plain) }
        assertEquals(0, replaced); assertEquals(1, fake.seals)
    }

    @Test fun openingNeverReplacesTheKey() {
        val fake = FakeBox(); var replaced = 0
        assertNull(KeyReplacingBox(fake) { replaced++ }.open(box.seal(plain)))
        assertEquals(0, replaced); assertEquals(1, fake.opens)
    }
}
