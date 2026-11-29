package com.smartlife.relay.data.shared

import com.smartlife.relay.data.tuya.CloudConfig
import com.smartlife.relay.data.tuya.CloudDevice
import com.smartlife.relay.data.tuya.CloudSchedule
import com.smartlife.relay.data.tuya.DataPoint
import com.smartlife.relay.data.tuya.HotspotConnector
import com.smartlife.relay.data.tuya.PairingToken
import com.smartlife.relay.data.tuya.TuyaCloud
import com.smartlife.relay.domain.Device
import com.smartlife.relay.domain.PairCandidate
import com.smartlife.relay.domain.PairFailure
import com.smartlife.relay.domain.PairingEvent
import com.smartlife.relay.domain.PairingService
import com.smartlife.relay.domain.WifiNetwork
import com.smartlife.relay.domain.WifiScanner
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KeyedPairingTest {
    private class FakeCloud(val key: String?) : TuyaCloud {
        override suspend fun pairingToken(): PairingToken = error("unused")
        override suspend fun devices() = listOf(CloudDevice("dev1", "u", "Boiler", "kg", true, null, null, null, localKey = key))
        override suspend fun setSwitch(deviceId: String, on: Boolean) = on
        override suspend fun dataPoints(deviceId: String): List<DataPoint> = emptyList()
        override suspend fun schedules(deviceId: String): List<CloudSchedule> = emptyList()
    }

    private val scanner = object : WifiScanner { override suspend fun scan() = Result.success(emptyList<WifiNetwork>()) }
    private val hotspot = object : HotspotConnector { override suspend fun connect(ssid: String, timeoutMs: Long) = error("unused") }
    private val candidate = PairCandidate("SmartLife-1234", "SmartLife-1234", "Wi-Fi setup hotspot")
    private val done = object : PairingService {
        override fun candidates(): Flow<PairCandidate> = flowOf()
        override fun pair(candidate: PairCandidate, ssid: String, password: String): Flow<PairingEvent> =
            flowOf(PairingEvent.Done(Device("dev1", "Boiler", null, "kg", true)))
    }

    private fun pairing(keys: PairingKeys, store: SharedDeviceStore, key: String?) =
        KeyedPairing(keys, store, { FakeCloud(key) }, hotspot, scanner, inner = { done })

    @Test fun without_keys_it_asks_for_them() = runBlocking {
        val store = MemorySharedDeviceStore()
        val events = pairing(MemoryPairingKeys(), store, "0123456789abcdef").pair(candidate, "net", "pw").toList()
        assertEquals(listOf<PairingEvent>(PairingEvent.Failed(PairFailure.NEEDS_KEYS)), events)
        assertEquals(0, store.devices.value.size)
    }

    @Test fun a_paired_device_is_kept_on_the_phone_with_its_local_key() = runBlocking {
        val store = MemorySharedDeviceStore()
        val events = pairing(MemoryPairingKeys(CloudConfig("id", "secret")), store, "0123456789abcdef").pair(candidate, "net", "pw").toList()
        assertEquals(PairingEvent.Done::class, events.last()::class)
        assertEquals("0123456789abcdef", store.devices.value.single().localKey)
    }

    @Test fun a_missing_local_key_is_a_failure_not_a_half_added_device() = runBlocking {
        val store = MemorySharedDeviceStore()
        val events = pairing(MemoryPairingKeys(CloudConfig("id", "secret")), store, null).pair(candidate, "net", "pw").toList()
        assertEquals(PairingEvent.Failed(PairFailure.CLOUD_ERROR), events.last())
        assertNull(store.devices.value.firstOrNull())
    }
}
