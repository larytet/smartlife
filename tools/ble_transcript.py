#!/usr/bin/env python3
"""Prints the documented BLE provisioning transcript (protocols/protocols.md section 2.6) from dummy values. No secrets."""
import struct
from tuya_ble_session import *

KEY11 = bytes.fromhex("000102030405060708090a0b0c0d0e0f")
IV = bytes.fromhex("f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff")
UUID = "0123456789abcdef"
PAIR_RAND = bytes.fromhex("a1b2c3d4e5f6")
REGISTER_KEY = bytes([0x55]) * 16
REGION = {"code": "WE-PROD", "pub": 1, "url0": "h3-we.iot-dns.com"}


# Bytes 30..120 of the module's reply as observed (constants and the public product key; no per-device secret).
TAIL = bytes.fromhex("0000000000000000000000000000000000000000000000040200000000000000000000000000000000000000000000000000000000"
                     "010008012000000000000000106b6579376d617064397364707979663900000203c00100010f")


def device_info_reply():
    d = bytes([0, 0, 4, 8, 0x25, 0]) + PAIR_RAND + bytes(2) + REGISTER_KEY + TAIL
    assert len(d) == 121, len(d)
    return d


def show(n, who, what, plain, sealed, key_name):
    print(f"#### Message {n}: {who}: {what}\nplaintext frame ({len(plain)} bytes): `{plain.hex()}`\nkey: {key_name}\n"
          f"message ({len(sealed)} bytes): `{sealed.hex()}`")
    for c in chunks(sealed, 243):
        print(f"GATT {'write' if who.startswith('phone') else 'notification'} ({len(c)} bytes): `{c.hex()}`")
    print()


iv_dev = lambda i: bytes(range(0x10 * i, 0x10 * i + 16))
s = Session(KEY11, IV, UUID, rng=lambda n: bytes(range(0x20, 0x20 + n)))
m = s.device_info_request()
show(1, "phone", "device info request, cmd 0x0000", frame(1, 0, 0, struct.pack(">H", 243)), m, "key11 (mode 0x0B)")
reply = seal(0x0B, KEY11, iv_dev(1), frame(1, 1, 0, device_info_reply()))
s.on_device_info(reply)
show(2, "module", "device info reply, cmd 0x0000", frame(1, 1, 0, device_info_reply()), reply, "key11 (mode 0x0B)")
print(f"key12 = MD5(key11 || pair_rand) = `{s.key12.hex()}`\n")
p = s.pair_request()
show(3, "phone", "pair request, cmd 0x0001", frame(2, 0, 1, pair_data(UUID)), p, "key12 (mode 0x0C)")
pr = seal(0x0C, s.key12, iv_dev(2), frame(2, 2, 1, b"\x00"))
show(4, "module", "pair reply, cmd 0x0001 (0 = success)", frame(2, 2, 1, b"\x00"), pr, "key12 (mode 0x0C)")
w = s.wifi_request("HomeNet", "correct horse", "WEabcdefghijkl", REGION, "IL")
wd = wifi_data("HomeNet", "correct horse", "WEabcdefghijkl", REGION, "IL")
show(5, "phone", "Wi-Fi credentials, cmd 0x801B", frame(3, 0, 0x801B, wd), w, "key12 (mode 0x0C)")
print("Wi-Fi data as text: `" + wd[4:].decode() + "`\n")
for n, (sn, cmd, data) in enumerate([(3, 0x801F, b'\x00\x00\x00\x04{"type":0,"stage":0,"status":0}'), (4, 0x801C, bytes.fromhex("0000000100")),
                                      (5, 0x001E, b"\x00"), (6, 0x801F, b'\x00\x00\x00\x04{"type":0,"stage":2,"status":0}')], 6):
    fr = frame(sn, 0, cmd, data)
    show(n, "module", f"notification, cmd {cmd:#06x}", fr, seal(0x0C, s.key12, iv_dev(n), fr), "key12 (mode 0x0C)")
