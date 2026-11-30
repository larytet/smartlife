package com.smartlife.relay.data.tuyaapp.ble

import com.smartlife.relay.data.tuya.CloudDevice
import com.smartlife.relay.data.tuya.CloudUnreachable
import com.smartlife.relay.data.tuya.PairingToken
import com.smartlife.relay.domain.PairFailure
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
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
    /** The next notification chunk, or null after [timeoutMs]. Throws [LinkClosedException] when the device drops the link. */
    suspend fun nextChunk(timeoutMs: Long): ByteArray?
}

open class BlePairException(val reason: PairFailure, message: String) : Exception(message)

/** The device closed the link. Expected once it has the Wi-Fi details; a failure at any earlier step. */
class LinkClosedException(message: String = "the device closed the link") : BlePairException(PairFailure.BLUETOOTH_ERROR, message)

/**
 * Polls [fetch] until it returns a device or [timeoutMs] runs out (null). A failed poll is not the end: the device may already be
 * registered, so only [maxFailures] unreachable answers in a row give up. A refusal by the server is final.
 */
suspend fun pollForDevice(timeoutMs: Long, intervalMs: Long = 2_000, maxFailures: Int = 4, fetch: suspend () -> CloudDevice?): CloudDevice? {
    val end = System.currentTimeMillis() + timeoutMs
    var failures = 0
    while (System.currentTimeMillis() < end) {
        try { fetch()?.let { return it }; failures = 0 }
        catch (e: CloudUnreachable) { if (++failures >= maxFailures) throw e }
        delay(intervalMs)
    }
    return null
}

