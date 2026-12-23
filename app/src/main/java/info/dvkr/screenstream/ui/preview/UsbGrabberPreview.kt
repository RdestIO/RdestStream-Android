package info.dvkr.screenstream.ui.preview

import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.currentWindowSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import info.dvkr.screenstream.common.ui.FloatingWindowGeometry
import info.dvkr.screenstream.usbgrabber.UsbGrabberFormat
import info.dvkr.screenstream.usbgrabber.UsbGrabberPreviewScale
import info.dvkr.screenstream.usbgrabber.UsbGrabberSource
import info.dvkr.screenstream.usbgrabber.usbGrabberPreviewSize
import kotlin.math.roundToInt

/**
 * Counts the calling preview as on screen while the activity is started, so the grabber is held only while
 * someone can see it (a stream keeps its own hold).
 */
@Composable
internal fun UsbGrabberPreviewUser(viewModel: UsbGrabberPreviewViewModel) {
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, viewModel) {
        var counted = false
        val observer = LifecycleEventObserver { owner, _ ->
            val started = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            if (started != counted) {
                counted = started
                if (started) viewModel.addUser() else viewModel.removeUser()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (counted) viewModel.removeUser()
        }
    }
}

/**
 * The grabber's picture, [scale]d into the space this is given and centred - with FILL it overflows that space.
 *
 * A SurfaceView, not a TextureView: the system composites its surface directly, with no extra copy through the
 * app's own rendering, which is the shortest way from a decoded frame to the screen. Its buffers are the grabber's
 * own size, so the frame is drawn once at that size and the display hardware scales it to the view. It sits
 * behind the window, so Compose content on top of it (the controls) still shows.
 */
@Composable
internal fun UsbGrabberPicture(
    format: UsbGrabberFormat,
    scale: UsbGrabberPreviewScale,
    viewModel: UsbGrabberPreviewViewModel,
    modifier: Modifier = Modifier
) {
    AndroidView(
        factory = { context -> SurfaceView(context).apply { holder.addCallback(PreviewSurfaceCallback(viewModel)) } },
        modifier = modifier.scaledPicture(format, scale),
        // The surface is destroyed with the view; the callback has detached it by then. This covers a view
        // released without that callback.
        onRelease = { view -> viewModel.clearSurface(view.holder.surface) },
        update = { view -> view.holder.setFixedSize(format.width, format.height) }
    )
}

/**
 * The same picture for the small preview inside the scrolling Stream tab, as a TextureView. A SurfaceView's
 * surface lives behind the window and is shown through a hole, and inside a scrolled, clipped card that hole
 * lands in the wrong place: it blacked out the whole card and showed the picture below it. A TextureView draws
 * like any other view; the extra copy it costs does not matter at this size.
 */
@Composable
private fun UsbGrabberInlinePicture(format: UsbGrabberFormat, viewModel: UsbGrabberPreviewViewModel, modifier: Modifier = Modifier) {
    AndroidView(
        factory = { context -> TextureView(context).apply { surfaceTextureListener = PreviewTextureListener(viewModel) } },
        modifier = modifier.scaledPicture(format, UsbGrabberPreviewScale.FIT),
        onRelease = { view -> (view.surfaceTextureListener as? PreviewTextureListener)?.release() },
        update = { view ->
            (view.surfaceTextureListener as? PreviewTextureListener)?.setBufferSize(view.surfaceTexture, format.width, format.height)
        }
    )
}

// Main thread only, like every TextureView callback.
private class PreviewTextureListener(private val viewModel: UsbGrabberPreviewViewModel) : TextureView.SurfaceTextureListener {
    private var surface: Surface? = null
    private var bufferWidth = 0
    private var bufferHeight = 0

    // The grabber's own size, so the frame is drawn once at that size and the view scales it.
    fun setBufferSize(surfaceTexture: SurfaceTexture?, width: Int, height: Int) {
        bufferWidth = width
        bufferHeight = height
        surfaceTexture?.setDefaultBufferSize(width, height)
    }

