package com.smartlife.relay.data.tuyaapp.ble.sim

import com.smartlife.relay.data.tuya.CloudDevice
import com.smartlife.relay.data.tuya.CloudException
import com.smartlife.relay.data.tuya.CloudUnreachable
import com.smartlife.relay.data.tuya.PairingToken
import com.smartlife.relay.data.tuyaapp.ble.BleCloud
import com.smartlife.relay.data.tuyaapp.ble.BleKeys
import com.smartlife.relay.data.tuyaapp.ble.BleLink
import com.smartlife.relay.data.tuyaapp.ble.LinkClosedException
import com.smartlife.relay.data.tuyaapp.ble.TuyaBle
import com.smartlife.relay.data.tuyaapp.ble.pollForDevice
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.Random

/** The state shared by the simulated phone-side cloud, the module and the module's route to the cloud. */
class World(val s: Scenario, val waitMs: Long) {
    val moduleKey = ByteArray(16) { (it * 3).toByte() }
    val iv = ByteArray(16) { (0xF0 + it).toByte() }
    val uuid = "0123456789abcdef"
    val token = PairingToken("WE", "abcdefgh", "wxyz")
    val expectedWifiToken = "WE" + token.token + token.secret

    @Volatile var module: SimModule? = null
    /** When the module got onto the router, with the token it was given. */
    @Volatile var joinedAt: Long? = null
    @Volatile var joinedWithToken: String? = null
    val cloudCalls = java.util.concurrent.atomic.AtomicInteger()
}

/** The cloud as the phone sees it. Fails according to [Scenario.pre] and [Scenario.poll]; the device shows up only when the module could register. */
class SimCloud(private val w: World, private val pollIntervalMs: Long = 15) : BleCloud {
    private val firstCalls = HashSet<String>()
    private var polls = 0

    private fun gate(kind: String, reach: Reach) {
        w.cloudCalls.incrementAndGet()
        when (reach) {
            Reach.UP -> {}
            Reach.DOWN -> throw CloudUnreachable("no network ($kind)")
            Reach.FLAKY -> if (firstCalls.add(kind)) throw CloudUnreachable("connection reset ($kind)")
            Reach.REJECTED -> throw CloudException(null, "session expired ($kind)")
        }
    }

    override suspend fun wifiToken(): PairingToken { delay(1); gate("token", w.s.pre); return w.token }
    override suspend fun securityConfig(): JsonObject { delay(1); gate("config", w.s.pre); return buildJsonObject { put("url0", "h3-we.iot-dns.com"); put("code", "WE-PROD"); put("pub", 1) } }
    override suspend fun bleKeys(uuid: String): BleKeys {
        delay(1); gate("keys", w.s.pre)
        // A wrong key from the cloud: the module cannot read what the phone sends.
        val key = if (w.s.fault == Fault.WRONG_KEY) ByteArray(16) { 9 } else w.moduleKey
        return BleKeys(key, w.iv)
    }

    override suspend fun waitForDevice(token: String, timeoutMs: Long): CloudDevice? = pollForDevice(timeoutMs, pollIntervalMs) {
        delay(1); polls++
        // A flaky poll fails every other time; DOWN and REJECTED fail every time.
        if (w.s.poll == Reach.FLAKY) { w.cloudCalls.incrementAndGet(); if (polls % 2 == 1) throw CloudUnreachable("poll dropped") } else gate("poll", w.s.poll)
        val joined = w.joinedAt
        val registers = joined != null && w.joinedWithToken == w.expectedWifiToken && w.s.device != DeviceCloud.DOWN &&
            System.currentTimeMillis() - joined >= (if (w.s.device == DeviceCloud.SLOW) w.waitMs / 3 else 0)
        if (registers) CloudDevice("dev1", w.uuid, "Breaker", "dlq", true, "pid", null, null, localKey = "0123456789abcdef", activeTime = 1) else null
    }
}

/** A module that speaks the protocol of protocols.md section 2 and misbehaves as [Scenario.fault] says. */
class SimModule(private val w: World) : BleLink {
    private val s = w.s
    override val chunkSize = s.chunk
    @Volatile var closed = false
    var wifiJson: JsonObject? = null
    private var dead = false
    private var sn = 0
    private val out = ArrayDeque<ByteArray>()
    private val reasm = TuyaBle.Reassembler()
    private val pairRand = byteArrayOf(1, 2, 3, 4, 5, 6)
    private val key12 = TuyaBle.key12(w.moduleKey, pairRand)
    private val rng = Random(s.id.hashCode().toLong())
    private fun f(x: Fault) = s.fault == x

