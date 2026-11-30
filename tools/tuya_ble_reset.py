#!/usr/bin/env python3
"""Tries the BLE reset commands on a Tuya module in pairing mode (laptop Bluetooth, system python3 with dbus).

Opens a session the same way tuya_ble_pair.py does (device info, pair), then sends one reset message and prints
everything the module answers. protocols/EARU/tuya-ble.md lists 0x0005 unbind and 0x0006 device reset as phone-to-module
messages; this finds out whether the EARU module acts on them.

  python3 tools/tuya_ble_reset.py                       # 0x0006, empty data
  python3 tools/tuya_ble_reset.py --cmd 0x0005 --data 00

The module is left unpaired with the cloud account's Wi-Fi details untouched: no Wi-Fi details are sent.
"""
from __future__ import annotations

import argparse
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE / "tuya_sdk"))
import tuya_ble_pair as P  # noqa: E402
import tuya_ble_probe as probe  # noqa: E402
import tuya_ble_session as ble  # noqa: E402


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--cmd", default="0x0006", help="message code to send (default 0x0006, device reset)")
    ap.add_argument("--data", default="", help="payload as hex (default empty)")
    ap.add_argument("--address")
    ap.add_argument("--config", type=Path, default=HERE.parent / "tuya.toml")
    ap.add_argument("--apk", type=Path, default=HERE.parent / "app/build/outputs/apk/release/app-release.apk")
    ap.add_argument("--cert-sha256")
    ap.add_argument("--country", default="IL")
    ap.add_argument("--scan-seconds", type=float, default=30)
    ap.add_argument("--listen", type=float, default=10, help="seconds to listen after the reset message")
    args = ap.parse_args()
    code, data = int(args.cmd, 0), bytes.fromhex(args.data)

    cfg = P.read_toml(args.config)
    P.step("scan")
    z = probe.Bz()
    address, svc, mfr = P.find_module(z, args.address, args.scan_seconds)
    uuid = ble.uuid_from_advertisement(svc, mfr[:20] if len(mfr) >= 20 else mfr)
    print("module", address, "| uuid", uuid[:4] + "…" + uuid[-4:])
    P.step("cloud keys")
    cloud = P.cloud_keys(cfg, args, uuid)

    link = probe.Link(z, address)
    link.connect()
    try:
        s = ble.Session(cloud["key11"], cloud["iv"], uuid)
        ex = P.Exchange(z, link, s)
        P.step("device info")
        ex.send(s.device_info_request(ex.max_packet))
        reply = ex.receive(10) or sys.exit("No answer to device info.")
        print("reply:", len(reply), "bytes, mode", hex(reply[0]), "iv", reply[1:5].hex() + "…")
        try:
            s.on_device_info(reply)
        except Exception as e:
            print("advertisement: service data", svc.hex(), "| manufacturer", mfr.hex())
            for name, k in (("key11", s.key11),):
                plain = ble._cbc(k, reply[1:17], reply[17:], decrypt=True)
                print(f"mode-{reply[0]:#04x} reply decrypted with {name}:", plain.hex())
            sys.exit(f"The device-info reply could not be read ({e}). Wrong key or IV: the module may belong to another account's key.")
        P.step("pair")
        ex.send(s.pair_request())
        reply = ex.receive(10) or sys.exit("No answer to pair.")
        _sn, _ack, _cmd, d, ok = ble.unseal(s.key12, reply)
        print("pair reply:", d.hex(), "" if ok else "BAD CRC")
        if d != b"\x00":
            sys.exit("The module refused to pair.")
        P.step(f"reset message {code:#06x} data={data.hex() or '(empty)'}")
        ex.send(s._sealed12(code, data))
        end = time.time() + args.listen
        got = 0
        while time.time() < end:
            m = ex.receive(1)
            if m is None:
                continue
            got += 1
            if m[0] in (ble.MODE_KEY11, ble.MODE_KEY12):
                key = s.key11 if m[0] == ble.MODE_KEY11 else s.key12
                _sn, ack, cmd, d, ok = ble.unseal(key, m)
                print(f"  module: cmd {cmd:#06x} ack {ack} data {d.hex()}", "" if ok else "BAD CRC")
            else:
                print("  module: mode", hex(m[0]), len(m), "bytes", m.hex())
                for name, k in (("key11", s.key11), ("key12", s.key12)):
                    print(f"    with {name}:", ble._cbc(k, m[1:17], m[17:], decrypt=True).hex())
        print(f"{got} message(s) after the reset command")
    finally:
        try:
            link.close()
        except Exception as e:  # the module may have dropped the link itself
            print("close:", e)
    P.step("is the module still advertising?")
    try:
        a2, _s, _m = P.find_module(probe.Bz(), address, 15)
        print("yes, still advertising:", a2)
    except SystemExit as e:
        print("no longer advertising:", e)


if __name__ == "__main__":
    main()
