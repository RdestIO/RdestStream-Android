package info.dvkr.screenstream.ui.tabs.about

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The licences screen shows `assets/notices.json`, which scripts/third-party-notices.sh generates (CI fails when it is stale).
 * These tests pin what the screen relies on in that file, and that the screen reads nothing but the asset.
 */
class OpenSourceLicencesTest {

    private val root: File = listOf(File(".."), File(".")).firstOrNull { File(it, "settings.gradle.kts").isFile }
        ?: error("repository root not found from ${File("").absolutePath}")

    private val bundled: Notices by lazy { OpenSourceLicences.parse(File(root, "app/src/main/assets/${OpenSourceLicences.ASSET}").readText()) }

    private fun named(name: String, kind: String): NoticeComponent =
        assertNotNull(bundled.components.singleOrNull { it.name == name && it.kind == kind }, "$kind $name")

    private fun Notices.texts(component: NoticeComponent): List<String> = component.texts.map { text(it) }

    private val minimal = """
        {
          "releases": "https://example.org/releases/tag/v",
          "components": [
            {"name": "A", "kind": "app", "licence": "Apache-2.0", "texts": [{"title": "LICENSE", "id": "t1"}]},
            {"name": "g:b", "kind": "maven", "licence": "MIT", "texts": [{"title": "LICENSE.txt", "id": "t2"}]}
          ],
          "texts": {"t1": "Apache", "t2": "MIT"}
        }
    """.trimIndent()

    @Test fun parsesComponentsAndResolvesTheirTexts() {
        val notices = OpenSourceLicences.parse(minimal)
        assertEquals(listOf("A", "g:b"), notices.components.map { it.name })
        assertEquals(listOf("MIT"), notices.texts(notices.components[1]))
        assertEquals("https://example.org/releases/tag/v1.2.3", notices.releaseUrl("1.2.3"))
    }

    @Test fun refusesATextThatIsNotInTheFile() {
        assertFailsWith<IllegalArgumentException> { OpenSourceLicences.parse(minimal.replace("\"id\": \"t2\"", "\"id\": \"t3\"")) }
    }

    @Test fun refusesAnUnknownKindAndAComponentWithoutTexts() {
        assertFailsWith<IllegalArgumentException> { OpenSourceLicences.parse(minimal.replace("\"kind\": \"maven\"", "\"kind\": \"other\"")) }
        assertFailsWith<IllegalArgumentException> {
            OpenSourceLicences.parse(minimal.replace("[{\"title\": \"LICENSE.txt\", \"id\": \"t2\"}]", "[]"))
        }
    }

    @Test fun theSectionsComeInTheOrderOfTheScreen() {
        val notices = OpenSourceLicences.parse(minimal)
        assertEquals(listOf("app", "maven"), notices.sections().map { it.first })
        assertEquals(listOf("app", "source", "native", "maven"), OpenSourceLicences.KINDS)
    }

    @Test fun theAppShowsItsApacheLicenceAndNotice() {
        val app = named("RdestStream", "app")
        assertEquals("Apache-2.0", app.licence)
        val (licence, notice) = bundled.texts(app)
        assertEquals(File(root, "LICENSE").readText(), licence)
        assertEquals(File(root, "NOTICE").readText(), notice)
    }

    @Test fun theUpstreamMitNoticeIsShownUnchanged() {
        val upstream = named("ScreenStream", "source")
        assertEquals("MIT", upstream.licence)
        assertEquals(listOf(File(root, "licenses/screenstream/LICENSE").readText()), bundled.texts(upstream))
        assertTrue("Copyright (c) 2016 Dmytro Kryvoruchko" in bundled.texts(upstream).single())
    }

    @Test fun everyNativeLibraryOfTheApkIsListedWithItsTexts() {
        val natives = bundled.components.filter { it.kind == "native" }
        val listed = natives.flatMap { it.natives }.toSet()
        val required = setOf("libUVCCamera.so", "libjpeg-turbo212.so", "libusb1.0.so", "libuvc.so", "libyuv.so", "libjingle_peerconnection_so.so")
        assertTrue(listed.containsAll(required), "$listed")
        natives.forEach { assertTrue(it.texts.isNotEmpty() && it.artifact != null, it.name) }
        listOf("libwebrtc" to "WebRTC", "libuvc" to "libuvc", "UVCCamera" to "UVCCamera", "libjpeg-turbo" to "libjpeg-turbo", "hutool" to "cn.hutool:hutool-core")
            .forEach { (what, name) -> assertTrue(bundled.components.any { it.name == name }, what) }
        assertEquals(2, bundled.components.count { it.name == "libyuv" && it.kind == "native" })
    }

    @Test fun libusbNamesItsLgplTextAndWhereItsSourceIs() {
        val libusb = named("libusb", "native")
        assertEquals("LGPL-2.1-or-later", libusb.licence)
        assertTrue(bundled.texts(libusb).any { "GNU LESSER GENERAL PUBLIC LICENSE" in it && "Version 2.1, February 1999" in it })
        val source = assertNotNull(libusb.source)
        assertEquals("libuvccamera/src/main/jni/libusb", source.path)
        assertTrue(source.asset.endsWith("-source.tar.gz"))
        assertTrue(bundled.releases.startsWith("https://github.com/") && bundled.releases.endsWith("/releases/tag/v"), bundled.releases)
    }

