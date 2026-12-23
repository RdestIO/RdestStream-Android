package info.dvkr.screenstream.ui.viewer

import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import info.dvkr.screenstream.R
import info.dvkr.screenstream.ui.preview.ControlPill
import info.dvkr.screenstream.viewer.PreviewText
import info.dvkr.screenstream.viewer.SoundButton
import info.dvkr.screenstream.viewer.grid.GridPages
import info.dvkr.screenstream.viewer.grid.GridTile
import info.dvkr.screenstream.viewer.grid.TileCue
import info.dvkr.screenstream.viewer.grid.TileFace
import info.dvkr.screenstream.viewer.grid.TileLook
import info.dvkr.screenstream.viewer.grid.ViewGridController
import info.dvkr.screenstream.viewer.grid.thumbnailSampleSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val DEFAULT_ASPECT_RATIO = 16F / 9F

/**
 * One tile: its stream's picture when it has one ([picture], the page shown and not covered), else the tile's colour; its thumbnail; its
 * name on top, the sound control's box at the top end, its state and mark below the name. Every tap on the tile goes through [TileTaps].
 * [enlarged]: the tile over the whole grid; [onWindow] ("Window", its own button at the bottom end) only there.
 */
@Composable
internal fun GridTileView(
    tile: GridTile,
    look: TileLook,
    picture: Boolean,
    tappable: Boolean,
    enlarged: Boolean,
    chrome: TileChrome,
    textLines: Int,
    drawnSurfaces: Set<Surface>,
    failedSurfaces: Set<Surface>,
    thumbnail: ByteArray?,
    onWindow: (() -> Unit)?,
    controller: ViewGridController,
    modifier: Modifier = Modifier
) {
    val surface = remember { mutableStateOf<Surface?>(null) }
    val shown = surface.value?.takeIf { picture }
    val drawn = shown != null && shown in drawnSurfaces
    val failed = shown != null && shown in failedSurfaces
    val face = TileFace.of(tile, look, drawn = drawn, failed = failed, hasThumbnail = thumbnail != null, enlarged = enlarged)
    val ratio = if (tile.videoWidth > 0 && tile.videoHeight > 0) tile.videoWidth.toFloat() / tile.videoHeight else DEFAULT_ASPECT_RATIO
    val spoken = face.spoken(tile.status)?.let { text(it) }
    val clickLabel = TileLook.clickLabel(tile, enlarged)?.let { stringResource(id = it) }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val currentTappable = rememberUpdatedState(tappable)
    val currentSound = rememberUpdatedState(look.sound)

    Box(
        modifier = modifier
            .background(Color.Black)
            .clipToBounds()
            .pointerInput(tile.key, rtl) {
                detectTapGestures { at ->
                    when (TileTaps.of(at.x.toDp().value, at.y.toDp().value, size.width.toDp().value, rtl, currentSound.value, currentTappable.value)) {
                        TileTap.SOUND -> controller.soundTap(tile.key)
                        TileTap.TILE -> controller.tap(tile.key)
                        TileTap.NOTHING -> Unit
                    }
                }
            }
            .semantics(mergeDescendants = true) {
                if (spoken != null) stateDescription = spoken
                // A tile a tap does nothing for is no button for TalkBack either.
                if (tappable) {
                    role = Role.Button
                    onClick(label = clickLabel) {
                        controller.tap(tile.key)
                        true
                    }
                }
            }
    ) {
        if (picture) {
            TilePicture(
                key = tile.key,
                controller = controller,
                surface = surface,
                modifier = Modifier
                    .align(Alignment.Center)
                    .aspectRatio(ratio)
            )
        }
        if (face.thumbnail && thumbnail != null) {
            Thumbnail(
                bytes = thumbnail,
                modifier = Modifier
                    .align(Alignment.Center)
                    .aspectRatio(ratio)
            )
        }
        // The surface keeps the last frame of an earlier state; only the tile's own states show it.
        if (!face.picture && !face.thumbnail) Box(modifier = Modifier.matchParentSize().background(Color.Black))

        // One column: the state stays below the name at any font size.
        Column(modifier = Modifier.fillMaxSize().padding(chrome.edgeDp.dp)) {
            NameRow(name = tile.entry.name, chrome = chrome, soundBox = look.sound != null)
            StateContent(face = face, chrome = chrome, textLines = textLines, modifier = Modifier.fillMaxWidth().weight(1F))
        }
        look.sound?.let { sound -> SoundBox(sound = sound, chrome = chrome, onSound = { controller.soundTap(tile.key) }, modifier = Modifier.align(Alignment.TopEnd)) }
        onWindow?.let { WindowButton(onClick = it, modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp)) }
    }
}

