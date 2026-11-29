#!/usr/bin/env python3
"""What the cloud holds for a device: online state, reported data points, units and scales from its specification,
and how often it actually reports. Read-only; identifiers are masked; no secrets are printed.

  python3 tools/debug/cloud_device.py                 # every linked device
  python3 tools/debug/cloud_device.py --name wolf     # devices whose name contains "wolf"
  python3 tools/debug/cloud_device.py --hours 48      # look further back for the reporting cadence

Used to find out that a meter's readings are only reported every ~30 minutes, so the app must say "last reported".
"""
import argparse
import json
import time

import _cloud as c


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--name", help="only devices whose name contains this text")
    p.add_argument("--hours", type=int, default=24, help="how far back to read the report log (default 24)")
    a = p.parse_args()
    api = c.connect()
    for d in c.pick(c.devices(api), a.name):
        did = d["id"]
        print(f"=== {d.get('name', '').strip()!r}  id={c.mask(did)}  online={d.get('online')}  category={d.get('category')}  product={d.get('product_id')}")
        spec = (api.call("GET", f"/v1.0/devices/{did}/specifications").get("result") or {})
        defs = {x["code"]: x for kind in ("functions", "status") for x in spec.get(kind) or []}
        status = api.call("GET", f"/v1.0/devices/{did}/status").get("result") or []
        print("  reported data points (raw value | type | unit/scale from the specification):")
        for dp in status:
            d0 = defs.get(dp["code"], {})
            try:
                vals = json.loads(d0.get("values") or "{}")
            except ValueError:
                vals = {}
            extra = " ".join(f"{k}={v}" for k, v in vals.items() if k in ("unit", "scale", "min", "max", "range"))
            print(f"    {dp['code']:<18} {str(dp['value'])[:24]:<24} {d0.get('type', '?'):<8} {extra}")
        end = int(time.time() * 1000)
        r = api.call("GET", f"/v1.0/devices/{did}/logs?type=7&start_time={end - a.hours * 3600_000}&end_time={end}&size=100")
        logs = (r.get("result") or {}).get("logs") or []
        by: dict[str, list[int]] = {}
        for e in logs:
            by.setdefault(e["code"], []).append(e["event_time"])
        print(f"  reports in the last {a.hours} h: {len(logs)}" + ("  (log is capped at 100 entries)" if len(logs) >= 100 else ""))
        for code, times in sorted(by.items(), key=lambda kv: -len(kv[1])):
            print(f"    {code:<18} {len(times):>3} report(s), newest {round((end - max(times)) / 60000)} min ago")


if __name__ == "__main__":
    main()
