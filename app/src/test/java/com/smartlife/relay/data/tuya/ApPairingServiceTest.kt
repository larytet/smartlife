package com.smartlife.relay.data.tuya

import com.smartlife.relay.data.fake.FakeWifiScanner
import com.smartlife.relay.domain.PairCandidate
import com.smartlife.relay.domain.PairFailure
import com.smartlife.relay.domain.PairingEvent
import com.smartlife.relay.domain.WifiNetwork
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramSocket
import java.net.Socket

/** The pairing service's ordering and failure handling, with the cloud, the hotspot and the device all faked. */
class ApPairingServiceTest {
    private val log = mutableListOf<String>()
    private val hotspotCandidate = PairCandidate("SmartLife-XXXX", "SmartLife-XXXX", "Wi-Fi setup hotspot")

    private inner class FakeCloud(
        val failToken: Boolean = false,
        val devicesAfterPairing: List<CloudDevice> = listOf(CloudDevice("new1", "uu456", "Metering Breaker", "dlq", true, "p", "u", null)),
        val failFirstPolls: Int = 0,
    ) : TuyaCloud {
        var paired = false
        var polls = 0
        override suspend fun pairingToken(): PairingToken {
            log += "token"
            if (failToken) throw CloudException(1106, "permission deny")
            return PairingToken("EU", "12345678", "abcd")
        }
        override suspend fun devices(): List<CloudDevice> {
            log += "devices"
            if (paired && polls++ < failFirstPolls) throw CloudException(null, "offline")
            return if (paired) devicesAfterPairing else listOf(CloudDevice("old", "x", "Old", "kg", true, null, "u", null))
        }
        override suspend fun setSwitch(deviceId: String, on: Boolean) = on
        override suspend fun dataPoints(deviceId: String) = emptyList<DataPoint>()
        override suspend fun schedules(deviceId: String) = emptyList<CloudSchedule>()
    }

    private inner class FakeHotspot(val fail: Boolean = false) : HotspotConnector {
        override suspend fun connect(ssid: String, timeoutMs: Long): HotspotConnection {
            log += "connect"
            if (fail) throw ProvisionException(PairFailure.HOTSPOT_UNAVAILABLE, "no")
            return object : HotspotConnection {
                override val link = object : DeviceLink {
                    override fun openUdp(port: Int): DatagramSocket = error("unused")
                    override fun connectTcp(host: String, port: Int, timeoutMs: Int): Socket = error("unused")
                }
                override fun close() { log += "close" }
            }
        }
    }

    private class FakeProvisioner(
        val version: String? = "3.5",
        val accepted: Boolean = true,
        val discoverFailure: ProvisionException? = null,
        val onSend: () -> Unit = {},
    ) : DeviceProvisioner {
        override suspend fun discover(timeoutMs: Long): Discovery {
            discoverFailure?.let { throw it }
            return Discovery("192.168.176.1", "gw123", "uu456", version, Json.parseToJsonElement("{}").jsonObject)
        }
        override suspend fun sendConfig(device: Discovery, ssid: String, password: String, token: PairingToken): ProvisionOutcome {
            onSend()
            return ProvisionOutcome(accepted, emptyList())
        }
    }

    private fun service(cloud: FakeCloud, hotspot: FakeHotspot = FakeHotspot(), prov: DeviceProvisioner = FakeProvisioner { cloud.paired = true }, waitMs: Long = 500) =
        ApPairingService(cloud, hotspot, FakeWifiScanner(), { prov }, registrationWaitMs = waitMs, pollMs = 10, settleMs = 0, scanRounds = 1, scanDelayMs = 0)

    private fun run(s: ApPairingService, c: PairCandidate = hotspotCandidate) = runBlocking { s.pair(c, "home", "pw").toList() }

    @Test fun `a successful pairing reports each step and ends with the new device`() {
        val cloud = FakeCloud()
        val events = run(service(cloud, prov = FakeProvisioner(onSend = { cloud.paired = true })))
        val done = events.last() as PairingEvent.Done
        assertEquals("new1", done.device.id); assertEquals("Metering Breaker", done.device.name)
        val steps = events.filterIsInstance<PairingEvent.Progress>().map { it.percent }
        assertEquals(steps.sorted(), steps)               // progress never goes backwards
        assertTrue(steps.first() < steps.last())
    }

