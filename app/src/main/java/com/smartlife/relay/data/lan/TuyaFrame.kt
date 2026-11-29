package com.smartlife.relay.data.lan

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Tuya LAN protocol 3.3 framing (TCP 6668).
 *
 *   0x000055AA | seq(4) | cmd(4) | len(4) | [retcode(4)] payload | crc32(4) | 0x0000AA55
 *
 * `len` counts everything after itself (retcode + payload + crc + suffix). Devices prefix their replies with a
 * 4-byte return code; requests from the phone have none. Payloads are AES-128-ECB (PKCS7) with the device
 * local key. CONTROL payloads additionally start with the 15-byte header "3.3" + 12 zero bytes.
 */
object TuyaFrame {
    const val PREFIX = 0x000055AA
    const val SUFFIX = 0x0000AA55
    const val CMD_CONTROL = 0x07
    const val CMD_STATUS = 0x08
    const val CMD_HEARTBEAT = 0x09
    const val CMD_DP_QUERY = 0x0A

    private val VERSION_HEADER = "3.3".toByteArray() + ByteArray(12)

    data class Frame(val seq: Int, val cmd: Int, val retcode: Int?, val json: String)

    fun encrypt(key: ByteArray, plain: ByteArray): ByteArray =
        cipher(Cipher.ENCRYPT_MODE, key).doFinal(plain)

    fun decrypt(key: ByteArray, data: ByteArray): ByteArray =
        cipher(Cipher.DECRYPT_MODE, key).doFinal(data)

    private fun cipher(mode: Int, key: ByteArray): Cipher {
        require(key.size == 16) { "Tuya local key must be 16 bytes" }
        return Cipher.getInstance("AES/ECB/PKCS5Padding").apply { init(mode, SecretKeySpec(key, "AES")) }
    }

    /** Builds a frame. [retcode] is non-null only for device-to-phone replies. */
    fun encode(key: ByteArray, seq: Int, cmd: Int, json: String, retcode: Int? = null): ByteArray {
        var payload = if (json.isEmpty()) ByteArray(0) else encrypt(key, json.toByteArray())
        if (cmd == CMD_CONTROL && retcode == null) payload = VERSION_HEADER + payload
        val body = ByteArrayOutputStream().apply {
            if (retcode != null) write(ByteBuffer.allocate(4).putInt(retcode).array())
            write(payload)
        }.toByteArray()
        val head = ByteBuffer.allocate(16)
            .putInt(PREFIX).putInt(seq).putInt(cmd).putInt(body.size + 8).array()
        val crc = CRC32().apply { update(head); update(body) }.value.toInt()
        return head + body + ByteBuffer.allocate(8).putInt(crc).putInt(SUFFIX).array()
    }

    /** Total frame length once the 16-byte header is known. */
    fun frameLength(header: ByteArray): Int {
        val b = ByteBuffer.wrap(header)
        require(b.getInt(0) == PREFIX) { "Bad frame prefix" }
        return 16 + b.getInt(12)
    }

    /** Parses a complete frame. [fromDevice] frames carry the 4-byte return code. */
    fun decode(key: ByteArray, frame: ByteArray, fromDevice: Boolean): Frame {
        val b = ByteBuffer.wrap(frame)
        require(frame.size >= 24 && b.getInt(0) == PREFIX) { "Bad frame prefix" }
        val seq = b.getInt(4)
        val cmd = b.getInt(8)
        val len = b.getInt(12)
        require(frame.size == 16 + len) { "Frame length mismatch" }
        require(b.getInt(frame.size - 4) == SUFFIX) { "Bad frame suffix" }
        val crc = CRC32().apply { update(frame, 0, frame.size - 8) }.value.toInt()
        require(b.getInt(frame.size - 8) == crc) { "Bad frame CRC" }

        var off = 16
        var retcode: Int? = null
        if (fromDevice) {
            retcode = b.getInt(off)
            off += 4
        }
        var payload = frame.copyOfRange(off, frame.size - 8)
        if (payload.size >= VERSION_HEADER.size && payload.copyOfRange(0, 3).contentEquals("3.3".toByteArray())) {
            payload = payload.copyOfRange(VERSION_HEADER.size, payload.size)
        }
        val json = if (payload.isEmpty()) "" else String(decrypt(key, payload))
        return Frame(seq, cmd, retcode, json)
    }
}
