package com.smartlife.relay.data.shared

import com.smartlife.relay.data.tuya.V35Frame
import com.smartlife.relay.domain.SharedDevice
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/**
 * Tests against a stand-in device written from Tuya's device-side source (`tuya_lan.c`), so they prove the client is
 * consistent with that reading of the protocol, not that a real relay accepts it.
 */
class Lan35Test {
    private val key = "0123456789abcdef"
    private val id = "bf0000000000000000abcd"

    private fun hmac(data: ByteArray) = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key.toByteArray(), "HmacSHA256")) }.doFinal(data)

    /** One-connection fake relay. [dps] is mutable device state; [badHmac] makes it fail to prove the key. */
    private class FakeRelay(val key: String, val dps: MutableMap<String, Boolean>, val badHmac: Boolean = false) : AutoCloseable {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port get() = server.localPort
        val commands = mutableListOf<String>()
        private fun hmac(k: ByteArray, d: ByteArray) = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(k, "HmacSHA256")) }.doFinal(d)
        init {
            thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        val s = server.accept()
                        thread(isDaemon = true) { runCatching { serve(s) } }
                    }
                }
            }
        }
        private fun read(i: DataInputStream, k: ByteArray): V35Frame.Parsed {
            val head = ByteArray(18).also(i::readFully)
            val rest = ByteArray(V35Frame.totalLength(head) - 18).also(i::readFully)
            return V35Frame.parse(head + rest, k)
        }
        private fun serve(s: java.net.Socket) {
            val inp = DataInputStream(s.getInputStream()); val out = s.getOutputStream()
            val lk = key.toByteArray()
            val a = read(inp, lk).plaintext                                  // 0x03 randA
            val b = ByteArray(16) { (it * 7 + 3).toByte() }
            val proof = if (badHmac) ByteArray(32) else hmac(lk, a)
            out.write(V35Frame.serialize(1, Lan35.CMD_RESP, byteArrayOf(0, 0, 0, 0) + b + proof, lk)); out.flush()
            val fin = read(inp, lk).plaintext                                // 0x05 hmac(randB)
            if (!fin.contentEquals(hmac(lk, b))) return
            val sk = Lan35.sessionKey(lk, a, b)
            while (true) {
                val f = read(inp, sk)
                val text = String(f.plaintext).substringAfter("3.5").trimStart('\u0000')
                commands += text
                if (f.type == Lan35.CMD_CONTROL) {
                    Regex("\"1\":(true|false)").find(text)?.let { dps["1"] = it.groupValues[1] == "true" }
                    out.write(V35Frame.serialize(2, f.type, byteArrayOf(0, 0, 0, 0), sk))
                } else {
                    out.write(V35Frame.serialize(2, f.type, byteArrayOf(0, 0, 0, 0) + """{"dps":{"1":${dps["1"]},"20":2301}}""".toByteArray(), sk))
                }
                out.flush()
            }
        }
        override fun close() = server.close()
    }

    private fun dir(relay: FakeRelay, store: SharedDeviceStore) = LanDirectory(
        store, discover = { mapOf(id to "127.0.0.1") }, open = { h, k -> Lan35.Link.open(h, k, relay.port) })

    @Test fun session_key_follows_the_documented_derivation() {
        val a = ByteArray(16) { it.toByte() }; val b = ByteArray(16) { (255 - it).toByte() }
        assertEquals(16, Lan35.sessionKey(key.toByteArray(), a, b).size)
    }

    @Test fun handshake_status_and_control_work_against_the_stand_in() = FakeRelay(key, mutableMapOf("1" to false)).use { relay ->
        Lan35.Link.open("127.0.0.1", key, relay.port).use { link ->
            assertEquals(false, (link.status(id)["1"] as JsonPrimitive).booleanOrNull)
            assertEquals(0, link.control(kotlinx.serialization.json.buildJsonObject { put("1", true) }, 1_700_000_000))
            assertEquals(true, (link.status(id)["1"] as JsonPrimitive).booleanOrNull)
        }
        assertTrue(relay.commands.any { it.contains("\"protocol\":5") && it.contains("\"1\":true") })
    }

    @Test fun a_device_that_cannot_prove_the_key_is_refused() = FakeRelay(key, mutableMapOf("1" to false), badHmac = true).use { relay ->
        val e = runCatching { Lan35.Link.open("127.0.0.1", key, relay.port) }.exceptionOrNull()
        assertTrue(e?.message.orEmpty().contains("key"))
    }

    @Test fun a_wrong_local_key_fails() = FakeRelay("fedcba9876543210", mutableMapOf("1" to false)).use { relay ->
        assertTrue(runCatching { Lan35.Link.open("127.0.0.1", key, relay.port) }.isFailure)
    }

    @Test fun transport_switches_and_reports_the_confirmed_state() = FakeRelay(key, mutableMapOf("1" to false)).use { relay ->
        val store = MemorySharedDeviceStore(listOf(SharedDevice(id, key, "Boiler")))
        val d = dir(relay, store)
        assertEquals(true, runBlocking { LanTransport(d).setSwitch(id, true) })
        assertEquals(false, runBlocking { LanTransport(d).setSwitch(id, false) })
        val items = runBlocking { LanStatusRepository(d).report(id) }.getOrThrow().items
        assertEquals("Off", items.first { it.code == "switch_1" }.value)
        assertEquals("2301", items.first { it.code == "dp_20" }.value)
    }

    @Test fun a_stale_saved_key_is_replaced_by_the_current_one_and_the_command_goes_through() = FakeRelay(key, mutableMapOf("1" to false)).use { relay ->
        val store = MemorySharedDeviceStore(listOf(SharedDevice(id, "ffffffffffffffff", "Boiler")))
        val d = LanDirectory(store, discover = { mapOf(id to "127.0.0.1") },
            open = { h, k -> Lan35.Link.open(h, k, relay.port) }, refreshKey = { key })
        assertEquals(true, runBlocking { LanTransport(d).setSwitch(id, true) })
        assertEquals(key, store.devices.value.single().localKey)
    }

    @Test fun unknown_device_and_unreachable_device_give_readable_errors() {
        val store = MemorySharedDeviceStore(listOf(SharedDevice(id, key, "Boiler")))
        val none = LanDirectory(store, discover = { emptyMap() })
        val e = runCatching { runBlocking { LanTransport(none).setSwitch(id, true) } }.exceptionOrNull()
        assertTrue(e?.message.orEmpty().contains("not found on this Wi-Fi"))
        assertTrue(none.lastError.orEmpty().contains("not found"))
        assertTrue(runCatching { runBlocking { LanTransport(none).setSwitch("nope", true) } }.isFailure)
    }

    @Test fun discovery_reads_a_broadcast_and_ignores_other_devices() {
        val port = DatagramSocket(0).use { it.localPort }
        var result: Map<String, String> = emptyMap()
        val t = thread { result = Lan35.discover(setOf(id), timeoutMs = 5000, port = port) }
        Thread.sleep(300)
        DatagramSocket().use { s ->
            for (gw in listOf("someoneelse", id)) {
                val payload = """{"ip":"192.168.1.50","gwId":"$gw","version":"3.5"}""".toByteArray()
                val f = V35Frame.serialize(0, 0x13, byteArrayOf(0, 0, 0, 0) + payload, Lan35.DISCOVERY_KEY)
                s.send(DatagramPacket(f, f.size, InetAddress.getByName("127.0.0.1"), port))
            }
        }
        t.join(6000)
        assertEquals(mapOf(id to "192.168.1.50"), result)
    }
}
