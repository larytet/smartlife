package com.smartlife.relay

import android.content.Context
import com.smartlife.relay.data.NicknameHomeRepository
import com.smartlife.relay.data.PrefsNameStore
import com.smartlife.relay.data.fake.FakeBackend
import com.smartlife.relay.data.tuya.AndroidHotspotConnector
import com.smartlife.relay.data.tuya.AndroidWifiScanner
import com.smartlife.relay.data.tuya.ApPairingService
import com.smartlife.relay.data.tuya.CloudConfig
import com.smartlife.relay.data.tuya.CloudDeviceTransport
import com.smartlife.relay.data.tuya.CloudHomeRepository
import com.smartlife.relay.data.tuya.CloudStatusRepository
import com.smartlife.relay.data.tuya.CloudTimerRepository
import com.smartlife.relay.data.tuya.ProjectAuth
import com.smartlife.relay.data.tuya.TuyaCloudClient
import com.smartlife.relay.domain.DeviceState
import com.smartlife.relay.domain.RoutingDeviceController

/**
 * Wiring for the private "real" flavor: devices, status and switching come from the Tuya cloud project, pairing uses
 * AP mode, and names are local nicknames. Single user, so there is no sign-in. Needs the project keys compiled in.
 */
object RealContainer {
    fun create(context: Context, config: CloudConfig): AppContainer {
        val cloud = TuyaCloudClient(config)
        val wifi = AndroidWifiScanner(context)
        val nameStore = PrefsNameStore(context)
        lateinit var controller: RoutingDeviceController
        val homes = CloudHomeRepository(cloud) { list ->
            val now = System.currentTimeMillis()
            list.forEach { controller.seed(DeviceState(it.id, it.switchOn ?: false, it.online, now)) }
        }
        controller = RoutingDeviceController(
            cloud = CloudDeviceTransport(cloud),
            lan = null,
            initial = { id -> DeviceState(id, on = false, online = true, updatedAtMs = System.currentTimeMillis()) },
        )
        return AppContainer(
            backend = FakeBackend(),
            auth = ProjectAuth(),
            homes = NicknameHomeRepository(homes, nameStore),
            timers = CloudTimerRepository(cloud),
            pairing = ApPairingService(cloud, AndroidHotspotConnector(context), wifi),
            status = CloudStatusRepository(cloud),
            wifi = wifi,
            devices = controller,
            canRemoveDevices = false,
            canEditTimers = false,
            sharing = com.smartlife.relay.data.tuya.CloudSharing(cloud, nameStore),
        )
    }
}