    @Test fun `the pairing token is fetched before leaving the home network and the hotspot is released before polling`() {
        val cloud = FakeCloud()
        run(service(cloud, prov = FakeProvisioner(onSend = { cloud.paired = true })))
        assertTrue(log.indexOf("token") < log.indexOf("connect"))
        val close = log.indexOf("close")
        assertTrue(close > log.indexOf("connect"))
        assertFalse("no cloud calls while joined to the hotspot", log.subList(log.indexOf("connect"), close).contains("devices"))
        assertEquals(1, log.count { it == "close" })
    }

    @Test fun `a Bluetooth find is refused without touching the cloud or the hotspot`() {
        val events = run(service(FakeCloud()), PairCandidate("AA:BB", "thing", "Bluetooth"))
        assertEquals(listOf(PairingEvent.Failed(PairFailure.NOT_A_SETUP_HOTSPOT)), events)
        assertTrue(log.isEmpty())
    }

    @Test fun `cloud failure stops before the hotspot is joined`() {
        val events = run(service(FakeCloud(failToken = true)))
        assertEquals(PairingEvent.Failed(PairFailure.CLOUD_ERROR), events.last())
        assertFalse(log.contains("connect"))
    }

    @Test fun `hotspot failure is reported`() {
        assertEquals(PairingEvent.Failed(PairFailure.HOTSPOT_UNAVAILABLE), run(service(FakeCloud(), FakeHotspot(fail = true))).last())
    }

    @Test fun `an unsupported firmware generation stops before any credentials are sent`() {
        var sent = false
        val events = run(service(FakeCloud(), prov = FakeProvisioner(version = "3.3", onSend = { sent = true })))
        assertEquals(PairingEvent.Failed(PairFailure.UNSUPPORTED_FIRMWARE), events.last())
        assertFalse(sent); assertEquals(1, log.count { it == "close" })
    }

    @Test fun `a rejected setup releases the hotspot and reports the rejection`() {
        val events = run(service(FakeCloud(), prov = FakeProvisioner(accepted = false)))
        assertEquals(PairingEvent.Failed(PairFailure.SETUP_REJECTED), events.last())
        assertEquals(1, log.count { it == "close" })
    }

    @Test fun `a silent device is reported as not in pairing mode and the hotspot is released`() {
        val prov = FakeProvisioner(discoverFailure = ProvisionException(PairFailure.NOT_IN_PAIRING_MODE, "silent"))
        assertEquals(PairingEvent.Failed(PairFailure.NOT_IN_PAIRING_MODE), run(service(FakeCloud(), prov = prov)).last())
        assertEquals(1, log.count { it == "close" })
    }

    @Test fun `registration that never happens times out`() {
        val events = run(service(FakeCloud(), prov = FakeProvisioner(), waitMs = 150))
        assertEquals(PairingEvent.Failed(PairFailure.REGISTRATION_TIMEOUT), events.last())
    }

    @Test fun `cloud errors while the phone reconnects are retried`() {
        val cloud = FakeCloud(failFirstPolls = 3)
        val events = run(service(cloud, prov = FakeProvisioner(onSend = { cloud.paired = true }), waitMs = 2_000))
        assertTrue(events.last() is PairingEvent.Done)
    }

    @Test fun `a device that was already in the account is not mistaken for the new one`() {
        val cloud = FakeCloud(devicesAfterPairing = listOf(CloudDevice("old", "uu456", "Old", "kg", true, null, "u", null)))
        val events = run(service(cloud, prov = FakeProvisioner(onSend = { cloud.paired = true }), waitMs = 150))
        assertEquals(PairingEvent.Failed(PairFailure.REGISTRATION_TIMEOUT), events.last())
    }

    @Test fun `setting up a device again is recognised by its new local key`() {
        val cloud = FakeCloud(devicesAfterPairing = listOf(CloudDevice("old", "uu456", "Old", "kg", true, null, "u", null, localKey = "newkey0123456789")))
        val events = run(service(cloud, prov = FakeProvisioner(onSend = { cloud.paired = true }), waitMs = 2_000))
        assertEquals("old", (events.last() as PairingEvent.Done).device.id)
    }

