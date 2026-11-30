# smartlife

**DeviceDock** is an Android home-automation app for Tuya-enabled relays and other Tuya WiFi devices (first target: a WiFi relay), similar to Tuya Smart Life.

**Status:** one Android build with no devices, addresses or accounts inside. Devices come from **share codes**
(QR or pasted text) or from **pairing** with Tuya project keys (a compiled-in default, replaceable in Settings). Control
is over the local network (protocol 3.5, `protocols/EARU/lan-3.5.md`), not the Tuya cloud. LAN control is unit-tested
against a stand-in device and not yet confirmed on a real relay.

## Target hardware
![EARU EAWCBT-J on a 35 mm DIN rail, with the Smart Life app](docs/img/eawcbt-j-with-app.png)

These relays clip onto a standard **35 mm DIN rail** (the "top hat" rail inside a consumer unit), one module wide, next to the ordinary breakers.

| Bare 35 mm rail | Rail end view | Breakers clipped on |
|---|---|---|
| <img src="docs/img/din-rail-35mm-bare.jpg" width="260"> | <img src="docs/img/din-rail-35mm-end-view.jpg" width="260"> | <img src="docs/img/din-rail-with-breakers.jpg" width="260"> |

<img src="docs/img/eawcbt-j.png" width="160" align="right">

Switches (WiFi relays) from the OEM EARU that the app is being developed against:
- EAWCBT-J
- EAWCBT-P
- EAYCBM-TY-WF-1P

Image credits: [`docs/img/CREDITS.md`](docs/img/CREDITS.md).
<br clear="right">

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
Release signing reads `$TASKLANE_SIGNING` or `~/Android/tasklane-release.properties` (storeFile, storePassword, keyAlias, keyPassword); without it the
release build is unsigned. Demo login: `demo@smartlife.test` / `demo-password`, or sign up with code `123456`.

## Sign in with Google
The "Continue with Google" button appears only when `google.webClientId=<OAuth web client ID>` is set in
`local.properties`. The Google Cloud project needs a "Web application" OAuth client (its ID goes here) and an
"Android" OAuth client for package `com.smartlife.relay` with the SHA-1 of the signing certificate. Without it the
button is hidden. The demo backend accepts any Google token; a real backend must verify the ID token.

## Tuya setup from scratch
The whole flow, starting from nothing but an e-mail address. It is a one-time job for whoever builds the app; end users
never do it. Console menu names are from the Tuya console at the time of writing and may differ slightly.

You need: an e-mail address, an Android phone (10+), a 2.4 GHz Wi-Fi network, and a Tuya Wi-Fi device.

**A. Two accounts, both free, both with your e-mail**
1. **Smart Life account** (the consumer account the devices will belong to): install the Smart Life app, tap Register,
   enter the e-mail, the emailed code and a password. Pick the country that matches your region (Europe is the `eu`
   data center). The country cannot be changed later without a new account.
