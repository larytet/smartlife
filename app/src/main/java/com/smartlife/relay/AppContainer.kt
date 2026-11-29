package com.smartlife.relay

import com.smartlife.relay.data.ble.BleScanner
import com.smartlife.relay.data.fake.FakeBackend
import com.smartlife.relay.data.google.GoogleSignIn
import com.smartlife.relay.domain.AuthRepository
import com.smartlife.relay.domain.DeviceController
import com.smartlife.relay.domain.HomeRepository
import com.smartlife.relay.domain.PairingService
import com.smartlife.relay.domain.RoutingDeviceController
import com.smartlife.relay.domain.TimerRepository
import com.smartlife.relay.ui.theme.ThemeMode
import kotlinx.coroutines.flow.MutableStateFlow

/** Manual dependency wiring (the app is small enough that a DI framework would only add build time). */
class AppContainer(val backend: FakeBackend = FakeBackend()) {
    val auth: AuthRepository = backend
    val homes: HomeRepository = backend
    val timers: TimerRepository = backend
    val pairing: PairingService = backend
    val devices: DeviceController = RoutingDeviceController(
        cloud = backend,
        lan = null, // LAN control is wired in once relays have local keys (requires the Tuya SDK backend).
        initial = backend::initialState,
    )

    /** Null when no Google OAuth web client ID is configured; the sign-in screen then hides the Google button. */
    var googleSignIn: GoogleSignIn? = null

    /** Overrides the platform Bluetooth scanner (tests only); null uses the real one. */
    var bleScanner: BleScanner? = null

    val themeMode = MutableStateFlow(ThemeMode.SYSTEM)
    val lanEnabled = MutableStateFlow(true)
}