/** "Window", as on the single preview's full screen. A clickable of its own: it takes its taps before the tile's [TileTaps]. */
@Composable
private fun WindowButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    ControlPill(onClick = onClick, modifier = modifier) {
        Icon(painter = painterResource(R.drawable.picture_in_picture_24px), contentDescription = null, modifier = Modifier.size(20.dp))
        Spacer(modifier = Modifier.width(8.dp))
        Text(text = stringResource(id = R.string.app_preview_window), style = MaterialTheme.typography.labelLarge)
    }
}

/**
 * Where a tap on a tile goes: the sound control's [SOUND_BOX_DP] box at the top end, while the tile has one, takes the tap in every state
 * and plays or mutes only while [SoundButton.enabled]; elsewhere the tile takes it where a tap does something there ([tappable]).
 */
internal object TileTaps {
    const val SOUND_BOX_DP: Float = 48F

    fun of(xDp: Float, yDp: Float, widthDp: Float, rtl: Boolean, sound: SoundButton?, tappable: Boolean): TileTap {
        val inSoundBox = sound != null && yDp < SOUND_BOX_DP && if (rtl) xDp < SOUND_BOX_DP else xDp >= widthDp - SOUND_BOX_DP
        return when {
            inSoundBox -> if (sound?.enabled == true) TileTap.SOUND else TileTap.NOTHING
            tappable -> TileTap.TILE
            else -> TileTap.NOTHING
        }
    }
}

internal enum class TileTap { SOUND, TILE, NOTHING }

/**
 * A TextureView: it draws as part of the window, so tiles stack, scroll and page like any view. A new [Surface] goes to the controller for
 * each texture, and the texture and that surface are released only once the controller says no player draws to them.
 */
@Composable
private fun TilePicture(key: Long, controller: ViewGridController, surface: MutableState<Surface?>, modifier: Modifier = Modifier) {
    val main = remember { Handler(Looper.getMainLooper()) }
    val surfaces = remember {
        TileSurfaces<SurfaceTexture, Surface>(
            key = key,
            attach = { tileKey, attached -> controller.attachSurface(tileKey, attached) },
            detach = { key, surface, released -> controller.detachSurface(key, surface, released) },
            newSurface = { texture -> Surface(texture) },
            releaseSurface = { released -> released.release() },
            releaseTexture = { texture -> main.post { texture.release() } },
            onSurface = { surface.value = it }
        )
    }
    AndroidView(
        factory = { context -> TextureView(context).apply { surfaceTextureListener = TileTextureListener(surfaces) } },
        modifier = modifier,
        update = { surfaces.bind(key) },
        // A view released without its texture destroyed first: let go of its surface all the same.
        onRelease = { surfaces.destroyed() }
    )
}

// Main thread, like every SurfaceTextureListener callback.
private class TileTextureListener(private val surfaces: TileSurfaces<SurfaceTexture, Surface>) : TextureView.SurfaceTextureListener {
    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) = surfaces.available(texture)

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit

    // False: the texture stays the tile's until the controller lets go of its surface, which may be later than this.
    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        surfaces.destroyed()
        return false
    }

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
}

/**
 * A tile view's surfaces, [T] its textures and [S] their surfaces. Each texture gets a new surface, attached under [key]. A surface is
 * detached when its texture goes, or when the view comes to serve another tile ([bind]); then the new tile gets a new surface of the same
 * texture only after the old one is released, so no player draws one tile into another's surface. A surface is released only in its
 * `released`, a texture only once it is destroyed and all its surfaces are released; nothing waits for a `released` that is late or never
 * comes. Main thread only.
 */
