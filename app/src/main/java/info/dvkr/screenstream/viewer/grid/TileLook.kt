package info.dvkr.screenstream.viewer.grid

import androidx.annotation.StringRes
import info.dvkr.screenstream.R
import info.dvkr.screenstream.viewer.PreviewPhase
import info.dvkr.screenstream.viewer.PreviewText
import info.dvkr.screenstream.viewer.SoundButton
import info.dvkr.screenstream.viewer.text

/**
 * What a tile shows for its state. [picture]: its surface shows the stream, the last frame included; otherwise the tile covers it.
 * [sound]: the sound button, only while the tile plays. [thumbnail]: a paused tile shows its stream's thumbnail where its surface has no
 * frame.
 */
internal data class TileLook(val picture: Boolean, val progress: Boolean, val text: PreviewText?, val sound: SoundButton?, val thumbnail: Boolean) {

    companion object {
        /** [sound]: the tile heard ([GridState.sound]). A held tile looks like its [GridTile.status]. */
        fun of(tile: GridTile, sound: Long?): TileLook = when (val status = tile.status) {
            TileStatus.Queued -> TileLook(picture = false, progress = true, text = null, sound = null, thumbnail = false)
            is TileStatus.Live -> when (val phase = status.phase) {
                is PreviewPhase.Connecting, is PreviewPhase.Reconnecting -> TileLook(true, true, PreviewText(R.string.app_preview_connecting), null, false)
                is PreviewPhase.Playing -> TileLook(true, false, null, soundButton(tile, sound), false)
                // A closed machine never stays on a tile: the grid settles it at once.
                is PreviewPhase.Stopped, is PreviewPhase.Closed ->
                    TileLook(true, false, stopped((phase as? PreviewPhase.Stopped)?.reason?.text), null, false)
            }
            is TileStatus.Offline -> TileLook(false, false, stopped(status.reason?.text), null, false)
            TileStatus.NoAccess -> TileLook(false, false, PreviewText(R.string.app_grid_no_access), null, false)
            is TileStatus.Unsupported -> TileLook(false, false, status.message.text, null, false)
            is TileStatus.Failed -> TileLook(false, false, status.message.text, null, false)
            TileStatus.Paused -> TileLook(true, false, PreviewText(R.string.app_grid_paused), null, thumbnail = true)
            TileStatus.InWindow -> TileLook(false, false, PreviewText(R.string.app_grid_in_window), null, false)
        }

        /**
         * What a tap does, named for TalkBack, where it does something ([tappable]): the [enlarged] tile goes back into the grid, named as
         * the app's back arrows; a playing tile goes full screen; a paused one plays; a failed one tries again.
         */
        @StringRes
        fun clickLabel(tile: GridTile, enlarged: Boolean): Int? = if (enlarged) R.string.app_pref_back else when (val status = tile.status) {
            is TileStatus.Live -> if (status.phase is PreviewPhase.Playing) R.string.app_usb_grabber_preview_full_screen else null
            TileStatus.Paused -> R.string.app_grid_play
            is TileStatus.Failed -> R.string.app_preview_retry
            else -> null
        }

        /**
         * A tap does something ([GridMachine]'s `tap`): on the [enlarged] tile in every state; else a playing, paused or failed tile of the
         * page [shown] while the grid is active and no tile is enlarged.
         */
        fun tappable(tile: GridTile, shown: Boolean, enlarged: Boolean): Boolean = enlarged || shown && when (val status = tile.status) {
            is TileStatus.Live -> status.phase is PreviewPhase.Playing
            TileStatus.Paused, is TileStatus.Failed -> true
            else -> false
        }

        private fun soundButton(tile: GridTile, sound: Long?): SoundButton = when {
            tile.audio -> if (sound == tile.key) SoundButton.ON else SoundButton.MUTED
            tile.audioAbsent -> SoundButton.ABSENT
            else -> SoundButton.UNAVAILABLE
        }

        private fun stopped(reason: Int?): PreviewText = PreviewText(reason ?: R.string.app_preview_stream_stopped)
    }
}

/** The mark in a tile's centre for what a tap does: [PLAY] a paused tile, [RETRY] a failed one. */
internal enum class TileCue { PLAY, RETRY }

/**
 * The tile as drawn, from its [TileLook] and its surface: [drawn] a frame since it was attached, [failed] the grid player could not draw
 * to it. A failed surface shows the single preview's words for it; a thumbnail only where the paused tile's surface has no frame.
 */
internal data class TileFace(val picture: Boolean, val thumbnail: Boolean, val text: PreviewText?, val progress: Boolean, val cue: TileCue?) {

    /** The tile's state description, for a state shown without words: it plays or connects. Shown words are the tile's text instead. */
    fun spoken(status: TileStatus): PreviewText? = if (text != null) null else when (status) {
        TileStatus.Queued -> PreviewText(R.string.app_preview_connecting)
        is TileStatus.Live -> PreviewText(R.string.app_preview_live)
        else -> null
    }

    companion object {
        /** [enlarged]: a tap only takes the tile back into the grid, so no mark of a play or a retry. */
        fun of(tile: GridTile, look: TileLook, drawn: Boolean, failed: Boolean, hasThumbnail: Boolean, enlarged: Boolean): TileFace = when {
            failed -> TileFace(picture = false, thumbnail = false, text = PreviewText(R.string.app_preview_unavailable), progress = false, cue = null)
            else -> TileFace(
                look.picture, look.thumbnail && !drawn && hasThumbnail, look.text, look.progress,
                cue = if (enlarged) null else when (tile.status) {
                    TileStatus.Paused -> TileCue.PLAY
                    is TileStatus.Failed -> TileCue.RETRY
                    else -> null
                }
            )
        }
    }
}

/** The largest side of a thumbnail the grid decodes: the server sends about 480 px. */
internal const val MAX_THUMBNAIL_SIDE: Int = 4096

/**
 * How much to shrink a thumbnail of [width] × [height] while decoding (`inSampleSize`): the largest power of two that keeps it at least
 * [targetWidth] × [targetHeight]; 1 without a target. Null when it is no picture or a side is over [MAX_THUMBNAIL_SIDE]: not decoded.
 */
internal fun thumbnailSampleSize(width: Int, height: Int, targetWidth: Int, targetHeight: Int): Int? {
    if (width <= 0 || height <= 0 || width > MAX_THUMBNAIL_SIDE || height > MAX_THUMBNAIL_SIDE) return null
    if (targetWidth <= 0 || targetHeight <= 0) return 1
    var sample = 1
    while (width / (sample * 2) >= targetWidth && height / (sample * 2) >= targetHeight) sample *= 2
    return sample
}

/** The tiles that get a surface ([pictureKeys]), none while the grid is covered. At most a page's worth. */
internal fun pictureTiles(state: GridState, covered: Boolean): Set<Long> = if (covered) emptySet() else state.pictureKeys()
