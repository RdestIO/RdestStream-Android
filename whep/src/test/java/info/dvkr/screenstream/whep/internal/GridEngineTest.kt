package info.dvkr.screenstream.whep.internal

import info.dvkr.screenstream.whep.WhepEvent
import info.dvkr.screenstream.whep.WhepMedia
import info.dvkr.screenstream.whep.grid.GridEvent
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GridEngineTest {

    private val rig = GridRig()
    private val native get() = rig.native
    private val thread get() = rig.thread
    private val engine get() = rig.engine

    @AfterTest
    fun closeRig() = rig.close()

    private fun play(tile: Long, attempt: Long) = engine.play(tile, attempt, FakeSignaling("pw-$tile-$attempt"))

    private fun connection(attempt: Long) = native.connections.single { it.attempt == attempt }

    @Test
    fun nothingRunsUntilTheGridThreadDoes() {
        val surface = rig.surface()
        var released = 0
        engine.attachSurface(1, surface)
        play(1, 11)
        engine.setSoundTile(1)
        engine.resetLoad()
        engine.detachSurface(1, surface) { released++ }
        engine.stop(1)
        assertEquals(emptyList(), native.log, "no native call on the caller's thread")
        assertEquals(0, released)
        assertEquals(6, thread.pending)
        thread.runAll()
        assertTrue("connect a=11" in native.log && "releaseSurface grid-1-1" in native.log, native.log.toString())
    }

    @Test
    fun theFactoryEglAndAudioModuleAreMadeOnceForAllTiles() {
        (1L..9L).forEach { play(it, it * 10 + 1) }
        (1L..9L).forEach { engine.attachSurface(it, rig.surface()) }
        thread.runAll()
        assertEquals(listOf("library", "egl.create", "audio.create", "audio.mute=true", "factory.create", "connect a=11"), native.log.take(6))
        assertEquals(1, native.libraryCalls)
        assertEquals(listOf(1, 1, 1), listOf(native.egls.size, native.audioModules.size, native.factories.size))
        assertEquals(9, native.connections.size)
        assertEquals(9, native.sinks.size)
    }

    @Test
    fun aSurfaceAttachedFirstMakesThemToo() {
        engine.attachSurface(1, rig.surface())
        thread.runAll()
        assertEquals(listOf("library", "egl.create", "audio.create", "audio.mute=true", "factory.create", "sink.create grid-1-1"), native.log)
    }

    @Test
    fun everyTileHasItsOwnConnectionDrawingToItsOwnSurfaces() {
        val a = rig.surface()
        val b = rig.surface()
        val c = rig.surface()
        engine.attachSurface(1, a)
        engine.attachSurface(2, b)
        engine.setSoundTile(2)
        play(1, 11)
        play(2, 21)
        engine.attachSurface(2, c)
        thread.runAll()
        val one = connection(11)
        val two = connection(21)
        assertEquals(listOf<GridNative.Sink>(native.sinkOf(a)), one.sinks)
        assertEquals(listOf<GridNative.Sink>(native.sinkOf(b), native.sinkOf(c)), two.sinks, "a surface attached later joins its tile's connection")
        assertEquals(false to true, one.audio to two.audio)
        assertEquals("pw-2-21", (two.signaling as FakeSignaling).secret)
    }

    @Test
    fun aNewPlayClosesTheTilesPreviousConnectionFirst() {
        play(1, 11)
        play(2, 21)
        play(1, 12)
        thread.runAll()
        val log = native.log.filter { it.startsWith("connect") || it.startsWith("close") }
        assertEquals(listOf("connect a=11", "connect a=21", "close a=11", "connect a=12"), log)
        assertEquals(listOf(1, 0, 0), listOf(connection(11).closed, connection(21).closed, connection(12).closed))
    }

    @Test
    fun stopClosesOnlyThatTileAndKeepsItsSurfaces() {
        val surface = rig.surface()
        engine.attachSurface(1, surface)
        play(1, 11)
        play(2, 21)
        engine.stop(1)
        engine.stop(3)
        engine.stop(1)
        thread.runAll()
        assertEquals(listOf(1, 0), listOf(connection(11).closed, connection(21).closed))
        assertEquals(0, native.sinkOf(surface).released)
        play(1, 12)
        thread.runAll()
        assertEquals(listOf<GridNative.Sink>(native.sinkOf(surface)), connection(12).sinks)
    }

    @Test
    fun theFirstFrameOfEveryAttemptIsReportedOnceWithItsSize() {
        val a = rig.surface()
        val b = rig.surface()
        engine.attachSurface(1, a)
        play(1, 11)
        thread.runAll()
        native.sinkOf(a).draw(1920, 1080)
        native.sinkOf(a).draw(1920, 1080)
        thread.runAll()
        assertEquals(listOf<GridEvent>(GridEvent.FrameDrawn(1, 11, a, 1920, 1080)), rig.take())

        play(1, 12)
        thread.runAll()
        native.sinkOf(a).draw(1280, 720)
        engine.attachSurface(1, b)
        thread.runAll()
        native.sinkOf(b).draw(1280, 720)
        native.sinkOf(a).draw(1280, 720)
        thread.runAll()
        assertEquals(listOf<GridEvent>(GridEvent.FrameDrawn(1, 12, a, 1280, 720), GridEvent.FrameDrawn(1, 12, b, 1280, 720)), rig.take())
    }

    // The attach-time listener and each play's listener are one-shot and can wait together; one left by an attempt that
    // never drew fires on the next attempt's first frame.
    @Test
    fun aFrameIsNeverReportedForAnAttemptThatEnded() {
        val surface = rig.surface()
        engine.attachSurface(1, surface)
        play(1, 11)
        thread.runAll()
        play(1, 12)
        thread.runAll()
        val sink = native.sinkOf(surface)
        assertEquals(2, sink.listeners.size)
        sink.draw(640, 360)
        thread.runAll()
        assertEquals(listOf<GridEvent>(GridEvent.FrameDrawn(1, 12, surface, 640, 360)), rig.take())

        // Attempt 13's frame is drawn as attempt 14 starts: its report reaches WHEP-GRID after the new play and is dropped.
        play(1, 13)
        thread.runAll()
        play(1, 14)
        sink.draw(640, 360)
        thread.runAll()
        assertEquals(emptyList(), rig.take())
        sink.draw(640, 360)
        thread.runAll()
        assertEquals(listOf<GridEvent>(GridEvent.FrameDrawn(1, 14, surface, 640, 360)), rig.take())

        play(1, 15)
        thread.runAll()
        engine.stop(1)
        thread.runAll()
        sink.draw(640, 360)
        thread.runAll()
        assertEquals(emptyList(), rig.take(), "a stopped tile has no attempt to report")
    }

    @Test
    fun aSurfaceAttachedWhileATileIsStoppedReportsTheNextAttempt() {
        val surface = rig.surface()
        play(1, 11)
        engine.stop(1)
        engine.attachSurface(1, surface)
        thread.runAll()
        assertEquals(emptyList(), native.sinkOf(surface).listeners)
        play(1, 12)
        thread.runAll()
        native.sinkOf(surface).draw(320, 240)
        thread.runAll()
        assertEquals(listOf<GridEvent>(GridEvent.FrameDrawn(1, 12, surface, 320, 240)), rig.take())
    }

    @Test
    fun detachingASurfaceNeverWaitsAndCallsBackOnce() {
        val surface = rig.surface()
        engine.attachSurface(1, surface)
        play(1, 11)
        thread.runAll()
        val sink = native.sinkOf(surface)
        var released = 0
        engine.detachSurface(1, surface) { released++ }
        thread.runAll()
        assertEquals(0, released, "the render thread has not let go yet")
        assertEquals(emptyList(), connection(11).sinks)
        assertEquals(0, sink.released)
        sink.letGo()
        assertEquals(1, released, "right when the render thread lets go")
        thread.runAll()
        assertEquals(1, sink.released, "then the renderer, on WHEP-GRID")
        sink.letGo()
        thread.runAll()
        assertEquals(1 to 1, released to sink.released)
    }

    // Review M10: the renderer leaves the connection's track before its surface goes.
    @Test
    fun aDetachTakesTheRendererOffTheConnectionBeforeItsSurfaceIsReleased() {
        val surface = rig.surface()
        engine.attachSurface(1, surface)
        play(1, 11)
        thread.runAll()
        engine.detachSurface(1, surface) {}
        thread.runAll()
        val removed = native.log.indexOf("removeSink a=11 grid-1-1")
        val released = native.log.indexOf("releaseSurface grid-1-1")
        assertTrue(removed in 0 until released, native.log.toString())
    }

    // Review M5: the same Surface attached again before its detach completed would get a second EGL surface on one window.
    @Test
    fun aSurfaceAttachedAgainBeforeItsDetachCompletedWaitsForIt() {
        val surface = rig.surface()
        engine.attachSurface(1, surface)
        play(1, 11)
        thread.runAll()
        val first = native.sinkOf(surface)
        var released = 0
        engine.detachSurface(1, surface) { released++ }
        engine.attachSurface(1, surface)
        thread.runAll()
        assertEquals(1, native.sinks.size, "no second renderer while the first lets go")
        first.letGo()
        thread.runAll()
        assertEquals(1 to 1, released to first.released)
        assertEquals(2, native.sinks.size)
        val second = native.sinkOf(surface)
        assertEquals(listOf<GridNative.Sink>(second), connection(11).sinks)
        assertTrue(native.log.indexOf("sink.release grid-1-1") < native.log.indexOf("sink.create grid-1-2"), native.log.toString())
        second.draw(1920, 1080)
        thread.runAll()
        assertEquals(listOf<GridEvent>(GridEvent.FrameDrawn(1, 11, surface, 1920, 1080)), rig.take().filterIsInstance<GridEvent.FrameDrawn>())
    }

    @Test
    fun aSurfaceWaitingToBeAttachedAgainCanBeDetachedAndIsDroppedAtRelease() {
        val surface = rig.surface()
        engine.attachSurface(1, surface)
        thread.runAll()
        val first = native.sinkOf(surface)
        val callbacks = mutableListOf<String>()
        engine.detachSurface(1, surface) { callbacks += "first" }
        engine.attachSurface(1, surface)
        engine.detachSurface(1, surface) { callbacks += "second" }
        thread.runAll()
        // Re-review R3: the first sink's render thread still holds the window, so the second detach waits for the first.
        assertEquals(emptyList(), callbacks)
        first.letGo()
        assertEquals(listOf("first"), callbacks)
        thread.runAll()
        assertEquals(listOf("first", "second"), callbacks)
        assertEquals(1, native.sinks.size, "the cancelled attach is not made")

        val other = rig.surface()
        engine.attachSurface(2, other)
        thread.runAll()
        val late = mutableListOf<String>()
        engine.detachSurface(2, other) { late += "a" }
        engine.attachSurface(2, other)
        engine.detachSurface(2, other) { late += "b" }
        engine.attachSurface(2, other)
        thread.runAll()
        assertEquals(emptyList(), late)
        engine.release {}
        thread.runAll()
        assertEquals(listOf("a", "b"), late, "the release calls back both, the chained one after the one it waited for")
        assertEquals(2, native.sinks.size, "a waiting attach is dropped by the release")
        assertTrue(native.sinks.all { it.released == 1 })
    }

    @Test
    fun aChainedDetachCallsBackWhenTheEarlierRenderThreadDies() {
        val surface = rig.surface()
        engine.attachSurface(1, surface)
        thread.runAll()
        val sink = native.sinkOf(surface)
        val callbacks = mutableListOf<String>()
        engine.detachSurface(1, surface) { callbacks += "first" }
        engine.attachSurface(1, surface)
        engine.detachSurface(1, surface) { callbacks += "second" }
        thread.runAll()
        sink.onRenderThreadFailure(RuntimeException("eglSwapBuffers"))
        thread.runAll()
        assertEquals(listOf("first", "second"), callbacks)
        assertEquals(1 to 1, native.sinks.size to sink.released)
    }

    // Review M6: the grid's PREVIEWSTAT lines carry their tile; attempt numbers repeat across tiles.
    @Test
    fun everyConnectionKnowsItsTile() {
        play(1, 7)
        play(2, 7)
        thread.runAll()
        assertEquals(listOf(1L, 2L), native.connections.map { it.tile })
    }

    @Test
    fun aSurfaceWithoutARendererIsCalledBackAtOnce() {
        var released = 0
        engine.detachSurface(1, rig.surface()) { released++ }
        thread.runAll()
        assertEquals(1, released)
        native.sinkFailure = IllegalStateException("EGL_BAD_SURFACE")
        val failed = rig.surface()
        engine.attachSurface(2, failed)
        engine.detachSurface(2, failed) { released++ }
        thread.runAll()
        assertEquals(2, released)
    }

    @Test
    fun aReleaseBetweenADetachAndItsCallbackFreesTheRendererOnceAndCallsBackOnce() {
        val surface = rig.surface()
        engine.attachSurface(1, surface)
        thread.runAll()
        val sink = native.sinkOf(surface)
        var released = 0
        engine.detachSurface(1, surface) { released++ }
        thread.runAll()
        engine.release {}
        thread.runAll()
        assertEquals(1 to 1, released to sink.released)
        sink.letGo()
        thread.runAll()
        assertEquals(1 to 1, released to sink.released, "the late callback changes nothing")
    }

    @Test
    fun aDetachAfterReleaseIsCalledBackOnceTheRenderersAreGone() {
        val surface = rig.surface()
        engine.attachSurface(1, surface)
        thread.runAll()
        var released = 0
        engine.release {}
        engine.detachSurface(1, surface) { released++ }
        assertEquals(0, released, "queued behind the teardown, which frees the renderer")
        thread.runAll()
        assertEquals(1 to 1, released to native.sinkOf(surface).released)
        engine.detachSurface(1, surface) { released++ }
        assertEquals(2, released, "the thread is gone: at once")
    }

    @Test
    fun aRenderThreadThatDiesMidDetachStillCallsBack() {
        val surface = rig.surface()
        engine.attachSurface(1, surface)
        thread.runAll()
        val sink = native.sinkOf(surface)
        var released = 0
        engine.detachSurface(1, surface) { released++ }
        thread.runAll()
        sink.onRenderThreadFailure(RuntimeException("eglSwapBuffers"))
        thread.runAll()
        assertEquals(1 to 1, released to sink.released)
        assertEquals(emptyList(), rig.take(), "a surface being detached is not reported as failed")
    }

    @Test
    fun aRenderThreadFailureReportsItsSurfaceAndLeavesTheOthers() {
        val a = rig.surface()
        val b = rig.surface()
        engine.attachSurface(1, a)
        engine.attachSurface(1, b)
        play(1, 11)
        thread.runAll()
        native.sinkOf(a).onRenderThreadFailure(RuntimeException("eglSwapBuffers"))
        thread.runAll()
        assertEquals(listOf(1L to WhepEvent.SurfaceFailed(11, a, "render thread failed: RuntimeException")), rig.tileEvents<WhepEvent.SurfaceFailed>())
        assertEquals(listOf<GridNative.Sink>(native.sinkOf(b)), connection(11).sinks)
        assertEquals(1 to 0, native.sinkOf(a).released to native.sinkOf(b).released)
        var released = 0
        engine.detachSurface(1, a) { released++ }
        thread.runAll()
        assertEquals(1, released)
        assertEquals(1, native.sinkOf(a).released)
    }

    @Test
    fun aSurfaceThatCannotBeUsedIsReported() {
        val invalid = rig.surface().also { native.invalid += it }
        val noRenderer = rig.surface()
        engine.attachSurface(1, invalid)
        thread.runAll()
        native.sinkFailure = IllegalStateException("eglCreateWindowSurface")
        engine.attachSurface(1, noRenderer)
        thread.runAll()
        assertEquals(
            listOf(
                1L to WhepEvent.SurfaceFailed(-1, invalid, "surface not valid"),
                1L to WhepEvent.SurfaceFailed(-1, noRenderer, "renderer not created: IllegalStateException")
            ),
            rig.tileEvents<WhepEvent.SurfaceFailed>()
        )
    }

    @Test
    fun releaseFreesEverythingOnceInOrderOnTheGridThread() {
        val a = rig.surface()
        val b = rig.surface()
        engine.attachSurface(1, a)
        engine.attachSurface(2, b)
        play(1, 11)
        play(2, 21)
        thread.runAll()
        native.log.clear()
        var released = 0
        engine.release { released++ }
        assertEquals(emptyList(), native.log)
        assertEquals(0, released)
        thread.runAll()
        assertEquals(
            listOf("close a=11", "close a=21", "sink.release grid-1-1", "sink.release grid-2-2", "factory.dispose", "egl.release", "audio.release"),
            native.log
        )
        assertEquals(1, thread.quitCount)
        assertEquals(1, released)
    }

    @Test
    fun aSecondReleaseCallsBackAtOnceAndFreesNothingMore() {
        play(1, 11)
        thread.runAll()
        var first = 0
        var second = 0
        engine.release { first++ }
        engine.release { second++ }
        assertEquals(0 to 1, first to second)
        thread.runAll()
        engine.release { second++ }
        assertEquals(1 to 2, first to second)
        assertEquals(listOf(1, 1, 1, 1), listOf(connection(11).closed, native.factories.single().disposed, native.egls.single().released, native.audioModules.single().released))
        assertEquals(1, thread.quitCount)
    }

    @Test
    fun aReleaseDuringStartSkipsWhatIsQueuedBehindItsCall() {
        play(1, 11)
        thread.runAll()
        play(2, 21)
        engine.attachSurface(2, rig.surface())
        engine.release {}
        thread.runAll()
        assertEquals(listOf(11L), native.connections.map { it.attempt }, "the play queued before release found the engine released")
        assertEquals(emptyList(), native.sinks)
        assertEquals(1, connection(11).closed)
        play(3, 31)
        engine.attachSurface(3, rig.surface())
        thread.runAll()
        assertEquals(1, native.connections.size)
    }

    @Test
    fun aReleaseBeforeAnythingWasMadeFreesNothing() {
        var released = 0
        engine.release { released++ }
        thread.runAll()
        assertEquals(emptyList(), native.log)
        assertEquals(1 to 1, released to thread.quitCount)
    }

    @Test
    fun nothingSurfacesAfterRelease() {
        val surface = rig.surface()
        engine.attachSurface(1, surface)
        play(1, 11)
        thread.runAll()
        val one = connection(11)
        one.emit(WhepEvent.Answered(11, WhepMedia("H.264", true)))
        assertEquals(1, rig.take().size)
        one.emit(WhepEvent.Playing(11, 1920, 1080))
        engine.release {}
        // Emitted before the release and not yet collected by a slow collector, emitted after it, or drawn after it.
        one.emit(WhepEvent.Lost(11, "disconnected"))
        native.sinkOf(surface).draw(1920, 1080)
        thread.runAll()
        thread.advance(10_000)
        assertEquals(listOf<GridEvent>(GridEvent.Tile(1, WhepEvent.Playing(11, 1920, 1080))), rig.take(), "the rig collects at once")

        val slow = GridRig()
        slow.close()
        slow.engine.play(1, 11, FakeSignaling("x"))
        slow.thread.runAll()
        slow.native.connections.single().emit(WhepEvent.Playing(11, 1920, 1080))
        slow.engine.release {}
        val late = kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeoutOrNull(300) { slow.engine.events.collect { error("surfaced: $it") } } }
        assertEquals(null, late)
    }

    @Test
    fun aHundredStartStopCyclesLeaveNothingBehind() {
        var callbacks = 0
        repeat(100) { i ->
            val surface = rig.surface()
            engine.attachSurface(1, surface)
            play(1, 1_000L + i)
            thread.runAll()
            native.sinkOf(surface).draw(1920, 1080)
            thread.advance(2_000)
            engine.detachSurface(1, surface) { callbacks++ }
            engine.stop(1)
            thread.runAll()
            native.sinkOf(surface).letGo()
            thread.runAll()
        }
        assertEquals(100, callbacks)
        assertEquals(List(100) { 1 }, native.connections.map { it.closed })
        assertEquals(List(100) { 1 }, native.sinks.map { it.released })
        assertEquals(List(100) { 1 }, native.sinks.map { it.surfaceReleases })
        assertEquals(listOf(1, 1, 1), listOf(native.egls.size, native.audioModules.size, native.factories.size))
        assertEquals(100, rig.take().filterIsInstance<GridEvent.FrameDrawn>().size)
        thread.advance(2_000)
        assertEquals(0, thread.delayedCount, "no tick is left once no tile has a connection")
        engine.release {}
        thread.runAll()
        assertEquals(listOf(1, 1, 1), listOf(native.factories.single().disposed, native.egls.single().released, native.audioModules.single().released))
        assertEquals(1, thread.quitCount)
    }

    // A grid opened and closed 100 times: every engine makes and frees its own library objects and thread once.
    @Test
    fun aHundredEnginesOpenedAndReleasedLeaveNothingBehind() {
        repeat(100) { i ->
            val other = GridRig()
            try {
                val surface = other.surface()
                var released = 0
                other.engine.attachSurface(1, surface)
                other.engine.play(1, i.toLong(), FakeSignaling("x"))
                other.thread.runAll()
                other.native.sinkOf(surface).draw(1920, 1080)
                other.thread.advance(2_000)
                other.engine.release { released++ }
                other.thread.runAll()
                val n = other.native
                assertEquals(1, released)
                assertEquals(1, other.thread.quitCount)
                assertEquals(listOf(1, 1, 1, 1, 1), listOf(n.egls.size, n.audioModules.size, n.factories.size, n.connections.size, n.sinks.size))
                assertEquals(
                    listOf(1, 1, 1, 1, 1),
                    listOf(n.egls.single().released, n.audioModules.single().released, n.factories.single().disposed, n.connections.single().closed, n.sinks.single().released)
                )
                assertEquals(0, other.thread.pending + other.thread.delayedCount, "nothing left queued on a quit thread")
            } finally {
                other.close()
            }
        }
    }

    // Tiles started, stopped, given and relieved of surfaces in any order; then released.
    @Test
    fun anyInterleavingFreesEveryConnectionAndRendererExactlyOnce() {
        val random = Random(20_261_214L)
        val surfaces = mutableMapOf<Long, MutableList<android.view.Surface>>()
        val callbacks = mutableMapOf<android.view.Surface, Int>()
        var attempt = 0L
        val tileOf = mutableMapOf<Long, Long>()
        repeat(2_000) {
            val tile = random.nextLong(1, 5)
            when (random.nextInt(7)) {
                0, 1 -> play(tile, ++attempt).also { tileOf[attempt] = tile }
                2 -> engine.stop(tile)
                3 -> rig.surface().also { surfaces.getOrPut(tile, ::mutableListOf) += it; engine.attachSurface(tile, it) }
                4 -> surfaces[tile]?.removeFirstOrNull()?.let { s -> callbacks[s] = 0; engine.detachSurface(tile, s) { callbacks[s] = callbacks.getValue(s) + 1 } }
                5 -> native.sinks.randomOrNull(random)?.letGo()
                else -> native.sinks.randomOrNull(random)?.draw(1920, 1080)
            }
            if (random.nextInt(3) == 0) thread.runAll()
            if (random.nextInt(10) == 0) thread.advance(2_000)
            val open = native.connections.filter { it.closed == 0 }
            assertTrue(open.groupBy { tileOf.getValue(it.attempt) }.values.all { it.size == 1 }, "one open connection per tile")
            assertTrue(native.connections.all { it.closed <= 1 } && native.sinks.all { it.released <= 1 })
        }
        thread.runAll()
        engine.release {}
        thread.runAll()
        assertTrue(native.connections.all { it.closed == 1 }, "every connection closed once")
        assertTrue(native.sinks.all { it.released == 1 }, "every renderer released once")
        assertTrue(callbacks.values.all { it == 1 }, "every detach called back once: $callbacks")
        native.sinks.forEach { it.letGo() }
        assertTrue(callbacks.values.all { it == 1 })
        val frames = rig.take().filterIsInstance<GridEvent.FrameDrawn>()
        assertEquals(frames.distinctBy { Triple(it.tile, it.attempt, it.surface) }, frames, "a first frame once per attempt and surface")
    }

    @Test
    fun soundComesFromOneTileAtMostAndSwitchesAtOnce() {
        play(1, 11)
        play(2, 21)
        play(3, 31)
        thread.runAll()
        native.log.clear()
        engine.setSoundTile(2)
        thread.runAll()
        assertEquals(listOf("audio a=11 false", "audio a=31 false", "audio a=21 true", "audio.mute=false"), native.log, "off before on")
        native.log.clear()
        engine.setSoundTile(3)
        thread.runAll()
        assertTrue(native.log.indexOf("audio a=21 false") < native.log.indexOf("audio a=31 true"), "off before on: ${native.log}")
        assertEquals(listOf(false, false, true), listOf(connection(11).audio, connection(21).audio, connection(31).audio))
        play(3, 32)
        play(2, 22)
        thread.runAll()
        assertEquals(true to false, connection(32).audio to connection(22).audio)
        engine.setSoundTile(null)
        thread.runAll()
        assertTrue(native.connections.filter { it.closed == 0 }.none { it.audio })
        assertEquals(true, native.audioModules.single().mutes.last())
    }

    @Test
    fun aFactoryThatCannotBeMadeEndsEveryAttemptAsUnavailable() {
        native.factoryFailure = UnsatisfiedLinkError("jingle_peerconnection_so")
        play(1, 11)
        play(2, 21)
        engine.attachSurface(3, rig.surface())
        thread.runAll()
        native.factoryFailure = null
        play(1, 12)
        thread.runAll()
        val cause = "factory not created: UnsatisfiedLinkError"
        assertEquals(
            listOf(1L to WhepEvent.Unavailable(11, cause), 2L to WhepEvent.Unavailable(21, cause), 1L to WhepEvent.Unavailable(12, cause)),
            rig.take().filterIsInstance<GridEvent.Tile>().filter { it.event is WhepEvent.Unavailable }.map { it.tile to it.event }
        )
        assertEquals(emptyList(), native.connections)
        assertEquals(1, native.egls.size, "made once, freed at release")
        engine.release {}
        thread.runAll()
        assertEquals(1 to 1, native.egls.single().released to native.audioModules.single().released)
    }

    @Test
    fun aConnectionThatCannotBeSetUpIsLostAndLogsNoSecret() {
        native.connectFailure = IllegalStateException("https://viewer:pw-1-11@stream.example/whep?token=secret-token")
        val before = GridTestLog.lines.size
        play(1, 11)
        thread.runAll()
        assertEquals(listOf(1L to WhepEvent.Lost(11, "receiver error: IllegalStateException")), rig.tileEvents<WhepEvent.Lost>())
        native.connectFailure = null
        play(1, 12)
        thread.runAll()
        connection(12).emit(WhepEvent.Rejected(12, 401, false))
        val logged = GridTestLog.lines.drop(before)
        assertTrue(logged.isNotEmpty())
        assertTrue(logged.none { "pw-1-1" in it || "secret-token" in it || "stream.example" in it }, logged.joinToString("\n"))
    }

    @Test
    fun theConnectionsEventsComeOutUnderItsTile() {
        play(1, 11)
        thread.runAll()
        val events = listOf(
            WhepEvent.Answered(11, WhepMedia("H.264", false)), WhepEvent.Playing(11, 1920, 1080), WhepEvent.AudioReceived(11),
            WhepEvent.Rejected(11, 404, false), WhepEvent.Lost(11, "ICE connect timeout"), WhepEvent.CannotDecode(11, null, false)
        )
        events.forEach(connection(11).emit)
        assertEquals(events.map { GridEvent.Tile(1, it) }, rig.take())
    }

    @Test
    fun theLoadIsMeasuredEveryTwoSecondsWhileATileHasAConnection() {
        play(1, 11)
        play(2, 21)
        thread.runAll()
        assertEquals(1, thread.delayedCount, "one tick for the engine, not one per tile")
        val one = connection(11)
        val two = connection(21)
        for (i in 1..4) {
            thread.nowMs = i * 2_000L - 500
            one.sample(thread.nowMs, i * 60L, i * 60L)
            two.sample(thread.nowMs, i * 60L, 0)
            thread.advance(500)
        }
        // Ticks at 2 000, 4 000, 6 000, 8 000: tile 2 has decoded nothing in three intervals while tile 1 decoded 30 frames/s. Its
        // frames were received whole: a stream no decoder takes, not a decoder the page has no room for.
        assertEquals(
            listOf(GridEvent.Rate(1, 11, 30), GridEvent.Rate(2, 21, 30), GridEvent.NoDecoder(2, 21, dropped = false)),
            rig.take()
        )
        engine.stop(1)
        engine.stop(2)
        thread.advance(4_000)
        assertEquals(0, thread.delayedCount, "the tick stops with the last connection")
        play(1, 12)
        thread.runAll()
        assertEquals(1, thread.delayedCount, "and starts again with the next")
    }

    // Final review A.M1: frames dropped beside a decoding tile are reported as dropped.
    @Test
    fun aMissingDecoderBesideADecodingTileIsReportedAsDropped() {
        play(1, 11)
        play(2, 21)
        thread.runAll()
        val one = connection(11)
        val two = connection(21)
        for (i in 1..4) {
            thread.nowMs = i * 2_000L - 500
            one.sample(thread.nowMs, i * 60L, i * 60L)
            two.sample(thread.nowMs, 0, 0, drop = i * 60L)
            thread.advance(500)
        }
        assertEquals(listOf(GridEvent.NoDecoder(2, 21, dropped = true)), rig.take().filterIsInstance<GridEvent.NoDecoder>())
    }

    @Test
    fun aStalledPageIsOverloadedInWindowZeroAndResetLoadStartsTheNext() {
        play(1, 11)
        play(2, 21)
        thread.runAll()
        val connections = listOf(connection(11), connection(21))
        fun interval(i: Int) {
            thread.nowMs = i * 2_000L - 500
            connections.forEach { it.sample(thread.nowMs, 0, 0, drop = i * 60L) }
            thread.advance(500)
        }
        (1..4).forEach(::interval)
        assertEquals(listOf<GridEvent>(GridEvent.Overloaded(0)), rig.take().filterIsInstance<GridEvent.Overloaded>())
        engine.resetLoad()
        thread.runAll()
        (5..14).forEach(::interval)
        assertEquals(emptyList(), rig.take().filterIsInstance<GridEvent.Overloaded>(), "15 s without judgement from 8 000")
        (15..16).forEach(::interval)
        assertEquals(listOf<GridEvent>(GridEvent.Overloaded(1)), rig.take().filterIsInstance<GridEvent.Overloaded>())
    }

    @Test
    fun aNewEngineStartsAtWindowZero() {
        val other = GridRig()
        try {
            other.engine.play(1, 11, FakeSignaling("x"))
            other.thread.runAll()
            val c = other.native.connections.single()
            (1..4).forEach { i ->
                other.thread.nowMs = i * 2_000L - 500
                c.sample(other.thread.nowMs, 0, 0, drop = i * 60L)
                other.thread.advance(500)
            }
            assertEquals(listOf<GridEvent>(GridEvent.Overloaded(0)), other.take().filterIsInstance<GridEvent.Overloaded>())
        } finally {
            other.close()
        }
    }
}
