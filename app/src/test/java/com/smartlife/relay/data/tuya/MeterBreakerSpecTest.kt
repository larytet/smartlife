package com.smartlife.relay.data.tuya

import com.smartlife.relay.data.shared.LanStatusRepository
import com.smartlife.relay.data.shared.LanDirectory
import com.smartlife.relay.data.shared.MemorySharedDeviceStore
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** The numbers and values the real EARU breaker reported over the LAN, shown by name. */
class MeterBreakerSpecTest {
    private val dps: Map<String, JsonElement> = mapOf(
        "1" to JsonPrimitive(false), "9" to JsonPrimitive(0), "17" to JsonPrimitive(0), "18" to JsonPrimitive(61), "19" to JsonPrimitive(34),
        "20" to JsonPrimitive(2374), "21" to JsonPrimitive(2), "22" to JsonPrimitive(0), "26" to JsonPrimitive(0), "38" to JsonPrimitive("last"),
        "40" to JsonPrimitive("relay"), "42" to JsonPrimitive(""), "47" to JsonPrimitive(26), "48" to JsonPrimitive("BQEAVQcAAAA="), "99" to JsonPrimitive(7),
    )
    private val repo = LanStatusRepository(LanDirectory(MemorySharedDeviceStore(emptyList()), discover = { emptyMap() }))

    @Test fun `meter readings are named with units`() {
        val l = repo.items(dps).associate { it.label to it.value }
        assertEquals("237.4 V", l["Voltage"]); assertEquals("61 mA", l["Current"]); assertEquals("3.4 W", l["Power"])
        assertEquals("0.000 kWh", l["Energy used"]); assertEquals("26 ℃", l["Temperature"]); assertEquals("Off", l["Relay"])
        assertEquals("None", l["Faults"]); assertEquals("Restores its last state", l["After a power cut"])
    }

    @Test fun `calibration and raw points are hidden and an unknown number is still shown`() {
        val items = repo.items(dps)
        assertFalse(items.any { it.code.endsWith("_coe") || it.code.startsWith("alarm_set") || it.code == "test_bit" })
        assertEquals("7", items.first { it.code == "dp_99" }.value)
    }

    @Test fun `another device keeps plain numbers`() {
        val items = repo.items(mapOf("1" to JsonPrimitive(true), "20" to JsonPrimitive(2301)))
        assertEquals("2301", items.first { it.code == "dp_20" }.value)
    }
}
