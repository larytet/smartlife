package com.smartlife.relay.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.smartlife.relay.AppContainer
import com.smartlife.relay.ui.screens.AddDeviceScreen
import com.smartlife.relay.ui.screens.DeviceScreen
import com.smartlife.relay.ui.screens.HomeScreen
import com.smartlife.relay.ui.screens.SettingsScreen
import com.smartlife.relay.ui.screens.SignInScreen
import com.smartlife.relay.ui.screens.TimersScreen

inline fun <reified T : ViewModel> vmFactory(crossinline build: () -> T): ViewModelProvider.Factory =
    object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <V : ViewModel> create(modelClass: Class<V>): V = build() as V
    }

private data class Tab(val route: String, val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector)

@Composable
fun AppRoot(c: AppContainer) {
    val session by c.auth.session.collectAsState()
    // On a TV or tablet the content keeps a readable width instead of stretching across the screen.
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Box(Modifier.widthIn(max = 1280.dp).fillMaxSize()) {
            if (session == null) SignInScreen(c) else MainNav(c)
        }
    }
}

/** Width from which the tabs move from a bottom bar to a rail at the side (TVs, tablets, landscape). */
private val WIDE = 720.dp

@Composable
private fun MainNav(c: AppContainer) {
    val nav = rememberNavController()
    val tabs = listOf(
        Tab("home", "Home", Icons.Default.Home),
        Tab("add", "Add", Icons.Default.Add),
        Tab("settings", "Settings", Icons.Default.Settings),
    )
    val route = nav.currentBackStackEntryAsState().value?.destination?.route
    BoxWithConstraints(Modifier.fillMaxSize()) {
    val wide = maxWidth >= WIDE
    val onTab = route in tabs.map { it.route }
    fun go(t: Tab) = nav.navigate(t.route) {
        popUpTo("home") { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
    Row(Modifier.fillMaxSize()) {
    if (wide && onTab) NavigationRail {
        tabs.forEach { t ->
            NavigationRailItem(
                selected = route == t.route, onClick = { go(t) },
                icon = { Icon(t.icon, contentDescription = t.label) }, label = { Text(t.label) },
                modifier = Modifier.testTag("tab-${t.route}"),
            )
        }
    }
    Scaffold(
        modifier = Modifier.weight(1f),
        bottomBar = {
            if (!wide && onTab) {
                NavigationBar {
                    tabs.forEach { t ->
                        NavigationBarItem(
                            selected = route == t.route,
                            onClick = { go(t) },
                            icon = { Icon(t.icon, contentDescription = t.label) },
                            label = { Text(t.label) },
                            modifier = Modifier.testTag("tab-${t.route}"),
                        )
                    }
                }
            }
        },
    ) { pad ->
        NavHost(nav, startDestination = "home", modifier = Modifier.padding(pad)) {
            composable("home") { HomeScreen(c) { id -> nav.navigate("device/$id") } }
            composable("add") { AddDeviceScreen(c) { nav.navigate("home") { popUpTo("home") } } }
            composable("settings") { SettingsScreen(c) }
            composable("device/{id}") { e ->
                DeviceScreen(c, e.arguments?.getString("id").orEmpty(), onBack = { nav.popBackStack() },
                    onTimers = { id -> nav.navigate("timers/$id") })
            }
            composable("timers/{id}") { e ->
                TimersScreen(c, e.arguments?.getString("id").orEmpty()) { nav.popBackStack() }
            }
        }
    }
    }
    }
}
