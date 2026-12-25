package info.dvkr.screenstream.notification

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The large icon of the streaming notifications is this app's logo, not upstream ScreenStream's. */
class NotificationLargeIconContractTest {

    private val app: File = listOf(File("."), File("app")).firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }
        ?: error("app module not found from ${File("").absolutePath}")

    @Test fun theLargeIconIsTheRdestLogo() {
        val helper = File(app, "src/main/java/info/dvkr/screenstream/notification/NotificationHelperImpl.kt").readText()
        assertTrue("AppCompatResources.getDrawable(context, R.drawable.rdest_logo)" in helper)
        assertFalse("R.drawable.logo)" in helper)
        assertFalse(File(app, "src/main/res/drawable-nodpi/logo.webp").exists())
    }
}
