package info.dvkr.screenstream.identity

import info.dvkr.screenstream.common.net.ChainValidator
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.test.assertTrue

/** Self-signed RSA certificates made by the JDK's keytool for each run; no key material is kept in the tree. */
internal object TestCertificates {

    const val PASSWORD = "test-only"

    private val dir: File by lazy { Files.createTempDirectory("tls-test").toFile().apply { deleteOnExit() } }

    /** A key store with the key entry `server`: subject [cn] and, unless [san] is null, these subject alternative names (keytool syntax). */
    @Synchronized
    fun keyStore(san: String?, cn: String = "tls-test"): KeyStore {
        val file = File(dir, "${dir.list().orEmpty().size}.p12").apply { deleteOnExit() }
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val command = mutableListOf(
            keytool, "-genkeypair", "-alias", "server", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2", "-dname", "CN=$cn",
            "-storetype", "PKCS12", "-keystore", file.path, "-storepass", PASSWORD, "-keypass", PASSWORD
        )
        if (san != null) command += listOf("-ext", "SAN=$san")
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0, "keytool: $output")
        return KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, PASSWORD.toCharArray()) } }
    }

    /** Trusts the certificates of [stores] as anchors (PKIX ignores a key entry), for any host: only the names in them decide. */
    fun trusting(vararg stores: KeyStore): ChainValidator {
        val anchors = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            stores.forEachIndexed { index, store -> setCertificateEntry("server$index", store.getCertificate("server")) }
        }
        val trustManager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(anchors) }
            .trustManagers.filterIsInstance<X509TrustManager>().first()
        return ChainValidator.of(trustManager)
    }
}
