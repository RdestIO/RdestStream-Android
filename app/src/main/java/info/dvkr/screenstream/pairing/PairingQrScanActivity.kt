package info.dvkr.screenstream.pairing

import com.journeyapps.barcodescanner.CaptureActivity

/**
 * The QR scanner, declared by US so it can follow the device the way every other screen does.
 *
 * zxing-android-embedded ships its own `CaptureActivity` with `android:screenOrientation="sensorLandscape"`
 * baked into the library manifest, which is why the camera always came up sideways on a phone held
 * upright. `ScanOptions.setOrientationLocked(false)` does not help: it only stops the library from
 * PINNING the orientation at runtime, and nothing at runtime can loosen what the manifest already
 * fixed - a manifest `screenOrientation` is the activity's requested orientation from the moment it
 * is created.
 *
 * So this subclass adds no code at all; the fix is entirely in how it is declared in our manifest,
 * with no `screenOrientation` attribute. "Unspecified" means the activity behaves like
 * [info.dvkr.screenstream.SingleActivity]: it rotates with the device when the user has auto-rotate
 * on, and stays put when they have locked the screen. That is closer to "follow the screen" than
 * forcing the sensor, which would override a deliberate rotation lock.
 *
 * Subclassing rather than overriding the library's own declaration with `tools:replace`: this way the
 * library's activity is left exactly as its authors wrote it, and a future version of the library
 * cannot silently change what we thought we had configured.
 */
public class PairingQrScanActivity : CaptureActivity()
