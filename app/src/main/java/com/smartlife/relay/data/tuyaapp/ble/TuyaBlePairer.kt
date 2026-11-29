package com.smartlife.relay.data.tuyaapp.ble

import com.smartlife.relay.data.tuya.CloudDevice
import com.smartlife.relay.data.tuya.PairingToken
import com.smartlife.relay.domain.PairFailure
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** A Tuya module found advertising: its address, the uuid decrypted from the advertisement, and its product key. */
data class BleModule(val address: String, val name: String, val uuid: String, val productKey: String)

/** The key and IV the cloud issues for the first message. */
class BleKeys(val key11: ByteArray, val iv: ByteArray)

/** What the pairing needs from the cloud. [TuyaAppCloud] implements it. */
interface BleCloud {
    suspend fun wifiToken(): PairingToken
    suspend fun bleKeys(uuid: String): BleKeys
    suspend fun securityConfig(): JsonObject
    /** Polls until the device shows up under [token] (its 8-character part); null when [timeoutMs] runs out. */
    suspend fun waitForDevice(token: String, timeoutMs: Long): CloudDevice?
}

/** One open connection to a module. Chunks are what the module's characteristics carry (not whole messages). */
interface BleLink : AutoCloseable {
    /** Largest write, from the negotiated ATT MTU. */
    val chunkSize: Int
    suspend fun write(chunk: ByteArray)
    /** The next notification chunk, or null after [timeoutMs]. Throws when the link drops. */
    suspend fun nextChunk(timeoutMs: Long): ByteArray?
}

class BlePairException(val reason: PairFailure, message: String) : Exception(message)

/** The whole Bluetooth setup, step by step. Pure Kotlin over [BleLink] and [BleCloud], so it is tested with a simulated module. */
class TuyaBlePairer(
    private val cloud: BleCloud,
    private val connect: suspend (BleModule) -> BleLink,
    private val country: () -> String,
    private val newSession: (BleKeys, String) -> TuyaBle.Session = { k, uuid -> TuyaBle.Session(k.key11, k.iv, uuid) },
    private val registerWaitMs: Long = 120_000,
    private val joinWaitMs: Long = 25_000,
    private val stepTimeoutMs: Long = 10_000,
) {
    suspend fun pair(module: BleModule, ssid: String, password: String, progress: (String, Int) -> Unit): CloudDevice {
        progress("Asking the cloud for keys", 5)
        val token = cloud.wifiToken()
        val region = cloud.securityConfig()
        val keys = cloud.bleKeys(module.uuid)
        val wifiToken = (region["code"]?.jsonPrimitive?.contentOrNull?.substringBefore('-') ?: token.region) + token.token + token.secret

        progress("Connecting to the device", 20)
        val link = try { connect(module) } catch (e: CancellationException) { throw e } catch (e: Exception) { throw BlePairException(PairFailure.BLUETOOTH_ERROR, "connect: ${e.message}") }
        link.use {
            val session = newSession(keys, module.uuid)
            val reader = Reader(link)
            progress("Introducing ourselves", 35)
            send(link, session.deviceInfoRequest(link.chunkSize - 1))
            session.onDeviceInfo(reader.message(stepTimeoutMs, "device info"))
            progress("Pairing", 50)
            send(link, session.pairRequest())
            val reply = TuyaBle.unseal(session.key12!!, reader.message(stepTimeoutMs, "pair"))
            if (!reply.crcOk || reply.cmd != TuyaBle.CMD_PAIR || reply.data.firstOrNull()?.toInt() != 0)
                throw BlePairException(PairFailure.BLUETOOTH_ERROR, "the device refused to pair")
            progress("Sending the Wi-Fi details", 65)
            send(link, session.wifiRequest(ssid, password, wifiToken, region, country()))
            // The module reports network status 1 once it is on Wi-Fi. Silence is not an error: the cloud has the last word.
            withTimeoutOrNull(joinWaitMs) {
                while (true) {
                    val m = try { reader.message(2_000, "status") } catch (e: BlePairException) { continue }
                    val o = TuyaBle.unseal(session.key12!!, m)
                    if (o.crcOk && o.cmd == TuyaBle.CMD_NET_STATUS && o.data.firstOrNull()?.toInt() == 1) break
                }
            }
        }
        progress("Waiting for the device to register", 80)
        return cloud.waitForDevice(token.token, registerWaitMs)
            ?: throw BlePairException(PairFailure.TIMEOUT, "the device did not register; check the Wi-Fi name, password and 2.4 GHz band")
    }

    private suspend fun send(link: BleLink, message: ByteArray) {
        try { TuyaBle.chunks(message, link.chunkSize).forEach { link.write(it) } }
        catch (e: CancellationException) { throw e } catch (e: Exception) { throw BlePairException(PairFailure.BLUETOOTH_ERROR, "write: ${e.message}") }
    }

    private class Reader(private val link: BleLink) {
        private val reassembler = TuyaBle.Reassembler()

        suspend fun message(timeoutMs: Long, what: String): ByteArray {
            val end = System.currentTimeMillis() + timeoutMs
            while (true) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) throw BlePairException(PairFailure.BLUETOOTH_ERROR, "no answer to $what")
                val chunk = try { link.nextChunk(left) } catch (e: CancellationException) { throw e } catch (e: Exception) { throw BlePairException(PairFailure.BLUETOOTH_ERROR, "link: ${e.message}") }
                reassembler.feed(chunk ?: continue)?.let { return it }
            }
        }
    }
}
