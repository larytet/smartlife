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
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("LAN control", style = MaterialTheme.typography.titleMedium)
                    Text("Use the local network when the relay is reachable", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(lan, { c.lanEnabled.value = it }, modifier = Modifier.testTag("lan-switch"))
            }
            Text("Account: ${session?.email.orEmpty()}", modifier = Modifier.testTag("account"))
            OutlinedButton({ c.auth.logout() }, Modifier.fillMaxWidth().testTag("sign-out")) { Text("Sign out") }
            Text("Version ${BuildConfig.VERSION_NAME} (${if (BuildConfig.TUYA_CLOUD_ACCESS_ID.isBlank()) "demo backend" else "Tuya cloud"})", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
