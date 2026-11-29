# smartlife

Home-automation app similar to Tuya Smart Life. Controls Tuya WiFi devices (first target: a WiFi relay).

**Status: UI preview.** The Android app runs on an in-memory backend (`fake` flavor) and starts with **no devices, rooms or
pairing candidates**; nothing talks to real devices yet. The Add tab lists real Bluetooth LE devices near the phone but
cannot pair them (it says so). Sample data exists only as `FakeBackend.demo()` for tests. The LAN protocol 3.3
client is implemented and unit-tested against a simulator, and is not wired into the app yet.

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
./gradlew :app:testFakeDebugUnitTest            # unit tests (JVM)
./gradlew :app:connectedFakeDebugAndroidTest    # Compose UI tests, needs an emulator or device
./gradlew :app:assembleFakeDebug                # debug APK
./gradlew :app:assembleFakeRelease :app:bundleFakeRelease   # signed APK + AAB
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
- **Using the app: no sign-in at all.** The `real` build has no login screen; the project keys are the credential.
- **Setting up:** a free Tuya developer account and cloud project (steps 1 and 2), plus **one** Smart Life account linked
  to it with a one-time QR scan (step 3). Activating a device registers it in the cloud under that account, which is why
  the pairing token is issued for it. After that the account is never used interactively.
- Only flashing different firmware on the device avoids Tuya's cloud completely; that is not covered here.

## Android app
Two flavors, which install side by side:

| Flavor | Backend | Contains cloud keys | Publishable |
|---|---|---|---|
| `fake` | in-memory demo; starts empty, no invented devices | no | yes |
| `real` (app id `.real`) | your Tuya cloud project: lists your devices, shows their reported status, switches them, pairs new ones by AP mode | **yes, compiled in from `tuya.toml`** | **never** |

```
./gradlew :app:assembleRealRelease      # needs tuya.toml and keystore.properties; do NOT upload this APK anywhere
adb install -r app/build/outputs/apk/real/release/app-real-release.apk
```
In the `real` build:
- Tapping a device shows what it last reported through the cloud (relay state; for a meter, voltage, current, power,
  energy, temperature, faults). A meter's readings can be older than the device's last report of other points.
- Long-pressing the device name renames it. The name is a label stored on the phone only; nothing is written to the
  device or the account.
- **Add** guides you through AP-mode pairing: it finds the `SmartLife-XXXX` hotspot, lists nearby 2.4 GHz networks to
  pick from, joins the hotspot (Android asks you to approve it), sends the details, and waits for the device to register.
  Needs Android 10 or newer and the nearby-devices (or location) permission.
- Timers are not available for real devices yet, and removing devices is not offered.

## Secrets
Never committed (see `.gitignore`): `tuya.toml` (Tuya App SDK and cloud keys), `.env` (see `.env.example`),
`keystore.properties`, keystores, `local.properties`.
