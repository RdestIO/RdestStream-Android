package info.dvkr.screenstream.overlay

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/**
 * Opens the system's "display over other apps" screen for this app - or the list of all apps where a device lacks
 * the per-app one. The floating button and the floating window both need that permission and ask for it this way.
 */
internal fun Context.launchOverlayPermissionSettings() {
    val packageIntent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
    runCatching { startActivity(packageIntent) }
        .recoverCatching { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)) }
}
