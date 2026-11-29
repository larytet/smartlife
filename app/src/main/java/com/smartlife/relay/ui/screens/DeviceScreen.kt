package com.smartlife.relay.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.smartlife.relay.AppContainer
import com.smartlife.relay.domain.Device
import com.smartlife.relay.domain.DeviceController
import com.smartlife.relay.domain.HomeRepository
import com.smartlife.relay.ui.vmFactory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceViewModel(private val homes: HomeRepository, private val controller: DeviceController, val id: String) : ViewModel() {
    val device = homes.homes()
        .flatMapLatest { h -> h.firstOrNull()?.let { homes.devices(it.id) } ?: flowOf(emptyList()) }
        .map { list -> list.firstOrNull { it.id == id } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val state = controller.state(id)

    fun toggle(on: Boolean) { viewModelScope.launch { controller.setSwitch(id, on) } }
    fun rename(name: String) { viewModelScope.launch { homes.rename(id, name) } }
    fun remove(done: () -> Unit) { viewModelScope.launch { homes.remove(id); done() } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeviceScreen(c: AppContainer, id: String, onBack: () -> Unit, onTimers: (String) -> Unit) {
    val vm: DeviceViewModel = viewModel(key = "device-$id", factory = vmFactory { DeviceViewModel(c.homes, c.devices, id) })
    val device: Device? by vm.device.collectAsState()
    val st by vm.state.collectAsState(initial = null)
    var renaming by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text(device?.name ?: "Device") },
            navigationIcon = { IconButton(onBack, modifier = Modifier.testTag("back")) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            actions = { IconButton({ removing = true }, modifier = Modifier.testTag("remove")) { Icon(Icons.Default.Delete, "Remove device") } },
        )
    }) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val d = device
            if (d == null) {
                Text("Device not found")
            } else {
                Text(statusLine(d, st), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Switch(
                    checked = st?.on ?: false,
                    onCheckedChange = { vm.toggle(it) },
                    enabled = d.online && st?.pending != true,
                    modifier = Modifier.testTag("detail-toggle"),
                )
                Text(if (st?.on == true) "On" else "Off", style = MaterialTheme.typography.headlineMedium)
                st?.error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("detail-error")) }
                Button({ onTimers(id) }, Modifier.fillMaxWidth().testTag("open-timers")) { Text("Timers and schedules") }
                OutlinedButton({ renaming = true }, Modifier.fillMaxWidth().testTag("rename")) { Text("Rename") }
            }
        }
    }

    if (renaming) {
        var name by remember { mutableStateOf(device?.name.orEmpty()) }
        AlertDialog(
            onDismissRequest = { renaming = false },
            title = { Text("Rename device") },
            text = { OutlinedTextField(name, { name = it }, singleLine = true, modifier = Modifier.testTag("rename-field")) },
            confirmButton = { TextButton({ vm.rename(name.trim()); renaming = false }, enabled = name.isNotBlank()) { Text("Save") } },
            dismissButton = { TextButton({ renaming = false }) { Text("Cancel") } },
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
