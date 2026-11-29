package com.smartlife.relay.data.tuyaapp.ble

import com.smartlife.relay.data.tuya.CloudDevice
import com.smartlife.relay.data.tuya.PairingToken
import com.smartlife.relay.domain.PairFailure
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Runs the whole Bluetooth setup against a simulated module that speaks the protocol from protocols.md section 2. */
class TuyaBlePairerTest {
    private val key11 = ByteArray(16) { it.toByte() }
    private val iv = ByteArray(16) { (0xF0 + it).toByte() }
    private val uuid = "0123456789abcdef"
    private val module = BleModule("00:11:22:33:44:55", "TUYA_", uuid, "key7mapd9sdpyyf9")
    private val region = buildJsonObject { put("code", "WE-PROD"); put("pub", 1); put("url0", "h3-we.iot-dns.com") }

    private class FakeCloud(val registers: Boolean = true, val uuid: String = "0123456789abcdef") : BleCloud {
        val calls = mutableListOf<String>()
        override suspend fun wifiToken(): PairingToken { calls += "token"; return PairingToken("WE", "abcdefgh", "wxyz") }
        override suspend fun bleKeys(uuid: String): BleKeys { calls += "keys:$uuid"; return BleKeys(ByteArray(16) { it.toByte() }, ByteArray(16) { (0xF0 + it).toByte() }) }
        override suspend fun securityConfig(): JsonObject { calls += "config"; return buildJsonObject { put("url0", "h3-we.iot-dns.com"); put("code", "WE-PROD"); put("pub", 1) } }
        override suspend fun waitForDevice(token: String, timeoutMs: Long): CloudDevice? {
            calls += "wait:$token"
            return if (registers) CloudDevice("dev1", uuid, "Breaker", "dlq", true, "pid", null, null, localKey = "0123456789abcdef", activeTime = 1) else null
        }
    }

    /** A module that answers like the real one: device info under key11, then pair and Wi-Fi under key12. */
    private class SimModule(val key11: ByteArray, val pairReply: Int = 0, val answers: Boolean = true, val dropAfterWifi: Boolean = false) : BleLink {
        override val chunkSize = 20
        var closed = false
        private var dropped = false
        var wifiJson: String? = null
        var sawUuid: String? = null
        private val toPhone = ArrayDeque<ByteArray>()
        private val reasm = TuyaBle.Reassembler()
        private val pairRand = byteArrayOf(1, 2, 3, 4, 5, 6)
        private val key12 = TuyaBle.key12(key11, pairRand)
        private var sn = 0
        private val rng = java.util.Random(7)

        private fun reply(mode: Int, key: ByteArray, ack: Int, cmd: Int, data: ByteArray) {
            val iv = ByteArray(16).also(rng::nextBytes)
            TuyaBle.chunks(TuyaBle.seal(mode, key, iv, TuyaBle.frame(++sn, ack, cmd, data)), chunkSize, 4).forEach { toPhone.add(it) }
        }

        override suspend fun write(chunk: ByteArray) {
            if (!answers) return
            val m = reasm.feed(chunk) ?: return
            val o = TuyaBle.unseal(if (m[0].toInt() == TuyaBle.MODE_KEY11) key11 else key12, m)
            check(o.crcOk) { "the phone sent a damaged frame" }
            when (o.cmd) {
                TuyaBle.CMD_DEVICE_INFO -> reply(TuyaBle.MODE_KEY11, key11, o.sn, TuyaBle.CMD_DEVICE_INFO, ByteArray(6) + pairRand + ByteArray(103))
                TuyaBle.CMD_PAIR -> { sawUuid = String(o.data, 0, 16); reply(TuyaBle.MODE_KEY12, key12, o.sn, TuyaBle.CMD_PAIR, byteArrayOf(pairReply.toByte())) }
                TuyaBle.CMD_WIFI -> {
                    wifiJson = String(o.data, 4, o.data.size - 4)
                    reply(TuyaBle.MODE_KEY12, key12, 0, TuyaBle.CMD_STATUS, byteArrayOf(0, 0, 0, 4) + """{"type":0,"stage":0,"status":0}""".toByteArray())
                    reply(TuyaBle.MODE_KEY12, key12, 0, TuyaBle.CMD_NET_STATUS, byteArrayOf(0))
                    if (dropAfterWifi) dropped = true else reply(TuyaBle.MODE_KEY12, key12, 0, TuyaBle.CMD_NET_STATUS, byteArrayOf(1))
                }
            }
        }

        override suspend fun nextChunk(timeoutMs: Long): ByteArray? {
            toPhone.removeFirstOrNull()?.let { return it }
            if (dropped) throw LinkClosedException()
            delay(minOf(timeoutMs, 10)); return toPhone.removeFirstOrNull()
        }

        override fun close() { closed = true }
    }

