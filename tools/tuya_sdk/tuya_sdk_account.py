#!/usr/bin/env python3.11
"""Experimental Linux client for Tuya Android App SDK email accounts.

Uses your own app's keys, generated bitmap key and signing certificate. Does not use
Cloud Access ID/Secret. Requires Python >=3.11 and cryptography.
"""
from __future__ import annotations

import argparse
import base64
import getpass
import gzip
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
import urllib.parse
import urllib.request
import uuid

from _tuya_bitmap_key import APP_KEY_SHA256, BITMAP_KEY



class ProtocolError(Exception):
    pass


def normalize_fingerprint(value):
    value = value.replace(":", "").strip()
    if not re.fullmatch(r"[0-9a-fA-F]{64}", value):
        raise ProtocolError("Certificate SHA-256 must be 64 hexadecimal digits")
    return ":".join(value[i:i+2].upper() for i in range(0, 64, 2))


def certificate_from_apk(apk, apksigner=None):
    executable = apksigner or shutil.which("apksigner")
    if not executable:
        candidates = sorted((Path.home()/"Android/Sdk/build-tools").glob("*/apksigner"))
        executable = str(candidates[-1]) if candidates else None
    if not executable:
        raise ProtocolError("Specify --cert-sha256 or install Android build-tools/apksigner")
    proc = subprocess.run([executable, "verify", "--print-certs", str(apk)], capture_output=True, text=True)
    if proc.returncode:
        raise ProtocolError("APK signature verification failed")
    match = re.search(r"Signer #1 certificate SHA-256 digest: ([a-fA-F0-9]+)", proc.stdout)
    if not match:
        raise ProtocolError("Could not read APK certificate fingerprint")
    return normalize_fingerprint(match[1])


SIGNED_FIELDS = set("a v lat lon lang deviceId appVersion ttid isH5 h5Token os clientId postData time requestId et n4h5 sid chKey sp".split())


def canonical_request(params):
    fields = []
    for key in sorted(SIGNED_FIELDS & params.keys()):
        value = str(params[key])
        if not value:
            continue
        if key == "postData":
            digest = hashlib.md5(value.encode()).hexdigest()
            value = digest[8:16] + digest[:8] + digest[24:] + digest[16:24]
        fields.append(key + "=" + value)
    return "||".join(fields).encode()


