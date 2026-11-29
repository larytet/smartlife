package com.smartlife.relay.data.tuyaapp

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** What identifies this app to Tuya: the app's key and secret, the generated bitmap key, and the signing identity. */
class TuyaAppIdentity(
    val appKey: String,
    appSecret: String,
    bitmapKey: String,
    val packageName: String,
    /** SHA-256 of the signing certificate as `AA:BB:..` (uppercase, colon-separated), the form the SDK hashes. */
    certSha256: String,
) {
    private val identity = "${packageName}_$certSha256"
    internal val signingKey: ByteArray = "${identity}_${bitmapKey}_$appSecret".toByteArray()

    /** Channel key sent with every request: eight hex digits of HMAC-SHA256(appKey, identity). */
    val chKey: String = hmacHex(appKey.toByteArray(), identity.toByteArray()).substring(8, 16)
}

/** Static request fields that describe the device and the SDK build. They are part of what the server checks. */
data class TuyaClientInfo(
    val appVersion: String,
    val sdkVersion: String = "7.11.0",
    val osVersion: String = "12",
    val model: String = "LM-G850",
    val brand: String = "lge",
    val sdkInt: String = "31",
    val language: String = "en_GB",
    val timeZoneId: String = "UTC",
    /** Install-wide id, 44 hex digits like the SDK's. */
    val deviceId: String,
)

/** A signed and encrypted form ready to POST, and the key that decrypts the answer. */
class PreparedRequest(val form: List<Pair<String, String>>, internal val key: ByteArray)

object TuyaAppProtocol {
    private val signedFields = setOf("a", "v", "lat", "lon", "lang", "deviceId", "appVersion", "ttid", "isH5", "h5Token", "os",
        "clientId", "postData", "time", "requestId", "et", "n4h5", "sid", "chKey", "sp")
    private val random = SecureRandom()

    /** The SDK rewrites a leading "thing" in an API name to "smartlife". */
    fun apiName(name: String) = if (name.startsWith("thing")) "smartlife" + name.removePrefix("thing") else name

    /** Key for AES-128-GCM: the first 16 hex digits of HMAC-SHA256(requestId, signingKey[_ecode]), as ASCII. */
    internal fun requestKey(id: TuyaAppIdentity, requestId: String, ecode: String?): ByteArray {
        val material = id.signingKey + (if (ecode.isNullOrEmpty()) ByteArray(0) else "_$ecode".toByteArray())
        return hmacHex(requestId.toByteArray(), material).substring(0, 16).toByteArray()
    }

    /** MD5 of the encrypted body with its four 8-digit blocks taken in the order 2, 1, 4, 3. */
    internal fun postDataDigest(postData: String): String {
        val d = MessageDigest.getInstance("MD5").digest(postData.toByteArray()).hex()
        return d.substring(8, 16) + d.substring(0, 8) + d.substring(24) + d.substring(16, 24)
    }

    internal fun canonical(params: Map<String, String>): ByteArray =
        params.keys.filter { it in signedFields && params.getValue(it).isNotEmpty() }.sorted().joinToString("||") { k ->
            k + "=" + if (k == "postData") postDataDigest(params.getValue(k)) else params.getValue(k)
        }.toByteArray()

    /**
     * Builds the request for one API call. [sid]/[ecode] come from a signed-in session. [requestId], [nonce] and [nowSeconds] are
     * only given by tests that compare against the Python client.
     */
    fun prepare(
        id: TuyaAppIdentity, info: TuyaClientInfo, api: String, version: String, postJson: String?,
        sid: String? = null, ecode: String? = null, extra: Map<String, String> = emptyMap(),
        requestId: String = UUID.randomUUID().toString(), nonce: ByteArray = ByteArray(12).also(random::nextBytes),
        nowSeconds: Long = System.currentTimeMillis() / 1000,
    ): PreparedRequest {
        val key = requestKey(id, requestId, ecode)
        val params = linkedMapOf(
            "a" to apiName(api), "v" to version, "clientId" to id.appKey, "os" to "Android", "appVersion" to info.appVersion,
            "sdkVersion" to info.sdkVersion, "deviceCoreVersion" to info.sdkVersion, "osSystem" to info.osVersion,
            "platform" to info.model, "lang" to info.language, "deviceId" to info.deviceId, "requestId" to requestId,
            "time" to nowSeconds.toString(), "et" to "3", "chKey" to id.chKey, "channel" to "sdk", "timeZoneId" to info.timeZoneId,
            "ttid" to "android", "cp" to "gzip", "nd" to "1",
            "bizData" to """{"brand":"${info.brand}","customDomainSupport":"1","nd":"1","sdkInt":"${info.sdkInt}"}""",
        )
        if (!sid.isNullOrEmpty()) params["sid"] = sid
        params.putAll(extra)
        if (postJson != null) params["postData"] = encrypt(key, nonce, postJson.toByteArray())
        params["sign"] = hmacHex(id.signingKey, canonical(params))
        return PreparedRequest(params.entries.map { it.key to it.value }, key)
    }

    internal fun encrypt(key: ByteArray, nonce: ByteArray, clear: ByteArray): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce)) }
        return Base64.getEncoder().encodeToString(nonce + c.doFinal(clear))
    }

    /**
     * Checks and decrypts an answer. Returns the decrypted JSON text, or [plain] when the server answered without a signature
     * (errors come that way; a success without a signature is refused).
     */
    fun decodeResponse(request: PreparedRequest, body: String, field: (String) -> String?): DecodedResponse {
        val result = field("result"); val sign = field("sign"); val t = field("t")
        if (result == null || sign == null || t == null) return DecodedResponse(null, body)
        val expected = MessageDigest.getInstance("MD5").digest("result=$result||t=$t||${String(request.key)}".toByteArray()).hex()
        if (!MessageDigest.isEqual(expected.toByteArray(), sign.lowercase().toByteArray())) throw TuyaAppException(null, "Response signature check failed")
        val raw = Base64.getDecoder().decode(result)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(request.key, "AES"), GCMParameterSpec(128, raw, 0, 12)) }
        var clear = c.doFinal(raw, 12, raw.size - 12)
        if (clear.size > 2 && clear[0] == 0x1f.toByte() && clear[1] == 0x8b.toByte()) clear = GZIPInputStream(clear.inputStream()).readBytes()
        return DecodedResponse(String(clear), null)
    }

    class DecodedResponse(val decrypted: String?, val plain: String?)
}

class TuyaAppException(val code: String?, message: String) : Exception(listOfNotNull(message, code?.let { "($it)" }).joinToString(" "))

internal fun hmacHex(key: ByteArray, msg: ByteArray): String =
    Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(msg).hex()

internal fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

internal fun String.unhex(): ByteArray =
    if (length % 2 != 0 || !all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) ByteArray(0)
    else ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }
