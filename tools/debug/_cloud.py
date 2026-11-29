"""Shared helpers for the debug scripts. Run them from anywhere; they find tuya.toml at the repository root."""
from __future__ import annotations

import os
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
import tuya_account_devices as t  # noqa: E402


def connect() -> "t.Api":
    """An API client using the project keys in tuya.toml [cloud] and a project-level token (no account password)."""
    cfg = t.read_toml(str(ROOT / "tuya.toml")).get("cloud") or sys.exit("tuya.toml has no [cloud] section")
    api = t.Api(t.HOSTS[cfg.get("region", "eu")], cfg["access_id"], cfg["access_secret"])
    r = api.call("GET", "/v1.0/token?grant_type=1")
    if not r.get("success"):
        sys.exit(f"Could not get a project token: code={r.get('code')} msg={r.get('msg')!r}")
    api.token = r["result"]["access_token"]
    return api


def devices(api) -> list[dict]:
    r = api.call("GET", "/v1.0/iot-01/associated-users/devices?size=50")
    if not r.get("success"):
        sys.exit(f"Could not list devices: code={r.get('code')} msg={r.get('msg')!r}")
    return r["result"]["devices"]


def pick(devs: list[dict], name: str | None) -> list[dict]:
    """All devices, or those whose name contains [name] (case-insensitive)."""
    chosen = [d for d in devs if not name or name.lower() in d.get("name", "").lower()]
    if not chosen:
        sys.exit(f"No device matches {name!r}. Linked devices: {[d.get('name', '').strip() for d in devs]}")
    return chosen


def mask(value: str, keep: int = 4) -> str:
    return value[:keep] + "..." if value else ""
