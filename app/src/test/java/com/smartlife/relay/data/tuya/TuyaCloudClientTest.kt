package com.smartlife.relay.data.tuya

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TuyaCloudClientTest {
    private class Call(val method: String, val url: String, val headers: Map<String, String>, val body: String?)

    private class Script(val answers: (Call) -> String) : HttpTransport {
        val calls = mutableListOf<Call>()
        override fun execute(method: String, url: String, headers: Map<String, String>, body: String?): HttpResult {
            val c = Call(method, url, headers, body).also(calls::add)
            return HttpResult(200, answers(c))
        }
    }

    private val config = CloudConfig("client123", "secretABC", "eu")
    private val tokenAnswer = """{"success":true,"result":{"access_token":"tok","expire_time":7200}}"""

    private fun client(script: Script) = TuyaCloudClient(config, script, clock = { 1_700_000_000_000 }, confirmDelayMs = 0, confirmPolls = 3)

    @Test fun `signing matches the value computed by the working Python client`() {
        // golden values computed independently with the formula the Python tool used against the real cloud
        assertEquals("961541C1410C180A74AACCE5A1D6BC0BCDE12A7627CDF23EB58260054F371D2A",
            TuyaCloudClient.sign("client123", "secretABC", "tok", 1_700_000_000_000, "POST", "/v1.0/x?a=b", """{"k":"v"}"""))
        assertEquals("557F810378ADE2B07FB34EA4F7A21D997C0D14FF192A56BB5CC41F7D933F43E2",
            TuyaCloudClient.sign("client123", "secretABC", "", 1_700_000_000_000, "GET", "/v1.0/token?grant_type=1", ""))
    }

    @Test fun `query parameters are sorted before signing`() {
        assertEquals("/v1.0/d/logs?end_time=2&size=100&start_time=1&type=7",
            TuyaCloudClient.canonicalPath("/v1.0/d/logs?type=7&start_time=1&end_time=2&size=100"))
        assertEquals("/v1.0/token", TuyaCloudClient.canonicalPath("/v1.0/token"))
    }

    @Test fun `the first request fetches a project token and sends the signature headers`() = runBlocking {
        val s = Script { c -> if (c.url.contains("/token")) tokenAnswer else """{"success":true,"result":{"devices":[]}}""" }
        client(s).devices()
        val tokenCall = s.calls[0]
        assertTrue(tokenCall.url.startsWith("https://openapi.tuyaeu.com/v1.0/token"))
        assertEquals("557F810378ADE2B07FB34EA4F7A21D997C0D14FF192A56BB5CC41F7D933F43E2", tokenCall.headers["sign"])
        assertEquals("client123", tokenCall.headers["client_id"]); assertEquals("HMAC-SHA256", tokenCall.headers["sign_method"])
        assertEquals("tok", s.calls[1].headers["access_token"])
    }

    @Test fun `the token is reused until it expires`() = runBlocking {
        val s = Script { c -> if (c.url.contains("/token")) tokenAnswer else """{"success":true,"result":{"devices":[]}}""" }
        val c = client(s)
        c.devices(); c.devices(); c.devices()
        assertEquals(1, s.calls.count { it.url.contains("/token") })
    }

    @Test fun `devices are parsed with their switch state`() = runBlocking {
        val s = Script { c ->
            if (c.url.contains("/token")) tokenAnswer else
                """{"success":true,"result":{"devices":[{"id":"d1","uuid":"u1","name":" Boiler ","category":"dlq","online":true,
                    "product_id":"p1","uid":"user1","status":[{"code":"switch","value":true},{"code":"cur_power","value":34}]}]}}"""
        }
        val d = client(s).devices().single()
        assertEquals(CloudDevice("d1", "u1", "Boiler", "dlq", true, "p1", "user1", true), d)
    }

    @Test fun `a pairing token request uses the linked account's uid`() = runBlocking {
        val s = Script { c ->
            when {
                c.url.contains("paring/token") -> """{"success":true,"result":{"region":"EU","token":"12345678","secret":"abcd","expire_time":600}}"""
                c.url.contains("/token") -> tokenAnswer
                else -> """{"success":true,"result":{"devices":[{"id":"d1","uuid":"u1","name":"x","category":"dlq","online":true,"uid":"user1"}]}}"""
            }
        }
        val t = client(s).pairingToken()
        assertEquals(PairingToken("EU", "12345678", "abcd"), t)
        assertEquals("EU12345678abcd", t.group())
        val body = Json.parseToJsonElement(s.calls.last().body!!).jsonObject
        assertEquals("user1", body["uid"]!!.jsonPrimitive.content)
        assertEquals("EZ", body["paring_type"]!!.jsonPrimitive.content)
        assertEquals("/v1.0/device/paring/token", s.calls.last().url.removePrefix("https://openapi.tuyaeu.com"))
    }

    @Test fun `pairing is refused clearly when no account is linked`() {
        val s = Script { c -> if (c.url.contains("/token")) tokenAnswer else """{"success":true,"result":{"devices":[]}}""" }
        val e = assertThrows(CloudException::class.java) { runBlocking { client(s).pairingToken() } }
        assertTrue(e.message!!.contains("Link App Account"))
    }

    @Test fun `switching uses the device's own switch code and waits for the device to report the new state`() = runBlocking {
        var commanded = false
        val s = Script { c ->
            when {
                c.url.contains("/token") -> tokenAnswer
                c.url.endsWith("/commands") -> { commanded = true; """{"success":true,"result":true}""" }
                // the device reports the old state until the command has been processed
                c.url.endsWith("/status") -> """{"success":true,"result":[{"code":"switch_1","value":$commanded}]}"""
                else -> """{"success":true,"result":true}"""
            }
        }
        assertEquals(true, client(s).setSwitch("d1", true))
        val cmd = s.calls.first { it.url.endsWith("/commands") }
        assertEquals("POST", cmd.method)
        assertEquals("""{"commands":[{"code":"switch_1","value":true}]}""", cmd.body)
        assertTrue("a status read follows the command", s.calls.indexOf(s.calls.last { it.url.endsWith("/status") }) > s.calls.indexOf(cmd))
    }

    @Test fun `a command the device never confirms is reported as failed, not as done`() {
        val s = Script { c ->
            when {
                c.url.contains("/token") -> tokenAnswer
                c.url.endsWith("/status") -> """{"success":true,"result":[{"code":"switch","value":false}]}"""   // never changes
                else -> """{"success":true,"result":true}"""
            }
        }
        val e = assertThrows(CloudException::class.java) { runBlocking { client(s).setSwitch("d1", true) } }
        assertTrue(e.message!!.contains("did not confirm"))
    }

    @Test fun `schedules are read from the cloud timer list`() = runBlocking {
        val s = Script { c ->
            if (c.url.contains("/token")) tokenAnswer else
                """{"success":true,"result":[
                    {"category":"scheduleCategory","date":"00000000","enable":true,"functions":[{"code":"switch_1","value":true}],"loops":"1111100","time":"05:50","timer_id":"932265341","timezone_id":"Asia/Jerusalem"},
                    {"category":"scheduleCategory","date":"00000000","enable":false,"functions":[{"code":"switch_1","value":false}],"loops":"1111100","time":"06:11","timer_id":"932679414"}]}"""
        }
        val list = client(s).schedules("d1")
        assertEquals(listOf(CloudSchedule("932265341", "05:50", "1111100", true, true, "00000000"),
            CloudSchedule("932679414", "06:11", "1111100", false, false, "00000000")), list)
        assertTrue(s.calls.last().url.endsWith("/v2.0/cloud/timer/device/d1"))
    }

    @Test fun `errors from the cloud carry its code and message`() {
        val s = Script { c -> if (c.url.contains("/token")) tokenAnswer else """{"success":false,"code":1106,"msg":"permission deny"}""" }
        val e = assertThrows(CloudException::class.java) { runBlocking { client(s).devices() } }
        assertEquals(1106, e.code); assertEquals("permission deny", e.message)
    }

    @Test fun `data points are merged with units and scales from the specification`() = runBlocking {
        val s = Script { c ->
            when {
                c.url.contains("/token") -> tokenAnswer
                c.url.endsWith("/status") -> """{"success":true,"result":[{"code":"cur_voltage","value":2374},{"code":"switch","value":false}]}"""
                else -> """{"success":true,"result":{"status":[{"code":"cur_voltage","type":"Integer","values":"{\"unit\":\"V\",\"scale\":1}"},
                    {"code":"switch","type":"Boolean","values":"{}"}]}}"""
            }
        }
        val pts = client(s).dataPoints("d1")
        val v = pts.first { it.code == "cur_voltage" }
        assertEquals("Integer", v.type); assertEquals("V", v.unit); assertEquals(1, v.scale)
        assertEquals("237.4 V", ReportFormatter.format(pts).first { it.code == "cur_voltage" }.value)
    }
}
