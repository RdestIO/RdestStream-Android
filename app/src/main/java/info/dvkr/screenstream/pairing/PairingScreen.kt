package info.dvkr.screenstream.pairing

import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import info.dvkr.screenstream.R
import info.dvkr.screenstream.network.unexpectedAnswerText

@Composable
internal fun PairingScreen(
    state: PairingViewModel.State,
    settingsData: PairingSettings.Data,
    onPair: (serverBaseUrl: String, pin: String, deviceName: String) -> Unit,
    modifier: Modifier = Modifier
) {
    val isPairing = state is PairingViewModel.State.Pairing
    val error = (state as? PairingViewModel.State.Error)?.error

    var serverUrl by rememberSaveable(settingsData.serverBaseUrl) { mutableStateOf(settingsData.serverBaseUrl) }
    var pin by rememberSaveable { mutableStateOf("") }
    var deviceName by rememberSaveable { mutableStateOf(Build.MODEL) }
    var qrError by rememberSaveable { mutableStateOf(false) }
    var qrPendingConfirm by remember { mutableStateOf<QrPairingPayload?>(null) }

    val context = LocalContext.current

    fun pairFromQr(payload: QrPairingPayload) {
        serverUrl = payload.serverBaseUrl
        pin = payload.pin
        onPair(payload.serverBaseUrl, payload.pin, deviceName.trim().ifBlank { Build.MODEL })
    }

    val scanQrLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        val contents = result.contents ?: return@rememberLauncherForActivityResult // scan cancelled
        val payload = parsePairingQr(contents)
        if (payload == null) {
            qrError = true
        } else {
            qrError = false
            // Pair straight away only when the QR points at the server this device
            // already knows; any other target needs an explicit user confirmation
            // (a malicious QR must not silently re-point the device).
            val knownServer = settingsData.serverBaseUrl.trimEnd('/')
            if (knownServer.isNotBlank() && knownServer.equals(payload.serverBaseUrl.trimEnd('/'), ignoreCase = true)) {
                pairFromQr(payload)
            } else {
                qrPendingConfirm = payload
            }
        }
    }

    qrPendingConfirm?.let { payload ->
        AlertDialog(
            onDismissRequest = { qrPendingConfirm = null },
            title = { Text(text = stringResource(R.string.app_pairing_qr_confirm_title)) },
            text = { Text(text = stringResource(R.string.app_pairing_qr_confirm_message, payload.serverHost())) },
            confirmButton = {
                TextButton(onClick = { qrPendingConfirm = null; pairFromQr(payload) }) {
                    Text(text = stringResource(R.string.app_pairing_pair))
                }
            },
            dismissButton = {
                TextButton(onClick = { qrPendingConfirm = null }) {
                    Text(text = stringResource(R.string.app_pairing_qr_confirm_cancel))
                }
            }
        )
    }

    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        ElevatedCard(
            modifier = Modifier
                .padding(16.dp)
                .widthIn(max = 480.dp)
                .fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = stringResource(R.string.app_pairing_title),
                    style = MaterialTheme.typography.titleLarge,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = stringResource(R.string.app_pairing_description),
                    modifier = Modifier.padding(top = 8.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center
                )

                OutlinedButton(
                    onClick = {
                        qrError = false
                        scanQrLauncher.launch(
                            ScanOptions()
                                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                                .setPrompt(context.getString(R.string.app_pairing_scan_prompt))
                                .setBeepEnabled(false)
                                // Our own activity, so the camera follows the device instead of the
                                // landscape the library's manifest pins it to - see PairingQrScanActivity.
                                .setCaptureActivity(PairingQrScanActivity::class.java)
                                // Still needed with our activity: this stops the library from pinning
                                // whatever orientation the scanner happened to open in.
                                .setOrientationLocked(false)
                        )
                    },
                    modifier = Modifier.padding(top = 16.dp),
                    enabled = isPairing.not(),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Text(text = stringResource(R.string.app_pairing_scan_qr))
                }

                if (qrError) {
                    Text(
                        text = stringResource(R.string.app_pairing_error_invalid_qr),
                        modifier = Modifier.padding(top = 8.dp),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center
                    )
                }

                // No server is built in: the address is typed here or comes from a pairing QR code.
                OutlinedTextField(
                    value = serverUrl,
                    onValueChange = { serverUrl = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 16.dp),
                    enabled = isPairing.not(),
                    label = { Text(text = stringResource(R.string.app_pairing_server_url)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    singleLine = true
                )

                OutlinedTextField(
                    value = deviceName,
                    onValueChange = { deviceName = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    enabled = isPairing.not(),
                    label = { Text(text = stringResource(R.string.app_pairing_device_name)) },
                    singleLine = true
                )

                Text(
                    text = stringResource(R.string.app_pairing_pin),
                    modifier = Modifier.padding(top = 16.dp),
                    style = MaterialTheme.typography.bodyMedium
                )

                PinInput(
                    pin = pin,
                    onPinChange = { pin = it },
                    enabled = isPairing.not(),
                    modifier = Modifier.padding(top = 8.dp)
                )

                if (error != null) {
                    Text(
                        text = error.toMessage(),
                        modifier = Modifier.padding(top = 16.dp),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center
                    )
                }

                Button(
                    onClick = { onPair(serverUrl.trim(), pin, deviceName.trim().ifBlank { Build.MODEL }) },
                    modifier = Modifier.padding(top = 16.dp),
                    enabled = isPairing.not() && serverUrl.isNotBlank() && pin.length == PIN_LENGTH,
                    shape = MaterialTheme.shapes.medium
                ) {
                    if (isPairing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            color = LocalContentColor.current,
                            strokeWidth = 2.dp
                        )
                        Spacer(modifier = Modifier.size(ButtonDefaults.IconSpacing))
                    }
                    Text(
                        text = stringResource(R.string.app_pairing_pair),
                        style = MaterialTheme.typography.titleMedium
                    )
                }
            }
        }
    }
}

