"""Tests for tuya_ez. Run: python3 -m unittest tools.test_tuya_ez -v

These check the encoder against the structure of the reference scheme (header, sequence numbers, ranges, lengths,
checksums, the fixed multicast key). They are NOT a byte-for-byte comparison with another implementation and do not
prove a module will accept the packets: that is what the first real --send shows.
"""
import unittest
import zlib

from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

from tools import tuya_ez as ez


class Checksums(unittest.TestCase):
    def test_crc32_check_value(self):
        self.assertEqual(ez.crc32(b"123456789"), 0xCBF43926)   # published CRC-32 check value
        self.assertEqual(ez.crc32(b"abc"), zlib.crc32(b"abc"))

    def test_crc8_basics(self):
        self.assertEqual(ez.crc8([]), 0)
        self.assertEqual(ez.crc8([0]), 0)
        self.assertTrue(all(0 <= ez.crc8([b, 7, 9]) <= 255 for b in range(256)))
        self.assertNotEqual(ez.crc8([1, 2, 3]), ez.crc8([1, 2, 4]))   # detects a changed byte


class Broadcast(unittest.TestCase):
    def body(self, pw=b"pass1234", ssid=b"MyWifi", tg=b"EUabcd1234wxyz"):
        return ez.encode_broadcast_body(pw, ssid, tg)

    def test_header_code_ranges(self):
        e = self.body()
        self.assertTrue(16 <= e[0] < 32 and 32 <= e[1] < 48 and 48 <= e[2] < 64 and 64 <= e[3] < 80)

    def test_header_carries_payload_length_and_its_crc(self):
        pw, ssid, tg = b"pass1234", b"MyWifi", b"EUabcd1234wxyz"
        n = 1 + len(pw) + 1 + len(tg) + len(ssid)
        e = ez.encode_broadcast_body(pw, ssid, tg)
        self.assertEqual(((e[0] & 0xF) << 4) | (e[1] & 0xF), n)
        self.assertEqual(((e[2] & 0xF) << 4) | (e[3] & 0xF), ez.crc8([n]))

    def test_groups_recover_the_original_bytes(self):
        pw, ssid, tg = b"pass1234", b"MyWifi", b"EUabcd1234wxyz"
        payload = bytes([len(pw), *pw, len(tg), *tg, *ssid])
        e = ez.encode_broadcast_body(pw, ssid, tg)
        out, i, seq = bytearray(), 4, 0
        while len(out) < len(payload):
            crc_code, seq_code = e[i], e[i + 1]
            self.assertTrue(crc_code >= 128 and seq_code == (seq | 128))
            chunk = [v - 256 for v in e[i + 2:i + 6] if v >= 256][: len(payload) - len(out)]
            group = [seq, *chunk] + [0] * (5 - 1 - len(chunk))
            self.assertEqual(crc_code & 0x7F, ez.crc8(group) & 0x7F)   # per-group CRC matches
            out += bytes(chunk)
            i += 2 + len(chunk)
            seq += 1
        self.assertEqual(bytes(out), payload)

    def test_data_codes_are_packet_lengths_in_the_256_range(self):
        e = self.body()
        self.assertTrue(all(16 <= v < 512 for v in e))
        self.assertEqual(self.body(), self.body())    # deterministic

    def test_utf8_ssid_is_sent_as_bytes(self):
        e = ez.encode_broadcast_body(b"x", "שלום".encode(), b"EUtoken000secr")
        self.assertTrue(all(v < 512 for v in e))


class Multicast(unittest.TestCase):
    def test_head_spells_TYST01(self):
        self.assertEqual(ez.MULTICAST_HEAD, ["226.120.89.84", "226.121.84.83", "226.122.49.48"])

    def test_bytes_to_ips_pairs_bytes_and_pads_odd_length(self):
        self.assertEqual(ez.bytes_to_ips([1, 2, 3], 10), ["226.10.2.1", "226.11.0.3"])

    def test_body_sections_start_at_64_0_and_32(self):
        mc = ez.encode_multicast_body(b"pw", b"ssid", b"EUtok12345678")
        seqs = [int(ip.split(".")[1]) for ip in mc]
        self.assertEqual(seqs[0], 64)
        self.assertIn(0, seqs)
        self.assertIn(32, seqs)
        self.assertTrue(all(0 <= int(o) <= 255 for ip in mc for o in ip.split(".")[1:]))

    def test_password_is_aes_ecb_encrypted_with_the_fixed_key(self):
        r = ez._encode_password(b"hunter2")
        self.assertEqual(r[:2], [7, 7])
        self.assertEqual(bytes(r[2:6]), ez.crc32(b"hunter2").to_bytes(4, "little"))
        cipher = bytes(r[6:])
        self.assertEqual(len(cipher), 16)
        d = Cipher(algorithms.AES(ez.MULTICAST_KEY), modes.ECB()).decryptor()
        self.assertEqual(d.update(cipher) + d.finalize(), b"hunter2" + b"\0" * 9)

    def test_empty_and_block_aligned_passwords(self):
        self.assertEqual(ez._encode_password(b"")[6:], [])
        self.assertEqual(len(ez._encode_password(b"x" * 16)[6:]), 16)
        self.assertEqual(len(ez._encode_password(b"x" * 17)[6:]), 32)


class Build(unittest.TestCase):
    def test_build_combines_region_token_secret(self):
        bc, mc = ez.build("pw", "ssid", "EU", "12345678", "abcd")
        self.assertEqual(bc, ez.encode_broadcast_body(b"pw", b"ssid", b"EU12345678abcd"))
        self.assertEqual(mc, ez.encode_multicast_body(b"pw", b"ssid", b"EU12345678abcd"))


if __name__ == "__main__":
    unittest.main()
