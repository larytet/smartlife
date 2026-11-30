package com.smartlife.relay.data.tuya

import com.smartlife.relay.domain.Device
import com.smartlife.relay.domain.PairCandidate
import com.smartlife.relay.domain.PairFailure
import com.smartlife.relay.domain.PairingEvent
import com.smartlife.relay.domain.PairingService
import com.smartlife.relay.domain.WifiNetwork
import com.smartlife.relay.domain.WifiScanner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** True for the open hotspot a Tuya device broadcasts in AP mode (slow-blinking light). */
fun isSetupHotspot(ssid: String): Boolean = ssid.startsWith("SmartLife-", ignoreCase = true) || ssid.startsWith("SL-", ignoreCase = true)

/** One entry of the home-network drop-down. [only5Ghz] means the router offers this name on 5 GHz only. */
data class NetworkChoice(val ssid: String, val level: Int, val only5Ghz: Boolean)

/**
 * Everything the phone can see except setup hotspots (those are devices, not networks, and include the one being
 * paired), strongest first. A router that broadcasts one name on both bands is scanned as several entries, so they are
 * merged by name: it counts as 5 GHz only just when no 2.4 GHz entry exists, since a device can only join 2.4 GHz.
 */
fun networkChoices(all: List<WifiNetwork>): List<NetworkChoice> =
    all.filter { it.ssid.isNotBlank() && !isSetupHotspot(it.ssid) }
        .groupBy { it.ssid }
        .map { (ssid, same) -> NetworkChoice(ssid, same.maxOf { it.level }, only5Ghz = same.none { it.is24Ghz }) }
        .sortedByDescending { it.level }

/** The networks for the picker: those a device can join (2.4 GHz) first, then the 5 GHz-only ones, each strongest first. */
data class NetworkLists(val usable: List<NetworkChoice>, val fiveGhzOnly: List<NetworkChoice>)

/** Splits [all] (already strongest first) by band, keeping only names that contain [query] (case does not matter). */
fun networkLists(all: List<NetworkChoice>, query: String): NetworkLists {
    val q = query.trim()
    val hits = all.filter { q.isEmpty() || it.ssid.contains(q, ignoreCase = true) }
    return NetworkLists(hits.filterNot { it.only5Ghz }, hits.filter { it.only5Ghz })
}

/** Signal strength as 1 to 4 bars, from the level in dBm. */
fun signalBars(levelDbm: Int): Int = when {
    levelDbm >= -55 -> 4
    levelDbm >= -65 -> 3
    levelDbm >= -75 -> 2
    else -> 1
}

/**
 * Pairs a device by AP mode, with no Tuya app (protocols/EARU/ap-mode.md): get a pairing token from the cloud while
 * still online, join the device's hotspot, hand it the Wi-Fi details, rejoin the home network, then wait until the
 * device shows up in the account.
 */
class ApPairingService(
    private val cloud: TuyaCloud,
    private val hotspot: HotspotConnector,
    private val scanner: WifiScanner,
    private val provisionerFor: (DeviceLink) -> DeviceProvisioner = { ApProvisioner(it) },
    private val registrationWaitMs: Long = 120_000,
    private val pollMs: Long = 5_000,
    private val settleMs: Long = 3_000,
    private val scanRounds: Int = 24,
    private val scanDelayMs: Long = 2_500,
) : PairingService {

    override fun candidates(): Flow<PairCandidate> = flow {
        repeat(scanRounds) { round ->
            val scan = scanner.scan()
            val seen = scan.getOrNull().orEmpty()
            android.util.Log.d("SmartLifePair", "scan $round: ${seen.size} networks, setup hotspots=${seen.filter { isSetupHotspot(it.ssid) }.map { it.ssid }}" +
                (scan.exceptionOrNull()?.let { ", error: ${it.message}" } ?: ""))
            seen.filter { isSetupHotspot(it.ssid) }
                .forEach { emit(PairCandidate(it.ssid, it.ssid, "Wi-Fi setup hotspot")) }
            delay(scanDelayMs)
        }
    }

    override fun pair(candidate: PairCandidate, ssid: String, password: String): Flow<PairingEvent> = flow {
        if (!isSetupHotspot(candidate.id)) {
            emit(PairingEvent.Failed(PairFailure.NOT_A_SETUP_HOTSPOT))   // e.g. a Bluetooth find: only the AP route is implemented
            return@flow
        }
        var connection: HotspotConnection? = null
        try {
            emit(PairingEvent.Progress("Requesting a pairing token", 5))
            val token = cloud.pairingToken()
            val before = cloud.devices().associate { it.id to it }

            emit(PairingEvent.Progress("Joining the device's hotspot. Approve the Android prompt", 20))
            connection = hotspot.connect(candidate.id)
            val provisioner = provisionerFor(connection.link)

            emit(PairingEvent.Progress("Reading the device's information", 45))
            val device = provisioner.discover()
            if (device.version != "3.5") {
                emit(PairingEvent.Failed(PairFailure.UNSUPPORTED_FIRMWARE))
                return@flow
            }

            emit(PairingEvent.Progress("Sending the Wi-Fi details", 60))
            android.util.Log.d("SmartLifePair", "sending config to ${device.address}, firmware ${device.version}")
            if (!provisioner.sendConfig(device, ssid, password, token).accepted) {
                android.util.Log.d("SmartLifePair", "config not accepted")
                emit(PairingEvent.Failed(PairFailure.SETUP_REJECTED))
                return@flow
            }

            connection.close()          // hand the phone back to its normal Wi-Fi before waiting
            connection = null
            emit(PairingEvent.Progress("Reconnecting to your Wi-Fi", 75))
            delay(settleMs)

            emit(PairingEvent.Progress("Waiting for the device to register (up to ${registrationWaitMs / 1000} s)", 85))
            val ids = setOfNotNull(device.uuid, device.gwId)
            val deadline = System.currentTimeMillis() + registrationWaitMs
            while (System.currentTimeMillis() < deadline) {
                val found = try {
                    cloud.devices().firstOrNull {
                        (it.uuid in ids || it.id in ids) && isFresh(it, before[it.id])
                    }
                } catch (e: CloudException) {
                    android.util.Log.d("SmartLifePair", "waiting: ${e.message}")
                    null                   // the phone may not be back online yet; keep trying
                }
                if (found != null) {
                    emit(PairingEvent.Done(Device(found.id, found.name, null, found.category, found.online)))
                    return@flow
                }
                delay(pollMs)
            }
            emit(PairingEvent.Failed(PairFailure.REGISTRATION_TIMEOUT))
        } catch (e: CancellationException) {
            throw e
        } catch (e: ProvisionException) {
            android.util.Log.d("SmartLifePair", "failed: ${e.failure} - ${e.message}")
            emit(PairingEvent.Failed(e.failure))
        } catch (e: CloudException) {
            android.util.Log.d("SmartLifePair", "cloud error: code=${e.code} ${e.message}")
            emit(PairingEvent.Failed(PairFailure.CLOUD_ERROR))
        } finally {
            connection?.close()
        }
    }

    /**
     * A device that was already in the account keeps its id when it is set up again, so "not seen before" would never
     * match. It counts as registered again when its activation time moved, it got a new local key, or it came back online.
     */
    private fun isFresh(now: CloudDevice, earlier: CloudDevice?): Boolean =
        earlier == null || (now.activeTime != null && now.activeTime != earlier.activeTime) || (now.localKey != null && now.localKey != earlier.localKey) || (now.online && !earlier.online)
}
