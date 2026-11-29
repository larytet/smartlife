# Debug scripts

What was used to bring up, diagnose and verify pairing of the EARU module, kept so the steps can be repeated. All are
read-only unless stated. None contains a secret; they read `tuya.toml` at the repository root (gitignored) and print
identifiers masked.

| Script | Answers |
|---|---|
| `radio_check.sh [package]` | Is the module in AP mode (open `SmartLife-XXXX` hotspot)? Is it advertising over Bluetooth? Which band is the laptop on? What does the phone's own Wi-Fi scan see, is location on, which permissions did the app get? |
| `../tuya_ble_probe.py scan / inspect / info` | Bluetooth: advertisement, connect without pairing, GATT table, what the module does with a device-info request. |
| `../tuya_ap.py --diagnose / --probe / --send` | AP mode: join the hotspot, read the module's v3.5 broadcast, show its TLS ClientHello, and (with `--send`) provision it. Takes the laptop offline for about a minute. |
| `cloud_device.py` | What the cloud holds for a device: reported data points, units and scales from its specification, and how often it reports. |
| `cloud_timers.py` | The schedules held in the cloud, including ones set in other apps. |
| `pairing_token_check.py` | Can the project get a pairing token for the linked account (no password needed)? |
| `cloud_switch_test.py --yes` | **Switches real hardware**: on, wait for the device to confirm, off. Always ends with off. |
| `phone_app_check.sh <package>` | Does the app start and stay alive on the connected phone? Prints crash text if not. |
| `fetch_reference_sources.sh` | Downloads the official Tuya sources the protocol notes were derived from into `.reference/`. |

## What each one taught us
- `radio_check.sh`: the phone saw the hotspot at a strong signal with location on and permissions granted, so the
  failure was on the screen, not the radio.
- `tuya_ble_probe.py info`: a wrongly keyed Bluetooth message is silently ignored (no reply, no disconnect).
- `tuya_ap.py --diagnose`: the module opens the TLS handshake itself as the client, so the phone must be the TLS server.
- `cloud_device.py`: a meter's readings are reported only every ~30 minutes, so the app says "last reported".
- `cloud_timers.py`: schedules set in the Smart Life app are visible to the project, so no account password is needed.
- `phone_app_check.sh`: caught a start-up crash of the real build that no emulator test of the demo build could see.
