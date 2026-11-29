package com.smartlife.relay.data.tuyaapp

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64

class TuyaAppProtocolTest {
    // Dummy keys. The expected values below were produced by tools/tuya_sdk/tuya_sdk_account.py, which was checked against the
    // SDK's own debug log, with the same dummy keys, request id, nonce and time.
    private val identity = TuyaAppIdentity(
        "appkey1234567890abcd", "appsecret", "bitmapkey0123456789012345678901", "com.example.app",
        "AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99",
    )
    private val info = TuyaClientInfo("1.2.3", "7.11.0", "12", "LM-G850", "lge", "31", "en_GB", "Asia/Jerusalem", "ab".repeat(22))
    private val requestId = "11111111-2222-3333-4444-555555555555"

    @Test fun `request matches the Python client byte for byte`() {
        val r = TuyaAppProtocol.prepare(identity, info, "thing.m.user.email.auth.code", "1.0",
            buildJsonObject { put("countryCode", "972"); put("email", "a@b.c") }.toString(),
            requestId = requestId, nonce = ByteArray(12) { it.toByte() }, nowSeconds = 1795983672)
        val f = r.form.toMap()
        assertEquals("smartlife.m.user.email.auth.code", f["a"])
        assertEquals("be6721be", f["chKey"])
        assertEquals("AAECAwQFBgcICQoL4ErrOuiYNq4B+4g+64DTcvDu+apdtipMWUCJjPazPUKgrrzQrSpRVXPxfMX4ywkhjieXY6Q=", f["postData"])
        assertEquals("3e16d8684c7e4c299cdfba14476e69d18fe0fe965825f95c0e30339917df8010", f["sign"])
        assertEquals("ab72372ca151e4e1", String(r.key))
    }

    @Test fun `request carries the same field set as the SDK`() {
        val f = TuyaAppProtocol.prepare(identity, info, "m.life.home.space.list", "1.0", null, sid = "SID").form.toMap()
        val sdkFields = setOf("appVersion", "channel", "deviceId", "platform", "sid", "requestId", "chKey", "lang", "a", "clientId", "osSystem",
            "os", "timeZoneId", "ttid", "cp", "et", "v", "nd", "deviceCoreVersion", "sdkVersion", "bizData")
        assertEquals(sdkFields, f.keys - setOf("time", "sign"))
        assertEquals("""{"brand":"lge","customDomainSupport":"1","nd":"1","sdkInt":"31"}""", f["bizData"])
        assertEquals("m.life.home.space.list", f["a"])   // only names starting with "thing" are rewritten
    }

    @Test fun `ecode changes the request key`() {
        val a = TuyaAppProtocol.prepare(identity, info, "x", "1.0", "{}", requestId = requestId)
        val b = TuyaAppProtocol.prepare(identity, info, "x", "1.0", "{}", ecode = "EC", requestId = requestId)
        assertTrue(!a.key.contentEquals(b.key))
    }

    private fun answer(request: PreparedRequest, json: String, t: String = "1795983672388", tamper: Boolean = false): String {
        val sealed = TuyaAppProtocol.encrypt(request.key, ByteArray(12) { 7 }, json.toByteArray())
        val sign = MessageDigest.getInstance("MD5").digest("result=$sealed||t=$t||${String(request.key)}".toByteArray()).hex()
        return """{"result":"$sealed","t":"$t","sign":"${if (tamper) "0".repeat(32) else sign}"}"""
    }

    private class Gateway(val reply: (PreparedRequest?) -> String) : TuyaAppHttp {
        var last: Map<String, String> = emptyMap()
        var lastRequest: PreparedRequest? = null
        override fun post(url: String, form: String): String {
            last = form.split("&").associate { it.substringBefore('=') to java.net.URLDecoder.decode(it.substringAfter('='), "UTF-8") }
            return reply(lastRequest)
        }
    }

    /** A gateway that answers whatever it is asked, sealing the reply with the key it derives from the request itself. */
    private fun client(json: String, tamper: Boolean = false): Pair<TuyaAppClient, Gateway> {
        lateinit var gw: Gateway
        gw = Gateway {
            val id = gw.last.getValue("requestId")
            val key = TuyaAppProtocol.requestKey(identity, id, null)
            answer(PreparedRequest(emptyList(), key), json, tamper = tamper)
        }
        return TuyaAppClient(identity, info, gw) to gw
    }

    @Test fun `a signed answer is decrypted and its result returned`() = runBlocking {
        val (c, _) = client("""{"result":{"token":"abc"},"success":true,"status":"ok"}""")
        assertEquals("abc", c.call("x", "1.0").jsonObject.getValue("token").toString().trim('"'))
    }

    @Test fun `an answer with a bad signature is refused`() = runBlocking {
        val (c, _) = client("""{"result":true,"success":true}""", tamper = true)
        try { c.call("x", "1.0"); fail("expected a signature failure") } catch (e: TuyaAppException) { assertTrue(e.message!!.contains("signature")) }
    }

    @Test fun `an unsigned success is refused and an unsigned error reports Tuya's code`() = runBlocking {
        val ok = TuyaAppClient(identity, info, TuyaAppHttp { _, _ -> """{"success":true,"result":true}""" })
        try { ok.call("x", "1.0"); fail("expected a refusal") } catch (e: TuyaAppException) { assertTrue(e.message!!.contains("unsigned")) }
        val bad = TuyaAppClient(identity, info, TuyaAppHttp { _, _ -> """{"success":false,"errorCode":"ILLEGAL_CLIENT_ID","errorMsg":"Invalid client;No access"}""" })
        try { bad.call("x", "1.0"); fail("expected an error") } catch (e: TuyaAppException) {
            assertEquals("ILLEGAL_CLIENT_ID", e.code); assertTrue(e.message!!.contains("Invalid client"))
        }
    }

    @Test fun `identity key matches the SDK's chKey rule`() {
        assertNotNull(identity.chKey); assertEquals(8, identity.chKey.length)
    }
}
