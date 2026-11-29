package com.smartlife.relay

import com.smartlife.relay.domain.DeviceState
import com.smartlife.relay.domain.DeviceTransport
import com.smartlife.relay.domain.PushPort
import com.smartlife.relay.domain.RoutingDeviceController
import com.smartlife.relay.domain.Transport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** DeviceController.state follows what the device pushes. */
@OptIn(ExperimentalCoroutinesApi::class)
class PushStateTest {
    private class Push : PushPort {
        val flow = MutableSharedFlow<Boolean>(extraBufferCapacity = 8)
        override fun relay(deviceId: String) = flow
        override fun isUp(deviceId: String) = true
    }

    /** A cloud that answers only when told to, so the toggle stays pending while the test pushes. */
    private class Slow : DeviceTransport {
        val gate = CompletableDeferred<Unit>()
        override suspend fun setSwitch(deviceId: String, on: Boolean): Boolean { gate.await(); return on }
    }

    private fun initial(id: String) = DeviceState(id, on = false, online = true, updatedAtMs = 0)

    @Test fun a_pushed_change_updates_state_with_lan_transport_and_time() = runTest(UnconfinedTestDispatcher()) {
        val push = Push()
        val c = RoutingDeviceController(Slow(), null, ::initial, clock = { 1234 }, push = push)
        val seen = mutableListOf<DeviceState>()
        val job = c.state("d").onEach { seen += it }.launchIn(this)
        assertEquals(0, seen.last().updatedAtMs)
        push.flow.emit(true)
        assertTrue(seen.last().on)
        assertEquals(Transport.LAN, seen.last().transport)
        assertEquals(1234, seen.last().updatedAtMs)
        job.cancel()
    }

    @Test fun pending_clears_when_the_pushed_value_matches_the_one_sent() = runTest(UnconfinedTestDispatcher()) {
        val push = Push(); val cloud = Slow()
        val c = RoutingDeviceController(cloud, null, ::initial, push = push)
        val seen = mutableListOf<DeviceState>()
        val job = c.state("d").onEach { seen += it }.launchIn(this)
        val sending = launch { c.setSwitch("d", true) }
        assertTrue(seen.last().pending)
        push.flow.emit(false)                         // an old value pushed meanwhile does not settle the toggle
        assertTrue(seen.last().pending)
        push.flow.emit(true)
        assertFalse(seen.last().pending)
        assertTrue(seen.last().on)
        cloud.gate.complete(Unit)
        sending.join()
        assertFalse(seen.last().pending)
        assertNull(seen.last().error)
        job.cancel()
    }

    @Test fun without_a_push_port_state_is_unchanged() = runTest {
        val c = RoutingDeviceController(Slow(), null, ::initial)
        assertEquals(false, c.state("d").first().on)
    }
}
