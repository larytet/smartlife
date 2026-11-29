package com.smartlife.relay

import com.smartlife.relay.domain.DeviceTimer
import com.smartlife.relay.domain.TimerKind
import com.smartlife.relay.ui.theme.Palette
import com.smartlife.relay.ui.theme.Tokens
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class TokensAndTimersTest {

    // ---- U4: Palette must match theme/tokens.json ----
    private val tokens: JsonObject = Json.parseToJsonElement(File("../theme/tokens.json").readText()).jsonObject

    private fun argb(hex: String): Long {
        val h = hex.removePrefix("#")
        return when (h.length) {
            6 -> 0xFF000000L or h.toLong(16)
            8 -> h.toLong(16)   // Android order: #AARRGGBB
            else -> error("Unsupported color $hex")
        }
    }

    private fun check(section: String, p: Palette) {
        val values = mapOf(
            "primary" to p.primary, "primaryPressed" to p.primaryPressed, "onPrimary" to p.onPrimary,
            "background" to p.background, "surface" to p.surface, "textPrimary" to p.textPrimary,
            "textSecondary" to p.textSecondary, "textHint" to p.textHint, "disabled" to p.disabled,
            "danger" to p.danger, "warning" to p.warning,
        )
        val json = tokens[section]!!.jsonObject
        var checked = 0
        for ((name, expected) in values) {
            val raw = json[name]?.jsonPrimitive?.content ?: continue   // dark has no text colors in tokens.json
            assertEquals("$section.$name", argb(raw), expected); checked++
        }
        assertEquals("tokens in $section", json.keys.filter { it in values.keys }.size, checked)
    }

    @Test fun `light palette matches tokens json`() = check("light", Tokens.light)
    @Test fun `dark palette matches tokens json where the json defines a value`() = check("dark", Tokens.dark)

    // ---- U5: timer validation ----
    private fun timer(kind: TimerKind, seconds: Int = 60, minute: Int = 480, mask: Int = 1) =
        DeviceTimer("t", "d", kind, turnOn = true, seconds = seconds, minuteOfDay = minute, weekdayMask = mask)

    @Test fun `countdown bounds`() {
        assertNull(timer(TimerKind.COUNTDOWN, seconds = 1).validate())
        assertNull(timer(TimerKind.COUNTDOWN, seconds = 86_400).validate())
        assertNotNull(timer(TimerKind.COUNTDOWN, seconds = 0).validate())
        assertNotNull(timer(TimerKind.COUNTDOWN, seconds = 86_401).validate())
    }

    @Test fun `daily time of day bounds`() {
        assertNull(timer(TimerKind.DAILY, minute = 0).validate())
        assertNull(timer(TimerKind.DAILY, minute = 1439).validate())
        assertNotNull(timer(TimerKind.DAILY, minute = 1440).validate())
        assertNotNull(timer(TimerKind.DAILY, minute = -1).validate())
    }

    @Test fun `weekly needs at least one weekday`() {
        assertNotNull(timer(TimerKind.WEEKLY, mask = 0).validate())
        assertNotNull(timer(TimerKind.WEEKLY, mask = 0x80).validate())   // bit 7 is not a weekday
        assertNull(timer(TimerKind.WEEKLY, mask = 0b1000000).validate())
        assertNull(timer(TimerKind.WEEKLY, mask = 0x7F).validate())
    }
}
