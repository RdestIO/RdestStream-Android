package info.dvkr.screenstream

import info.dvkr.screenstream.auth.AuthRedirect
import info.dvkr.screenstream.auth.AuthRedirectUris
import org.w3c.dom.Element
import java.io.File
import java.net.URI
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ManifestContractTest {

    private val manifest: Element = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml").map(::File).firstOrNull { it.isFile }
        ?.let { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it).documentElement }
        ?: error("AndroidManifest.xml not found from ${File("").absolutePath}")

    private fun Element.elements(tag: String): List<Element> = getElementsByTagName(tag).let { list -> (0 until list.length).map { list.item(it) as Element } }
    private fun Element.names(tag: String): List<String> = elements(tag).map { it.getAttribute("android:name") }
    private fun activity(name: String): Element = manifest.elements("activity").single { it.getAttribute("android:name") == name }

    private fun Element.attributeMap(): Map<String, String> = (0 until attributes.length).associate { attributes.item(it).nodeName to attributes.item(it).nodeValue }
    private val redirectData: List<Map<String, String>>
        get() = activity("info.dvkr.screenstream.auth.AuthRedirectActivity").elements("intent-filter").single().elements("data").map { it.attributeMap() }

    // Without a host Android ignores the path attributes; the scheme-specific part (everything after "scheme:") needs only the scheme.
    @Test fun theBrowserReturnsToTheRedirectActivityOnTheAppsOwnSchemeAndTheTwoReturnPaths() {
        val activity = activity("info.dvkr.screenstream.auth.AuthRedirectActivity")
        assertEquals("true", activity.getAttribute("android:exported"))
        val filter = activity.elements("intent-filter").single()
        assertEquals(listOf("android.intent.action.VIEW"), filter.names("action"))
        assertEquals(setOf("android.intent.category.DEFAULT", "android.intent.category.BROWSABLE"), filter.names("category").toSet())
        assertEquals(
            listOf(mapOf("android:scheme" to "\${applicationId}"), mapOf("android:sspPrefix" to "/auth/callback/"), mapOf("android:sspPrefix" to "/auth/logout")),
            redirectData
        )
    }

    @Test fun theFilterAdmitsEveryReturnTheAppAcceptsAndNoOtherPath() {
        val uris = AuthRedirectUris("pl.rdest.screenstream.dev")
        val prefixes = redirectData.mapNotNull { it["android:sspPrefix"] }
        fun admitted(uri: String) = URI(uri).let { it.scheme == "pl.rdest.screenstream.dev" && prefixes.any { prefix -> it.schemeSpecificPart.startsWith(prefix) } }
        val callback = uris.login("https://stream.example.com")
        listOf("$callback?code=c%2Bd&state=s", "$callback?error=access_denied&state=s", "$callback?error=access_denied",
            "pl.rdest.screenstream.dev:/auth/logout", "pl.rdest.screenstream.dev:/auth/logout?state=s")
            .forEach { assertTrue(AuthRedirect.parse(it, uris) != AuthRedirect.NotOurs && admitted(it), it) }
        listOf("pl.rdest.screenstream.dev:/other?code=a&state=b", "pl.rdest.screenstream.dev:/", "pl.rdest.screenstream.dev:/auth",
            "pl.rdest.screenstream.dev:/auth?code=a&state=b", "pl.rdest.screenstream.dev:/auth/callback?code=a&state=b")
            .forEach { assertFalse(admitted(it), it) }
    }

    @Test fun theRedirectActivityLeavesNothingBehind() {
        val activity = activity("info.dvkr.screenstream.auth.AuthRedirectActivity")
        assertEquals("true", activity.getAttribute("android:excludeFromRecents"))
        assertEquals("true", activity.getAttribute("android:noHistory"))
        assertEquals("@android:style/Theme.Translucent.NoTitleBar", activity.getAttribute("android:theme"))
    }

    @Test fun theStreamPreviewIsAPrivateMediaPlaybackService() {
        val service = manifest.elements("service").single { it.getAttribute("android:name") == "info.dvkr.screenstream.viewer.StreamPreviewService" }
        assertEquals("mediaPlayback", service.getAttribute("android:foregroundServiceType"))
        assertEquals("false", service.getAttribute("android:exported"))
        assertTrue(service.elements("intent-filter").isEmpty())
        assertTrue("android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK" in manifest.names("uses-permission"))
    }

    @Test fun onlyTheRedirectActivityCanBeOpenedFromABrowser() {
        val browsable = manifest.elements("activity").filter { "android.intent.category.BROWSABLE" in it.names("category") }.map { it.getAttribute("android:name") }
        assertEquals(listOf("info.dvkr.screenstream.auth.AuthRedirectActivity"), browsable)
        assertTrue("android.intent.category.BROWSABLE" !in activity("info.dvkr.screenstream.SingleActivity").names("category"))
    }
}
