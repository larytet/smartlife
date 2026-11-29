package com.smartlife.relay.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.smartlife.relay.AppContainer
import com.smartlife.relay.domain.DeviceTimer
import com.smartlife.relay.domain.TimerKind
import com.smartlife.relay.domain.TimerRepository
import com.smartlife.relay.ui.vmFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID

class TimersViewModel(private val repo: TimerRepository, private val deviceId: String) : ViewModel() {
    val timers = repo.timers(deviceId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()

    fun save(t: DeviceTimer, onSaved: () -> Unit = {}) {
        viewModelScope.launch {
            repo.save(t).fold(onSuccess = { _error.value = null; onSaved() }, onFailure = { _error.value = it.message })
        }
    }

    fun delete(id: String) { viewModelScope.launch { repo.delete(id) } }
    fun clearError() { _error.value = null }
    fun newId() = UUID.randomUUID().toString()
    val device get() = deviceId
}

private val dayNames = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

fun describe(t: DeviceTimer): String {
    val action = if (t.turnOn) "Turn on" else "Turn off"
    val at = "%02d:%02d".format(t.minuteOfDay / 60, t.minuteOfDay % 60)
    return when (t.kind) {
        TimerKind.COUNTDOWN -> "Countdown: ${t.seconds / 60} min" + if (t.seconds % 60 != 0) " ${t.seconds % 60} s" else ""
        TimerKind.DAILY -> "$action every day at $at"
        TimerKind.ONCE -> "$action once at $at"
        TimerKind.WEEKLY -> "$action at $at on " + dayNames.filterIndexed { i, _ -> t.weekdayMask and (1 shl i) != 0 }.joinToString(", ")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TimersScreen(c: AppContainer, deviceId: String, onBack: () -> Unit) {
    val vm: TimersViewModel = viewModel(key = "timers-$deviceId", factory = vmFactory { TimersViewModel(c.timers, deviceId) })
    val timers by vm.timers.collectAsState()
    var adding by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Timers") },
                navigationIcon = { IconButton(onBack, modifier = Modifier.testTag("back")) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            )
        },
        floatingActionButton = {
            if (c.canEditTimers) FloatingActionButton({ vm.clearError(); adding = true }, modifier = Modifier.testTag("add-timer")) { Icon(Icons.Default.Add, "Add timer") }
        },
    ) { pad ->
        if (timers.isEmpty()) {
            Text("No timers yet.", Modifier.padding(pad).padding(24.dp).testTag("no-timers"), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        LazyColumn(Modifier.fillMaxSize().padding(pad).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!c.canEditTimers) item {
                Text("These are the schedules the cloud holds for this device, including ones set in other apps. They are shown read-only: change them in the app that created them.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("timers-readonly"))
            }
            items(timers, key = { it.id }) { t ->
                Card(Modifier.fillMaxWidth().testTag("timer-${t.id}"), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(describe(t), Modifier.weight(1f))
                        Switch(t.enabled, { vm.save(t.copy(enabled = it)) }, enabled = c.canEditTimers, modifier = Modifier.testTag("timer-enabled-${t.id}"))
                        if (c.canEditTimers) IconButton({ vm.delete(t.id) }, modifier = Modifier.testTag("timer-delete-${t.id}")) { Icon(Icons.Default.Delete, "Delete timer") }
                    }
                }
            }
        }
    }

    if (adding) AddTimerDialog(vm, onDismiss = { adding = false })
}

private class Choice<T>(val value: T, val text: String, val tag: String)

/** A read-only field that opens a list of choices. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun <T> ChoiceDropdown(label: String, fieldTag: String, options: List<Choice<T>>, selected: T, onSelect: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = options.first { it.value == selected }.text,
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier.fillMaxWidth().menuAnchor().testTag(fieldTag),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { o ->
                DropdownMenuItem(text = { Text(o.text) }, onClick = { onSelect(o.value); expanded = false }, modifier = Modifier.testTag(o.tag))
            }
        }
    }
}

private val kindChoices = listOf(
    Choice(TimerKind.COUNTDOWN, "Countdown", "kind-COUNTDOWN"),
    Choice(TimerKind.DAILY, "Daily", "kind-DAILY"),
    Choice(TimerKind.WEEKLY, "Weekly", "kind-WEEKLY"),
)
private val actionChoices = listOf(Choice(true, "Turn on", "action-on"), Choice(false, "Turn off", "action-off"))

@Composable
private fun AddTimerDialog(vm: TimersViewModel, onDismiss: () -> Unit) {
    val error by vm.error.collectAsState()
    var kind by remember { mutableStateOf(TimerKind.COUNTDOWN) }
    var turnOn by remember { mutableStateOf(true) }
    var minutes by remember { mutableStateOf("10") }
    var hour by remember { mutableStateOf("07") }
    var minute by remember { mutableStateOf("00") }
    var mask by remember { mutableStateOf(0b0011111) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New timer") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ChoiceDropdown("Type", "timer-kind", kindChoices, kind) { kind = it }
                if (kind == TimerKind.COUNTDOWN) {
                    // A countdown only needs a time: when it runs out the device switches to its opposite state.
                    OutlinedTextField(minutes, { minutes = it.filter(Char::isDigit) }, label = { Text("Minutes") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth().testTag("minutes"))
                    Text("When the time is up, the device switches to the opposite of its current state.", style = MaterialTheme.typography.bodySmall)
                } else {
                    ChoiceDropdown("Action", "timer-action", actionChoices, turnOn) { turnOn = it }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(hour, { hour = it.filter(Char::isDigit).take(2) }, label = { Text("Hour") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f).testTag("hour"))
                        OutlinedTextField(minute, { minute = it.filter(Char::isDigit).take(2) }, label = { Text("Minute") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f).testTag("minute"))
                    }
                }
                if (kind == TimerKind.WEEKLY) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        dayNames.forEachIndexed { i, n ->
                            FilterChip(mask and (1 shl i) != 0, { mask = mask xor (1 shl i) }, label = { Text(n.take(1)) }, modifier = Modifier.testTag("day-$i"))
                        }
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("timer-error")) }
            }
        },
        confirmButton = {
            TextButton({
                val minuteOfDay = (hour.toIntOrNull() ?: -1) * 60 + (minute.toIntOrNull() ?: -1)
                val valid = (hour.toIntOrNull() ?: -1) in 0..23 && (minute.toIntOrNull() ?: -1) in 0..59
                vm.save(
                    DeviceTimer(
                        id = vm.newId(), deviceId = vm.device, kind = kind, turnOn = turnOn,
                        seconds = (minutes.toIntOrNull() ?: 0) * 60,
                        minuteOfDay = if (valid) minuteOfDay else -1,
                        weekdayMask = if (kind == TimerKind.WEEKLY) mask else 0,
                    ),
                    onSaved = onDismiss,
                )
            }, modifier = Modifier.testTag("save-timer")) { Text("Save") }
        },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
    )
}
