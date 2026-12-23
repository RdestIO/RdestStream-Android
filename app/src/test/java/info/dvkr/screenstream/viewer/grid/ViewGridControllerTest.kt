package info.dvkr.screenstream.viewer.grid

import android.graphics.SurfaceTexture
import android.view.Surface
import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.network.ServerHttpClients
import info.dvkr.screenstream.upload.TestLogger
import info.dvkr.screenstream.viewer.CloseMessage
import info.dvkr.screenstream.viewer.Playback
import info.dvkr.screenstream.viewer.PreviewEffect
import info.dvkr.screenstream.viewer.PreviewInput
import info.dvkr.screenstream.viewer.PreviewMachine
import info.dvkr.screenstream.viewer.PreviewPhase
import info.dvkr.screenstream.viewer.ViewerApiError
import info.dvkr.screenstream.viewer.ViewerStream
import info.dvkr.screenstream.viewer.WhepHttpSignaling
import info.dvkr.screenstream.viewer.views.ViewDetail
import info.dvkr.screenstream.viewer.views.ViewStreamEntry
import info.dvkr.screenstream.whep.WhepEvent
import info.dvkr.screenstream.whep.WhepMedia
import info.dvkr.screenstream.whep.WhepSignaling
import info.dvkr.screenstream.whep.grid.GridEvent
import info.dvkr.screenstream.whep.grid.GridPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Every case runs with every coroutine queued ([ViewGridControllerTest]) and as on `Main.immediate` ([ViewGridControllerImmediateTest]). */
class ViewGridControllerTest : ViewGridControllerCases(immediate = false)

class ViewGridControllerImmediateTest : ViewGridControllerCases(immediate = true)

/**
 * [ViewGridController] against fakes of the server, the grid player and time. Time is virtual: every `delay` waits until [advance] passes
 * its due time, and the clock is [now]. Every step the controller takes goes through a recording copy of [GridMachine.next].
 */
abstract class ViewGridControllerCases(private val immediate: Boolean) {

    /**
     * Runs nothing until [runAll]: the test thread is the controller's one thread, and every step is taken by hand. With [immediate],
     * code inside a block that [runAll] runs launches and resumes coroutines in place, as code on the main thread does with
     * `Main.immediate`; calls from the test itself are queued, as from another thread.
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

    /** One `delay` call, due at [due] of the virtual clock. */
    private class Timer(val ms: Long, val due: Long) {
        val gate = CompletableDeferred<Unit>()
        var cancelled = false
        val alive: Boolean get() = !cancelled && !gate.isCompleted
    }

    /** One call to the server that waits for the test's answer. */
    private class Call<T>(val arg: String) {
        val answer = CompletableDeferred<T>()
        var cancelled = false

        suspend fun await(): T = try {
            answer.await()
        } catch (cause: CancellationException) {
            cancelled = true
            throw cause
        }
    }

    private class Played(val tile: Long, val attempt: Long, val signaling: WhepSignaling)

    /** One step the controller took: the state it passed, the input, the time and what the machine gave back. */
    private class Recorded(val before: GridState, val input: GridInput, val atMs: Long, val result: GridStep)

    /**
     * Keeps events emitted before anyone collects, as the grid player does. A stopped connection is disposed on the player's thread before
     * its next `play` or within its release ([closing]), so connections of a player still being released count until its callback. A
     * surface is [held] from its attach until its detach callback or the release callback; a detach of a surface it does not hold calls
     * back at once, as the engine does. Every `play` and attach checks the device's bound: at most 9 connections and 9 surfaces over all
     * players alive, at most a page's worth on one player, and no surface on two players.
     */
    private inner class FakeGridPlayer : GridPlayer {
        val calls = mutableListOf<String>()
        val played = mutableListOf<Played>()
        val live = LinkedHashSet<Long>()
        val closing = LinkedHashSet<Long>()
        val held = LinkedHashSet<Surface>()
        var autoRelease = true
        var autoDetach = true
        var releaseCallback: (() -> Unit)? = null
        val detachCallbacks = mutableListOf<() -> Unit>()
        var releases = 0
        var freed = false
        var collectors = 0
        private val queue = Channel<GridEvent>(Channel.UNLIMITED)

        override val events: Flow<GridEvent> = queue.receiveAsFlow().onStart { collectors++ }.onCompletion { collectors-- }

        fun emit(event: GridEvent) {
            queue.trySend(event)
        }

        override fun play(tile: Long, attempt: Long, signaling: WhepSignaling) {
            calls += "play $tile $attempt"
            trace += "play $tile"
            played += Played(tile, attempt, signaling)
            closing.clear()
            live += tile
            val connections = players.sumOf { it.live.size + it.closing.size }
            maxConnections = maxOf(maxConnections, connections)
            if (players.any { it !== this && it.releases > 0 && !it.freed }) playsBesideALingeringPlayer++
            val page = controller.state.value?.perPage ?: 0
            if (connections > 9 || live.size > page) overLimit += "$connections connections, ${live.size} on one player, page of $page"
        }

        override fun stop(tile: Long) {
            calls += "stop $tile"
            if (live.remove(tile)) closing += tile
        }

        override fun setSoundTile(tile: Long?) {
            calls += "sound $tile"
        }

        override fun attachSurface(tile: Long, surface: Surface) {
            calls += "attach $tile"
            if (players.any { it !== this && surface in it.held }) overLimit += "a surface on two players"
            held += surface
            val surfaces = players.sumOf { it.held.size }
            maxSurfaces = maxOf(maxSurfaces, surfaces)
            val page = controller.state.value?.perPage ?: 0
            if (surfaces > 9 || held.size > minOf(page, 9)) overLimit += "$surfaces surfaces, ${held.size} on one player, page of $page"
        }

        override fun detachSurface(tile: Long, surface: Surface, released: () -> Unit) {
            calls += "detach $tile"
            val letGo = {
                held -= surface
                released()
            }
            if (autoDetach || surface !in held) letGo() else detachCallbacks += letGo
        }

        override fun resetLoad() {
            calls += "reset"
        }

        override fun release(released: () -> Unit) {
            calls += "release"
            releases++
            val teardown = {
                live.clear()
                closing.clear()
                held.clear()
                freed = true
                released()
            }
            if (autoRelease) teardown() else releaseCallback = teardown
        }
    }

    private val dispatcher = StepDispatcher(immediate)
    private val background = BackgroundDispatcher()
    private var now = 0L
    private val timers = mutableListOf<Timer>()
    private val loggedIn = MutableStateFlow(true)
    private val single = MutableSharedFlow<SinglePreview>(replay = 1).also { it.tryEmit(SinglePreview(null, false)) }
    private val singleSound = MutableStateFlow(false)
    private var brokenSound: CompletableDeferred<Unit>? = null // The next grid's sound flow fails, beyond cancellation, once this completes
    private var muted = 0
    private val opened = mutableListOf<ViewerStream>()
    private var openSingleAnswer: (ViewerStream) -> Boolean = { opened += it; true }
    private val players = mutableListOf<FakeGridPlayer>()
    private val player: FakeGridPlayer get() = players.last()
    private var playerFails = false
    private var maxConnections = 0
    private var maxSurfaces = 0
    private var playsBesideALingeringPlayer = 0
    private val trace = mutableListOf<String>() // Timers armed and tiles played, in the order they happen
    private val overLimit = mutableListOf<String>()
    private var view = ViewDetail("v1", "Akcja Odra")
    private val readIds = mutableListOf<String>()
    private var readAnswer: suspend (String) -> ViewDetail = { view }
    private val requests = mutableListOf<String>()
    private var issued = 0
    private var playbackAnswer: suspend (String) -> Playback = { nextPlayback(it) }
    private val thumbRequests = mutableListOf<String>()
    private var thumbAnswer: suspend (String) -> ByteArray? = { byteArrayOf(1, 2, 3) }
    private val steps = mutableListOf<Recorded>()
    private var depth = 0
    private var maxDepth = 0
    private val clientBuiltIn = mutableListOf<String>()
    // Records where the client for the WHEP host is built.
    private val whepClients = lazy {
        ServerHttpClients(ServerUrlPolicy(allowHttp = true)) {
            clientBuiltIn += if (background.running) "background" else "controller"
            expectSuccess = false
            followRedirects = false
        }
    }
    private val nowhere = surface()

    private val controller = ViewGridController(
        readView = { id ->
            readIds += id
            readAnswer(id)
        },
        playback = { id ->
            requests += id
            playbackAnswer(id)
        },
        thumbnail = { id ->
            thumbRequests += id
            thumbAnswer(id)
        },
        loggedIn = loggedIn,
        singlePreview = single,
        openSingle = { openSingleAnswer(it) },
        singleSound = flow {
            brokenSound?.let { gate ->
                brokenSound = null
                withContext(NonCancellable) { gate.await() }
                throw IllegalStateException("a broken flow")
            }
            emitAll(singleSound)
        },
        muteSingle = { muted++ },
        newPlayer = { if (playerFails) throw IllegalStateException("no EGL context") else FakeGridPlayer().also(players::add) },
        dispatcher = dispatcher,
        clock = { now },
        delay = { ms -> wait(ms) },
        whepClients = whepClients,
        clientDispatcher = background,
        next = { before, input, atMs ->
            maxDepth = maxOf(maxDepth, ++depth)
            try {
                GridMachine.next(before, input, atMs).also { steps += Recorded(before, input, atMs, it) }
            } finally {
                depth--
            }
        }
    )

    @BeforeTest fun setUp() = TestLogger.ensureInitialized()

