package info.dvkr.screenstream.network

import info.dvkr.screenstream.auth.OidcClient
import info.dvkr.screenstream.auth.OidcError
import info.dvkr.screenstream.common.net.ChainValidator
import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.identity.AppHeaders
import info.dvkr.screenstream.identity.AppIdentity
import info.dvkr.screenstream.identity.RecordedRequest
import info.dvkr.screenstream.identity.TestCertificates
import info.dvkr.screenstream.identity.TestHttpServer
import info.dvkr.screenstream.identity.TestResponse
import info.dvkr.screenstream.pairing.PairingApi
import info.dvkr.screenstream.pairing.PairingApiError
import info.dvkr.screenstream.update.AppUpdateApi
import info.dvkr.screenstream.update.AppUpdateError
import info.dvkr.screenstream.upload.TestLogger
import info.dvkr.screenstream.upload.UploadApi
import info.dvkr.screenstream.viewer.Playback
import info.dvkr.screenstream.viewer.ViewerApi
import info.dvkr.screenstream.viewer.ViewerApiError
import info.dvkr.screenstream.viewer.WhepHttpSignaling
import info.dvkr.screenstream.whep.WhepSignalingException
import io.ktor.client.request.get
import kotlinx.coroutines.runBlocking
import java.io.File
import java.security.cert.CertificateException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Every HTTPS client of the app accepts a server only with a certificate that names the host of the URL: a DNS host needs a matching
 * dNSName, an IP host a matching iPAddress. The client trusts the server's certificate as an anchor in every case, so only the names in
 * it decide. Over https the clients run with the release policy.
 */
class ServerTlsNamesTest {

    private val headers = AppHeaders(AppIdentity("1.15.0", 48, 30, "11", "Test", "Phone").headers(), pairedServer = { null }) { "id" }
    private val release = ServerUrlPolicy()
    private val servers = mutableListOf<TestHttpServer>()

    @BeforeTest fun setUp() = TestLogger.ensureInitialized()

    @AfterTest fun tearDown() = servers.forEach { it.close() }

    private class Started(val server: TestHttpServer, val trust: ChainValidator)

    private fun start(san: String?, cn: String = "tls-test", respond: (RecordedRequest) -> TestResponse = { TestResponse() }): Started {
        val store = TestCertificates.keyStore(san, cn)
        return Started(TestHttpServer(store, respond = respond).also(servers::add), TestCertificates.trusting(store))
    }

    /** The failure is the name check's own [CertificateException], not a refusal for another reason. */
    private fun assertRefusedForTheName(failure: Throwable) {
        val causes = generateSequence(failure) { it.cause }.toList()
        assertTrue(causes.any { it is CertificateException && it.message.orEmpty().startsWith("certificate not issued for") }, "refused another way: $causes")
    }

    // -- the factory

    private fun get(started: Started, host: String) = runBlocking {
        ServerHttpClients(release, started.trust).use { clients ->
            val url = "${started.server.httpsUrl(host)}/x"
            clients.forUrl(url).get(url).status.value
        }
    }

    @Test fun aCertificateForTheDnsHostIsAccepted() {
        val started = start("dns:localhost")
        assertEquals(200, get(started, "localhost"))
        assertEquals("/x", started.server.requests.single().target)
    }

    @Test fun aCertificateForTheIpv4HostIsAccepted() {
        assertEquals(200, get(start("ip:127.0.0.1"), "127.0.0.1"))
    }

    @Test fun aCertificateForAnotherDnsNameIsRefused() = assertRefusedForTheName(assertFails { get(start("dns:other.example.com"), "localhost") })

    @Test fun anIpOnlyCertificateDoesNotProveADnsHost() = assertRefusedForTheName(assertFails { get(start("ip:127.0.0.1"), "localhost") })

    @Test fun aDnsOnlyCertificateDoesNotProveAnIpv4Host() = assertRefusedForTheName(assertFails { get(start("dns:localhost"), "127.0.0.1") })

    @Test fun aCommonNameAloneProvesNothing() = assertRefusedForTheName(assertFails { get(start(null, cn = "localhost"), "localhost") })

    // The redirect is sent through the client of the first host, whose trust manager checks the second host's certificate.
    @Test fun aRedirectToAnotherHostIsRefused() = runBlocking {
        val targetStore = TestCertificates.keyStore("ip:127.0.0.1")
        val target = TestHttpServer(targetStore).also(servers::add)
        val firstStore = TestCertificates.keyStore("dns:localhost")
        val first = TestHttpServer(firstStore) { TestResponse(302, ByteArray(0), headers = listOf("Location" to "${target.httpsUrl("127.0.0.1")}/x")) }
            .also(servers::add)
        ServerHttpClients(release, TestCertificates.trusting(firstStore, targetStore)).use { clients ->
            val url = "${first.httpsUrl("localhost")}/x"
            assertRefusedForTheName(assertFails { clients.forUrl(url).get(url) })
        }
        assertEquals(1, first.requests.size)
        assertTrue(target.requests.isEmpty())
    }