private const val PIN_LENGTH = 6

internal data class QrPairingPayload(val serverBaseUrl: String, val pin: String)

/**
 * Parses the pairing QR payload generated by the web panel:
 * `rdeststream://pair?server=<base-url>&pin=<6 digits>`.
 * Returns null for anything else (foreign QR codes, malformed URIs). The
 * server URL must be https — a QR must not be able to downgrade the token
 * exchange to cleartext or point the phone at a plain-HTTP endpoint.
 */
internal fun parsePairingQr(contents: String): QrPairingPayload? {
    val uri = runCatching { Uri.parse(contents.trim()) }.getOrNull() ?: return null
    if (uri.scheme?.equals("rdeststream", ignoreCase = true) != true) return null
    if (uri.host?.equals("pair", ignoreCase = true) != true) return null
    val server = runCatching { uri.getQueryParameter("server") }.getOrNull()?.trim().orEmpty()
    val pin = runCatching { uri.getQueryParameter("pin") }.getOrNull()?.trim().orEmpty()
    if (!server.startsWith("https://", ignoreCase = true)) return null
    if (pin.length != PIN_LENGTH || pin.any { it.isDigit().not() }) return null
    return QrPairingPayload(server, pin)
}

/** Host part of the scanned server URL, for the confirmation dialog. */
internal fun QrPairingPayload.serverHost(): String =
    runCatching { Uri.parse(serverBaseUrl).host }.getOrNull() ?: serverBaseUrl

@Composable
private fun PinInput(
    pin: String,
    onPinChange: (String) -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier
) {
    BasicTextField(
        value = pin,
        onValueChange = { value -> onPinChange(value.filter { it.isDigit() }.take(PIN_LENGTH)) },
        modifier = modifier,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
        singleLine = true,
        decorationBox = { _ ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                repeat(PIN_LENGTH) { index ->
                    val digit = pin.getOrNull(index)?.toString().orEmpty()
                    val active = enabled && index == pin.length
                    Box(
                        modifier = Modifier
                            .size(width = 40.dp, height = 52.dp)
                            .border(
                                width = if (active) 2.dp else 1.dp,
                                color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                                shape = MaterialTheme.shapes.small
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(text = digit, style = MaterialTheme.typography.headlineSmall)
                    }
                }
            }
        }
    )
}

@Composable
internal fun PairingApiError.toMessage(): String = when (this) {
    is PairingApiError.InvalidPinFormat -> stringResource(R.string.app_pairing_error_invalid_pin_format)
    is PairingApiError.PinNotFound -> stringResource(R.string.app_pairing_error_pin_not_found)
    is PairingApiError.PinExpired -> stringResource(R.string.app_pairing_error_pin_expired)
    is PairingApiError.RateLimited -> stringResource(R.string.app_pairing_error_rate_limited)
    is PairingApiError.InvalidToken -> stringResource(R.string.app_pairing_error_invalid_token)
    is PairingApiError.Network -> stringResource(R.string.app_pairing_error_network)
    is PairingApiError.InsecureServer -> stringResource(R.string.app_preview_https_required)
    is PairingApiError.NotStored -> stringResource(R.string.app_pairing_error_not_stored)
    is PairingApiError.Unexpected -> stringResource(R.string.app_pairing_error_unexpected, unexpectedAnswerText(statusCode, errorCode))
}