    @AfterTest fun tearDown() {
        controller.close()
        settle()
        if (whepClients.isInitialized()) whepClients.value.close()
    }

    private suspend fun wait(ms: Long) {
        trace += "delay $ms"
        val timer = Timer(ms, now + ms)
        timers += timer
        try {
            timer.gate.await()
        } catch (cause: CancellationException) {
            timer.cancelled = true
            throw cause
        }
    }

    /** Moves the clock on by [ms], firing every timer that falls due on the way, in order. */
    private fun advance(ms: Long) {
        val end = now + ms
        settle()
        while (true) {
            val timer = timers.filter { it.alive && it.due <= end }.minByOrNull { it.due } ?: break
            now = maxOf(now, timer.due)
            timer.gate.complete(Unit)
            settle()
        }
        now = end
        settle()
    }

    private fun aliveTimers(ms: Long? = null): List<Timer> = timers.filter { it.alive && (ms == null || it.ms == ms) }

    private fun settle() = dispatcher.runAll()
    private fun surface() = Surface(SurfaceTexture(0))
    private fun nextPlayback(streamId: String) = Playback("http://127.0.0.1:9/$streamId/whep", "web", "pw${++issued}", "2026-12-14T12:00:00Z")
    private fun password(played: Played): String = (played.signaling as WhepHttpSignaling).playback.password

    private fun openGrid(vararg entries: ViewStreamEntry, perPage: Int = 4, viewId: String = "v1", name: String = "Akcja Odra") {
        view = ViewDetail(viewId, name, streams = entries.toList())
        controller.open(viewId, name, perPage)
        controller.setForeground(true)
        settle()
    }

    private val state: GridState get() = assertNotNull(controller.state.value)
    private fun tileOf(id: String): GridTile = state.tiles.single { it.entry.id == id }
    private fun key(id: String): Long = tileOf(id).key
    private fun attempt(id: String): Long = assertNotNull(tileOf(id).machine, "tile $id has no machine").attempt
    private fun status(id: String): TileStatus = tileOf(id).status
    private fun phase(id: String): PreviewPhase? = (status(id) as? TileStatus.Live)?.phase

    private fun emit(event: GridEvent, to: FakeGridPlayer = player) {
        to.emit(event)
        settle()
    }

    private fun frame(id: String, surface: Surface = nowhere) {
        val tile = tileOf(id)
        emit(GridEvent.FrameDrawn(tile.key, attempt(id), surface, tile.entry.width ?: 1920, tile.entry.height ?: 1080))
    }

    private fun playing(id: String) {
        val tile = tileOf(id)
        emit(GridEvent.Tile(tile.key, WhepEvent.Playing(attempt(id), tile.entry.width ?: 1920, tile.entry.height ?: 1080)))
    }

    /** Draws the first frame of every tile that takes the turn, until no tile has it. */
    private fun fillPage(): Unit = repeat(17) {
        val holder = controller.state.value?.starting ?: return
        frame(state.tiles.single { it.key == holder }.entry.id)
    }

    /** Within one grid, each step starts from the state the step before left: nothing in between changed it, and no step ran inside another. */
    private fun assertChained(from: Int = 1) {
        for (i in maxOf(from, 1) until steps.size) {
            if (steps[i - 1].result.state.ended == null) assertSame(steps[i - 1].result.state, steps[i].before, "step $i")
        }
        assertTrue(maxDepth <= 1, "a step inside a step")
    }

    private fun ids(prefix: String, count: Int): Array<String> = (1..count).map { "$prefix$it" }.toTypedArray()

    @Test fun creatingTheControllerStartsNothing() {
        settle()
        assertTrue(players.isEmpty())
        assertTrue(readIds.isEmpty())
        assertTrue(timers.isEmpty())
        assertNull(controller.state.value)
        assertFalse(controller.viewGone.value)
        assertEquals(0, loggedIn.subscriptionCount.value)
        assertEquals(0, single.subscriptionCount.value)
        assertEquals(0, singleSound.subscriptionCount.value)
    }

    @Test fun oneViewReadEveryTenSecondsAndNoStreamList() {
        openGrid(entry("s1", online = false), entry("s2", accessible = false))
        assertEquals(listOf("v1"), readIds)
        advance(10_000)
        advance(10_000)

        assertEquals(listOf("v1", "v1", "v1"), readIds)
        assertTrue(requests.isEmpty())
        assertTrue(players.isEmpty())
        assertEquals(1, aliveTimers(GridMachine.READ_INTERVAL_MS).size)
    }

    @Test fun theNextReadIsTenSecondsAfterThePreviousOnesStep() {
        val first = CompletableDeferred<ViewDetail>()
        readAnswer = { first.await() }
        openGrid(entry("s1", online = false))
        advance(3_000)
        readAnswer = { view }
        first.complete(view)
        settle()

        val read = steps.single { it.input is GridInput.Read }
        assertEquals(0L, (read.input as GridInput.Read).startedAtMs)
        assertEquals(3_000L, read.atMs)
        val next = aliveTimers().single()
        assertEquals(GridMachine.READ_INTERVAL_MS, next.ms)
        assertEquals(13_000L, next.due)
        advance(9_999)
        assertEquals(1, readIds.size)
        advance(1)
        assertEquals(2, readIds.size)
    }

    // On Main.immediate the playback answers in place, inside the step that asked for it: its answer still waits for that step's effects.
    @Test fun inputsProducedByEffectsRunAfterTheStepThatProducedThem() {
        openGrid(entry("s1"))

        val asked = steps.indexOfFirst { step -> step.result.effects.any { it is GridEffect.Tile && it.effect is PreviewEffect.RequestPlayback } }
        val answered = steps.indexOfFirst { (it.input as? GridInput.Machine)?.input is PreviewInput.PlaybackIssued }
        assertTrue(asked in 0 until answered, "asked $asked, answered $answered")
        assertChained()
        assertEquals(1, maxDepth)
        assertEquals(1, player.played.size)
        // The asking step's effects all ran, its turn timer last, before the answer's step played the tile.
        assertTrue(trace.indexOf("delay ${GridMachine.START_TIMEOUT_MS}") in 0 until trace.indexOf("play ${key("s1")}"), "$trace")
    }

    @Test fun aLiveTileStartsWithAPlaybackOfItsOwnStream() {
        openGrid(entry("s1"))

        assertEquals(listOf("s1"), requests)
        val played = player.played.single()
        assertEquals(key("s1"), played.tile)
        assertEquals(attempt("s1"), played.attempt)
        assertEquals("pw1", password(played))
        assertEquals(listOf("background"), clientBuiltIn)
        assertEquals(PreviewPhase.Connecting(0), phase("s1"))
    }

    // A request whose call does not stop when cancelled answers after the tile asked again: only the newer playback reaches the player.
    @Test fun aLateAnswerToAnOlderRequestDoesNotReplaceThePlayback() {
        val calls = mutableListOf<Call<Playback>>()
        playbackAnswer = { id -> Call<Playback>(id).also { calls += it }.let { call -> withContext(NonCancellable) { call.await() } } }
        openGrid(*small("s1", "s2", "s3", "s4", "s5"))
        controller.showPage(1)
        settle()
        controller.showPage(0)
        settle()

        val older = calls.first { it.arg == "s1" }
        val newer = calls.last { it.arg == "s1" }
        assertNotSame(older, newer)
        newer.answer.complete(Playback("http://127.0.0.1:9/s1/whep", "web", "pw-new", "2026-12-14T12:00:00Z"))
        settle()
        older.answer.complete(Playback("http://127.0.0.1:9/s1/whep", "web", "pw-old", "2026-12-14T12:00:00Z"))
        settle()

        assertEquals(listOf("pw-new"), player.played.filter { it.tile == key("s1") }.map(::password))
        assertEquals(1, player.played.size)
    }

    // The turn's timer is not the tile's pending work: the playback's answer, and a restart, change the pending id after it is armed.
    @Test fun aStartTimerSurvivesTheTilesNextRequest() {
        openGrid(*small("s1", "s2", "s3"))
        assertEquals(listOf("s1"), requests)
        assertEquals(1, player.played.size)
        advance(2_999)
        assertEquals(listOf("s1"), requests)
        advance(1)
        assertEquals(listOf("s1", "s2"), requests)

        frame("s2")
        frame("s3")
        emit(GridEvent.Tile(key("s1"), WhepEvent.Lost(attempt("s1"), "lost")))
        advance(1_000)
        // s1 restarted in turn and its playback was issued at once; s2 loses its connection and waits behind it.
        assertEquals(listOf("s1", "s2", "s3", "s1"), requests)
        emit(GridEvent.Tile(key("s2"), WhepEvent.Lost(attempt("s2"), "lost")))
        advance(1_000)
        assertTrue(tileOf("s2").waiting)
        advance(1_999)
        assertEquals(4, requests.size)
        advance(1)
        assertEquals(listOf("s1", "s2", "s3", "s1", "s2"), requests)
    }

    @Test fun theSecondTileWaitsForTheFirstFrameOrThreeSeconds() {
        openGrid(*small("s1", "s2", "s3"))
        val k1 = key("s1")
        val a1 = attempt("s1")

        emit(GridEvent.FrameDrawn(k1, a1 - 1, nowhere, 756, 378))
        assertEquals(listOf("s1"), requests)
        emit(GridEvent.FrameDrawn(k1, a1, nowhere, 756, 378))
        assertEquals(listOf("s1", "s2"), requests)
        advance(2_999)
        assertEquals(listOf("s1", "s2"), requests)
        advance(1)
        assertEquals(listOf("s1", "s2", "s3"), requests)
    }

