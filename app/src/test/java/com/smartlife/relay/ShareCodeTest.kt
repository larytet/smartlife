package com.smartlife.relay

import com.smartlife.relay.domain.ShareCode
import com.smartlife.relay.domain.SharedDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareCodeTest {
    private val dev = SharedDevice("bf1234567890abcdefxyz1", "AbCd1234EfGh5678", "Boiler breaker")

    @Test fun round_trip() = assertEquals(dev, ShareCode.decode(ShareCode.encode(dev)).getOrThrow())

    @Test fun output_is_grouped_and_qr_alphanumeric() {
        val code = ShareCode.encode(dev)
        assertTrue(code.startsWith("SL1-"))
        assertTrue(code.all { it in "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567-1" })
        assertTrue(code.split("-").drop(1).dropLast(1).all { it.length == 5 })
    }

    @Test fun case_spaces_and_line_breaks_are_ignored() {
        val code = ShareCode.encode(dev)
        val messy = code.lowercase().replace("-", " \n ")
        assertEquals(dev, ShareCode.decode(messy).getOrThrow())
        assertEquals(dev, ShareCode.decode("  $code  ").getOrThrow())
    }

    @Test fun look_alike_digits_are_read_as_letters() {
        val code = ShareCode.encode(dev)
        val sneaky = code.replace("-", "").substring(3).replace('O', '0').replace('I', '1').replace('B', '8')
        assertEquals(dev, ShareCode.decode("SL1-$sneaky").getOrThrow())
    }

    @Test fun a_typo_is_reported() {
        val code = ShareCode.encode(dev)
        val i = code.indexOf('-', 10) + 2
        val bad = code.substring(0, i) + (if (code[i] == 'A') 'C' else 'A') + code.substring(i + 1)
        assertTrue(ShareCode.decode(bad).isFailure)
    }

    @Test fun truncated_and_foreign_text_is_rejected() {
        assertTrue(ShareCode.decode(ShareCode.encode(dev).dropLast(8)).isFailure)
        assertTrue(ShareCode.decode("hello world").isFailure)
        assertTrue(ShareCode.decode("").isFailure)
    }

    @Test fun non_ascii_and_long_names_survive() {
        val d = dev.copy(name = "Бойлер ☀ " + "x".repeat(80))
        val back = ShareCode.decode(ShareCode.encode(d)).getOrThrow()
        assertTrue(back.name.startsWith("Бойлер ☀ x"))
        assertEquals(d.id, back.id); assertEquals(d.localKey, back.localKey)
    }
}
