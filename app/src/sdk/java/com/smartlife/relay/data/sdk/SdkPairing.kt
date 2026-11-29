package com.smartlife.relay.data.sdk

import com.smartlife.relay.data.shared.SharedDeviceStore
import com.smartlife.relay.data.tuya.ApPairingService
import com.smartlife.relay.data.tuya.CloudDevice
import com.smartlife.relay.data.tuya.CloudException
import com.smartlife.relay.data.tuya.CloudSchedule
import com.smartlife.relay.data.tuya.DataPoint
import com.smartlife.relay.data.tuya.HotspotConnector
import com.smartlife.relay.data.tuya.PairingToken
import com.smartlife.relay.data.tuya.TuyaCloud
import com.smartlife.relay.domain.Device
import com.smartlife.relay.domain.PairCandidate
import com.smartlife.relay.domain.PairFailure
import com.smartlife.relay.domain.PairingEvent
import com.smartlife.relay.domain.PairingService
import com.smartlife.relay.domain.SharedDevice
import com.smartlife.relay.domain.WifiScanner
import com.thingclips.smart.home.sdk.ThingHomeSdk
import com.thingclips.smart.home.sdk.bean.HomeBean
import com.thingclips.smart.home.sdk.callback.IThingGetHomeListCallback
import com.thingclips.smart.home.sdk.callback.IThingHomeResultCallback
import com.thingclips.smart.sdk.api.IThingActivatorGetToken
import com.thingclips.smart.android.ble.api.BleScanResponse
import com.thingclips.smart.android.ble.api.ScanDeviceBean
import com.thingclips.smart.android.ble.api.ScanType
import com.thingclips.smart.sdk.api.IMultiModeActivatorListener
import com.thingclips.smart.sdk.bean.DeviceBean
import com.thingclips.smart.sdk.bean.MultiModeActivatorBean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * The part of [TuyaCloud] that pairing needs, answered by the Tuya App SDK for the signed-in account of this app's own
 * user pool. No cloud project keys and no linked Smart Life account are involved. Control and schedules are not
 * offered here: pairing only asks for a token and for the account's devices.
 */
class SdkCloud : TuyaCloud {
    private var homeId: Long? = null

    private fun unsupported(): Nothing = throw CloudException(null, "Not available through the SDK account")

    suspend fun homeId(): Long = home()

    private suspend fun home(): Long = homeId ?: findOrCreateHome().also { homeId = it }

    private suspend fun findOrCreateHome(): Long {
        val homes = suspendCancellableCoroutine<List<HomeBean>> { c ->
            ThingHomeSdk.getHomeManagerInstance().queryHomeList(object : IThingGetHomeListCallback {
                override fun onSuccess(list: List<HomeBean>?) = c.resume(list.orEmpty())
                override fun onError(code: String?, error: String?) = c.resumeWith(Result.failure(CloudException(null, "Could not list homes: $error ($code)")))
            })
        }
        homes.firstOrNull()?.let { return it.homeId }
        // A new account has no home yet and the SDK cannot pair a device without one.
        return suspendCancellableCoroutine { c ->
            ThingHomeSdk.getHomeManagerInstance().createHome("Home", 0.0, 0.0, "", emptyList(), object : IThingHomeResultCallback {
                override fun onSuccess(bean: HomeBean?) = c.resume(bean?.homeId ?: 0L)
                override fun onError(code: String?, error: String?) = c.resumeWith(Result.failure(CloudException(null, "Could not create a home: $error ($code)")))
            })
        }.also { if (it == 0L) throw CloudException(null, "Could not create a home") }
    }

    override suspend fun pairingToken(): PairingToken {
        val id = home()
        val token = suspendCancellableCoroutine<String> { c ->
            ThingHomeSdk.getActivatorInstance().getActivatorToken(id, object : IThingActivatorGetToken {
                override fun onSuccess(t: String?) = c.resume(t.orEmpty())
                override fun onFailure(code: String?, error: String?) = c.resumeWith(Result.failure(CloudException(null, "No pairing token: $error ($code)")))
            })
        }
        if (token.length < 12) throw CloudException(null, "The SDK returned an unusable pairing token")
        // Tuya's token is the region (2 characters), the token (8) and the secret (the rest), written together.
        return PairingToken(token.take(2), token.substring(2, 10), token.substring(10))
    }

    override suspend fun devices(): List<CloudDevice> {
        val id = home()
        val bean = suspendCancellableCoroutine<HomeBean?> { c ->
            ThingHomeSdk.newHomeInstance(id).getHomeDetail(object : IThingHomeResultCallback {
                override fun onSuccess(b: HomeBean?) = c.resume(b)
                override fun onError(code: String?, error: String?) = c.resumeWith(Result.failure(CloudException(null, "Could not list devices: $error ($code)")))
            })
        }
        val list = bean?.deviceList.orEmpty()
        android.util.Log.d("SmartLifePair", "sdk devices in home $id: ${list.size} ${list.map { "${it.devId.orEmpty().takeLast(4)}/online=${it.isOnline}" }}")
        return list.map { d ->
            CloudDevice(
                id = d.devId.orEmpty(), uuid = d.uuid.orEmpty(), name = d.name.orEmpty().trim(), category = d.category.orEmpty(),
                online = d.isOnline == true, productId = d.productId, uid = null, switchOn = null,
                localKey = d.localKey, activeTime = d.time.takeIf { it > 0 },
            )
        }
    }

    override suspend fun setSwitch(deviceId: String, on: Boolean): Boolean = unsupported()
    override suspend fun dataPoints(deviceId: String): List<DataPoint> = unsupported()
    override suspend fun schedules(deviceId: String): List<CloudSchedule> = unsupported()
}