    @Test fun overloadAndNoDecoderNeverReachTheMachines() {
        openGrid(*small("s1", "s2"))
        frame("s1")
        val k1 = key("s1")
        val k2 = key("s2")

        val before = state
        emit(GridEvent.Tile(k1, WhepEvent.CannotDecode(attempt("s1"), "H.264", true)))
        assertFalse("stop $k1" in player.calls)
        assertEquals(PreviewPhase.Connecting(0), phase("s1"))
        assertEquals(before, state)

        emit(GridEvent.NoDecoder(k2, attempt("s2"), dropped = true))
        assertTrue("stop $k2" in player.calls)
        assertEquals(TileStatus.Paused, status("s2"))
        assertEquals(listOf("s2"), thumbRequests)
        assertTrue(steps.any { (it.input as? GridInput.NoDecoder)?.key == k2 })
    }

    @Test fun aRateBeyondTheBudgetPausesTheNewestTile() {
        openGrid(*fullHd("s1", "s2", "s3", "s4"))
        listOf("s1", "s2", "s3", "s4").forEach(::frame)
        listOf("s1", "s2", "s3", "s4").forEach(::playing)
        val k4 = key("s4")
        val before = player.calls.size

        val lines = TestLogger.capture { emit(GridEvent.Rate(key("s1"), attempt("s1"), 60)) }

        assertEquals(TileStatus.Paused, status("s4"))
        assertEquals(listOf("stop $k4", "reset"), player.calls.drop(before))
        assertTrue(lines.any { "GRID pause tile=$k4 reason=cost" in it && "budget=248832000" in it }, lines.joinToString("\n"))
    }

    @Test fun theWindowsSizeReachesTheGrid() {
        openGrid(entry("s1", online = false))
        val before = steps.count { it.input is GridInput.Single }

        single.tryEmit(SinglePreview("x", true, 1920, 1080))
        settle()
        assertEquals(1920, state.single.width)
        assertEquals(1080, state.single.height)
        assertEquals(before + 1, steps.count { it.input is GridInput.Single })

        single.tryEmit(SinglePreview("x", true, 1920, 1080))
        settle()
        assertEquals(before + 1, steps.count { it.input is GridInput.Single })
    }

    @Test fun theGridLetsGoOfItsConnectionsBeforeTheSinglePreviewOpens() {
        openGrid(*small("s1", "s2"))
        frame("s1")
        playing("s1")
        frame("s2")
        playing("s2")
        val first = player
        first.autoRelease = false
        val k1 = key("s1")
        val k2 = key("s2")

        controller.tap(k1)
        controller.window(k1)
        settle()
        val calls = first.calls
        assertTrue(calls.indexOf("release") > maxOf(calls.indexOf("stop $k1"), calls.indexOf("stop $k2")), "$calls")
        assertTrue(opened.isEmpty())

        val callback = assertNotNull(first.releaseCallback)
        callback()
        assertTrue(opened.isEmpty())
        settle()
        assertEquals(listOf("s1"), opened.map { it.id })
    }

    @Test fun aReleaseThatNeverCallsBackHoldsTheSinglePreviewBackOnlyForTheReleaseWait() {
        openGrid(*small("s1", "s2"))
        frame("s1")
        playing("s1")
        val first = player
        first.autoRelease = false
        val asked = requests.size
        val plays = first.played.size

        controller.tap(key("s1"))
        controller.window(key("s1"))
        settle()
        single.tryEmit(SinglePreview(null, false))
        settle()
        advance(ViewGridController.RELEASE_WAIT_MS - 1)
        assertTrue(opened.isEmpty())
        advance(1)
        assertEquals(listOf("s1"), opened.map { it.id })
        single.tryEmit(SinglePreview(null, false))
        settle()
        assertEquals(asked, requests.size)
        assertEquals(plays, first.played.size)

        // The late callback changes nothing.
        assertNotNull(first.releaseCallback).invoke()
        settle()
        assertEquals(1, opened.size)
        assertEquals(1, players.size)

        controller.setCovered(true)
        settle()
        assertEquals(asked, requests.size)
        controller.setCovered(false)
        settle()
        assertEquals(asked + 1, requests.size)
        assertEquals(2, players.size)
        assertEquals(1, first.releases)
    }

    // A failed hand-over: the single preview's full screen comes, shows its close message and goes, and no window ever plays.
    @Test fun theGridComesBackWhenTheFullScreenOverItGoes() {
        openGrid(*small("s1"))
        frame("s1")
        playing("s1")
        controller.tap(key("s1"))
        controller.window(key("s1"))
        settle()
        assertEquals(listOf("s1"), opened.map { it.id })
        val asked = requests.size
        val reads = readIds.size

        controller.setCovered(true)
        settle()
        assertFalse(state.active)
        advance(3_000)
        assertEquals(reads, readIds.size)
        controller.setCovered(false)
        settle()

        assertTrue(state.active)
        assertEquals(reads + 1, readIds.size)
        assertEquals(asked + 1, requests.size)
        assertEquals(2, players.size)
    }

    @Test fun aSinglePreviewThatCannotBeAskedToOpenClosesTheGrid() {
        openSingleAnswer = { throw IllegalStateException("no preview") }
        openGrid(*small("s1"))
        frame("s1")
        playing("s1")
        controller.tap(key("s1"))
        controller.window(key("s1"))
        settle()

        assertNull(controller.state.value)
        assertFalse(controller.viewGone.value)
        assertEquals(1, player.releases)
    }

    @Test fun aRecreationKeepsTheConnectionsAndStartsNothingTwice() {
        val a = surface()
        val b = surface()
        openGrid(*small("s1", "s2"))
        val k1 = key("s1")
        val k2 = key("s2")
        controller.attachSurface(k1, a)
        controller.attachSurface(k2, b)
        settle()
        frame("s1")
        val before = player.calls.size
        var releasedA = 0
        var releasedB = 0

        controller.detachSurface(k1, a) { releasedA++ }
        controller.detachSurface(k2, b) { releasedB++ }
        settle()
        controller.setForeground(true)
        controller.attachSurface(k1, surface())
        controller.attachSurface(k2, surface())
        settle()

        assertEquals(1, releasedA)
        assertEquals(1, releasedB)
        assertEquals(listOf("detach $k1", "detach $k2", "attach $k1", "attach $k2"), player.calls.drop(before))
        assertEquals(1, players.size)
    }

    @Test fun goingToTheBackgroundClosesEverythingAndComingBackConnectsAgain() {
        openGrid(*small("s1", "s2"))
        frame("s1")
        frame("s2")
        val first = player
        val k1 = key("s1")
        val k2 = key("s2")
        val reads = readIds.size

        controller.setForeground(false)
        settle()
        assertTrue(first.calls.containsAll(listOf("stop $k1", "stop $k2")))
        assertEquals(1, first.releases)
        assertEquals(0, first.collectors)
        advance(30_000)
        assertEquals(reads, readIds.size)
        assertTrue(aliveTimers().isEmpty())

        controller.setForeground(true)
        settle()
        assertEquals(reads + 1, readIds.size)
        assertEquals(2, players.size)
        assertEquals(key("s1"), player.played.single().tile)
    }

    // Until the player before has been released, at most for the release wait, the next one is not made: no connection overlaps it.
    @Test fun theNextPlayerWaitsForThePreviousOnesRelease() {
        openGrid(*small("s1", "s2", "s3", "s4"))
        fillPage()
        val first = player
        first.autoRelease = false
        controller.setForeground(false)
        settle()
        controller.setForeground(true)
        settle()
        assertEquals(1, players.size)
        assertEquals(5, requests.size)

        assertNotNull(first.releaseCallback).invoke()
        settle()
        assertEquals(2, players.size)
        fillPage()
        assertEquals(4, player.live.size)
        assertTrue(overLimit.isEmpty(), "$overLimit")

        val second = player
        second.autoRelease = false
        controller.setForeground(false)
        settle()
        controller.setForeground(true)
        settle()
        advance(ViewGridController.RELEASE_WAIT_MS - 1)
        assertEquals(2, players.size)
        advance(1)
        // Past the wait the next player is made, and the second one's four connections still count: 4 + 4 stays within 9.
        assertEquals(3, players.size)
        fillPage()
        assertEquals(4, player.live.size)
        assertEquals(8, maxConnections)
        assertNotNull(second.releaseCallback).invoke()
        settle()
        assertEquals(3, players.size)
        assertEquals(4, player.live.size)
        assertTrue(overLimit.isEmpty(), "$overLimit")
    }

    @Test fun eventsOfAReleasedPlayerAreDropped() {
        openGrid(*small("s1", "s2"))
        frame("s1")
        val old = player
        val k1 = key("s1")
        val a1 = attempt("s1")
        controller.setForeground(false)
        settle()
        controller.setForeground(true)
        settle()
        val fresh = player
        assertNotSame(old, fresh)
        val before = state
        val stepCount = steps.size
        val freshCalls = fresh.calls.toList()

        emit(GridEvent.Overloaded(0), to = old)
        emit(GridEvent.Tile(k1, WhepEvent.Playing(a1, 640, 360)), to = old)

        assertEquals(stepCount, steps.size)
        assertSame(before, state)
        assertEquals(freshCalls, fresh.calls)
    }

