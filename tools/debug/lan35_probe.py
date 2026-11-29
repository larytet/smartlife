#!/usr/bin/env python3
"""Tries the LAN 3.5 session handshake against one device and reports what happens, step by step.

  python3 tools/debug/lan35_probe.py DEVICE_ID DEVICE_IP [--variant N]

Gets the device's local key from the cloud project in tuya.toml (project keys only, no account password). The key is
never printed. Protocol: protocols/EARU/lan-3.5.md.
"""
import argparse
import hashlib
import hmac
import os
import socket
import struct
import sys

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

sys.path.insert(0, os.path.dirname(__file__))
import _cloud  # noqa: E402


def frame(seq: int, cmd: int, payload: bytes, key: bytes, variant: int = 0) -> bytes:
    nonce = os.urandom(12)
    body_len = 12 + len(payload) + 16
    ad = struct.pack(">HIII", 0, seq, cmd, body_len)
    ct = AESGCM(key).encrypt(nonce, payload, ad)
    return b"\x00\x00\x66\x99" + ad + nonce + ct + b"\x00\x00\x99\x66"


def read_frame(sock: socket.socket, key: bytes):
    head = b""
    while len(head) < 18:
        chunk = sock.recv(18 - len(head))
        if not chunk:
            return None, f"connection closed after {len(head)} header bytes"
        head += chunk
    _, seq, cmd, length = struct.unpack(">HIII", head[4:18])
    rest = b""
    while len(rest) < length + 4:
        chunk = sock.recv(length + 4 - len(rest))
        if not chunk:
            return None, "connection closed mid-frame"
        rest += chunk
    nonce, ct = rest[:12], rest[12:length]
    try:
        return (seq, cmd, AESGCM(key).decrypt(nonce, ct, head[4:18])), None
    except Exception as e:  # noqa: BLE001
        return None, f"could not decrypt the device's frame ({type(e).__name__})"


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("device_id")
    p.add_argument("ip")
    p.add_argument("--port", type=int, default=6668)
    a = p.parse_args()

    api = _cloud.connect()
    dev = next((d for d in _cloud.devices(api) if d["id"] == a.device_id), None)
    if not dev or not dev.get("local_key"):
        sys.exit("device not found in the cloud project, or no local key returned")
    key = dev["local_key"].encode()
    print(f"local key length {len(key)}; device online per cloud: {dev.get('online')}")

    s = socket.create_connection((a.ip, a.port), timeout=5)
    s.settimeout(5)
    rand_a = os.urandom(16)
    s.sendall(frame(1, 0x03, rand_a, key))
    print("sent 0x03 start frame, waiting for the device...")
    got, err = read_frame(s, key)
    if err:
        print("RESULT:", err)
        return
    seq, cmd, pt = got
    print(f"device answered: cmd=0x{cmd:02x} plaintext length={len(pt)}")
    if len(pt) == 52:
        pt = pt[4:]
    rand_b, proof = pt[:16], pt[16:48]
    ok = hmac.compare_digest(proof, hmac.new(key, rand_a, hashlib.sha256).digest())
    print("device proved it knows the key:", ok)
    if not ok:
        return
    s.sendall(frame(2, 0x05, hmac.new(key, rand_b, hashlib.sha256).digest(), key))
    x = bytes(x ^ y for x, y in zip(rand_a, rand_b))
    session = AESGCM(key).encrypt(rand_a[:12], x, None)[:16]
    s.sendall(frame(3, 0x10, b'{"gwId":"%s","devId":"%s"}' % (a.device_id.encode(), a.device_id.encode()), session))
    got, err = read_frame(s, session)
    if err:
        print("RESULT after finish:", err)
        return
    print("status reply cmd=0x%02x: %s" % (got[1], got[2][:200]))


if __name__ == "__main__":
    main()
