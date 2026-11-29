package com.smartlife.relay.data.shared

import com.smartlife.relay.data.dev.PacketLog
import com.smartlife.relay.data.tuya.FrameException
import com.smartlife.relay.data.tuya.V35Frame
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Local-network protocol 3.5 as implemented by Tuya's open device-side code (`tuya_lan.c`) and described by TinyTuya:
 * UDP discovery on 6667, then TCP 6668 with a three-message session-key handshake (0x03, 0x04, 0x05), then commands
 * encrypted with AES-GCM under the session key. See protocols/EARU/lan-3.5.md.
 */
object Lan35 {
    const val CMD_START = 0x03
    const val CMD_RESP = 0x04
    const val CMD_FINISH = 0x05
    const val CMD_STATUS = 0x08       // pushed by the device when a data point changes
    const val CMD_HEARTBEAT = 0x09
    const val CMD_CONTROL = 0x0D
    const val CMD_QUERY = 0x10

    /** Fixed, public key of the discovery broadcasts. */
    val DISCOVERY_KEY: ByteArray = MessageDigest.getInstance("MD5").digest("yGAdlopoPVldABfn".toByteArray())

    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    /** session key = first 16 bytes of AES-128-GCM(localKey, nonce = randA[0..12), plaintext = randA xor randB). */
    fun sessionKey(localKey: ByteArray, randA: ByteArray, randB: ByteArray): ByteArray {
        val x = ByteArray(16) { (randA[it].toInt() xor randB[it].toInt()).toByte() }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(localKey, "AES"), GCMParameterSpec(128, randA.copyOf(12)))
        return c.doFinal(x).copyOf(16)
    }

    /** Decrypted device payloads are a 4-byte return code and then JSON, but broadcasts may omit the code. */
    fun jsonOf(plaintext: ByteArray): JsonObject? {
        val start = plaintext.indexOf('{'.code.toByte())
        if (start < 0) return null
        var end = plaintext.size
        while (end > start && plaintext[end - 1] == 0.toByte()) end--
        return runCatching { json.parseToJsonElement(String(plaintext, start, end - start, Charsets.UTF_8)).jsonObject }.getOrNull()
    }

    /** The data points of a status or control reply: `dps` at the top, or inside `data`. */
    fun dpsOf(obj: JsonObject?): Map<String, kotlinx.serialization.json.JsonElement> =
        ((obj?.get("dps") ?: (obj?.get("data") as? JsonObject)?.get("dps")) as? JsonObject) ?: emptyMap()

    /** Listens for broadcasts and returns device id to address for the wanted ids, or what was found when time ends. */
    fun discover(wanted: Set<String>, timeoutMs: Int = 7000, port: Int = 6667, onHeard: (String) -> Unit = {}): Map<String, String> {
        val found = mutableMapOf<String, String>()
        if (wanted.isEmpty()) return found
        val deadline = System.currentTimeMillis() + timeoutMs
        DatagramSocket(null).use { s ->
            s.reuseAddress = true
            s.bind(InetSocketAddress(port))
            val buf = ByteArray(2048)
            while (found.keys.containsAll(wanted).not()) {
                val left = (deadline - System.currentTimeMillis()).toInt()
                if (left <= 0) break
                s.soTimeout = left
                val p = DatagramPacket(buf, buf.size)
                try { s.receive(p) } catch (_: SocketTimeoutException) { break }
                val parsed = runCatching { V35Frame.parse(p.data.copyOf(p.length), DISCOVERY_KEY) }.getOrNull() ?: continue
                PacketLog.record(false, "${p.address.hostAddress} (broadcast)", parsed.type, parsed.sequence, p.length, parsed.plaintext)
                val info = jsonOf(parsed.plaintext) ?: continue
                val id = info["gwId"]?.jsonPrimitive?.content ?: continue
                onHeard(id)
                if (id in wanted) found[id] = info["ip"]?.jsonPrimitive?.content ?: p.address.hostAddress.orEmpty()
            }
        }
        return found
    }

    /** One TCP connection with a negotiated session. Close it when done. */
    class Link private constructor(private val socket: Socket, private val sessionKey: ByteArray, private val peer: String = "") : AutoCloseable {
        private val input = DataInputStream(socket.getInputStream())
        private var seq = 1
        private val sendLock = Any()
        private val requestLock = Any()
        private val pending = ConcurrentHashMap<Int, CompletableFuture<V35Frame.Parsed>>()

        /** True once [pump] owns the reading: requests then wait for their answer from it instead of reading themselves. */
        @Volatile var multiplexed = false

        /** Number of frames received since the link opened; a listener watches it to tell a silent device from a quiet one. */
        val framesRead = AtomicLong()

        fun request(cmd: Int, payload: ByteArray, readTimeoutMs: Int = 3000): V35Frame.Parsed {
            if (multiplexed) return synchronized(requestLock) {
                val reply = CompletableFuture<V35Frame.Parsed>()
                pending[cmd] = reply
                try {
                    send(cmd, payload, sessionKey)
                    reply.get(readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
                } catch (e: TimeoutException) {
                    throw FrameException("No answer to command $cmd")
                } catch (e: ExecutionException) {
                    throw e.cause ?: e
                } finally {
                    pending.remove(cmd, reply)
                }
            }
            socket.soTimeout = readTimeoutMs
            send(cmd, payload, sessionKey)
            repeat(6) {
                val f = readFrame(sessionKey)
                if (f.type == cmd) return f
            }
            throw FrameException("No answer to command $cmd")
        }

        private fun send(cmd: Int, payload: ByteArray, key: ByteArray) = synchronized(sendLock) {
            val frame = V35Frame.serialize(seq, cmd, payload, key)
            PacketLog.record(true, peer, cmd, seq, frame.size, payload)
            seq++
            socket.getOutputStream().apply { write(frame); flush() }
        }

        /**
         * Reads frames until the socket closes (then throws), handing each to [onFrame] after completing the request it
         * answers. Set [multiplexed] first so requests made meanwhile are answered from here. Blocks; another thread ends it
         * by closing the link.
         */
        fun pump(onFrame: (V35Frame.Parsed) -> Unit) {
            multiplexed = true
            socket.soTimeout = 0
            try {
                while (true) {
                    val f = readFrame(sessionKey)
                    framesRead.incrementAndGet()
                    pending.remove(f.type)?.complete(f)
                    onFrame(f)
                }
            } finally {
                multiplexed = false
                pending.values.forEach { it.completeExceptionally(java.io.IOException("Link closed")) }
            }
        }

        /** Keep-alive; the device answers with a frame of the same command. */
        fun heartbeat() = send(CMD_HEARTBEAT, ByteArray(0), sessionKey)

        private fun readFrame(key: ByteArray): V35Frame.Parsed {
            val head = ByteArray(V35Frame.HEAD_LEN).also(input::readFully)
            val rest = ByteArray(V35Frame.totalLength(head) - head.size).also(input::readFully)
            val parsed = V35Frame.parse(head + rest, key)
            PacketLog.record(false, peer, parsed.type, parsed.sequence, head.size + rest.size, parsed.plaintext)
            return parsed
        }

        fun status(id: String): Map<String, kotlinx.serialization.json.JsonElement> {
            val body = buildJsonObject { put("gwId", id); put("devId", id) }.toString().toByteArray()
            return dpsOf(jsonOf(request(CMD_QUERY, body).plaintext))
        }

        fun control(dps: JsonObject, nowSeconds: Long): Int {
            val inner = buildJsonObject { put("protocol", 5); put("t", nowSeconds); put("data", buildJsonObject { put("dps", dps) }) }
            val header = "3.5".toByteArray() + ByteArray(12)
            val reply = request(CMD_CONTROL, header + inner.toString().toByteArray()).plaintext
            return if (reply.size >= 4) java.nio.ByteBuffer.wrap(reply, 0, 4).int else 0
        }

        override fun close() = socket.close()

        companion object {
            fun open(host: String, localKey: String, port: Int = 6668, timeoutMs: Int = 3000): Link {
                val key = localKey.toByteArray(Charsets.US_ASCII)
                val socket = Socket()
                try {
                    socket.connect(InetSocketAddress(host, port), timeoutMs)
                    socket.soTimeout = timeoutMs
                    socket.tcpNoDelay = true
                    val tmp = Link(socket, key, host)
                    val randA = ByteArray(16).also(random::nextBytes)
                    tmp.send(CMD_START, randA, key)
                    var reply = tmp.readFrame(key)
                    while (reply.type != CMD_RESP) reply = tmp.readFrame(key)
                    var p = reply.plaintext
                    if (p.size == 4 + 48) p = p.copyOfRange(4, p.size)       // the device may prefix a return code
                    if (p.size < 48) throw FrameException("Handshake answer too short")
                    val randB = p.copyOf(16)
                    if (!MessageDigest.isEqual(p.copyOfRange(16, 48), hmac(key, randA))) {
                        throw FrameException("The device did not prove it knows the key; the shared key is wrong or outdated")
                    }
                    tmp.send(CMD_FINISH, hmac(key, randB), key)
                    return Link(socket, sessionKey(key, randA, randB), host).also { it.seq = tmp.seq }
                } catch (e: Exception) {
                    socket.close(); throw e
                }
            }
        }
    }
}
