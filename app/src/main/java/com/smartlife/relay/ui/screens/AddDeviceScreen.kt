package com.smartlife.relay.ui.screens

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.smartlife.relay.AppContainer
import com.smartlife.relay.data.ble.BleScanner
import com.smartlife.relay.domain.PairCandidate
import com.smartlife.relay.domain.PairingEvent
import com.smartlife.relay.domain.PairingService
import com.smartlife.relay.ui.vmFactory
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class PairViewModel(private val service: PairingService, private val ble: BleScanner) : ViewModel() {
    data class Ui(
        val candidates: List<PairCandidate> = emptyList(),
        val scanning: Boolean = false,
        val bleError: String? = null,
        val selected: PairCandidate? = null,
        val step: String? = null,
        val percent: Int = 0,
        val failure: String? = null,
        val doneName: String? = null,
    )

    private val _ui = MutableStateFlow(Ui())
    val ui = _ui.asStateFlow()
    private var scanJob: Job? = null

    fun startScan(includeBle: Boolean) {
        scanJob?.cancel()
        _ui.update { Ui(scanning = true) }
        scanJob = viewModelScope.launch {
            launch { service.candidates().collect { c -> add(c) } }
            if (includeBle) launch {
                ble.scan().catch { e -> _ui.update { it.copy(bleError = e.message) } }.collect { c -> add(c) }
            }
        }
    }

    fun stopScan() { scanJob?.cancel(); _ui.update { it.copy(scanning = false) } }

    private fun add(c: PairCandidate) = _ui.update { s -> if (s.candidates.any { it.id == c.id }) s else s.copy(candidates = s.candidates + c) }

    fun select(c: PairCandidate?) { _ui.update { it.copy(selected = c, failure = null) } }

    fun pair(ssid: String, password: String) {
        val c = _ui.value.selected ?: return
        stopScan()
        viewModelScope.launch {
            _ui.update { it.copy(step = "Starting", percent = 0, failure = null, doneName = null) }
            service.pair(c, ssid, password).collect { e ->
                when (e) {
                    is PairingEvent.Progress -> _ui.update { it.copy(step = e.step, percent = e.percent) }
                    is PairingEvent.Failed -> _ui.update { it.copy(step = null, failure = e.reason.message) }
                    is PairingEvent.Done -> _ui.update { it.copy(step = null, percent = 100, doneName = e.device.name) }
                }
            }
        }
    }

    fun reset() { _ui.value = Ui() }
}

@Composable
fun AddDeviceScreen(c: AppContainer, onDone: () -> Unit) {
    val context = LocalContext.current
    val scanner = androidx.compose.runtime.remember { c.bleScanner ?: BleScanner(context.applicationContext as Application) }
    var asked by rememberSaveable { mutableStateOf(false) }
    var recheck by rememberSaveable { mutableIntStateOf(0) }
    // The user can change permissions in system settings; look again whenever the screen is shown.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { recheck++ }
    val scanAllowed = remember(recheck, asked) { scanner.hasPermission() }
    val canConnect = remember(recheck, asked) { scanner.canConnect() }
    val vm: PairViewModel = viewModel(factory = vmFactory { PairViewModel(c.pairing, scanner) })
    val ui by vm.ui.collectAsState()
    var ssid by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var showWifiPassword by rememberSaveable { mutableStateOf(false) }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        // Scanning needs only the scan permission; names and connecting also need BLUETOOTH_CONNECT.
        asked = true
        vm.startScan(includeBle = scanner.hasPermission())
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Add device", style = MaterialTheme.typography.headlineSmall)

            when {
                ui.doneName != null -> {
                    Text("Added ${ui.doneName}", style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("pair-done"))
                    Button({ vm.reset(); onDone() }, Modifier.fillMaxWidth().testTag("pair-finish")) { Text("Done") }
                }
                ui.step != null -> {
                    Text(ui.step.orEmpty(), modifier = Modifier.testTag("pair-step"))
                    LinearProgressIndicator(progress = { ui.percent / 100f }, modifier = Modifier.fillMaxWidth())
                }
                ui.selected != null -> {
                    Text("Wi-Fi for ${ui.selected!!.name}", style = MaterialTheme.typography.titleMedium)
                    Text("Devices need a 2.4 GHz network.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(ssid, { ssid = it }, label = { Text("Network name (SSID)") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("ssid"))
                    OutlinedTextField(password, { password = it }, label = { Text("Wi-Fi password") }, singleLine = true,
                        visualTransformation = if (showWifiPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            TextButton({ showWifiPassword = !showWifiPassword }, modifier = Modifier.testTag("toggle-wifi-password")) {
                                Text(if (showWifiPassword) "Hide" else "Show")
                            }
                        },
                        modifier = Modifier.fillMaxWidth().testTag("wifi-password"))
                    ui.failure?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("pair-error")) }
                    Button({ vm.pair(ssid.trim(), password) }, Modifier.fillMaxWidth().testTag("pair-start"), enabled = ssid.isNotBlank()) {
                        Text(if (ui.failure != null) "Try again" else "Pair")
                    }
                    OutlinedButton({ vm.select(null) }, Modifier.fillMaxWidth()) { Text("Choose another device") }
                }
                else -> {
                    Text("Put the device in pairing mode (hold its button until the light blinks), then scan.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("Scanning and connecting to devices for Wi-Fi setup needs the nearby-devices permission; Android asks for it when you tap Scan.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button({ permission.launch(scanner.requiredPermissions()) }, Modifier.fillMaxWidth().testTag("scan"), enabled = !ui.scanning) {
                        Text(if (ui.scanning) "Scanning…" else "Scan")
                    }
                    Text("This build lists Bluetooth devices near the phone. It cannot pair them yet.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (asked && !scanAllowed) {
                        PermissionNotice(
                            "Bluetooth permission was denied, so nearby devices can't be scanned. " +
                                "Allow \"Nearby devices\" for this app in system settings.",
                            tag = "permission-denied",
                        )
                    } else if (asked && !canConnect) {
                        PermissionNotice(
                            "Without the Nearby devices permission, device names stay hidden and the app can't " +
                                "connect to a device to set up its Wi-Fi.",
                            tag = "names-limited",
                        )
                    }
                    ui.bleError?.let { Text("Bluetooth: $it", color = MaterialTheme.colorScheme.tertiary, modifier = Modifier.testTag("ble-error")) }
                    ui.candidates.forEach { cand ->
                        Card(Modifier.fillMaxWidth().clickable { vm.select(cand) }.testTag("candidate-${cand.id}"),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                            Column(Modifier.padding(16.dp)) {
                                Text(cand.name, style = MaterialTheme.typography.titleMedium)
                                Text(cand.via, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Explains a missing permission and offers a shortcut to this app's system settings page. */
@Composable
private fun PermissionNotice(message: String, tag: String) {
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(message, color = MaterialTheme.colorScheme.tertiary, modifier = Modifier.testTag(tag))
        OutlinedButton(
            {
                context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            },
            Modifier.fillMaxWidth().testTag("open-settings"),
        ) { Text("Open app settings") }
    }
}
