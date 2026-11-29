package com.smartlife.relay

import com.smartlife.relay.data.ble.BleScanner
import com.smartlife.relay.data.shared.PairingKeys
import com.smartlife.relay.data.fake.FakeBackend
import com.smartlife.relay.data.fake.FakeWifiScanner
import com.smartlife.relay.data.google.GoogleSignIn
import com.smartlife.relay.domain.AuthRepository
import com.smartlife.relay.domain.DeviceController
import com.smartlife.relay.domain.HomeRepository
import com.smartlife.relay.domain.PairingService
import com.smartlife.relay.domain.RoutingDeviceController
import com.smartlife.relay.domain.SharingService
import com.smartlife.relay.domain.StatusRepository
import com.smartlife.relay.domain.TimerRepository
import com.smartlife.relay.domain.WifiScanner
import com.smartlife.relay.ui.theme.ThemeMode
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Manual dependency wiring (the app is small enough that a DI framework would only add build time). Every part
 * defaults to the in-memory [backend]; the "real" flavor swaps in cloud-backed parts (see RealContainer).
 */
class AppContainer(
    val backend: FakeBackend = FakeBackend(),
    val auth: AuthRepository = backend,
    val homes: HomeRepository = backend,
    val timers: TimerRepository = backend,
    val pairing: PairingService = backend,
    val status: StatusRepository = backend,
    val wifi: WifiScanner = FakeWifiScanner(),
    devices: DeviceController? = null,
    /** False in builds that do not offer to remove a device from the account. */
    val canRemoveDevices: Boolean = true,
    /** False when schedules are shown but cannot be created, changed or deleted from this app. */
    val canEditTimers: Boolean = true,
    /** Null hides sharing. Otherwise it builds share codes and, when [SharingService.canImport], accepts them. */
    val sharing: SharingService? = null,
    /** Where the project keys for pairing are kept; null hides that part of Settings. */
    val pairingKeys: PairingKeys? = null,
    val canPair: Boolean = true,
    /** Shows the Development section in Settings. */
    val developerOptions: Boolean = false,
) {
    val devices: DeviceController = devices ?: RoutingDeviceController(
        cloud = backend,
        lan = null, // LAN control needs the 3.5 client and each device's local key; not wired in yet.
        initial = backend::initialState,
    )

    /** Null when no Google OAuth web client ID is configured; the sign-in screen then hides the Google button. */
    var googleSignIn: GoogleSignIn? = null

    /** Overrides the platform Bluetooth scanner (tests only); null uses the real one. */
    var bleScanner: BleScanner? = null

    val themeMode = MutableStateFlow(ThemeMode.SYSTEM)
    val lanEnabled = MutableStateFlow(true)
}
