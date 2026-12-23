package info.dvkr.screenstream.common.module

import info.dvkr.screenstream.common.CommonKoinModule
import org.koin.dsl.koinApplication
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// StreamSessionLocks itself wraps PowerManager/WifiManager and is therefore not JVM-testable
// (the plan verifies its runtime behaviour on-device in Phase 4 T10/T12). Its *contract with the
// other phases* is testable here, and these two tests are the only fences that exist for it
// before Phase 2/3 land:
//   - Phase 2/3 resolve the singleton with `sessionLocks = get()` in RtspKoinModule/WebRtcKoinModule,
//     which only works if CommonKoinModule keeps a definition for the concrete type whose single
//     constructor dependency is the Context the host app installs via androidContext()
//     (app/src/main/java/info/dvkr/screenstream/BaseApp.kt:71).
//   - Phase 4 T10/T12 assert on the lock tag with `adb shell dumpsys power | grep RdestStream:session`,
//     so a rename of the tag would silently break those tests and nothing else.
class StreamSessionLocksWiringTest {

    // Resolving on the JVM cannot succeed: no Context is (or can be) registered in a unit test.
    // The *shape of the failure* is the assertion — see the test below.
    private fun resolveStreamSessionLocksFailureChain(): List<Throwable> {
        val koin = koinApplication(createEagerInstances = false) { modules(CommonKoinModule) }.koin
        try {
            koin.get<StreamSessionLocks>()
            return emptyList()
        } catch (throwable: Throwable) {
            return generateSequence(throwable) { it.cause }.take(16).toList()
        } finally {
            koin.close()
        }
    }

    @Test
    fun commonKoinModuleResolvesStreamSessionLocksFromAnAndroidContext() {
        val chain = resolveStreamSessionLocksFailureChain()
        val rendered = chain.joinToString("\n") { "${it::class.java.name}: ${it.message}" }

        assertTrue(
            chain.isNotEmpty(),
            "expected resolution to fail on the missing Context (a unit test has none), but it succeeded"
        )
        // If the definition were missing or renamed, resolution would stop at "no definition found
        // for ...StreamSessionLocks" and never reach the constructor, so android.content.Context
        // would not appear as the innermost failure. If the constructor ever took anything other
        // than a Context, the innermost failure would name that type instead.
        assertTrue(
            chain.last().message.orEmpty().contains("android.content.Context"),
            "expected the innermost failure to be the missing android.content.Context, got:\n$rendered"
        )
    }

    @Test
    fun lockTagIsTheOnePhase4AssertsOn() {
        val constants = StreamSessionLocks::class.java.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && it.type == String::class.java }
            .map { field -> field.isAccessible = true; field.get(null) as String }

        assertEquals(
            listOf("RdestStream:session"),
            constants,
            "Phase 4 T10/T12 grep dumpsys power for this exact tag"
        )
    }
}
