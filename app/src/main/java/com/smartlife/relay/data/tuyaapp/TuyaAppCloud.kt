package com.smartlife.relay.data.tuyaapp

import com.smartlife.relay.data.tuya.CloudDevice
import com.smartlife.relay.data.tuya.CloudException
import com.smartlife.relay.data.tuya.CloudSchedule
import com.smartlife.relay.data.tuya.CloudUnreachable
import com.smartlife.relay.data.tuya.DataPoint
import com.smartlife.relay.data.tuya.PairingToken
import com.smartlife.relay.data.tuya.TuyaCloud
import com.smartlife.relay.data.tuyaapp.ble.BleCloud
import com.smartlife.relay.data.tuyaapp.ble.BleKeys
import com.smartlife.relay.data.tuyaapp.ble.pollForDevice
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.TimeZone

/**
 * The part of [TuyaCloud] that pairing needs, answered by Tuya's app gateway for the signed-in account, with no SDK binaries.
 * [session] says who is signed in. Control and schedules are not offered, as with the SDK-backed class.
 */
class TuyaAppCloud(private val client: TuyaAppClient, private val session: () -> TuyaSession?) : TuyaCloud, BleCloud {
    private var homeId: Long? = null

    private fun signedIn() = session() ?: throw CloudException(null, "Not signed in")

    suspend fun homeId(): Long = homeId ?: findOrCreateHome().also { homeId = it }

    fun forgetHome() { homeId = null }

    private suspend fun findOrCreateHome(): Long {
        val s = signedIn()
        val homes = wrap("list homes") { client.call("m.life.home.space.list", "1.0", null, s) }
        (homes as? JsonArray)?.firstNotNullOfOrNull { (it as? JsonObject)?.get("gid").number() }?.let { return it }
        // A new account has no home yet and pairing needs one.
        val created = wrap("create a home") {
            client.call("m.life.home.space.add", "1.0", buildJsonObject {
                put("name", "Home"); put("lon", 0.0); put("lat", 0.0); put("geoName", "")
                put("rooms", buildJsonArray {})
            }, s)
        }
        return created.number() ?: (created as? JsonObject)?.let { it["gid"].number() ?: it["homeId"].number() }
            ?: throw CloudException(null, "Could not create a home")
    }

    override suspend fun pairingToken(): PairingToken {
        val s = signedIn(); val gid = homeId()
        val r = wrap("get a pairing token") {
            client.call("s.m.gw.token.create", "1.0", buildJsonObject { put("timeZone", timeZoneOffset()) }, s, mapOf("gid" to gid.toString()))
        } as? JsonObject ?: throw CloudException(null, "No pairing token")
        val token = r["token"].text(); val secret = r["secret"].text()
        if (token.length != 8 || secret.isEmpty()) throw CloudException(null, "The gateway returned an unusable pairing token")
        // The region is the two-letter prefix of the gateway host, for example "weaz" -> "WE".
        val host = s.endpoint.substringAfter("//").substringBefore('.')
        val region = host.substringAfter('-', "").take(2).uppercase().ifEmpty { "EU" }
        return PairingToken(region, token, secret)
    }

    override suspend fun devices(): List<CloudDevice> {
        val s = signedIn(); val gid = homeId()
        val list = wrap("list devices") {
            client.call("m.life.my.group.device.list", "2.2", buildJsonObject { put("gid", gid) }, s, mapOf("gid" to gid.toString()))
        } as? JsonArray ?: return emptyList()
        return list.mapNotNull { (it as? JsonObject)?.let(::toDevice) }
    }

    internal fun toDevice(d: JsonObject): CloudDevice? {
        val id = (d["devId"] ?: d["id"]).text().ifBlank { return null }
        return CloudDevice(
            id = id, uuid = d["uuid"].text(), name = d["name"].text().trim(), category = d["category"].text(),
            online = ((d["isOnline"] ?: d["online"]) as? JsonPrimitive)?.booleanOrNull == true,
            productId = d["productId"].text().ifBlank { null }, uid = null, switchOn = null,
            localKey = d["localKey"].text().ifBlank { null }, activeTime = ((d["activeTime"] ?: d["time"]).number())?.takeIf { it > 0 },
        )
    }

    // --- Bluetooth setup (protocols/protocols.md section 2.2) ---------------------------------------------------------------

    override suspend fun wifiToken(): PairingToken = pairingToken()

    /** `encryptedAuthKey` is itself the AES key (key11) and `random` the IV of the first message; neither is decrypted here. */
    override suspend fun bleKeys(uuid: String): BleKeys {
        val r = wrap("get the device keys") {
            client.call("m.thing.device.auth.key.get", "3.0", buildJsonObject { put("mac", ""); put("uuid", uuid) }, signedIn())
        } as? JsonObject ?: throw CloudException(null, "No device keys")
        val key = r["encryptedAuthKey"].text().unhex(); val iv = r["random"].text().unhex()
        if (key.size != 16 || iv.size != 16) throw CloudException(null, "The cloud returned unusable device keys")
        return BleKeys(key, iv)
    }

    override suspend fun securityConfig(): JsonObject = wrap("get the server settings") {
        client.call("smartlife.m.device.security.config", "1.0", buildJsonObject { put("securityLevel", 0) }, signedIn())
    } as? JsonObject ?: throw CloudException(null, "No server settings")

    override suspend fun waitForDevice(token: String, timeoutMs: Long): CloudDevice? {
        val s = signedIn()
        return pollForDevice(timeoutMs) {
            val r = wrap("check for the new device") {
                client.call("smartlife.m.device.list.token", "5.0", buildJsonObject { put("token", token) }, s)
            } as? JsonObject
            ((r?.get("successDevices") as? JsonArray)?.firstOrNull() as? JsonObject)?.let { d -> toDevice(d) }
        }
    }

    override suspend fun setSwitch(deviceId: String, on: Boolean): Boolean = unsupported()
    override suspend fun dataPoints(deviceId: String): List<DataPoint> = unsupported()
    override suspend fun schedules(deviceId: String): List<CloudSchedule> = unsupported()

    private fun unsupported(): Nothing = throw CloudException(null, "Not available through the app account")

    private suspend fun <T> wrap(what: String, block: suspend () -> T): T =
        try { block() }
        catch (e: TuyaAppException) { throw CloudException(null, "Could not $what: ${e.message}") }
        catch (e: java.io.IOException) { throw CloudUnreachable("Could not $what: ${e.message ?: e.javaClass.simpleName}") }

    private fun timeZoneOffset(): String {
        val minutes = TimeZone.getDefault().rawOffset / 60_000 + if (TimeZone.getDefault().inDaylightTime(java.util.Date())) TimeZone.getDefault().dstSavings / 60_000 else 0
        return "%s%02d:%02d".format(if (minutes < 0) "-" else "+", Math.abs(minutes) / 60, Math.abs(minutes) % 60)
    }

    private fun kotlinx.serialization.json.JsonElement?.number(): Long? = (this as? JsonPrimitive)?.longOrNull
}