    @Test fun mavenComponentsAreNamedWithoutVersions() {
        val maven = bundled.components.filter { it.kind == "maven" }
        assertTrue(maven.size > 100, "${maven.size}")
        maven.forEach { assertEquals(2, it.name.split(':').size, it.name) }
        assertTrue(maven.any { it.name == "com.android.tools:desugar_jdk_libs" })
    }

    @Test fun rootEncoderCodeKeepsItsNoticeInEveryFileTakenFromIt() {
        val rootEncoder = named("RootEncoder", "source")
        assertEquals("Apache-2.0", rootEncoder.licence)
        assertEquals("Copyright (C) 2024 pedroSG94", rootEncoder.copyright)
        val rtsp = "rtsp/src/main/java/info/dvkr/screenstream/rtsp/internal"
        val files = listOf(
            "EncoderUtils.kt", "audio/AudioCapture.kt", "audio/G711Codec.kt", "models.kt", "rtsp/RtcpReporter.kt",
            "rtsp/RtspUrl.kt", "rtsp/client/RtspClient.kt", "rtsp/client/RtspClientMessageHandler.kt", "rtsp/core/SdpBuilder.kt",
            "rtsp/packets/AacPacket.kt", "rtsp/packets/Av1Packet.kt", "rtsp/packets/BaseRtpPacket.kt", "rtsp/packets/G711Packet.kt",
            "rtsp/packets/H264Packet.kt", "rtsp/packets/H265Packet.kt", "rtsp/packets/OpusPacket.kt"
        ).map { "$rtsp/$it" }
        assertEquals(files, rootEncoder.files.sorted())
        files.forEach { path ->
            val header = File(root, path).readText().substringBefore("\npackage ")
            listOf(
                "of RootEncoder 2.5.9", "(https://github.com/pedroSG94/RootEncoder), changed for this app.", "Copyright (C) 2024 pedroSG94.",
                "Licensed under the Apache License, Version 2.0 (the \"License\");", "limitations under the License."
            ).forEach { assertTrue(it in header, "$path: $it") }
        }
        assertTrue("RootEncoder, Copyright (C) 2024 pedroSG94, Apache License 2.0" in File(root, "NOTICE").readText())
    }

    @Test fun theIconsAndTheFontAreCreditedToTheirAuthors() {
        val google = named("Material Symbols and Material Icons", "source")
        val pictogrammers = named("Material Design Icons (Pictogrammers)", "source")
        val mdi = listOf(
            "app/src/main/res/drawable/github.xml", "app/src/main/res/drawable/theme_light_dark.xml", "rtsp/src/main/res/drawable/protocol_24px.xml"
        )
        assertEquals(mdi, pictogrammers.files.sorted())
        assertTrue(bundled.texts(pictogrammers).any { it.startsWith("Pictogrammers Free License") })
        assertTrue(google.files.none { it in mdi || '*' in it }, "${google.files}")
        assertTrue("app/src/main/res/drawable/ic_notification_recording_24dp.xml" in google.files)
        val font = named("Roboto Mono", "source")
        assertEquals(listOf("common/src/main/res/font/roboto_mono_bold.ttf"), font.files)
        assertEquals("Copyright 2015 The Roboto Mono Project Authors", font.copyright)
        assertTrue(bundled.texts(font).any { "SIL OPEN FONT LICENSE Version 1.1" in it })
        val notice = File(root, "NOTICE").readText()
        listOf("Material Design Icons by Pictogrammers", "Roboto Mono, Copyright 2015 The Roboto Mono Project Authors").forEach { assertTrue(it in notice, it) }
    }

    @Test fun everyComponentHasItsOwnListKey() {
        val keys = bundled.components.map { "${it.kind}:${it.name}:${it.artifact}" }
        assertEquals(emptyList(), keys.groupingBy { it }.eachCount().filterValues { it > 1 }.keys.toList())
    }

    @Test fun theListKeepsItsPlaceAndAnnouncesHeadingsAndButtons() {
        val about = File(root, "app/src/main/java/info/dvkr/screenstream/ui/tabs/about")
        val dialog = File(about, "OpenSourceLicencesDialog.kt").readText()
        listOf(
            "rememberSaveable(saver = LazyListState.Saver)", "ComponentList(notices = loaded, listState = listState", "state = listState",
            "semantics { heading() }", "role = Role.Button", "onClickLabel = "
        ).forEach { assertTrue(it in dialog, it) }
        assertEquals(2, Regex("""semantics \{ heading\(\) \}""").findAll(dialog).count())
        val tab = File(about, "AboutTabContent.kt").readText()
        assertTrue("Text(text = stringResource(id = R.string.app_licences_title))" in tab)
    }

    @Test fun theAboutTabOpensTheLicencesFromTheAssetOnly() {
        val about = File(root, "app/src/main/java/info/dvkr/screenstream/ui/tabs/about")
        val tab = File(about, "AboutTabContent.kt").readText()
        assertFalse("intentionally not surfaced" in tab)
        assertTrue("OpenSourceLicencesDialog(onDismiss = " in tab)
        assertTrue("R.string.app_licences_title" in tab)
        val screen = File(about, "OpenSourceLicencesDialog.kt").readText() + File(about, "OpenSourceLicences.kt").readText()
        assertTrue("assets.open(OpenSourceLicences.ASSET)" in screen)
        listOf("io.ktor", "java.net", "okhttp", "openStringUrl", "HttpClient").forEach { assertFalse(it in screen, it) }
    }
}
