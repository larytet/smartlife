#!/usr/bin/env python3
"""List the devices bound to your Tuya / Smart Life account and fetch their local keys, the way Tuya's own Python SDK
and the ha_tuya_ble integration do. Run it yourself: it signs in with YOUR account password.

  export TUYA_LOGIN='you@example.com'        # or leave unset and you are prompted
  export TUYA_PASSWORD='...'                 # or leave unset and you are prompted (hidden)
  python3 tools/tuya_account_devices.py [--ble-mac AA:BB:CC:DD:EE:FF] [--save auto|NAME] [--country-code 972]
  python3 tools/tuya_account_devices.py --check-signing      # tests request signing with the project keys only

Needs the project keys in tuya.toml ([cloud] access_id, access_secret, region). Prints device names, status and
whether a local key was returned; it never prints the password, the local keys or the uuids. `--save` writes a device's
id, uuid and local key into tuya.toml (gitignored) under [device_<name>].
Endpoints (from tuya-iot-python-sdk and ha_tuya_ble): POST /v1.0/iot-01/associated-users/actions/authorized-login,
GET /v1.0/users/{uid}/devices, GET /v1.0/iot-03/devices/factory-infos.
"""
from __future__ import annotations

import argparse
import getpass
import hashlib
import hmac
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request

HOSTS = {"eu": "https://openapi.tuyaeu.com", "us": "https://openapi.tuyaus.com",
         "cn": "https://openapi.tuyacn.com", "in": "https://openapi.tuyain.com"}
SCHEMAS = ("tuyaSmart", "smartlife")   # the app schemas ha_tuya_ble tries, in this order
TOML = "tuya.toml"


def read_toml(path: str) -> dict[str, dict[str, str]]:
    sections: dict[str, dict[str, str]] = {}
    cur = None
    for line in open(path):
        line = line.strip()
        if m := re.match(r"\[([\w.\-]+)\]$", line):
            cur = sections.setdefault(m[1], {})
        elif cur is not None and (m := re.match(r'(\w+)\s*=\s*"([^"]*)"', line)):
            cur[m[1]] = m[2]
    return sections


class Api:
    def __init__(self, host: str, client_id: str, secret: str) -> None:
        self.host, self.cid, self.secret, self.token = host, client_id, secret, ""

    @staticmethod
    def canonical_path(path: str) -> str:
        """Tuya signs the query parameters in alphabetical order, so sort them in the path we send too."""
        if "?" not in path:
            return path
        base, query = path.split("?", 1)
        return base + "?" + "&".join(sorted(query.split("&")))

    def call(self, method: str, path: str, body: dict | None = None) -> dict:
        path = self.canonical_path(path)
        body_str = "" if not body else json.dumps(body)
        t = str(int(time.time() * 1000))
        to_sign = f"{method}\n{hashlib.sha256(body_str.encode()).hexdigest()}\n\n{path}"
        sign = hmac.new(self.secret.encode(), (self.cid + self.token + t + to_sign).encode(), hashlib.sha256).hexdigest().upper()
        headers = {"client_id": self.cid, "sign": sign, "t": t, "sign_method": "HMAC-SHA256",
                   "access_token": self.token, "lang": "en"}
        if body_str:
            headers["Content-Type"] = "application/json"
        req = urllib.request.Request(self.host + path, data=body_str.encode() or None, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=20) as r:
                return json.load(r)
        except urllib.error.HTTPError as e:
            return {"success": False, "code": e.code, "msg": f"HTTP {e.code}"}


def login(api: Api, username: str, password: str, country_code: str) -> dict | None:
    last: dict = {}
    for schema in SCHEMAS:
        r = api.call("POST", "/v1.0/iot-01/associated-users/actions/authorized-login", {
            "username": username, "password": hashlib.md5(password.encode()).hexdigest(),
            "country_code": country_code, "schema": schema})
        if r.get("success"):
            print(f"Signed in (app schema '{schema}').")
            return r["result"]
        last = r
    print(f"Sign-in failed: code={last.get('code')} msg={last.get('msg')!r}")
    print("Check the e-mail/password, the country code (--country-code) and that the account is in the Central Europe data center.")
    print("Code 1106 usually means the wrong kind of account: this call needs the Smart Life APP account that is listed under")
    print("the project's Devices > Link App Account, NOT your iot.tuya.com developer-platform login.")
    return None


