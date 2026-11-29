#!/usr/bin/env python3
"""The schedules the cloud holds for a device, whichever app created them (for example the Smart Life app).
Read-only. Tuya's `loops` is seven digits starting on SUNDAY: 1111100 means Sunday to Thursday.

  python3 tools/debug/cloud_timers.py --name wolf
"""
import argparse

import _cloud as c

DAYS = ["Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"]


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--name", help="only devices whose name contains this text")
    a = p.parse_args()
    api = c.connect()
    for d in c.pick(c.devices(api), a.name):
        r = api.call("GET", f"/v2.0/cloud/timer/device/{d['id']}")
        items = r.get("result") or []
        print(f"=== {d.get('name', '').strip()!r}: {len(items)} schedule(s)  (success={r.get('success')} code={r.get('code')})")
        for t in items:
            loops = t.get("loops", "0000000")
            days = ", ".join(n for n, on in zip(DAYS, loops) if on == "1") or f"once on {t.get('date')}"
            fn = ", ".join(f"{f['code']}={f['value']}" for f in t.get("functions", []))
            print(f"  {t.get('time')}  {fn:<18} {days:<28} {'enabled' if t.get('enable', True) else 'DISABLED'}  tz={t.get('timezone_id', '?')}")


if __name__ == "__main__":
    main()
