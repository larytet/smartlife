#!/usr/bin/env python3
"""Read-only check that the project keys in tuya.toml can reach the device's schedule (timer) APIs and DP list.

  python3 tools/tuya_schedule_probe.py

Uses only the project token (no account password). Prints each endpoint's success flag, error code and a short
summary; never prints keys. Does not create, change or delete anything.
"""
from __future__ import annotations

import json
import sys

from tuya_account_devices import HOSTS, TOML, Api, read_toml


def main() -> None:
    cfg = read_toml(TOML)
    cloud, dev = cfg.get("cloud", {}), cfg.get("device_earu_breaker", {})
    api = Api(HOSTS[cloud.get("region", "eu")], cloud["access_id"], cloud["access_secret"])
    r = api.call("GET", "/v1.0/token?grant_type=1")
    if not r.get("success"):
        sys.exit(f"Token failed: code={r.get('code')} msg={r.get('msg')!r}")
    api.token = r["result"]["access_token"]
    did = dev["id"]
    probes = [
        ("device info", f"/v1.0/devices/{did}"),
        ("DP specification", f"/v1.0/devices/{did}/specifications"),
        ("device status", f"/v1.0/devices/{did}/status"),
        ("timer groups (v2.0 cloud timer)", f"/v2.0/cloud/timer/device/{did}"),
        ("timers legacy v1.0", f"/v1.0/devices/{did}/timers"),
        ("timers v1.0 category=timer", f"/v1.0/devices/{did}/timers/categories/timer" ),
        ("scenes/automations of device", f"/v2.0/cloud/scene/rule?device_id={did}"),
    ]
    for name, path in probes:
        r = api.call("GET", path)
        res = r.get("result")
        summary = ""
        if r.get("success"):
            text = json.dumps(res)
            summary = text[:300] + ("..." if len(text) > 300 else "")
        print(f"{'OK  ' if r.get('success') else 'FAIL'} {name}: code={r.get('code')} msg={r.get('msg')!r} {summary}")


if __name__ == "__main__":
    main()