internal class TileSurfaces<T : Any, S : Any>(
    private var key: Long,
    private val attach: (key: Long, surface: S) -> Unit,
    private val detach: (key: Long, surface: S, released: () -> Unit) -> Unit,
    private val newSurface: (T) -> S,
    private val releaseSurface: (S) -> Unit,
    private val releaseTexture: (T) -> Unit,
    private val onSurface: (S?) -> Unit = {}
) {
    private class Texture<T>(val texture: T) {
        var destroyed = false
        var surfaces = 0
    }

    private var texture: Texture<T>? = null
    private var surface: S? = null
    private var moving = false

    fun available(texture: T) {
        destroyed()
        val next = Texture(texture)
        this.texture = next
        attachFrom(next)
    }

    /** Always false, the listener's answer: the texture is released here, later. */
    fun destroyed(): Boolean {
        val current = texture ?: return false
        texture = null
        moving = false
        current.destroyed = true
        val attached = surface
        if (attached != null) {
            letGo(current, attached, key) {}
        } else if (current.surfaces == 0) {
            releaseTexture(current.texture)
        }
        return false
    }

    fun bind(key: Long) {
        if (key == this.key) return
        val old = this.key
        this.key = key
        val current = texture ?: return
        val attached = surface ?: return
        moving = true
        letGo(current, attached, old) {
            if (texture === current && moving) {
                moving = false
                attachFrom(current)
            }
        }
    }

    private fun attachFrom(current: Texture<T>) {
        val next = newSurface(current.texture)
        current.surfaces++
        surface = next
        onSurface(next)
        attach(key, next)
    }

    private fun letGo(current: Texture<T>, attached: S, underKey: Long, then: () -> Unit) {
        surface = null
        onSurface(null)
        detach(underKey, attached) {
            releaseSurface(attached)
            current.surfaces--
            if (current.destroyed && current.surfaces == 0) releaseTexture(current.texture)
            then()
        }
    }
}

/** The paused tile's thumbnail, decoded off the main thread at about the tile's size. */
@Composable
private fun Thumbnail(bytes: ByteArray, modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier = modifier) {
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth else 0
        val height = if (constraints.hasBoundedHeight) constraints.maxHeight else 0
        val image = produceState<ImageBitmap?>(initialValue = null, bytes, width, height) {
            value = withContext(Dispatchers.Default) { decodeThumbnail(bytes, width, height) }
        }
        image.value?.let { Image(bitmap = it, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
    }
}

// The declared size first: a picture over the bounds, or one that does not decode, is no thumbnail rather than a memory spike.
private fun decodeThumbnail(bytes: ByteArray, width: Int, height: Int): ImageBitmap? {
    try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val sample = thumbnailSampleSize(bounds.outWidth, bounds.outHeight, width, height) ?: return null
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
    } catch (cause: OutOfMemoryError) {
        return null
    } catch (cause: Exception) {
        return null
    }
}

// The words merge into the tile's semantics after its name; the progress stays out of them, and the mark has no description.
@Composable
private fun StateContent(face: TileFace, chrome: TileChrome, textLines: Int, modifier: Modifier = Modifier) {
    val words = face.text
    if (words == null && !face.progress && face.cue == null) return
    Column(
        modifier = modifier.padding(top = chrome.edgeDp.dp),
        verticalArrangement = Arrangement.spacedBy(chrome.edgeDp.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (face.progress) {
            Box(
                modifier = Modifier
                    .clearAndSetSemantics { }
                    .background(Scrim, CircleShape)
                    .padding(4.dp)
            ) {
                CircularProgressIndicator(modifier = Modifier.size((chrome.progressDp - 8).dp), color = Color.White, strokeWidth = 3.dp)
            }
        }
        face.cue?.let { cue ->
            Icon(
                painter = painterResource(if (cue == TileCue.PLAY) R.drawable.grid_play_24px else R.drawable.refresh_24px),
                contentDescription = null,
                modifier = Modifier
                    .background(Scrim, CircleShape)
                    .padding(4.dp)
                    .size((chrome.progressDp - 8).dp),
                tint = Color.White
            )
        }
        if (words != null) {
            Text(
                text = text(words),
                modifier = Modifier
                    .background(Scrim, MaterialTheme.shapes.small)
                    .padding(horizontal = chrome.padHDp.dp, vertical = chrome.textPadVDp.dp),
                color = Color.White,
                textAlign = TextAlign.Center,
                maxLines = textLines,
                overflow = TextOverflow.Ellipsis,
                style = chrome.textStyle()
            )
        }
    }
}

/** The name, one line, ellipsized; room kept at the end for the sound control's box when the tile has one. */
@Composable
private fun NameRow(name: String, chrome: TileChrome, soundBox: Boolean, modifier: Modifier = Modifier) {
    Row(modifier = modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = name,
            modifier = Modifier
                .weight(1F, fill = false)
                .background(PillColor, CircleShape)
                .padding(horizontal = chrome.padHDp.dp, vertical = chrome.padVDp.dp),
            color = Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = chrome.nameStyle()
        )
        if (soundBox) Spacer(modifier = Modifier.width((TileTaps.SOUND_BOX_DP - chrome.edgeDp).dp))
    }
}

