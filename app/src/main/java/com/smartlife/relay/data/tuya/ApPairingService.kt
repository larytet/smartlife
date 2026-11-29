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
    private val scanRounds: Int = 4,
    private val scanDelayMs: Long = 2_500,
) : PairingService {

    override fun candidates(): Flow<PairCandidate> = flow {
        repeat(scanRounds) {
            scanner.scan().getOrNull().orEmpty()
                .filter { isSetupHotspot(it.ssid) }
                .forEach { emit(PairCandidate(it.ssid, it.ssid, "Wi-Fi setup hotspot")) }
            delay(scanDelayMs)
        }
    }

    override fun pair(candidate: PairCandidate, ssid: String, password: String): Flow<PairingEvent> = flow {
        if (!isSetupHotspot(candidate.id)) {
            emit(PairingEvent.Failed(PairFailure.NOT_SUPPORTED))   // e.g. a Bluetooth find: only the AP route is implemented
            return@flow
        }
        var connection: HotspotConnection? = null
        try {
            emit(PairingEvent.Progress("Requesting a pairing token", 5))
            val token = cloud.pairingToken()
            val known = cloud.devices().map { it.id }.toSet()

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
            if (!provisioner.sendConfig(device, ssid, password, token).accepted) {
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
                    cloud.devices().firstOrNull { it.id !in known && (it.uuid in ids || it.id in ids) }
                } catch (e: CloudException) {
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
            emit(PairingEvent.Failed(e.failure))
        } catch (e: CloudException) {
            emit(PairingEvent.Failed(PairFailure.CLOUD_ERROR))
        } finally {
            connection?.close()
        }
    }
}
