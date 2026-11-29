package com.smartlife.relay

import com.smartlife.relay.data.fake.FakeBackend
import com.smartlife.relay.domain.PairCandidate
import com.smartlife.relay.domain.PairFailure
import com.smartlife.relay.domain.PairingEvent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The shipped backend starts empty; sample data exists only through [FakeBackend.demo]. */
class FakeBackendSeedTest {
    private val bleDevice = PairCandidate("AA:BB:CC:DD:EE:FF", "Some Bluetooth thing", "Bluetooth")

    @Test fun `default backend has no devices, rooms or pairing candidates`() = runTest {
        val b = FakeBackend(latencyMs = 0)
        val home = b.homes().first().single()
        assertTrue(home.rooms.isEmpty())
        assertTrue(b.devices(home.id).first().isEmpty())
        assertTrue(b.candidates().toList().isEmpty())
    }

    @Test fun `demo fixture has the sample devices and rooms`() = runTest {
        val b = FakeBackend.demo(latencyMs = 0)
        assertEquals(3, b.devices(FakeBackend.HOME_ID).first().size)
        assertEquals(2, b.homes().first().single().rooms.size)
        assertEquals(2, b.candidates().toList().size)
    }

    @Test fun `pairing a real Bluetooth device is refused instead of faking success`() = runTest {
        val events = FakeBackend(latencyMs = 0).pair(bleDevice, "HomeWifi", "secret").toList()
        assertEquals(listOf(PairingEvent.Failed(PairFailure.NOT_SUPPORTED)), events)
    }

    @Test fun `refused pairing adds no device`() = runTest {
        val b = FakeBackend(latencyMs = 0)
        b.pair(bleDevice, "HomeWifi", "secret").toList()
        assertTrue(b.devices(FakeBackend.HOME_ID).first().isEmpty())
    }

    @Test fun `demo candidates can still be paired`() = runTest {
        val b = FakeBackend.demo(latencyMs = 0)
        val last = b.pair(b.candidates().toList().first(), "HomeWifi", "secret").toList().last()
        assertTrue(last is PairingEvent.Done)
        assertEquals(4, b.devices(FakeBackend.HOME_ID).first().size)
    }

    @Test fun `registration accepts a one-character password`() = runTest {
        val r = FakeBackend(latencyMs = 0).register("simple@example.com", FakeBackend.VERIFICATION_CODE, "1")
        assertTrue(r.isSuccess)
    }

    @Test fun `registration still rejects an empty password`() = runTest {
        val r = FakeBackend(latencyMs = 0).register("simple@example.com", FakeBackend.VERIFICATION_CODE, "")
        assertTrue(r.isFailure)
    }

    @Test fun `a simply registered account can sign in again`() = runTest {
        val b = FakeBackend(latencyMs = 0)
        b.register("simple@example.com", FakeBackend.VERIFICATION_CODE, "abc"); b.logout()
        assertTrue(b.login("simple@example.com", "abc").isSuccess)
    }
}
