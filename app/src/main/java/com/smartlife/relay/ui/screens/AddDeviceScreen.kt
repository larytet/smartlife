package com.smartlife.relay.ui.screens

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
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
import com.smartlife.relay.data.tuya.networkLists
import com.smartlife.relay.data.tuya.signalBars
import com.smartlife.relay.data.tuya.wifiPermission
import com.smartlife.relay.domain.HomeRepository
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
    private val homes: HomeRepository,
) : ViewModel() {
    data class Ui(
        val candidates: List<PairCandidate> = emptyList(),
        val scanning: Boolean = false,
        val bleError: String? = null,
        val selected: PairCandidate? = null,
        val networks: List<NetworkChoice> = emptyList(),
        /** The network the phone is on now: the Wi-Fi step starts with it chosen. */
        val currentSsid: String? = null,
        val loadingNetworks: Boolean = false,
        val networksError: String? = null,
        val step: String? = null,
        val percent: Int = 0,
        val failure: String? = null,
        val doneName: String? = null,
        val doneId: String? = null,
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

    /** Lists the Wi-Fi networks for the picker: everything except setup hotspots (see [networkChoices]). */
    fun loadNetworks() {
        viewModelScope.launch {
            _ui.update { it.copy(loadingNetworks = true, networksError = null) }
            val current = wifi.currentSsid()
            wifi.scan().fold(
                onSuccess = { list ->
                    _ui.update { it.copy(loadingNetworks = false, networks = networkChoices(list), currentSsid = current) }
                },
                onFailure = { e -> _ui.update { it.copy(loadingNetworks = false, currentSsid = current, networksError = e.message ?: "Could not list Wi-Fi networks") } },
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
                    is PairingEvent.Done -> _ui.update { it.copy(step = null, percent = 100, doneName = e.device.name, doneId = e.device.id) }
                }
            }
        }
    }

    /** Gives the device just added the name typed on the last screen; a blank or unchanged name changes nothing. */
    fun rename(name: String) {
        val s = _ui.value
        val id = s.doneId ?: return
        if (name.isBlank() || name == s.doneName) return
        viewModelScope.launch { homes.rename(id, name.trim()) }
    }

    fun reset() { _ui.value = Ui() }
}

private const val SECTION_NEW = "new"
private const val SECTION_SHARED = "shared"
private const val SECTION_NONE = "none"
private const val STEP_MAIN = "main"
private const val STEP_LIST = "list"
private const val STEP_OTHER = "other"

