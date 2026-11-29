package com.smartlife.relay.data.tuyaapp.ble

import com.smartlife.relay.data.tuyaapp.hex
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

/**
 * The expected messages below were produced by tools/tuya_ble_session.py (protocols/protocols.md section 2.6) from the same dummy
 * keys. Python and Kotlin must agree byte for byte; the Python side was checked against a real pairing.
 */
class TuyaBleProtocolTest {
    private fun b(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private val key11 = b("000102030405060708090a0b0c0d0e0f")
    private val iv = b("f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff")
    private val uuid = "0123456789abcdef"
    private val region = buildJsonObject { put("url0", "h3-we.iot-dns.com"); put("code", "WE-PROD"); put("pub", 1) }
    private val fixedIv = { ByteArray(16) { (0x20 + it).toByte() } }

    @Test fun crc_is_modbus() = assertEquals(0x4B37, TuyaBle.crc16("123456789".toByteArray()))

    @Test fun varints() {
        assertEquals("21", TuyaBle.varint(33).hex()); assertEquals("8101", TuyaBle.varint(129).hex())
        assertEquals(129 to 2, TuyaBle.readVarint(b("8101"), 0))
    }

    @Test fun first_message_matches_python() {
        val s = TuyaBle.Session(key11, iv, uuid, ivSource = fixedIv)
        assertEquals("0bf0f1f2f3f4f5f6f7f8f9fafbfcfdfeffe425d923cd811ee1afbfaec9d6532185", s.deviceInfoRequest(243).hex())
    }

    @Test fun key12_pair_and_wifi_messages_match_python() {
        val s = TuyaBle.Session(key11, iv, uuid, ivSource = fixedIv)
        s.deviceInfoRequest(243)
        val reply = TuyaBle.seal(TuyaBle.MODE_KEY11, key11, ByteArray(16) { (0x10 + it).toByte() },
            TuyaBle.frame(1, 1, TuyaBle.CMD_DEVICE_INFO, ByteArray(6) + b("a1b2c3d4e5f6") + ByteArray(40)))
        assertEquals("a1b2c3d4e5f6", s.onDeviceInfo(reply).hex())
        assertEquals("b7fe422ae30f23d7c2ba8220a09fccd0", s.key12!!.hex())
        assertEquals("0c202122232425262728292a2b2c2d2e2f8524def124c8b1704bca2361ba0c1b995116c1889cc893d61919889defdb0a5ee6488610765c57bc51c130fe43c4b4a4b0113d9989dc5fc0abefa8aedc6dfb011b49df85a296e5851656bacbfaad66695d41e0409a78e3c26b3307becc454dfcdba9d361cfb9073f6c23a52031ed6c18", s.pairRequest().hex())
        assertEquals("0c202122232425262728292a2b2c2d2e2f6efeb506f8979453811b5bb45a3d3b83772c3d58b280d64eaec64022e15b85ca1ea4003a170cd7718da7a99527ca6cd311a764dd5a8c5641ed28bda54ca88fe949907f1ff3c902ab8cc275e7e8fefc1751bd421de57ded75e6e098239345c35b3a01cfc3d1d8dd01a8587092f5a7b1f63fea1d561ef65146a4cb10d0f0708435b998fa585d3aad03552c3bfa3ce63c25ce932ff03556cbfe9b05f20830675992f2f3b1efef730b34b4fcec1fb13e1e80", s.wifiRequest("HomeNet", "correct horse", "WEabcdefghijkl", region, "IL").hex())
    }

    @Test fun wifi_json_is_compact_with_sorted_keys() {
        val d = TuyaBle.wifiData("HomeNet", "pw", "WEtoken", region, "IL")
        assertEquals("00000001", d.copyOfRange(0, 4).hex())
        assertEquals("""{"ccode":"IL","mac":"","pwd":"pw","reg":{"code":"WE-PROD","pub":1,"url0":"h3-we.iot-dns.com"},"ssid":"HomeNet","token":"WEtoken"}""", String(d, 4, d.size - 4))
    }

    @Test fun pair_data_layout() {
        val d = TuyaBle.pairData(uuid)
        assertEquals(86, d.size); assertEquals(uuid, String(d, 0, 16))
        assertEquals(listOf(45, 82, 83), d.indices.filter { it >= 16 && d[it].toInt() != 0 })
    }

    @Test fun chunks_round_trip_at_any_size() {
        val message = ByteArray(200) { it.toByte() }
        for (size in listOf(20, 64, 243)) {
            val r = TuyaBle.Reassembler(); var out: ByteArray? = null
            for (c in TuyaBle.chunks(message, size)) { assertTrue(c.size <= size); r.feed(c)?.let { out = it } }
            assertArrayEquals(message, out)
        }
    }

    @Test fun a_tampered_message_fails_its_crc() {
        val m = TuyaBle.seal(TuyaBle.MODE_KEY12, key11, iv, TuyaBle.frame(1, 0, 1, byteArrayOf(1, 2, 3)))
        m[20] = (m[20].toInt() xor 1).toByte()
        assertTrue(!TuyaBle.unseal(key11, m).crcOk)
    }

    @Test fun uuid_comes_from_the_advertisement() {
        assertEquals("0123456789abcdef", TuyaBle.uuidFromAdvertisement(b("430400106b6579376d6170643973647079796639"), b("00000428edd65aae87e0b23a95afa5363013201c")))
    }

    @Test fun compressed_uuid_is_unpacked() {
        val ident = "abcXYZ0189mnopqrstuV"
        val alphabet = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        val raw = ArrayList<Byte>()
        for (i in 0 until 5) {
            val t = (0 until 4).map { alphabet.indexOf(ident[i * 4 + it]) }
            raw += (((t[0] and 63) shl 2) or ((t[1] shr 4) and 3)).toByte(); raw += (((t[1] and 15) shl 4) or ((t[2] shr 2) and 15)).toByte()
            raw += (((t[2] and 3) shl 6) or (t[3] and 63)).toByte()
        }
        raw += 0xFF.toByte()
        val service = b("430400106b6579376d6170643973647079796639")
        val key = java.security.MessageDigest.getInstance("MD5").digest(service)
        val c = javax.crypto.Cipher.getInstance("AES/CBC/NoPadding").apply { init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"), javax.crypto.spec.IvParameterSpec(key)) }
        assertEquals(ident, TuyaBle.uuidFromAdvertisement(service, b("00000429") + c.doFinal(raw.toByteArray())))
    }

    @Test fun random_ivs_differ() {
        val s = TuyaBle.Session(key11, iv, uuid, SecureRandom())
        s.deviceInfoRequest(243); s.onDeviceInfo(TuyaBle.seal(TuyaBle.MODE_KEY11, key11, iv, TuyaBle.frame(1, 1, 0, ByteArray(46))))
        assertNotNull(s.pairRequest()); assertTrue(!s.pairRequest().copyOfRange(1, 17).contentEquals(s.pairRequest().copyOfRange(1, 17)))
    }
}
