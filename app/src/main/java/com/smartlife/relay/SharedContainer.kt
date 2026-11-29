package com.smartlife.relay

import android.content.Context
import android.net.wifi.WifiManager
import com.smartlife.relay.data.shared.KeystoreSharedDeviceStore
import com.smartlife.relay.data.shared.LanDirectory
import com.smartlife.relay.data.shared.LanStatusRepository
import com.smartlife.relay.data.shared.LanTransport
import com.smartlife.relay.data.shared.NoCloud
import com.smartlife.relay.data.shared.NoPairing
import com.smartlife.relay.data.shared.NoTimers
import com.smartlife.relay.data.shared.SharedDeviceStore
import com.smartlife.relay.data.shared.SharedHomeRepository
import com.smartlife.relay.data.shared.StoreSharing
import com.smartlife.relay.data.tuya.ProjectAuth
import com.smartlife.relay.data.fake.FakeBackend
import com.smartlife.relay.domain.DeviceState
import com.smartlife.relay.domain.RoutingDeviceController

/**
 * Wiring of the build that contains no device, network or account data: devices come from share codes, are stored
 * encrypted on the phone, and are controlled over the local network only. No Tuya cloud keys are involved.
 */
object SharedContainer {
    fun create(context: Context, store: SharedDeviceStore = KeystoreSharedDeviceStore(context)): AppContainer {
        val dir = LanDirectory(store)
        val controller = RoutingDeviceController(
            cloud = NoCloud(dir),
            lan = LanTransport(dir),
            initial = { id -> DeviceState(id, on = false, online = true, updatedAtMs = 0) },
            lanTimeoutMs = 15_000,
        )
        return AppContainer(
            backend = FakeBackend(),
            auth = ProjectAuth("This phone"),
            homes = SharedHomeRepository(store),
            timers = NoTimers(),
            pairing = NoPairing(),
            status = LanStatusRepository(dir),
            devices = controller,
            canRemoveDevices = true,
            canEditTimers = false,
            sharing = StoreSharing(store),
            canPair = false,
        )
    }
}
