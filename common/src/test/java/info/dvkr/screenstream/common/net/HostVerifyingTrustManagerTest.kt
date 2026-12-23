package info.dvkr.screenstream.common.net

import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HostVerifyingTrustManagerTest {

    private val dir: File = Files.createTempDirectory("rtsps-names").toFile()

    @AfterTest fun tearDown() { dir.deleteRecursively() }

    private fun certificate(san: String): X509Certificate {
        val file = File(dir, "${dir.list().orEmpty().size}.p12")
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val process = ProcessBuilder(
            keytool, "-genkeypair", "-alias", "server", "-keyalg", "EC", "-validity", "2", "-dname", "CN=names-test", "-ext", "SAN=$san",
            "-storetype", "PKCS12", "-keystore", file.path, "-storepass", PASSWORD, "-keypass", PASSWORD
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0, "keytool: $output")
        val store = KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, PASSWORD.toCharArray()) } }
        return store.getCertificate("server") as X509Certificate
    }

    private fun dns(host: String) = ServerIdentity.of(host) as ServerIdentity.Dns
    private fun ip(host: String) = ServerIdentity.of(host) as ServerIdentity.Ip

    private fun dnsNames(vararg names: String): List<List<Any>> = names.map { listOf(2, it) }

    // -- host parsing

    @Test fun aDnsHostIsLowerCasedWithoutTheTrailingDot() {
        assertEquals("rtc.example.com", dns("RTC.Example.COM.").name)
    }

    @Test fun ipLiteralsAreAddressesWithOrWithoutBrackets() {
        assertEquals(InetAddress.getByName("127.0.0.1"), ip("127.0.0.1").address)
        assertEquals(InetAddress.getByName("::1"), ip("[::1]").address)
        assertEquals(InetAddress.getByName("::1"), ip("::1").address)
        assertEquals(InetAddress.getByName("2001:db8::1"), ip("[2001:DB8:0:0:0:0:0:1]").address)
    }

    @Test fun anIpv4MappedIpv6LiteralIsTheIpv4Address() {
        assertEquals(InetAddress.getByName("192.0.2.7"), ip("[::ffff:192.0.2.7]").address)
    }

    @Test fun hostsThatAreNeitherANameNorAnAddressAreRefused() {
        listOf("", " ", "[::1", "[example.com]", "fe80::1%wlan0", "[fe80::1%25wlan0]", "300.1.1.1", "1.2.3", "a..b", "*.example.com", "a b")
            .forEach { assertNull(ServerIdentity.of(it), it) }
    }

    // m-a: a host whose last label is a number (decimal, or 0x and hex) is an IPv4 address only as four decimal octets without leading
    // zeros, also as the tail of an IPv6 literal; any other form, which resolvers read in different ways, is refused. One trailing dot is
    // removed from a name, not more.
    @Test fun anIpv4AddressIsOnlyFourDecimalOctetsWithoutLeadingZeros() {
        listOf(
            "010.0.0.1", "0177.0.0.1", "127.000.0.1", "00.0.0.0", "127.1", "127.0.1", "2130706433", "0x7f000001", "0X7F000001", "0x7f.0.0.1",
            "0x7f.0.0.0x1", "127.0.0.0x1", "a.0x1f", "a.0x", "example.0", "127.0.0.1.", "example.com..", "::ffff:010.0.0.1", "[::ffff:0177.0.0.1]",
            "[::ffff:10.0.0.01]"
        ).forEach { assertNull(ServerIdentity.of(it), it) }
        assertEquals(InetAddress.getByName("10.0.0.1"), ip("[::ffff:10.0.0.1]").address)
        assertEquals(InetAddress.getByName("10.0.0.1"), ip("10.0.0.1").address)
        assertEquals(InetAddress.getByName("0.0.0.0"), ip("0.0.0.0").address)
        assertEquals(InetAddress.getByName("255.255.255.255"), ip("255.255.255.255").address)
        assertEquals("0x7f.example", dns("0x7f.example").name)
        assertEquals("a.1x", dns("a.1x").name)
        assertEquals("example.com", dns("example.com.").name)
    }

    // -- dNSName matching

    @Test fun aDnsNameMatchesOnlyTheSameHostIgnoringCaseAndTrailingDot() {
        assertTrue(ServerNames.dnsNameMatches("rtc.example.com", "rtc.example.com"))
        assertTrue(ServerNames.dnsNameMatches("RTC.example.com.", "rtc.example.com"))
        assertFalse(ServerNames.dnsNameMatches("example.com", "rtc.example.com"))
        assertFalse(ServerNames.dnsNameMatches("rtc.example.com", "rtc.example.com.evil.test"))
    }

    @Test fun aWildcardStandsForExactlyTheLeftMostLabel() {
        assertTrue(ServerNames.dnsNameMatches("*.example.com", "rtc.example.com"))
        assertFalse(ServerNames.dnsNameMatches("*.example.com", "example.com"))
        assertFalse(ServerNames.dnsNameMatches("*.example.com", "a.rtc.example.com"))
        assertFalse(ServerNames.dnsNameMatches("*.example.com", ".example.com"))
    }

    @Test fun partialAndInnerWildcardsAndWildcardsOverAPublicSuffixNeverMatch() {
        assertFalse(ServerNames.dnsNameMatches("r*.example.com", "rtc.example.com"))
        assertFalse(ServerNames.dnsNameMatches("*tc.example.com", "rtc.example.com"))
        assertFalse(ServerNames.dnsNameMatches("rtc.*.com", "rtc.example.com"))
        assertFalse(ServerNames.dnsNameMatches("*.*.com", "rtc.example.com"))
        assertFalse(ServerNames.dnsNameMatches("*.com", "example.com"))
        assertFalse(ServerNames.dnsNameMatches("*", "localhost"))
    }

    @Test fun onlyNamesOfTheHostsTypeCount() {
        assertTrue(ServerNames.matches(dns("rtc.example.com"), dnsNames("other.example.com", "rtc.example.com")))
        assertFalse(ServerNames.matches(dns("rtc.example.com"), listOf(listOf(7, "203.0.113.5"))))
        assertFalse(ServerNames.matches(ip("203.0.113.5"), dnsNames("203.0.113.5", "*.0.113.5")))
        assertTrue(ServerNames.matches(ip("203.0.113.5"), listOf(listOf(2, "203.0.113.5"), listOf(7, "203.0.113.5"))))
        assertTrue(ServerNames.matches(ip("[2001:db8::1]"), listOf(listOf(7, "2001:db8:0:0:0:0:0:1"))))
        assertFalse(ServerNames.matches(ip("[2001:db8::1]"), listOf(listOf(7, "2001:db8:0:0:0:0:0:2"))))
        assertFalse(ServerNames.matches(dns("rtc.example.com"), null))
        assertFalse(ServerNames.matches(dns("rtc.example.com"), emptyList()))
    }

    // -- the trust manager, with real certificates

    private fun validator(check: (host: String) -> Unit = {}) = object : ChainValidator {
        override fun validate(chain: Array<X509Certificate>, authType: String, host: String) = check(host)
        override fun acceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private fun trustManager(host: String, validator: ChainValidator = validator()) = HostVerifyingTrustManager(ServerIdentity.of(host)!!, validator)

    @Test fun aWildcardCertificateCoversOneLabelBelowItsDomain() {
        val wildcard = certificate("dns:*.example.com")
        trustManager("rtc.example.com").checkServerTrusted(arrayOf(wildcard), "RSA")
        assertFailsWith<CertificateException> { trustManager("example.com").checkServerTrusted(arrayOf(wildcard), "RSA") }
        assertFailsWith<CertificateException> { trustManager("a.rtc.example.com").checkServerTrusted(arrayOf(wildcard), "RSA") }
    }

    @Test fun aWildcardCertificateOverATopLevelDomainCoversNothing() {
        assertFailsWith<CertificateException> { trustManager("example.com").checkServerTrusted(arrayOf(certificate("dns:*.com")), "RSA") }
    }

    @Test fun theChainIsValidatedFirstForTheHostWithoutBrackets() {
        val seen = mutableListOf<String>()
        val refusing = validator { host -> seen += host; throw CertificateException("untrusted") }
        val leaf = certificate("ip:::1")
        val failure = assertFailsWith<CertificateException> { trustManager("[::1]", refusing).checkServerTrusted(arrayOf(leaf), "RSA") }
        assertEquals("untrusted", failure.message)
        assertEquals(1, seen.size)
        assertEquals(InetAddress.getByName("::1"), InetAddress.getByName(seen.single()))
        assertFalse(seen.single().startsWith("["))
    }

    @Test fun anEmptyChainAndClientCertificatesAreRefused() {
        assertFailsWith<CertificateException> { trustManager("rtc.example.com").checkServerTrusted(emptyArray(), "RSA") }
        assertFailsWith<CertificateException> { trustManager("rtc.example.com").checkServerTrusted(null, "RSA") }
        assertFailsWith<CertificateException> { trustManager("rtc.example.com").checkClientTrusted(arrayOf(certificate("dns:rtc.example.com")), "RSA") }
    }

    private companion object {
        const val PASSWORD = "test-only"
    }
}