/** The whole Bluetooth setup, step by step. Pure Kotlin over [BleLink] and [BleCloud], so it is tested with a simulated module. */
class TuyaBlePairer(
    private val cloud: BleCloud,
    private val connect: suspend (BleModule) -> BleLink,
    private val country: () -> String,
    private val newSession: (BleKeys, String) -> TuyaBle.Session = { k, uuid -> TuyaBle.Session(k.key11, k.iv, uuid) },
    private val registerWaitMs: Long = 120_000,
    private val joinWaitMs: Long = 25_000,
    private val stepTimeoutMs: Long = 10_000,
    private val log: (String) -> Unit = {},
    /** True when the module is heard advertising right now. The module only advertises for about 100 s after it enters pairing mode. */
    private val advertising: suspend (BleModule) -> Boolean = { true },
    /** A connect that has not finished by then is given up: the radio's own timeout is not relied on. */
    private val connectTimeoutMs: Long = 20_000,
    /** Calls to the cloud before the Bluetooth part are repeated this often when the cloud is unreachable, [cloudRetryMs] apart. */
    private val cloudAttempts: Int = 3,
    private val cloudRetryMs: Long = 700,
) {
    suspend fun pair(module: BleModule, ssid: String, password: String, progress: (String, Int) -> Unit): CloudDevice {
        progress("Looking for the device", 3)
        if (!advertising(module)) throw BlePairException(PairFailure.NOT_IN_PAIRING_MODE, "the device is not advertising; put it back in pairing mode")
        val keysAndLink = coroutineScope {
            // Connect while the cloud answers: the module's pairing window is short, so no time is wasted waiting for the keys first.
            progress("Connecting to the device", 10)
            val linkJob = async { try { withTimeout(connectTimeoutMs) { connect(module) } } catch (e: TimeoutCancellationException) { throw BlePairException(PairFailure.BLUETOOTH_ERROR, "connect: timed out") } catch (e: CancellationException) { throw e } catch (e: Exception) { throw BlePairException(PairFailure.BLUETOOTH_ERROR, "connect: ${e.message}") } }
            try {
                progress("Asking the cloud for keys", 15)
                val token = cloudCall { cloud.wifiToken() }
                val region = cloudCall { cloud.securityConfig() }
                val keys = cloudCall { cloud.bleKeys(module.uuid) }
                log("keys and token ready for ${module.uuid.takeLast(4)}")
                Triple(token, region, keys) to linkJob.await()
            } catch (e: Throwable) {
                linkJob.cancel()
                if (linkJob.isCompleted && !linkJob.isCancelled) runCatching { linkJob.getCompleted().close() }
                throw e
            }
        }
        val (token, region, keys) = keysAndLink.first
        val link = keysAndLink.second
        val wifiToken = (region["code"]?.jsonPrimitive?.contentOrNull?.substringBefore('-') ?: token.region) + token.token + token.secret
        link.use {
            val session = newSession(keys, module.uuid)
            val reader = Reader(link)
            progress("Introducing ourselves", 35)
            send(link, session.deviceInfoRequest(link.chunkSize - 1))
            protocol("device info") { session.onDeviceInfo(reader.message(stepTimeoutMs, "device info")) }
            log("device info answered")
            progress("Pairing", 50)
            send(link, session.pairRequest())
            val reply = protocol("pair") { TuyaBle.unseal(session.key12!!, reader.message(stepTimeoutMs, "pair")) }
            if (!reply.crcOk || reply.cmd != TuyaBle.CMD_PAIR || reply.data.firstOrNull()?.toInt() != 0)
                throw BlePairException(PairFailure.BLUETOOTH_ERROR, "the device refused to pair")
            log("paired; sending the Wi-Fi details")
            progress("Sending the Wi-Fi details", 65)
            send(link, session.wifiRequest(ssid, password, wifiToken, region, country()))
            // The module reports network status 1 once it is on Wi-Fi, and usually drops the link itself soon after. Neither is required:
            // the cloud has the last word, so a closed link or silence just moves on to waiting for registration.
            withTimeoutOrNull(joinWaitMs) {
                loop@ while (true) {
                    val m = try { reader.message(2_000, "status") }
                    catch (e: LinkClosedException) { log("link closed after the Wi-Fi details"); break@loop }
                    catch (e: BlePairException) { continue@loop }
                    val o = try { TuyaBle.unseal(session.key12!!, m) } catch (e: Exception) { log("module: unreadable message"); continue@loop }
                    log("module: cmd 0x${o.cmd.toString(16)} ${o.data.size} bytes${if (o.crcOk) "" else " (bad crc)"}")
                    if (o.crcOk && o.cmd == TuyaBle.CMD_NET_STATUS && o.data.firstOrNull()?.toInt() == 1) break@loop
                }
            }
        }
        log("waiting for the cloud to list the device")
        progress("Waiting for the device to register", 80)
        return cloud.waitForDevice(token.token, registerWaitMs)
            ?: throw BlePairException(PairFailure.TIMEOUT, "the device did not register; check the Wi-Fi name, password and 2.4 GHz band")
    }

    /** A cloud call before the Bluetooth part; repeated when the cloud is unreachable, because the module's pairing window is short. */
    private suspend fun <T> cloudCall(block: suspend () -> T): T {
        var attempt = 0
        while (true) {
            try { return block() }
            catch (e: CloudUnreachable) { if (++attempt >= cloudAttempts) throw e; log("cloud unreachable, trying again"); delay(cloudRetryMs) }
        }
    }

    /** What the module sends is not trusted: damaged or unexpected data is a Bluetooth error, never an uncaught exception. */
    private inline fun <T> protocol(what: String, block: () -> T): T =
        try { block() }
        catch (e: BlePairException) { throw e }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { throw BlePairException(PairFailure.BLUETOOTH_ERROR, "$what: unreadable answer (${e.message})") }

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
                val chunk = try { link.nextChunk(left) } catch (e: CancellationException) { throw e } catch (e: LinkClosedException) { throw e } catch (e: Exception) { throw BlePairException(PairFailure.BLUETOOTH_ERROR, "link: ${e.message}") }
                val whole = try { reassembler.feed(chunk ?: continue) } catch (e: Exception) { throw BlePairException(PairFailure.BLUETOOTH_ERROR, "$what: damaged chunk") }
                whole?.let { return it }
            }
        }
    }
}
