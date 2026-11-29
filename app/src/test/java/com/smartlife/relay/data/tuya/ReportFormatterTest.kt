package com.smartlife.relay.data.tuya

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** Uses the exact data points and specification the real EARU metering breaker reported on 2026-11-29. */
class ReportFormatterTest {
    private fun int(code: String, v: Int, unit: String? = null, scale: Int = 0) = DataPoint(code, "Integer", JsonPrimitive(v), unit, scale)

    private val realDevice = listOf(
        DataPoint("switch", "Boolean", JsonPrimitive(false)),
        int("countdown_1", 0, "s"),
        int("add_ele", 0, scale = 3),
        int("cur_current", 61, "mA"),
        int("cur_power", 34, "W", 1),
        int("cur_voltage", 2374, "V", 1),
        int("test_bit", 2),
        int("voltage_coe", 0), int("electric_coe", 0), int("power_coe", 0), int("electricity_coe", 0),
        DataPoint("fault", "Bitmap", JsonPrimitive(0), labels = listOf("ov_cr", "ov_vol", "ov_pwr", "ls_cr")),
        DataPoint("relay_status", "Enum", JsonPrimitive("last")),
        DataPoint("light_mode", "Enum", JsonPrimitive("relay")),
        DataPoint("cycle_time", "String", JsonPrimitive("")),
        int("temp_value", 26, "℃"),
        DataPoint("alarm_set_1", "Raw", JsonPrimitive("BQEAVQcAAAA=")),
        DataPoint("alarm_set_2", "Raw", JsonPrimitive("AQEAPwMBAQkEAQBk")),
    )

    private fun lines(points: List<DataPoint>) = ReportFormatter.format(points).associate { it.label to it.value }

    @Test fun `meter readings are scaled and carry their units`() {
        val l = lines(realDevice)
        assertEquals("237.4 V", l["Voltage"])
        assertEquals("61 mA", l["Current"])
        assertEquals("3.4 W", l["Power"])
        assertEquals("0.000 kWh", l["Energy used"])
        assertEquals("26 ℃", l["Temperature"])
    }

    @Test fun `relay, faults and power-cut behaviour are readable`() {
        val l = lines(realDevice)
        assertEquals("Off", l["Relay"])
        assertEquals("None", l["Faults"])
        assertEquals("Restores its last state", l["After a power cut"])
        assertEquals("Off", l["Countdown"])
    }

    @Test fun `calibration coefficients, raw blobs and empty strings are hidden`() {
        val codes = ReportFormatter.format(realDevice).map { it.code }
        assertFalse(codes.any { it.endsWith("_coe") || it == "test_bit" || it.startsWith("alarm_set") || it == "cycle_time" })
    }

    @Test fun `meter readings come first, in a sensible order`() {
        assertEquals(listOf("switch", "cur_power", "cur_voltage", "cur_current", "add_ele", "temp_value", "fault"),
            ReportFormatter.format(realDevice).map { it.code }.take(7))
    }

    @Test fun `fault bits are named from the specification`() {
        val f = lines(listOf(DataPoint("fault", "Bitmap", JsonPrimitive(0b101), labels = listOf("ov_cr", "ov_vol", "ov_pwr"))))
        assertEquals("ov cr, ov pwr", f["Faults"])
        assertEquals("code 5", lines(listOf(DataPoint("fault", "Bitmap", JsonPrimitive(1 shl 5))))["Faults"])
    }

    @Test fun `running countdown shows seconds and relay on shows On`() {
        val l = lines(listOf(int("countdown_1", 90, "s"), DataPoint("switch_1", "Boolean", JsonPrimitive(true))))
        assertEquals("90 s", l["Countdown"])
        assertEquals("On", l["Relay"])
    }

    @Test fun `unknown points keep their code as the label`() {
        assertEquals("7 lx", lines(listOf(int("lux_level", 7, "lx")))["lux_level"])
        assertNull(lines(listOf(DataPoint("lux_level", "Integer", kotlinx.serialization.json.JsonNull)))["lux_level"])
    }

    @Test fun `without a specification the value is shown unscaled instead of failing`() {
        assertEquals("2374", lines(listOf(DataPoint("cur_voltage", "Integer", JsonPrimitive(2374))))["Voltage"])
    }
}
