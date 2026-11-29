package com.smartlife.relay.data.tuyaapp.ble

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Tuya BLE provisioning for the 0xFD50 module variant: chunks, AES-CBC messages, the keys, and the messages that hand over Wi-Fi.
 * Decoded from a real pairing and described in protocols/protocols.md section 2; unit tests compare it with tools/tuya_ble_session.py.
 */
object TuyaBle {
    const val MODE_KEY11 = 0x0B
    const val MODE_KEY12 = 0x0C
    const val CMD_DEVICE_INFO = 0x0000
    const val CMD_PAIR = 0x0001
    const val CMD_NET_STATUS = 0x001E
    const val CMD_WIFI = 0x801B
    const val CMD_STATUS = 0x801F
    const val PROTOCOL_VERSION = 2

    const val SERVICE_UUID = "0000fd50-0000-1000-8000-00805f9b34fb"
    const val WRITE_UUID = "00000001-0000-1001-8001-00805f9b07d0"
    const val NOTIFY_UUID = "00000002-0000-1001-8001-00805f9b07d0"
    const val COMPANY_ID = 0x07D0

    fun crc16(data: ByteArray): Int {
        var crc = 0xFFFF
        for (b in data) {
            crc = crc xor (b.toInt() and 0xFF)
            repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0xA001 else crc ushr 1 }
        }
        return crc
    }

    fun varint(value: Int): ByteArray {
        var n = value
        val out = ArrayList<Byte>()
        while (true) {
            val low = n and 0x7F
            n = n ushr 7
            out.add((low or (if (n != 0) 0x80 else 0)).toByte())
            if (n == 0) return out.toByteArray()
        }
    }

    /** Returns the value and the index after it. */
    fun readVarint(buf: ByteArray, start: Int): Pair<Int, Int> {
        var value = 0; var shift = 0; var i = start
        while (true) {
            val b = buf[i++].toInt() and 0xFF
            value = value or ((b and 0x7F) shl shift)
            shift += 7
            if (b and 0x80 == 0) return value to i
        }
    }

    private fun cbc(mode: Int, key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray =
        Cipher.getInstance("AES/CBC/NoPadding").apply { init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(iv)) }.doFinal(data)

    /** sn(4) ack(4) cmd(2) length(2) data crc16(2), big-endian; the CRC covers everything before it. */
    fun frame(sn: Int, ack: Int, cmd: Int, data: ByteArray): ByteArray {
        val body = ByteBuffer.allocate(12 + data.size).putInt(sn).putInt(ack).putShort(cmd.toShort()).putShort(data.size.toShort()).put(data).array()
        return body + byteArrayOf((crc16(body) shr 8).toByte(), crc16(body).toByte())
    }

    /** mode(1) iv(16) AES-128-CBC(frame zero-padded to a multiple of 16). */
    fun seal(mode: Int, key: ByteArray, iv: ByteArray, frame: ByteArray): ByteArray {
        val padded = frame + ByteArray((16 - frame.size % 16) % 16)
        return byteArrayOf(mode.toByte()) + iv + cbc(Cipher.ENCRYPT_MODE, key, iv, padded)
    }

    class Opened(val sn: Int, val ack: Int, val cmd: Int, val data: ByteArray, val crcOk: Boolean)

    fun unseal(key: ByteArray, message: ByteArray): Opened {
        require(message.size >= 33) { "message too short" }
        val iv = message.copyOfRange(1, 17)
        val ct = message.copyOfRange(17, 17 + (message.size - 17) / 16 * 16)
        val plain = cbc(Cipher.DECRYPT_MODE, key, iv, ct)
        val bb = ByteBuffer.wrap(plain)
        val sn = bb.int; val ack = bb.int; val cmd = bb.short.toInt() and 0xFFFF; val len = bb.short.toInt() and 0xFFFF
        if (12 + len + 2 > plain.size) return Opened(sn, ack, cmd, ByteArray(0), false)      // a damaged message
        val data = plain.copyOfRange(12, 12 + len)
        val crc = ((plain[12 + len].toInt() and 0xFF) shl 8) or (plain[13 + len].toInt() and 0xFF)
        return Opened(sn, ack, cmd, data, crc16(plain.copyOfRange(0, 12 + len)) == crc)
    }

    /** First chunk `0 | varint(total) | version<<4 | data`, later chunks `n | data`. */
    fun chunks(message: ByteArray, maxPacket: Int, version: Int = PROTOCOL_VERSION): List<ByteArray> {
        val first = varint(0) + varint(message.size) + byteArrayOf((version shl 4).toByte())
        val out = ArrayList<ByteArray>()
        val room = maxPacket - first.size
        out.add(first + message.copyOfRange(0, minOf(room, message.size)))
        var pos = minOf(room, message.size); var n = 1
        while (pos < message.size) {
            val head = varint(n++)
            val end = minOf(message.size, pos + maxPacket - head.size)
            out.add(head + message.copyOfRange(pos, end))
            pos = end
        }
        return out
    }

    /** Joins notification chunks into messages. */
    class Reassembler {
        private var total = 0
        private var buf = ByteArray(0)

        fun feed(chunk: ByteArray): ByteArray? {
            val (n, i) = readVarint(chunk, 0)
            if (n == 0) {
                val (len, j) = readVarint(chunk, i)
                total = len
                buf = chunk.copyOfRange(j + 1, chunk.size)       // skip the version byte
            } else if (total != 0) buf += chunk.copyOfRange(i, chunk.size) else return null
            if (total != 0 && buf.size >= total) {
                val message = buf.copyOfRange(0, total)
                total = 0; buf = ByteArray(0)
                return message
            }
            return null
        }
    }

    fun key12(key11: ByteArray, pairRand: ByteArray): ByteArray = MessageDigest.getInstance("MD5").digest(key11 + pairRand)

    /** 86 bytes: the ASCII uuid, then three flags copied from the SDK's pairing (their meaning is not known). */
    fun pairData(uuid: String): ByteArray = ByteArray(86).also { d ->
        uuid.toByteArray(Charsets.US_ASCII).copyInto(d, 0, 0, minOf(16, uuid.length))
        d[45] = 1; d[82] = 1; d[83] = 1
    }

    /** `00 00 00 01` then compact JSON with sorted keys, as the SDK writes it. [region] is the cloud's security-config object. */
    fun wifiData(ssid: String, password: String, token: String, region: JsonObject, country: String): ByteArray {
        val body = buildJsonObject {
            put("ccode", country); put("mac", ""); put("pwd", password); put("reg", sorted(region)); put("ssid", ssid); put("token", token)
        }
        return byteArrayOf(0, 0, 0, 1) + body.toString().toByteArray(Charsets.UTF_8)
    }

    private fun sorted(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.entries.sortedBy { it.key }.associate { it.key to sorted(it.value) })
        is JsonArray -> JsonArray(e.map(::sorted))
        else -> e
    }

    private const val ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"

    private fun decompressId(raw: ByteArray): String {
        val out = StringBuilder()
        for (i in 0 until 5) {
            val a = raw[i * 3].toInt() and 0xFF; val b = raw[i * 3 + 1].toInt() and 0xFF; val c = raw[i * 3 + 2].toInt() and 0xFF
            listOf(a shr 2, ((a and 3) shl 4) or (b shr 4), ((b and 15) shl 2) or (c shr 6), c and 63).forEach { out.append(ALPHABET[it]) }
        }
        return out.toString()
    }

    /**
     * The module's uuid (BLE ID) from its advertisement. [service] is the 0xFD50 service data (`43 04 00 10` + the 16-character
     * product key); [manufacturer] is the company-0x07D0 data without the company id: mode(1), ability(2), flags(1), then the
     * 16-byte encrypted ID. Key and IV are both MD5([service]); flags bit 0 means a compressed 20-character ID.
     */
    fun uuidFromAdvertisement(service: ByteArray, manufacturer: ByteArray): String {
        require(manufacturer.size >= 20) { "manufacturer data too short" }
        val key = MessageDigest.getInstance("MD5").digest(service)
        val plain = cbc(Cipher.DECRYPT_MODE, key, key, manufacturer.copyOfRange(4, 20))
        return if (manufacturer[3].toInt() and 1 != 0) decompressId(plain) else String(plain, Charsets.US_ASCII).trimEnd('\u0000')
    }

    /** Builds the phone's messages and remembers the counters and keys; one per pairing. */
    class Session(private val key11: ByteArray, private val iv: ByteArray, private val uuid: String, private val rng: SecureRandom = SecureRandom(),
                  private val ivSource: (() -> ByteArray)? = null) {
        private var sn = 0
        var key12: ByteArray? = null
            private set

        private fun nextIv() = ivSource?.invoke() ?: ByteArray(16).also(rng::nextBytes)

        /** First message: mode 0x0B, key11, and the IV the cloud issued with it. [maxPacket] is the largest packet we accept. */
        fun deviceInfoRequest(maxPacket: Int): ByteArray =
            seal(MODE_KEY11, key11, iv, frame(++sn, 0, CMD_DEVICE_INFO, byteArrayOf((maxPacket shr 8).toByte(), maxPacket.toByte())))

        /** Reads the module's answer and derives key12 from its pair_rand (data[6..12)). */
        fun onDeviceInfo(message: ByteArray): ByteArray {
            val o = unseal(key11, message)
            require(o.crcOk && o.cmd == CMD_DEVICE_INFO && o.data.size >= 12) { "unexpected or damaged device-info reply" }
            val pairRand = o.data.copyOfRange(6, 12)
            key12 = key12(key11, pairRand)
            return pairRand
        }

        private fun sealed12(cmd: Int, data: ByteArray) = seal(MODE_KEY12, checkNotNull(key12) { "device info first" }, nextIv(), frame(++sn, 0, cmd, data))

        fun pairRequest() = sealed12(CMD_PAIR, pairData(uuid))
        fun wifiRequest(ssid: String, password: String, token: String, region: JsonObject, country: String) =
            sealed12(CMD_WIFI, wifiData(ssid, password, token, region, country))
    }
}
