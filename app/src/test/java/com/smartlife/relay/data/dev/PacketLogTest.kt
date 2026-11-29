package com.smartlife.relay.data.dev

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PacketLogTest {
    @Before fun fresh() { PacketLog.restore(false); PacketLog.clear(); PacketLog.persist = {}; PacketLog.sink = {} }
    @After fun off() { PacketLog.restore(false); PacketLog.clear() }

    @Test fun it_is_off_by_default_and_records_nothing_while_off() {
        assertFalse(PacketLog.enabled.value)
        PacketLog.record(true, "1.2.3.4", 0x10, 1, 40, "{}".toByteArray())
        PacketLog.note("hello")
        assertTrue(PacketLog.entries.value.isEmpty())
    }

    @Test fun when_on_it_records_direction_type_and_payload() {
        PacketLog.setEnabled(true)
        PacketLog.record(true, "192.168.1.5", 0x0d, 7, 90, """{"dps":{"1":true}}""".toByteArray())
        val line = PacketLog.entries.value.single().text
        assertTrue(line.startsWith("-> 192.168.1.5 type=0xd seq=7 bytes=90"))
        assertTrue(line.contains(""""dps":{"1":true}"""))
    }

    @Test fun secrets_are_masked() {
        val text = PacketLog.describe("""{"ssid":"HomeNet","passwd":"hunter2","token":"EU12345678abcd","dps":{"1":true}}""".toByteArray())
        assertFalse(text.contains("HomeNet")); assertFalse(text.contains("hunter2")); assertFalse(text.contains("12345678"))
        assertTrue(text.contains(""""dps":{"1":true}"""))
    }

    @Test fun a_device_return_code_prefix_is_skipped_and_binary_becomes_hex() {
        assertTrue(PacketLog.describe(byteArrayOf(0, 0, 0, 0) + """{"a":1}""".toByteArray()).contains("""{"a":1}"""))
        assertTrue(PacketLog.describe(ByteArray(20) { it.toByte() }).startsWith("hex "))
    }

    @Test fun the_log_keeps_only_the_latest_entries_and_the_switch_is_remembered() {
        var saved: Boolean? = null
        PacketLog.persist = { saved = it }
        PacketLog.setEnabled(true)
        assertEquals(true, saved)
        repeat(400) { PacketLog.note("n$it") }
        assertEquals(300, PacketLog.entries.value.size)
        assertEquals("n399", PacketLog.entries.value.last().text)
    }
}
