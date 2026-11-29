# Tuya pairing flows: Wi-Fi vs Bluetooth, as the official app does them

Source: static analysis of the Tuya SmartLife Android app 7.13.3-887 (jadx decompile of `base.apk`, Ghidra on the arm64
native libraries), 2026-11-29. Statements are marked:

- **CODE**: read in the decompiled app (class names are obfuscated; the file is given).
- **INFERRED**: deduced from API names or general Tuya behaviour. Not traced in code.
- **UNKNOWN**: not established.

Device-side details are in `EARU/ap-mode.md`, `EARU/ez-mode.md` and `EARU/tuya-ble.md`. This file covers what the
**app and the cloud** do around them.

Every `thing.m.*` call below is a signed HTTPS call to the Tuya cloud API gateway. The signing is native
(`libthing_security.so`, Java classes `SecureNativeApi` / `JNICLibrary`; entry points `encryptPostData`,
`getEncryptoKey`, `computeDigest`). The app key and secret are tied to the APK signature (**INFERRED** from the library
reading `android.content.pm.Signature`). No pairing call talks to the device.

## 1. Wi-Fi pairing (EZ and AP mode)

The device registers itself with the cloud. The app only hands it a token and learns the result from the cloud.

```
App                         Cloud                         Device
 | thing.m.device.token.create (v2.0)                        |
 |--------------------------->|                              |
 |<-- token, key, secret -----|                              |
 | SSID + password + token (+ key, secret)  [EZ broadcast or AP hotspot]
 |---------------------------------------------------------->|
 |                            |<-- joins Wi-Fi, registers ---|
 | thing.m.device.list.token (v5.0, post: token)            |
 |--------------------------->|   (polled until it succeeds) |
 |<-- ConfigDevResp ----------|                              |
```

- **CODE** `sdk/hardware/pqdqqbd.java`: `thing.m.device.token.create` v2.0 returns `ActiveTokenBean` with `token`,
  `key`, `secret`.
- **CODE** `sdk/hardware/pqdqqbd.java`: `thing.m.device.list.token` v5.0 posts `token` and returns `ConfigDevResp`
  with `successDevices` (list of `GwDevResp`) and `errorDevices`.
- **CODE** a `GwDevResp` carries `id`, `gwId` (the device ID), `uuid`, `localKey`, `name`, `isOnline`, `isActive`,
  `pv`, `bv`, `ownerId`, `activeTime`.
- Consequence: the **device ID and `localKey` come from the cloud response**, not from the device. `localKey` is the
  key for the LAN protocol (`EARU/lan-3.5.md`).
- Gateway variants exist: `s.m.gw.token.create`, `s.m.gw.list.token`, `s.m.dev.list.token` (**CODE**, constants only).
- QR-code variant: `thing.m.device.qrcode.token.create` (v1.0, post `uuid`) and `m.thing.device.qrcode.token.create`
  (v2.0) (**CODE**).
- Other related calls seen as strings: `thing.m.device.active`, `m.thing.device.local.device.active`,
  `m.thing.device.active.token.renewal`, `m.thing.token.block` (**CODE**, constants only; semantics **UNKNOWN**).
- What the device does with `key` and `secret`: **UNKNOWN**.

## 2. Bluetooth pairing

The phone activates the device in the cloud. The device only needs BLE.

```
App                         Cloud                         Device
 | scan advertisement (uuid / mac / PID)                     |
 |<----------------------------------------------------------|
 | BLE session: KLV frames, session key (libBleLib.so)       |
 |<--------------------------------------------------------->|
 | thing.m.device.blu.preactive / thing.m.device.blu.active  |
 |--------------------------->|                              |
 | thing.m.device.bind.status.get (uuid, mac, encryptValue)  |
 |--------------------------->|                              |
 |<-- Boolean ----------------|                              |
```

- **CODE** `sdk/bluetooth/pdbbqdp.java`: `thing.m.device.bind.status.get` (v2.0 and v1.1) posts `uuid`, `mac`,
  `encryptValue` and returns a **Boolean**. It does not return a device ID.
- **CODE** `libBleLib.so` exports `Java_com_thingclips_ble_jni_BLEJniLib_*`: `madeSessionKey`,
  `getNormalRequestData`, `getCommandRequestData`, `parseDataRecived`, `parseKLVData`, `crc4otaPackage`. Frame
  layout and key derivation are not yet decoded; the open-source reference is in `EARU/tuya-ble.md`.
- Related: `thing.m.device.beacon.active`, `thing.m.device.ble.mesh.*`, `thing.device.sec.devcert.validate`,
  `thing.device.sec.devcert.ppk.validate` (**CODE**, security-certificate checks for newer devices).
- How a BLE device receives its `localKey`: **UNKNOWN**.
- Where the device ID comes from on this path: **INFERRED** from the advertisement and handshake, then the cloud.
- The order `blu.preactive` then `blu.active` is **INFERRED** from the names; the call sequence was not traced.

## 3. Differences

| | Wi-Fi (EZ/AP) | Bluetooth |
|---|---|---|
| App to device | EZ broadcast/multicast, or AP hotspot with HTTP/UDP | BLE, KLV frames, session key |
| Pairing token | yes: `token`, `key`, `secret` from `device.token.create` | no |
| Who registers with the cloud | the device | the app (`blu.active`) |
| Completion check | poll `device.list.token`, returns the device | `bind.status.get`, returns a Boolean |
| Device ID and `localKey` | in the `device.list.token` response | **UNKNOWN** / inferred |
| Needs the device on Wi-Fi | yes | no |

## 4. Where the evidence lives

Not committed (the decompile is large and derived from a third-party app): `~/smartlife-re/jadx_out/sources/com/thingclips/sdk/`,
files `hardware/pqdqqbd.java` and `bluetooth/pdbbqdp.java`. The jadx run was stopped at about 75%, so absence of a class
in that output does not mean absence from the app.
