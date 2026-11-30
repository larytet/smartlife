package com.smartlife.relay.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.smartlife.relay.domain.ShareCode
import com.smartlife.relay.domain.SharedDevice
import com.smartlife.relay.domain.SharingService
import kotlinx.coroutines.launch

/** Draws [text] as a QR code. The share code is upper case, so ZXing picks the compact alphanumeric mode. */
internal fun qrBitmap(text: String, size: Int = 640): Bitmap {
    val hints = mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 2)
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
    val px = IntArray(size * size) { if (m.get(it % size, it / size)) Color.BLACK else Color.WHITE }
    return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
}

private fun copy(context: Context, label: String, text: String) {
    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(label, text))
}

/** QR code and copyable text for one device. Anyone who gets this can switch the device from the same Wi-Fi network. */
@Composable
fun ShareContent(sharing: SharingService, deviceId: String) {
    val context = LocalContext.current
    var device by remember { mutableStateOf<SharedDevice?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(deviceId) {
        sharing.export(deviceId).fold({ device = it }, { error = it.message ?: "Could not prepare the code" })
    }
    val code = remember(device) { device?.let(ShareCode::encode) }
    val qr = remember(code) { code?.let { qrBitmap(it).asImageBitmap() } }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
        when {
            error != null -> Text(error.orEmpty(), color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("share-error"))
            code == null -> Text("Preparing…")
            else -> {
                qr?.let { Image(it, "QR code of the share code", Modifier.size(240.dp).testTag("share-qr")) }
                SelectionContainer { Text(code, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("share-code")) }
                OutlinedButton({ copy(context, "DeviceDock share code", code) }, Modifier.fillMaxWidth().testTag("share-copy")) { Text("Copy code") }
                Text(
                    "Scan the QR code, or paste the code, in the DeviceDock app on the other phone. Whoever has it can switch this device " +
                        "from the same Wi-Fi network, so share it only with people you trust. Anyone you give it to can pass it on.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Paste a share code or scan its QR code. [onAdded] receives the name of the device that was imported. */
@Composable
fun ImportSection(sharing: SharingService, showTitle: Boolean = true, onAdded: (String) -> Unit = {}) {
    val context = LocalContext.current
    var text by rememberSaveable { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun accept(raw: String) {
        ShareCode.decode(raw).fold(
            { d -> sharing.import(d); text = ""; isError = false; message = "Added ${d.name}"; onAdded(d.name) },
            { e -> isError = true; message = e.message },
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (showTitle) Text("Add a shared device", style = MaterialTheme.typography.titleMedium)
        Text("Scan the QR code shown on the other phone, or paste its code. Letter case does not matter.",
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(text, { text = it; message = null }, label = { Text("Share code") }, minLines = 2,
            modifier = Modifier.fillMaxWidth().testTag("import-code"))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({ accept(text) }, enabled = text.isNotBlank(), modifier = Modifier.testTag("import-submit")) { Text("Add") }
            OutlinedButton({
                val scanner = GmsBarcodeScanning.getClient(context,
                    GmsBarcodeScannerOptions.Builder().setBarcodeFormats(com.google.mlkit.vision.barcode.common.Barcode.FORMAT_QR_CODE).build())
                scanner.startScan()
                    .addOnSuccessListener { b -> scope.launch { accept(b.rawValue.orEmpty()) } }
                    .addOnFailureListener { e ->
                        isError = true
                        message = "Scanning is not available here (${e.message ?: "no reason given"}). Paste the code instead."
                    }
            }, modifier = Modifier.testTag("import-scan")) { Text("Scan QR code") }
        }
        message?.let {
            Text(it, color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                modifier = Modifier.testTag("import-message"))
        }
    }
}
