package com.smartlife.relay.ui.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.smartlife.relay.AppContainer
import com.smartlife.relay.domain.Device
import com.smartlife.relay.domain.DeviceController
import com.smartlife.relay.domain.HomeRepository
import com.smartlife.relay.domain.ReportItem
import com.smartlife.relay.domain.StatusRepository
import com.smartlife.relay.ui.vmFactory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceViewModel(
    private val homes: HomeRepository,
    private val controller: DeviceController,
    private val status: StatusRepository,
    val id: String,
) : ViewModel() {
    data class Report(val items: List<ReportItem> = emptyList(), val fetchedAtMs: Long? = null, val error: String? = null, val loading: Boolean = false)

    val device = homes.homes()
        .flatMapLatest { h -> h.firstOrNull()?.let { homes.devices(it.id) } ?: flowOf(emptyList()) }
        .map { list -> list.firstOrNull { it.id == id } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val state = controller.state(id)

    private val _report = MutableStateFlow(Report())
    val report = _report.asStateFlow()

    /** Follows what the device pushes into the report; ends only when cancelled. No-op for devices that cannot push. */
    suspend fun listen() = status.live(id).collect { _report.value = Report(it.items, it.fetchedAtMs) }
    fun pushing() = status.pushing(id)
    fun hasReport() = _report.value.fetchedAtMs != null

    fun toggle(on: Boolean) { viewModelScope.launch { controller.setSwitch(id, on) } }
    fun rename(name: String) { viewModelScope.launch { homes.rename(id, name) } }
    fun remove(done: () -> Unit) { viewModelScope.launch { homes.remove(id); done() } }

    /** Reads what the device last reported. Keeps the previous values on screen if the read fails. */
    fun refresh() {
        viewModelScope.launch {
            _report.update { it.copy(loading = true) }
            status.report(id).fold(
                onSuccess = { _report.value = Report(it.items, it.fetchedAtMs) },
                onFailure = { e -> _report.update { r -> r.copy(loading = false, error = e.message ?: "Could not read the status") } },
            )
        }
    }
}

private val clock = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun DeviceScreen(c: AppContainer, id: String, onBack: () -> Unit, onTimers: (String) -> Unit) {
    val vm: DeviceViewModel = viewModel(key = "device-$id", factory = vmFactory { DeviceViewModel(c.homes, c.devices, c.status, id) })
    val device: Device? by vm.device.collectAsState()
    val st by vm.state.collectAsState(initial = null)
    val report by vm.report.collectAsState()
    var renaming by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    // Only one section (status, timers or share) is open at a time.
    var openSection by rememberSaveable { mutableStateOf<String?>(null) }

    // Show the reported status when the page opens and keep it fresh while it is visible.
    // While the device's push connection is open its reports arrive by themselves; otherwise ask every 15 seconds.
    LaunchedEffect(id) {
        launch { vm.listen() }
        while (true) {
            if (!vm.pushing() || !vm.hasReport()) vm.refresh()
            delay(15_000)
        }
    }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text(device?.name ?: "Device") },
            navigationIcon = { IconButton(onBack, modifier = Modifier.testTag("back")) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            actions = {
                if (c.canRemoveDevices) IconButton({ removing = true }, modifier = Modifier.testTag("remove")) { Icon(Icons.Default.Delete, "Remove device") }
            },
        )
    }) { pad ->
        Box(Modifier.fillMaxSize().padding(pad), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 640.dp).fillMaxSize().padding(24.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val d = device
            if (d == null) {
                Text("Device not found")
            } else {
                // Long-press the name to rename it. The name is only a label stored on this phone.
                Text(
                    d.name,
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.combinedClickable(onClick = {}, onLongClick = { renaming = true }).testTag("device-name"),
                )
                Text("Long-press the name to rename it. The name is stored on this phone only.", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(statusLine(d, st), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Switch(
                    checked = st?.on ?: false,
                    onCheckedChange = { vm.toggle(it) },
                    enabled = d.online && st?.pending != true,
                    modifier = Modifier.testTag("detail-toggle"),
                )
                Text(if (st?.on == true) "On" else "Off", style = MaterialTheme.typography.headlineMedium)
                st?.error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("detail-error")) }

                Section("Status", "status", openSection == "status", { openSection = if (it) "status" else null }) { ReportBody(report, onRefresh = vm::refresh) }
                Section("Timers", "timers", openSection == "timers", { openSection = if (it) "timers" else null }) {
                    Text("Countdowns, daily and weekly schedules.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button({ onTimers(id) }, Modifier.fillMaxWidth().testTag("open-timers")) { Text("Open timers and schedules") }
                }
                c.sharing?.let { sharing -> Section("Share device", "share", openSection == "share", { openSection = if (it) "share" else null }) { ShareContent(sharing, id) } }
            }
        }
        }
    }

    if (renaming) {
        var name by remember { mutableStateOf(device?.name.orEmpty()) }
        AlertDialog(
            onDismissRequest = { renaming = false },
            title = { Text("Rename device") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("Name shown in this app") }, modifier = Modifier.testTag("rename-field"))
                    Text("Only changes how this phone displays it.", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton({ vm.rename(name.trim()); renaming = false }, enabled = name.isNotBlank(), modifier = Modifier.testTag("rename-save")) { Text("Save") } },
            dismissButton = {
                Row {
                    TextButton({ vm.rename(""); renaming = false }, modifier = Modifier.testTag("rename-reset")) { Text("Use original") }
                    TextButton({ renaming = false }) { Text("Cancel") }
                }
            },
        )
    }
    if (removing) {
        AlertDialog(
            onDismissRequest = { removing = false },
            title = { Text("Remove device?") },
            text = { Text("The device will be removed from this home.") },
            confirmButton = { TextButton({ removing = false; vm.remove(onBack) }, modifier = Modifier.testTag("confirm-remove")) { Text("Remove") } },
            dismissButton = { TextButton({ removing = false }) { Text("Cancel") } },
        )
    }
}

/** A card whose header toggles its body (state is held by the caller so only one is open). Collapsed by default; nothing inside is composed (or loaded) until opened. */
@Composable
private fun Section(title: String, tag: String, open: Boolean, onToggle: (Boolean) -> Unit, body: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth().testTag("section-$tag"), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column {
            Row(Modifier.fillMaxWidth().clickable { onToggle(!open) }.padding(16.dp).testTag("section-$tag-header"), verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Icon(if (open) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, if (open) "Collapse $title" else "Expand $title")
            }
            if (open) Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = body)
        }
    }
}

@Composable
private fun ReportBody(report: DeviceViewModel.Report, onRefresh: () -> Unit) {
    Column(Modifier.testTag("report"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Reported by the device", modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onRefresh, enabled = !report.loading, modifier = Modifier.testTag("report-refresh")) { Text(if (report.loading) "Reading…" else "Refresh") }
        }
        report.items.forEach { item ->
            Row(Modifier.fillMaxWidth().testTag("report-${item.code}"), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(item.label, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(item.value, fontWeight = FontWeight.Medium)
            }
        }
        if (report.items.isEmpty() && report.error == null && report.fetchedAtMs == null) Text("Reading the device status…", modifier = Modifier.testTag("report-loading"))
        report.fetchedAtMs?.let {
            Text("Read at ${clock.format(Date(it))}. A meter's readings can be older than that when they come through the cloud.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("report-updated"))
        }
        report.error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("report-error")) }
    }
}
