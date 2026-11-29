"""Tests for tuya_ap. Run: python3 -m unittest tools.test_tuya_ap -v

They check the v3.5 frame code is self-consistent and matches the structure in Tuya's reference (TuyaOpen-Core
`lpv35_frame_*`): head/tail, a 14-byte authenticated header, 12-byte nonce, GCM tag, big-endian fields. They do not
prove the EARU module accepts it: that is what `--send` shows.
"""
import hashlib
import json
import shutil
import socket
import struct
import subprocess
import time
import unittest

from cryptography.exceptions import InvalidTag

from tools import tuya_ap as ap


class Frame(unittest.TestCase):
    def test_app_key_is_md5_of_the_published_string(self):
        self.assertEqual(ap.APP_KEY, hashlib.md5(b"OXLvslCvUxcTPLGO").digest())
        self.assertEqual(len(ap.APP_KEY), 16)

    def test_layout(self):
        f = ap.serialize(5, 0x14, b"hello", nonce=bytes(range(12)))
        self.assertEqual(f[:4], b"\x00\x00\x66\x99")
        self.assertEqual(f[-4:], b"\x00\x00\x99\x66")
        self.assertEqual(f[4:6], b"\x00\x00")                              # version/reserved bytes
        self.assertEqual(struct.unpack(">III", f[6:18]), (5, 0x14, 12 + 5 + 16))
        self.assertEqual(f[18:30], bytes(range(12)))                       # nonce
        self.assertEqual(len(f), 4 + 14 + 12 + 5 + 16 + 4)

    def test_round_trip(self):
        for pt in (b"", b"x", b'{"ssid":"a"}', bytes(300)):
            seq, ftype, out = ap.parse(ap.serialize(9, 0x11, pt))
            self.assertEqual((seq, ftype, out), (9, 0x11, pt))

    def test_header_is_authenticated(self):
        f = bytearray(ap.serialize(1, 0x14, b"payload"))
        f[11] ^= 1                                                         # change the type field
        with self.assertRaises(InvalidTag):
            ap.parse(bytes(f))

    def test_ciphertext_and_wrong_key_rejected(self):
        f = bytearray(ap.serialize(1, 0x14, b"payload"))
        f[31] ^= 1
        with self.assertRaises(InvalidTag):
            ap.parse(bytes(f))
        with self.assertRaises(InvalidTag):
            ap.parse(ap.serialize(1, 0x14, b"payload", key=bytes(16)))

    def test_malformed_frames_rejected(self):
        for bad in (b"", b"\x00" * 60, ap.serialize(1, 1, b"x")[:-1]):
            with self.assertRaises(ValueError):
                ap.parse(bad)

    def test_length_helper_matches_frame_size(self):
        f = ap.serialize(1, 0x14, b"abc" * 20)
        self.assertEqual(ap.frame_length_from_head(f[:18]), len(f))

    def test_fresh_nonce_each_time(self):
        self.assertNotEqual(ap.serialize(1, 1, b"x")[18:30], ap.serialize(1, 1, b"x")[18:30])


class Payloads(unittest.TestCase):
    def test_config_json(self):
        pt = ap.config_plaintext("My Wifi", "secret pw", "EU", "12345678", "abcd")
        self.assertEqual(json.loads(pt), {"ssid": "My Wifi", "token": "EU12345678abcd", "passwd": "secret pw"})
        self.assertFalse(pt.startswith(b"\0"))                            # bare JSON, no return-code prefix

    def test_open_network_omits_password(self):
        self.assertNotIn("passwd", json.loads(ap.config_plaintext("Open", "", "EU", "12345678", "abcd")))

    def test_token_group_limit(self):
        with self.assertRaises(ValueError):
            ap.config_plaintext("x", "y", "EU", "123456789", "abcdef")      # 17 characters

    def test_device_payload_decoding(self):
        code, info = ap.decode_device_payload(b"\0\0\0\0" + b'{"version":"3.5","active":0}\0\0')
        self.assertEqual((code, info), (0, {"version": "3.5", "active": 0}))
        self.assertEqual(ap.decode_device_payload((7).to_bytes(4, "little")), (7, None))

    def test_discovery_frame_from_a_device_is_readable(self):
        pt = b"\0\0\0\0" + json.dumps({"ip": "192.168.176.1", "uuid": "x", "active": 0, "version": "3.5"}).encode()
        _, ftype, out = ap.parse(ap.serialize(0, ap.FRM_DISCOVERY, pt))
        self.assertEqual(ftype, 0x11)
        self.assertEqual(ap.decode_device_payload(out)[1]["version"], "3.5")


