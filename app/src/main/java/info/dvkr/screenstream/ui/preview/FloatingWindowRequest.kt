package info.dvkr.screenstream.ui.preview

import android.content.Context
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import info.dvkr.screenstream.overlay.launchOverlayPermissionSettings

/**
 * Shows a floating window with [show]. Without the "display over other apps" permission it opens that system screen
 * first - the floating button's way of asking - and finishes the request when the user comes back with the
 * permission granted; coming back without it ends the request. Nothing here writes a setting. [onShown] runs once
 * the window was asked for.
 *
 * Only on API 26 and later (TYPE_APPLICATION_OVERLAY).
 */
@Composable
internal fun rememberFloatingWindowRequest(show: (Context) -> Unit, onShown: () -> Unit = {}): () -> Unit {
    val context = LocalContext.current
    val currentShow = rememberUpdatedState(show)
    val currentOnShown = rememberUpdatedState(onShown)
    val waitingForPermission = rememberSaveable { mutableStateOf(false) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (waitingForPermission.value) {
            waitingForPermission.value = false
            if (Settings.canDrawOverlays(context)) {
                currentShow.value.invoke(context)
                currentOnShown.value.invoke()
            }
        }
    }

    return remember(context) {
        {
            if (Settings.canDrawOverlays(context)) {
                currentShow.value.invoke(context)
                currentOnShown.value.invoke()
            } else {
                waitingForPermission.value = true
                context.launchOverlayPermissionSettings()
            }
        }
    }
}
