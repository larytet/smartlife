#!/usr/bin/env python3
"""Pairs a Tuya module that speaks the 0xFD50 BLE protocol (for example the EARU module) from this computer.

Scans for the module, reads its uuid from the advertisement, signs in to your App SDK account for the cloud's keys and
pairing token, sends the Wi-Fi details over Bluetooth, then waits for the module to appear in the account. See
protocols/protocols.md section 2. Needs BlueZ (python3-dbus, PyGObject), `cryptography`, and in tuya.toml:

    [account]
    email = "you@example.com"
    password = "..."
    country_code = "44"        # calling code you signed up with

    python3 tools/tuya_ble_pair.py --ssid "My Wi-Fi" [--wifi-password ...] [--address 00:33:7A:..] [--output device.json]

The module must be advertising (pairing mode) and not connected to a phone. This changes the module: it joins your Wi-Fi
and is added to the account.
"""
from __future__ import annotations

import argparse
import getpass
import json
import os
import re
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE / "tuya_sdk"))

import tuya_ble_probe as probe  # noqa: E402
import tuya_ble_session as ble  # noqa: E402
import tuya_sdk_account as sdk  # noqa: E402
from _tuya_bitmap_key import BITMAP_KEY  # noqa: E402


def read_toml(path: Path) -> dict:
    try:
        import tomllib
        return tomllib.loads(path.read_text())
    except ImportError:
        pass
    try:
        import tomli
        return tomli.loads(path.read_text())
    except ImportError:
        out, section = {}, None          # enough for `key = "value"` lines under [section]
        for line in path.read_text().splitlines():
            if m := re.fullmatch(r"\s*\[(\w+)\]\s*", line):
                section = out.setdefault(m[1], {})
            elif section is not None and (m := re.fullmatch(r'\s*(\w+)\s*=\s*"([^"]*)"\s*(#.*)?', line)):
                section[m[1]] = m[2]
        return out


def step(text: str) -> None:
    print(f"\n== {text}", flush=True)


def find_module(z, address: str | None, seconds: float):
    """Returns (address, service data, manufacturer data) of the first Tuya module that is advertising."""
    ad = z.iface(z.adapter(), "org.bluez.Adapter1")
    ad.SetDiscoveryFilter({"Transport": "le", "DuplicateData": False})
    try:
        ad.StartDiscovery()
    except z.dbus.DBusException as e:
        if "InProgress" not in str(e):
            raise
    deadline = time.time() + seconds
    try:
        while time.time() < deadline:
            for _path, ifs in z.objects().items():
                d = ifs.get("org.bluez.Device1")
                if not d or (address and str(d["Address"]).upper() != address.upper()):
                    continue
                svc = {str(k).lower(): bytes(v) for k, v in d.get("ServiceData", {}).items()}.get(probe.SERVICE)
                mfr = {int(k): bytes(v) for k, v in d.get("ManufacturerData", {}).items()}.get(probe.TUYA_MANUFACTURER_ID)
                if svc and mfr and len(mfr) >= 20:
                    return str(d["Address"]), svc, mfr
            z.run_for(0.5)
    finally:
        try:
            ad.StopDiscovery()
        except z.dbus.DBusException:
            pass
    sys.exit("No module found advertising. Put it in pairing mode, close any phone app that is connected to it, and retry.")


