package com.smartlife.relay.data.tuya

import kotlinx.serialization.json.JsonElement

/**
 * Data point numbers of the EARU metering breaker (Tuya product aqzzdswzlecsgtqf, category dlq). The device reports numbers
 * over the local network; the names, units and scales come from Tuya's cloud specification (v1.1), read on 2026-11-29 and
 * kept here so the status page needs no cloud account.
 */
object MeterBreakerSpec {
    private val faults = listOf("ov_cr", "ov_vol", "ov_pwr", "ls_cr", "ls_vol", "ls_pow", "short_circuit_alarm", "overload_alarm",
        "leakagecurr_alarm", "self_test_alarm", "high_temp", "unbalance_alarm", "miss_phase_alarm")

    private class Spec(val code: String, val type: String, val unit: String? = null, val scale: Int = 0, val labels: List<String> = emptyList())

    private val specs = mapOf(
        1 to Spec("switch", "Boolean"), 9 to Spec("countdown_1", "Integer", "s"), 17 to Spec("add_ele", "Integer", scale = 3),
        18 to Spec("cur_current", "Integer", "mA"), 19 to Spec("cur_power", "Integer", "W", 1), 20 to Spec("cur_voltage", "Integer", "V", 1),
        21 to Spec("test_bit", "Integer"), 22 to Spec("voltage_coe", "Integer"), 23 to Spec("electric_coe", "Integer"),
        24 to Spec("power_coe", "Integer"), 25 to Spec("electricity_coe", "Integer"), 26 to Spec("fault", "Bitmap", labels = faults),
        38 to Spec("relay_status", "Enum"), 40 to Spec("light_mode", "Enum"), 42 to Spec("cycle_time", "String"),
        47 to Spec("temp_value", "Integer", "℃"), 48 to Spec("alarm_set_1", "Raw"), 49 to Spec("alarm_set_2", "Raw"),
    )

    /** The device is told apart by its readings: current, power and voltage together are this meter's numbers 18 to 20. */
    fun matches(dps: Map<String, JsonElement>) = listOf("18", "19", "20").all(dps::containsKey)

    /** Data points with known names; numbers outside the specification are left out for the caller to show as they are. */
    fun points(dps: Map<String, JsonElement>): List<DataPoint> = dps.mapNotNull { (k, v) ->
        specs[k.toIntOrNull()]?.let { DataPoint(it.code, it.type, v, it.unit, it.scale, it.labels) }
    }

    fun known(key: String) = specs.containsKey(key.toIntOrNull())
}
