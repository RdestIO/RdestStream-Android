package info.dvkr.screenstream.common.module

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.elvishew.xlog.LogLevel
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * [StreamingModuleManager]'s init used to read `appSettings.data.value` in a `runBlocking` block. At
 * process start that value is still the compiled-in default ("_NONE_"), which is not a known module, so
 * init "repaired" it by writing the highest-priority module - overwriting a stored WEBRTC selection with
 * RTSP. Invisible while every start went through an Activity that had long since loaded the settings; on a
 * boot-started process it happened every time.
 *
 * These tests pin the three behaviours that fix depends on: the repair WAITS for `AppSettings.loaded`, it
 * still happens for a selection that really is unknown, and the "no modules configured" programming error
 * is still raised eagerly from the constructor.
 *
 * The selection an observer gets is the effective one: with debug options off the highest-priority module
 * (RTSP here), whatever is stored; with them on, the stored module. Neither case writes anything.
 *
 * The init job's scope is injected so nothing here has to sleep: `Dispatchers.Unconfined` runs it inline,
 * so by the time [FakeAppSettings.load] returns, the manager has already decided.
 */
class StreamingModuleManagerInitTest {

    private val rtspId = StreamingModule.Id("RTSP")   // priority 20 -> the default the repair picks
    private val webRtcId = StreamingModule.Id("WEBRTC") // priority 10

    @BeforeTest
    fun initLogger() {
        TestLogger.ensureInitialized()
    }

    @Test
    fun aStoredSelectionIsNotRewrittenWhenTheSettingsLoadLate() {
        val settings = FakeAppSettings()
        val manager = managerOf(settings)

        assertTrue(
            settings.writtenModules.isEmpty(),
            "nothing may be written while `data` is still the compiled-in defaults: that is not a selection"
        )

        settings.load(AppSettings.Data(streamingModule = webRtcId))

        assertEquals(
            emptyList<StreamingModule.Id>(), settings.writtenModules,
            "a stored WEBRTC choice must survive the load - the old synchronous read rewrote it to RTSP"
        )
        assertEquals(webRtcId, settings.data.value.streamingModule)
        assertEquals(rtspId, manager.observedSelection(), "debug options off: RTSP runs whatever is stored")
    }

    @Test
    fun withDebugOptionsOnTheStoredWebRtcRuns() {
        val settings = FakeAppSettings(); val manager = managerOf(settings)
        settings.load(AppSettings.Data(streamingModule = webRtcId, debugOptionsEnabled = true))
        assertEquals(webRtcId, manager.observedSelection())
        assertEquals(webRtcId, manager.selectedModuleId())
        assertTrue(settings.writtenModules.isEmpty())
    }

    @Test
    fun theEffectiveModuleForEveryPair() {
        listOf(Triple(false, rtspId, rtspId), Triple(false, webRtcId, rtspId), Triple(true, rtspId, rtspId), Triple(true, webRtcId, webRtcId))
            .forEach { (debug, stored, expected) ->
                val settings = FakeAppSettings(); val manager = managerOf(settings)
                settings.load(AppSettings.Data(streamingModule = stored, debugOptionsEnabled = debug))
                assertEquals(expected, manager.selectedModuleId(), "debug=$debug stored=$stored")
                assertEquals(expected, manager.observedSelection(), "debug=$debug stored=$stored")
                assertTrue(settings.writtenModules.isEmpty(), "debug=$debug stored=$stored")
            }
    }

    @Test
    fun beforeTheSettingsLoadNothingIsSelectedEvenThoughTheDefaultsSayOff() {
        val manager = managerOf(FakeAppSettings())
        assertNull(manager.selectedModuleId())
    }

    @Test
    fun theModuleFollowsTheDebugSwitchBothWaysWithoutWriting() {
        val settings = FakeAppSettings(); val manager = managerOf(settings)
        settings.load(AppSettings.Data(streamingModule = webRtcId, debugOptionsEnabled = true))
        settings.switchDebugOptions(false)
        assertEquals(rtspId, manager.observedSelection()); assertEquals(rtspId, manager.selectedModuleId())
        settings.switchDebugOptions(true)
        assertEquals(webRtcId, manager.observedSelection()); assertEquals(webRtcId, manager.selectedModuleId())
        assertTrue(settings.writtenModules.isEmpty())
        assertEquals(webRtcId, settings.data.value.streamingModule)
    }

