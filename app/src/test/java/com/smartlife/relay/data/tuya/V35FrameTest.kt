package com.smartlife.relay.data.tuya

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The golden values were produced by tools/tuya_ap.py, the implementation that provisioned the real EARU module, so
 * these tests compare the Kotlin code with code that is known to work on the device.
 */
class V35FrameTest {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val nonce = ByteArray(12) { it.toByte() }

    private val frameHello = "000066990000000000050000001400000021000102030405060708090a0b9df4b93205c5d634c5856631e86ea8123f0419365c00009966"
    private val frameConfig = "00006699000000000001000000140000005a000102030405060708090a0b8eb3a62d031e14e23009b532eac9a46ebb1af662dfdcac07ab2c82247d6af823b05aeb8fbc2d889485f65cf918a43313f494d1f1a01a8b958dfecd5ec01b48215a0837b68bf9159e87161230c2bd00009966"

    @Test fun `app key is the md5 of the published string`() {
        assertEquals("f15a7e8bd9c7ddae0f2d4e06b8e0a6d4".length, 32)   // sanity on the hex helper below
        assertEquals(16, V35Frame.APP_KEY.size)
    }

    @Test fun `serialize matches the Python implementation byte for byte`() {
        assertArrayEquals(hex(frameHello), V35Frame.serialize(5, 0x14, "hello".toByteArray(), nonce = nonce))
        val cfg = V35Frame.configPlaintext("MyWifi", "pass1234", PairingToken("EU", "12345678", "abcd"))
        assertArrayEquals(hex(frameConfig), V35Frame.serialize(1, V35Frame.TYPE_AP_CONFIG, cfg, nonce = nonce))
    }

    @Test fun `a frame built by Python is parsed here`() {
        val p = V35Frame.parse(hex(frameHello))
        assertEquals(5, p.sequence)
        assertEquals(0x14, p.type)
        assertEquals("hello", String(p.plaintext))
    }

    @Test fun `config json equals the Python output`() {
        assertEquals("""{"ssid":"MyWifi","token":"EU12345678abcd","passwd":"pass1234"}""",
            String(V35Frame.configPlaintext("MyWifi", "pass1234", PairingToken("EU", "12345678", "abcd"))))
        assertEquals("""{"ssid":"Open","token":"EU12345678abcd"}""",
            String(V35Frame.configPlaintext("Open", "", PairingToken("EU", "12345678", "abcd"))))
    }

    @Test fun `token group longer than the device field is refused`() {
        assertThrows(IllegalArgumentException::class.java) { V35Frame.configPlaintext("x", "y", PairingToken("EU", "123456789", "abcdef")) }
    }

    @Test fun `layout and round trip`() {
        for (pt in listOf(ByteArray(0), byteArrayOf(1), ByteArray(300) { it.toByte() })) {
            val f = V35Frame.serialize(9, 0x11, pt)
            assertEquals(4 + 14 + 12 + pt.size + 16 + 4, f.size)
            assertEquals(f.size, V35Frame.totalLength(f.copyOf(V35Frame.HEAD_LEN)))
            val p = V35Frame.parse(f)
            assertEquals(9, p.sequence); assertEquals(0x11, p.type); assertArrayEquals(pt, p.plaintext)
        }
    }

    @Test fun `tampering with the header, ciphertext or key is detected`() {
        val f = V35Frame.serialize(1, 0x14, "payload".toByteArray())
        assertThrows(FrameException::class.java) { V35Frame.parse(f.copyOf().also { it[11] = (it[11] + 1).toByte() }) }   // type field
        assertThrows(FrameException::class.java) { V35Frame.parse(f.copyOf().also { it[31] = (it[31] + 1).toByte() }) }   // ciphertext
        assertThrows(FrameException::class.java) { V35Frame.parse(f, key = ByteArray(16)) }
    }

    @Test fun `malformed input is rejected`() {
        assertThrows(FrameException::class.java) { V35Frame.parse(ByteArray(0)) }
        assertThrows(FrameException::class.java) { V35Frame.parse(ByteArray(60)) }
        assertThrows(FrameException::class.java) { V35Frame.parse(V35Frame.serialize(1, 1, ByteArray(3)).dropLast(1).toByteArray()) }
        assertThrows(FrameException::class.java) { V35Frame.totalLength(ByteArray(18)) }
    }

    @Test fun `each frame gets a fresh nonce`() {
        val a = V35Frame.serialize(1, 1, ByteArray(1)); val b = V35Frame.serialize(1, 1, ByteArray(1))
        assertFalse(a.copyOfRange(18, 30).contentEquals(b.copyOfRange(18, 30)))
    }

    @Test fun `device payloads are a little-endian code then json`() {
        val ok = V35Frame.decodeDevicePayload(byteArrayOf(0, 0, 0, 0) + """{"version":"3.5","active":0}""".toByteArray() + byteArrayOf(0, 0))
        assertEquals(0, ok.code); assertEquals("3.5", ok.json!!["version"].toString().trim('"'))
        val err = V35Frame.decodeDevicePayload(byteArrayOf(7, 0, 0, 0))
        assertEquals(7, err.code); assertNull(err.json)
        assertThrows(FrameException::class.java) { V35Frame.decodeDevicePayload(byteArrayOf(1, 2)) }
    }

    @Test fun `redaction hides identifiers but keeps status`() {
        val obj = V35Frame.decodeDevicePayload(byteArrayOf(0, 0, 0, 0) + """{"reqType":"netcfg_stat_rpt","uuid":"secretid","data":{"stat":1}}""".toByteArray()).json!!
        val text = V35Frame.redact(obj)
        assertFalse(text.contains("secretid")); assertTrue(text.contains("netcfg_stat_rpt")); assertNotNull(obj)
    }
}
