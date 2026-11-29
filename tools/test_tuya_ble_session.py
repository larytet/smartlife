import hashlib
import unittest

from tuya_ble_session import (_B36, uuid_from_advertisement, _cbc, CMD_DEVICE_INFO, CMD_PAIR, CMD_WIFI, Reassembler, Session, chunks, crc16, frame, key12, pair_data, seal,
                              unseal, varint, wifi_data)

KEY11 = bytes.fromhex("000102030405060708090a0b0c0d0e0f")
IV = bytes.fromhex("f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff")
UUID = "0123456789abcdef"
REGION = {"code": "WE-PROD", "pub": 1, "url0": "h3-we.iot-dns.com"}


class SessionTest(unittest.TestCase):
    def test_crc_matches_modbus(self):
        self.assertEqual(0x4B37, crc16(b"123456789"))

    def test_varint(self):
        self.assertEqual(b"\x21", varint(33))
        self.assertEqual(b"\x81\x01", varint(129))

    def test_first_message_layout(self):
        s = Session(KEY11, IV, UUID)
        m = s.device_info_request()
        self.assertEqual(33, len(m))                 # mode + IV + one block
        self.assertEqual(b"\x0b" + IV, m[:17])
        sn, ack, cmd, data, ok = unseal(KEY11, m)
        self.assertEqual((1, 0, CMD_DEVICE_INFO, b"\x00\xf3", True), (sn, ack, cmd, data, ok))

    def test_chunking_round_trips_at_any_size(self):
        message = bytes(range(200))
        for size in (20, 64, 243):
            r, out = Reassembler(), None
            for c in chunks(message, size):
                out = r.feed(c) or out
            self.assertEqual(message, out)

    def test_full_exchange_with_a_simulated_module(self):
        s = Session(KEY11, IV, UUID, rng=lambda n: bytes(range(n)))
        self.assertTrue(s.device_info_request())
        pair_rand = bytes.fromhex("a1b2c3d4e5f6")
        reply = seal(0x0B, KEY11, IV, frame(1, 1, CMD_DEVICE_INFO, bytes(6) + pair_rand + bytes(40)))
        self.assertEqual(pair_rand, s.on_device_info(reply))
        k12 = key12(KEY11, pair_rand)
        self.assertEqual(hashlib.md5(KEY11 + pair_rand).digest(), k12)
        sn, _, cmd, data, ok = unseal(k12, s.pair_request())
        self.assertEqual((2, CMD_PAIR, True), (sn, cmd, ok))
        self.assertEqual(86, len(data)); self.assertEqual(UUID.encode(), data[:16])
        sn, _, cmd, data, ok = unseal(k12, s.wifi_request("HomeNet", "secret pass", "WEabcdefghijkl", REGION))
        self.assertEqual((3, CMD_WIFI, True), (sn, cmd, ok))
        self.assertEqual(b"\x00\x00\x00\x01", data[:4])
        self.assertEqual(wifi_data("HomeNet", "secret pass", "WEabcdefghijkl", REGION), data)


class AdvertisementTest(unittest.TestCase):
    SERVICE = bytes.fromhex("43040010") + b"key7mapd9sdpyyf9"

    def test_plain_uuid(self):
        key = hashlib.md5(self.SERVICE).digest()
        mfg = bytes.fromhex("00000428") + _cbc(key, key, b"0123456789abcdef", decrypt=False)   # flags 0x28: not compressed
        self.assertEqual("0123456789abcdef", uuid_from_advertisement(self.SERVICE, mfg))

    def test_compressed_uuid(self):
        ident = "abcXYZ0189mnopqrstuV"
        raw = bytearray()
        for i in range(5):
            t = [_B36.index(ch) for ch in ident[i * 4:i * 4 + 4]]
            raw += bytes([(t[0] & 63) << 2 | (t[1] >> 4) & 3, (t[1] & 15) << 4 | (t[2] >> 2) & 15, (t[2] & 3) << 6 | (t[3] & 63)])
        raw.append(0xFF)
        key = hashlib.md5(self.SERVICE).digest()
        mfg = bytes.fromhex("00000429") + _cbc(key, key, bytes(raw), decrypt=False)          # flags bit 0 set
        self.assertEqual(ident, uuid_from_advertisement(self.SERVICE, mfg))


if __name__ == "__main__":
    unittest.main()