    @Test fun aNewGridIgnoresTheOldGridsLateAnswers() {
        val calls = mutableListOf<Call<Playback>>()
        playbackAnswer = { id -> Call<Playback>(id).also { calls += it }.let { call -> withContext(NonCancellable) { call.await() } } }
        openGrid(*small("s1"))
        val oldKey = key("s1")
        val lateRead = CompletableDeferred<ViewDetail>()
        readAnswer = { withContext(NonCancellable) { lateRead.await() } }
        advance(10_000)
        assertEquals(2, readIds.size)

        controller.close()
        settle()
        assertNull(controller.state.value)
        val ended = steps.last().result.state
        readAnswer = { view }
        playbackAnswer = { nextPlayback(it) }
        openGrid(*small("t1"), viewId = "v2", name = "Ćwiczenia")
        val stepCount = steps.size

        calls.single().answer.complete(nextPlayback("s1"))
        lateRead.complete(ViewDetail("v1", "Akcja Odra", streams = small("s1").toList()))
        settle()

        assertEquals(stepCount, steps.size)
        assertEquals("v2", state.viewId)
        assertEquals(listOf("t1"), state.tiles.map { it.entry.id })
        assertTrue(key("t1") > oldKey)
        assertTrue(state.usedId >= ended.usedId)
        assertEquals(listOf(key("t1")), players.flatMap { it.played }.map { it.tile })
    }

    @Test fun aThumbnailForATileNoLongerPausedIsDropped() {
        val calls = mutableListOf<Call<ByteArray?>>()
        thumbAnswer = { id -> Call<ByteArray?>(id).also { calls += it }.await() }
        openGrid(*fullHd("s1", "s2", "s3", "s4", "s5"), perPage = 9)
        fillPage()
        assertEquals(TileStatus.Paused, status("s5"))
        controller.tap(key("s5"))
        settle()
        assertEquals(TileStatus.Paused, status("s1"))
        assertEquals(listOf("s5", "s1"), calls.map { it.arg })

        calls[0].answer.complete(byteArrayOf(5))
        calls[1].answer.complete(byteArrayOf(1))
        settle()

        assertEquals(setOf(key("s1")), controller.thumbnails.value.keys)
    }

    @Test fun aThumbnailFailureOfAnyKindIsDropped() {
        val failures = listOf(
            ViewerApiError.Unauthorized(), ViewerApiError.AccountBlocked(), ViewerApiError.NoAccess(), ViewerApiError.StreamNotFound(),
            ViewerApiError.Network(IOException("reset")), ViewerApiError.Unexpected(500, "internal_error"), IllegalStateException("parse")
        )
        failures.forEach { failure ->
            thumbAnswer = { throw failure }
            openGrid(*small("s1", "s2"))
            frame("s1")
            emit(GridEvent.NoDecoder(key("s2"), attempt("s2"), dropped = true))
            assertEquals(TileStatus.Paused, status("s2"), "$failure")
            assertTrue(controller.thumbnails.value.isEmpty(), "$failure")
        }
        thumbAnswer = { null }
        openGrid(*small("s1", "s2"))
        frame("s1")
        emit(GridEvent.NoDecoder(key("s2"), attempt("s2"), dropped = true))
        assertTrue(controller.thumbnails.value.isEmpty())
        assertEquals(failures.size + 1, thumbRequests.size)
    }

    @Test fun aReadFailureKeepsTheGridAndOnly404ClosesIt() {
        openGrid(entry("s1", online = false))
        readAnswer = { throw ViewerApiError.Network(IOException("down")) }
        repeat(5) { advance(10_000) }
        assertNotNull(controller.state.value)
        assertEquals(6, readIds.size)

        readAnswer = { throw ViewerApiError.Unexpected(404, "") }
        advance(10_000)
        readAnswer = { throw IllegalStateException("parse") }
        advance(10_000)
        assertNotNull(controller.state.value)
        val failed = steps.last { it.input is GridInput.ReadFailed }.input as GridInput.ReadFailed
        assertEquals(0, (failed.error as ViewerApiError.Unexpected).status)

        readAnswer = { throw ViewerApiError.Unexpected(404, "view_not_found") }
        advance(10_000)
        assertNull(controller.state.value)
        assertTrue(controller.viewGone.value)
        controller.consumeViewGone()
        settle()
        assertFalse(controller.viewGone.value)
    }

    @Test fun aLogoutClosesTheGridWithoutAMessage() {
        openGrid(*small("s1"))
        loggedIn.value = false
        settle()

        assertNull(controller.state.value)
        assertFalse(controller.viewGone.value)
        assertEquals(1, player.releases)
    }

    @Test fun aStreamPlayingInTheWindowIsNotConnectedTwice() {
        single.tryEmit(SinglePreview("s1", true, 1280, 720))
        openGrid(*small("s1", "s2"))

        assertEquals(TileStatus.InWindow, status("s1"))
        assertEquals(listOf("s2"), requests)
    }

    @Test fun aSurfaceWithoutAPlayerIsReleasedAtOnce() {
        openGrid(entry("s1", online = false))
        var released = 0
        val s = surface()
        controller.attachSurface(key("s1"), s)
        controller.detachSurface(key("s1"), s) { released++ }
        settle()
        assertEquals(1, released)

        controller.close()
        settle()
        controller.detachSurface(1, surface()) { released++ }
        settle()
        assertEquals(2, released)
        assertTrue(players.isEmpty())
    }

    @Test fun aFailureInsideTheGridClosesOnlyTheGrid() {
        brokenSound = CompletableDeferred(Unit)
        openGrid(*small("s1"))

        assertNull(controller.state.value)
        assertFalse(controller.viewGone.value)
        assertTrue(opened.isEmpty())
        assertTrue(aliveTimers().isEmpty())
        assertTrue(players.all { it.releases == 1 })

        openGrid(*small("s2"))
        assertEquals("s2", requests.last())
        assertEquals(key("s2"), players.last().played.single().tile)
    }

    // A failure that comes from a grid already closed, through work that does not stop when cancelled, leaves the open grid alone.
    @Test fun aLateFailureOfAClosedGridLeavesTheOpenOneAlone() {
        val gate = CompletableDeferred<Unit>()
        brokenSound = gate
        openGrid(*small("s1"))
        controller.close()
        settle()
        openGrid(*small("t1"), viewId = "v2", name = "Ćwiczenia")

        val lines = TestLogger.capture {
            gate.complete(Unit)
            settle()
        }

        assertEquals("v2", state.viewId)
        assertTrue(lines.any { "IllegalStateException" in it })
        assertTrue(lines.none { "a broken flow" in it }, "$lines")
    }

    @Test fun aPlaybackThatFailsInAnUnknownWayIsAFailedRequestAndLogsNoMessage() {
        playbackAnswer = { throw IllegalStateException("http://127.0.0.1:9/s1/whep") }
        val lines = TestLogger.capture { openGrid(*small("s1")) }

        assertNotNull(controller.state.value)
        val failed = steps.last { (it.input as? GridInput.Machine)?.input is PreviewInput.PlaybackFailed }.input as GridInput.Machine
        assertEquals(0, ((failed.input as PreviewInput.PlaybackFailed).error as ViewerApiError.Unexpected).status)
        assertEquals(PreviewPhase.Reconnecting(1, 1_000), phase("s1"))
        assertTrue(lines.any { "IllegalStateException" in it })
        assertTrue(lines.none { "127.0.0.1" in it }, "$lines")
    }

    @Test fun aPlayerThatCannotBeMadeFailsItsTileAndTheNextStartTriesAgain() {
        playerFails = true
        openGrid(*small("s1", "s2"))

        assertEquals(TileStatus.Failed(CloseMessage.PlayerUnavailable), status("s1"))
        assertEquals(TileStatus.Failed(CloseMessage.PlayerUnavailable), status("s2"))
        assertNotNull(controller.state.value)
        playerFails = false
        controller.tap(key("s1"))
        settle()
        assertEquals(key("s1"), player.played.single().tile)
    }

    @Test fun everyEventOfThePlayerReachesTheMachineAsTheSinglePreviewMapsIt() {
        val s = surface()
        val table: List<Pair<(Long, Long) -> GridEvent, (Long, Long) -> GridInput?>> = listOf(
            { k: Long, a: Long -> GridEvent.Tile(k, WhepEvent.Playing(a, 640, 360)) } to { k: Long, a: Long -> GridInput.Playing(k, a, 640, 360) },
            { k: Long, a: Long -> GridEvent.Tile(k, WhepEvent.AudioReceived(a)) } to { k: Long, a: Long -> GridInput.AudioReceived(k, a) },
            { k: Long, a: Long -> GridEvent.Tile(k, WhepEvent.Lost(a, "lost")) } to { k: Long, a: Long -> GridInput.Machine(k, PreviewInput.Lost(a)) },
            { k: Long, a: Long -> GridEvent.Tile(k, WhepEvent.Rejected(a, 404, false)) } to
                { k: Long, a: Long -> GridInput.Machine(k, PreviewInput.WhepRejected(a, 404, false)) },
            { k: Long, a: Long -> GridEvent.Tile(k, WhepEvent.CannotDecode(a, "H.265", false)) } to
                { k: Long, a: Long -> GridInput.Machine(k, PreviewInput.CannotDecode(a, "H.265", false)) },
            { k: Long, a: Long -> GridEvent.Tile(k, WhepEvent.Unavailable(a, "factory")) } to { k: Long, a: Long -> GridInput.Machine(k, PreviewInput.Unavailable(a)) },
            { k: Long, a: Long -> GridEvent.FrameDrawn(k, a, s, 640, 360) } to { k: Long, a: Long -> GridInput.FrameDrawn(k, a, 640, 360) },
            { k: Long, a: Long -> GridEvent.NoDecoder(k, a, dropped = true) } to { k: Long, a: Long -> GridInput.NoDecoder(k, a, dropped = true) },
            { k: Long, a: Long -> GridEvent.NoDecoder(k, a, dropped = false) } to { k: Long, a: Long -> GridInput.NoDecoder(k, a, dropped = false) },
            { k: Long, a: Long -> GridEvent.Rate(k, a, 50) } to { k: Long, a: Long -> GridInput.Rate(k, a, 50) },
            { _: Long, _: Long -> GridEvent.Overloaded(0) } to { _: Long, _: Long -> GridInput.Overloaded(0) },
            { k: Long, a: Long -> GridEvent.Tile(k, WhepEvent.Answered(a, WhepMedia("H.264", false))) } to { _: Long, _: Long -> null },
            { k: Long, a: Long -> GridEvent.Tile(k, WhepEvent.CannotDecode(a, "H.264", true)) } to
                { k: Long, a: Long -> GridInput.Machine(k, PreviewInput.CannotDecode(a, "H.264", true)) }
        )
        table.forEach { (event, expected) ->
            openGrid(*small("s1"))
            val k = key("s1")
            val a = attempt("s1")
            val stepCount = steps.size
            emit(event(k, a))
            assertEquals(listOfNotNull(expected(k, a)), steps.drop(stepCount).map { it.input }, "${event(k, a)}")
        }
    }

