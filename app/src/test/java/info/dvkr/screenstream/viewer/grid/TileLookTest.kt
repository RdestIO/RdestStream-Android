package info.dvkr.screenstream.viewer.grid

import info.dvkr.screenstream.R
import info.dvkr.screenstream.viewer.CloseMessage
import info.dvkr.screenstream.viewer.PreviewInput
import info.dvkr.screenstream.viewer.PreviewPhase
import info.dvkr.screenstream.viewer.PreviewState
import info.dvkr.screenstream.viewer.PreviewText
import info.dvkr.screenstream.viewer.SoundButton
import info.dvkr.screenstream.viewer.StopReasonText
import info.dvkr.screenstream.viewer.grid.GridInput.Page
import info.dvkr.screenstream.viewer.grid.GridInput.Tap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TileLookTest {

    private fun tile(status: TileStatus, audio: Boolean = false, held: TileStatus? = null, key: Long = 7, audioAbsent: Boolean = false) = GridTile(
        key = key, entry = entry("1"), status = status, audio = audio, held = held, audioAbsent = audioAbsent,
        machine = (status as? TileStatus.Live)?.let { PreviewState(it.phase, seq = 1, attempt = 1, pending = 0) }
    )

    private val playing = TileStatus.Live(PreviewPhase.Playing(0))

    @Test fun aPlayingTileShowsItsPictureAndASoundButtonOnceAudioArrives() {
        val look = TileLook.of(tile(playing), sound = null)
        assertTrue(look.picture)
        assertFalse(look.progress)
        assertNull(look.text)
        assertEquals(SoundButton.UNAVAILABLE, look.sound)
        assertEquals(SoundButton.MUTED, TileLook.of(tile(playing, audio = true), sound = null).sound)
        assertEquals(SoundButton.MUTED, TileLook.of(tile(playing, audio = true), sound = 8).sound)
        assertEquals(SoundButton.ON, TileLook.of(tile(playing, audio = true), sound = 7).sound)
    }

    // Device run (task 11, defect 5): a stream without an audio track. Once the tile knows, its speaker names that state and stays disabled.
    @Test fun aTileThatKnowsItsStreamHasNoAudioShowsADisabledSpeaker() {
        val absent = TileLook.of(tile(playing, audioAbsent = true), sound = null).sound
        assertEquals(SoundButton.ABSENT, absent)
        assertFalse(absent!!.enabled)
        assertEquals(R.string.app_preview_no_sound, absent.description)
        assertEquals(SoundButton.ABSENT, TileLook.of(tile(playing, audioAbsent = true), sound = 7).sound)
        assertEquals(SoundButton.MUTED, TileLook.of(tile(playing, audio = true, audioAbsent = true), sound = null).sound)
        assertNull(TileLook.of(tile(TileStatus.Paused, audioAbsent = true), sound = null).sound)
    }

    @Test fun aConnectingTileShowsProgressOverItsLastFrame() {
        listOf(TileStatus.Live(PreviewPhase.Reconnecting(1, 1_000)), TileStatus.Live(PreviewPhase.Connecting(0))).forEach { status ->
            assertEquals(TileLook(picture = true, progress = true, text = PreviewText(R.string.app_preview_connecting), sound = null, thumbnail = false), TileLook.of(tile(status), null))
        }
    }

    @Test fun aStoppedOrOfflineTileShowsItsReason() {
        assertEquals(PreviewText(R.string.app_preview_stop_device_stop), TileLook.of(tile(TileStatus.Offline(StopReasonText.DEVICE_STOP)), null).text)
        assertEquals(PreviewText(R.string.app_preview_stream_stopped), TileLook.of(tile(TileStatus.Offline(null)), null).text)
        val stopped = TileLook.of(tile(TileStatus.Live(PreviewPhase.Stopped(StopReasonText.PANEL_STOP, 0))), null)
        assertEquals(PreviewText(R.string.app_preview_stop_panel_stop), stopped.text)
        assertTrue(stopped.picture)
        assertFalse(stopped.progress)
        assertEquals(PreviewText(R.string.app_preview_stream_stopped), TileLook.of(tile(TileStatus.Live(PreviewPhase.Stopped(null, 0))), null).text)
    }

    @Test fun aHeldTileLooksLikeItsStatus() {
        val look = TileLook.of(tile(TileStatus.Offline(StopReasonText.PANEL_STOP), held = TileStatus.Paused), null)
        assertEquals(PreviewText(R.string.app_preview_stop_panel_stop), look.text)
        assertFalse(look.picture)
        assertFalse(look.thumbnail)
        assertEquals(TileLook.of(tile(TileStatus.NoAccess), null), TileLook.of(tile(TileStatus.NoAccess, held = TileStatus.Failed(CloseMessage.StreamGone)), null))
        assertEquals(TileLook.of(tile(TileStatus.InWindow), null), TileLook.of(tile(TileStatus.InWindow, held = TileStatus.Paused), null))
    }

    @Test fun eachOtherStateHasItsWords() {
        assertEquals(TileLook(false, false, PreviewText(R.string.app_grid_no_access), null, false), TileLook.of(tile(TileStatus.NoAccess), null))
        assertEquals(PreviewText(R.string.app_preview_codec_unsupported), TileLook.of(tile(TileStatus.Unsupported(CloseMessage.NoDecoder(null))), null).text)
        assertEquals(PreviewText(R.string.app_preview_no_decoder, "H.265"), TileLook.of(tile(TileStatus.Unsupported(CloseMessage.NoDecoder("H.265"))), null).text)
        assertEquals(PreviewText(R.string.app_preview_unsupported_address), TileLook.of(tile(TileStatus.Failed(CloseMessage.UnsupportedAddress)), null).text)
        assertEquals(TileLook(true, false, PreviewText(R.string.app_grid_paused), null, true), TileLook.of(tile(TileStatus.Paused), null))
        assertEquals(TileLook(false, false, PreviewText(R.string.app_grid_in_window), null, false), TileLook.of(tile(TileStatus.InWindow), null))
        assertEquals(TileLook(false, true, null, null, false), TileLook.of(tile(TileStatus.Queued), null))
    }

    // Exhaustive: one look for every status and every phase a live tile can hold (the machine settles a closed phase, the type allows it).
    @Test fun everyStateHasExactlyOneLookAndSomethingToSay() {
        val statuses = listOf(
            TileStatus.Queued, TileStatus.Paused, TileStatus.InWindow, TileStatus.NoAccess, TileStatus.Offline(null), TileStatus.Offline(StopReasonText.NO_SIGNAL),
            TileStatus.Unsupported(CloseMessage.NoDecoder("H.265")), TileStatus.Failed(CloseMessage.PlayerUnavailable), TileStatus.Failed(CloseMessage.NoAccess),
            TileStatus.Live(PreviewPhase.Connecting(0)), TileStatus.Live(PreviewPhase.Playing(2)), TileStatus.Live(PreviewPhase.Reconnecting(3, 5_000)),
            TileStatus.Live(PreviewPhase.Stopped(null, 0)), TileStatus.Live(PreviewPhase.Closed(null)), TileStatus.Live(PreviewPhase.Closed(CloseMessage.StreamGone))
        )
        statuses.forEach { status ->
            val look = TileLook.of(tile(status, audio = true), sound = 7)
            assertEquals(look, TileLook.of(tile(status, audio = true), sound = 7), "$status")
            assertTrue(look.text != null || look.progress || look.picture, "$status shows nothing")
            assertEquals(status is TileStatus.Live && status.phase is PreviewPhase.Playing, look.sound != null, "$status: sound")
            // TalkBack hears the state of every tile once: the words shown, or the state description where none are shown.
            assertTrue((face(status).text != null) != (face(status).spoken(status) != null), "$status: words and description")
        }
        assertEquals(PreviewText(R.string.app_preview_live), face(playing).spoken(playing))
        assertEquals(PreviewText(R.string.app_preview_connecting), face(TileStatus.Queued).spoken(TileStatus.Queued))
        // Device run (task 11, defect 4): the paused, stopped and offline states are words on the tile, so they are in the tree as text.
        listOf(TileStatus.Paused, TileStatus.Offline(StopReasonText.DEVICE_STOP), TileStatus.Live(PreviewPhase.Stopped(null, 0))).forEach {
            assertNull(face(it).spoken(it), "$it")
        }
        assertEquals(PreviewText(R.string.app_grid_paused), face(TileStatus.Paused).text)
        assertEquals(PreviewText(R.string.app_preview_stop_device_stop), face(TileStatus.Offline(StopReasonText.DEVICE_STOP)).text)
        // Final review A.M9: no closed phase stays on a tile, so it has no look of its own; it would look stopped.
        val stopped = TileLook.of(tile(TileStatus.Live(PreviewPhase.Stopped(null, 0))), null)
        assertEquals(stopped, TileLook.of(tile(TileStatus.Live(PreviewPhase.Closed(CloseMessage.StreamGone))), null))
    }

    private fun face(status: TileStatus, drawn: Boolean = false, failed: Boolean = false, hasThumbnail: Boolean = false, enlarged: Boolean = false) =
        tile(status).let { TileFace.of(it, TileLook.of(it, null), drawn, failed, hasThumbnail, enlarged) }

    // The face drawn: a thumbnail only for a paused tile whose surface has drawn nothing; a failed surface covers the picture.
    @Test fun aThumbnailShowsOnlyWhereThePausedTilesSurfaceHasNoFrame() {
        assertEquals(
            TileFace(picture = true, thumbnail = true, text = PreviewText(R.string.app_grid_paused), progress = false, cue = TileCue.PLAY),
            face(TileStatus.Paused, hasThumbnail = true)
        )
        assertFalse(face(TileStatus.Paused, drawn = true, hasThumbnail = true).thumbnail)
        assertFalse(face(TileStatus.Paused, hasThumbnail = false).thumbnail)
        assertFalse(face(playing, hasThumbnail = true).thumbnail)
        assertEquals(TileFace(picture = false, thumbnail = false, text = PreviewText(R.string.app_preview_unavailable), progress = false, cue = null), face(playing, drawn = true, failed = true, hasThumbnail = true))
        assertEquals(TileFace(picture = false, thumbnail = false, text = PreviewText(R.string.app_grid_no_access), progress = false, cue = null), face(TileStatus.NoAccess, drawn = true, hasThumbnail = true))
    }

    // What TalkBack says is what the tile shows: a playing tile whose surface failed is not "Live"; it shows and says its words.
    @Test fun theStateDescriptionIsOnlyForAStateWithoutWords() {
        listOf(playing, TileStatus.Queued).forEach { status ->
            assertEquals(PreviewText(R.string.app_preview_unavailable), face(status, failed = true).text, "$status")
            assertNull(face(status, failed = true).spoken(status), "$status")
        }
        assertEquals(PreviewText(R.string.app_preview_live), face(playing, drawn = true).spoken(playing))
    }

    // A paused tile shows the play mark and a failed one the retry mark; TalkBack names what a tap does, and only where it does something.
    @Test fun aTileThatATapStartsShowsItsMarkAndNamesTheAction() {
        assertEquals(TileCue.PLAY, face(TileStatus.Paused).cue)
        assertEquals(TileCue.RETRY, face(TileStatus.Failed(CloseMessage.PlayerUnavailable)).cue)
        assertEquals(null, face(TileStatus.Failed(CloseMessage.PlayerUnavailable), failed = true).cue)
        listOf(TileStatus.Queued, playing, TileStatus.InWindow, TileStatus.NoAccess, TileStatus.Offline(null), TileStatus.Unsupported(CloseMessage.NoDecoder(null)))
            .forEach { assertEquals(null, face(it).cue, "$it") }
        assertEquals(R.string.app_grid_play, TileLook.clickLabel(tile(TileStatus.Paused), enlarged = false))
        assertEquals(R.string.app_preview_retry, TileLook.clickLabel(tile(TileStatus.Failed(CloseMessage.StreamGone)), enlarged = false))
        assertEquals(R.string.app_usb_grabber_preview_full_screen, TileLook.clickLabel(tile(playing), enlarged = false))
        listOf(TileStatus.Queued, TileStatus.InWindow, TileStatus.NoAccess, TileStatus.Offline(null), TileStatus.Live(PreviewPhase.Connecting(0)))
            .forEach { assertEquals(null, TileLook.clickLabel(tile(it), enlarged = false), "$it") }
        // A label exactly where a tap does something.
        listOf(TileStatus.Queued, playing, TileStatus.Paused, TileStatus.Failed(CloseMessage.NoAccess), TileStatus.InWindow, TileStatus.Live(PreviewPhase.Stopped(null, 0)))
            .forEach { status ->
                val label = TileLook.clickLabel(tile(status), enlarged = false)
                assertEquals(TileLook.tappable(tile(status), shown = true, enlarged = false), label != null, "$status")
            }
    }

    // Spec 10.4: a tap on the enlarged tile takes it back into the grid in every state; TalkBack names it as the app's back arrows (review M3).
    @Test fun theEnlargedTileTakesATapInEveryStateAndNamesItBack() {
        listOf(
            TileStatus.Queued, playing, TileStatus.Live(PreviewPhase.Reconnecting(1, 1_000)), TileStatus.Live(PreviewPhase.Stopped(null, 0)),
            TileStatus.Paused, TileStatus.Offline(null), TileStatus.NoAccess, TileStatus.InWindow, TileStatus.Failed(CloseMessage.PlayerUnavailable)
        ).forEach { status ->
            assertTrue(TileLook.tappable(tile(status), shown = false, enlarged = true), "$status")
            assertEquals(R.string.app_pref_back, TileLook.clickLabel(tile(status), enlarged = true), "$status")
        }
    }

    // Review M4: a tap on the enlarged tile only takes it back into the grid, so a paused or failed one shows its state without the mark of
    // a play or a retry; back in the grid the mark is there again.
    @Test fun anEnlargedPausedOrFailedTileShowsItsStateWithoutTheMarkOfATap() {
        listOf(TileStatus.Paused, TileStatus.Failed(CloseMessage.PlayerUnavailable)).forEach { status ->
            val enlarged = face(status, enlarged = true)
            assertNull(enlarged.cue, "$status")
            assertEquals(face(status).text, enlarged.text, "$status")
            assertEquals(face(status).copy(cue = null), enlarged, "$status")
        }
        assertEquals(TileCue.PLAY, face(TileStatus.Paused).cue)
        assertEquals(TileCue.RETRY, face(TileStatus.Failed(CloseMessage.PlayerUnavailable)).cue)
    }

    // "Window" where the single preview can play the tile's stream: it connects, plays, reconnects or waits for its stream, its turn or a tap.
    @Test fun windowButtonIsOfferedForAStreamTheSinglePreviewCanPlay() {
        listOf(
            TileStatus.Queued, playing, TileStatus.Live(PreviewPhase.Reconnecting(1, 1_000)), TileStatus.Live(PreviewPhase.Stopped(null, 0)),
            TileStatus.Paused
        ).forEach { assertTrue(GridMachine.windowable(tile(it)), "$it") }
        listOf(
            TileStatus.Offline(null), TileStatus.NoAccess, TileStatus.InWindow, TileStatus.Failed(CloseMessage.PlayerUnavailable),
            TileStatus.Unsupported(CloseMessage.NoDecoder(null))
        ).forEach { assertFalse(GridMachine.windowable(tile(it)), "$it") }
    }

    @Test fun onlyTheShownPageGetsPicturesAndNoneWhileCovered() {
        val grid = opened(*live("1", "2", "3", "4", "5", "6"), perPage = 4).state
        assertEquals(grid.tiles.take(4).map { it.key }.toSet(), pictureTiles(grid, covered = false))
        assertEquals(emptySet(), pictureTiles(grid, covered = true))
        val second = step(grid, Page(1)).state
        assertEquals(second.tiles.drop(4).map { it.key }.toSet(), pictureTiles(second, covered = false))
        listOf(4, 9).forEach { perPage ->
            val big = opened(*live(*(1..16).map { "$it" }.toTypedArray()), perPage = perPage).state
            (0 until GridPages.pageCount(16, perPage)).forEach { page ->
                assertTrue(pictureTiles(step(big, Page(page)).state, covered = false).size <= perPage)
            }
        }
    }

    // A tap changes the grid exactly where the tile offers one: the screen never shows a target that does nothing, nor hides one.
    @Test fun aTileIsTappableExactlyWhereATapDoesSomething() {
        val starts = listOf(
            opened(*live("1", "2", "3", "4", "5")), fourPlaying(), fourPlaying().on(GridInput.Overloaded(0)), limitTwoOnPageOne().second,
            opened(entry("1"), entry("2", online = false, stop = "device_stop"), entry("3", accessible = false), entry("4")),
            fourPlaying().on(GridInput.Single(SinglePreview("2", true)))
        )
        var checked = 0
        starts.forEach { start ->
            (listOf(start) + inputsFor(start).map { start.on(it) }).filter { it.state.active && it.state.ended == null }.forEach { s ->
                val shown = GridPages.indices(s.state.page, s.state.tiles.size, s.state.perPage).map { s.state.tiles[it] }
                shown.forEach { t ->
                    val after = s.on(Tap(t.key))
                    val changes = after.state != s.state || after.effects.isNotEmpty()
                    val enlarged = t.key == s.state.enlarged
                    assertEquals(changes, TileLook.tappable(t, shown = s.state.enlarged == null, enlarged = enlarged), "${t.status} held=${t.held}")
                    checked++
                }
                s.state.tiles.filter { it !in shown }.forEach { t -> assertFalse(TileLook.tappable(t, shown = false, enlarged = false)) }
            }
        }
        assertTrue(checked > 100, "$checked")
    }

    // Final review A.M8: a tile that cannot show a picture (offline, no access, unsupported, failed, in the window) gets no surface, so no
    // renderer of its own; it gets one once it can start again.
    @Test fun onlyTilesThatCanShowAPictureGetASurface() {
        val view = opened(entry("1"), entry("2", online = false), entry("3", accessible = false), entry("4"))
        assertEquals(setOf(view.key("1"), view.key("4")), pictureTiles(view.state, covered = false))
        val window = view.on(GridInput.Single(SinglePreview("4", true)))
        assertEquals(setOf(view.key("1")), pictureTiles(window.state, covered = false))
        val online = view.read(entry("1"), entry("2"), entry("3", accessible = false), entry("4"))
        assertTrue(view.key("2") in pictureTiles(online.state, covered = false))
        val failed = view.feed("1") { PreviewInput.PlaybackUnusable(it.pending) }
        assertTrue(failed.status("1") is TileStatus.Failed)
        assertFalse(view.key("1") in pictureTiles(failed.state, covered = false))
    }

    // Final review B.M3: the thumbnail is decoded at about the tile's size (a power of two smaller), and a picture that is no image or
    // declares a side over 4096 px is not decoded at all.
    @Test fun aThumbnailIsDecodedAtTheTilesSizeAndNeverFromAnOversizedPicture() {
        assertEquals(1, thumbnailSampleSize(480, 270, 480, 270))
        assertEquals(2, thumbnailSampleSize(960, 540, 480, 270))
        assertEquals(4, thumbnailSampleSize(4000, 2250, 600, 300))
        assertEquals(1, thumbnailSampleSize(480, 270, 1200, 900))
        assertEquals(1, thumbnailSampleSize(480, 270, 0, 0))
        assertEquals(1, thumbnailSampleSize(4096, 2304, 4096, 2304))
        assertNull(thumbnailSampleSize(20_000, 20_000, 480, 270))
        assertNull(thumbnailSampleSize(4097, 100, 480, 270))
        assertNull(thumbnailSampleSize(0, 0, 480, 270))
        assertNull(thumbnailSampleSize(-1, 10, 480, 270))
    }
}