2. **Tuya developer account:** register at https://iot.tuya.com (e-mail, slider CAPTCHA, emailed code, password) and
   open the console for your region (for Europe, https://eu.platform.tuya.com). This is a different account from step 1.

**B. A cloud project (gives the Access ID and Secret)**
3. Cloud > Development > Create Cloud Project. Industry "Smart Home", development method "Smart Home", and the data
   center matching your Smart Life account (Central Europe is `eu`).
4. Authorize the recommended APIs when asked: IoT Core, Authorization Token Management, Smart Home Basic Service.
   IoT Core is a trial subscription that has to be renewed from time to time; if calls start failing with permission
   errors, renew it.
5. Project Overview shows the **Access ID** and **Access Secret**. Copy them.

**C. Link your Smart Life account to the project**
6. In the project: Devices > Link App Account > Add App Account. A QR code appears.
7. In the Smart Life app: Me > the scan icon (top right), scan the QR code and choose "Automatic Link". The account
   appears in the Link App Account list; its devices become visible to the project and it can now issue pairing tokens.

**D. Give the app the keys**
8. Either put them in `tuya.toml` (never committed) before building, so the APK has them built in:
   ```
   [cloud]
   access_id = "..."
   access_secret = "..."
   region = "eu"
   ```
   or build without the file and type them into the app under Settings > Adding new devices. Keys typed in Settings
   replace the built-in ones and are stored encrypted; "Go back to the built-in keys" removes them.

**E. Pair a device**
9. Put the device in pairing mode (hold its button until the light blinks slowly; it shows a `SmartLife-XXXX`
   hotspot). In the app tap Add and follow it, or use the command line (below). The device registers under your Smart
   Life account and its local key is kept on the phone.
10. **Share** it to other phones with a QR or pasted code (open the device, *Share device*). They need no keys and no
    account.

**Unlinking the account** (to stop the project seeing it): Devices > Link App Account, click the **"..."** at the end of
the account's row (next to Manage Devices) and choose **Unlink**. The devices stay in your Smart Life account. Pairing
from the app stops working until an account is linked again. Save each device's local key first.

### Optional: your own App SDK app (not used by the current code)
Tuya's native SDK gives in-app sign-up and Tuya's own pairing flows, and does not need the cloud project or the account
link. It needs your own AppKey and AppSecret. Nothing in this repository reads `[android]` or `[ios]` in `tuya.toml`.
1. In the developer console: App > App SDK > SDK Development > Create App.
2. Enter an app name and choose the platform (Android and/or iOS).
3. Android: package name `com.smartlife.relay` (must match the app id exactly) and the SHA-256 of the signing
   certificate. Get it with `keytool -list -v -keystore <your.jks>`. Debug and release builds have different
   certificates, so register each one you use.
4. Save. The app page shows the **AppKey** and **AppSecret** per platform. Copy them into `tuya.toml` under `[android]`.
5. Enable the SDK packages the page offers (for example the Smart Life App SDK) and follow Tuya's integration guide for
   the native security files and SDK initialisation.
Devices paired through the official Smart Life app belong to Smart Life's user pool and are not visible to your own SDK
app; they would have to be paired again through it.

### Two builds: Tuya App SDK or pure Kotlin
The app signs in, pairs over the device's hotspot and reads its devices through your own App SDK app. Two interchangeable
backends do that; pick one when you build:

    ./gradlew :app:assembleRelease                        # sdk (default): the closed-source Tuya App SDK, about 38 MB
    ./gradlew :app:assembleRelease -Ptuya.backend=kotlin   # kotlin: our own client for the same gateway, no SDK binaries, about 5 MB

The Kotlin backend (`data/tuyaapp/`) signs and encrypts requests exactly as the SDK does (`protocols/protocols.md` §4; unit
tests compare it byte for byte with `tools/tuya_sdk/`). It needs `bitmap_key` in `tuya.toml`: run
`python3.11 tools/tuya_sdk/generate_tuya_bitmap_key.py --write-toml` once. It also pairs 0xFD50 Bluetooth modules (`data/tuyaapp/ble/`, protocol in `protocols/protocols.md` §2; the same exchange runs from a
laptop with `tools/tuya_ble_pair.py`). Other Bluetooth device families (Tuya mesh, beacons) are SDK-only. The security AAR in `app/libs` is needed only to generate that key, not by the Kotlin build.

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
- **Setting up:** a free Tuya developer account and cloud project (steps 2 to 5), plus **one** Smart Life account linked
  to it with a one-time QR scan (steps 6 and 7). Activating a device registers it in the cloud under that account, which is why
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
- `./gradlew :app:assembleRelease` signs with `~/Android/tasklane-release.properties` (or `$TASKLANE_SIGNING`).

## Secrets
Never committed (see `.gitignore`): `tuya.toml` (Tuya App SDK and cloud keys), `.env` (see `.env.example`),
`keystore.properties`, keystores, `local.properties`.
