package info.dvkr.screenstream.viewer

import android.graphics.SurfaceTexture
import android.view.Surface
import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.network.ServerHttpClients
import info.dvkr.screenstream.upload.TestLogger
import info.dvkr.screenstream.whep.StreamPlayer
import info.dvkr.screenstream.whep.WhepEvent
import info.dvkr.screenstream.whep.WhepMedia
import info.dvkr.screenstream.whep.WhepSignaling
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Every case runs with every coroutine queued ([StreamPreviewControllerTest]) and as on `Main.immediate` ([StreamPreviewControllerImmediateTest]). */
class StreamPreviewControllerTest : StreamPreviewControllerCases(immediate = false)

class StreamPreviewControllerImmediateTest : StreamPreviewControllerCases(immediate = true)

abstract class StreamPreviewControllerCases(immediate: Boolean) {

    /**
     * Runs nothing until [runAll]: the test thread is the controller's one thread, and every step is taken by hand. With [immediate],
     * code inside a block that [runAll] runs launches and resumes coroutines in place, as code on the main thread does with
     * `Main.immediate` after a resumption the main looper delivered; calls from the test itself are queued, as from another thread.
     */
    private class StepDispatcher(private val immediate: Boolean) : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        private var running = false

        override fun isDispatchNeeded(context: CoroutineContext): Boolean = !(immediate && running)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        fun runAll() {
            var steps = 0
            while (queue.isNotEmpty()) {
                check(++steps < 10_000) { "the controller does not settle" }
                running = true
                try {
                    queue.removeFirst().run()
                } finally {
                    running = false
                }
            }
        }
    }

    /** Keeps events emitted before anyone collects, as the player does. */
    private open class FakePlayer : StreamPlayer {
        val calls = mutableListOf<String>()
        val played = mutableListOf<Pair<Long, WhepSignaling>>()
        val attached = mutableListOf<Surface>()
        var audio: Boolean? = null
        var releases = 0
        private val queue = Channel<WhepEvent>(Channel.UNLIMITED)

        override val events: Flow<WhepEvent> = queue.receiveAsFlow()

        fun emit(event: WhepEvent) {
            queue.trySend(event)
        }

        override fun play(attempt: Long, signaling: WhepSignaling) {
            calls += "play $attempt"
            played += attempt to signaling
        }

        override fun stopPlayback() {
            calls += "stop"
        }

        override fun setAudioEnabled(enabled: Boolean) {
            calls += "audio $enabled"
            audio = enabled
        }

        override fun attachSurface(surface: Surface) {
            calls += "attach"
            attached += surface
        }

        override fun detachSurface(surface: Surface) {
            calls += "detach"
            attached -= surface
        }

        override fun release() {
            calls += "release"
            releases++
        }
    }

    private class FakeHost : PreviewHost {
        var starts = 0
        var stops = 0

        override fun start() {
            starts++
        }

        override fun stop() {
            stops++
        }
    }

    /** Runs a block at once on the calling thread, marked as running here: the IO threads of the app. */
    private class BackgroundDispatcher : CoroutineDispatcher() {
        var running = false
            private set

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            running = true
            try {
                block.run()
            } finally {
                running = false
            }
        }
    }

    /** One `delay` call; while [gated], and always for the access check's 5 min, it ends only when the test completes [gate]. */
    private class Timer(val ms: Long) {
        val gate = CompletableDeferred<Unit>()
        var cancelled = false
    }

    private val dispatcher = StepDispatcher(immediate)
    private val loggedIn = MutableStateFlow(true)
    private val host = FakeHost()
    private val players = mutableListOf<FakePlayer>()
    private val player: FakePlayer get() = players.last()
    private val requests = mutableListOf<String>()
    private var issued = 0
    private var playbackAnswer: suspend (String) -> Playback = { nextPlayback() }
    private var listAnswer: suspend () -> List<ViewerStream> = { emptyList() }
    private var newPlayer: () -> FakePlayer = { FakePlayer() }
    private val delays = mutableListOf<Long>()
    private val timers = mutableListOf<Timer>()
    private var gated = false
    private val background = BackgroundDispatcher()
    private val clientBuiltIn = mutableListOf<String>()
    // Records where the client for the WHEP host is built.
    private val whepClients = lazy {
        ServerHttpClients(ServerUrlPolicy(allowHttp = true)) {
            clientBuiltIn += if (background.running) "background" else "controller"
            expectSuccess = false
            followRedirects = false
        }
    }

    private val controller = StreamPreviewController(
        playback = { id ->
            requests += id
            playbackAnswer(id)
        },
        streams = { listAnswer() },
        loggedIn = loggedIn,
        newPlayer = { newPlayer().also(players::add) },
        host = host,
        dispatcher = dispatcher,
        delay = { ms -> wait(ms) },
        whepClients = whepClients,
        clientDispatcher = background
    )

    private val droneA = ViewerStream(id = "1", name = "Dron 2", path = "dron2", online = true)
    private val droneB = ViewerStream(id = "2", name = "Dron 3", path = "dron3", online = true)

    @BeforeTest fun setUp() = TestLogger.ensureInitialized()

    @AfterTest fun tearDown() {
        controller.close()
        settle()
        if (whepClients.isInitialized()) whepClients.value.close()
    }

    private suspend fun wait(ms: Long) {
        delays += ms
        if (!gated && ms != PreviewMachine.ACCESS_CHECK_INTERVAL_MS) return
        val timer = Timer(ms)
        timers += timer
        try {
            timer.gate.await()
        } catch (cause: CancellationException) {
            timer.cancelled = true
            throw cause
        }
    }

    private fun fire(ms: Long) {
        timers.first { it.ms == ms && !it.cancelled && !it.gate.isCompleted }.gate.complete(Unit)
        settle()
    }

    private fun nextPlayback() = Playback("http://127.0.0.1:9/dron/whep", "web", "pw${++issued}", "2026-12-09T12:00:00Z")
    private fun settle() = dispatcher.runAll()

    private fun open(stream: ViewerStream = droneA) {
        controller.open(stream)
        settle()
    }

    private fun emit(event: WhepEvent) {
        player.emit(event)
        settle()
    }

    private fun attempt(index: Int = player.played.lastIndex): Long = player.played[index].first
    private fun password(index: Int): String = (player.played[index].second as WhepHttpSignaling).playback.password
    private val ui: PreviewUi get() = assertNotNull(controller.ui.value)
    private val sound: SoundButton get() = PreviewLook.of(ui).sound
    private fun surface() = Surface(SurfaceTexture(0))

    @Test fun anOpenPlaysTheStreamWithItsPlayback() {
        val surface = surface()
        controller.attachSurface(surface)
        open()

        val (attempt, signaling) = player.played.single()
        assertEquals("pw1", (signaling as WhepHttpSignaling).playback.password)
        assertEquals(listOf("1"), requests)
        assertEquals(1, host.starts)
        assertTrue(controller.fullScreen.value)
        assertEquals(listOf("attach", "audio false", "play $attempt"), player.calls)
        assertEquals(PreviewUi("1", "Dron 2", PreviewPhase.Connecting(0), false, 0, 0, false, false), ui)

        // Without gated timers the attempt's 3 s without audio pass at once.
        emit(WhepEvent.Playing(attempt, 1920, 1080))
        assertEquals(PreviewUi("1", "Dron 2", PreviewPhase.Playing(0), true, 1920, 1080, false, false, audioAbsent = true), ui)
    }

    // A connection lost before it has stayed up 10 s continues the delays; after, they start over at 1 s.
    @Test fun onlyAConnectionThatStayedUp10sStartsTheDelaysOver() {
        gated = true
        open()
        emit(WhepEvent.Lost(attempt(), "ICE connect timeout"))
        fire(1_000)
        emit(WhepEvent.Playing(attempt(), 1280, 720))
        assertEquals(PreviewPhase.Playing(1), ui.phase)
        val watch = timers.single { it.ms == PreviewMachine.CONNECTED_FOR_MS }
        emit(WhepEvent.Lost(attempt(), "lost"))
        assertEquals(PreviewPhase.Reconnecting(2, 2_000), ui.phase)
        assertTrue(watch.cancelled)

        fire(2_000)
        emit(WhepEvent.Playing(attempt(), 1280, 720))
        fire(PreviewMachine.CONNECTED_FOR_MS)
        assertEquals(PreviewPhase.Playing(0), ui.phase)
        emit(WhepEvent.Lost(attempt(), "lost"))
        assertEquals(PreviewPhase.Reconnecting(1, 1_000), ui.phase)
        assertEquals(3, player.played.size)
    }

    // A host name java.net.URI refuses, for one, would fail every attempt the same way.
    @Test fun aPlaybackWithAWhepAddressThePlayerCannotUseClosesWithAMessage() {
        playbackAnswer = { Playback("http://media_1.example:8889/dron/whep", "web", "pw", "2026-12-09T12:00:00Z") }
        open()

        assertEquals(CloseMessage.UnsupportedAddress, controller.closeMessage.value)
        assertTrue(player.played.isEmpty())
        assertEquals(listOf("1"), requests)
        assertEquals(1, host.stops)
    }

    @Test fun theWhepClientIsBuiltOnceAndOffTheControllersThread() {
        open()
        emit(WhepEvent.Lost(attempt(), "lost"))
        assertEquals(2, player.played.size)
        assertEquals(listOf("background"), clientBuiltIn)
    }

    @Test fun eachReconnectUsesANewPlayback() {
        open()
        val first = attempt()
        emit(WhepEvent.Lost(first, "ICE connect timeout"))

        assertEquals(2, player.played.size)
        assertEquals("pw2", password(1))
        assertTrue(attempt(1) > first)
        assertEquals(listOf(1_000L), delays)
        assertEquals(listOf("audio false", "play $first", "stop", "play ${attempt(1)}"), player.calls)
        assertEquals(listOf("1", "1"), requests)
    }

    @Test fun anUnexpectedFailureClosesOnlyThePreview() {
        playbackAnswer = { throw IllegalStateException("not an API error") }
        open()

        assertNull(controller.ui.value)
        assertEquals(1, player.releases)
        assertEquals(1, host.stops)
        assertFalse(controller.fullScreen.value)
        assertNull(controller.closeMessage.value)

        playbackAnswer = { nextPlayback() }
        open(droneB)
        assertEquals(2, players.size)
        assertEquals("pw1", password(0))
        assertEquals("2", ui.streamId)
    }

    @Test fun openingAnotherStreamReplacesTheCurrentOne() {
        open(droneA)
        val a = attempt()
        open(droneB)
        val b = attempt()

        assertEquals(1, players.size)
        assertEquals(listOf("audio false", "play $a", "stop", "audio false", "play $b"), player.calls)

        emit(WhepEvent.Lost(a, "late"))
        emit(WhepEvent.Playing(a, 640, 480))
        assertEquals(2, player.played.size)
        assertEquals(PreviewUi("2", "Dron 3", PreviewPhase.Connecting(0), false, 0, 0, false, false), ui)
        assertEquals(listOf("1", "2"), requests)
        assertEquals(0, host.stops)
    }

    @Test fun aLogoutClosesThePreview() {
        open()
        loggedIn.value = false
        settle()

        assertNull(controller.ui.value)
        assertEquals(1, player.releases)
        assertEquals(1, host.stops)
        assertFalse(controller.fullScreen.value)
        assertNull(controller.closeMessage.value)
    }

    @Test fun aClosedPreviewLeavesItsMessageForTheTab() {
        val refreshes = mutableListOf<Unit>()
        val tab = CoroutineScope(dispatcher).launch { controller.listRefreshRequests.collect { refreshes += it } }
        settle()
        gated = true
        playbackAnswer = { throw ViewerApiError.NoAccess() }
        open()

        assertEquals(CloseMessage.NoAccess, controller.closeMessage.value)
        assertEquals(1, refreshes.size)
        // The message stays on screen for 3 s; the player is gone already.
        assertEquals(PreviewPhase.Closed(CloseMessage.NoAccess), ui.phase)
        assertTrue(controller.fullScreen.value)
        assertEquals(1, player.releases)
        assertEquals(0, host.stops)

        fire(StreamPreviewController.CLOSE_MESSAGE_MS)
        assertNull(controller.ui.value)
        assertFalse(controller.fullScreen.value)
        assertEquals(1, host.stops)
        assertEquals(CloseMessage.NoAccess, controller.closeMessage.value)

        controller.consumeCloseMessage()
        settle()
        assertNull(controller.closeMessage.value)
        tab.cancel()
        settle()
    }

    // Answered says nothing about sound: only AudioReceived of the running attempt enables the button.
    @Test fun theSoundStaysMutedUntilAskedAndOnlyWithATrack() {
        open()
        val a = attempt()
        emit(WhepEvent.Answered(a, WhepMedia("H.264", answerOffersOpus = true)))
        controller.setAudioEnabled(true)
        settle()
        assertEquals(false, player.audio)
        assertEquals(SoundButton.UNAVAILABLE, sound)

        emit(WhepEvent.AudioReceived(a))
        assertEquals(SoundButton.MUTED, sound)
        controller.setAudioEnabled(true)
        settle()
        assertEquals(true, player.audio)
        assertEquals(SoundButton.ON, sound)

        // A reconnect: the button waits for audio of the new attempt, and the switch stays on.
        gated = true
        emit(WhepEvent.Lost(a, "lost"))
        assertEquals(SoundButton.UNAVAILABLE, sound)
        assertTrue(ui.audioEnabled)
        fire(1_000)
        val b = attempt()
        emit(WhepEvent.AudioReceived(a))
        assertEquals(SoundButton.UNAVAILABLE, sound)
        emit(WhepEvent.AudioReceived(b))
        assertEquals(SoundButton.ON, sound)
        assertEquals(true, player.audio)

        // Another stream starts muted.
        open(droneB)
        assertEquals(false, player.audio)
        assertFalse(ui.audioEnabled)
        assertEquals(SoundButton.UNAVAILABLE, sound)
    }

    // "No sound" is said only once an attempt has played 3 s without audio: never while it connects or reconnects.
    @Test fun noSoundIsSaidOnlyAfterTheAttemptPlayedWithoutAudio() {
        gated = true
        open()
        val a = attempt()
        assertEquals(SoundButton.UNAVAILABLE, sound)
        emit(WhepEvent.Playing(a, 1280, 720))
        emit(WhepEvent.Playing(a, 1280, 720))
        assertEquals(SoundButton.UNAVAILABLE, sound)
        assertEquals(listOf(PreviewMachine.CONNECTED_FOR_MS, StreamPreviewController.NO_SOUND_AFTER_MS), delays)

        fire(StreamPreviewController.NO_SOUND_AFTER_MS)
        assertEquals(SoundButton.ABSENT, sound)

        emit(WhepEvent.Lost(a, "lost"))
        assertEquals(SoundButton.UNAVAILABLE, sound)
        fire(1_000)
        val b = attempt()
        assertEquals(SoundButton.UNAVAILABLE, sound)
        emit(WhepEvent.Playing(b, 1280, 720))
        emit(WhepEvent.AudioReceived(b))
        assertEquals(SoundButton.MUTED, sound)
        assertTrue(timers.last().cancelled)
        assertFalse(ui.audioAbsent)

        // Audio that comes late still turns the button on. Lost before 10 s, the delays go on.
        emit(WhepEvent.Lost(b, "lost"))
        fire(2_000)
        val c = attempt()
        emit(WhepEvent.Playing(c, 1280, 720))
        fire(StreamPreviewController.NO_SOUND_AFTER_MS)
        assertEquals(SoundButton.ABSENT, sound)
        emit(WhepEvent.AudioReceived(c))
        assertEquals(SoundButton.MUTED, sound)
    }

    private fun activeTimers(ms: Long) = timers.filter { it.ms == ms && !it.cancelled && !it.gate.isCompleted }

    // Ungated, the 10 s pass at once.
    private fun playFor10s(attempt: Long = attempt()) {
        emit(WhepEvent.Playing(attempt, 1280, 720))
        if (gated) fire(PreviewMachine.CONNECTED_FOR_MS)
    }

    // While playing, the stream list is read through the session every 5 min: once per check, one check at a time. Only a stream gone
    // from the list closes; a stream the list shows stopped, a network failure or a timeout inside the request keep the picture.
    @Test fun aPlayingPreviewChecksItsAccessEvery5Minutes() {
        val refreshes = mutableListOf<Unit>()
        val tab = CoroutineScope(dispatcher).launch { controller.listRefreshRequests.collect { refreshes += it } }
        settle()
        gated = true
        var reads = 0
        val answers = ArrayDeque(
            listOf<suspend () -> List<ViewerStream>>(
                { listOf(droneB, droneA) },
                { listOf(droneA.copy(online = false, stopReason = "panel_stop")) },
                { throw ViewerApiError.Network(IOException("offline")) },
                { throw CancellationException("a timeout inside the request") },
                { listOf(droneB) }
            )
        )
        listAnswer = {
            reads++
            answers.removeFirst().invoke()
        }
        open()
        playFor10s()
        assertEquals(0, reads)
        repeat(4) { checks ->
            assertEquals(1, activeTimers(PreviewMachine.ACCESS_CHECK_INTERVAL_MS).size)
            fire(PreviewMachine.ACCESS_CHECK_INTERVAL_MS)
            assertEquals(checks + 1, reads)
            assertEquals(PreviewPhase.Playing(0), ui.phase)
        }
        fire(PreviewMachine.ACCESS_CHECK_INTERVAL_MS)

        assertEquals(5, reads)
        assertEquals(PreviewPhase.Closed(CloseMessage.StreamGone), ui.phase)
        assertEquals(CloseMessage.StreamGone, controller.closeMessage.value)
        assertEquals(listOf("stop"), player.calls.filter { it == "stop" })
        assertEquals(1, player.releases)
        assertEquals(1, refreshes.size)
        assertEquals(listOf("1"), requests)
        assertTrue(activeTimers(PreviewMachine.ACCESS_CHECK_INTERVAL_MS).isEmpty())
        tab.cancel()
        settle()
    }

    @Test fun aSessionThatEndsWhilePlayingClosesThePreview() {
        listOf(ViewerApiError.Unauthorized(), ViewerApiError.AccountBlocked()).forEachIndexed { index, error ->
            listAnswer = { throw error }
            open()
            playFor10s()
            fire(PreviewMachine.ACCESS_CHECK_INTERVAL_MS)

            assertNull(controller.ui.value, "$error")
            assertNull(controller.closeMessage.value, "$error")
            assertEquals(1, player.releases, "$error")
            assertEquals(index + 1, host.stops, "$error")
        }
    }

    // Reconnecting or stopped, the preview authorizes anyway: a loss drops the check, whether its 5 min still run or the list is being read.
    @Test fun theCheckEndsWithThePlayingStateAndWithTheClose() {
        gated = true
        var reads = 0
        listAnswer = {
            reads++
            listOf(droneA)
        }
        open()
        emit(WhepEvent.Playing(attempt(), 1280, 720))
        emit(WhepEvent.Lost(attempt(), "lost"))
        assertFalse(PreviewMachine.ACCESS_CHECK_INTERVAL_MS in delays)

        fire(1_000)
        playFor10s()
        val waiting = activeTimers(PreviewMachine.ACCESS_CHECK_INTERVAL_MS).single()
        emit(WhepEvent.Lost(attempt(), "lost"))
        assertTrue(waiting.cancelled)
        waiting.gate.complete(Unit)
        settle()
        assertEquals(0, reads)

        fire(1_000)
        playFor10s()
        val read = CompletableDeferred<List<ViewerStream>>()
        listAnswer = {
            reads++
            read.await()
        }
        fire(PreviewMachine.ACCESS_CHECK_INTERVAL_MS)
        assertEquals(1, reads)
        emit(WhepEvent.Lost(attempt(), "lost"))
        read.complete(emptyList())
        settle()
        assertEquals(PreviewPhase.Reconnecting(1, 1_000), ui.phase)

        fire(1_000)
        playFor10s()
        val beforeClose = activeTimers(PreviewMachine.ACCESS_CHECK_INTERVAL_MS).single()
        controller.close()
        settle()
        assertTrue(beforeClose.cancelled)
        assertEquals(1, reads)
        assertEquals(4, player.played.size)
    }

    // The player holds its first frame back until a surface shows it: no surface is a wait, never a failure.
    @Test fun withoutASurfaceThePreviewWaitsForOneInsteadOfReconnecting() {
        val answer = CompletableDeferred<Playback>()
        playbackAnswer = { answer.await() }
        open()
        assertEquals(PreviewPhase.Connecting(0), ui.phase)

        answer.complete(nextPlayback())
        settle()
        val a = attempt()
        emit(WhepEvent.Answered(a, WhepMedia("H.264", answerOffersOpus = false)))
        settle()
        assertEquals(PreviewPhase.Connecting(0), ui.phase)
        assertEquals(emptyList<Surface>(), player.attached)
        assertEquals(1, player.played.size)
        assertFalse("stop" in player.calls)
        assertEquals(emptyList<Long>(), delays)

        val surface = surface()
        controller.attachSurface(surface)
        settle()
        assertEquals(listOf(surface), player.attached)
        emit(WhepEvent.Playing(a, 1280, 720))
        assertEquals(PreviewPhase.Playing(0), ui.phase)

        controller.detachSurface(surface)
        assertEquals(emptyList<Surface>(), player.attached)
        settle()
        assertEquals(PreviewPhase.Playing(0), ui.phase)
        assertEquals(1, player.played.size)
        assertFalse("stop" in player.calls)
    }

    @Test fun aPlayerThatCannotReceiveClosesWithItsMessage() {
        open()
        emit(WhepEvent.Unavailable(attempt(), "EGL"))

        assertEquals(CloseMessage.PlayerUnavailable, controller.closeMessage.value)
        assertNull(controller.ui.value)
        assertEquals(1, player.played.size)
        assertEquals(1, player.releases)
        assertEquals(1, host.stops)
    }

    @Test fun aSessionThatEndsWhileTheStreamIsStoppedClosesThePreview() {
        listAnswer = { throw ViewerApiError.Unauthorized() }
        open()
        emit(WhepEvent.Rejected(attempt(), 404, false))

        assertNull(controller.ui.value)
        assertNull(controller.closeMessage.value)
        assertEquals(listOf(0L), delays)
        assertEquals(1, player.releases)
        assertTrue(loggedIn.value)
    }

    @Test fun aStoppedStreamIsAskedAboutEvery10sUntilItIsLiveAgain() {
        gated = true
        val answers = ArrayDeque(
            listOf<suspend () -> List<ViewerStream>>(
                { throw ViewerApiError.Network(IOException("offline")) },
                { throw CancellationException("a timeout inside the request") },
                { listOf(droneB, droneA.copy(online = false, stopReason = "panel_stop")) },
                { listOf(droneA) }
            )
        )
        listAnswer = { answers.removeFirst().invoke() }
        open()
        emit(WhepEvent.Rejected(attempt(), 404, false))
        assertEquals(PreviewPhase.Stopped(null, 0), ui.phase)

        fire(0)
        assertEquals(PreviewPhase.Stopped(null, 0), ui.phase)
        fire(10_000)
        fire(10_000)
        assertEquals(PreviewPhase.Stopped(StopReasonText.PANEL_STOP, 0), ui.phase)
        fire(10_000)
        assertEquals(PreviewPhase.Connecting(1), ui.phase)
        assertEquals(2, player.played.size)
        assertEquals(listOf(0L, 10_000L, 10_000L, 10_000L), delays)
    }

    @Test fun aWaitOrAPollLeftBehindIsCancelledAndNeverAnswered() {
        gated = true
        open()
        emit(WhepEvent.Lost(attempt(), "lost"))
        val wait = timers.single()
        assertEquals(1_000L, wait.ms)
        open(droneB)
        assertTrue(wait.cancelled)
        wait.gate.complete(Unit)
        settle()
        assertEquals(listOf("1", "2"), requests)

        emit(WhepEvent.Rejected(attempt(), 404, false))
        val poll = timers.last()
        assertEquals(0L, poll.ms)
        controller.close()
        settle()
        assertTrue(poll.cancelled)
        var polled = false
        listAnswer = {
            polled = true
            emptyList()
        }
        poll.gate.complete(Unit)
        settle()
        assertFalse(polled)
        assertEquals(listOf("1", "2"), requests)
    }

    // A timeout inside the request surfaces as a CancellationException; the machine still hears back and retries.
    @Test fun aCancellationFromInsideTheRequestIsAFailedRequestNotAHang() {
        var first = true
        playbackAnswer = {
            if (first) {
                first = false
                throw CancellationException("a timeout inside the request")
            }
            nextPlayback()
        }
        open()

        assertEquals(listOf(1_000L), delays)
        assertEquals(1, player.played.size)
        assertEquals(listOf("1", "1"), requests)
    }

    @Test fun closingWithNothingOpenOrTwiceDoesNothingMore() {
        controller.close()
        settle()
        assertEquals(0, host.stops)
        assertTrue(players.isEmpty())
        assertNull(controller.ui.value)

        open()
        controller.close()
        controller.close()
        settle()
        loggedIn.value = false
        settle()
        assertEquals(1, player.releases)
        assertEquals(1, host.starts)
        assertEquals(1, host.stops)
        assertNull(controller.ui.value)
    }

    @Test fun aCloseDuringThePlaybackRequestEndsIt() {
        val answer = CompletableDeferred<Playback>()
        playbackAnswer = { answer.await() }
        open()
        controller.close()
        settle()

        assertNull(controller.ui.value)
        assertEquals(1, player.releases)
        assertEquals(1, host.stops)
        answer.complete(nextPlayback())
        settle()
        assertTrue(player.played.isEmpty())
    }

    @Test fun aSecondOpenBeforeTheFirstHasItsPlaybackWins() {
        val answers = mutableMapOf<String, CompletableDeferred<Playback>>()
        playbackAnswer = { id -> CompletableDeferred<Playback>().also { answers[id] = it }.await() }
        open(droneA)
        open(droneB)

        answers.getValue("2").complete(nextPlayback())
        settle()
        answers.getValue("1").complete(nextPlayback())
        settle()
        assertEquals(1, player.played.size)
        assertEquals("pw1", password(0))
        assertEquals("2", ui.streamId)
    }

    @Test fun aNewPreviewTakesANewPlayerAndIdsAboveEveryEarlierOne() {
        open()
        repeat(3) { emit(WhepEvent.Lost(attempt(), "lost")) }
        val earlier = player.played.map { it.first }
        controller.close()
        settle()
        open(droneB)

        assertEquals(2, players.size)
        assertEquals(1, players[0].releases)
        assertEquals(0, players[1].releases)
        assertTrue(attempt() > earlier.max())
        players[0].emit(WhepEvent.Lost(earlier.last(), "late"))
        settle()
        assertEquals(1, player.played.size)
    }

    @Test fun aNewPreviewsBaseIsAboveEveryIdUsedBefore() {
        assertEquals(1_000_000L, StreamPreviewController.baseAfter(0))
        assertEquals(2_000_000L, StreamPreviewController.baseAfter(1_000_005))
        assertEquals(3_000_000L, StreamPreviewController.baseAfter(2_999_999))
        assertEquals(4_000_000L, StreamPreviewController.baseAfter(3_000_000))
        assertEquals(1_000_000L, StreamPreviewController.baseAfter(-5))
    }

    @Test fun aPlayerThatCannotBeMadeClosesWithAMessage() {
        newPlayer = { throw IllegalStateException("no factory") }
        open()

        assertEquals(CloseMessage.PlayerUnavailable, controller.closeMessage.value)
        assertNull(controller.ui.value)
        assertFalse(controller.fullScreen.value)
        assertEquals(0, host.starts)
        assertTrue(requests.isEmpty())
    }

    // No host can show the preview any more (the window could not be added, the app could not come forward): it closes with a message.
    @Test fun aPreviewNoHostCanShowClosesAsUnavailable() {
        gated = true
        open()
        controller.closeUnavailable()
        settle()

        assertEquals(PreviewPhase.Closed(CloseMessage.PlayerUnavailable), ui.phase)
        assertEquals(CloseMessage.PlayerUnavailable, controller.closeMessage.value)
        assertEquals(1, player.releases)
        assertEquals(0, host.stops)

        fire(StreamPreviewController.CLOSE_MESSAGE_MS)
        assertNull(controller.ui.value)
        assertEquals(1, host.stops)

        controller.closeUnavailable()
        settle()
        assertNull(controller.ui.value)
        assertEquals(1, host.stops)
        assertEquals(1, player.played.size)
    }

    // m7: the grabber's full screen takes the screen. The preview goes to the window, closes where none is possible, and closes as
    // unavailable where the window's service cannot even be asked for.
    @Test fun aFullScreenThatGivesWayGoesToTheWindowOrCloses() {
        gated = true
        var asked = 0
        open()
        controller.leaveFullScreenForAnother(windowPossible = false) { asked++; true }
        settle()
        assertNull(controller.ui.value); assertNull(controller.closeMessage.value); assertEquals(0, asked)

        open()
        controller.leaveFullScreenForAnother(windowPossible = true) { asked++; true }
        settle()
        assertEquals(1, asked); assertFalse(controller.fullScreen.value); assertEquals(PreviewPhase.Connecting(0), ui.phase)

        controller.showFullScreen()
        settle()
        controller.leaveFullScreenForAnother(windowPossible = true) { asked++; false }
        settle()
        assertEquals(2, asked)
        assertFalse(controller.fullScreen.value)
        assertEquals(PreviewPhase.Closed(CloseMessage.PlayerUnavailable), ui.phase)
        assertEquals(CloseMessage.PlayerUnavailable, controller.closeMessage.value)
        assertEquals(1, player.releases)
        fire(StreamPreviewController.CLOSE_MESSAGE_MS)
        assertNull(controller.ui.value)
        assertEquals(2, host.stops)
    }

    // "Window" on the full screen: it leaves only once the window's service has been asked for; otherwise it stays to say why the preview
    // closed.
    @Test fun theFullScreenLeavesForTheWindowOnlyOnceItsServiceIsAskedFor() {
        gated = true
        open()
        assertTrue(controller.moveToWindow { true })
        settle()
        assertFalse(controller.fullScreen.value); assertEquals(PreviewPhase.Connecting(0), ui.phase)

        controller.showFullScreen()
        settle()
        assertFalse(controller.moveToWindow { false })
        settle()
        assertTrue(controller.fullScreen.value)
        assertEquals(PreviewPhase.Closed(CloseMessage.PlayerUnavailable), ui.phase)
        fire(StreamPreviewController.CLOSE_MESSAGE_MS)
        assertNull(controller.ui.value); assertFalse(controller.fullScreen.value)
    }

    // m8: "Full screen" in the window. The window goes once the full screen has attached a surface of its own, which a start the system
    // blocked never does; one the player could not draw to counts too, since the full screen then shows.
    @Test fun theWindowWaitsForTheFullScreensOwnSurface() = runBlocking {
        val window = surface()
        controller.attachSurface(window)
        open()
        val before = controller.attachedSurfaces.value
        assertEquals(setOf(window), before)
        val shown = async { controller.awaitFullScreenSurface(before, { window }, 5.seconds) }
        yield()
        controller.detachSurface(window)
        controller.attachSurface(window)
        yield()
        assertTrue(shown.isActive)
        val fullScreen = surface()
        controller.attachSurface(fullScreen)
        assertTrue(shown.await())

        assertFalse(controller.awaitFullScreenSurface(controller.attachedSurfaces.value, { window }, 50.milliseconds))

        val failing = surface()
        val failed = async { controller.awaitFullScreenSurface(controller.attachedSurfaces.value, { window }, 5.seconds) }
        yield()
        controller.attachSurface(failing)
        emit(WhepEvent.SurfaceFailed(-1, failing, "EGL"))
        assertEquals(setOf(window, fullScreen), controller.attachedSurfaces.value)
        assertTrue(failed.await())
    }

    // m6: the player reports a frame drawn to a surface once per attachment, whatever its attempt; the mark goes with the attachment.
    @Test fun aFrameDrawnToASurfaceCountsUntilTheSurfaceIsDetachedOrAttachedAgain() {
        val surface = surface()
        controller.attachSurface(surface)
        open()
        assertTrue(controller.drawnSurfaces.value.isEmpty())
        emit(WhepEvent.FrameDrawn(attempt(), surface))
        emit(WhepEvent.FrameDrawn(attempt(), surface()))
        assertEquals(setOf(surface), controller.drawnSurfaces.value)
        controller.attachSurface(surface)
        assertEquals(setOf(surface), controller.drawnSurfaces.value)

        controller.detachSurface(surface)
        assertTrue(controller.drawnSurfaces.value.isEmpty())
        controller.attachSurface(surface)
        assertTrue(controller.drawnSurfaces.value.isEmpty())
        emit(WhepEvent.FrameDrawn(-1, surface))
        assertEquals(setOf(surface), controller.drawnSurfaces.value)

        emit(WhepEvent.SurfaceFailed(-1, surface, "EGL"))
        assertTrue(controller.drawnSurfaces.value.isEmpty())
        controller.attachSurface(surface)
        emit(WhepEvent.FrameDrawn(attempt(), surface))
        val released = player
        controller.close()
        settle()
        assertTrue(controller.drawnSurfaces.value.isEmpty())
        released.emit(WhepEvent.FrameDrawn(-1, surface))
        settle()
        assertTrue(controller.drawnSurfaces.value.isEmpty())
    }

    @Test fun aPlayerThatThrowsEndsOnlyThePreview() {
        newPlayer = {
            object : FakePlayer() {
                override fun play(attempt: Long, signaling: WhepSignaling) = throw IllegalStateException("play")
            }
        }
        open()
        assertNull(controller.ui.value)
        assertEquals(1, player.releases)
        assertEquals(1, host.stops)

        newPlayer = {
            object : FakePlayer() {
                override val events: Flow<WhepEvent> = flow { throw IllegalStateException("events") }
            }
        }
        open()
        assertNull(controller.ui.value)
        assertEquals(1, player.releases)
        assertEquals(2, host.stops)
    }

    @Test fun theAttachedSurfacesGoToEveryNewPlayer() {
        val surface = surface()
        controller.attachSurface(surface)
        controller.attachSurface(surface)
        open()
        assertEquals(listOf(surface), player.attached)
        assertTrue(player.calls.indexOf("attach") < player.calls.indexOfFirst { it.startsWith("play") })

        controller.close()
        settle()
        open(droneB)
        assertEquals(listOf(surface), players[1].attached)
        controller.detachSurface(surface)
        assertEquals(emptyList<Surface>(), players[1].attached)
        controller.detachSurface(surface)
        assertEquals(1, players[1].calls.count { it == "detach" })
    }

    @Test fun aSurfaceThePlayerCannotDrawToIsDroppedAndMarkedForItsHost() {
        val surface = surface()
        controller.attachSurface(surface)
        open()
        emit(WhepEvent.SurfaceFailed(-1, surface, "EGL"))

        assertEquals(setOf(surface), controller.failedSurfaces.value)
        assertEquals(emptyList<Surface>(), player.attached)
        assertEquals(PreviewPhase.Connecting(0), ui.phase)
        assertEquals(1, player.played.size)

        controller.detachSurface(surface)
        assertTrue(controller.failedSurfaces.value.isEmpty())
        controller.attachSurface(surface)
        settle()
        assertEquals(2, player.calls.count { it == "attach" })
        assertEquals(listOf(surface), player.attached)
    }

    @Test fun nothingRunsBeforeTheFirstOpenAndTheSessionIsWatchedOnlyWhileOpen() {
        settle()
        assertTrue(players.isEmpty())
        assertEquals(0, loggedIn.subscriptionCount.value)
        assertEquals(0, host.starts + host.stops)

        open()
        assertEquals(1, loggedIn.subscriptionCount.value)
        controller.close()
        settle()
        assertEquals(0, loggedIn.subscriptionCount.value)
    }

    @Test fun thePlayerIsReleasedOnceHoweverThePreviewEnds() {
        open()
        emit(WhepEvent.CannotDecode(attempt(), "AV1", overloaded = true))
        controller.close()
        loggedIn.value = false
        controller.close()
        settle()

        assertEquals(1, player.releases)
        assertEquals(1, host.stops)
        assertEquals(CloseMessage.Overloaded("AV1"), controller.closeMessage.value)
    }

    @Test fun theCloseMessageGoesWithACloseOrANewOpen() {
        gated = true
        playbackAnswer = { throw ViewerApiError.StreamNotFound() }
        open()
        assertEquals(PreviewPhase.Closed(CloseMessage.StreamGone), ui.phase)
        controller.close()
        settle()
        assertNull(controller.ui.value)
        assertEquals(1, host.stops)
        assertTrue(timers.single().cancelled)

        open()
        assertEquals(PreviewPhase.Closed(CloseMessage.StreamGone), ui.phase)
        playbackAnswer = { nextPlayback() }
        open(droneB)
        assertTrue(timers.last().cancelled)
        assertEquals("2", ui.streamId)
        assertNull(controller.closeMessage.value)
        assertEquals(1, host.stops)
        assertEquals(1, player.played.size)
    }

    @Test fun leavingTheFullScreenKeepsThePreview() {
        controller.showFullScreen()
        settle()
        assertFalse(controller.fullScreen.value)

        open()
        controller.leaveFullScreen()
        settle()
        assertFalse(controller.fullScreen.value)
        assertEquals(PreviewPhase.Connecting(0), ui.phase)
        assertFalse("stop" in player.calls)
        assertEquals(0, host.stops)

        controller.showFullScreen()
        settle()
        assertTrue(controller.fullScreen.value)
    }

    // Each host has a SurfaceView of its own: the full screen's surface, the window's, then a new full screen's.
    @Test fun movingBetweenTheFullScreenAndTheWindowKeepsThePlayback() {
        val fullScreen = surface()
        controller.attachSurface(fullScreen)
        open()
        val attempt = attempt()
        emit(WhepEvent.Playing(attempt, 1280, 720))
        emit(WhepEvent.AudioReceived(attempt))
        controller.setAudioEnabled(true)
        settle()
        val before = player.calls.size

        // "Window" on the full screen.
        controller.leaveFullScreen()
        settle()
        val window = surface()
        controller.attachSurface(window)
        controller.detachSurface(fullScreen)
        settle()
        assertFalse(controller.fullScreen.value)
        assertEquals(PreviewPhase.Playing(0), ui.phase)
        assertEquals(listOf(window), player.attached)

        // "Full screen" in the window.
        controller.showFullScreen()
        settle()
        val fullScreenAgain = surface()
        controller.attachSurface(fullScreenAgain)
        controller.detachSurface(window)
        settle()

        assertEquals(listOf("attach", "detach", "attach", "detach"), player.calls.drop(before))
        assertEquals(listOf(fullScreenAgain), player.attached)
        assertEquals(listOf(attempt), player.played.map { it.first })
        assertEquals(1, players.size)
        assertEquals(listOf("1"), requests)
        assertTrue(controller.fullScreen.value)
        assertEquals(PreviewUi("1", "Dron 2", PreviewPhase.Playing(0), true, 1280, 720, true, true), ui)
        assertEquals(0, host.stops)
    }
}
