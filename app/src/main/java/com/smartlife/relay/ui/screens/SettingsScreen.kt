package com.smartlife.relay.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.smartlife.relay.AppContainer
import com.smartlife.relay.BuildConfig
import com.smartlife.relay.ui.theme.ThemeMode

@Composable
fun SettingsScreen(c: AppContainer) {
    val mode by c.themeMode.collectAsState()
    val lan by c.lanEnabled.collectAsState()
    val session by c.auth.session.collectAsState()

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Settings", style = MaterialTheme.typography.headlineSmall)
            Text("Theme", style = MaterialTheme.typography.titleMedium)
            ThemeMode.entries.forEach { m ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(mode == m, { c.themeMode.value = m }, modifier = Modifier.testTag("theme-${m.name}"))
                    Text(m.name.lowercase().replaceFirstChar { it.uppercase() })
                }
            }
            if (c.pairingKeys == null) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("LAN control", style = MaterialTheme.typography.titleMedium)
                    Text("Use the local network when the relay is reachable", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(lan, { c.lanEnabled.value = it }, modifier = Modifier.testTag("lan-switch"))
            }
            c.pairingKeys?.let { PairingKeysSection(it) }
            if (c.pairingKeys == null) {
                Text("Account: ${session?.email.orEmpty()}", modifier = Modifier.testTag("account"))
                OutlinedButton({ c.auth.logout() }, Modifier.fillMaxWidth().testTag("sign-out")) { Text("Sign out") }
            }
            Text("Version ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Asks for the Tuya project keys once; they are kept encrypted and used only to set up new devices. */
@Composable
private fun PairingKeysSection(keys: com.smartlife.relay.data.shared.PairingKeys) {
    val active by keys.config.collectAsState()
    val custom by keys.custom.collectAsState()
    var id by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf("") }
    var secret by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf("") }
    var region by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf("eu") }
    var show by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Adding new devices", style = MaterialTheme.typography.titleMedium)
        Text(
            when {
                custom -> "Using the keys you entered (stored encrypted on this phone)."
                active != null -> "Using the keys built into the app."
                else -> "No keys yet."
            },
            modifier = Modifier.testTag("keys-saved"),
        )
        if (custom) OutlinedButton({ keys.clear() }, Modifier.fillMaxWidth().testTag("keys-clear")) {
            Text(if (keys.config.value != null && active != null) "Go back to the built-in keys" else "Remove my keys")
        }
        run {
            Text("Setting up a new device needs the Access ID and Access Secret of a Tuya cloud project (not an account password). " +
                "Enter your own to replace the default; they are stored encrypted and are not needed to control devices.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            androidx.compose.material3.OutlinedTextField(id, { id = it.trim() }, label = { Text("Access ID") }, singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("keys-id"))
            androidx.compose.material3.OutlinedTextField(secret, { secret = it.trim() }, label = { Text("Access Secret") }, singleLine = true,
                visualTransformation = if (show) androidx.compose.ui.text.input.VisualTransformation.None else androidx.compose.ui.text.input.PasswordVisualTransformation(),
                trailingIcon = { androidx.compose.material3.TextButton({ show = !show }) { Text(if (show) "Hide" else "Show") } },
                modifier = Modifier.fillMaxWidth().testTag("keys-secret"))
            androidx.compose.material3.OutlinedTextField(region, { region = it.trim().lowercase() }, label = { Text("Data center: eu, us, cn or in") },
                singleLine = true, modifier = Modifier.fillMaxWidth().testTag("keys-region"))
            androidx.compose.material3.Button({ keys.save(com.smartlife.relay.data.tuya.CloudConfig(id, secret, region.ifBlank { "eu" })); id = ""; secret = "" },
                enabled = id.isNotBlank() && secret.isNotBlank(), modifier = Modifier.fillMaxWidth().testTag("keys-save")) { Text("Use these keys") }
        }
    }
}