def fmt_mac(raw: str) -> str:
    raw = raw.replace(":", "").upper()
    return ":".join(raw[i:i + 2] for i in range(0, 12, 2))


def mask_mac(mac: str) -> str:
    return ":".join(mac.split(":")[:3] + ["xx"] * 3) if mac else "?"


def slug(name: str) -> str:
    return re.sub(r"[^a-z0-9]+", "_", name.lower()).strip("_") or "device"


def save_device(path: str, name: str, d: dict, mac: str) -> None:
    block = (f"\n[device_{slug(name)}]\n# saved by tools/tuya_account_devices.py; secret, gitignored\n"
             f'name = "{d.get("name", "").strip()}"\nid = "{d["id"]}"\nuuid = "{d.get("uuid", "")}"\n'
             f'local_key = "{d["local_key"]}"\nproduct_id = "{d.get("product_id", "")}"\nmac = "{mac}"\n')
    text = open(path).read()
    text = re.sub(rf"\n\[device_{re.escape(slug(name))}\]\n(?:[^\[]*)", "\n", text).rstrip("\n") + "\n"
    open(path, "w").write(text + block)
    os.chmod(path, 0o600)


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--ble-mac", help="Bluetooth address of the module, to find which account device it is")
    p.add_argument("--save", help="'auto' saves the device matching --ble-mac; otherwise a name fragment to save")
    p.add_argument("--country-code", default="972", help="phone country code of the account (default 972)")
    p.add_argument("--check-signing", action="store_true", help="test signing with project keys only; no account login")
    a = p.parse_args()

    cfg = read_toml(TOML).get("cloud", {})
    api = Api(HOSTS[cfg.get("region", "eu")], cfg["access_id"], cfg["access_secret"])

    if a.check_signing:
        r = api.call("GET", "/v1.0/token?grant_type=1")
        print("Signing check:", "OK" if r.get("success") else f"FAILED code={r.get('code')} msg={r.get('msg')!r}")
        return

    user = os.environ.get("TUYA_LOGIN") or input("Tuya account e-mail: ")
    password = os.environ.get("TUYA_PASSWORD") or getpass.getpass("Tuya account password (hidden): ")
    res = login(api, user, password, a.country_code)
    del password
    if not res:
        sys.exit(1)
    api.token = res["access_token"]

    r = api.call("GET", f"/v1.0/users/{res['uid']}/devices")
    if not r.get("success"):
        sys.exit(f"Could not list devices: code={r.get('code')} msg={r.get('msg')!r}")
    devices = r.get("result") or []
    target = a.ble_mac.upper() if a.ble_mac else None
    print(f"{len(devices)} device(s) bound to this account:")
    to_save = None
    for d in devices:
        fi = api.call("GET", f"/v1.0/iot-03/devices/factory-infos?device_ids={d['id']}").get("result") or []
        mac = fmt_mac(fi[0]["mac"]) if fi and fi[0].get("mac") else ""
        match = bool(target and mac == target)
        print(f"  {d.get('name', '').strip()!r}: online={d.get('online')} category={d.get('category')} "
              f"product_id={d.get('product_id')} mac={mask_mac(mac)} local_key={'yes' if d.get('local_key') else 'NO'}"
              + ("   <-- matches --ble-mac" if match else ""))
        if a.save and d.get("local_key") and (
                (a.save == "auto" and match) or (a.save != "auto" and a.save.lower() in d.get("name", "").lower())):
            to_save = (d, mac)
    if a.save:
        if to_save:
            save_device(TOML, to_save[0].get("name", "device"), to_save[0], to_save[1])
            print(f"Saved credentials for {to_save[0].get('name', '').strip()!r} into {TOML} (not printed).")
        else:
            print("Nothing saved: no device matched. The module is probably not bound to this account yet.")


if __name__ == "__main__":
    main()
