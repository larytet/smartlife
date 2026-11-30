#!/usr/bin/env python3
"""Plan step B1 (e2e/README.md): factory-reset a device through the cloud project API and watch what happens.

  python3 tools/tuya_cloud_reset.py                  # checks the device is online, then PUT /v1.0/devices/{id}/reset-factory
  python3 tools/tuya_cloud_reset.py --method DELETE --path /v1.0/devices/{id}      # a fallback to try
  python3 tools/tuya_cloud_reset.py --check-only

Reads the project keys and the device from tuya.toml ([cloud], [device_earu_breaker]). Prints the answers; ids are shortened.
"""
from __future__ import annotations

import argparse
import json
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from tuya_account_devices import HOSTS, Api, read_toml  # noqa: E402


def short(o):
    return json.dumps(o, ensure_ascii=False)[:400]


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--config", default=str(HERE.parent / "tuya.toml"))
    ap.add_argument("--device-id", help="default: [device_earu_breaker] id")
    ap.add_argument("--method", default="PUT")
    ap.add_argument("--path", default="/v1.0/devices/{id}/reset-factory")
    ap.add_argument("--check-only", action="store_true")
    args = ap.parse_args()
    cfg = read_toml(args.config)
    c, dev = cfg["cloud"], cfg["device_earu_breaker"]
    did = args.device_id or dev["id"]
    api = Api(HOSTS[c.get("region", "eu")], c["access_id"], c["access_secret"])
    t = api.call("GET", "/v1.0/token?grant_type=1")
    if not t.get("success"):
        sys.exit(f"token: {short(t)}")
    api.token = t["result"]["access_token"]

    def info(label):
        r = api.call("GET", f"/v1.0/devices/{did}")
        res = r.get("result") or {}
        print(f"{label}: success={r.get('success')} online={res.get('online')} name={res.get('name')!r} "
              f"active_time={res.get('active_time')} update_time={res.get('update_time')}" + ("" if r.get("success") else f" {short(r)}"))
        return r

    info("before")
    if args.check_only:
        return
    path = args.path.format(id=did)
    print(f"{args.method} {path.replace(did, did[:4] + '…')}")
    r = api.call(args.method, path)
    print("answer:", short(r))
    for i in range(6):
        time.sleep(5)
        info(f"after {5 * (i + 1)}s")


if __name__ == "__main__":
    main()
