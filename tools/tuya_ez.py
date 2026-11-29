#!/usr/bin/env python3
"""Tuya "EZ" (SmartConfig) Wi-Fi provisioning sender: tells a module in EZ mode which Wi-Fi to join and gives it the
cloud pairing token, without the Tuya app. See protocols/EARU/ez-mode.md.

How it works: the module listens passively on 2.4 GHz. This tool sends UDP broadcast packets whose LENGTHS encode the
data (port 30011) and multicast packets whose destination ADDRESSES encode it (port 30012). Wi-Fi encryption hides the
payload but not the lengths or destination addresses, which is all the module reads.

  export WIFI_SSID='my network' WIFI_PASSWORD='...'    # your 2.4 GHz network
  python3 tools/tuya_ez.py                  # DRY RUN: builds the packets, prints counts, sends nothing
  python3 tools/tuya_ez.py --send           # fetches a fresh pairing token, then transmits for ~1 minute

Requirements to work: the module's LED blinking fast (EZ mode); THIS machine associated with a 2.4 GHz access point
(the module cannot hear 5 GHz); project keys in tuya.toml. The token comes from the cloud API using the project keys
and the account linked to the project; it is never printed.

Encoding follows the open-source tuya-convert `smartconfig` scripts (MIT) and tuyapi/link. NOT yet verified against the
EARU module: confirming that is what the first --send is for.
"""
from __future__ import annotations

import argparse
import os
import socket
import sys
import time
import zlib

from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

try:
    from tools import tuya_account_devices as acct
except ImportError:
    import tuya_account_devices as acct  # when run as a script

BROADCAST_HEAD = [1, 3, 6, 10]
MULTICAST_KEY = b"a3c6794oiu876t54"
GAP = 0.005          # seconds between packets
BROADCAST_PORT, MULTICAST_PORT = 30011, 30012


def crc8(data: list[int]) -> int:
    r = 0
    for b in data:
        b ^= r
        r = 0
        for _ in range(8):
            if (r ^ b) & 1:
                r ^= 0x18
                r >>= 1
                r |= 0x80
            else:
                r >>= 1
            b >>= 1
    return r


def crc32(data: bytes) -> int:
    return zlib.crc32(data) & 0xFFFFFFFF


def encode_broadcast_body(password: bytes, ssid: bytes, token_group: bytes) -> list[int]:
    """Packet LENGTHS to send, in order: a 4-value header, then per 4-byte group a CRC, a sequence and the bytes."""
    r = [len(password), *password, len(token_group), *token_group, *ssid]
    length = len(r)
    length_crc = crc8([length])
    e = [length >> 4 | 16, length & 0xF | 32, length_crc >> 4 | 48, length_crc & 0xF | 64]
    seq, i = 0, 0
    for i in range(0, length, 4):
        group = [seq, *r[i:i + 4]]
        group += [0] * (5 - len(group))
        e.append(crc8(group) & 0x7F | 128)
        e.append(seq | 128)
        e.extend(b | 256 for b in r[i:i + 4])
        seq += 1
    e.extend([256] * (length - i))   # the reference pads with this many filler lengths
    return e


def bytes_to_ips(data: list[int], sequence: int) -> list[str]:
    data = list(data)
    if len(data) & 1:
        data.append(0)
    ips = []
    for i in range(0, len(data), 2):
        ips.append(f"226.{sequence}.{data[i + 1]}.{data[i]}")
        sequence += 1
    return ips


def _encode_plain(s: bytes) -> list[int]:
    return [len(s), len(s), *crc32(s).to_bytes(4, "little"), *s]


def _encode_password(pw: bytes) -> list[int]:
    padded = pw + b"\0" * ((16 - len(pw)) % 16)
    enc = Cipher(algorithms.AES(MULTICAST_KEY), modes.ECB()).encryptor()
    return [len(pw), len(pw), *crc32(pw).to_bytes(4, "little"), *(enc.update(padded) + enc.finalize())]


MULTICAST_HEAD = bytes_to_ips(list(b"TYST01"), 120)


def encode_multicast_body(password: bytes, ssid: bytes, token_group: bytes) -> list[str]:
    return (bytes_to_ips(_encode_plain(ssid), 64) + bytes_to_ips(_encode_password(password), 0)
            + bytes_to_ips(_encode_plain(token_group), 32))


def build(password: str, ssid: str, region: str, token: str, secret: str):
    group = (region + token + secret).encode()
    return (encode_broadcast_body(password.encode(), ssid.encode(), group),
            encode_multicast_body(password.encode(), ssid.encode(), group))