    /** SingleActivity keeps one collector for as long as it is resumed: that collector, not a fresh one, must get each switch. */
    @Test
    fun oneRunningCollectorGetsEveryDebugSwitch() = runBlocking {
        mapOf(true to listOf(webRtcId, rtspId, webRtcId), false to listOf(rtspId, webRtcId, rtspId)).forEach { (debugAtLoad, expected) ->
            val settings = FakeAppSettings(); val manager = managerOf(settings)
            val received = Channel<StreamingModule.Id>(Channel.UNLIMITED)
            val collector = launch(Dispatchers.Default) { manager.selectedModuleIdFlow.collect { received.send(it) } }
            settings.load(AppSettings.Data(streamingModule = webRtcId, debugOptionsEnabled = debugAtLoad))
            val seen = mutableListOf(received.next())
            settings.switchDebugOptions(debugAtLoad.not()); seen += received.next()
            settings.switchDebugOptions(debugAtLoad); seen += received.next()
            collector.cancel()
            assertEquals<List<StreamingModule.Id?>>(expected, seen, "debug options at load: $debugAtLoad")
            assertTrue(settings.writtenModules.isEmpty(), "debug options at load: $debugAtLoad")
        }
    }

    /**
     * The settings publish `data`, then `loaded`; the flow's `data` collector may not have run when `loaded` arrives (the
     * Tasks 1–3 review, M2). The selection must come from the published values, not from the defaults that collector still holds.
     */
    @Test
    fun aLoadIsDecidedOnThePublishedValuesBeforeTheDataCollectorRuns() = runBlocking {
        val settings = LaggingAppSettings(); val manager = managerOf(settings)
        val received = Channel<StreamingModule.Id>(Channel.UNLIMITED)
        val collector = launch(Dispatchers.Default) { manager.selectedModuleIdFlow.collect { received.send(it) } }
        settings.publishData(AppSettings.Data(streamingModule = webRtcId, debugOptionsEnabled = true))
        settings.publishLoaded()
        val first = received.next()
        settings.deliverData()
        collector.cancel()
        assertEquals(webRtcId, first, "the defaults' debug options off must not decide a loaded state")
    }

    @Test
    fun withDebugOptionsOnASelectionThatIsNoModuleRunsOnceRepaired() {
        listOf(AppSettings.Default.STREAMING_MODULE, StreamingModule.Id("REMOVED_MODULE")).forEach { stored ->
            val settings = FakeAppSettings(); val manager = managerOf(settings)
            settings.load(AppSettings.Data(streamingModule = stored, debugOptionsEnabled = true))
            assertEquals(listOf(rtspId), settings.writtenModules, "stored=$stored")
            assertEquals(rtspId, manager.selectedModuleId(), "stored=$stored")
            assertEquals(rtspId, manager.observedSelection(), "stored=$stored: with debug options on only the repair makes it RTSP")
        }
    }

    @Test
    fun anAbsentSelectionIsRepairedToTheDefaultOnceTheSettingsLoad() {
        val settings = FakeAppSettings()
        val manager = managerOf(settings)

        // Nothing stored on disk, so the loaded value carries the default id, which is no module of ours.
        settings.load(AppSettings.Data())

        assertEquals(
            listOf(rtspId), settings.writtenModules,
            "an absent selection must be repaired to the highest-priority module, exactly once"
        )
        assertEquals(rtspId, manager.observedSelection(), "debug options off: an observer is given RTSP")
    }

    @Test
    fun aStoredSelectionOfAModuleThatNoLongerExistsIsRepaired() {
        val settings = FakeAppSettings()
        managerOf(settings)

        settings.load(AppSettings.Data(streamingModule = StreamingModule.Id("REMOVED_MODULE")))

        assertEquals(listOf(rtspId), settings.writtenModules, "an unknown stored id is not a selection we can honour")
    }

    @Test
    fun noSelectionIsPublishedWhileTheSettingsHaveNotLoaded() = runBlocking {
        val settings = FakeAppSettings()
        val manager = managerOf(settings)

        assertNull(
            withTimeoutOrNull(100.milliseconds) { manager.selectedModuleIdFlow.first() },
            "the not-yet-loaded default must never reach an observer as a module selection"
        )
        assertTrue(settings.writtenModules.isEmpty(), "and nothing may be written on its account either")
    }

    @Test
    fun noModulesConfiguredFailsEagerlyFromTheConstructor() {
        val settings = FakeAppSettings()

        // A programming/configuration error: it must surface where it is caused, without waiting for a
        // settings load that (as here) may never come.
        val failure = assertFailsWith<IllegalStateException> {
            StreamingModuleManager(emptyList(), settings, CoroutineScope(Dispatchers.Unconfined))
        }

        assertEquals("No streaming module available", failure.message)
    }

