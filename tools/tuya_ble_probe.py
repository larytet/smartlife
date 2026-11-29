#!/usr/bin/env python3
"""Probe a Tuya BLE module from this machine's Bluetooth adapter (BlueZ over D-Bus). Linux only.

  python3 tools/tuya_ble_probe.py scan [--seconds 15]
  python3 tools/tuya_ble_probe.py inspect  <ADDRESS>
  python3 tools/tuya_ble_probe.py info     <ADDRESS> [--local-key 000000] [--protocol-version 2] [--wait 10] [--dry-run]

What it does and does not do (see protocols/EARU/tuya-ble.md, section 5):
  scan     passive LE scan, lists devices advertising manufacturer ID 0x07D0 or service 0xFD50.
  inspect  connects WITHOUT pairing, prints the GATT table, enables notifications, reads the 3rd characteristic.
  info     sends one device-info request (code 0x0000) and prints whatever comes back. Without the account's real
           local key the module cannot be expected to answer usefully; the point is to see how it reacts.
It never sends a pair request or a data-point write: those need account credentials and change device state.
"""
from __future__ import annotations

import argparse
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import tuya_ble_frame as f  # noqa: E402

SERVICE = "0000fd50-0000-1000-8000-00805f9b34fb"
WRITE = "00000001-0000-1001-8001-00805f9b07d0"
NOTIFY = "00000002-0000-1001-8001-00805f9b07d0"
READ = "00000003-0000-1001-8001-00805f9b07d0"
TUYA_MANUFACTURER_ID = 0x07D0
BLUEZ = "org.bluez"


def hexs(b: bytes) -> str:
    return " ".join(f"{x:02x}" for x in b)


def _dbus():
    try:
        import dbus
        import dbus.mainloop.glib
        from gi.repository import GLib
    except ImportError as e:
        sys.exit(f"Needs python3-dbus and PyGObject (GLib): {e}")
    dbus.mainloop.glib.DBusGMainLoop(set_as_default=True)
    return dbus, GLib


class Bz:
    def __init__(self) -> None:
        self.dbus, self.GLib = _dbus()
        self.bus = self.dbus.SystemBus()

    def objects(self):
        om = self.dbus.Interface(self.bus.get_object(BLUEZ, "/"), "org.freedesktop.DBus.ObjectManager")
        return om.GetManagedObjects()

    def iface(self, path, name):
        return self.dbus.Interface(self.bus.get_object(BLUEZ, path), name)

    def adapter(self):
        for path, ifs in self.objects().items():
            if "org.bluez.Adapter1" in ifs:
                return path
        sys.exit("No Bluetooth adapter found")

    def find_device(self, address: str):
        for path, ifs in self.objects().items():
            d = ifs.get("org.bluez.Device1")
            if d and str(d["Address"]).upper() == address.upper():
                return path
        return None

    def device_path(self, address: str, seconds: float = 20):
        """BlueZ forgets unpaired devices ~30 s after their last advertisement, so look for it first."""
        path = self.find_device(address)
        if path:
            return path
        print(f"{address} not in BlueZ's cache; scanning up to {seconds:.0f}s for it ...")
        ad = self.iface(self.adapter(), "org.bluez.Adapter1")
        ad.SetDiscoveryFilter({"Transport": "le", "DuplicateData": False})
        try:
            ad.StartDiscovery()
        except self.dbus.DBusException as e:
            if "InProgress" not in str(e):
                raise
        try:
            deadline = time.time() + seconds
            while time.time() < deadline and not (path := self.find_device(address)):
                self.run_for(0.5)
        finally:
            try:
                ad.StopDiscovery()   # scanning while connecting slows or breaks LE connects on some controllers
            except self.dbus.DBusException:
                pass
        if not path:
            sys.exit(f"{address} was not seen advertising. Is it powered and in range?")
        return path

    def run_for(self, seconds: float):
        loop = self.GLib.MainLoop()
        self.GLib.timeout_add(int(seconds * 1000), loop.quit)
        loop.run()
        return loop