    private fun queue(mode: Int, key: ByteArray, ack: Int, cmd: Int, data: ByteArray, corruptCrc: Boolean = false) {
        val frame = TuyaBle.frame(++sn, ack, cmd, data).also { if (corruptCrc) it[it.size - 1] = (it[it.size - 1].toInt() xor 0x55).toByte() }
        val chunks = TuyaBle.chunks(TuyaBle.seal(mode, key, ByteArray(16).also(rng::nextBytes), frame), chunkSize, 4)
        when {
            f(Fault.DROP_MID_MESSAGE) && cmd == TuyaBle.CMD_DEVICE_INFO && chunks.size > 1 -> { out.add(chunks[0]); dead = true }
            f(Fault.DUP_CHUNK) && cmd == TuyaBle.CMD_DEVICE_INFO && chunks.size > 2 -> { chunks.forEachIndexed { i, c -> out.add(c); if (i == 1) out.add(c) } }
            else -> chunks.forEach { out.add(it) }
        }
    }

    override suspend fun write(chunk: ByteArray) {
        if (dead || closed) throw IOException("the link is closed")
        if (f(Fault.SLOW_REPLIES)) delay(rng.nextInt(20).toLong())
        val m = try { reasm.feed(chunk) } catch (e: Exception) { null } ?: return
        val key = if (m[0].toInt() == TuyaBle.MODE_KEY11) w.moduleKey else key12
        val o = try { TuyaBle.unseal(key, m) } catch (e: Exception) { return }
        if (!o.crcOk) return                                    // a module drops what it cannot read
        when (o.cmd) {
            TuyaBle.CMD_DEVICE_INFO -> when {
                f(Fault.SILENT_AT_INFO) -> {}
                f(Fault.DROP_AT_INFO) -> dead = true
                f(Fault.INFO_GARBAGE) -> TuyaBle.chunks(ByteArray(80).also(rng::nextBytes), chunkSize, 4).forEach { out.add(it) }
                f(Fault.INFO_TRUNCATED) -> queue(TuyaBle.MODE_KEY11, w.moduleKey, o.sn, TuyaBle.CMD_DEVICE_INFO, ByteArray(5))
                else -> queue(TuyaBle.MODE_KEY11, w.moduleKey, o.sn, TuyaBle.CMD_DEVICE_INFO, ByteArray(6) + pairRand + ByteArray(103))
            }
            TuyaBle.CMD_PAIR -> when {
                f(Fault.SILENT_AT_PAIR) -> {}
                f(Fault.DROP_AT_PAIR) -> dead = true
                f(Fault.PAIR_REFUSED) -> queue(TuyaBle.MODE_KEY12, key12, o.sn, TuyaBle.CMD_PAIR, byteArrayOf(1))
                f(Fault.PAIR_BAD_CRC) -> queue(TuyaBle.MODE_KEY12, key12, o.sn, TuyaBle.CMD_PAIR, byteArrayOf(0), corruptCrc = true)
                f(Fault.PAIR_WRONG_CMD) -> queue(TuyaBle.MODE_KEY12, key12, o.sn, 0x0002, byteArrayOf(0))
                else -> queue(TuyaBle.MODE_KEY12, key12, o.sn, TuyaBle.CMD_PAIR, byteArrayOf(0))
            }
            TuyaBle.CMD_WIFI -> wifi(o.data)
        }
    }

    private fun wifi(data: ByteArray) {
        val json = Json.parseToJsonElement(String(data, 4, data.size - 4, Charsets.UTF_8)).jsonObject
        wifiJson = json
        // The module is on the router only if it got exactly the SSID and password, the router is 2.4 GHz, and the token is the cloud's.
        val joins = json["ssid"]?.jsonPrimitive?.content == s.ssid && json["pwd"]?.jsonPrimitive?.content == s.routerPassword && !s.fiveGhz
        queue(TuyaBle.MODE_KEY12, key12, 0, TuyaBle.CMD_STATUS, byteArrayOf(0, 0, 0, 4) + """{"type":0,"stage":0,"status":0}""".toByteArray())
        if (f(Fault.NOISE_AFTER_WIFI)) {
            queue(TuyaBle.MODE_KEY12, key12, 0, 0x801C, ByteArray(9) { it.toByte() })
            queue(TuyaBle.MODE_KEY12, key12, 0, 0x0022, byteArrayOf(0, 0))
        }
        queue(TuyaBle.MODE_KEY12, key12, 0, TuyaBle.CMD_NET_STATUS, byteArrayOf(0))
        if (joins) {
            w.joinedWithToken = json["token"]?.jsonPrimitive?.content
            w.joinedAt = System.currentTimeMillis()
            if (!f(Fault.NO_NET_STATUS) && !f(Fault.DROP_AFTER_WIFI)) queue(TuyaBle.MODE_KEY12, key12, 0, TuyaBle.CMD_NET_STATUS, byteArrayOf(1))
        }
        if (f(Fault.DROP_AFTER_WIFI)) dead = true
    }

    override suspend fun nextChunk(timeoutMs: Long): ByteArray? {
        out.removeFirstOrNull()?.let { return it }
        if (dead) throw LinkClosedException()
        delay(minOf(timeoutMs, 5)); return out.removeFirstOrNull()
    }

    override fun close() { closed = true }
}
