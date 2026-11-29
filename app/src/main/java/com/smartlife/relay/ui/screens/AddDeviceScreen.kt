package com.smartlife.relay.ui.screens

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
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
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.smartlife.relay.AppContainer
import com.smartlife.relay.data.ble.BleScanner
import com.smartlife.relay.data.tuya.NetworkChoice
import com.smartlife.relay.data.tuya.networkChoices
import com.smartlife.relay.data.tuya.wifiPermission
import com.smartlife.relay.domain.PairCandidate
import com.smartlife.relay.domain.PairingEvent
import com.smartlife.relay.domain.PairingService
import com.smartlife.relay.domain.WifiScanner
import com.smartlife.relay.ui.vmFactory
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class PairViewModel(
    private val service: PairingService,
    private val ble: BleScanner,
    private val wifi: WifiScanner,
) : ViewModel() {
    data class Ui(
        val candidates: List<PairCandidate> = emptyList(),
        val scanning: Boolean = false,
        val bleError: String? = null,
        val selected: PairCandidate? = null,
        val networks: List<NetworkChoice> = emptyList(),
        val loadingNetworks: Boolean = false,
        val networksError: String? = null,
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
            if (includeBle && !service.bluetoothPairing) launch {
                ble.scan().catch { e -> _ui.update { it.copy(bleError = e.message) } }.collect { c -> add(c) }
            }
        }
    }

    fun stopScan() { scanJob?.cancel(); _ui.update { it.copy(scanning = false) } }

    private fun add(c: PairCandidate) = _ui.update { s -> if (s.candidates.any { it.id == c.id }) s else s.copy(candidates = s.candidates + c) }

    fun select(c: PairCandidate?) {
        _ui.update { it.copy(selected = c, failure = null) }
        if (c != null) loadNetworks()
    }

    /** Lists the Wi-Fi networks for the drop-down: everything except setup hotspots (see [networkChoices]). */
    fun loadNetworks() {
        viewModelScope.launch {
            _ui.update { it.copy(loadingNetworks = true, networksError = null) }
            wifi.scan().fold(
                onSuccess = { list ->
                    _ui.update { it.copy(loadingNetworks = false, networks = networkChoices(list)) }
                },
                onFailure = { e -> _ui.update { it.copy(loadingNetworks = false, networksError = e.message ?: "Could not list Wi-Fi networks") } },
            )
        }
    }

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
    val scanner = remember { c.bleScanner ?: BleScanner(context.applicationContext as Application) }
    var asked by rememberSaveable { mutableStateOf(false) }
    var recheck by rememberSaveable { mutableIntStateOf(0) }
    // The user can change permissions in system settings; look again whenever the screen is shown.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { recheck++ }
    val scanAllowed = remember(recheck, asked) { scanner.hasPermission() }
    val canConnect = remember(recheck, asked) { scanner.canConnect() }
    val wifiAllowed = remember(recheck, asked) {
        ContextCompat.checkSelfPermission(context, wifiPermission()) == PackageManager.PERMISSION_GRANTED
    }
    val vm: PairViewModel = viewModel(factory = vmFactory { PairViewModel(c.pairing, scanner, c.wifi) })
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
            c.sharing?.takeIf { it.canImport }?.let { ImportSection(it) { name -> if (!c.canPair) onDone() } }
            if (!c.canPair) {
                Text("New devices cannot be set up from this build. Ask whoever owns the device for a share code.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                return@Column
            }

            when {
                ui.doneName != null -> {
                    Text("Added ${ui.doneName}", style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("pair-done"))
                    Button({ vm.reset(); onDone() }, Modifier.fillMaxWidth().testTag("pair-finish")) { Text("Done") }
                }
                ui.step != null -> {
                    Text(ui.step.orEmpty(), modifier = Modifier.testTag("pair-step"))
                    LinearProgressIndicator(progress = { ui.percent / 100f }, modifier = Modifier.fillMaxWidth())
                    Text("Your phone may briefly leave its normal Wi-Fi while it talks to the device.", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                ui.selected != null -> {
                    Text("Wi-Fi for ${ui.selected!!.name}", style = MaterialTheme.typography.titleMedium)
                    Text("Choose your home network from the list, or type its name. Devices can only join 2.4 GHz networks.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    when {
                        ui.loadingNetworks -> Text("Looking for networks…", style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("networks-loading"))
                        ui.networksError != null -> Text(ui.networksError.orEmpty(), color = MaterialTheme.colorScheme.tertiary, modifier = Modifier.testTag("networks-error"))
                        ui.networks.isEmpty() -> Text("No networks found. Type the name below.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("networks-empty"))
                    }
                    NetworkDropdown(ssid, { ssid = it }, ui.networks)
                    ui.networks.firstOrNull { it.ssid == ssid && it.only5Ghz }?.let {
                        Text("\"${it.ssid}\" looks like a 5 GHz-only network. The device can only join 2.4 GHz, so pairing will probably fail.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary, modifier = Modifier.testTag("only-5ghz-warning"))
                    }
                    TextButton(vm::loadNetworks, enabled = !ui.loadingNetworks, modifier = Modifier.testTag("networks-rescan")) { Text("Rescan networks") }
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
                    Text("Put the device in setup mode: hold its button until the light blinks slowly (about once every 3 seconds). " +
                        "It then broadcasts a hotspot named SmartLife-XXXX. Tap Scan to find it.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("Scanning for devices and joining their setup network needs the nearby-devices permission; Android asks for it when you tap Scan.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button({ permission.launch(scanner.requiredPermissions() + wifiPermission()) }, Modifier.fillMaxWidth().testTag("scan"), enabled = !ui.scanning) {
                        Text(if (ui.scanning) "Scanning…" else "Scan")
                    }
                    Text("Bluetooth devices near the phone are listed too, but only devices in Wi-Fi setup mode can be paired.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (asked && !wifiAllowed) {
                        PermissionNotice(
                            "Wi-Fi permission was denied, so setup hotspots and networks can't be listed. " +
                                "Allow \"Nearby devices\" (or Location on older Android) for this app in system settings.",
                            tag = "wifi-permission-denied",
                        )
                    }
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
                    val pairable = ui.candidates.filter { it.canPair }
                    val bluetooth = ui.candidates.filterNot { it.canPair }
                    if (ui.scanning && pairable.isEmpty()) {
                        Text("Looking for the device's SmartLife-XXXX hotspot… The scan runs for about two minutes. If it does not appear, hold the device's " +
                            "button until the light blinks slowly (once every 3 seconds), and check that location is switched on for Wi-Fi scanning.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("no-hotspot-hint"))
                    }
                    pairable.forEach { cand ->
                        Card(Modifier.fillMaxWidth().clickable { vm.select(cand) }.testTag("candidate-${cand.id}"),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                            Column(Modifier.padding(16.dp)) {
                                Text(cand.name, style = MaterialTheme.typography.titleMedium)
                                Text(cand.via, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    if (bluetooth.isNotEmpty()) {
                        Text("Bluetooth devices nearby (information only: these cannot be set up from here)",
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        bluetooth.forEach { cand ->
                            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp).testTag("ble-${cand.id}"), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(cand.name, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(cand.via.removePrefix("Bluetooth · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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

/** A text field with a drop-down of the networks seen: pick one, or type a name (hidden networks do not show up in scans). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NetworkDropdown(ssid: String, onChange: (String) -> Unit, networks: List<NetworkChoice>) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = ssid,
            onValueChange = { onChange(it); expanded = true },
            label = { Text("Network name (SSID)") },
            singleLine = true,
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier.fillMaxWidth().menuAnchor().testTag("ssid"),
        )
        ExposedDropdownMenu(expanded = expanded && networks.isNotEmpty(), onDismissRequest = { expanded = false }) {
            networks.forEach { n ->
                DropdownMenuItem(
                    text = { Text(n.ssid + if (n.only5Ghz) "  \u00b7 5 GHz only" else "") },
                    trailingIcon = { Text("${n.level} dBm", style = MaterialTheme.typography.bodySmall) },
                    onClick = { onChange(n.ssid); expanded = false },
                    modifier = Modifier.testTag("network-${n.ssid}"),
                )
            }
        }
    }
}
