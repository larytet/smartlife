package com.smartlife.relay.data.tuya

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.TimeZone
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Region + token + secret returned by the cloud; the device's token field holds them concatenated (14 characters). */
data class PairingToken(val region: String, val token: String, val secret: String) {
    fun group(): String = region + token + secret
}

data class CloudDevice(
    val id: String,
    val uuid: String,
    val name: String,
    val category: String,
    val online: Boolean,
    val productId: String?,
    val uid: String?,
    /** Current state of the main switch data point, when the device reports one. */
    val switchOn: Boolean?,
    /** Key for the local-network protocol. Secret: only used to build a share code, never logged or displayed. */
    val localKey: String? = null,
    /** When the device last registered (epoch seconds). It changes whenever a device is set up again. */
    val activeTime: Long? = null,
)

/** A schedule held in the cloud (for example one set in the Smart Life app). [loops] is 7 digits starting on Sunday. */
data class CloudSchedule(val id: String, val time: String, val loops: String, val turnOn: Boolean?, val enabled: Boolean, val date: String)

open class CloudException(val code: Int?, message: String) : Exception(message)

/** The cloud could not be reached (no network, DNS, timeout). Unlike a refusal by the server, trying again can help. */
class CloudUnreachable(message: String) : CloudException(null, message)

/** What the app needs from Tuya's cloud: pairing tokens, the account's devices, and switching. */
interface TuyaCloud {
    suspend fun pairingToken(): PairingToken
    suspend fun devices(): List<CloudDevice>
    suspend fun setSwitch(deviceId: String, on: Boolean): Boolean

    /** What the device last reported, with units and scales from its specification. */
    suspend fun dataPoints(deviceId: String): List<DataPoint>

    /** The device's schedules as the cloud holds them, whichever app created them. */
    suspend fun schedules(deviceId: String): List<CloudSchedule>
}

data class CloudConfig(val accessId: String, val accessSecret: String, val region: String = "eu") {
    val isConfigured: Boolean get() = accessId.isNotBlank() && accessSecret.isNotBlank()
    val baseUrl: String
        get() = when (region.lowercase()) {
            "us" -> "https://openapi.tuyaus.com"
            "cn" -> "https://openapi.tuyacn.com"
            "in" -> "https://openapi.tuyain.com"
            else -> "https://openapi.tuyaeu.com"
        }
}

data class HttpResult(val status: Int, val body: String)

/** Blocking HTTP, so tests can script the cloud's answers. Callers run it off the main thread. */
interface HttpTransport {
    fun execute(method: String, url: String, headers: Map<String, String>, body: String?): HttpResult
}

class UrlConnectionTransport : HttpTransport {
    override fun execute(method: String, url: String, headers: Map<String, String>, body: String?): HttpResult {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 10_000
            c.readTimeout = 15_000
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            if (body != null) {
                c.doOutput = true
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val stream = if (c.responseCode in 200..299) c.inputStream else c.errorStream
            return HttpResult(c.responseCode, stream?.bufferedReader()?.use { it.readText() }.orEmpty())
        } finally {
            c.disconnect()
        }
    }
}

/**
 * Tuya OpenAPI client for a cloud project (HMAC-SHA256 signed requests, project-level token). Needs the project's
 * Access ID/Secret, so it is only compiled into the private "real" flavor.
 */
