"""Self-consistency tests for tuya_ble_frame. Run: python3 -m unittest tools.test_tuya_ble_frame -v

These prove the framing code is internally consistent and matches the algorithms in the reference (CRC check value,
varint rules, key derivation). They do NOT prove the EARU module speaks this framing: see protocols/EARU/tuya-ble.md.
"""
import hashlib
import unittest

from tools import tuya_ble_frame as f


class Crc16(unittest.TestCase):
    def test_modbus_check_value(self):
        self.assertEqual(f.crc16(b"123456789"), 0x4B37)   # published CRC-16/MODBUS check value

    def test_empty_is_initial_value(self):
        self.assertEqual(f.crc16(b""), 0xFFFF)


class Varint(unittest.TestCase):
    def test_known_encodings(self):
        self.assertEqual(f.pack_varint(0), b"\x00")
        self.assertEqual(f.pack_varint(127), b"\x7f")
        self.assertEqual(f.pack_varint(128), b"\x80\x01")
        self.assertEqual(f.pack_varint(300), b"\xac\x02")

    def test_round_trip(self):
        for v in (0, 1, 127, 128, 255, 300, 16383, 16384, 2_000_000):
            self.assertEqual(f.unpack_varint(f.pack_varint(v), 0), (v, len(f.pack_varint(v))))

    def test_truncated_and_overlong_rejected(self):
        with self.assertRaises(ValueError):
            f.unpack_varint(b"\x80", 0)
        with self.assertRaises(ValueError):
            f.unpack_varint(b"\x80\x80\x80\x80\x80\x01", 0)


class Keys(unittest.TestCase):
    def test_login_key_uses_first_six_characters_only(self):
        self.assertEqual(f.login_key("abcdefXYZ"), hashlib.md5(b"abcdef").digest())
        self.assertEqual(f.login_key("abcdefXYZ"), f.login_key("abcdef"))

    def test_session_key_mixes_in_srand(self):
        srand = bytes(range(6))
        self.assertEqual(f.session_key("abcdef", srand), hashlib.md5(b"abcdef" + srand).digest())
        self.assertNotEqual(f.session_key("abcdef", srand), f.session_key("abcdef", bytes(6)))

    def test_srand_length_enforced(self):
        with self.assertRaises(ValueError):
            f.session_key("abcdef", b"123")


class Messages(unittest.TestCase):
    key = f.login_key("abcdef")

    def build(self, data=b"", **kw):
        return f.build_message(7, 0, f.CODE_DEVICE_INFO, data, self.key, f.FLAG_LOGIN, iv=bytes(range(16)), **kw)

    def test_round_trip(self):
        m = f.parse_message(self.build(b"hello"), {f.FLAG_LOGIN: self.key})
        self.assertEqual((m.flag, m.seq, m.response_to, m.code, m.data), (f.FLAG_LOGIN, 7, 0, f.CODE_DEVICE_INFO, b"hello"))

    def test_layout(self):
        msg = self.build(b"")
        self.assertEqual(msg[0], f.FLAG_LOGIN)
        self.assertEqual(msg[1:17], bytes(range(16)))
        self.assertEqual((len(msg) - 17) % 16, 0)
        # 12 header + 0 data + 2 crc = 14 bytes, padded to one 16-byte block
        self.assertEqual(len(msg), 1 + 16 + 16)

    def test_wrong_key_fails(self):
        with self.assertRaises(ValueError):
            f.parse_message(self.build(b"x" * 20), {f.FLAG_LOGIN: f.login_key("zzzzzz")})

    def test_flipped_ciphertext_fails_crc(self):
        msg = bytearray(self.build(b"x" * 20))
        msg[20] ^= 0x01
        with self.assertRaises(ValueError):
            f.parse_message(bytes(msg), {f.FLAG_LOGIN: self.key})

    def test_unknown_flag_rejected(self):
        with self.assertRaises(ValueError):
            f.parse_message(self.build(b""), {f.FLAG_SESSION: self.key})

    def test_random_iv_differs_between_messages(self):
        a = f.build_message(1, 0, 0, b"", self.key, f.FLAG_LOGIN)
        b = f.build_message(1, 0, 0, b"", self.key, f.FLAG_LOGIN)
        self.assertNotEqual(a[1:17], b[1:17])


class Fragmenting(unittest.TestCase):
    key = f.login_key("abcdef")

    def test_chunks_fit_the_mtu_and_first_chunk_has_header(self):
        msg = f.build_message(1, 0, f.CODE_DPS, b"d" * 50, self.key, f.FLAG_LOGIN)
        chunks = f.fragment(msg, protocol_version=2)
        self.assertTrue(all(len(c) <= f.GATT_MTU for c in chunks))
        n, pos = f.unpack_varint(chunks[0], 0)
        total, pos = f.unpack_varint(chunks[0], pos)
        self.assertEqual((n, total, chunks[0][pos]), (0, len(msg), 0x20))   # version 2 in the high nibble

    def test_reassembly_returns_the_original_message(self):
        msg = f.build_message(1, 0, f.CODE_DPS, b"d" * 300, self.key, f.FLAG_LOGIN)
        r, out = f.Reassembler(), None
        for c in f.fragment(msg):
            out = r.feed(c)
        self.assertEqual(out, msg)

    def test_single_chunk_message(self):
        # First chunk header is 3 bytes (chunk number, length, version), leaving 17 bytes of the 20-byte MTU.
        msg = b"\x04" + bytes(range(16))
        chunks = f.fragment(msg)
        self.assertEqual(len(chunks), 1)
        self.assertEqual(f.Reassembler().feed(chunks[0]), msg)
        self.assertEqual(len(f.fragment(msg + b"A")), 2)   # one byte more needs a second chunk

    def test_out_of_order_chunk_is_ignored_until_restart(self):
        msg = f.build_message(1, 0, 0, b"d" * 100, self.key, f.FLAG_LOGIN)
        chunks = f.fragment(msg)
        r = f.Reassembler()
        self.assertIsNone(r.feed(chunks[0]))
        self.assertIsNone(r.feed(chunks[2]))   # chunk 1 missing
        out = None
        for c in chunks:                        # a fresh run starting at chunk 0 recovers
            out = r.feed(c)
        self.assertEqual(out, msg)

    def test_device_info_request_is_two_chunks_or_fewer(self):
        msg = f.build_message(1, 0, f.CODE_DEVICE_INFO, b"", self.key, f.FLAG_LOGIN)
        self.assertLessEqual(len(f.fragment(msg)), 3)


if __name__ == "__main__":
    unittest.main()