/**
 * Sets a device up using the signed-in SDK account for the pairing token and the device's local key, with the same local
 * setup steps as [com.smartlife.relay.data.shared.KeyedPairing]. That class, which uses cloud project keys instead, stays
 * in the app as the alternative.
 */
class SdkPairing(
    private val store: SharedDeviceStore,
    private val hotspot: HotspotConnector,
    private val scanner: WifiScanner,
    private val cloud: SdkCloud = SdkCloud(),
) : PairingService {
    private val inner = ApPairingService(cloud, hotspot, scanner)
    private val bleDevices = java.util.concurrent.ConcurrentHashMap<String, ScanDeviceBean>()

    override val bluetoothPairing: Boolean = true

    /** Wi-Fi setup hotspots, and Tuya devices in Bluetooth pairing mode found by the SDK's own scan. */
    override fun candidates(): Flow<PairCandidate> = merge(inner.candidates(), bluetoothCandidates())

    private fun bluetoothCandidates(): Flow<PairCandidate> = callbackFlow {
        val operator = ThingHomeSdk.getBleOperator()
        android.util.Log.d("SmartLifePair", "bluetooth scan: supported=${operator.isBleSupported}, on=${operator.isBluetoothOpened}")
        operator.startLeScan(120_000, ScanType.SINGLE, object : BleScanResponse {
            override fun onResult(bean: ScanDeviceBean?) {
                val b = bean ?: return
                android.util.Log.d("SmartLifePair", "bluetooth found: name=${b.name} uuid=${b.uuid?.takeLast(4)} product=${b.productId} bound=${b.isbind} type=${b.deviceType} rssi=${b.rssi}")
                val id = b.uuid?.takeIf { it.isNotBlank() } ?: return
                if (b.isbind) return
                bleDevices[id] = b
                trySend(PairCandidate(id, b.name?.takeIf { it.isNotBlank() } ?: "Tuya device ${b.mac.orEmpty().takeLast(5)}", "Bluetooth setup", canPair = true))
            }
        })
        awaitClose { runCatching { operator.stopLeScan() } }
    }

    override fun pair(candidate: PairCandidate, ssid: String, password: String): Flow<PairingEvent> =
        if (bleDevices.containsKey(candidate.id) && !candidate.id.startsWith("SmartLife-", ignoreCase = true)) pairOverBluetooth(candidate, ssid, password)
        else pairOverHotspot(candidate, ssid, password)

    private fun pairOverBluetooth(candidate: PairCandidate, ssid: String, password: String): Flow<PairingEvent> = flow {
        val scan = bleDevices[candidate.id] ?: run { emit(PairingEvent.Failed(PairFailure.NOT_IN_PAIRING_MODE)); return@flow }
        try {
            emit(PairingEvent.Progress("Requesting a pairing token", 5))
            val token = cloud.pairingToken().group()
            val homeId = cloud.homeId()
            runCatching { ThingHomeSdk.getBleOperator().stopLeScan() }
            emit(PairingEvent.Progress("Setting the device up over Bluetooth (up to two minutes)", 30))
            // The constructor only remembers the scan result. The SDK reads uuid itself and crashes on an empty one.
            val bean = MultiModeActivatorBean(scan).apply {
                uuid = scan.uuid; mac = scan.mac; address = scan.address; deviceType = scan.deviceType; flag = scan.flag
                productId = scan.productId
                this.homeId = homeId; this.ssid = ssid; this.pwd = password; this.token = token; timeout = 120_000
            }
            val result = suspendCancellableCoroutine<Result<DeviceBean>> { c ->
                val activator = ThingHomeSdk.getActivator().newMultiModeActivator()
                activator.startActivator(bean, object : IMultiModeActivatorListener {
                    override fun onSuccess(device: DeviceBean?) {
                        if (c.isActive) c.resume(device?.let { Result.success(it) } ?: Result.failure(IllegalStateException("No device returned")))
                    }
                    override fun onFailure(code: Int, message: String?, extra: Any?) {
                        android.util.Log.d("SmartLifePair", "bluetooth setup failed: $message ($code)")
                        if (c.isActive) c.resume(Result.failure(IllegalStateException("$message ($code)")))
                    }
                })
                c.invokeOnCancellation { runCatching { activator.stopActivator(scan.uuid) } }
            }
            result.fold(
                onSuccess = { d ->
                    val key = d.localKey
                    if (key.isNullOrBlank()) { emit(PairingEvent.Failed(PairFailure.CLOUD_ERROR)); return@fold }
                    store.put(SharedDevice(d.devId.orEmpty(), key, d.name.orEmpty().ifBlank { candidate.name }))
                    emit(PairingEvent.Done(Device(d.devId.orEmpty(), d.name.orEmpty().ifBlank { candidate.name }, null, d.category.orEmpty(), d.isOnline == true)))
                },
                onFailure = { emit(PairingEvent.Failed(PairFailure.BLUETOOTH_ERROR)) },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: CloudException) {
            android.util.Log.d("SmartLifePair", "cloud error: ${e.message}")
            emit(PairingEvent.Failed(PairFailure.CLOUD_ERROR))
        }
    }

    private fun pairOverHotspot(candidate: PairCandidate, ssid: String, password: String): Flow<PairingEvent> = flow {
        inner.pair(candidate, ssid, password).collect { event ->
            if (event is PairingEvent.Done) {
                val key = runCatching { cloud.devices().firstOrNull { it.id == event.device.id }?.localKey }.getOrNull()
                if (key.isNullOrBlank()) { emit(PairingEvent.Failed(PairFailure.CLOUD_ERROR)); return@collect }
                store.put(SharedDevice(event.device.id, key, event.device.name))
            }
            emit(event)
        }
    }
}
