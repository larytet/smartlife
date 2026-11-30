#!/usr/bin/env python3
"""Part B3 of e2e/README.md: pair the real module, reset it over BLE (0x0006), pair it again, N times, and log a CSV.

  TUYA_WIFI_PASSWORD=... python3 tools/tuya_ble_loop.py --ssid NAME --count 10

Each iteration: find the module advertising, ask the cloud for keys and a fresh Wi-Fi token, pair and send the Wi-Fi details,
wait for the cloud to list the device under that token (proof it registered afresh), then reset it over BLE and go round again.
Stops after --max-failures failures in a row. The relay may click on every cycle.
"""
from __future__ import annotations

import argparse
import contextlib
import csv
import io
import os
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE / "tuya_sdk"))
import tuya_ble_pair as P  # noqa: E402
import tuya_ble_probe as probe  # noqa: E402
import tuya_ble_session as ble  # noqa: E402


def reset_over_ble(z, address, cloud, uuid) -> int:
    """Device info, pair, then 0x0006. Returns the number of messages the module answered with."""
    link = probe.Link(z, address)
    link.connect()
    try:
        s = ble.Session(cloud["key11"], cloud["iv"], uuid)
        ex = P.Exchange(z, link, s)
        ex.send(s.device_info_request(ex.max_packet))
        s.on_device_info(ex.receive(10) or sys.exit("no answer to device info"))
        ex.send(s.pair_request())
        reply = ex.receive(10) or sys.exit("no answer to pair")
        if ble.unseal(s.key12, reply)[3] != b"\x00":
            sys.exit("the module refused to pair")
        ex.send(s._sealed12(0x0006, b""))
        n, end = 0, time.time() + 5
        while time.time() < end:
            n += 1 if ex.receive(1) else 0
        return n
    finally:
        try:
            link.close()
        except Exception:
            pass


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--ssid", required=True)
    ap.add_argument("--count", type=int, default=10)
    ap.add_argument("--max-failures", type=int, default=3)
    ap.add_argument("--address")
    ap.add_argument("--config", type=Path, default=HERE.parent / "tuya.toml")
    ap.add_argument("--apk", type=Path, default=HERE.parent / "app/build/outputs/apk/release/app-release.apk")
    ap.add_argument("--cert-sha256")
    ap.add_argument("--country", default="IL")
    ap.add_argument("--register-wait", type=float, default=90)
    ap.add_argument("--out", type=Path, default=HERE.parent / "e2e/logs" / time.strftime("loop-%Y%m%d-%H%M%S.csv"))
    args = ap.parse_args()
    password = os.environ.get("TUYA_WIFI_PASSWORD") or sys.exit("set TUYA_WIFI_PASSWORD")
    cfg = P.read_toml(args.config)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    rows, fails_in_a_row = [], 0
    with open(args.out, "w", newline="") as f:
        w = csv.writer(f)
        w.writerow(["i", "outcome", "scan_s", "register_s", "reset_s", "error"])
        for i in range(1, args.count + 1):
            log = io.StringIO()
            t0 = time.time(); scan_s = reg_s = reset_s = ""
            outcome, error = "ok", ""
            try:
                with contextlib.redirect_stdout(log):
                    z = probe.Bz()
                    address, svc, mfr = P.find_module(z, args.address, 60)
                    uuid = ble.uuid_from_advertisement(svc, mfr[:20] if len(mfr) >= 20 else mfr)
                    scan_s = round(time.time() - t0, 1)
                    cloud = P.cloud_keys(cfg, args, uuid)
                    t1 = time.time()
                    P.run_ble(z, address, cloud, uuid, args.ssid, password)
                    device = P.wait_for_device(cloud, args.register_wait)
                    if not device:
                        raise RuntimeError("the module did not register")
                    reg_s = round(time.time() - t1, 1)
                    t2 = time.time()
                    z = probe.Bz()
                    address, svc, mfr = P.find_module(z, address, 60)
                    cloud = P.cloud_keys(cfg, args, uuid)
                    answers = reset_over_ble(z, address, cloud, uuid)
                    if not answers:
                        raise RuntimeError("the module did not answer the reset")
                    reset_s = round(time.time() - t2, 1)
                    time.sleep(3)
            except (SystemExit, Exception) as e:       # SystemExit: the helpers exit with a message
                outcome, error = "FAIL", str(e).replace("\n", " ")[:200]
            fails_in_a_row = fails_in_a_row + 1 if outcome == "FAIL" else 0
            w.writerow([i, outcome, scan_s, reg_s, reset_s, error]); f.flush()
            rows.append((i, outcome))
            print(f"{i}/{args.count} {outcome} scan {scan_s}s register {reg_s}s reset {reset_s}s {error}", flush=True)
            if outcome == "FAIL":
                (args.out.parent / f"{args.out.stem}-{i}.log").write_text(log.getvalue())
            if fails_in_a_row >= args.max_failures:
                print(f"{fails_in_a_row} failures in a row: stopping.")
                break
    ok = sum(1 for _, o in rows if o == "ok")
    print(f"{ok}/{len(rows)} cycles succeeded; log {args.out}")


if __name__ == "__main__":
    main()