def cloud_keys(cfg: dict, args, uuid: str) -> dict:
    """Signs in and collects what the module needs: Wi-Fi token, regional config, key11 and the IV."""
    acct = cfg.get("account") or sys.exit("tuya.toml has no [account] section (email, password, country_code).")
    fingerprint = args.cert_sha256 or sdk.certificate_from_apk(args.apk, None)
    c = sdk.SdkClient(cfg["android"]["app_key"], cfg["android"]["app_secret"], cfg["app"]["package"], fingerprint, BITMAP_KEY,
                      "https://a1.tuyaeu.com/api.json", "curl", str(cfg["app"].get("sdk_version", "7.11.0")),
                      app_version=str(cfg["app"].get("version_name", "0.4.1")))
    country = acct.get("country_code", "972")
    user = c.password_request(acct["email"], country, acct["password"])
    session = c.session_from(user, c.endpoint)
    print("signed in; gateway", session["endpoint"], "| ecode", "present" if session.get("ecode") else "absent")
    homes = c.call("m.life.home.space.list", "1.0", None, session)
    if not homes:
        sys.exit("The account has no home yet. Create one in the app first (home creation is not implemented here).")
    gid = homes[0]["gid"]
    print("home", gid)
    offset = time.strftime("%z")
    tz = f"{offset[:3]}:{offset[3:]}"
    tok = c.call("s.m.gw.token.create", "1.0", {"timeZone": tz}, session, {"gid": str(gid)})
    keys = c.call("m.thing.device.auth.key.get", "3.0", {"mac": "", "uuid": uuid}, session)
    reg = c.call("smartlife.m.device.security.config", "1.0", {"securityLevel": 0}, session)
    print("token", len(tok["token"]), "chars | key", len(keys["encryptedAuthKey"]) // 2, "bytes | region", reg.get("code"))
    return {"client": c, "session": session, "token": tok["token"], "secret": tok["secret"], "reg": reg,
            "key11": bytes.fromhex(keys["encryptedAuthKey"]), "iv": bytes.fromhex(keys["random"]), "country": args.country}


class Exchange:
    """The BLE side: write chunks, collect notification chunks into messages."""

    def __init__(self, z, link, session: ble.Session):
        self.z, self.link, self.session = z, link, session
        self.reasm, self.inbox = ble.Reassembler(), []
        mtu = 23
        try:
            mtu = int(z.iface(link.chars[probe.WRITE], "org.freedesktop.DBus.Properties").Get("org.bluez.GattCharacteristic1", "MTU"))
        except Exception:
            pass
        self.chunk = max(20, min(mtu - 3, 243))
        self.max_packet = min(243, self.chunk - 1)
        print(f"ATT MTU {mtu}: writes of {self.chunk} bytes, max packet {self.max_packet}")
        link.listen(self._on_chunk)
        link.char(probe.NOTIFY).StartNotify()

    def _on_chunk(self, value: bytes) -> None:
        if (message := self.reasm.feed(value)) is not None:
            self.inbox.append(message)

    def send(self, message: bytes) -> None:
        for chunk in ble.chunks(message, self.chunk):
            self.link.write(chunk)
            self.z.run_for(0.03)

    def receive(self, seconds: float) -> bytes | None:
        deadline = time.time() + seconds
        while time.time() < deadline:
            if self.inbox:
                return self.inbox.pop(0)
            self.z.run_for(0.1)
        return None


def run_ble(z, address: str, cloud: dict, uuid: str, ssid: str, wifi_password: str) -> None:
    link = probe.Link(z, address)
    link.connect()
    try:
        s = ble.Session(cloud["key11"], cloud["iv"], uuid)
        ex = Exchange(z, link, s)
        step("1 device info")
        ex.send(s.device_info_request(ex.max_packet))
        reply = ex.receive(10) or sys.exit("No answer to the device-info request: wrong key or IV (re-run; the cloud issues a new pair).")
        pair_rand = s.on_device_info(reply)
        print("device answered; pair_rand", pair_rand.hex())
        step("2 pair")
        ex.send(s.pair_request())
        reply = ex.receive(10) or sys.exit("No answer to the pair request.")
        _sn, _ack, cmd, data, ok = ble.unseal(s.key12, reply)
        print("pair reply:", data.hex(), "(00 = success)", "" if ok else "BAD CRC")
        if data != b"\x00":
            sys.exit("The module refused to pair.")
        step("3 Wi-Fi details")
        token = cloud["reg"]["code"].split("-")[0] + cloud["token"] + cloud["secret"]
        ex.send(s.wifi_request(ssid, wifi_password, token, cloud["reg"], cloud["country"]))
        end = time.time() + 40
        while time.time() < end:
            message = ex.receive(1)
            if message and message[0] == ble.MODE_KEY12:
                _sn, _ack, cmd, data, ok = ble.unseal(s.key12, message)
                text = data[4:].decode(errors="replace") if cmd == 0x801F else data.hex()
                print(f"  module: cmd {cmd:#06x} {text}", "" if ok else "BAD CRC")
    finally:
        link.close()


def wait_for_device(cloud: dict, seconds: float) -> dict | None:
    step("4 waiting for the module to appear in the account")
    c, session, end = cloud["client"], cloud["session"], time.time() + seconds
    while time.time() < end:
        r = c.call("smartlife.m.device.list.token", "5.0", {"token": cloud["token"]}, session)
        if r.get("successDevices"):
            return r["successDevices"][0]
        time.sleep(2)
    return None


def main() -> None:
    root = HERE.parent
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--ssid", required=True)
    ap.add_argument("--wifi-password", help="default: $TUYA_WIFI_PASSWORD, else asked")
    ap.add_argument("--address", help="BLE address of the module (default: first Tuya module found)")
    ap.add_argument("--config", type=Path, default=root / "tuya.toml")
    ap.add_argument("--apk", type=Path, default=root / "app/build/outputs/apk/release/app-release.apk")
    ap.add_argument("--cert-sha256")
    ap.add_argument("--country", default="IL", help="country code sent to the module (ISO)")
    ap.add_argument("--scan-seconds", type=float, default=30)
    ap.add_argument("--wait", type=float, default=120, help="seconds to wait for the module to register")
    ap.add_argument("--output", type=Path, help="write the device record (with its local key) here, mode 0600")
    ap.add_argument("--dry-run", action="store_true", help="scan and ask the cloud, but do not connect to the module")
    args = ap.parse_args()
    password = args.wifi_password if args.wifi_password is not None else os.environ.get("TUYA_WIFI_PASSWORD")
    if password is None:
        password = getpass.getpass(f"Wi-Fi password for {args.ssid}: ")
    cfg = read_toml(args.config)

    step("scan")
    z = probe.Bz()
    address, svc, mfr = find_module(z, args.address, args.scan_seconds)
    uuid = ble.uuid_from_advertisement(svc, mfr[:20] if len(mfr) >= 20 else mfr)
    print("module", address, "| product key", svc[4:].decode(errors="replace"), "| uuid", uuid[:4] + "…" + uuid[-4:])
    step("cloud")
    cloud = cloud_keys(cfg, args, uuid)
    if args.dry_run:
        print("\n--dry-run: stopping before the module.")
        return
    run_ble(z, address, cloud, uuid, args.ssid, password)
    device = wait_for_device(cloud, args.wait)
    if not device:
        sys.exit("The module did not appear in the account in time. Check the Wi-Fi name, password and band (2.4 GHz).")
    print("\nPaired:", device.get("name"), "| id", str(device.get("id") or device.get("devId"))[:4] + "…", "| local key", "yes" if device.get("localKey") else "no")
    if args.output:
        fd = os.open(args.output, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "w") as out:
            json.dump(device, out, indent=2)
        print("saved to", args.output)


if __name__ == "__main__":
    main()