    private fun assumeIpv6LoopbackConnects() {
        val connects = try {
            java.net.ServerSocket(0, 1, ipv6Loopback).use { server ->
                java.net.Socket().use { it.connect(java.net.InetSocketAddress(ipv6Loopback, server.localPort), 2_000) }
            }
            true
        } catch (cause: java.io.IOException) {
            false
        }
        org.junit.Assume.assumeTrue("IPv6 loopback accepts no connection here", connects)
    }

    private val ipv6Loopback = java.net.InetAddress.getByName("::1")

    private fun getIpv6(san: String): Int = runBlocking {
        val store = TestCertificates.keyStore(san)
        val server = TestHttpServer(store, bind = ipv6Loopback).also(servers::add)
        ServerHttpClients(release, TestCertificates.trusting(store)).use { clients ->
            val url = "${server.httpsUrl("[::1]")}/x"
            clients.forUrl(url).get(url).status.value
        }
    }

    // Skipped where ::1 refuses connections (BuildKit's docker-container builder), as in the RTSP socket test.
    @Test fun aCertificateForTheIpv6HostIsAccepted() {
        assumeIpv6LoopbackConnects()
        assertEquals(200, getIpv6("ip:::1"))
    }

    @Test fun aDnsOnlyCertificateDoesNotProveAnIpv6Host() {
        assumeIpv6LoopbackConnects()
        assertRefusedForTheName(assertFails { getIpv6("dns:localhost") })
    }

    @Test fun aClientServesOneHost() {
        ServerHttpClients(release).use { clients ->
            val one = clients.forUrl("https://stream.example.com/api/v1/config")
            assertTrue(one === clients.forUrl("https://STREAM.example.com.:8443/other"))
            assertFalse(one === clients.forUrl("https://rtc.example.com/s/whep"))
            assertFailsWith<info.dvkr.screenstream.common.net.ServerUrlRefusedException> { clients.forUrl("https://under_score.example.com/") }
        }
    }

    // -- the pairing client

    private fun pairing(started: Started) = PairingApi(headers, release, started.trust)

    @Test fun thePairingClientRefusesAnIpOnlyCertificateForADnsHost() = runBlocking {
        val started = start("ip:127.0.0.1")
        assertRefusedForTheName(assertFailsWith<PairingApiError.Network> { pairing(started).pair(started.server.httpsUrl("localhost"), "123456", "Phone") })
        assertTrue(started.server.requests.isEmpty())
    }

    @Test fun thePairingClientRefusesADnsOnlyCertificateForAnIpHost() = runBlocking {
        val started = start("dns:localhost")
        assertRefusedForTheName(assertFailsWith<PairingApiError.Network> { pairing(started).pair(started.server.httpsUrl("127.0.0.1"), "123456", "Phone") })
        assertTrue(started.server.requests.isEmpty())
    }

    @Test fun thePairingClientAcceptsTheCertificateOfItsHost() = runBlocking {
        val notFound = TestResponse(404, """{"error":"pin_not_found"}""".encodeToByteArray())
        val dns = start("dns:localhost") { notFound }
        assertFailsWith<PairingApiError.PinNotFound> { pairing(dns).pair(dns.server.httpsUrl("localhost"), "123456", "Phone") }
        assertEquals("/api/v1/devices/pair", dns.server.requests.single().target)
        val ip = start("ip:127.0.0.1") { notFound }
        assertFailsWith<PairingApiError.PinNotFound> { pairing(ip).pair(ip.server.httpsUrl("127.0.0.1"), "123456", "Phone") }
        Unit
    }

    // -- the update client, metadata and download

    private fun update(started: Started) = AppUpdateApi(headers, release, started.trust)

    private val noUpdate: (RecordedRequest) -> TestResponse = { TestResponse(body = """{"available":false}""".encodeToByteArray()) }

    @Test fun theUpdateClientRefusesAnIpOnlyCertificateForADnsHost() = runBlocking {
        val started = start("ip:127.0.0.1", respond = noUpdate)
        assertRefusedForTheName(assertFailsWith<AppUpdateError.Network> { update(started).getAppUpdate(started.server.httpsUrl("localhost")) })
    }

    @Test fun theUpdateClientRefusesADnsOnlyCertificateForAnIpHost() = runBlocking {
        val started = start("dns:localhost", respond = noUpdate)
        assertRefusedForTheName(assertFailsWith<AppUpdateError.Network> { update(started).getAppUpdate(started.server.httpsUrl("127.0.0.1")) })
    }