def cmd_scan(a) -> None:
    z = Bz()
    ad = z.iface(z.adapter(), "org.bluez.Adapter1")
    ad.SetDiscoveryFilter({"Transport": "le", "DuplicateData": False})
    try:
        ad.StartDiscovery()
    except z.dbus.DBusException as e:
        if "InProgress" not in str(e):
            raise
    print(f"Scanning {a.seconds}s ...")
    z.run_for(a.seconds)
    try:
        ad.StopDiscovery()
    except z.dbus.DBusException:
        pass
    found = 0
    for path, ifs in z.objects().items():
        d = ifs.get("org.bluez.Device1")
        if not d:
            continue
        mfr, sdata = d.get("ManufacturerData", {}), d.get("ServiceData", {})
        is_tuya = TUYA_MANUFACTURER_ID in mfr or SERVICE in {str(k).lower() for k in sdata}
        if not (is_tuya or a.all):
            continue
        found += is_tuya
        print(f"{'TUYA ' if is_tuya else '     '}{d['Address']}  name={str(d.get('Name', ''))!r}  rssi={d.get('RSSI', '?')}")
        for k, v in mfr.items():
            print(f"      manufacturer 0x{int(k):04x}: {hexs(bytes(v))}")
        for k, v in sdata.items():
            print(f"      service data {k}: {hexs(bytes(v))}")
    print(f"{found} Tuya device(s)")


class Link:
    """A connection to one module: connect without pairing, find the three characteristics."""

    def __init__(self, z: Bz, address: str) -> None:
        self.z, self.address = z, address
        self.path = z.device_path(address)
        self.dev = z.iface(self.path, "org.bluez.Device1")
        self.props = z.iface(self.path, "org.freedesktop.DBus.Properties")
        self.chars: dict[str, str] = {}
        self.disconnected = False

    def connect(self, attempts: int = 3) -> None:
        for attempt in range(1, attempts + 1):
            try:
                self.dev.Connect(timeout=40)
                break
            except self.z.dbus.DBusException as e:
                if "AlreadyConnected" in str(e):
                    break
                print(f"  connect attempt {attempt}/{attempts} failed: {str(e).splitlines()[0][:110]}")
                if attempt == attempts:
                    sys.exit("Could not connect. Move closer, and check no phone app is connected to the module.")
                try:
                    self.dev.Disconnect()
                except self.z.dbus.DBusException:
                    pass
                self.path = self.z.device_path(self.address)   # may have been dropped from the cache
                self.dev = self.z.iface(self.path, "org.bluez.Device1")
                self.props = self.z.iface(self.path, "org.freedesktop.DBus.Properties")
        for _ in range(60):
            if self.props.Get("org.bluez.Device1", "ServicesResolved"):
                break
            time.sleep(0.25)
        else:
            sys.exit("Connected but services did not resolve")
        for path, ifs in self.z.objects().items():
            c = ifs.get("org.bluez.GattCharacteristic1")
            if c and str(path).startswith(str(self.path)):
                self.chars[str(c["UUID"]).lower()] = str(path)

    def char(self, uuid: str):
        if uuid not in self.chars:
            sys.exit(f"Characteristic {uuid} not found; this module's GATT layout differs: {sorted(self.chars)}")
        return self.z.iface(self.chars[uuid], "org.bluez.GattCharacteristic1")

    def listen(self, on_value) -> None:
        def handler(iface, changed, _inv, path=None):
            if iface == "org.bluez.GattCharacteristic1" and "Value" in changed and path == self.chars.get(NOTIFY):
                on_value(bytes(changed["Value"]))
            if iface == "org.bluez.Device1" and changed.get("Connected") is False and path == self.path:
                self.disconnected = True
                print("  ! the device closed the link")
        self.z.bus.add_signal_receiver(handler, dbus_interface="org.freedesktop.DBus.Properties",
                                       signal_name="PropertiesChanged", path_keyword="path")

    def write(self, chunk: bytes) -> None:
        arr = self.z.dbus.Array([self.z.dbus.Byte(x) for x in chunk], signature="y")
        self.char(WRITE).WriteValue(arr, {"type": self.z.dbus.String("request")})

    def close(self) -> None:
        try:
            self.dev.Disconnect()
        except self.z.dbus.DBusException:
            pass


