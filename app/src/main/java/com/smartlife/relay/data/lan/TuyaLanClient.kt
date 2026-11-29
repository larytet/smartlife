package com.smartlife.relay.data.lan

import com.smartlife.relay.domain.LanPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Address and key of one relay on the local network. */
data class LanDevice(val id: String, val host: String, val localKey: ByteArray, val port: Int = 6668)

/**
 * Talks protocol 3.3 to relays on the LAN. One short-lived TCP connection per command keeps the client
 * stateless. Only protocol 3.3 is implemented; 3.4/3.5 need a session-key handshake and are not supported yet.
 */
class TuyaLanClient(
    private val devices: Map<String, LanDevice>,
    private val connectTimeoutMs: Int = 400,
    private val readTimeoutMs: Int = 400,
    private val clock: () -> Long = System::currentTimeMillis,
) : LanPort {

    private val seq = AtomicInteger(1)
    private val seen = ConcurrentHashMap<String, Long>()
    private val json = Json { ignoreUnknownKeys = true }

    override fun lastSeenMs(deviceId: String): Long? = seen[deviceId]

    /** Reads the relay's data points; returns the switch state of [dp] (default "1" = switch_1). */
    suspend fun query(deviceId: String, dp: String = "1"): Boolean = withContext(Dispatchers.IO) {
        val dev = device(deviceId)
        val req = buildJsonObject { put("gwId", dev.id); put("devId", dev.id) }.toString()
        val reply = exchange(dev, TuyaFrame.CMD_DP_QUERY, req) { it.cmd == TuyaFrame.CMD_DP_QUERY }
        readSwitch(reply.json, dp).also { seen[deviceId] = clock() }
    }

    override suspend fun setSwitch(deviceId: String, on: Boolean): Boolean = setSwitch(deviceId, on, "1")

    suspend fun setSwitch(deviceId: String, on: Boolean, dp: String): Boolean = withContext(Dispatchers.IO) {
        val dev = device(deviceId)
        val req = buildJsonObject {
            put("devId", dev.id)
            put("uid", dev.id)
            put("t", (clock() / 1000).toString())
            put("dps", buildJsonObject { put(dp, on) })
        }.toString()
        val ack = exchange(dev, TuyaFrame.CMD_CONTROL, req) { it.cmd == TuyaFrame.CMD_CONTROL }
        require(ack.retcode == null || ack.retcode == 0) { "Device rejected the command (code ${ack.retcode})" }
        // Confirm with a status read instead of trusting the ack.
        val confirmed = query(deviceId, dp)
        seen[deviceId] = clock()
        confirmed
    }

    private fun device(id: String) = devices[id] ?: error("Unknown LAN device $id")

    private fun readSwitch(jsonText: String, dp: String): Boolean {
        val dps = json.parseToJsonElement(jsonText).jsonObject["dps"]?.jsonObject
            ?: error("Reply has no data points")
        return (dps[dp] as? JsonPrimitive)?.booleanOrNull ?: error("Data point $dp missing in reply")
    }

    private fun exchange(dev: LanDevice, cmd: Int, payloadJson: String, accept: (TuyaFrame.Frame) -> Boolean): TuyaFrame.Frame {
        Socket().use { s ->
            s.connect(InetSocketAddress(dev.host, dev.port), connectTimeoutMs)
            s.soTimeout = readTimeoutMs
            s.tcpNoDelay = true
            s.getOutputStream().apply {
                write(TuyaFrame.encode(dev.localKey, seq.getAndIncrement(), cmd, payloadJson))
                flush()
            }
            val input = DataInputStream(s.getInputStream())
            // Devices may push an unsolicited status frame first; skip frames until the one we asked for.
            repeat(4) {
                val head = ByteArray(16).also { input.readFully(it) }
                val rest = ByteArray(TuyaFrame.frameLength(head) - 16).also { input.readFully(it) }
                val frame = TuyaFrame.decode(dev.localKey, head + rest, fromDevice = true)
                if (accept(frame)) return frame
            }
            error("No reply to command $cmd")
        }
    }
}

/** For tests and tools: builds the JSON a relay sends for its data points. */
internal fun dpsJson(dp: String, on: Boolean): String =
    JsonObject(mapOf("dps" to buildJsonObject { put(dp, on) })).toString()
