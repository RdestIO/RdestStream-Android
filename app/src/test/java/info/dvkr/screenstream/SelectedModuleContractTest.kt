package info.dvkr.screenstream

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** SingleActivity starts the modules and needs an Android runtime no JVM test has. Pinned in its source text. */
class SelectedModuleContractTest {

    private val path = "java/info/dvkr/screenstream/SingleActivity.kt"

    private val activity = listOf("src/main/$path", "app/src/main/$path").map(::File).firstOrNull { it.exists() }?.readText()
        ?: error("$path not found from ${File("").absolutePath}")

    @Test
    fun everyStoredIdComparisonUsesTheSelectedModule() {
        assertFalse("appSettings.data.value.streamingModule" in activity)
        assertEquals(4, activity.split("streamingModulesManager.selectedModuleId()").size - 1)
    }
}
