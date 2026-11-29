package com.smartlife.relay.data.shared

import com.smartlife.relay.data.shared.Lan35Test.FakeRelay
import com.smartlife.relay.domain.SharedDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The push listener against the stand-in device. Intervals are shortened to tens of milliseconds and real time is used
 * (the sockets are real), so the checks wait for conditions with a generous limit instead of fixed sleeps.
 */
class LanUpdatesTest {
    private val key = "0123456789abcdef"
    private val id = "bf0000000000000000abcd"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @After fun stop() = scope.cancel()

    private fun updates(relay: FakeRelay, heartbeatMs: Long = 60_000, replyTimeoutMs: Long = 5_000) = LanUpdates(
        dir(relay), scope, heartbeatMs = heartbeatMs, replyTimeoutMs = replyTimeoutMs, backoffMinMs = 20, backoffMaxMs = 100, lingerMs = 0)

    private fun dir(relay: FakeRelay) = LanDirectory(
        MemorySharedDeviceStore(listOf(SharedDevice(id, key, "Boiler"))),
        discover = { mapOf(id to "127.0.0.1") }, open = { h, k -> Lan35.Link.open(h, k, relay.port) })

    private fun until(what: String, limitMs: Long = 5_000, cond: () -> Boolean) = runBlocking {
        withTimeout(limitMs) { while (!cond()) delay(10) }
    }

    private fun JsonElement?.int() = (this as? JsonPrimitive)?.content?.toInt()

    @Test fun a_pushed_change_shows_in_the_flow_and_values_are_merged() = FakeRelay(key, mutableMapOf("1" to false)).use { relay ->
        val u = updates(relay)
        val seen = mutableListOf<Map<String, JsonElement>>()
        val job = u.updates(id).onEach { synchronized(seen) { seen += it } }.launchIn(scope)
        until("initial state") { synchronized(seen) { seen.isNotEmpty() } }
        assertEquals("false", synchronized(seen) { seen.last()["1"] }.toString())     // from the query after connecting
        relay.push("1" to true, "20" to 2450)
        until("push") { synchronized(seen) { seen.last()["20"].int() == 2450 } }
        assertEquals("true", synchronized(seen) { seen.last()["1"] }.toString())
        relay.push("20" to 2460)                                                       // one data point: the others are kept
        until("merge") { synchronized(seen) { seen.last()["20"].int() == 2460 } }
        assertEquals("true", synchronized(seen) { seen.last()["1"] }.toString())
        job.cancel()
    }

    @Test fun heartbeats_are_sent_on_schedule() = FakeRelay(key, mutableMapOf("1" to false)).use { relay ->
        val job = updates(relay, heartbeatMs = 50).updates(id).launchIn(scope)
        until("three heartbeats") { relay.heartbeats.get() >= 3 }
        assertEquals(1, relay.handshakes.get())                                        // all answered, so no reconnect
        job.cancel()
    }

    @Test fun a_silent_device_is_dropped_and_reconnected() = FakeRelay(key, mutableMapOf("1" to false)).use { relay ->
        relay.muteHeartbeat = true
        val job = updates(relay, heartbeatMs = 30, replyTimeoutMs = 60).updates(id).launchIn(scope)
        until("second session") { relay.handshakes.get() >= 2 }
        job.cancel()
    }

    @Test fun a_dropped_connection_reconnects_and_resumes() = FakeRelay(key, mutableMapOf("1" to false)).use { relay ->
        val u = updates(relay)
        val seen = mutableListOf<Map<String, JsonElement>>()
        val job = u.updates(id).onEach { synchronized(seen) { seen += it } }.launchIn(scope)
        until("connected") { u.isUp(id) }
        relay.drop()
        until("second session") { relay.handshakes.get() == 2 && u.isUp(id) }
        relay.push("20" to 2999)
        until("push after reconnect") { synchronized(seen) { seen.lastOrNull()?.get("20").int() == 2999 } }
        job.cancel()
    }

    @Test fun two_collectors_share_one_socket() = FakeRelay(key, mutableMapOf("1" to false)).use { relay ->
        val u = updates(relay)
        val a = mutableListOf<Int?>(); val b = mutableListOf<Int?>()
        val j1 = u.updates(id).onEach { synchronized(a) { a += it["20"].int() } }.launchIn(scope)
        val j2 = u.updates(id).onEach { synchronized(b) { b += it["20"].int() } }.launchIn(scope)
        until("connected") { u.isUp(id) }
        relay.push("20" to 3100)
        until("both see it") { synchronized(a) { 3100 in a } && synchronized(b) { 3100 in b } }
        assertEquals(1, relay.handshakes.get())
        assertEquals(1, relay.open.get())
        j1.cancel(); j2.cancel()
    }

    @Test fun a_request_while_the_listener_is_open_uses_the_same_connection() = FakeRelay(key, mutableMapOf("1" to false)).use { relay ->
        val d = dir(relay)
        val u = LanUpdates(d, scope, heartbeatMs = 60_000, lingerMs = 0)
        val job = u.updates(id).launchIn(scope)
        until("connected") { u.isUp(id) }
        assertEquals(true, runBlocking { LanTransport(d).setSwitch(id, true) })
        val items = runBlocking { LanStatusRepository(d, push = u).report(id) }.getOrThrow().items
        assertEquals("On", items.first { it.code == "switch_1" }.value)
        assertEquals(1, relay.handshakes.get())
        assertEquals(1, relay.open.get())
        assertTrue(relay.commands.any { it.contains("\"protocol\":5") && it.contains("\"1\":true") })
        job.cancel()
    }

    @Test fun cancelling_the_collector_closes_the_socket() = FakeRelay(key, mutableMapOf("1" to false)).use { relay ->
        val u = updates(relay)
        val job = u.updates(id).launchIn(scope)
        until("connected") { u.isUp(id) && relay.open.get() == 1 }
        job.cancel()
        until("socket closed") { relay.open.get() == 0 }
        assertFalse(u.isUp(id))
        assertEquals(1, relay.handshakes.get())                                        // and it did not reconnect
        Thread.sleep(200)
        assertEquals(1, relay.handshakes.get())
    }

    @Test fun relay_flow_follows_the_relay_data_point() = FakeRelay(key, mutableMapOf("1" to false)).use { relay ->
        val u = updates(relay)
        val first = scope.launch { }
        first.cancel()
        val flow = u.relay(id)
        val job = scope.launch { flow.first { it } }
        until("connected") { u.isUp(id) }
        relay.push("1" to true)
        runBlocking { withTimeout(5_000) { job.join() } }
        assertTrue(job.isCompleted && !job.isCancelled)
    }
}
