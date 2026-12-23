package info.dvkr.screenstream.ui.viewer

import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import info.dvkr.screenstream.R
import info.dvkr.screenstream.SingleActivity
import info.dvkr.screenstream.common.ui.FloatingWindowControls
import info.dvkr.screenstream.ui.preview.ControlPill
import info.dvkr.screenstream.ui.preview.FullScreenWindow
import info.dvkr.screenstream.ui.preview.rememberFloatingWindowRequest
import info.dvkr.screenstream.viewer.CloseMessage
import info.dvkr.screenstream.viewer.PreviewLook
import info.dvkr.screenstream.viewer.PreviewPhase
import info.dvkr.screenstream.viewer.PreviewText
import info.dvkr.screenstream.viewer.PreviewUi
import info.dvkr.screenstream.viewer.SoundButton
import info.dvkr.screenstream.viewer.StreamPreviewController
import info.dvkr.screenstream.viewer.StreamPreviewService
import info.dvkr.screenstream.viewer.leaveFullScreenForAnother
import info.dvkr.screenstream.viewer.moveToWindow
import info.dvkr.screenstream.viewer.text
import kotlinx.coroutines.delay
import org.koin.compose.koinInject
import kotlin.time.Duration.Companion.milliseconds

private const val DEFAULT_ASPECT_RATIO = 16F / 9F

/**
 * The stream preview on full screen, over the whole app, the navigation included, while [StreamPreviewController.fullScreen] is set
 * and a preview is open. It only shows the controller's preview: leaving the app keeps the preview, and only Close or Back ends it.
 */
@Composable
internal fun StreamFullScreenHost(modifier: Modifier = Modifier, controller: StreamPreviewController = koinInject()) {
    val fullScreen = controller.fullScreen.collectAsStateWithLifecycle()
    val ui = controller.ui.collectAsStateWithLifecycle()
    val current = ui.value
    if (fullScreen.value && current != null) StreamFullScreen(ui = current, controller = controller, modifier = modifier)
}

@Composable
private fun StreamFullScreen(ui: PreviewUi, controller: StreamPreviewController, modifier: Modifier = Modifier) {
    // Landscape, bars hidden and the screen kept on: a window flag, so only while this screen is in front.
    val context = LocalContext.current
    FullScreenWindow(controller) { controller.leaveFullScreenForAnother(context) }
    BackHandler { controller.close() }

    // The window takes over: once its service is asked for, the full screen leaves in this same call and the app goes to the back, so the
    // user lands where they were before it. The player plays on; the window shows it on a surface of its own. When the service cannot be
    // asked for, the full screen stays and shows the preview closing as unavailable.
    val activity = LocalActivity.current
    val showWindow = rememberFloatingWindowRequest(show = { requestContext ->
        if (controller.moveToWindow { StreamPreviewService.showWindow(requestContext) }) {
            if (activity is SingleActivity) activity.moveToBackForFloatingWindow() else activity?.moveTaskToBack(true)
        }
    })

    val look = PreviewLook.of(ui)
    val surface = remember { mutableStateOf<Surface?>(null) }
    val failedSurfaces = controller.failedSurfaces.collectAsStateWithLifecycle()
    val surfaceFailed = surface.value?.let { it in failedSurfaces.value } ?: false

    // Over a playing picture the controls hide after 3 s without a touch, and a tap toggles them; otherwise they stay.
    val controlsVisible = remember { mutableStateOf(true) }
    val touches = remember { mutableIntStateOf(0) }
    val onTouch: () -> Unit = { touches.intValue++ }
    LaunchedEffect(look.autoHideControls) {
        controlsVisible.value = true
        onTouch()
    }
    LaunchedEffect(controlsVisible.value, touches.intValue, look.autoHideControls) {
        if (controlsVisible.value && look.autoHideControls) {
            delay(FloatingWindowControls.TIMEOUT_MS.milliseconds)
            controlsVisible.value = false
        }
    }

    Box(modifier = modifier.background(Color.Black)) {
        val ratio = if (ui.videoWidth > 0 && ui.videoHeight > 0) ui.videoWidth.toFloat() / ui.videoHeight else DEFAULT_ASPECT_RATIO
        StreamPicture(
            controller = controller,
            surface = surface,
            modifier = Modifier
                .align(Alignment.Center)
                .aspectRatio(ratio)
        )
        // Before this preview's first frame, and once it has closed, the surface shows nothing of it.
        if (look.picture.not() || surfaceFailed) Box(modifier = Modifier.matchParentSize().background(Color.Black))

        // Over the picture: the SurfaceView would otherwise take the touch.
        Box(
            modifier = Modifier
                .matchParentSize()
                .pointerInput(Unit) {
                    detectTapGestures {
                        controlsVisible.value = controlsVisible.value.not()
                        onTouch()
                    }
                }
        )

        StatusContent(
            look = look,
            surfaceFailed = surfaceFailed,
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 48.dp)
        )

        AnimatedVisibility(
            visible = controlsVisible.value || look.autoHideControls.not(),
            modifier = Modifier.matchParentSize(),
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            FullScreenControls(
                name = ui.name,
                sound = look.sound,
                onClose = controller::close,
                onWindow = if (StreamPreviewService.isWindowSupported && ui.phase !is PreviewPhase.Closed) showWindow else null,
                onSound = {
                    controller.setAudioEnabled(look.sound == SoundButton.MUTED)
                    onTouch()
                },
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.displayCutout)
                    .padding(16.dp)
            )
        }
    }
}