    @Test fun theUpdateClientAcceptsTheCertificateOfItsHost() = runBlocking {
        val dns = start("dns:localhost", respond = noUpdate)
        assertFalse(update(dns).getAppUpdate(dns.server.httpsUrl("localhost")).available)
        val ip = start("ip:127.0.0.1", respond = noUpdate)
        assertFalse(update(ip).getAppUpdate(ip.server.httpsUrl("127.0.0.1")).available)
    }

    @Test fun theUpdateDownloadRefusesAnIpOnlyCertificateForADnsHost() = runBlocking {
        val started = start("ip:127.0.0.1") { TestResponse(body = "abc".encodeToByteArray(), contentType = "application/octet-stream") }
        val apk = File.createTempFile("update", ".apk").apply { deleteOnExit() }
        assertRefusedForTheName(assertFails { update(started).downloadApk(started.server.httpsUrl("localhost"), apk, 3L) {} })
    }

    // -- the OIDC client

    private fun discovery(issuer: () -> String): (RecordedRequest) -> TestResponse = {
        val origin = issuer()
        TestResponse(body = """{"issuer":"$origin","authorization_endpoint":"$origin/authorize","token_endpoint":"$origin/token"}""".encodeToByteArray())
    }

    @Test fun theOidcClientRefusesAnIpOnlyCertificateForADnsHost() = runBlocking {
        lateinit var issuer: String
        val started = start("ip:127.0.0.1", respond = discovery { issuer })
        issuer = started.server.httpsUrl("localhost")
        assertRefusedForTheName(assertFailsWith<OidcError.Unavailable> { OidcClient(release, started.trust).discover(issuer) })
    }

    @Test fun theOidcClientRefusesADnsOnlyCertificateForAnIpHost() = runBlocking {
        lateinit var issuer: String
        val started = start("dns:localhost", respond = discovery { issuer })
        issuer = started.server.httpsUrl("127.0.0.1")
        assertRefusedForTheName(assertFailsWith<OidcError.Unavailable> { OidcClient(release, started.trust).discover(issuer) })
    }

    @Test fun theOidcClientAcceptsTheCertificateOfItsHost() = runBlocking {
        lateinit var issuer: String
        val started = start("dns:localhost", respond = discovery { issuer })
        issuer = started.server.httpsUrl("localhost")
        assertEquals("$issuer/token", OidcClient(release, started.trust).discover(issuer).tokenEndpoint)
    }

    // -- the viewer, upload and WHEP clients

    @Test fun theViewerClientChecksTheNames() = runBlocking {
        val wrong = start("ip:127.0.0.1")
        assertRefusedForTheName(assertFailsWith<ViewerApiError.Network> { ViewerApi(headers, release, wrong.trust).config(wrong.server.httpsUrl("localhost")) })
        val right = start("dns:localhost")
        assertEquals("", ViewerApi(headers, release, right.trust).config(right.server.httpsUrl("localhost")).issuer)
    }

    @Test fun theUploadClientChecksTheNames() = runBlocking {
        val status = TestResponse(body = """{"id":"u1","status":"uploading","received_bytes":0,"size_bytes":1}""".encodeToByteArray())
        val wrong = start("ip:127.0.0.1") { status }
        assertRefusedForTheName(assertFails { UploadApi(headers, release, wrong.trust).service(wrong.server.httpsUrl("localhost"), "t").status("u1") })
        val right = start("dns:localhost") { status }
        assertEquals("u1", UploadApi(headers, release, right.trust).service(right.server.httpsUrl("localhost"), "t").status("u1").id)
    }

    @Test fun theWhepClientsCheckTheNames() = runBlocking {
        val answer = TestResponse(201, "v=0 answer".encodeToByteArray(), "application/sdp", listOf("Location" to "/s-1/whep/session"))
        val wrong = start("ip:127.0.0.1") { answer }
        val wrongUrl = "${wrong.server.httpsUrl("localhost")}/s-1/whep"
        WhepHttpSignaling.newClients(serverUrlPolicy = release, chainValidator = wrong.trust).use { clients ->
            // The signaling keeps only the failure's class; with the chain trusted, a CertificateException comes from the name check.
            val failure = assertFailsWith<WhepSignalingException> {
                WhepHttpSignaling(Playback(wrongUrl, "web", "p", "2026-12-22T12:00:00Z"), clients.forUrl(wrongUrl)).exchange("v=0")
            }
            assertEquals("network: CertificateException", failure.message)
            assertTrue(wrong.server.requests.isEmpty())
        }
        val right = start("dns:localhost") { answer }
        val rightUrl = "${right.server.httpsUrl("localhost")}/s-1/whep"
        WhepHttpSignaling.newClients(serverUrlPolicy = release, chainValidator = right.trust).use { clients ->
            assertEquals("v=0 answer", WhepHttpSignaling(Playback(rightUrl, "web", "p", "2026-12-22T12:00:00Z"), clients.forUrl(rightUrl)).exchange("v=0"))
        }
    }
}
