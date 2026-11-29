package com.smartlife.relay.data.tuyaapp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** The signed-in state of one account: what Tuya's gateway needs on every later call. */
data class TuyaSession(val sid: String, val ecode: String?, val uid: String?, val email: String, val endpoint: String)

/** Blocking form POST, so tests can script the gateway. Callers run it off the main thread. */
fun interface TuyaAppHttp {
    fun post(url: String, form: String): String
}

object UrlConnectionHttp : TuyaAppHttp {
    override fun post(url: String, form: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 15_000; c.readTimeout = 30_000
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            c.outputStream.use { it.write(form.toByteArray()) }
            val stream = if (c.responseCode in 200..299) c.inputStream else (c.errorStream ?: c.inputStream)
            return stream.use { it.readBytes().decodeToString() }
        } finally { c.disconnect() }
    }
}

/** Talks to the gateway the way the Tuya App SDK does, using this app's own keys. No SDK binaries are involved. */
class TuyaAppClient(
    val identity: TuyaAppIdentity,
    val info: TuyaClientInfo,
    private val http: TuyaAppHttp = UrlConnectionHttp,
    /** Gateway before sign-in. After sign-in each session carries its own. */
    val defaultEndpoint: String = "https://a1.tuyaeu.com/api.json",
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** Returns the `result` of a successful call; throws [TuyaAppException] with Tuya's error code otherwise. */
    suspend fun call(
        api: String, version: String, post: JsonElement? = null, session: TuyaSession? = null, extra: Map<String, String> = emptyMap(),
    ): JsonElement = withContext(Dispatchers.IO) {
        val request = TuyaAppProtocol.prepare(identity, info, api, version, post?.toString(), session?.sid, session?.ecode, extra)
        val form = request.form.joinToString("&") { (k, v) -> enc(k) + "=" + enc(v) }
        val body = http.post(session?.endpoint ?: defaultEndpoint, form)
        val top = runCatching { json.parseToJsonElement(body).jsonObject }.getOrElse { throw TuyaAppException(null, "$api: unreadable answer") }
        val decoded = TuyaAppProtocol.decodeResponse(request, body) { (top[it] as? JsonPrimitive)?.contentOrNull }
        val answer = decoded.decrypted?.let { json.parseToJsonElement(it).jsonObject } ?: top
        if (decoded.decrypted == null && (answer["success"] as? JsonPrimitive)?.booleanOrNull == true)
            throw TuyaAppException(null, "$api: refusing an unsigned success")
        if ((answer["success"] as? JsonPrimitive)?.booleanOrNull != true)
            throw TuyaAppException(str(answer, "errorCode") ?: str(answer, "code"), "$api: ${str(answer, "errorMsg") ?: str(answer, "msg") ?: "request rejected"}")
        answer["result"] ?: JsonNull
    }

    private fun str(o: JsonObject, k: String) = (o[k] as? JsonPrimitive)?.contentOrNull
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}