def cmd_inspect(a) -> None:
    z = Bz()
    link = Link(z, a.address)
    link.connect()
    print("Connected without pairing. GATT characteristics:")
    for uuid, path in sorted(link.chars.items()):
        flags = list(z.iface(path, "org.freedesktop.DBus.Properties").Get("org.bluez.GattCharacteristic1", "Flags"))
        print(f"  {uuid}  {','.join(map(str, flags))}")
    link.char(NOTIFY).StartNotify()
    print("Notifications enabled on", NOTIFY)
    try:
        value = bytes(link.char(READ).ReadValue({}))
        print(f"Read {READ}: {len(value)} bytes: {hexs(value)}  ascii={value.decode('ascii', 'replace')!r}")
    except z.dbus.DBusException as e:
        print("Read failed:", e)
    link.close()


def cmd_info(a) -> None:
    keys = {f.FLAG_LOGIN: f.login_key(a.local_key)}
    msg = f.build_message(1, 0, f.CODE_DEVICE_INFO, b"", keys[f.FLAG_LOGIN], f.FLAG_LOGIN)
    chunks = f.fragment(msg, a.protocol_version)
    print(f"Device-info request: {len(msg)} bytes in {len(chunks)} chunk(s), protocol version {a.protocol_version}")
    for i, c in enumerate(chunks):
        print(f"  tx[{i}] {hexs(c)}")
    if a.dry_run:
        return
    z = Bz()
    link = Link(z, a.address)
    link.connect()
    asm = f.Reassembler()

    def on_value(chunk: bytes) -> None:
        print(f"  rx chunk {hexs(chunk)}")
        full = asm.feed(chunk)
        if full is None:
            return
        print(f"  rx message ({len(full)} bytes) flag=0x{full[0]:02x}")
        try:
            m = f.parse_message(full, keys)
        except ValueError as e:
            print(f"  could not decrypt with the supplied key ({e}); raw: {hexs(full)}")
            return
        print(f"  decoded: code=0x{m.code:04x} seq={m.seq} response_to={m.response_to} data={hexs(m.data)}")
        if m.code == f.CODE_DEVICE_INFO and len(m.data) >= 46:
            d = m.data
            print(f"    device version {d[0]}.{d[1]}, protocol {d[2]}.{d[3]}, flags {d[4]:#04x}, bound={d[5] != 0}, "
                  f"hardware {d[12]}.{d[13]}")

    link.listen(on_value)
    link.char(NOTIFY).StartNotify()
    for c in chunks:
        link.write(c)
        time.sleep(0.05)
    print(f"Sent. Waiting {a.wait}s for a reply ...")
    z.run_for(a.wait)
    if not link.disconnected:
        link.close()


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("scan"); s.add_argument("--seconds", type=float, default=15); s.add_argument("--all", action="store_true")
    s.set_defaults(fn=cmd_scan)
    i = sub.add_parser("inspect"); i.add_argument("address"); i.set_defaults(fn=cmd_inspect)
    n = sub.add_parser("info"); n.add_argument("address")
    n.add_argument("--local-key", default="000000", help="first 6 chars of the account's local key (placeholder by default)")
    n.add_argument("--protocol-version", type=int, default=2); n.add_argument("--wait", type=float, default=10)
    n.add_argument("--dry-run", action="store_true", help="print the frames, do not touch Bluetooth")
    n.set_defaults(fn=cmd_info)
    a = p.parse_args()
    a.fn(a)


if __name__ == "__main__":
    main()
