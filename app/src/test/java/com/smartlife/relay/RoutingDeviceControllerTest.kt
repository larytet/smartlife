package com.smartlife.relay

import com.smartlife.relay.domain.DeviceState
import com.smartlife.relay.domain.DeviceTransport
import com.smartlife.relay.domain.LanPort
import com.smartlife.relay.domain.RoutingDeviceController
import com.smartlife.relay.domain.Transport
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** U1 (transport selection) and U3 (toggle state machine). */
class RoutingDeviceControllerTest {

    private class Cloud(var delayMs: Long = 100, var fail: Boolean = false) : DeviceTransport {
        var calls = 0
        override suspend fun setSwitch(deviceId: String, on: Boolean): Boolean {
            calls++
            delay(delayMs)
            if (fail) error("Cloud unreachable")
            return on
        }
    }

    private class Lan(var seenAt: Long? = null, var delayMs: Long = 10, var fail: Boolean = false) : LanPort {
        var calls = 0
        override fun lastSeenMs(deviceId: String) = seenAt
        override suspend fun setSwitch(deviceId: String, on: Boolean): Boolean {
            calls++
            delay(delayMs)
            if (fail) error("LAN refused")
            return on
        }
    }

    private fun initial(id: String) = DeviceState(id, on = false, online = true, updatedAtMs = 0)

    @Test fun `uses LAN when the device was seen recently`() = runTest {
        val cloud = Cloud(); val lan = Lan(seenAt = 0)
        val c = RoutingDeviceController(cloud, lan, ::initial, clock = { currentTime }, lanFreshMs = 30_000)
        c.setSwitch("d", true)
        val s = c.state("d").first()
        assertEquals(Transport.LAN, s.transport); assertTrue(s.on); assertEquals(0, cloud.calls)
    }

    @Test fun `uses cloud when LAN was not seen or is stale`() = runTest {
        val cloud = Cloud(); val lan = Lan(seenAt = null)
        val c = RoutingDeviceController(cloud, lan, ::initial, clock = { currentTime })
        c.setSwitch("d", true)
        assertEquals(Transport.CLOUD, c.state("d").first().transport); assertEquals(0, lan.calls)

        lan.seenAt = 0; advanceTimeBy(60_000)   // 60 s later the sighting is older than 30 s
        c.setSwitch("d", false)
        assertEquals(0, lan.calls); assertEquals(2, cloud.calls)
    }

    @Test fun `LAN timeout at 500 ms falls back to cloud`() = runTest {
        val cloud = Cloud(delayMs = 100); val lan = Lan(seenAt = 0, delayMs = 5_000)
        val c = RoutingDeviceController(cloud, lan, ::initial, clock = { currentTime }, lanTimeoutMs = 500)
        c.setSwitch("d", true)
        val s = c.state("d").first()
        assertEquals(Transport.CLOUD, s.transport); assertTrue(s.on); assertNull(s.error)
        assertEquals(600, currentTime)   // 500 ms LAN wait + 100 ms cloud
    }

    @Test fun `LAN error falls back to cloud`() = runTest {
        val cloud = Cloud(); val lan = Lan(seenAt = 0, fail = true)
        val c = RoutingDeviceController(cloud, lan, ::initial, clock = { currentTime })
        c.setSwitch("d", true)
        assertEquals(Transport.CLOUD, c.state("d").first().transport)
    }

    @Test fun `both transports failing reverts to confirmed state with an error`() = runTest {
        val c = RoutingDeviceController(Cloud(fail = true), Lan(seenAt = 0, fail = true), ::initial, clock = { currentTime })
        c.setSwitch("d", true)
        val s = c.state("d").first()
        assertFalse(s.on); assertFalse(s.pending); assertEquals("Cloud unreachable", s.error)
    }

    @Test fun `toggle is pending until the device confirms`() = runTest {
        val c = RoutingDeviceController(Cloud(delayMs = 1_000), null, ::initial, clock = { currentTime })
        val job = launch { c.setSwitch("d", true) }
        runCurrent()
        val during = c.state("d").first()
        assertTrue(during.pending); assertFalse(during.on)   // not shown as on before confirmation
        job.join()
        val after = c.state("d").first()
        assertFalse(after.pending); assertTrue(after.on); assertNotNull(after.updatedAtMs)
    }

    @Test fun `cloud slower than its timeout is a failure`() = runTest {
        val c = RoutingDeviceController(Cloud(delayMs = 60_000), null, ::initial, clock = { currentTime }, cloudTimeoutMs = 5_000)
        c.setSwitch("d", true)
        val s = c.state("d").first()
        assertFalse(s.on); assertNotNull(s.error)
    }
}
