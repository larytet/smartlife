package com.smartlife.relay.data.tuya

import com.smartlife.relay.domain.ReportItem
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.util.Locale

/** One reported data point plus what the device's specification says about it. */
data class DataPoint(
    val code: String,
    val type: String,
    val value: JsonElement,
    val unit: String? = null,
    val scale: Int = 0,
    val labels: List<String> = emptyList(),
)

/**
 * Turns raw data points into display lines using the device's own specification (type, unit, scale). Calibration
 * coefficients, raw blobs and empty strings are hidden; a meter's readings come first.
 */
object ReportFormatter {
    private val names = mapOf(
        "switch" to "Relay", "switch_1" to "Relay", "cur_power" to "Power", "cur_voltage" to "Voltage",
        "cur_current" to "Current", "add_ele" to "Energy used", "temp_value" to "Temperature", "fault" to "Faults",
        "relay_status" to "After a power cut", "light_mode" to "Indicator light mode", "countdown_1" to "Countdown",
    )
    private val order = listOf("switch", "switch_1", "cur_power", "cur_voltage", "cur_current", "add_ele", "temp_value", "fault",
        "relay_status", "light_mode", "countdown_1")
    private val unitOverride = mapOf("add_ele" to "kWh")
    private val hidden = Regex(".*_coe$|^test_bit$")

    fun format(points: List<DataPoint>): List<ReportItem> =
        points.filterNot { it.type.equals("Raw", true) || hidden.matches(it.code) }
            .sortedBy { order.indexOf(it.code).let { i -> if (i < 0) Int.MAX_VALUE else i } }
            .mapNotNull { p -> text(p)?.let { ReportItem(p.code, names[p.code] ?: p.code, it) } }

    private fun text(p: DataPoint): String? {
        val v = p.value
        if (v is JsonNull) return null
        val prim = v as? JsonPrimitive ?: return null
        return when {
            p.code == "relay_status" -> when (prim.contentOrNull) {
                "power_off" -> "Stays off"
                "power_on" -> "Turns on"
                "last" -> "Restores its last state"
                else -> prim.contentOrNull
            }
            p.type.equals("Boolean", true) -> if (prim.booleanOrNull == true) "On" else "Off"
            p.type.equals("Bitmap", true) -> bitmap(p, prim.longOrNull ?: 0)
            p.code == "countdown_1" && prim.longOrNull == 0L -> "Off"
            p.type.equals("Integer", true) -> number(p, prim)
            else -> prim.contentOrNull?.takeIf { it.isNotBlank() }
        }
    }

    private fun number(p: DataPoint, prim: JsonPrimitive): String? {
        val raw = prim.doubleOrNull ?: return prim.contentOrNull
        val scaled = raw / Math.pow(10.0, p.scale.toDouble())
        val text = if (p.scale > 0) String.format(Locale.US, "%.${p.scale}f", scaled) else prim.longOrNull?.toString() ?: scaled.toString()
        val unit = unitOverride[p.code] ?: p.unit
        return if (unit.isNullOrBlank()) text else "$text $unit"
    }

    private fun bitmap(p: DataPoint, bits: Long): String {
        if (bits == 0L) return "None"
        val set = (0 until 63).filter { bits and (1L shl it) != 0L }
        return set.joinToString(", ") { p.labels.getOrNull(it)?.replace('_', ' ') ?: "code $it" }
    }
}
