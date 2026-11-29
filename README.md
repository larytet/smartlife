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
One-time developer setup; end users never do this. Keys go in `tuya.toml` (never committed).
1. Register at https://iot.tuya.com (email, slider CAPTCHA, emailed verification code, password).
2. Create the App SDK app: App > App SDK > SDK Development > Create App. Type "Smart Life App SDK", package name
   `com.smartlife.relay`, location "Outside Mainland China" (cannot be changed later). Open the Get Key tab and copy
   the Android and iOS AppKey/AppSecret into `[android]` and `[ios]` in `tuya.toml`. Development edition: 100 users,
   no store release.
3. Create the cloud project: Cloud > Development > Create Cloud Project. Industry "Smart Home", development method
   "Smart Home", data center matching your region (Central Europe is `eu`). Authorize the recommended APIs
   (IoT Core, Authorization Token Management, Smart Home Basic Service) and add Device Status Notification from the
   project's Service API tab. Copy the Access ID/Secret into `[cloud]` in `tuya.toml`.

Planned, not working yet: sign up in the app, add the EARU switch (put it in pairing mode, enter the 2.4 GHz WiFi
credentials), then control it over LAN 3.3 with cloud fallback. Today the app only does this against the demo backend.

## Secrets
Never committed (see `.gitignore`): `tuya.toml` (Tuya App SDK and cloud keys), `.env` (see `.env.example`),
`keystore.properties`, keystores, `local.properties`.