class TuyaCloudClient(
    private val config: CloudConfig,
    private val http: HttpTransport = UrlConnectionTransport(),
    private val clock: () -> Long = System::currentTimeMillis,
    /** After a command, how often and how many times to look for the device's own report of the new state. */
    private val confirmDelayMs: Long = 400,
    private val confirmPolls: Int = 6,
) : TuyaCloud {
    private val json = Json { ignoreUnknownKeys = true }
    private val tokenLock = Mutex()
    private var token = ""
    private var tokenExpiresAt = 0L

    companion object {
        fun sha256Hex(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

        /** Tuya signs query parameters in alphabetical order, so the path is sent with them sorted. */
        fun canonicalPath(path: String): String {
            val i = path.indexOf('?')
            if (i < 0) return path
            return path.substring(0, i) + "?" + path.substring(i + 1).split("&").sorted().joinToString("&")
        }

        /** sign = HMAC-SHA256(secret, clientId + accessToken + t + method \n sha256(body) \n \n path) as upper-case hex. */
        fun sign(clientId: String, secret: String, accessToken: String, t: Long, method: String, path: String, body: String): String {
            val stringToSign = "$method\n${sha256Hex(body)}\n\n$path"
            val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA256")) }
            return mac.doFinal((clientId + accessToken + t + stringToSign).toByteArray()).joinToString("") { "%02X".format(it) }
        }
    }

    private suspend fun call(method: String, rawPath: String, body: JsonObject? = null, withToken: Boolean = true): JsonObject =
        withContext(Dispatchers.IO) {
            val path = canonicalPath(rawPath)
            val accessToken = if (withToken) projectToken() else ""
            val t = clock()
            val bodyText = body?.toString().orEmpty()
            val headers = mutableMapOf(
                "client_id" to config.accessId,
                "sign" to sign(config.accessId, config.accessSecret, accessToken, t, method, path, bodyText),
                "t" to t.toString(),
                "sign_method" to "HMAC-SHA256",
                "access_token" to accessToken,
                "lang" to "en",
            )
            if (body != null) headers["Content-Type"] = "application/json"
            val res = try {
                http.execute(method, config.baseUrl + path, headers, bodyText.ifEmpty { null })
            } catch (e: java.io.IOException) {
                throw CloudException(null, "Could not reach the Tuya cloud (${e.message ?: e.javaClass.simpleName})")
            }
            val obj = try {
                json.parseToJsonElement(res.body).jsonObject
            } catch (e: Exception) {
                throw CloudException(res.status, "Unexpected answer from the Tuya cloud (HTTP ${res.status})")
            }
            if (obj["success"]?.jsonPrimitive?.booleanOrNull != true) {
                throw CloudException(obj["code"]?.jsonPrimitive?.intOrNull, obj["msg"]?.jsonPrimitive?.contentOrNull ?: "Request failed")
            }
            obj
        }

    private suspend fun projectToken(): String = tokenLock.withLock {
        if (token.isNotEmpty() && clock() < tokenExpiresAt) return token
        val result = call("GET", "/v1.0/token?grant_type=1", withToken = false)["result"]!!.jsonObject
        token = result["access_token"]!!.jsonPrimitive.content
        val ttlSeconds = result["expire_time"]?.jsonPrimitive?.longOrNull ?: 7200
        tokenExpiresAt = clock() + ttlSeconds * 1000 - 60_000
        token
    }

    override suspend fun devices(): List<CloudDevice> {
        val list = call("GET", "/v1.0/iot-01/associated-users/devices?size=50")["result"]?.jsonObject?.get("devices")?.jsonArray
            ?: return emptyList()
        return list.map { e ->
            val d = e.jsonObject
            CloudDevice(
                id = d.str("id").orEmpty(),
                uuid = d.str("uuid").orEmpty(),
                name = d.str("name").orEmpty().trim(),
                category = d.str("category").orEmpty(),
                online = d["online"]?.jsonPrimitive?.booleanOrNull ?: false,
                productId = d.str("product_id"),
                uid = d.str("uid"),
                switchOn = (d["status"] as? JsonArray)?.let(::switchFrom)?.second,
                localKey = d.str("local_key"),
                activeTime = d["active_time"]?.jsonPrimitive?.longOrNull,
            )
        }
    }

    override suspend fun pairingToken(): PairingToken {
        val uid = devices().firstNotNullOfOrNull { it.uid?.takeIf(String::isNotBlank) }
            ?: throw CloudException(null, "No Smart Life account is linked to the project (Devices > Link App Account)")
        val body = buildJsonObject {
            put("uid", uid)
            put("timeZoneId", TimeZone.getDefault().id)
            put("paring_type", "EZ")           // Tuya's own spelling of the endpoint and field
        }
        val r = call("POST", "/v1.0/device/paring/token", body)["result"]!!.jsonObject
        return PairingToken(r.str("region").orEmpty(), r.str("token").orEmpty(), r.str("secret").orEmpty())
    }

    override suspend fun setSwitch(deviceId: String, on: Boolean): Boolean {
        val status = call("GET", "/v1.0/devices/$deviceId/status")["result"]?.jsonArray
        val code = status?.let(::switchFrom)?.first ?: "switch"
        val body = buildJsonObject {
            put("commands", buildJsonArray { add(buildJsonObject { put("code", code); put("value", on) }) })
        }
        call("POST", "/v1.0/devices/$deviceId/commands", body)
        // The cloud accepting a command is not the relay switching. Wait for the device to report the new state and
        // fail honestly if it does not, instead of showing a state nobody has confirmed.
        repeat(confirmPolls) {
            delay(confirmDelayMs)
            val now = call("GET", "/v1.0/devices/$deviceId/status")["result"]?.jsonArray?.let(::switchFrom)?.second
            if (now == on) return on
        }
        throw CloudException(null, "The device did not confirm the change. It may be offline or busy")
    }

    override suspend fun dataPoints(deviceId: String): List<DataPoint> {
        val status = call("GET", "/v1.0/devices/$deviceId/status")["result"]?.jsonArray ?: return emptyList()
        // The specification is optional detail: without it values are shown unscaled rather than failing.
        val spec = try {
            call("GET", "/v1.0/devices/$deviceId/specifications")["result"]?.jsonObject
        } catch (e: CloudException) {
            null
        }
        val byCode = mutableMapOf<String, JsonObject>()
        for (kind in listOf("functions", "status")) {
            (spec?.get(kind) as? JsonArray)?.forEach { e -> e.jsonObject.str("code")?.let { byCode.putIfAbsent(it, e.jsonObject) } }
        }
        return status.map { e ->
            val d = e.jsonObject
            val code = d.str("code").orEmpty()
            val def = byCode[code]
            val values = def?.str("values")?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }
            DataPoint(
                code = code,
                type = def?.str("type") ?: if (d["value"]?.jsonPrimitive?.booleanOrNull != null) "Boolean" else "String",
                value = d["value"] ?: kotlinx.serialization.json.JsonNull,
                unit = values?.str("unit"),
                scale = values?.get("scale")?.jsonPrimitive?.intOrNull ?: 0,
                labels = (values?.get("label") as? JsonArray)?.map { it.jsonPrimitive.content } ?: emptyList(),
            )
        }
    }

    override suspend fun schedules(deviceId: String): List<CloudSchedule> {
        val list = call("GET", "/v2.0/cloud/timer/device/$deviceId")["result"] as? JsonArray ?: return emptyList()
        return list.mapNotNull { e ->
            val t = e.jsonObject
            val fn = (t["functions"] as? JsonArray)?.firstOrNull()?.jsonObject
            CloudSchedule(
                id = t.str("timer_id") ?: return@mapNotNull null,
                time = t.str("time") ?: return@mapNotNull null,
                loops = t.str("loops") ?: "0000000",
                turnOn = fn?.get("value")?.jsonPrimitive?.booleanOrNull,
                enabled = t["enable"]?.jsonPrimitive?.booleanOrNull ?: true,
                date = t.str("date") ?: "00000000",
            )
        }
    }

    private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

    /** The switch data point: relays call it `switch`, `switch_1` or `switch_led`. Returns (code, value). */
    private fun switchFrom(status: JsonArray): Pair<String, Boolean?>? =
        status.map { it.jsonObject }
            .firstOrNull { it.str("code") in setOf("switch", "switch_1", "switch_led") }
            ?.let { it.str("code")!! to it["value"]?.jsonPrimitive?.booleanOrNull }
}