class SdkClient:
    def __init__(self, app_key, app_secret, package, fingerprint, bitmap_key,
                 endpoint, transport="python", sdk_version="7.11.3", device_id=None,
                 app_version="0.4.1"):
        parsed = urllib.parse.urlsplit(endpoint)
        if parsed.scheme != "https" or parsed.username or parsed.password or parsed.query or parsed.fragment:
            raise ProtocolError("Endpoint must be an HTTPS URL without credentials/query/fragment")
        if not parsed.hostname or not any(parsed.hostname.endswith("."+d) for d in ("tuyaeu.com", "tuyaus.com", "tuyacn.com", "tuyain.com", "tuya.com")):
            raise ProtocolError("Endpoint must be a Tuya domain")
        self.app_key = app_key
        self.fingerprint = normalize_fingerprint(fingerprint)
        identity = package.encode() + b"_" + self.fingerprint.encode()
        self.signing_key = identity + b"_" + bitmap_key + b"_" + app_secret.encode()
        self.ch_key = hmac.new(app_key.encode(), identity, hashlib.sha256).hexdigest()[8:16]
        self.endpoint, self.transport, self.sdk_version = endpoint, transport, sdk_version
        self.app_version = app_version
        self.device_id = device_id or os.urandom(22).hex()

    def encryption_key(self, request_id, ecode=None):
        material = self.signing_key + (b"_" + ecode.encode() if ecode else b"")
        return hmac.new(request_id.encode(), material, hashlib.sha256).hexdigest()[:16].encode()

    def prepare(self, api, version, payload, sid=None, ecode=None, extra=None):
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
        request_id = str(uuid.uuid4())
        if api.startswith("thing"):   # ThingApiParams.checkAPIName rewrites the prefix
            api = "smartlife" + api[len("thing"):]
        key = self.encryption_key(request_id, ecode)
        nonce = os.urandom(12)
        encrypted = None
        if payload is not None:
            clear = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode()
            encrypted = base64.b64encode(nonce + AESGCM(key).encrypt(nonce, clear, None)).decode()
        params = {"a": api, "v": version, "clientId": self.app_key,
                  "os": "Android", "appVersion": self.app_version, "sdkVersion": self.sdk_version,
                  "deviceCoreVersion": self.sdk_version, "osSystem": "12", "platform": "LM-G850",
                  "lang": "en_GB", "deviceId": self.device_id, "requestId": request_id,
                  "time": str(int(time.time())), "et": "3", "chKey": self.ch_key,
                  "channel": "sdk", "timeZoneId": "Asia/Jerusalem",
                  "ttid": "android", "cp": "gzip", "nd": "1",
                  "bizData": '{"brand":"lge","customDomainSupport":"1","nd":"1","sdkInt":"31"}'}
        if encrypted is not None:
            params["postData"] = encrypted
        if sid:
            params["sid"] = sid
        params.update(extra or {})
        params["sign"] = hmac.new(self.signing_key, canonical_request(params), hashlib.sha256).hexdigest()
        return urllib.parse.urlencode(params).encode(), key

    def exchange(self, form, endpoint=None):
        request_id = urllib.parse.parse_qs(form.decode())["requestId"][0]
        headers = {"Content-Type": "application/x-www-form-urlencoded",
                   "x-client-trace-id": request_id}
        if self.transport == "curl":
            proc = subprocess.run(["curl", "--silent", "--show-error", "--fail", "--max-time", "30",
                                   *[arg for k, v in headers.items() for arg in ("--header", f"{k}: {v}")],
                                   "--data-binary", "@-", endpoint or self.endpoint],
                                  input=form, capture_output=True)
            if proc.returncode:
                raise ProtocolError(f"curl failed ({proc.returncode}); no automatic retry")
            return json.loads(proc.stdout)
        class NoRedirect(urllib.request.HTTPRedirectHandler):
            def redirect_request(self, *args, **kwargs):
                return None
        request = urllib.request.Request(endpoint or self.endpoint, data=form, headers=headers)
        with urllib.request.build_opener(NoRedirect).open(request, timeout=30) as response:
            return json.load(response)

    def decode_response(self, response, key):
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
        if isinstance(response.get("result"), str) and response.get("sign") and "t" in response:
            signed = f"result={response['result']}||t={response['t']}||{key.decode()}"
            expected = hashlib.md5(signed.encode()).hexdigest()
            if not hmac.compare_digest(expected, response["sign"].lower()):
                raise ProtocolError("Response signature verification failed")
            raw = base64.b64decode(response["result"], validate=True)
            clear = AESGCM(key).decrypt(raw[:12], raw[12:], None)
            if clear.startswith(b"\x1f\x8b"):
                clear = gzip.decompress(clear)
            response = json.loads(clear)
        elif response.get("success") is True:
            raise ProtocolError("Refusing unauthenticated success response")
        if response.get("success") is not True:
            raise ProtocolError(f"Tuya {response.get('errorCode', response.get('code'))}: "
                                f"{response.get('errorMsg', response.get('msg', 'request rejected'))}")
        return response.get("result")

    def call(self, api, version, payload, session=None, extra=None):
        """`session` is {"sid", "ecode", "endpoint"} from [login]; without it the call is anonymous."""
        session = session or {}
        form, key = self.prepare(api, version, payload, session.get("sid"), session.get("ecode"), extra)
        try:
            return self.decode_response(self.exchange(form, session.get("endpoint")), key)
        except ProtocolError as exc:
            raise ProtocolError(f"{api} v{version} via {self.endpoint}: {exc}") from exc

    @staticmethod
    def session_from(user, fallback_endpoint):
        """The user record from login carries the session id, ecode and the regional gateway (domain.mobileApiUrl)."""
        domain = (user.get("domain") or {}).get("mobileApiUrl", "")
        endpoint = domain.rstrip("/") + "/api.json" if domain else fallback_endpoint
        return {"sid": user["sid"], "ecode": user.get("ecode"), "endpoint": endpoint}

    def send_code(self, email, country, region=""):
        if not region:
            # The Android app calls getRegisterEmailValidateCode for signup.
            return self.call("thing.m.user.email.auth.code", "1.0",
                             {"countryCode": country, "email": email})
        payload = {"countryCode": country, "username": email, "codeType": 1}
        if region:
            payload["server"] = region
        return self.call("thing.m.user.username.code.get", "3.0", payload)

    def password_request(self, email, country, password, code=None):
        from cryptography.hazmat.primitives.asymmetric import padding, rsa
        token = self.call("thing.m.user.username.token.get", "2.0",
                          {"countryCode": country, "username": email, "isUid": False})
        public_key = rsa.RSAPublicNumbers(int(token["exponent"]), int(token["publicKey"])).public_key()
        password_hash = hashlib.md5(password.encode()).hexdigest().encode()
        encrypted = public_key.encrypt(password_hash, padding.PKCS1v15()).hex()
        payload = {"countryCode": country, "email": email, "passwd": encrypted,
                   "token": token["token"], "ifencrypt": 1, "options": '{"group": 1}'}
        if code is not None:
            payload["authCode"] = code
            return self.call("thing.m.user.email.register", "2.0", payload)
        return self.call("thing.m.user.email.password.login", "3.0", payload)


