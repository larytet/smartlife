package com.smartlife.relay.data.tuyaapp

import com.smartlife.relay.data.tuya.CloudDevice
import com.smartlife.relay.data.tuya.CloudException
import com.smartlife.relay.data.tuya.CloudSchedule
import com.smartlife.relay.data.tuya.DataPoint
import com.smartlife.relay.data.tuya.PairingToken
import com.smartlife.relay.data.tuya.TuyaCloud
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
class TuyaAppCloud(private val client: TuyaAppClient, private val session: () -> TuyaSession?) : TuyaCloud {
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

    override suspend fun setSwitch(deviceId: String, on: Boolean): Boolean = unsupported()
    override suspend fun dataPoints(deviceId: String): List<DataPoint> = unsupported()
    override suspend fun schedules(deviceId: String): List<CloudSchedule> = unsupported()

    private fun unsupported(): Nothing = throw CloudException(null, "Not available through the app account")

    private suspend fun <T> wrap(what: String, block: suspend () -> T): T =
        try { block() } catch (e: TuyaAppException) { throw CloudException(null, "Could not $what: ${e.message}") }

    private fun timeZoneOffset(): String {
        val minutes = TimeZone.getDefault().rawOffset / 60_000 + if (TimeZone.getDefault().inDaylightTime(java.util.Date())) TimeZone.getDefault().dstSavings / 60_000 else 0
        return "%s%02d:%02d".format(if (minutes < 0) "-" else "+", Math.abs(minutes) / 60, Math.abs(minutes) % 60)
    }

    private fun kotlinx.serialization.json.JsonElement?.number(): Long? = (this as? JsonPrimitive)?.longOrNull
}
