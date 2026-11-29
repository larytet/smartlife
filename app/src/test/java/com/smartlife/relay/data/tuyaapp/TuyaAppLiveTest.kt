package com.smartlife.relay.data.tuyaapp

import com.smartlife.relay.BuildConfig
import com.smartlife.relay.data.tuya.CloudDevice
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Talks to Tuya's real gateway with this build's keys. Off unless TUYA_LIVE=1 and TUYA_CERT_SHA256 (the release certificate,
 * `AA:BB:..`) are set. With TUYA_EMAIL and TUYA_PASSWORD it also signs in and reads the homes, a pairing token and the devices.
 * It prints counts and lengths only, never keys or tokens.
 */
class TuyaAppLiveTest {
    private val live = System.getenv("TUYA_LIVE") == "1"
    private fun client(): TuyaAppClient {
        val identity = TuyaAppIdentity(BuildConfig.TUYA_APP_KEY, BuildConfig.TUYA_APP_SECRET, BuildConfig.TUYA_BITMAP_KEY, "com.smartlife.relay",
            System.getenv("TUYA_CERT_SHA256") ?: error("TUYA_CERT_SHA256 not set"))
        return TuyaAppClient(identity, TuyaClientInfo(BuildConfig.VERSION_NAME, language = "en_GB", timeZoneId = "Asia/Jerusalem", deviceId = "cd".repeat(22)))
    }

    @Test fun `gateway accepts an unauthenticated call`() = runBlocking {
        assumeTrue(live)
        val regions = client().call("thing.m.user.region.list", "3.0", buildJsonObject { put("countryCode", "972") }).jsonObject
        println("live: region.list ok, default server ${regions["defaultServer"]}")
        assertTrue(regions.containsKey("servers"))
    }

    @Test fun `sign in, then homes, token and devices`() = runBlocking {
        val email = System.getenv("TUYA_EMAIL"); val password = System.getenv("TUYA_PASSWORD")
        assumeTrue(live && email != null && password != null)
        val c = client()
        val session = TuyaAppAccount(c, "972").login(email!!, password!!)
        println("live: login ok, gateway ${session.endpoint}, ecode ${if (session.ecode != null) "present" else "absent"}")
        var current: TuyaSession? = session
        val cloud = TuyaAppCloud(c) { current }
        println("live: home ${cloud.homeId()}")
        val token = cloud.pairingToken()
        println("live: pairing token region=${token.region} token=${token.token.length} chars secret=${token.secret.length} chars")
        val devices: List<CloudDevice> = cloud.devices()
        println("live: ${devices.size} devices: " + devices.joinToString { "${it.id.takeLast(4)} key=${if (it.localKey.isNullOrBlank()) "no" else "yes"} online=${it.online}" })
        TuyaAppAccount(c, "972").logout(session); current = null
    }
}
