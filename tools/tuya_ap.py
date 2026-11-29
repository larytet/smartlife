#!/usr/bin/env python3
"""Tuya AP-mode Wi-Fi provisioning sender (Linux, NetworkManager, openssl). See protocols/EARU/ap-mode.md.

The module in AP mode (LED slow blink) broadcasts an open hotspot such as `SmartLife-XXXX`. This tool joins it, reads
the module's own broadcast to learn its firmware generation, then sends the Wi-Fi name, password and cloud pairing
token over TLS with a fixed public pre-shared key, exactly as Tuya's reference device firmware expects.

  python3 tools/tuya_ap.py                    # DRY RUN: builds the frame, prints the plan, changes nothing
  python3 tools/tuya_ap.py --probe            # joins the hotspot, prints the module's broadcast, rejoins your network
  WIFI_SSID='...' WIFI_PASSWORD='...' python3 tools/tuya_ap.py --send

WARNING: --probe and --send move THIS machine's Wi-Fi onto the module's hotspot, which has no internet. The machine is
offline for roughly 20 to 40 seconds, then the previous connection is restored (also on errors). The pairing token is
fetched BEFORE leaving your network. Nothing secret is printed.

Frame format and constants are from Tuya's open-source TuyaOpen / TuyaOpen-Core (Apache-2.0). NOT yet run against the
EARU module.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import select
import socket
import struct
import subprocess
import sys
import time

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

try:
    from tools import tuya_account_devices as acct
    from tools import tuya_ez as ez
except ImportError:
    import tuya_account_devices as acct
    import tuya_ez as ez

APP_KEY = hashlib.md5(b"OXLvslCvUxcTPLGO").digest()        # fixed, public (TuyaOpen ap_netcfg.c)
HEAD, TAIL = b"\x00\x00\x66\x99", b"\x00\x00\x99\x66"
FRM_DISCOVERY, FRM_AP_CFG_WF_V40 = 0x11, 0x14
DISCOVERY_PORT, CONFIG_PORT = 6667, 6668
PSK_HEX, PSK_IDENTITY = b"123456".hex(), "psk_identity"   # fixed, public default PSK
AD_LEN = 14   # version/reserved(1) + reserved(1) + sequence(4) + type(4) + length(4)


# ---------------------------------------------------------------- v3.5 frame
def serialize(seq: int, ftype: int, plaintext: bytes, key: bytes = APP_KEY, nonce: bytes | None = None) -> bytes:
    """HEAD | AD(14) | nonce(12) | AES-128-GCM ciphertext | tag(16) | TAIL; AD is authenticated, not encrypted."""
    nonce = nonce if nonce is not None else os.urandom(12)
    ad = struct.pack(">BBIII", 0, 0, seq, ftype, 12 + len(plaintext) + 16)
    return HEAD + ad + nonce + AESGCM(key).encrypt(nonce, plaintext, ad) + TAIL


def frame_length_from_head(first18: bytes) -> int:
    """Total frame size once the first 18 bytes (HEAD + AD) are known."""
    if first18[:4] != HEAD:
        raise ValueError("bad frame head")
    (length,) = struct.unpack(">I", first18[14:18])
    return 18 + length + 4


def parse(frame: bytes, key: bytes = APP_KEY) -> tuple[int, int, bytes]:
    if len(frame) < 18 + 12 + 16 + 4 or frame[:4] != HEAD or frame[-4:] != TAIL:
        raise ValueError("not a v3.5 frame")
    ad = frame[4:18]
    _, _, seq, ftype, length = struct.unpack(">BBIII", ad)
    if length != len(frame) - 18 - 4:
        raise ValueError("frame length mismatch")
    return seq, ftype, AESGCM(key).decrypt(frame[18:30], frame[30:-4], ad)   # raises InvalidTag if tampered


def config_plaintext(ssid: str, password: str, region: str, token: str, secret: str) -> bytes:
    """Phone-to-device payload: bare JSON (the device parses the decrypted data directly, no return-code prefix)."""
    token_group = region + token + secret      # region(2) + token(8) + key(4): the device field holds up to 16 chars
    if len(token_group) > 16:
        raise ValueError("token group longer than the device's 16-character field")
    body = {"ssid": ssid, "token": token_group}
    if password:
        body["passwd"] = password               # omitted for an open network
    return json.dumps(body, separators=(",", ":")).encode()


def redact(info: dict) -> str:
    """One-line preview of a device payload with identifiers hidden."""
    hidden = {"uuid", "gwId", "token", "localKey", "ssid", "passwd", "ip"}
    return json.dumps({k: ("..." if k in hidden else v) for k, v in info.items()})[:240]


def decode_device_payload(plaintext: bytes) -> tuple[int, dict | None]:
    """Device-to-phone payload: ret_code (4 bytes, little-endian) then optional JSON."""
    code = int.from_bytes(plaintext[:4], "little")
    rest = plaintext[4:].rstrip(b"\0")
    return code, (json.loads(rest) if rest else None)


# ---------------------------------------------------------------- network helpers
def run(*cmd: str, check: bool = True, timeout: int = 60) -> subprocess.CompletedProcess:
    return subprocess.run(cmd, capture_output=True, text=True, check=check, timeout=timeout)


def active_wifi() -> tuple[str, str]:
    for line in run("nmcli", "-t", "-f", "NAME,TYPE,DEVICE", "connection", "show", "--active").stdout.splitlines():
        parts = line.rsplit(":", 2)
        if len(parts) == 3 and parts[1] == "802-11-wireless":
            return parts[0].replace("\\:", ":"), parts[2]
    sys.exit("No active Wi-Fi connection to return to afterwards.")


def find_hotspot() -> str:
    out = run("nmcli", "-t", "-f", "SSID", "dev", "wifi", "list", "--rescan", "yes").stdout.splitlines()
    for ssid in out:
        if ssid.lower().startswith(("smartlife-", "sl-")):
            return ssid
    sys.exit("No Tuya setup hotspot (SmartLife-XXXX) is visible. Is the module in AP mode (slow blink)?")


def gateway(dev: str) -> str:
    for _ in range(20):
        out = run("ip", "-4", "route", "show", "default", "dev", dev, check=False).stdout.split()
        if "via" in out:
            return out[out.index("via") + 1]
        time.sleep(1)
    sys.exit("Joined the hotspot but got no address from the module.")


def listen_discovery(seconds: float) -> tuple[dict | None, str | None]:
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    s.bind(("", DISCOVERY_PORT))
    end = time.time() + seconds
    try:
        while time.time() < end:
            r, _, _ = select.select([s], [], [], 0.5)
            if not r:
                continue
            data, addr = s.recvfrom(4096)
            try:
                _, ftype, pt = parse(data)
                code, info = decode_device_payload(pt)
            except Exception:
                continue
            if info and ftype == FRM_DISCOVERY:
                return info, addr[0]
    finally:
        s.close()
    return None, None


def _read_exact(fd: int, n: int, deadline: float) -> bytes:
    buf = b""
    while len(buf) < n:
        left = deadline - time.time()
        if left <= 0 or not select.select([fd], [], [], left)[0]:
            raise TimeoutError("no reply from the module")
        chunk = os.read(fd, n - len(buf))
        if not chunk:
            raise ConnectionError("connection closed")
        buf += chunk
    return buf


SUITE_NAMES = {
    0x008C: "PSK-AES128-CBC-SHA", 0x008D: "PSK-AES256-CBC-SHA", 0x00A8: "PSK-AES128-GCM-SHA256",
    0x00A9: "PSK-AES256-GCM-SHA384", 0x00AE: "PSK-AES128-CBC-SHA256", 0x00AF: "PSK-AES256-CBC-SHA384",
    0xC0A4: "PSK-AES128-CCM", 0xC0A5: "PSK-AES256-CCM", 0xC0A8: "PSK-AES128-CCM8", 0xC0A9: "PSK-AES256-CCM8",
    0xC035: "ECDHE-PSK-AES128-CBC-SHA", 0xC037: "ECDHE-PSK-AES128-CBC-SHA256", 0xCCAB: "PSK-CHACHA20-POLY1305",
    0xCCAC: "ECDHE-PSK-CHACHA20-POLY1305", 0x00FF: "EMPTY_RENEGOTIATION_INFO_SCSV",
}


def parse_client_hello(rec: bytes) -> dict | None:
    """Reads the first TLS record when it is a ClientHello: protocol version, offered cipher suites, extension ids."""
    if len(rec) < 44 or rec[0] != 0x16 or rec[5] != 0x01:
        return None
    body = rec[9:9 + int.from_bytes(rec[6:9], "big")]
    off = 2 + 32
    off += 1 + body[off]                                              # session id
    n = int.from_bytes(body[off:off + 2], "big")
    suites = [int.from_bytes(body[off + 2 + i:off + 4 + i], "big") for i in range(0, n, 2)]
    off += 2 + n
    off += 1 + body[off]                                              # compression methods
    exts: list[int] = []
    if off + 2 <= len(body):
        end = off + 2 + int.from_bytes(body[off:off + 2], "big")
        off += 2
        while off + 4 <= end:
            exts.append(int.from_bytes(body[off:off + 2], "big"))
            off += 4 + int.from_bytes(body[off + 2:off + 4], "big")
    return {"version": body[:2].hex(), "suites": suites, "extensions": exts}


def describe_hello(h: dict | None) -> str:
    if not h:
        return "the module did not send a TLS ClientHello first"
    names = ", ".join(SUITE_NAMES.get(c, f"0x{c:04x}") for c in h["suites"])
    return f"module's ClientHello: version {h['version']}, suites [{names}], extensions {h['extensions']}"


def _pump(src: socket.socket, dst: socket.socket, first: list | None = None) -> None:
    try:
        while True:
            data = src.recv(4096)
            if not data:
                break
            if first is not None and not first:
                first.append(data)
            dst.sendall(data)
    except OSError:
        pass
    finally:
        for sock in (src, dst):
            try:
                sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass


def tls_psk_exchange(host: str, frame: bytes, timeout: float = 20, port: int | None = None) -> list[bytes]:
    """The module starts the TLS handshake itself: it sends a ClientHello as soon as we connect. So on this TCP
    connection WE are the TLS server. Python 3.10 has no TLS-PSK, so run `openssl s_server` on a local port and relay
    the module's bytes to it; the frame goes to the module through s_server's stdin and the reply comes back on stdout."""
    import threading
    port = port or CONFIG_PORT
    with socket.socket() as t:
        t.bind(("127.0.0.1", 0))
        local = t.getsockname()[1]
    srv = subprocess.Popen(
        ["openssl", "s_server", "-accept", f"127.0.0.1:{local}", "-psk", PSK_HEX, "-psk_identity", PSK_IDENTITY,
         "-nocert", "-quiet", "-cipher", "PSK:@SECLEVEL=0"],
        stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    first: list[bytes] = []
    socks: list[socket.socket] = []
    try:
        srv.stdin.write(frame)
        srv.stdin.flush()
        a = None
        for _ in range(30):                                         # wait for s_server to listen
            try:
                a = socket.create_connection(("127.0.0.1", local), 2)
                break
            except OSError:
                time.sleep(0.1)
        if a is None:
            raise RuntimeError("local openssl s_server did not start")
        b = socket.create_connection((host, port), 8)
        socks += [a, b]
        threading.Thread(target=_pump, args=(b, a, first), daemon=True).start()
        threading.Thread(target=_pump, args=(a, b), daemon=True).start()
        deadline = time.time() + timeout
        frames: list[bytes] = []
        while True:
            try:
                head = _read_exact(srv.stdout.fileno(), 18, deadline)
                rest = _read_exact(srv.stdout.fileno(), frame_length_from_head(head) - 18, deadline)
            except TimeoutError:
                if frames:
                    return frames                    # the module said something, then went quiet
                raise
            frames.append(head + rest)
            if struct.unpack(">I", head[10:14])[0] == FRM_AP_CFG_WF_V40:
                return frames                        # the answer to our config frame
            deadline = min(deadline, time.time() + 6)   # other frames (status reports): wait a little longer for it
    except Exception as e:
        err = b""
        if srv.poll() is not None and srv.stderr:
            err = srv.stderr.read()[-400:]
        raise RuntimeError(f"TLS-PSK exchange failed: {type(e).__name__}: {e}. {describe_hello(parse_client_hello(first[0]) if first else None)}. "
                           f"openssl: {err.decode(errors='replace').strip() or 'no error text'}") from e
    finally:
        for sock in socks:
            sock.close()
        srv.kill()
        srv.wait()


def diagnose(host: str) -> None:
    """Record how the module opens a connection: opens one TCP connection per port and reads what the module sends
    first. Nothing is sent."""
    for port in (6668, 7001):
        try:
            with socket.create_connection((host, port), timeout=4) as c:
                c.settimeout(3)
                try:
                    first = c.recv(1024)
                except socket.timeout:
                    first = b""
            print(f"  tcp/{port}: open; {describe_hello(parse_client_hello(first))}")
        except OSError as e:
            print(f"  tcp/{port}: {type(e).__name__}: {e}")


# ---------------------------------------------------------------- main
def main() -> None:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--probe", action="store_true", help="join the hotspot and read the module's broadcast only")
    p.add_argument("--send", action="store_true", help="join the hotspot and send the Wi-Fi setup")
    p.add_argument("--diagnose", action="store_true",
                   help="join the hotspot and record how the module answers on its config ports; sends no credentials")
    p.add_argument("--hotspot", help="hotspot name (default: the first SmartLife-XXXX visible)")
    p.add_argument("--wait", type=int, default=180, help="seconds to wait for the device to appear in the cloud")
    a = p.parse_args()

    ssid, password = os.environ.get("WIFI_SSID", ""), os.environ.get("WIFI_PASSWORD")
    if a.send and (not ssid or password is None):
        sys.exit("Set WIFI_SSID and WIFI_PASSWORD in the environment first (your 2.4 GHz network).")

    cfg = acct.read_toml("tuya.toml")["cloud"]
    api = acct.Api(acct.HOSTS[cfg.get("region", "eu")], cfg["access_id"], cfg["access_secret"])
    api.token = api.call("GET", "/v1.0/token?grant_type=1")["result"]["access_token"]

    if not (a.probe or a.send or a.diagnose):
        tok = {"region": "EU", "token": "00000000", "secret": "0000"}
        pt = config_plaintext(ssid or "dry-run", password or "dry-run", **tok)
        fr = serialize(1, FRM_AP_CFG_WF_V40, pt)
        print("DRY RUN: nothing is changed or sent.")
        print(f"Would send a {len(fr)}-byte v3.5 frame (type 0x14) over TLS-PSK to the module on port {CONFIG_PORT}.")
        print("Then: --probe joins the hotspot and reads the module's broadcast; --send also sends the setup.")
        return

    token = ez.fetch_token(api) if a.send else None              # while we still have internet
    before = ez.device_ids(api) if a.send else set()
    prev, dev = active_wifi()
    existing = run("nmcli", "-t", "-f", "NAME", "connection", "show").stdout.splitlines()
    hotspot = a.hotspot or find_hotspot()
    print(f"Joining {hotspot!r}. This machine is OFFLINE until it returns to {prev!r} ...", flush=True)
    result: str | None = None
    try:
        run("nmcli", "device", "wifi", "connect", hotspot, "ifname", dev, timeout=90)
        host = gateway(dev)
        print(f"Joined; module at {host}. Listening for its broadcast ...", flush=True)
        info, src = listen_discovery(12)
        if not info:
            sys.exit("The module did not broadcast (listened 12 s). It may be an older generation or not in AP mode.")
        shown = {k: (v if k != "uuid" else (str(v)[:4] + "...")) for k, v in info.items()}
        print("Module says:", json.dumps(shown))
        if str(info.get("version")) != "3.5" and not a.diagnose:
            sys.exit(f"Module reports version {info.get('version')!r}. Only the 3.5 (TLS-PSK) scheme is implemented.")
        if a.diagnose:
            print("Diagnosing the module's config ports (nothing sensitive is sent):", flush=True)
            diagnose(host)
        if a.send:
            pt = config_plaintext(ssid, password, token["region"], token["token"], token["secret"])
            frames = tls_psk_exchange(host, serialize(1, FRM_AP_CFG_WF_V40, pt))
            summary = []
            for fr in frames:
                _, ftype, rpt = parse(fr)
                code, info = decode_device_payload(rpt)
                summary.append((ftype, code))
                print(f"  module frame: type {ftype:#x}, return code {code}" + (f", {redact(info)}" if info else ""))
            # 0x14 with code 0 is the direct answer; 0x1e frames are the module's network-config status reports.
            ok = any(t == FRM_AP_CFG_WF_V40 and c == 0 for t, c in summary) or all(c == 0 for _, c in summary)
            result = "accepted" if ok else f"rejected ({summary})"
            print(f"Module replied: {result}")
    finally:
        print("Restoring your Wi-Fi ...", flush=True)
        run("nmcli", "connection", "up", prev, check=False, timeout=90)
        if hotspot not in existing:
            run("nmcli", "connection", "delete", "id", hotspot, check=False)

    if a.send and result == "accepted":
        deadline = time.time() + a.wait
        print(f"Waiting up to {a.wait}s for the device to register with the cloud ...", flush=True)
        while time.time() < deadline:
            try:
                new = ez.device_ids(api) - before
            except Exception:
                new = set()
            if new:
                for d in api.call("GET", "/v1.0/iot-01/associated-users/devices?size=50")["result"]["devices"]:
                    if d["id"] in new:
                        print(f"PAIRED: {d.get('name')!r} online={d.get('online')} category={d.get('category')} product_id={d.get('product_id')}")
                return
            time.sleep(5)
        print("The module accepted the setup but has not appeared in the cloud yet. Give it a minute and re-check.")


if __name__ == "__main__":
    main()