/**
 * The sound control: a button named for what it does, greyed and disabled while no audio arrives, and named for the missing sound once the
 * tile knows its stream has none. Its box takes every tap on it (the tile routes them through [TileTaps]); TalkBack reaches it on its own.
 */
@Composable
private fun SoundBox(sound: SoundButton, chrome: TileChrome, onSound: () -> Unit, modifier: Modifier = Modifier) {
    val label = stringResource(id = sound.description)
    Box(
        modifier = modifier
            .size(TileTaps.SOUND_BOX_DP.dp)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = label
                onClick {
                    if (sound.enabled) onSound()
                    sound.enabled
                }
                if (!sound.enabled) disabled()
            },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            painter = painterResource(if (sound == SoundButton.ON) R.drawable.volume_up_24px else R.drawable.volume_off_24px),
            contentDescription = null,
            modifier = Modifier
                .background(PillColor, CircleShape)
                .padding(horizontal = chrome.padHDp.dp, vertical = chrome.padVDp.dp)
                .size(chrome.iconDp.dp),
            tint = if (sound.enabled) Color.White else Color.White.copy(alpha = 0.5F)
        )
    }
}

private val PillColor = Color.Black.copy(alpha = 0.55F)
private val Scrim = Color.Black.copy(alpha = 0.6F)

/**
 * The overlays' sizes on a tile: [COMPACT] in a cell under 168 dp wide or, at the font scale, 160 dp tall. The name row (its text grows
 * with the font), then the progress or mark and as many lines of the state as fit, at least one and at most [maxTextLines].
 */
internal enum class TileChrome(
    val edgeDp: Int, val padHDp: Int, val padVDp: Int, val iconDp: Int, val lineSp: Int, val progressDp: Int, val maxTextLines: Int, val textPadVDp: Int
) {
    REGULAR(edgeDp = 8, padHDp = 12, padVDp = 8, iconDp = 20, lineSp = 20, progressDp = 32, maxTextLines = 3, textPadVDp = 4),
    COMPACT(edgeDp = 4, padHDp = 8, padVDp = 4, iconDp = 16, lineSp = 16, progressDp = 24, maxTextLines = 2, textPadVDp = 2);

    fun pillHeightDp(fontScale: Float): Float = maxOf(iconDp.toFloat(), lineSp * fontScale) + 2 * padVDp

    fun textLines(heightDp: Float, fontScale: Float): Int {
        val free = heightDp - 3 * edgeDp - pillHeightDp(fontScale) - progressDp - 2 * textPadVDp
        return (free / (lineSp * fontScale)).toInt().coerceIn(1, maxTextLines)
    }

    fun neededHeightDp(heightDp: Float, fontScale: Float): Float =
        3 * edgeDp + pillHeightDp(fontScale) + progressDp + 2 * textPadVDp + textLines(heightDp, fontScale) * lineSp * fontScale

    companion object {
        fun of(widthDp: Float, heightDp: Float, fontScale: Float): TileChrome =
            if (widthDp < 168F || heightDp / fontScale < 160F) COMPACT else REGULAR

        /** A tile's cell on a page of [count] tiles laid out like the panel, in an area of [areaWidthDp] × [areaHeightDp]. */
        fun cell(areaWidthDp: Float, areaHeightDp: Float, count: Int): Pair<Float, Float> {
            val shape = GridPages.shape(count, portrait = areaHeightDp > areaWidthDp)
            return areaWidthDp / shape.columns to areaHeightDp / shape.rows
        }
    }
}

@Composable
private fun TileChrome.nameStyle(): TextStyle = if (this == TileChrome.REGULAR) MaterialTheme.typography.labelLarge else MaterialTheme.typography.labelSmall

@Composable
private fun TileChrome.textStyle(): TextStyle = if (this == TileChrome.REGULAR) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall

@Composable
private fun text(text: PreviewText): String = if (text.codec != null) stringResource(id = text.id, text.codec) else stringResource(id = text.id)
