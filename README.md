# smartlife

Home-automation app similar to Tuya Smart Life. Controls Tuya WiFi devices (first target: a WiFi relay).

**Status:** one Android build with no devices, addresses or accounts inside. Devices come from **share codes**
(QR or pasted text) or from **pairing** with Tuya project keys (a compiled-in default, replaceable in Settings). Control
is over the local network (protocol 3.5, `protocols/EARU/lan-3.5.md`), not the Tuya cloud. LAN control is unit-tested
against a stand-in device and not yet confirmed on a real relay.

## Target hardware
Switches (WiFi relays) from the OEM EARU that the app is being developed against:
- EAWCBT-J
- EAWCBT-P
- EAYCBM-TY-WF-1P

## Layout
- `app/` - Android app (Kotlin, Jetpack Compose, single module)
  - `domain/` - models, repository interfaces, `RoutingDeviceController` (LAN first, cloud fallback)
  - `data/fake/` - demo backend; `data/lan/` - Tuya LAN 3.3 framing and client; `data/ble/` - BLE scanner
  - `ui/` - theme (colors from `theme/tokens.json`) and screens
- `theme/tokens.json` - colors taken from Smart Life 7.13.3 (a unit test keeps the app in sync)
- `doc/` - local design notes and test plan, not tracked (see .gitignore)

## Build and test
```
./gradlew :app:testDebugUnitTest            # unit tests (JVM)
./gradlew :app:connectedDebugAndroidTest    # Compose UI tests, needs an emulator or device
./gradlew :app:assembleDebug                # debug APK
./gradlew :app:assembleRelease              # signed APK
```
Release signing reads `keystore.properties` (storeFile, storePassword, keyAlias, keyPassword); without it the
release build is unsigned. Demo login: `demo@smartlife.test` / `demo-password`, or sign up with code `123456`.

## Sign in with Google
The "Continue with Google" button appears only when `google.webClientId=<OAuth web client ID>` is set in
`local.properties`. The Google Cloud project needs a "Web application" OAuth client (its ID goes here) and an
"Android" OAuth client for package `com.smartlife.relay` with the SHA-1 of the signing certificate. Without it the
button is hidden. The demo backend accepts any Google token; a real backend must verify the ID token.

## Tuya account setup
One-time developer setup; end users never do this. Keys go in `tuya.toml` (never committed). The official Smart Life
app is used **once**, for the QR scan in step 3, and never again.
1. Register at https://iot.tuya.com (email, slider CAPTCHA, emailed verification code, password).
2. Create the cloud project: Cloud > Development > Create Cloud Project. Industry "Smart Home", development method
   "Smart Home", data center matching your Smart Life account's region (Central Europe is `eu`). Authorize the
   recommended APIs (IoT Core, Authorization Token Management, Smart Home Basic Service). Copy the Access ID/Secret and
   the region into the `[cloud]` section of `tuya.toml`: `access_id`, `access_secret`, `region`.
3. Link your Smart Life account to the project: the project's Devices > Link App Account > Add App Account, then in the
   Smart Life app Me > scan icon, scan the QR code, and choose "Automatic Link". This lets the project issue pairing
   tokens for your account and see its devices.
4. Pair a device with `tools/tuya_ap.py` (see below). Its credentials can then be read with the project keys.

**Optional, not used by the current code:** an "App SDK" app (App > App SDK > SDK Development > Create App) and its
Android/iOS AppKey/AppSecret. That is only needed if you later decide to integrate Tuya's native SDK, which gives
in-app sign-up and Tuya's own pairing flows. Nothing in this repository reads `[android]` or `[ios]` in `tuya.toml`.

### Pairing a device from the command line
Put the device in AP mode (hold its button until the light blinks slowly; it then shows a `SmartLife-XXXX` hotspot).
```
WIFI_SSID='your 2.4 GHz network' WIFI_PASSWORD='...' python3 tools/tuya_ap.py --send
```
Your laptop is offline for roughly 30 to 60 seconds while it is joined to the device's hotspot. Details and the protocol
are in `protocols/EARU/ap-mode.md`. Verified on an EARU metering breaker/relay: after the exchange the device registers
in your account and can be switched through the cloud API. `tools/tuya_ez.py` (EZ mode) exists but has not been tried
on hardware.

### Do I need a Tuya account?
- **Using the app: no sign-in at all**, and no keys are needed to control devices or to import shared ones.
- **Pairing in the app:** the APK comes with the developer's Access ID and Access Secret built in (from `tuya.toml`),
  so the user does nothing. They can be replaced with your own in Settings > Adding new devices.
- **Setting up:** a free Tuya developer account and cloud project (steps 1 and 2), plus **one** Smart Life account linked
  to it with a one-time QR scan (step 3). Activating a device registers it in the cloud under that account, which is why
  the pairing token is issued for it. After that the account is never used interactively.
- Only flashing different firmware on the device avoids Tuya's cloud completely; that is not covered here.

## Android app
**UI mock (interactive, follows the system light/dark theme):** [open it](https://larytet.github.io/smartlife/mock/) (GitHub Pages, source folder `docs/`), or without Pages via [htmlpreview](https://htmlpreview.github.io/?https://github.com/larytet/smartlife/blob/main/docs/mock/index.html). Screens: Devices, Device status, Settings. Source: [`docs/mock/index.html`](docs/mock/index.html).

A single build (app id `com.smartlife.relay`, name SmartLife). The Tuya project keys from `tuya.toml` `[cloud]` are compiled in as the default for setting up new devices, so **an APK built on a machine with `tuya.toml` must not be published** (without that file the keys are empty and the app asks for them). Settings can replace them with your own, stored encrypted.

- **Devices** are held on the phone, encrypted with an Android Keystore key. They arrive by pairing or by a share code.
- **Share:** open a device, expand *Share device* for a QR code and a copyable code (`SL1-XXXXX-...`, case-insensitive,
  with a checksum). On another phone, *Add* takes a pasted code or a scanned QR. The code holds the device id, its LAN
  key and a name, and nothing else; whoever has it can switch the device from the same Wi-Fi network.
- **Pairing** needs a Tuya project's Access ID and Secret (not your account password): the built-in default, or your own
  entered under *Settings > Adding new devices* (stored encrypted). Used only for setup, never for control. **Add** then
  finds the `SmartLife-XXXX` hotspot, lists nearby 2.4 GHz networks, joins the hotspot (Android asks you to approve it),
  sends the details, waits for the device to register and keeps its local key on the phone. Needs Android 10+ and the
  nearby-devices (or location) permission.
- Tapping a device shows its live data points (relay state; other points by number). Long-pressing the name renames it
  (a label on the phone only). Timers and the Tuya cloud account's devices are not used.
- `./gradlew :app:assembleRelease` signs with `keystore.properties`.

## Secrets
Never committed (see `.gitignore`): `tuya.toml` (Tuya App SDK and cloud keys), `.env` (see `.env.example`),
`keystore.properties`, keystores, `local.properties`.
