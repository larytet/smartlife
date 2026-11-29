package com.smartlife.relay.data.tuya

import com.smartlife.relay.data.dev.PacketLog
import com.smartlife.relay.domain.PairFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Socket
import java.net.SocketTimeoutException

/** The network path to a device's setup hotspot. On Android it is bound to the hotspot network; tests use loopback. */
interface DeviceLink {
    fun openUdp(port: Int): DatagramSocket
    fun connectTcp(host: String, port: Int, timeoutMs: Int): Socket
}

/** What the module says about itself in its once-per-second broadcast while in AP mode. */
data class Discovery(val address: String, val gwId: String?, val uuid: String?, val version: String?, val raw: JsonObject)

class ModuleFrame(val type: Int, val code: Int, val json: JsonObject?)

class ProvisionOutcome(val accepted: Boolean, val frames: List<ModuleFrame>)

class ProvisionException(val failure: PairFailure, message: String, cause: Throwable? = null) : Exception(message, cause)

/** The two network steps of AP-mode provisioning, as seen by the pairing service (and its tests). */
interface DeviceProvisioner {
    suspend fun discover(timeoutMs: Long = 12_000): Discovery
    suspend fun sendConfig(device: Discovery, ssid: String, password: String, token: PairingToken): ProvisionOutcome
}

/**
 * The two network steps of AP-mode provisioning, once the phone is on the device's hotspot (protocols/EARU/ap-mode.md):
 * read the module's broadcast on UDP 6667, then open TCP 6668, answer the module's TLS-PSK handshake as the server and
 * send the config frame (type 0x14: ssid, passwd, token). The module replies with status frames (0x1e) and then its
 * own answer to 0x14.
 */
class ApProvisioner(
    private val link: DeviceLink,
    private val discoveryPort: Int = 6667,
    private val configPort: Int = 6668,
) : DeviceProvisioner {
    override suspend fun discover(timeoutMs: Long): Discovery = withContext(Dispatchers.IO) {
        val socket = link.openUdp(discoveryPort)
        try {
            socket.soTimeout = 500
            val buf = ByteArray(4096)
            val end = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < end) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                } catch (e: SocketTimeoutException) {
                    continue
                }
                PacketLog.note("<- setup broadcast from ${packet.address.hostAddress}, ${packet.length} bytes")
                val info = decodeBroadcast(packet.data.copyOf(packet.length)) ?: continue
                return@withContext Discovery(
                    address = packet.address.hostAddress ?: info["ip"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    gwId = info["gwId"]?.jsonPrimitive?.contentOrNull,
                    uuid = info["uuid"]?.jsonPrimitive?.contentOrNull,
                    version = info["version"]?.jsonPrimitive?.contentOrNull,
                    raw = info,
                )
            }
            throw ProvisionException(PairFailure.NOT_IN_PAIRING_MODE, "The device did not broadcast on the setup network")
        } finally {
            socket.close()
        }
    }

    private fun decodeBroadcast(data: ByteArray): JsonObject? = try {
        val frame = V35Frame.parse(data)
        if (frame.type != V35Frame.TYPE_DISCOVERY) null else V35Frame.decodeDevicePayload(frame.plaintext).json
    } catch (e: Exception) {
        null
    }

    override suspend fun sendConfig(device: Discovery, ssid: String, password: String, token: PairingToken): ProvisionOutcome =
        withContext(Dispatchers.IO) {
            val socket = try {
                link.connectTcp(device.address, configPort, 8_000)
            } catch (e: IOException) {
                throw ProvisionException(PairFailure.HOTSPOT_UNAVAILABLE, "Could not open the device's config port", e)
            }
            try {
                val tls = try {
                    acceptPskTls(socket)
                } catch (e: Exception) {
                    android.util.Log.d("SmartLifePair", "TLS handshake failed: ${e.javaClass.simpleName}: ${e.message}")
                    throw ProvisionException(PairFailure.UNSUPPORTED_FIRMWARE, "TLS handshake with the device failed: ${e.message}", e)
                }
                try {
                    val config = V35Frame.configPlaintext(ssid, password, token)
                    PacketLog.record(true, "${device.address} (setup)", V35Frame.TYPE_AP_CONFIG, 1, config.size, config)
                    tls.outputStream.write(V35Frame.serialize(1, V35Frame.TYPE_AP_CONFIG, config))
                    tls.outputStream.flush()
                    readReplies(socket, tls.inputStream)
                } finally {
                    runCatching { tls.close() }
                }
            } finally {
                runCatching { socket.close() }
            }
        }

    private fun readReplies(socket: Socket, input: InputStream): ProvisionOutcome {
        val frames = mutableListOf<ModuleFrame>()
        var deadline = System.currentTimeMillis() + 20_000
        while (true) {
            val frame = try {
                socket.soTimeout = (deadline - System.currentTimeMillis()).coerceAtLeast(1).toInt()
                val head = readFully(input, V35Frame.HEAD_LEN)
                head + readFully(input, V35Frame.totalLength(head) - V35Frame.HEAD_LEN)
            } catch (e: SocketTimeoutException) {
                if (frames.isNotEmpty()) break     // the module reported status, then went quiet
                throw ProvisionException(PairFailure.TIMEOUT, "The device did not answer the Wi-Fi details", e)
            } catch (e: IOException) {
                if (frames.isNotEmpty()) break
                android.util.Log.d("SmartLifePair", "connection ended before any answer: ${e.javaClass.simpleName}: ${e.message}")
                throw ProvisionException(PairFailure.SETUP_REJECTED, "The device closed the connection without answering", e)
            }
            val parsed = V35Frame.parse(frame)
            val payload = V35Frame.decodeDevicePayload(parsed.plaintext)
            PacketLog.record(false, "setup device", parsed.type, parsed.sequence, frame.size, parsed.plaintext)
            android.util.Log.d("SmartLifePair", "device frame type=0x${parsed.type.toString(16)} code=${payload.code} ${payload.json?.let(V35Frame::redact).orEmpty()}")
            frames += ModuleFrame(parsed.type, payload.code, payload.json)
            if (parsed.type == V35Frame.TYPE_AP_CONFIG) break
            deadline = minOf(deadline, System.currentTimeMillis() + 6_000)   // status frames: wait a little for the answer
        }
        // 0x14 with code 0 is the direct answer; 0x1e frames are network-config status reports.
        android.util.Log.d("SmartLifePair", "frames=${frames.size} types=${frames.map { "0x" + it.type.toString(16) + "/" + it.code }}")
        val accepted = frames.any { it.type == V35Frame.TYPE_AP_CONFIG && it.code == 0 } || (frames.isNotEmpty() && frames.all { it.code == 0 })
        return ProvisionOutcome(accepted, frames)
    }

    private fun readFully(input: InputStream, n: Int): ByteArray {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(out, off, n - off)
            if (r < 0) throw IOException("connection closed")
            off += r
        }
        return out
    }
}
