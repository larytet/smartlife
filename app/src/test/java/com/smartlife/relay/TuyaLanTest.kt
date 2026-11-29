package com.smartlife.relay

import com.smartlife.relay.data.lan.LanDevice
import com.smartlife.relay.data.lan.TuyaFrame
import com.smartlife.relay.data.lan.TuyaLanClient
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import kotlin.concurrent.thread

/**
 * U2: protocol 3.3 framing and the LAN client, against an in-process relay.
 *
 * NOTE: the simulator below is written from the same understanding of the protocol as the client, so these tests
 * prove the code is self-consistent and handles errors. They do not prove interoperability with real hardware;
 * that is test R5 on a physical relay.
 */
class TuyaLanTest {
    private val key = "0123456789abcdef".toByteArray()
    private val devId = "bf0123456789abcdef"

    /** Minimal relay simulator: one boolean data point "1". */
    private class FakeRelay(val key: ByteArray, var on: Boolean = false, val pushStatusFirst: Boolean = false) {
        val server = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
        val port get() = server.localPort
        @Volatile var commands = 0
        private val worker = thread(isDaemon = true) {
            while (!server.isClosed) {
                val s = try { server.accept() } catch (e: Exception) { return@thread }
                s.use {
                    try {
                        val input = DataInputStream(s.getInputStream())
                        val head = ByteArray(16).also { input.readFully(it) }
                        val rest = ByteArray(TuyaFrame.frameLength(head) - 16).also { input.readFully(it) }
                        val req = TuyaFrame.decode(key, head + rest, fromDevice = false)
                        commands++
                        val out = s.getOutputStream()
                        if (pushStatusFirst) out.write(TuyaFrame.encode(key, 0, TuyaFrame.CMD_STATUS, """{"dps":{"1":$on}}""", retcode = 0))
                        when (req.cmd) {
                            TuyaFrame.CMD_CONTROL -> {
                                on = Json.parseToJsonElement(req.json).jsonObject["dps"]!!.jsonObject["1"]!!.jsonPrimitive.boolean
                                out.write(TuyaFrame.encode(key, req.seq, TuyaFrame.CMD_CONTROL, "", retcode = 0))
                            }
                            TuyaFrame.CMD_DP_QUERY ->
                                out.write(TuyaFrame.encode(key, req.seq, TuyaFrame.CMD_DP_QUERY, """{"dps":{"1":$on}}""", retcode = 0))
                        }
                        out.flush()
                    } catch (e: Exception) { /* bad key or frame: drop the connection like a real device */ }
                }
            }
        }
        fun close() = server.close()
    }

    private var relay: FakeRelay? = null
    @After fun tearDown() { relay?.close() }

    private fun client(relay: FakeRelay, clientKey: ByteArray = key) =
        TuyaLanClient(mapOf(devId to LanDevice(devId, "127.0.0.1", clientKey, relay.port)), connectTimeoutMs = 500, readTimeoutMs = 500)

    @Test fun `frame round trip keeps seq cmd and json`() {
        val frame = TuyaFrame.encode(key, 7, TuyaFrame.CMD_DP_QUERY, """{"devId":"x"}""")
        val d = TuyaFrame.decode(key, frame, fromDevice = false)
        assertEquals(7, d.seq); assertEquals(TuyaFrame.CMD_DP_QUERY, d.cmd); assertEquals("""{"devId":"x"}""", d.json); assertNull(d.retcode)
    }

    @Test fun `control frames carry the 3_3 version header`() {
        val frame = TuyaFrame.encode(key, 1, TuyaFrame.CMD_CONTROL, """{"dps":{"1":true}}""")
        assertEquals("3.3", String(frame, 16, 3))
        assertTrue(frame.copyOfRange(19, 31).all { it == 0.toByte() })
    }

    @Test fun `frame header length and trailer are well formed`() {
        val frame = TuyaFrame.encode(key, 1, TuyaFrame.CMD_HEARTBEAT, "")
        val b = ByteBuffer.wrap(frame)
        assertEquals(TuyaFrame.PREFIX, b.getInt(0)); assertEquals(TuyaFrame.SUFFIX, b.getInt(frame.size - 4))
        assertEquals(frame.size, TuyaFrame.frameLength(frame.copyOf(16)))
    }

    @Test fun `corrupted frame is rejected`() {
        val frame = TuyaFrame.encode(key, 1, TuyaFrame.CMD_DP_QUERY, "{}")
        frame[20] = (frame[20] + 1).toByte()
        assertThrows(IllegalArgumentException::class.java) { TuyaFrame.decode(key, frame, fromDevice = false) }
    }

    @Test fun `client switches the relay on and off and confirms with a status read`() = runBlocking {
        val r = FakeRelay(key).also { relay = it }
        val c = client(r)
        assertTrue(c.setSwitch(devId, true)); assertTrue(r.on)
        assertFalse(c.setSwitch(devId, false)); assertFalse(r.on)
        assertNotNull(c.lastSeenMs(devId))
    }

    @Test fun `client skips an unsolicited status push before the reply`() = runBlocking {
        val r = FakeRelay(key, pushStatusFirst = true).also { relay = it }
        assertTrue(client(r).setSwitch(devId, true))
    }

    @Test fun `twenty consecutive toggles all succeed`() = runBlocking {
        val r = FakeRelay(key).also { relay = it }
        val c = client(r)
        repeat(20) { i -> assertEquals(i % 2 == 0, c.setSwitch(devId, i % 2 == 0)) }
        assertEquals(40, r.commands)   // one control + one query per toggle
    }

    @Test fun `wrong local key fails cleanly and the device is not marked seen`() {
        val r = FakeRelay(key).also { relay = it }
        val c = client(r, clientKey = "fedcba9876543210".toByteArray())
        assertThrows(Exception::class.java) { runBlocking { c.setSwitch(devId, true) } }
        assertNull(c.lastSeenMs(devId)); assertFalse(r.on)
    }

    @Test fun `unreachable device fails within the timeout`() {
        val r = FakeRelay(key); val port = r.port; r.close()   // nothing listens on this port any more
        val c = TuyaLanClient(mapOf(devId to LanDevice(devId, "127.0.0.1", key, port)), connectTimeoutMs = 300, readTimeoutMs = 300)
        val t0 = System.nanoTime()
        assertThrows(Exception::class.java) { runBlocking { c.setSwitch(devId, true) } }
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 1_500)
    }

    @Test fun `local key must be 16 bytes`() {
        assertThrows(IllegalArgumentException::class.java) { TuyaFrame.encrypt(ByteArray(5), ByteArray(1)) }
    }
}