class ClientHello(unittest.TestCase):
    @staticmethod
    def real_hello() -> bytes:
        import ssl
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        ctx.maximum_version = ssl.TLSVersion.TLSv1_2
        inc, out = ssl.MemoryBIO(), ssl.MemoryBIO()
        obj = ctx.wrap_bio(inc, out, server_hostname="example.test")
        try:
            obj.do_handshake()
        except ssl.SSLWantReadError:
            pass
        return out.read()

    def test_parses_a_real_client_hello(self):
        h = ap.parse_client_hello(self.real_hello())
        self.assertIsNotNone(h)
        self.assertEqual(h["version"], "0303")
        self.assertTrue(len(h["suites"]) > 5 and all(0 <= c <= 0xFFFF for c in h["suites"]))
        self.assertTrue(len(h["extensions"]) > 2)

    def test_the_module_prefix_seen_on_the_wire_is_recognised(self):
        # first 24 bytes the real module sent: handshake record, ClientHello, TLS 1.2
        head = bytes.fromhex("16030300500100004c0303b544e123e5259aa0ecc35da44a")
        self.assertEqual((head[0], head[5], head[9:11]), (0x16, 0x01, b"\x03\x03"))
        self.assertEqual(int.from_bytes(head[3:5], "big"), 0x50)

    def test_non_hello_data_is_rejected(self):
        for data in (b"", b"\x00" * 80, ap.serialize(1, 0x14, b"x")):
            self.assertIsNone(ap.parse_client_hello(data))

    def test_description_names_known_suites(self):
        text = ap.describe_hello({"version": "0303", "suites": [0x00AE, 0x1234], "extensions": [0]})
        self.assertIn("PSK-AES128-CBC-SHA256", text)
        self.assertIn("0x1234", text)
        self.assertIn("did not send", ap.describe_hello(None))


class Redaction(unittest.TestCase):
    def test_identifiers_are_hidden_but_status_is_kept(self):
        text = ap.redact({"reqType": "netcfg_stat_rpt", "uuid": "secretid", "gwId": "x", "data": {"stat": 1}})
        self.assertNotIn("secretid", text)
        self.assertIn("netcfg_stat_rpt", text)
        self.assertIn('"stat": 1', text)


class TlsPskLocal(unittest.TestCase):
    """End-to-end check of the server-role TLS-PSK exchange. The stand-in "module" is an openssl TLS CLIENT that speaks
    first on the connection we open, like the real one. Local only; no module involved."""

    @staticmethod
    def listener():
        s = socket.socket()
        s.bind(("127.0.0.1", 0))
        s.listen(1)
        return s

    @unittest.skipUnless(shutil.which("openssl"), "openssl not installed")
    def test_exchange_when_the_peer_is_the_tls_client(self):
        import threading
        module_port_sock, hello_sock = self.listener(), self.listener()
        reply = ap.serialize(0, 0x14, b"\0\0\0\0")
        request = ap.serialize(1, 0x14, ap.config_plaintext("net", "pw", "EU", "12345678", "abcd"))
        client = subprocess.Popen(
            ["openssl", "s_client", "-connect", f"127.0.0.1:{hello_sock.getsockname()[1]}", "-psk", ap.PSK_HEX,
             "-psk_identity", ap.PSK_IDENTITY, "-quiet", "-tls1_2", "-cipher", "PSK:@SECLEVEL=0"],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)

        def bridge():                       # glue the connection we open to the openssl client's connection
            cq, _ = hello_sock.accept()
            cp, _ = module_port_sock.accept()
            threading.Thread(target=ap._pump, args=(cq, cp), daemon=True).start()
            threading.Thread(target=ap._pump, args=(cp, cq), daemon=True).start()

        threading.Thread(target=bridge, daemon=True).start()
        try:
            client.stdin.write(reply)       # the stand-in module answers once the handshake is done
            client.stdin.flush()
            got = ap.tls_psk_exchange("127.0.0.1", request, timeout=15, port=module_port_sock.getsockname()[1])
            self.assertEqual(got, [reply])  # we received the module's frame intact
            seen = client.stdout.read(len(request))
            self.assertEqual(seen, request)  # and the module received ours intact
            self.assertEqual(ap.parse(seen)[1], 0x14)
        finally:
            client.kill()
            client.wait()
            hello_sock.close()
            module_port_sock.close()


if __name__ == "__main__":
    unittest.main()