    @Test fun aPlaybackThatHangsFailsAfterItsTimeoutAndHoldsNoTileBack() {
        playbackAnswer = { id -> if (id == "s1") withContext(NonCancellable) { awaitCancellation() } else nextPlayback(id) }
        openGrid(*small("s1", "s2"))
        advance(3_000)
        assertEquals(listOf("s1", "s2"), requests)

        advance(ViewGridController.PLAYBACK_TIMEOUT_MS - 3_000)
        val failed = steps.last { (it.input as? GridInput.Machine)?.input is PreviewInput.PlaybackFailed }.input as GridInput.Machine
        assertTrue((failed.input as PreviewInput.PlaybackFailed).error is ViewerApiError.Network)
        assertEquals(PreviewPhase.Reconnecting(1, 1_000), phase("s1"))
    }

    @Test fun theEndLeavesNoJobPlayerOrTimerBehind() {
        val calls = mutableListOf<Call<Playback>>()
        playbackAnswer = { id -> if (id == "s2") Call<Playback>(id).also { calls += it }.await() else nextPlayback(id) }
        val thumbs = mutableListOf<Call<ByteArray?>>()
        thumbAnswer = { id -> Call<ByteArray?>(id).also { thumbs += it }.await() }
        openGrid(*fullHd("s1", "s2", "s3", "s4", "s5"), perPage = 9)
        frame("s1")
        playing("s1")
        advance(3_000)
        frame("s3")
        frame("s4")
        assertEquals(TileStatus.Paused, status("s5"))
        assertEquals(1, calls.size)
        assertEquals(1, thumbs.size)
        assertTrue(aliveTimers().isNotEmpty())
        val p = player

        controller.close()
        settle()

        assertNull(controller.state.value)
        assertEquals(emptyList(), aliveTimers().map { it.ms })
        assertTrue(calls.single().cancelled)
        assertTrue(thumbs.single().cancelled)
        assertEquals(1, p.releases)
        assertEquals(0, p.collectors)
        assertEquals(0, loggedIn.subscriptionCount.value)
        assertEquals(0, single.subscriptionCount.value)
        assertEquals(0, singleSound.subscriptionCount.value)
        assertTrue(controller.thumbnails.value.isEmpty())
    }

    @Test fun aReleaseThatNeverCallsBackLeavesOnlyItsBoundedWait() {
        openGrid(*small("s1"))
        frame("s1")
        player.autoRelease = false
        controller.close()
        settle()

        assertEquals(listOf(ViewGridController.RELEASE_WAIT_MS), aliveTimers().map { it.ms })
        advance(ViewGridController.RELEASE_WAIT_MS)
        assertTrue(aliveTimers().isEmpty())
    }

    @Test fun aPlayerIsNeverReleasedTwice() {
        openGrid(*small("s1"))
        frame("s1")
        player.autoRelease = false
        controller.setForeground(false)
        settle()
        controller.close()
        settle()

        assertEquals(1, player.releases)
    }

    @Test fun aWaitingTilesTimerIsNotArmedAgain() {
        playbackAnswer = { id -> if (id == "s2") awaitCancellation() else nextPlayback(id) }
        openGrid(*small("s1", "s2"))
        frame("s1")
        playing("s1")
        val watch = timers.last()
        assertEquals(PreviewMachine.CONNECTED_FOR_MS, watch.ms)
        emit(GridEvent.Tile(key("s1"), WhepEvent.Lost(attempt("s1"), "lost")))
        assertEquals(PreviewPhase.Reconnecting(1, 1_000), phase("s1"))
        assertTrue(watch.cancelled)

        advance(1_000)
        assertTrue(tileOf("s1").waiting)
        assertTrue(aliveTimers(1_000).isEmpty())
        assertEquals(1, timers.count { it.ms == 1_000L })
        advance(2_000)
        assertEquals(listOf("s1", "s2", "s1"), requests)
    }

    // Ruling: never more tiles connected than one page holds. The old page's connections stop in the step that starts the new page.
    @Test fun theConnectionsNeverOutnumberThePageAcrossPageChanges() {
        openGrid(*small(*ids("s", 12)), perPage = 4)
        fillPage()
        assertEquals(4, player.live.size)
        listOf(1, 2, 0).forEach { page ->
            controller.showPage(page)
            settle()
            fillPage()
            assertEquals(4, player.live.size)
        }
        controller.setPerPage(9)
        settle()
        fillPage()
        assertEquals(9, player.live.size)
        controller.showPage(1)
        settle()
        fillPage()
        controller.setPerPage(4)
        settle()
        fillPage()
        assertEquals(4, player.live.size)
        player.autoRelease = false
        val first = player
        controller.setForeground(false)
        settle()
        controller.setForeground(true)
        settle()
        assertNotNull(first.releaseCallback).invoke()
        settle()
        fillPage()

        assertTrue(overLimit.isEmpty(), "$overLimit")
        assertEquals(9, maxConnections)
    }

    @Test fun aPageLargerThanNineTilesNeverConnectsMoreThanNine() {
        openGrid(*small(*ids("s", 16)), perPage = 16)
        val lines = TestLogger.capture { fillPage() }

        assertEquals(9, player.live.size)
        assertEquals(9, maxConnections)
        (10..16).forEach { id ->
            assertEquals(PreviewPhase.Reconnecting(1, 1_000), phase("s$id"), "s$id")
            assertTrue(steps.any { (it.input as? GridInput.Machine)?.let { m -> m.key == key("s$id") && m.input is PreviewInput.Lost } == true })
        }
        assertTrue(lines.any { "GRID refused" in it })
        advance(30_000)
        assertEquals(9, maxConnections)
        assertTrue(overLimit.isEmpty(), "$overLimit")
    }

    // The review's sequence: nine tiles connected on a tablet page, the grid goes to the background, the release hangs, and the grid comes
    // back at 5 s, past the release wait. The nine connections that may still be alive keep every new one out; the tiles retry on the
    // machine's back-off and connect once the release calls back.
    @Test fun aTabletPageNeverHasMoreThanNineConnectionsWhileAReleaseHangs() {
        openGrid(*small(*ids("s", 9)), perPage = 9)
        fillPage()
        assertEquals(9, player.live.size)
        val first = player
        first.autoRelease = false
        controller.setForeground(false)
        settle()
        advance(5_000)
        val asked = requests.size

        controller.setForeground(true)
        settle()
        assertEquals(1, players.size)
        assertTrue(phase("s1") is PreviewPhase.Reconnecting)
        advance(60_000)
        assertEquals(1, players.size)
        val retries = requests.size - asked
        assertTrue(retries in 9..90, "$retries playback requests in 60 s")
        (1..9).forEach { assertEquals(10_000L, (phase("s$it") as? PreviewPhase.Reconnecting)?.delayMs, "s$it") }

        assertNotNull(first.releaseCallback).invoke()
        settle()
        repeat(4) {
            advance(10_000)
            fillPage()
        }
        assertEquals(2, players.size)
        assertEquals(9, player.live.size)
        assertEquals(9, maxConnections)
        assertTrue(overLimit.isEmpty(), "$overLimit")
    }

    // A surface the releasing player still holds is not given to the next player before the release calls back.
    @Test fun aSurfaceStillHeldByAReleasingPlayerWaitsForItsRelease() {
        openGrid(*small("s1"))
        val s = surface()
        controller.attachSurface(key("s1"), s)
        settle()
        frame("s1")
        val first = player
        first.autoRelease = false
        controller.setForeground(false)
        settle()
        advance(ViewGridController.RELEASE_WAIT_MS)
        controller.setForeground(true)
        settle()

        val second = player
        assertNotSame(first, second)
        assertEquals(1, second.live.size)
        assertFalse(s in second.held)
        assertNotNull(first.releaseCallback).invoke()
        settle()
        assertTrue(s in second.held)
        assertTrue(overLimit.isEmpty(), "$overLimit")
    }