    override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        if (bufferWidth > 0 && bufferHeight > 0) surfaceTexture.setDefaultBufferSize(bufferWidth, bufferHeight)
        surface = Surface(surfaceTexture).also { viewModel.setSurface(it) }
    }

    override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        if (bufferWidth > 0 && bufferHeight > 0) surfaceTexture.setDefaultBufferSize(bufferWidth, bufferHeight)
    }

    // The camera is told to let go first; the texture itself is released by the view (true).
    override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
        release()
        return true
    }

    override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit

    fun release() {
        surface?.let {
            viewModel.clearSurface(it)
            it.release()
        }
        surface = null
    }
}

// surfaceDestroyed returns before the surface goes away: the camera is told to let go of it first.
private class PreviewSurfaceCallback(private val viewModel: UsbGrabberPreviewViewModel) : SurfaceHolder.Callback {
    override fun surfaceCreated(holder: SurfaceHolder) = viewModel.setSurface(holder.surface)

    // The renderer reads the surface's size on every frame.
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) = viewModel.clearSurface(holder.surface)
}

private fun Modifier.scaledPicture(format: UsbGrabberFormat, scale: UsbGrabberPreviewScale): Modifier = layout { measurable, constraints ->
    val frameWidth = if (constraints.hasBoundedWidth) constraints.maxWidth else format.width
    val frameHeight = if (constraints.hasBoundedHeight) constraints.maxHeight else format.height
    val size = usbGrabberPreviewSize(frameWidth.toFloat(), frameHeight.toFloat(), format.width, format.height, scale)
    val width = size.width.roundToInt().coerceAtLeast(1)
    val height = size.height.roundToInt().coerceAtLeast(1)
    val placeable = measurable.measure(Constraints.fixed(width, height))
    layout(frameWidth, frameHeight) { placeable.place((frameWidth - width) / 2, (frameHeight - height) / 2) }
}

/** Why there is no picture, in the grabber's own words. */
@Composable
internal fun UsbGrabberPreviewMessage(state: UsbGrabberPreviewViewModel.State.Unavailable, modifier: Modifier = Modifier) {
    Text(
        text = stringResource(id = UsbGrabberSource.errorMessageRes(state.error)),
        modifier = modifier,
        color = Color.White,
        textAlign = TextAlign.Center,
        style = MaterialTheme.typography.bodyMedium
    )
}

/**
 * The small preview on the Stream tab, shown only on request: the picture in its own shape, at most
 * [INLINE_MAX_HEIGHT] high and never more than [INLINE_MAX_WINDOW_SHARE] of the window, centred - the rest of the tab
 * stays in reach. It takes no touch at all: a drag that starts on it scrolls the tab like anywhere else, and the
 * buttons above it open the larger views.
 */
@Composable
internal fun UsbGrabberInlinePreview(
    viewModel: UsbGrabberPreviewViewModel,
    modifier: Modifier = Modifier
) {
    UsbGrabberPreviewUser(viewModel)
    val state = viewModel.state.collectAsStateWithLifecycle()
    val windowHeight = with(LocalDensity.current) { currentWindowSize().height.toDp() }
    val maxHeight = minOf(INLINE_MAX_HEIGHT, windowHeight * INLINE_MAX_WINDOW_SHARE)
    val current = state.value
    val aspectRatio = (current as? UsbGrabberPreviewViewModel.State.Showing)?.format
        ?.let { it.width / it.height.toFloat() }
        ?.takeIf { it.isFinite() && it > 0F }
        ?: FloatingWindowGeometry.DEFAULT_ASPECT_RATIO

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Box(
            // As high as allowed, as wide as the shape asks - or the full width, and lower, on a narrow window.
            modifier = Modifier
                .heightIn(max = maxHeight)
                .aspectRatio(aspectRatio, matchHeightConstraintsFirst = true)
                .background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            when (current) {
                is UsbGrabberPreviewViewModel.State.Showing ->
                    UsbGrabberInlinePicture(current.format, viewModel, Modifier.matchParentSize())

                is UsbGrabberPreviewViewModel.State.Unavailable ->
                    UsbGrabberPreviewMessage(current, Modifier.padding(horizontal = 12.dp))

                UsbGrabberPreviewViewModel.State.Idle, UsbGrabberPreviewViewModel.State.Opening ->
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), color = Color.White, strokeWidth = 2.dp)
            }
        }
    }
}

private val INLINE_MAX_HEIGHT = 170.dp
private const val INLINE_MAX_WINDOW_SHARE = 0.3F
