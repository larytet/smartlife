package com.smartlife.relay

import android.content.Context
import android.net.wifi.WifiManager
import com.smartlife.relay.data.shared.KeystoreSharedDeviceStore
import com.smartlife.relay.data.shared.LanDirectory
import com.smartlife.relay.data.shared.LanStatusRepository
import com.smartlife.relay.data.shared.LanUpdates
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import com.smartlife.relay.data.shared.LanTransport
import com.smartlife.relay.data.shared.NoCloud
import com.smartlife.relay.data.dev.PacketLog
import com.smartlife.relay.data.shared.KeyedPairing
import com.smartlife.relay.data.shared.KeystorePairingKeys
import com.smartlife.relay.data.shared.PairingKeys
import com.smartlife.relay.data.tuya.AndroidHotspotConnector
import com.smartlife.relay.data.tuya.CloudConfig
import com.smartlife.relay.data.tuya.AndroidWifiScanner
import com.smartlife.relay.data.tuya.TuyaCloudClient
import com.smartlife.relay.data.shared.NoTimers
import com.smartlife.relay.data.shared.SharedDeviceStore
import com.smartlife.relay.data.shared.SharedHomeRepository
import com.smartlife.relay.data.shared.StoreSharing
import com.smartlife.relay.data.tuya.ProjectAuth
import com.smartlife.relay.data.fake.FakeBackend
import com.smartlife.relay.domain.DeviceState
import com.smartlife.relay.domain.RoutingDeviceController

/**
 * Wiring of the one build, which contains no device, network, account or key data: devices come from share codes or
 * from pairing (with project keys the user types in), are stored encrypted on the phone, and are controlled over the
 * local network only.
 */
object SharedContainer {
    fun create(
        context: Context,
        store: SharedDeviceStore = KeystoreSharedDeviceStore(context),
        keys: PairingKeys = KeystorePairingKeys(
            context, CloudConfig(BuildConfig.TUYA_CLOUD_ACCESS_ID, BuildConfig.TUYA_CLOUD_ACCESS_SECRET, BuildConfig.TUYA_CLOUD_REGION)),
    ): AppContainer {
        val devPrefs = context.applicationContext.getSharedPreferences("developer", Context.MODE_PRIVATE)
        PacketLog.restore(devPrefs.getBoolean("log_packets", false))
        PacketLog.persist = { devPrefs.edit().putBoolean("log_packets", it).apply() }
        PacketLog.sink = { android.util.Log.d("SmartLifePackets", it) }
        val wifi = AndroidWifiScanner(context)
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val dir = LanDirectory(store, refreshKey = { id ->
            keys.config.value?.let { cfg -> TuyaCloudClient(cfg).devices().firstOrNull { it.id == id }?.localKey }
        }, log = { android.util.Log.d("SmartLifeLan", it) }, probeHosts = { com.smartlife.relay.data.shared.LanProbe.hosts() }, whileListening = { listen ->
            // Some phones drop incoming broadcasts unless an app holds the multicast lock.
            val lock = wm.createMulticastLock("smartlife-lan").apply { setReferenceCounted(false); acquire() }
            try { listen() } finally { lock.release() }
        })
        val updates = LanUpdates(dir, CoroutineScope(SupervisorJob() + Dispatchers.Default), log = { android.util.Log.d("SmartLifeLan", it) })
        val controller = RoutingDeviceController(
            cloud = NoCloud(dir),
            lan = LanTransport(dir),
            initial = { id -> DeviceState(id, on = false, online = true, updatedAtMs = 0) },
            lanTimeoutMs = 15_000,
            push = updates,
        )
        return AppContainer(
            backend = FakeBackend(),
            auth = if (BuildConfig.TUYA_APP_KEY.isNotBlank()) com.smartlife.relay.data.sdk.SdkAuth() else ProjectAuth("This phone"),
            homes = SharedHomeRepository(store),
            timers = NoTimers(),
            // With the App SDK account, pairing asks the SDK for its token and keys. Otherwise (no app key in the build) it
            // uses the Cloud project keys typed into Settings, as before.
            pairing = if (BuildConfig.TUYA_APP_KEY.isNotBlank()) com.smartlife.relay.data.sdk.SdkPairing(store, AndroidHotspotConnector(context), wifi)
                else KeyedPairing(keys, store, { TuyaCloudClient(it) }, AndroidHotspotConnector(context), wifi),
            wifi = wifi,
            pairingKeys = keys,
            developerOptions = true,
            status = LanStatusRepository(dir, push = updates),
            devices = controller,
            canRemoveDevices = true,
            canEditTimers = false,
            sharing = StoreSharing(store),
        )
    }
}