@OptIn(ExperimentalLayoutApi::class)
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
    val vm: PairViewModel = viewModel(factory = vmFactory { PairViewModel(c.pairing, scanner, c.wifi, c.homes) })
    val ui by vm.ui.collectAsState()
    var section by rememberSaveable { mutableStateOf(SECTION_NEW) }
    var wifiStep by rememberSaveable { mutableStateOf(STEP_MAIN) }
    var ssid by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var showWifiPassword by rememberSaveable { mutableStateOf(false) }
    var deviceName by rememberSaveable { mutableStateOf("") }

    // Start with the network the phone is on, unless the user already chose one.
    LaunchedEffect(ui.currentSsid) { if (ssid.isBlank()) ui.currentSsid?.let { ssid = it } }
    LaunchedEffect(ui.doneName) { ui.doneName?.let { deviceName = it } }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        // Scanning needs only the scan permission; names and connecting also need BLUETOOTH_CONNECT.
        asked = true
        vm.startScan(includeBle = scanner.hasPermission())
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Add device", style = MaterialTheme.typography.headlineSmall)
            val sharing = c.sharing?.takeIf { it.canImport }
            if (!c.canPair) {
                sharing?.let { ImportSection(it) { _ -> onDone() } }
                Text("New devices cannot be set up from this build. Ask whoever owns the device for a share code.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                return@Column
            }

            when {
                ui.doneName != null -> {
                    Text("Added ${ui.doneName}", style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("pair-done"))
                    Text("The name you will see in your device list. You can change it later.", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(deviceName, { deviceName = it }, label = { Text("Device name") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("pair-name"))
                    Button({ vm.rename(deviceName); vm.reset(); wifiStep = STEP_MAIN; ssid = ""; password = ""; onDone() },
                        Modifier.fillMaxWidth().testTag("pair-finish"), enabled = deviceName.isNotBlank()) { Text("Done") }
                }
                ui.step != null -> {
                    Text(ui.step.orEmpty(), modifier = Modifier.testTag("pair-step"))
                    LinearProgressIndicator(progress = { ui.percent / 100f }, modifier = Modifier.fillMaxWidth())
                    Text("Your phone may briefly leave its normal Wi-Fi while it talks to the device.", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                ui.selected != null -> {
                    val pickedNetwork = ui.networks.firstOrNull { it.ssid == ssid }
                    when (wifiStep) {
                        STEP_LIST -> NetworkList(
                            networks = ui.networks, query = query, onQuery = { query = it },
                            loading = ui.loadingNetworks, error = ui.networksError, selected = ssid,
                            onRescan = vm::loadNetworks,
                            onPick = { ssid = it.ssid; query = ""; wifiStep = STEP_MAIN },
                            onOther = { query = ""; wifiStep = STEP_OTHER },
                            onBack = { query = ""; wifiStep = STEP_MAIN },
                        )
                        STEP_OTHER -> {
                            Text("Other network", style = MaterialTheme.typography.titleMedium)
                            Text("Type the exact network name. Upper and lower case matter.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            OutlinedTextField(ssid, { ssid = it }, label = { Text("Network name (SSID)") }, singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag("ssid"))
                            Button({ ssid = ssid.trim(); wifiStep = STEP_MAIN }, Modifier.fillMaxWidth().testTag("ssid-next"), enabled = ssid.isNotBlank()) { Text("Next") }
                            TextButton({ wifiStep = STEP_LIST }, Modifier.testTag("ssid-back")) { Text("Back to the list") }
                        }
                        else -> {
                            Text("Wi-Fi for ${ui.selected!!.name}", style = MaterialTheme.typography.titleMedium)
                            Text(if (ssid.isBlank()) "Choose your home network. Devices can only join 2.4 GHz networks."
                                else "Devices can only join 2.4 GHz networks. Use this one, or change.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            when {
                                ui.loadingNetworks -> Text("Looking for networks…", style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("networks-loading"))
                                ui.networksError != null -> Text(ui.networksError.orEmpty(), color = MaterialTheme.colorScheme.tertiary, modifier = Modifier.testTag("networks-error"))
                                ui.networks.isEmpty() -> Text("No networks found. Choose Other network and type the name.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("networks-empty"))
                            }
                            ChosenNetwork(ssid, pickedNetwork) { wifiStep = STEP_LIST }
                            if (pickedNetwork?.only5Ghz == true) {
                                Text("\"${pickedNetwork.ssid}\" looks like a 5 GHz-only network. The device can only join 2.4 GHz, so pairing will probably fail. Pick another network.",
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary, modifier = Modifier.testTag("only-5ghz-warning"))
                            }
                            OutlinedTextField(password, { password = it }, label = { Text(if (ssid.isBlank()) "Wi-Fi password" else "Password for $ssid") }, singleLine = true,
                                visualTransformation = if (showWifiPassword) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    TextButton({ showWifiPassword = !showWifiPassword }, modifier = Modifier.testTag("toggle-wifi-password")) {
                                        Text(if (showWifiPassword) "Hide" else "Show")
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().testTag("wifi-password"))
                            val others = ui.networks.filter { !it.only5Ghz && it.ssid != ssid }.take(3)
                            if (others.isNotEmpty()) {
                                Text("Other networks nearby", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    others.forEach { n ->
                                        FilterChip(false, { ssid = n.ssid }, label = { Text(n.ssid) }, modifier = Modifier.testTag("network-chip-${n.ssid}"))
                                    }
                                    FilterChip(false, { wifiStep = STEP_LIST }, label = { Text("Other…") }, modifier = Modifier.testTag("network-chip-other"))
                                }
                            }
                            ui.failure?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("pair-error")) }
                            Button({ vm.pair(ssid.trim(), password) }, Modifier.fillMaxWidth().testTag("pair-start"),
                                enabled = ssid.isNotBlank() && pickedNetwork?.only5Ghz != true) {
                                Text(if (ui.failure != null) "Try again" else "Pair")
                            }
                            OutlinedButton({ vm.select(null); wifiStep = STEP_MAIN; ssid = ""; password = "" }, Modifier.fillMaxWidth()) { Text("Choose another device") }
                        }
                    }
                }
                else -> {
                    FoldSection("Set up a new device", open = section == SECTION_NEW, tag = "new",
                        onToggle = { section = if (section == SECTION_NEW) SECTION_NONE else SECTION_NEW }) {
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
                            Card(Modifier.fillMaxWidth().clickable { wifiStep = STEP_MAIN; vm.select(cand) }.testTag("candidate-${cand.id}"),
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.background)) {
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
                    sharing?.let {
                        FoldSection("Add a shared device", open = section == SECTION_SHARED, tag = "shared",
                            onToggle = { section = if (section == SECTION_SHARED) SECTION_NONE else SECTION_SHARED }) {
                            ImportSection(it, showTitle = false)
                        }
                    }
                }
            }
        }
    }
}

/** A card with a tappable header that shows or hides [content]; the caller keeps only one open at a time. */
@Composable
private fun FoldSection(title: String, open: Boolean, tag: String, onToggle: () -> Unit, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Row(Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(16.dp).testTag("fold-$tag"), verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Text("›", style = MaterialTheme.typography.titleLarge, modifier = Modifier.rotate(if (open) 90f else 0f))
        }
        if (open) Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp).testTag("fold-$tag-body"), verticalArrangement = Arrangement.spacedBy(12.dp)) { content() }
    }
}

/** Four bars, [bars] of them filled. */
@Composable
private fun SignalBars(bars: Int) {
    Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.Bottom, modifier = Modifier.height(16.dp)) {
        (1..4).forEach { i ->
            Box(Modifier.width(3.dp).height((4 + i * 3).dp).background(
                MaterialTheme.colorScheme.onSurface.copy(alpha = if (i <= bars) 1f else 0.15f)))
        }
    }
}