def save_private(path, data):
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "w") as output:
        json.dump(data, output, indent=2)
        output.flush()
        os.fsync(output.fileno())


def main():
    root = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("check", "probe", "send-code", "register", "login", "signup"))
    parser.add_argument("--config", type=Path, default=root/"tuya.toml")
    parser.add_argument("--apk", type=Path, default=root/"app/build/outputs/apk/release/app-release.apk")
    parser.add_argument("--app-version", help="Android versionName (current build: 0.4.1)")
    parser.add_argument("--cert-sha256")
    parser.add_argument("--apksigner")
    parser.add_argument("--endpoint", default="https://a1.tuyaeu.com/api.json")
    parser.add_argument("--transport", choices=("python", "curl"), default="python")
    parser.add_argument("--email")
    parser.add_argument("--country-code")
    parser.add_argument("--region", default="")
    parser.add_argument("--output", type=Path, help="New private session file (must not exist)")
    args = parser.parse_args()
    if args.action != "check" and not args.country_code:
        parser.error("--country-code is required")
    if args.action in ("send-code", "register", "login", "signup") and not args.email:
        parser.error("--email is required")
    if args.action in ("register", "login", "signup"):
        if not args.output or args.output.exists():
            parser.error("--output must name a new session file")
    import tomllib
    cfg = tomllib.loads(args.config.read_text())
    fingerprint = args.cert_sha256 or certificate_from_apk(args.apk, args.apksigner)
    if hashlib.sha256(cfg["android"]["app_key"].encode()).hexdigest() != APP_KEY_SHA256:
        raise ProtocolError("AppKey changed; rerun generate_tuya_bitmap_key.py")
    client = SdkClient(cfg["android"]["app_key"], cfg["android"]["app_secret"],
                       cfg["app"]["package"], fingerprint, BITMAP_KEY, args.endpoint, args.transport,
                       str(cfg["app"].get("sdk_version", "7.11.3")),
                       app_version=args.app_version or str(cfg["app"].get("version_name", "0.4.1")))
    if args.action == "check":
        print(f"Loaded generated {len(BITMAP_KEY)}-byte bitmap key.")
        print("Package:", cfg["app"]["package"])
        print("App version:", client.app_version)
        print("Certificate SHA-256:", client.fingerprint)
        print("Local configuration check passed; no network request sent.")
        return
    if args.action == "probe":
        result = client.call("thing.m.user.region.list", "3.0", {"countryCode": args.country_code})
        print(json.dumps(result, indent=2))
        return
    if args.action in ("send-code", "signup"):
        client.send_code(args.email, args.country_code, args.region)
        print("Registration verification code sent.")
        if args.action == "send-code":
            return
    password = getpass.getpass("Account password: ")
    if not password:
        raise ProtocolError("Password must not be empty")
    code = None
    if args.action in ("register", "signup"):
        if password != getpass.getpass("Repeat password: "):
            raise ProtocolError("Passwords do not match")
        code = getpass.getpass("Email verification code: ").strip()
        if not code:
            raise ProtocolError("Verification code must not be empty")
    user = client.password_request(args.email, args.country_code, password, code)
    save_private(args.output, {"email": args.email, "countryCode": args.country_code,
                               "endpoint": client.endpoint, "deviceId": client.device_id, "user": user})
    print("Registration succeeded." if code else "Login succeeded.")
    print("Session saved to", args.output, "(permissions 0600; password not stored).")


if __name__ == "__main__":
    try:
        main()
    except (ProtocolError, OSError, ValueError, KeyError) as exc:
        print(f"Error: {exc}", file=sys.stderr)
        sys.exit(1)
