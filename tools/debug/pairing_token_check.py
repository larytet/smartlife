#!/usr/bin/env python3
"""Checks that the project can obtain a pairing token for the linked account (the step that needs no password).
Prints only the region, the lengths of the token and secret, and how long it stays valid. The token is never printed.

  python3 tools/debug/pairing_token_check.py
"""
import _cloud as c


def main() -> None:
    api = c.connect()
    devs = c.devices(api)
    uid = next((d.get("uid") for d in devs if d.get("uid")), None)
    print(f"linked devices: {len(devs)}; account uid found: {bool(uid)}")
    if not uid:
        raise SystemExit("No linked account. Link one under Devices > Link App Account in the cloud project.")
    r = api.call("POST", "/v1.0/device/paring/token", {"uid": uid, "timeZoneId": "UTC", "paring_type": "EZ"})   # Tuya's own spelling
    res = r.get("result") or {}
    print(f"success={r.get('success')} code={r.get('code')} msg={r.get('msg')!r}")
    if r.get("success"):
        print(f"region={res.get('region')!r} token length={len(res.get('token', ''))} secret length={len(res.get('secret', ''))} expire_time={res.get('expire_time')}")


if __name__ == "__main__":
    main()