    // Surfaces reach the player only for the page shown: a swipe's next page waits, and the player lets go of the page left before it
    // gets the next one, so it never holds two pages.
    @Test fun onlyTheShownPagesSurfacesReachThePlayer() {
        openGrid(*small(*ids("s", 12)), perPage = 9)
        fillPage()
        val first = (1..9).associate { key("s$it") to surface() }
        first.forEach { (k, s) -> controller.attachSurface(k, s) }
        settle()
        assertEquals(first.values.toSet(), player.held)
        val second = (10..12).associate { key("s$it") to surface() }
        second.forEach { (k, s) -> controller.attachSurface(k, s) }
        settle()
        assertEquals(first.values.toSet(), player.held)

        player.autoDetach = false
        controller.showPage(1)
        settle()
        assertEquals(first.values.toSet(), player.held)
        var released = 0
        first.forEach { (k, s) -> controller.detachSurface(k, s) { released++ } }
        settle()
        assertEquals(0, released)
        assertEquals(9, player.detachCallbacks.size)

        player.detachCallbacks.toList().forEach { it() }
        settle()
        assertEquals(9, released)
        assertEquals(second.values.toSet(), player.held)
        assertTrue(controller.drawnSurfaces.value.isEmpty())
        assertEquals(9, maxSurfaces)
        assertTrue(overLimit.isEmpty(), "$overLimit")

        // Back: the screen attaches page one's tiles again. While the player lets go of page two's three, it gets six of them: never more
        // than a page's worth at once.
        player.detachCallbacks.clear()
        val again = (1..9).associate { key("s$it") to surface() }
        again.forEach { (k, s) -> controller.attachSurface(k, s) }
        controller.showPage(0)
        settle()
        assertEquals(9, player.held.size)
        assertTrue(player.held.containsAll(second.values))
        player.detachCallbacks.toList().forEach { it() }
        settle()
        assertEquals(again.values.toSet(), player.held)
        assertTrue(overLimit.isEmpty(), "$overLimit")
    }

    // Re-review R1: a surface the player has, attached again under another tile, leaves its old tile first; only after that detach's
    // callback does the player get it under the new tile, so it never draws the old tile into it nor holds it twice.
    @Test fun aSurfaceAttachedAgainUnderAnotherTileLeavesItsOldTileFirst() {
        openGrid(*small("s1", "s2", "s3"))
        fillPage()
        val s = surface()
        controller.attachSurface(key("s1"), s)
        settle()
        assertEquals(setOf(s), player.held)
        player.autoDetach = false
        player.calls.clear()
        controller.attachSurface(key("s2"), s)
        controller.attachSurface(key("s3"), s)
        settle()
        assertEquals(listOf("detach ${key("s1")}"), player.calls)
        player.detachCallbacks.single()()
        settle()
        assertEquals(listOf("detach ${key("s1")}", "attach ${key("s3")}"), player.calls)
        assertEquals(setOf(s), player.held)
        var released = 0
        player.autoDetach = true
        controller.detachSurface(key("s3"), s) { released++ }
        settle()
        assertEquals("detach ${key("s3")}", player.calls.last())
        assertEquals(1, released)
        assertTrue(overLimit.isEmpty(), "$overLimit")
    }

    // Ruling: sound plays from one source. A tile's sound mutes the floating window; the window's sound mutes the grid.
    @Test fun soundPlaysFromOneSource() {
        openGrid(*small("s1"))
        frame("s1")
        playing("s1")
        val k1 = key("s1")
        emit(GridEvent.Tile(k1, WhepEvent.AudioReceived(attempt("s1"))))

        controller.soundTap(k1)
        settle()
        assertEquals("sound $k1", player.calls.last())
        assertEquals(1, muted)

        singleSound.value = true
        settle()
        assertNull(state.sound)
        assertEquals("sound null", player.calls.last())
        assertEquals(1, muted)
    }

    @Test fun theFirstFrameOfAnAttemptCountsOnceThoughEverySurfaceReportsIt() {
        openGrid(*small("s1", "s2"))
        val a = surface()
        val b = surface()
        val k1 = key("s1")
        controller.attachSurface(k1, a)
        controller.attachSurface(k1, b)
        settle()
        val a1 = attempt("s1")

        val lines = TestLogger.capture {
            emit(GridEvent.FrameDrawn(k1, a1, a, 756, 378))
            val after = state
            val stepCount = steps.size
            emit(GridEvent.FrameDrawn(k1, a1, b, 756, 378))
            assertEquals(after, state)
            assertEquals(stepCount + 1, steps.size)
            assertTrue(steps.last().result.effects.isEmpty())
        }

        assertEquals(setOf(a, b), controller.drawnSurfaces.value)
        assertEquals(listOf("s1", "s2"), requests)
        assertEquals(1, lines.count { "GRID frame tile=$k1 " in it })
    }

    @Test fun aFailedSurfaceIsForgottenUntilItIsAttachedAgain() {
        openGrid(*small("s1"))
        val s = surface()
        val k1 = key("s1")
        controller.attachSurface(k1, s)
        settle()

        emit(GridEvent.Tile(k1, WhepEvent.SurfaceFailed(attempt("s1"), s, "render thread failed")))
        assertEquals(setOf(s), controller.failedSurfaces.value)
        controller.setForeground(false)
        settle()
        controller.setForeground(true)
        settle()
        assertFalse("attach $k1" in player.calls)

        controller.attachSurface(k1, s)
        settle()
        assertTrue(controller.failedSurfaces.value.isEmpty())
        assertEquals(listOf("attach $k1"), player.calls.filter { it.startsWith("attach") })
    }

    // The player calls back on its own threads; the host's callback runs later on the controller's thread, never inside the player.
    @Test fun theCallbacksOfThePlayerComeBackOnTheControllersThread() {
        openGrid(*small("s1"))
        val s = surface()
        controller.attachSurface(key("s1"), s)
        settle()
        player.autoDetach = false
        var released = 0

        controller.detachSurface(key("s1"), s) { released++ }
        settle()
        val callback = player.detachCallbacks.single()
        callback()
        assertEquals(0, released)
        settle()
        assertEquals(1, released)
    }

    // A surface given to a player that is being released goes back through that player: only its callback says the surface is free. Once
    // the release has called back, no player holds it, and nothing is kept of it.
    @Test fun aSurfaceOfAReleasingPlayerIsLetGoThroughThatPlayer() {
        openGrid(*small("s1"))
        val s = surface()
        val t = surface()
        controller.attachSurface(key("s1"), s)
        controller.attachSurface(key("s1"), t)
        settle()
        val first = player
        first.autoDetach = false
        first.autoRelease = false
        controller.close()
        settle()
        var released = 0

        controller.detachSurface(1, s) { released++ }
        settle()
        assertEquals(0, released)
        first.detachCallbacks.single().invoke()
        settle()
        assertEquals(1, released)

        assertNotNull(first.releaseCallback).invoke()
        settle()
        val detaches = first.calls.count { it.startsWith("detach") }
        controller.detachSurface(1, t) { released++ }
        settle()
        assertEquals(2, released)
        assertEquals(detaches, first.calls.count { it.startsWith("detach") })
    }

    @Test fun aRestartedTilesThumbnailIsDropped() {
        openGrid(*small("s1", "s2"))
        frame("s1")
        emit(GridEvent.NoDecoder(key("s2"), attempt("s2"), dropped = true))
        assertEquals(setOf(key("s2")), controller.thumbnails.value.keys)

        controller.tap(key("s2"))
        settle()
        assertTrue(phase("s2") is PreviewPhase.Connecting)
        assertFalse(key("s2") in controller.thumbnails.value)
    }

    @Test fun noInputIsLostOrReordered() {
        openGrid(*small(*ids("s", 6)))
        val k1 = key("s1")
        val first = steps.size

        controller.soundTap(k1)
        controller.showPage(1)
        controller.setPerPage(9)
        controller.showPage(0)
        controller.setCovered(true)
        controller.setCovered(false)
        settle()

        val asked = listOf(GridInput.SoundTap(k1), GridInput.Page(1), GridInput.PerPage(9), GridInput.Page(0), GridInput.Covered(true), GridInput.Covered(false))
        assertEquals(asked, steps.drop(first).map { it.input }.filter { it in asked })
        assertChained()
    }

    @Test fun theGridLogsItsEventsWithoutAnythingOfTheViewOrTheSession() {
        val lines = TestLogger.capture {
            thumbAnswer = { throw ViewerApiError.Network(IOException("sx-72")) }
            openGrid(entry("sx-71", 756, 378, 15.0), entry("sx-72", 756, 378, 15.0), entry("sx-73", online = false), viewId = "vw-93")
            frame("sx-71")
            playing("sx-71")
            controller.tap(key("sx-71"))
            emit(GridEvent.NoDecoder(key("sx-72"), attempt("sx-72"), dropped = true))
            emit(GridEvent.Overloaded(state.window))
            controller.setPerPage(9)
            controller.setForeground(false)
            controller.setForeground(true)
            settle()
            readAnswer = { throw ViewerApiError.Unexpected(404, "view_not_found") }
            advance(10_000)
        }

        val events = listOf("GRID open", "GRID start", "GRID frame", "GRID pause", "GRID limit", "GRID fuse", "GRID page", "GRID active", "GRID end")
        (events + "GRID enlarged").forEach { event -> assertTrue(lines.any { event in it }, "$event missing in:\n${lines.joinToString("\n")}") }
        listOf("vw-93", "Akcja", "sx-7", "Dron", "pw1", "127.0.0.1", "/whep").forEach { word ->
            lines.forEach { assertFalse(word in it, "$word in: $it") }
        }
    }

    // Spec 10.4: a tap on a playing tile enlarges it in the grid on its connection; nothing reaches the player and no playback is asked
    // for, nor when it goes back into the grid.
    @Test fun aTapEnlargesAPlayingTileWithoutTouchingAnyConnection() {
        openGrid(*small("s1", "s2"))
        frame("s1")
        playing("s1")
        frame("s2")
        playing("s2")
        val calls = player.calls.toList()
        val asked = requests.size

        controller.tap(key("s1"))
        settle()
        assertEquals(key("s1"), state.enlarged)
        controller.tap(key("s2"))
        settle()
        assertEquals(key("s1"), state.enlarged)
        controller.back()
        settle()
        assertNull(state.enlarged)

        assertEquals(calls, player.calls)
        assertEquals(asked, requests.size)
        assertEquals(1, players.size)
        assertTrue(phase("s1") is PreviewPhase.Playing && phase("s2") is PreviewPhase.Playing)
    }