    @Test fun `setting up a device again is recognised by its new activation time`() {
        val cloud = FakeCloud(devicesAfterPairing = listOf(CloudDevice("old", "uu456", "Old", "kg", true, null, "u", null, activeTime = 1_700_000_100)))
        val events = run(service(cloud, prov = FakeProvisioner(onSend = { cloud.paired = true }), waitMs = 2_000))
        assertEquals("old", (events.last() as PairingEvent.Done).device.id)
    }

    @Test fun `cancelling while joined releases the hotspot`() {
        val cloud = FakeCloud()
        runBlocking { service(cloud, prov = FakeProvisioner(onSend = { cloud.paired = true })).pair(hotspotCandidate, "h", "p").first { it is PairingEvent.Progress && it.percent >= 45 } }
        assertEquals(1, log.count { it == "close" })
    }

    @Test fun `only setup hotspots are offered as candidates`() = runBlocking {
        val nets = listOf(WifiNetwork("Home", 2412, -40), WifiNetwork("SmartLife-AB12", 2437, -50), WifiNetwork("SL-CD34", 2462, -60), WifiNetwork("smartlife-ef56", 2412, -70))
        val s = ApPairingService(FakeCloud(), FakeHotspot(), FakeWifiScanner(nets), scanRounds = 1, scanDelayMs = 0)
        assertEquals(listOf("SmartLife-AB12", "SL-CD34", "smartlife-ef56"), s.candidates().toList().map { it.id })
    }

    @Test fun `a dual-band network is listed once and is not marked 5 GHz only`() {
        val scanned = listOf(WifiNetwork("Home", 5180, -30), WifiNetwork("Home", 2447, -55), WifiNetwork("Neighbour", 2412, -70))
        assertEquals(listOf(NetworkChoice("Home", -30, false), NetworkChoice("Neighbour", -70, false)), networkChoices(scanned))
    }

    @Test fun `a 5 GHz only network is still listed but flagged`() {
        assertEquals(listOf(NetworkChoice("OnlyFive", -40, true)), networkChoices(listOf(WifiNetwork("OnlyFive", 5745, -40))))
    }

    @Test fun `setup hotspots, including the one being paired, and blank names are left out`() {
        val scanned = listOf(WifiNetwork("SmartLife-AB12", 2437, -40), WifiNetwork("SL-CD34", 2437, -45), WifiNetwork("", 2437, -40), WifiNetwork("Ok", 2462, -80))
        assertEquals(listOf("Ok"), networkChoices(scanned).map { it.ssid })
    }

    @Test fun `networks are sorted strongest first with the strongest signal per name`() {
        val scanned = listOf(WifiNetwork("A", 2412, -80), WifiNetwork("A", 2462, -50), WifiNetwork("B", 2437, -60))
        assertEquals(listOf("A" to -50, "B" to -60), networkChoices(scanned).map { it.ssid to it.level })
    }

    @Test fun `the picker lists 2_4 GHz networks first and the 5 GHz only ones after, strongest first`() {
        val all = listOf(NetworkChoice("Five", -30, true), NetworkChoice("A", -40, false), NetworkChoice("B", -60, false), NetworkChoice("FiveToo", -70, true))
        val lists = networkLists(all, "")
        assertEquals(listOf("A", "B"), lists.usable.map { it.ssid })
        assertEquals(listOf("Five", "FiveToo"), lists.fiveGhzOnly.map { it.ssid })
    }

    @Test fun `the picker search ignores case and trims spaces`() {
        val all = listOf(NetworkChoice("HomeNet", -40, false), NetworkChoice("Office", -50, false), NetworkChoice("home-5g", -45, true))
        val lists = networkLists(all, "  HOME ")
        assertEquals(listOf("HomeNet"), lists.usable.map { it.ssid })
        assertEquals(listOf("home-5g"), lists.fiveGhzOnly.map { it.ssid })
        assertEquals(NetworkLists(emptyList(), emptyList()), networkLists(all, "zzz"))
    }

    @Test fun `signal strength maps to one to four bars`() {
        assertEquals(listOf(4, 4, 3, 2, 1), listOf(-30, -55, -60, -75, -90).map(::signalBars).let { listOf(it[0], it[1], it[2], it[3] , it[4]) })
    }
}