/** The network the pairing will use, with a Change button. [known] is its scan entry, when it was seen. */
@Composable
private fun ChosenNetwork(ssid: String, known: NetworkChoice?, onChange: () -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            known?.let { SignalBars(signalBars(it.level)) }
            Column(Modifier.weight(1f)) {
                Text(if (ssid.isBlank()) "No network chosen" else ssid, fontWeight = FontWeight.SemiBold, modifier = Modifier.testTag("ssid-chosen"))
                known?.let {
                    Text(if (it.only5Ghz) "5 GHz only" else "2.4 GHz", style = MaterialTheme.typography.bodySmall,
                        color = if (it.only5Ghz) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            TextButton(onChange, Modifier.testTag("wifi-change")) { Text(if (ssid.isBlank()) "Choose" else "Change") }
        }
    }
}

/** Every network the phone sees: searchable, 2.4 GHz first, 5 GHz-only ones last and dimmed, plus a row for hidden networks. */
@Composable
private fun NetworkList(
    networks: List<NetworkChoice>, query: String, onQuery: (String) -> Unit,
    loading: Boolean, error: String?, selected: String,
    onRescan: () -> Unit, onPick: (NetworkChoice) -> Unit, onOther: () -> Unit, onBack: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onBack, Modifier.testTag("networks-back")) { Text("← Back") }
        Text("Choose Wi-Fi", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        TextButton(onRescan, enabled = !loading, modifier = Modifier.testTag("networks-rescan")) { Text(if (loading) "Scanning…" else "Rescan") }
    }
    OutlinedTextField(query, onQuery, label = { Text("Search ${networks.size} networks") }, singleLine = true,
        modifier = Modifier.fillMaxWidth().testTag("network-search"))
    error?.let { Text(it, color = MaterialTheme.colorScheme.tertiary, modifier = Modifier.testTag("networks-error")) }
    val lists = networkLists(networks, query)
    if (networks.isNotEmpty() && lists.usable.isEmpty() && lists.fiveGhzOnly.isEmpty()) {
        Text("No network matches. Use Other network below.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("networks-no-match"))
    }
    lists.usable.forEach { NetworkRow(it, it.ssid == selected, dimmed = false, onPick) }
    if (lists.fiveGhzOnly.isNotEmpty()) {
        Text("5 GHz only (the device cannot join these)", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        lists.fiveGhzOnly.forEach { NetworkRow(it, it.ssid == selected, dimmed = true, onPick) }
    }
    Card(Modifier.fillMaxWidth().clickable(onClick = onOther).testTag("network-other"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(16.dp)) {
            Text("Other network…", fontWeight = FontWeight.SemiBold)
            Text("Hidden network: type its name", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun NetworkRow(n: NetworkChoice, selected: Boolean, dimmed: Boolean, onPick: (NetworkChoice) -> Unit) {
    Card(Modifier.fillMaxWidth().clickable { onPick(n) }.testTag("network-${n.ssid}"),
        colors = CardDefaults.cardColors(containerColor = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surface)) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp).alpha(if (dimmed) 0.5f else 1f),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text(n.ssid, fontWeight = FontWeight.SemiBold)
                Text(if (n.only5Ghz) "5 GHz only" else "2.4 GHz", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text("${n.level} dBm", style = MaterialTheme.typography.bodySmall)
            SignalBars(signalBars(n.level))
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