    // "Window": once the player is released, the single preview is asked into its window, and the screen is told to leave for it, once.
    @Test fun windowButtonOpensTheSinglePreviewInItsWindowAndTheScreenLeavesForIt() {
        openGrid(*small("s1", "s2"))
        frame("s1")
        playing("s1")
        controller.tap(key("s1"))
        controller.window(key("s1"))
        settle()
        assertEquals(listOf("s1"), opened.map { it.id })
        assertTrue(controller.windowAsked.value)

        controller.consumeWindowAsked()
        settle()
        assertFalse(controller.windowAsked.value)
        controller.shrink()
        settle()
        assertNull(state.enlarged)
    }

    // The window could not be asked for: the single preview shows that on its full screen, over the grid; the app stays.
    @Test fun aWindowThatCannotBeAskedForKeepsTheAppWhereItIs() {
        openSingleAnswer = { opened += it; false }
        openGrid(*small("s1"))
        frame("s1")
        playing("s1")
        controller.tap(key("s1"))
        controller.window(key("s1"))
        settle()
        assertEquals(listOf("s1"), opened.map { it.id })
        assertFalse(controller.windowAsked.value)
    }

    // Home during the release: the window opens over the other app, and the app is not sent away again when the user comes back.
    @Test fun aWindowAskedForWhileTheAppIsAwaySendsTheScreenNowhere() {
        openGrid(*small("s1"))
        frame("s1")
        playing("s1")
        val first = player
        first.autoRelease = false
        controller.tap(key("s1"))
        controller.window(key("s1"))
        settle()
        controller.setForeground(false)
        settle()
        assertNotNull(first.releaseCallback).invoke()
        settle()
        assertEquals(listOf("s1"), opened.map { it.id })
        assertFalse(controller.windowAsked.value)
        // Review M1: the window opens over the other app; back in the app the tile is in the grid, not enlarged.
        single.tryEmit(SinglePreview("s1", true, 1920, 1080))
        settle()
        assertNull(state.enlarged)
        assertEquals(TileStatus.InWindow, status("s1"))
    }

    @Test fun aGridThatEndsSendsTheScreenNowhere() {
        openGrid(*small("s1"))
        frame("s1")
        playing("s1")
        controller.tap(key("s1"))
        controller.window(key("s1"))
        settle()
        assertTrue(controller.windowAsked.value)
        controller.close()
        settle()
        assertFalse(controller.windowAsked.value)
    }

    // Final review A.M4: "Window" hands over and the app goes away; the single preview opens on full screen and moves to the window while
    // the screen sends nothing. Back in the app, the grid reads and connects again.
    @Test fun aHandOverThatEndsWhileTheAppIsAwayLeavesTheGridWorking() {
        openGrid(*small("s1", "s2"))
        frame("s1")
        playing("s1")
        controller.tap(key("s1"))
        controller.window(key("s1"))
        settle()
        controller.setForeground(false)
        settle()
        assertEquals(listOf("s1"), opened.map { it.id })
        single.tryEmit(SinglePreview("s1", false, fullScreen = true))
        settle()
        single.tryEmit(SinglePreview("s1", true, 1920, 1080))
        settle()
        val reads = readIds.size

        controller.setForeground(true)
        settle()
        assertTrue(state.active)
        assertEquals(reads + 1, readIds.size)
        assertEquals(TileStatus.InWindow, status("s1"))
        assertEquals("s2", requests.last())
    }

    // Final review A.M3: the floating window's full-screen button over the grid: the window's stream comes back to its tile, which does not
    // start; the grid lets go in the same step.
    @Test fun theSinglePreviewGoingToFullScreenStartsNothingInTheGrid() {
        single.tryEmit(SinglePreview("s1", true, 1280, 720))
        openGrid(*small("s1", "s2"))
        frame("s2")
        val asked = requests.size

        single.tryEmit(SinglePreview("s1", false, 1280, 720, fullScreen = true))
        settle()
        assertEquals(asked, requests.size)
        assertFalse(state.active)
        assertEquals(1, player.releases)
    }

    // Final review A.M5: back on screen after a while, the grid asks for no stream before the read that follows; a stream that stopped
    // meanwhile is not asked for.
    @Test fun aGridBackOnScreenAsksOnlyForWhatTheFreshReadShowsLive() {
        openGrid(*small("s1", "s2"))
        frame("s1")
        frame("s2")
        controller.setForeground(false)
        settle()
        view = ViewDetail("v1", "Akcja Odra", streams = listOf(entry("s1", online = false), *small("s2")))
        val asked = requests.size

        controller.setForeground(true)
        settle()
        assertEquals(listOf("s2"), requests.drop(asked))
    }

    // Final review A.M5: a read sent before the grid went away is not the fresh one; its late answer starts nothing.
    @Test fun aReadSentBeforeTheGridWentAwayStartsNothingWhenItAnswersLate() {
        openGrid(*small("s1", "s2"))
        frame("s1")
        frame("s2")
        val old = CompletableDeferred<ViewDetail>()
        readAnswer = { withContext(NonCancellable) { old.await() } }
        val sent = readIds.size
        advance(GridMachine.READ_INTERVAL_MS)
        assertEquals(sent + 1, readIds.size)
        controller.setForeground(false)
        settle()
        val fresh = CompletableDeferred<ViewDetail>()
        readAnswer = { withContext(NonCancellable) { fresh.await() } }
        val asked = requests.size

        controller.setForeground(true)
        settle()
        old.complete(ViewDetail("v1", "Akcja Odra", streams = small("s1", "s2").toList()))
        settle()
        assertEquals(emptyList<String>(), requests.drop(asked))
        fresh.complete(ViewDetail("v1", "Akcja Odra", streams = listOf(entry("s1", online = false), *small("s2"))))
        settle()
        assertEquals(listOf("s2"), requests.drop(asked))
    }

    // Final review A.M8: a tile that cannot show a picture (offline, no access, failed) gets no surface on the player, so no renderer; it
    // gets one once it can start again.
    @Test fun onlyTilesThatCanShowAPictureGetTheirSurfaces() {
        val unsupported = Playback("http://media_1.example:8889/x/whep", "web", "pw", "2026-12-14T12:00:00Z")
        playbackAnswer = { id -> if (id == "s4") unsupported else nextPlayback(id) }
        openGrid(entry("s1"), entry("s2", online = false), entry("s3", accessible = false), entry("s4"))
        frame("s1")
        assertTrue(status("s4") is TileStatus.Failed)
        val surfaces = listOf("s1", "s2", "s3", "s4").associateWith { surface() }
        surfaces.forEach { (id, s) -> controller.attachSurface(key(id), s) }
        settle()
        assertEquals(setOf(surfaces.getValue("s1")), player.held)

        view = ViewDetail("v1", "Akcja Odra", streams = listOf(entry("s1"), entry("s2"), entry("s3", accessible = false), entry("s4")))
        advance(10_000)
        assertTrue(surfaces.getValue("s2") in player.held)
        assertFalse(surfaces.getValue("s3") in player.held)
        assertFalse(surfaces.getValue("s4") in player.held)
        playbackAnswer = { nextPlayback(it) }
        controller.tap(key("s4"))
        settle()
        assertTrue(surfaces.getValue("s4") in player.held)
    }

