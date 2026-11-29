package com.smartlife.relay.data.shared

import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Manual check of the Kotlin LAN client against a real relay on this network. Skipped unless the variables are set:
 * LAN_PROBE_ID, LAN_PROBE_IP, LAN_PROBE_KEY (the key is never printed). See tools/debug/lan35_probe.py for the Python twin.
 */
class RealDeviceProbeTest {
    @Test fun handshake_and_status_against_a_real_relay() {
        val id = System.getenv("LAN_PROBE_ID"); val ip = System.getenv("LAN_PROBE_IP"); val key = System.getenv("LAN_PROBE_KEY")
        assumeTrue("set LAN_PROBE_ID, LAN_PROBE_IP and LAN_PROBE_KEY to run", id != null && ip != null && key != null)
        Lan35.Link.open(ip, key).use { link -> println("PROBE status dps: " + link.status(id).keys.sorted()) }
    }
}
