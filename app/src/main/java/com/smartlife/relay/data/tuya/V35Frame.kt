package com.smartlife.relay.data.tuya

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class FrameException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Tuya "v3.5" frame used in AP-mode provisioning (protocols/EARU/ap-mode.md). Layout, big-endian:
 *
 *     00 00 66 99 | AD (14) | nonce (12) | AES-128-GCM ciphertext | tag (16) | 00 00 99 66
 *     AD = version/reserved (1) | reserved (1) | sequence (4) | type (4) | length (4)   (length = nonce + data + tag)
 *
 * The 14 AD bytes are authenticated but not encrypted. The key is the fixed, public MD5("OXLvslCvUxcTPLGO").
 */
object V35Frame {
    val APP_KEY: ByteArray = MessageDigest.getInstance("MD5").digest("OXLvslCvUxcTPLGO".toByteArray(Charsets.US_ASCII))

    const val TYPE_DISCOVERY = 0x11
    const val TYPE_AP_CONFIG = 0x14
    const val TYPE_EXT_CMD = 0x1E

    /** Bytes needed to know a frame's total length: HEAD (4) + AD (14). */
    const val HEAD_LEN = 18

    private val HEAD = byteArrayOf(0x00, 0x00, 0x66, 0x99.toByte())
    private val TAIL = byteArrayOf(0x00, 0x00, 0x99.toByte(), 0x66)
    private const val AD_LEN = 14
    private val random = SecureRandom()
    private val json = Json { ignoreUnknownKeys = true }

    class Parsed(val sequence: Int, val type: Int, val plaintext: ByteArray)

    fun serialize(
        sequence: Int,
        type: Int,
        plaintext: ByteArray,
        key: ByteArray = APP_KEY,
        nonce: ByteArray = ByteArray(12).also(random::nextBytes),
    ): ByteArray {
        require(nonce.size == 12) { "nonce must be 12 bytes" }
        val ad = ByteBuffer.allocate(AD_LEN).put(0.toByte()).put(0.toByte())
            .putInt(sequence).putInt(type).putInt(12 + plaintext.size + 16).array()
        val ciphertextAndTag = gcm(Cipher.ENCRYPT_MODE, key, nonce, ad, plaintext)
        return HEAD + ad + nonce + ciphertextAndTag + TAIL
    }

    /** Total frame size, given at least the first [HEAD_LEN] bytes. */
    fun totalLength(first: ByteArray): Int {
        if (first.size < HEAD_LEN || !first.copyOfRange(0, 4).contentEquals(HEAD)) throw FrameException("not a v3.5 frame")
        return HEAD_LEN + ByteBuffer.wrap(first, 14, 4).int + 4
    }

    fun parse(frame: ByteArray, key: ByteArray = APP_KEY): Parsed {
        if (frame.size < HEAD_LEN + 12 + 16 + 4 ||
            !frame.copyOfRange(0, 4).contentEquals(HEAD) ||
            !frame.copyOfRange(frame.size - 4, frame.size).contentEquals(TAIL)
        ) throw FrameException("not a v3.5 frame")
        val bb = ByteBuffer.wrap(frame, 4, AD_LEN)
        bb.get(); bb.get()
        val sequence = bb.int
        val type = bb.int
        val length = bb.int
        if (length != frame.size - HEAD_LEN - 4) throw FrameException("frame length mismatch")
        val ad = frame.copyOfRange(4, 4 + AD_LEN)
        val nonce = frame.copyOfRange(18, 30)
        val body = frame.copyOfRange(30, frame.size - 4)
        val plaintext = try {
            gcm(Cipher.DECRYPT_MODE, key, nonce, ad, body)
        } catch (e: GeneralSecurityException) {
            throw FrameException("frame failed authentication", e)
        }
        return Parsed(sequence, type, plaintext)
    }

    private fun gcm(mode: Int, key: ByteArray, nonce: ByteArray, ad: ByteArray, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(ad)
        return cipher.doFinal(data)
    }

    /** Phone-to-device payload: bare JSON (the device parses the decrypted data directly, with no return-code prefix). */
    fun configPlaintext(ssid: String, password: String, token: PairingToken): ByteArray {
        val group = token.group()
        require(group.length <= 16) { "token group is longer than the device's 16-character field" }
        return buildJsonObject {
            put("ssid", ssid)
            put("token", group)
            if (password.isNotEmpty()) put("passwd", password)   // omitted for an open network
        }.toString().toByteArray(Charsets.UTF_8)
    }

    class DevicePayload(val code: Int, val json: JsonObject?)

    /** Device-to-phone payload: a 4-byte little-endian return code, then optional JSON. */
    fun decodeDevicePayload(plaintext: ByteArray): DevicePayload {
        if (plaintext.size < 4) throw FrameException("device payload shorter than its return code")
        val code = ByteBuffer.wrap(plaintext, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
        var end = plaintext.size
        while (end > 4 && plaintext[end - 1] == 0.toByte()) end--
        val obj = if (end > 4) json.parseToJsonElement(String(plaintext, 4, end - 4, Charsets.UTF_8)).jsonObject else null
        return DevicePayload(code, obj)
    }

    /** One-line preview of a device payload with identifiers hidden. */
    fun redact(obj: JsonObject): String {
        val hidden = setOf("uuid", "gwId", "token", "localKey", "ssid", "passwd", "ip")
        return JsonObject(obj.mapValues { (k, v) -> if (k in hidden) JsonPrimitive("...") else v }).toString().take(240)
    }
}