    /**
     * A long seeded run of everything the screen, the server and the player can do. After every action: each step starts from the previous
     * one's state, no step runs inside another, and the published state is the last step's. Every `play` and attach checks the device's
     * bound (the fake). With [holdReleases], players' releases are held back at random: some call back late, some never.
     */
    private fun seededRun(seed: Long, holdReleases: Boolean) {
        val random = Random(seed)
        val ids = ids("s", 12)
        fun entries(): List<ViewStreamEntry> = ids.filter { random.nextInt(5) != 0 }.map { id ->
            when (random.nextInt(10)) {
                0 -> entry(id, online = false)
                1 -> entry(id, accessible = false)
                2, 3, 4 -> entry(id, 1920, 1080, 30.0)
                else -> entry(id, 756, 378, 15.0)
            }
        }.ifEmpty { listOf(entry("s1")) }
        val surfaces = mutableMapOf<Long, Surface>()
        fun reopen() {
            loggedIn.value = true
            readAnswer = { view }
            view = ViewDetail("v1", "Akcja Odra", streams = entries())
            controller.open("v1", "Akcja Odra", if (random.nextBoolean()) 4 else 9)
            controller.setForeground(true)
            settle()
        }
        reopen()

        repeat(1_500) { round ->
            val checked = steps.size
            val current = controller.state.value ?: return@repeat reopen()
            val tiles = current.tiles
            val running = tiles.filter { it.machine?.attempt?.let { a -> a > 0 } == true }
            val livePlayer = players.lastOrNull()?.takeIf { it.releases == 0 }
            when (random.nextInt(if (holdReleases) 27 else 24)) {
                0 -> current.enlarged?.takeIf { random.nextBoolean() }
                    ?.let { k -> if (random.nextBoolean()) controller.window(k) else controller.back() }
                    ?: tiles.randomOrNull(random)?.let { controller.tap(it.key) }
                1 -> tiles.randomOrNull(random)?.let { controller.soundTap(it.key) }
                2 -> controller.showPage(random.nextInt(4))
                3 -> controller.setPerPage(if (random.nextBoolean()) 4 else 9)
                4 -> controller.setForeground(random.nextInt(4) != 0)
                5 -> controller.setCovered(random.nextInt(3) == 0)
                6 -> single.tryEmit(
                    if (random.nextBoolean()) SinglePreview(null, false)
                    else SinglePreview(ids.random(random), random.nextBoolean(), if (random.nextBoolean()) 1920 else 0, 1080)
                )
                7, 8 -> advance(random.nextLong(0, 5_000))
                9, 10, 11, 12, 13 -> if (livePlayer != null && running.isNotEmpty()) {
                    val tile = running.random(random)
                    val a = tile.machine!!.attempt
                    val w = if (random.nextBoolean()) 1920 else 756
                    val h = if (w == 1920) 1080 else 378
                    livePlayer.emit(
                        when (random.nextInt(11)) {
                            0, 1, 2 -> GridEvent.FrameDrawn(tile.key, a, surfaces[tile.key] ?: nowhere, w, h)
                            3, 4 -> GridEvent.Tile(tile.key, WhepEvent.Playing(a, w, h))
                            5 -> GridEvent.Tile(tile.key, WhepEvent.AudioReceived(a))
                            6 -> GridEvent.Tile(tile.key, WhepEvent.Lost(a, "lost"))
                            7 -> GridEvent.Tile(tile.key, WhepEvent.Rejected(a, if (random.nextBoolean()) 404 else 500, false))
                            8 -> GridEvent.Tile(tile.key, WhepEvent.CannotDecode(a, "H.264", random.nextBoolean()))
                            9 -> GridEvent.NoDecoder(tile.key, a, random.nextBoolean())
                            else -> GridEvent.Rate(tile.key, a, random.nextInt(10, 90))
                        }
                    )
                }
                14 -> livePlayer?.emit(GridEvent.Overloaded(random.nextLong(0, current.window + 1)))
                15 -> view = ViewDetail("v1", "Akcja Odra", streams = entries())
                16 -> readAnswer = when (random.nextInt(8)) {
                    0 -> { _ -> throw ViewerApiError.Network(IOException("down")) }
                    1 -> { _ -> throw ViewerApiError.Unexpected(404, if (random.nextInt(4) == 0) "view_not_found" else "") }
                    else -> { _ -> view }
                }
                17 -> playbackAnswer = when (random.nextInt(8)) {
                    0 -> { _ -> throw ViewerApiError.Network(IOException("down")) }
                    1 -> { _ -> throw ViewerApiError.NoAccess() }
                    2 -> { _ -> throw ViewerApiError.Unexpected(500, "internal_error") }
                    3 -> { _ -> Playback("http://media_1.example:8889/x/whep", "web", "pw", "2026-12-14T12:00:00Z") }
                    else -> { id -> nextPlayback(id) }
                }
                18 -> thumbAnswer = if (random.nextBoolean()) { _ -> throw ViewerApiError.Unauthorized() } else { _ -> byteArrayOf(1) }
                19 -> tiles.randomOrNull(random)?.let { tile ->
                    val old = surfaces.remove(tile.key)
                    if (old != null) controller.detachSurface(tile.key, old) {} else surface().also {
                        surfaces[tile.key] = it
                        controller.attachSurface(tile.key, it)
                    }
                }
                20 -> if (random.nextInt(10) == 0) loggedIn.value = false
                21 -> if (random.nextInt(10) == 0) controller.close()
                22 -> singleSound.value = random.nextBoolean()
                23 -> controller.retry()
                24 -> livePlayer?.autoRelease = false
                else -> players.filter { it.releaseCallback != null && !it.freed }.randomOrNull(random)?.takeIf { random.nextInt(3) != 0 }
                    ?.let { assertNotNull(it.releaseCallback).invoke() }
            }
            settle()
            assertChained(from = checked)
            val last = steps.lastOrNull()?.result?.state
            // A state flow keeps the object it holds when an equal one is set, so equality is what holds here.
            controller.state.value?.let { if (last != null && last.ended == null && last.viewId == it.viewId) assertEquals(last, it, "round $round") }
        }
        controller.close()
        settle()
    }

    /** [seededRun] with every release calling back at once: every effect is carried out once, in the step's order, and nothing else. */
    @Test fun everyEffectIsCarriedOutOnceAndNothingElse() {
        seededRun(20_261_214, holdReleases = false)

        val expected = mutableListOf<String>()
        var hasPlayer = false
        var mutes = 0
        steps.forEach { step ->
            step.result.effects.forEach { effect ->
                when {
                    effect is GridEffect.Tile && effect.effect is PreviewEffect.StartWhep -> {
                        if (!hasPlayer) expected += "sound ${step.result.state.sound}"
                        hasPlayer = true
                        expected += "play ${effect.key} ${(effect.effect as PreviewEffect.StartWhep).attempt}"
                    }
                    effect is GridEffect.Tile && effect.effect == PreviewEffect.StopWhep -> if (hasPlayer) expected += "stop ${effect.key}"
                    effect is GridEffect.Sound -> {
                        if (hasPlayer) expected += "sound ${effect.key}"
                        if (effect.key != null) mutes++
                    }
                    effect == GridEffect.ResetLoad -> if (hasPlayer) expected += "reset"
                    effect == GridEffect.ReleasePlayer -> if (hasPlayer) {
                        expected += "release"
                        hasPlayer = false
                    }
                }
            }
        }
        val effects = steps.flatMap { it.result.effects }
        assertEquals(expected, players.flatMap { it.calls }.filterNot { it.startsWith("attach") || it.startsWith("detach") })
        assertEquals(effects.count { it is GridEffect.Tile && it.effect is PreviewEffect.RequestPlayback }, requests.size)
        assertEquals(effects.count { it is GridEffect.Thumbnail }, thumbRequests.size)
        assertEquals(effects.count { it is GridEffect.OpenSingle }, opened.size)
        assertEquals(mutes, muted)
        assertTrue(overLimit.isEmpty(), "$overLimit")
        assertTrue(effects.count { it is GridEffect.Tile && it.effect is PreviewEffect.StartWhep } > 50)
        assertTrue(effects.count { it is GridEffect.End } >= 2)
        assertTrue(players.size >= 3)
    }

    /**
     * [seededRun] with releases held back: the device's bound holds throughout, no attempt is played twice or without its `StartWhep`, and
     * every attempt that was not played was answered (refused as a lost connection) or let go of (stopped, released, ended).
     */
    @Test fun everyReleaseThatHangsKeepsTheDevicesBound() {
        seededRun(20_261_215, holdReleases = true)

        assertTrue(overLimit.isEmpty(), "$overLimit")
        assertTrue(playsBesideALingeringPlayer > 0)
        assertTrue(players.count { !it.autoRelease && it.releases > 0 } >= 3)
        val played = players.flatMap { player -> player.played.map { it.tile to it.attempt } }
        assertEquals(played.size, played.toSet().size)
        val started = steps.flatMapIndexed { i, step ->
            step.result.effects.mapNotNull { effect ->
                ((effect as? GridEffect.Tile)?.effect as? PreviewEffect.StartWhep)?.let { i to (effect.key to it.attempt) }
            }
        }
        assertTrue(started.map { it.second }.containsAll(played))
        started.filter { it.second !in played }.forEach { (i, attempt) ->
            val (key, a) = attempt
            val answered = steps.drop(i + 1).any { step ->
                val machine = step.input as? GridInput.Machine
                (machine?.key == key && (machine.input == PreviewInput.Lost(a) || machine.input == PreviewInput.Unavailable(a))) ||
                    step.result.effects.any { (it is GridEffect.Tile && it.key == key && it.effect == PreviewEffect.StopWhep) || it == GridEffect.ReleasePlayer }
            }
            assertTrue(answered, "tile $key attempt $a neither played nor answered")
        }
    }
}

/** The grid's server calls, wired in Koin, which no JVM test can run with a real session. Pinned in the source text. */
class ViewGridWiringContractTest {

    private fun file(path: String): File = listOf("src/main/$path", "app/src/main/$path").map(::File).firstOrNull { it.exists() }
        ?: error("$path not found from ${File("").absolutePath}")

    @Test fun everyServerCallOfTheGridRunsInsideTheSession() {
        val wiring = file("java/info/dvkr/screenstream/AppKoinModule.kt").readText()
            .substringAfter("ViewGridController(").substringBefore("newPlayer =")
        listOf("viewerApi.view(", "viewerApi.playback(", "viewerApi.thumbnail(").forEach { call ->
            assertTrue(Regex("""authSession\.authorized \{[^}]*${Regex.escape(call)}""") in wiring, call)
        }
        assertEquals(3, Regex("""viewerApi\.""").findAll(wiring).count())
    }

    // Spec 10.4, "Window": the existing hand-over, then straight into the floating window with StreamPreviewController's own calls, as its
    // full screen's "Window" does; true once the window was asked for.
    @Test fun windowButtonOpensTheSinglePreviewAndMovesItToTheWindow() {
        val wiring = file("java/info/dvkr/screenstream/AppKoinModule.kt").readText()
            .substringAfter("ViewGridController(").substringBefore("newPlayer =")
        val open = wiring.substringAfter("openSingle = { stream ->").substringBefore("\n            },")
        val calls = listOf("preview.open(stream)", "preview.moveToWindow { StreamPreviewService.showWindow(context) }").map { open.indexOf(it) }
        assertTrue(calls.all { it >= 0 } && calls == calls.sorted(), open)
        assertEquals(2, open.trim().lines().size, open)
    }
}