    private fun pairer(cloud: BleCloud, link: BleLink?, step: Long = 2_000, join: Long = 2_000, advertising: Boolean = true) =
        TuyaBlePairer(cloud, { link ?: error("no radio") }, { "IL" }, stepTimeoutMs = step, joinWaitMs = join, registerWaitMs = 500, advertising = { advertising })

    @Test fun pairs_a_module_and_returns_the_registered_device() = runBlocking {
        val cloud = FakeCloud(); val sim = SimModule(key11); val progress = mutableListOf<Int>()
        val device = pairer(cloud, sim).pair(module, "HomeNet", "pass word") { _, p -> progress += p }
        assertEquals("dev1", device.id); assertEquals("0123456789abcdef", device.localKey)
        assertEquals(uuid, sim.sawUuid)
        val json = Json.parseToJsonElement(sim.wifiJson!!).jsonObject
        assertEquals("HomeNet", json["ssid"]!!.jsonPrimitive.content); assertEquals("pass word", json["pwd"]!!.jsonPrimitive.content)
        assertEquals("WEabcdefghwxyz", json["token"]!!.jsonPrimitive.content); assertEquals("IL", json["ccode"]!!.jsonPrimitive.content)
        assertEquals("WE-PROD", json["reg"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        assertEquals(listOf("token", "config", "keys:$uuid", "wait:abcdefgh"), cloud.calls)
        assertEquals(progress.sorted(), progress); assertTrue(sim.closed)
    }

    /** The real module closes the link itself once it has the Wi-Fi details. That once froze the app: a loop that never suspended. */
    @Test fun a_module_that_drops_the_link_after_the_wifi_details_still_pairs() = runBlocking {
        val sim = SimModule(key11, dropAfterWifi = true)
        val device = kotlinx.coroutines.withTimeout(5_000) { pairer(FakeCloud(), sim, join = 20_000).pair(module, "HomeNet", "pw") { _, _ -> } }
        assertEquals("dev1", device.id); assertTrue(sim.closed)
    }

    @Test fun a_module_that_stopped_advertising_is_reported_at_once() = runBlocking {
        val cloud = FakeCloud()
        try { pairer(cloud, SimModule(key11), advertising = false).pair(module, "n", "p") { _, _ -> }; fail() }
        catch (e: BlePairException) { assertEquals(PairFailure.NOT_IN_PAIRING_MODE, e.reason) }
        assertTrue("no cloud call is wasted on a module that is gone", cloud.calls.isEmpty())
    }

    @Test fun the_link_is_closed_when_the_cloud_fails() = runBlocking {
        val sim = SimModule(key11)
        val failing = object : BleCloud by FakeCloud() { override suspend fun bleKeys(uuid: String): BleKeys { kotlinx.coroutines.delay(50); throw com.smartlife.relay.data.tuya.CloudException(null, "no keys") } }
        try { pairer(failing, sim).pair(module, "n", "p") { _, _ -> }; fail() } catch (e: com.smartlife.relay.data.tuya.CloudException) { }
        kotlinx.coroutines.delay(50); assertTrue(sim.closed)
    }

    @Test fun a_refused_pair_request_is_a_bluetooth_error() = runBlocking {
        try { pairer(FakeCloud(), SimModule(key11, pairReply = 1)).pair(module, "n", "p") { _, _ -> }; fail() }
        catch (e: BlePairException) { assertEquals(PairFailure.BLUETOOTH_ERROR, e.reason) }
    }

    @Test fun a_silent_module_is_a_bluetooth_error() = runBlocking {
        try { pairer(FakeCloud(), SimModule(key11, answers = false), step = 150).pair(module, "n", "p") { _, _ -> }; fail() }
        catch (e: BlePairException) { assertEquals(PairFailure.BLUETOOTH_ERROR, e.reason); assertTrue(e.message!!.contains("device info")) }
    }

    @Test fun a_wrong_key_gets_no_answer_from_the_module() = runBlocking {
        // The simulated module drops what it cannot decrypt, as the real one does: here the cloud's key is not the module's.
        val sim = SimModule(ByteArray(16) { 9 })
        try { pairer(FakeCloud(), sim, step = 150).pair(module, "n", "p") { _, _ -> }; fail() }
        catch (e: IllegalStateException) { assertTrue(e.message!!.contains("damaged")) }
        catch (e: BlePairException) { assertEquals(PairFailure.BLUETOOTH_ERROR, e.reason) }
    }

    @Test fun a_module_that_never_registers_times_out() = runBlocking {
        try { pairer(FakeCloud(registers = false), SimModule(key11)).pair(module, "n", "p") { _, _ -> }; fail() }
        catch (e: BlePairException) { assertEquals(PairFailure.TIMEOUT, e.reason) }
    }

    @Test fun a_failed_connection_is_a_bluetooth_error() = runBlocking {
        try { pairer(FakeCloud(), null).pair(module, "n", "p") { _, _ -> }; fail() }
        catch (e: BlePairException) { assertEquals(PairFailure.BLUETOOTH_ERROR, e.reason) }
    }
}