class Sender:
    def __init__(self, bind_ip: str, iface: str | None = None) -> None:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        s.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 1)
        s.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(bind_ip))
        if iface:
            s.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, iface.encode())
        s.bind((bind_ip, 0))
        self.s = s

    def broadcast(self, lengths: list[int]) -> None:
        for n in lengths:
            self.s.sendto(b"\0" * n, ("255.255.255.255", BROADCAST_PORT))
            time.sleep(GAP)

    def multicast(self, ips: list[str]) -> None:
        for ip in ips:
            self.s.sendto(b"\0", (ip, MULTICAST_PORT))
            time.sleep(GAP)

    def run_once(self, bc_body: list[int], mc_body: list[str], head_reps: int = 40, body_reps: int = 10) -> None:
        for _ in range(head_reps):
            self.multicast(MULTICAST_HEAD)
            self.broadcast(BROADCAST_HEAD)
        for _ in range(body_reps):
            self.multicast(MULTICAST_HEAD)
            self.multicast(mc_body)
            self.broadcast(bc_body)


def default_ip() -> str:
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("10.255.255.255", 1))     # no packet is sent; this only selects the outgoing interface
        return s.getsockname()[0]
    finally:
        s.close()


def fetch_token(api) -> dict:
    devs = api.call("GET", "/v1.0/iot-01/associated-users/devices?size=50").get("result", {}).get("devices", [])
    uid = devs[0].get("uid") if devs else None
    if not uid:
        sys.exit("No linked account found in the project (Devices > Link App Account).")
    r = api.call("POST", "/v1.0/device/paring/token", {"uid": uid, "timeZoneId": "Asia/Jerusalem", "paring_type": "EZ"})
    if not r.get("success"):
        sys.exit(f"Could not get a pairing token: code={r.get('code')} msg={r.get('msg')!r}")
    return r["result"]


def device_ids(api) -> set[str]:
    return {d["id"] for d in api.call("GET", "/v1.0/iot-01/associated-users/devices?size=50").get("result", {}).get("devices", [])}


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--send", action="store_true", help="actually transmit (default is a dry run)")
    p.add_argument("--bind-ip", help="this machine's IP on the 2.4 GHz network (default: the default-route interface)")
    p.add_argument("--iface", help="bind the socket to this network interface, e.g. wlp0s20f3")
    p.add_argument("--rounds", type=int, default=8, help="how many times to repeat the whole sequence (default 8)")
    p.add_argument("--wait", type=int, default=120, help="seconds to wait for the new device to appear in the cloud")
    a = p.parse_args()

    ssid, password = os.environ.get("WIFI_SSID", ""), os.environ.get("WIFI_PASSWORD")
    if a.send and (not ssid or password is None):
        sys.exit("Set WIFI_SSID and WIFI_PASSWORD in the environment first (your 2.4 GHz network).")
    ssid, password = ssid or "dry-run-ssid", password if password is not None else "dry-run-password"

    cfg = acct.read_toml("tuya.toml")["cloud"]
    api = acct.Api(acct.HOSTS[cfg.get("region", "eu")], cfg["access_id"], cfg["access_secret"])
    api.token = api.call("GET", "/v1.0/token?grant_type=1")["result"]["access_token"]

    bind_ip = a.bind_ip or default_ip()
    if not a.send:
        tok = {"region": "EU", "token": "00000000", "secret": "0000"}
    else:
        tok = fetch_token(api)
    bc, mc = build(password, ssid, tok["region"], tok["token"], tok["secret"])
    print(f"Mode: {'SEND' if a.send else 'DRY RUN (nothing is transmitted)'}")
    print(f"Local address {bind_ip}; cloud region {tok['region']!r}; token {len(tok['token'])} chars, secret {len(tok['secret'])} chars")
    print(f"Per round: {len(BROADCAST_HEAD) * 40 + len(bc) * 10} broadcast packets, {len(MULTICAST_HEAD) * 50 + len(mc) * 10} multicast packets")
    if not a.send:
        print("Re-run with --send when the module's LED is blinking fast and this machine is on 2.4 GHz.")
        return

    before = device_ids(api)
    sender = Sender(bind_ip, a.iface)
    for n in range(1, a.rounds + 1):
        print(f"Round {n}/{a.rounds} ...", flush=True)
        sender.run_once(bc, mc)
        new = device_ids(api) - before
        if new:
            break
    deadline = time.time() + a.wait
    while not (new := device_ids(api) - before) and time.time() < deadline:
        time.sleep(5)
    if new:
        for d in api.call("GET", "/v1.0/iot-01/associated-users/devices?size=50")["result"]["devices"]:
            if d["id"] in new:
                print(f"PAIRED: {d.get('name')!r} online={d.get('online')} category={d.get('category')} product_id={d.get('product_id')}")
    else:
        print("No new device appeared in the cloud. See protocols/EARU/ez-mode.md for what to check.")


if __name__ == "__main__":
    main()
