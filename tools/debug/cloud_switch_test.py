#!/usr/bin/env python3
"""Switches a real relay ON, waits for the DEVICE to report it, then switches it OFF again and checks that too.
It always ends by sending OFF, even after an error. It changes real hardware, so it needs --yes.

  python3 tools/debug/cloud_switch_test.py --name "Circuit Breaker 2" --yes

Reports the API round trip and how long the device took to confirm each change.
"""
import argparse
import sys
import time

import _cloud as c


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--name", required=True, help="the device to switch (name contains this text; must match exactly one)")
    p.add_argument("--yes", action="store_true", help="confirm that switching this device is safe right now")
    a = p.parse_args()
    api = c.connect()
    matches = c.pick(c.devices(api), a.name)
    if len(matches) != 1:
        sys.exit(f"{a.name!r} matches {len(matches)} devices; be more specific")
    d = matches[0]
    did = d["id"]
    if not a.yes:
        sys.exit(f"Would switch {d['name'].strip()!r} on and off. Re-run with --yes if that is safe.")

    def state() -> dict:
        return {x["code"]: x["value"] for x in api.call("GET", f"/v1.0/devices/{did}/status").get("result") or []}

    code = "switch" if "switch" in state() else "switch_1"

    def set_and_confirm(on: bool) -> None:
        t0 = time.time()
        r = api.call("POST", f"/v1.0/devices/{did}/commands", {"commands": [{"code": code, "value": on}]})
        api_ms = (time.time() - t0) * 1000
        print(f"{'ON ' if on else 'OFF'} command: success={r.get('success')} code={r.get('code')} msg={r.get('msg')!r} (API {api_ms:.0f} ms)")
        for _ in range(20):
            if state().get(code) == on:
                print(f"    device confirmed {'ON' if on else 'OFF'} after {(time.time() - t0) * 1000:.0f} ms")
                return
            time.sleep(0.3)
        print(f"    the device did NOT report {'ON' if on else 'OFF'} within 6 s")

    print(f"device {d['name'].strip()!r}, online={d.get('online')}, relay is {'ON' if state().get(code) else 'OFF'} now")
    try:
        set_and_confirm(True)
        time.sleep(2)
    finally:
        set_and_confirm(False)


if __name__ == "__main__":
    main()