    /**
     * What an observer is actually handed, or `null` when nothing is published within the budget. Bounded on
     * purpose: `selectedModuleIdFlow` emits nothing before the load or, with debug options on, for an unknown id, so an unbounded `first()` would
     * turn a regression into a hung test run instead of a failure.
     */
    private fun StreamingModuleManager.observedSelection(): StreamingModule.Id? =
        runBlocking { withTimeoutOrNull(2.seconds) { selectedModuleIdFlow.first() } }

    /** The collector's next value, or `null` when none comes within the budget. */
    private suspend fun Channel<StreamingModule.Id>.next(): StreamingModule.Id? = withTimeoutOrNull(2.seconds) { receive() }

    private fun managerOf(settings: AppSettings): StreamingModuleManager = StreamingModuleManager(
        // Deliberately in "wrong" order: the manager sorts by descending priority, and the repair has to
        // pick RTSP (20) over WEBRTC (10) - the pair that made the original bug visible.
        modules = listOf(FakeStreamingModule(webRtcId, priority = 10), FakeStreamingModule(rtspId, priority = 20)),
        appSettings = settings,
        initScope = CoroutineScope(Dispatchers.Unconfined)
    )

    /**
     * An [AppSettings] whose disk read is driven by the test. [load] publishes value-then-flag in the same
     * order [info.dvkr.screenstream.common.settings.SettingsStateHolder] does, so a reader released by
     * `loaded` sees the stored value; [updateData] records what was written instead of persisting it.
     */
    private class FakeAppSettings : AppSettings {

        private val _data = MutableStateFlow(AppSettings.Data())
        override val data: StateFlow<AppSettings.Data> = _data.asStateFlow()

        private val _loaded = MutableStateFlow(false)
        override val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

        val writtenModules: MutableList<StreamingModule.Id> = mutableListOf()

        fun load(stored: AppSettings.Data) {
            _data.value = stored
            _loaded.value = true
        }

        /** A write of the settings row by its own switch, not by the manager: not recorded in [writtenModules]. */
        fun switchDebugOptions(enabled: Boolean) {
            _data.value = _data.value.copy(debugOptionsEnabled = enabled)
        }

        override suspend fun updateData(transform: AppSettings.Data.() -> AppSettings.Data) {
            val updated = _data.value.transform()
            writtenModules += updated.streamingModule
            _data.value = updated
        }
    }

    /**
     * An [AppSettings] whose `data` is readable ([StateFlow.value]) as soon as [publishData] runs, while its collectors get it
     * only at [deliverData]: the window between a published value and a collector that has not been dispatched yet.
     */
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private class LaggingAppSettings : AppSettings {

        @Volatile
        private var published = AppSettings.Data()
        private val delivered = MutableStateFlow(AppSettings.Data())

        override val data: StateFlow<AppSettings.Data> = object : StateFlow<AppSettings.Data> {
            override val value: AppSettings.Data get() = published
            override val replayCache: List<AppSettings.Data> get() = listOf(published)
            override suspend fun collect(collector: FlowCollector<AppSettings.Data>): Nothing = delivered.collect(collector)
        }

        private val _loaded = MutableStateFlow(false)
        override val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

        fun publishData(stored: AppSettings.Data) {
            published = stored
        }

        fun publishLoaded() {
            _loaded.value = true
        }

        fun deliverData() {
            delivered.value = published
        }

        override suspend fun updateData(transform: AppSettings.Data.() -> AppSettings.Data) {
            publishData(published.transform())
            deliverData()
        }
    }

    private class FakeStreamingModule(
        override val id: StreamingModule.Id,
        override val priority: Int
    ) : StreamingModule {

        override val isRunning: Flow<Boolean> = flowOf(false)
        override val isStreaming: Flow<Boolean> = flowOf(false)
        override val hasActiveConsumer: Flow<Boolean> = flowOf(false)
        override val nameResource: Int = 0
        override val descriptionResource: Int = 0
        override val detailsResource: Int = 0

        @Composable
        override fun StreamUIContent(
            windowWidthSizeClass: StreamingModule.WindowWidthSizeClass,
            modifier: Modifier,
            header: @Composable () -> Unit
        ) {
            // Never composed: these tests only exercise the manager's init decision.
        }

        override fun startModule(context: Context) = Unit

        override suspend fun stopModule() = Unit

        override fun stopStream(reason: String) = Unit
    }

    /**
     * The code under test logs its decision, and XLog throws until it is initialized. [LogLevel.NONE] keeps
     * every printer out of the way - on the JVM `android.util.Log` is only a stub.
     */
    private object TestLogger {

        private var initialized = false

        fun ensureInitialized() {
            if (initialized) return
            initialized = true
            // A second init (another test class in the same JVM) only warns, so failures here are ignorable.
            runCatching { XLog.init(LogLevel.NONE) }
        }
    }
}
