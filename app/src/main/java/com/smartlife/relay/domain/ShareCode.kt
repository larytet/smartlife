package com.smartlife.relay.domain

import java.util.zip.CRC32

/** What a share code carries: the device id, its LAN key and a label. No address, account or cloud data. */
data class SharedDevice(val id: String, val localKey: String, val name: String)

/**
 * Text form of a [SharedDevice] for QR codes and copy & paste, e.g. `SL1-MFRGG-ZDFMZ-...`.
 *
 * Case-insensitive on input: letters are upper-cased, spaces, hyphens and line breaks are ignored, and the look-alike
 * digits 0, 1 and 8 are read as O, I and B. The body is Base32 (A-Z, 2-7) of version, id, key and name followed by a
 * 16-bit checksum, so a typo is reported instead of silently producing a wrong device. Output only uses characters
 * that the compact QR "alphanumeric" mode holds.
 */
object ShareCode {
    private const val PREFIX = "SL1"
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private const val GROUP = 5
    private const val MAX_NAME_BYTES = 40

    fun encode(device: SharedDevice): String {
        val id = device.id.toByteArray(Charsets.US_ASCII)
        val key = device.localKey.toByteArray(Charsets.US_ASCII)
        require(id.size in 1..255 && key.size in 1..255) { "id or key has an unsupported length" }
        var name = device.name.trim().toByteArray(Charsets.UTF_8)
        if (name.size > MAX_NAME_BYTES) name = name.copyOf(MAX_NAME_BYTES)   // may cut a character; decode tolerates it
        val body = byteArrayOf(id.size.toByte()) + id + byteArrayOf(key.size.toByte()) + key + name
        val withCheck = body + checksum(body)
        return PREFIX + "-" + base32(withCheck).chunked(GROUP).joinToString("-")
    }

    /** Returns the device, or a failure whose message is shown to the user. */
    fun decode(text: String): Result<SharedDevice> = runCatching {
        val clean = text.uppercase().filter { it.isLetterOrDigit() }
            .map { when (it) { '0' -> 'O'; '1' -> 'I'; '8' -> 'B'; else -> it } }.joinToString("")
        // The prefix itself contains a 1, which was just read as an I.
        require(clean.startsWith("SLI")) { "This is not a SmartLife share code" }
        val bytes = unbase32(clean.substring(PREFIX.length))
        require(bytes.size > 4) { "The code is too short" }
        val body = bytes.copyOf(bytes.size - 2)
        require(bytes.copyOfRange(bytes.size - 2, bytes.size).contentEquals(checksum(body))) {
            "The code has a typo or is incomplete"
        }
        var p = 0
        val idLen = body[p++].toInt() and 0xFF
        require(p + idLen < body.size) { "The code is damaged" }
        val id = String(body, p, idLen, Charsets.US_ASCII); p += idLen
        val keyLen = body[p++].toInt() and 0xFF
        require(p + keyLen <= body.size) { "The code is damaged" }
        val key = String(body, p, keyLen, Charsets.US_ASCII); p += keyLen
        val name = String(body, p, body.size - p, Charsets.UTF_8).trim()
        SharedDevice(id, key, name.ifBlank { "Shared device" })
    }.recoverCatching { throw IllegalArgumentException(it.message ?: "The code is not valid") }

    private fun checksum(data: ByteArray): ByteArray {
        val c = CRC32().apply { update(data) }.value
        return byteArrayOf((c shr 8).toByte(), c.toByte())
    }

    private fun base32(data: ByteArray): String {
        val out = StringBuilder()
        var buffer = 0
        var bits = 0
        for (b in data) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) { out.append(ALPHABET[(buffer shr (bits - 5)) and 31]); bits -= 5 }
            buffer = buffer and ((1 shl bits) - 1)
        }
        if (bits > 0) out.append(ALPHABET[(buffer shl (5 - bits)) and 31])
        return out.toString()
    }

    private fun unbase32(text: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (ch in text) {
            val v = ALPHABET.indexOf(ch)
            require(v >= 0) { "The code contains the character '$ch', which is not allowed" }
            buffer = (buffer shl 5) or v
            bits += 5
            if (bits >= 8) { out.write((buffer shr (bits - 8)) and 0xFF); bits -= 8 }
            buffer = buffer and ((1 shl bits) - 1)
        }
        return out.toByteArray()
    }
}