/**
 * A SurfaceView: the system composites its surface directly, the shortest way from a decoded frame to the screen. It sits behind the
 * window, so the Compose content on top of it still shows. The surface goes to the controller from `surfaceCreated` and back from
 * `surfaceDestroyed`, before that returns.
 */
@Composable
private fun StreamPicture(controller: StreamPreviewController, surface: MutableState<Surface?>, modifier: Modifier = Modifier) {
    AndroidView(
        factory = { context -> SurfaceView(context).apply { holder.addCallback(PictureSurfaceCallback(controller, surface)) } },
        modifier = modifier,
        // The surface is destroyed with the view, and the callback has detached it by then; this covers a view released without it.
        onRelease = { view ->
            controller.detachSurface(view.holder.surface)
            surface.value = null
        }
    )
}

// Main thread, like every SurfaceHolder callback.
private class PictureSurfaceCallback(
    private val controller: StreamPreviewController,
    private val surface: MutableState<Surface?>
) : SurfaceHolder.Callback {
    override fun surfaceCreated(holder: SurfaceHolder) {
        surface.value = holder.surface
        controller.attachSurface(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        controller.detachSurface(holder.surface)
        surface.value = null
    }
}

@Composable
private fun StatusContent(look: PreviewLook, surfaceFailed: Boolean, modifier: Modifier = Modifier) {
    val text = when {
        surfaceFailed -> stringResource(id = R.string.app_preview_unavailable)
        else -> look.status?.let { previewText(it.text) }
    }
    val progress = look.progress && surfaceFailed.not()
    if (text == null && progress.not()) return

    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (progress) CircularProgressIndicator(color = Color.White)
        if (text != null) {
            Text(
                text = text,
                modifier = Modifier
                    .background(Color.Black.copy(alpha = 0.6F), MaterialTheme.shapes.small)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                color = Color.White,
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodyLarge
            )
        }
    }
}

@Composable
private fun FullScreenControls(
    name: String,
    sound: SoundButton,
    onClose: () -> Unit,
    onWindow: (() -> Unit)?,
    onSound: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier) {
        ControlPill(onClick = onClose, modifier = Modifier.align(Alignment.TopStart)) {
            Icon(
                painter = painterResource(R.drawable.arrow_back_24px),
                contentDescription = stringResource(id = R.string.app_preview_close),
                modifier = Modifier.size(20.dp)
            )
        }

        ControlPill(onClick = null, modifier = Modifier.align(Alignment.TopCenter).widthIn(max = 360.dp)) {
            Text(text = name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
        }

        ControlPill(onClick = onSound, enabled = sound.enabled, modifier = Modifier.align(Alignment.TopEnd)) {
            Icon(
                painter = painterResource(if (sound == SoundButton.ON) R.drawable.volume_up_24px else R.drawable.volume_off_24px),
                contentDescription = stringResource(id = sound.description),
                modifier = Modifier.size(20.dp)
            )
        }

        if (onWindow != null) {
            ControlPill(onClick = onWindow, modifier = Modifier.align(Alignment.BottomEnd)) {
                Icon(painter = painterResource(R.drawable.picture_in_picture_24px), contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(text = stringResource(id = R.string.app_preview_window), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
internal fun closeMessageText(message: CloseMessage): String = previewText(message.text)

@Composable
private fun previewText(text: PreviewText): String =
    if (text.codec != null) stringResource(id = text.id, text.codec) else stringResource(id = text.id)
