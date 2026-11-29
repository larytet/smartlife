# Tuya App SDK account client (Python)

Signs and encrypts requests the way the Tuya App SDK does, using this app's own keys. Verified against the SDK's own
debug log (same parameter set, same `chKey`), and accepted by Tuya EU for `send-code`. See `protocols/protocols.md` §4.

    python3.11 tools/tuya_sdk/generate_tuya_bitmap_key.py [--write-toml]   # once; needs app/libs security AAR
    python3.11 tools/tuya_sdk/tuya_sdk_account.py send-code --email you@example.com --country-code 972
    python3.11 tools/tuya_sdk/tuya_sdk_account.py register  --email you@example.com --country-code 972 --output session.json

The generated `_tuya_bitmap_key.py` is a secret derived from the app key; it is git-ignored. Needs `cryptography`.
