package com.smartlife.relay.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import com.smartlife.relay.domain.DeviceState
import com.smartlife.relay.domain.Home
import com.smartlife.relay.domain.HomeRepository
import com.smartlife.relay.domain.Transport
import com.smartlife.relay.ui.vmFactory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModel(homes: HomeRepository, val controller: DeviceController) : ViewModel() {
    data class Ui(val home: Home? = null, val devices: List<Device> = emptyList(), val roomId: String? = null, val loaded: Boolean = false)

    private val room = MutableStateFlow<String?>(null)

    val ui = combine(
        homes.homes(),
        homes.homes().flatMapLatest { h -> h.firstOrNull()?.let { homes.devices(it.id) } ?: flowOf(emptyList()) },
        room,
    ) { h, d, r ->
        Ui(h.firstOrNull(), d.filter { r == null || it.roomId == r }, r, loaded = true)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), Ui())

    fun selectRoom(id: String?) { room.value = id }
    fun toggle(deviceId: String, on: Boolean) { viewModelScope.launch { controller.setSwitch(deviceId, on) } }
}

private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

@Composable
fun HomeScreen(c: AppContainer, onOpen: (String) -> Unit) {
    val vm: HomeViewModel = viewModel(factory = vmFactory { HomeViewModel(c.homes, c.devices) })
    val ui by vm.ui.collectAsState()

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(ui.home?.name ?: "Home", style = MaterialTheme.typography.headlineSmall)
            ui.home?.let { home ->
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item { FilterChip(ui.roomId == null, { vm.selectRoom(null) }, label = { Text("All") }, modifier = Modifier.testTag("room-all")) }
                    items(home.rooms) { r ->
                        FilterChip(ui.roomId == r.id, { vm.selectRoom(r.id) }, label = { Text(r.name) }, modifier = Modifier.testTag("room-${r.id}"))
                    }
                }
            }
            if (ui.loaded && ui.devices.isEmpty()) {
                Text("No devices here yet. Use the Add tab to pair one.", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("empty"))
            }
            // One column on a phone, several on a TV or tablet.
            LazyVerticalGrid(GridCells.Adaptive(360.dp), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                items(ui.devices, key = { it.id }) { d -> DeviceCard(d, vm, onOpen) }
            }
        }
    }
}

@Composable
private fun DeviceCard(d: Device, vm: HomeViewModel, onOpen: (String) -> Unit) {
    val st by vm.controller.state(d.id).collectAsState(initial = null)
    Card(
        Modifier.fillMaxWidth().clickable { onOpen(d.id) }.testTag("device-card-${d.id}"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(d.name, style = MaterialTheme.typography.titleMedium)
                Text(
                    statusLine(d, st),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (d.online) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.tertiary,
                )
                st?.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("card-error-${d.id}")) }
            }
            if (st?.pending == true) CircularProgressIndicator(Modifier.padding(end = 8.dp), strokeWidth = 2.dp)
            Switch(
                checked = st?.on ?: false,
                onCheckedChange = { vm.toggle(d.id, it) },
                enabled = d.online && st?.pending != true,
                modifier = Modifier.testTag("toggle-${d.id}"),
            )
        }
    }
}

fun statusLine(d: Device, st: DeviceState?): String {
    if (!d.online) return "Offline"
    val via = when (st?.transport) { Transport.LAN -> " · LAN"; Transport.CLOUD -> " · cloud"; else -> "" }
    return "Online · updated ${timeFmt.format(Date(st?.updatedAtMs ?: System.currentTimeMillis()))}$via"
}
