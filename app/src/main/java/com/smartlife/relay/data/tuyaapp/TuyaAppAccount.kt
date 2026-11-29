package com.smartlife.relay.data.tuyaapp

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.spec.RSAPublicKeySpec
import javax.crypto.Cipher

/** E-mail accounts in this app's own user pool, over [TuyaAppClient]. Same calls, in the same order, as the SDK makes. */
class TuyaAppAccount(private val client: TuyaAppClient, private val countryCode: String) {
    suspend fun sendRegisterCode(email: String) {
        client.call("thing.m.user.email.auth.code", "1.0", buildJsonObject { put("countryCode", countryCode); put("email", email) })
    }

    suspend fun sendResetCode(email: String) {
        client.call("thing.m.user.email.code.send", "1.0", buildJsonObject { put("countryCode", countryCode); put("email", email) })
    }

    suspend fun resetPassword(email: String, code: String, newPassword: String) {
        client.call("thing.m.user.email.password.reset", "1.0", buildJsonObject {
            put("countryCode", countryCode); put("email", email); put("emailCode", code); put("newPasswd", md5Hex(newPassword))
        })
    }

    suspend fun register(email: String, code: String, password: String): TuyaSession =
        session(email, passwordCall("thing.m.user.email.register", "2.0", email, password, code), client.defaultEndpoint)

    suspend fun login(email: String, password: String): TuyaSession =
        session(email, passwordCall("thing.m.user.email.password.login", "3.0", email, password, null), client.defaultEndpoint)

    suspend fun logout(session: TuyaSession) {
        runCatching { client.call("thing.m.user.loginout", "1.0", buildJsonObject {}, session) }
    }

    private suspend fun passwordCall(api: String, version: String, email: String, password: String, code: String?): JsonElement {
        val token = client.call("thing.m.user.username.token.get", "2.0", buildJsonObject {
            put("countryCode", countryCode); put("username", email); put("isUid", false)
        }).jsonObject
        val modulus = BigInteger(token.getValue("publicKey").text()); val exponent = BigInteger(token.getValue("exponent").text())
        val publicKey = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(modulus, exponent))
        // The 32 ASCII digits of the MD5 hex are encrypted, not the 16 digest bytes; the result goes out as lowercase hex.
        val encrypted = Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.ENCRYPT_MODE, publicKey) }
            .doFinal(md5Hex(password).toByteArray()).hex()
        return client.call(api, version, buildJsonObject {
            put("countryCode", countryCode); put("email", email); put("passwd", encrypted)
            put("token", token.getValue("token").text()); put("ifencrypt", 1); put("options", """{"group": 1}""")
            if (code != null) put("authCode", code)
        })
    }

    /** The user record carries the session id, `ecode` and the regional gateway ("domain") to use from now on. */
    private fun session(email: String, user: JsonElement, fallbackEndpoint: String): TuyaSession {
        val o = user as? JsonObject ?: throw TuyaAppException(null, "The sign-in answer was not an object")
        val sid = o["sid"].text().takeIf { it.isNotBlank() } ?: throw TuyaAppException(null, "The sign-in answer had no session")
        val domain = (o["domain"] as? JsonObject)?.get("mobileApiUrl").text()
        val endpoint = if (domain.isBlank()) fallbackEndpoint else domain.trimEnd('/') + "/api.json"
        return TuyaSession(sid, o["ecode"].text().ifBlank { null }, o["uid"].text().ifBlank { null }, email, endpoint)
    }

    private fun md5Hex(s: String) = MessageDigest.getInstance("MD5").digest(s.toByteArray()).hex()
}

internal fun JsonElement?.text(): String = (this as? JsonPrimitive)?.contentOrNull.orEmpty()
