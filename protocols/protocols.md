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
`getEncryptoKey`, `computeDigest`). The app key and secret are tied to the APK signature (the library reads `android.content.pm.Signature`; see section 4). No pairing call talks to the device.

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

## 4. How the App SDK talks to the cloud (accounts and request signing)

This is the layer under every call above. Source: `~/smartlife-re/scripts/tuya_sdk_account.py`, a Python port of the
SDK's native `libthing_security` and of the Java classes `ThingUserRegister` / `UserCloudRequests` (decompiled SDK
7.11.3, in `~/smartlife-re/analysis/own-sdk/`). The port has **not been run against the server**: everything here is
**CODE** (read in the decompile or ported) unless marked, and none of it is confirmed by a live exchange.

### 4.1 Inputs

| Input | Where it comes from |
|---|---|
| `app_key`, `app_secret` | Tuya console, App SDK > your app (`[android]` in `tuya.toml`) |
| Security bitmap `assets/t_s.bmp` | The security package (AAR) from the same console page; generated per app |
| Package name | The app's `applicationId` |
| Signing certificate SHA-256 | The certificate the APK is signed with, as `AA:BB:...` (64 hex digits) |
| Gateway | `https://a1.tuyaeu.com/api.json` (EU; other regions use `tuyaus`, `tuyacn`, `tuyain`) |

### 4.2 Start-up key derivation (`ThingHomeSdk.init`)

1. **Bitmap key.** `t_s.bmp` is a white-box key store (decoder: `decode_bitmap` in the script, a port of the native
   `read_keys_from_content`). The steps, in order:
   1. **Check the container.** A plain Windows BMP: magic `BM`, file size field equal to the real length, pixel-data
      offset 54, 24 or 32 bits per pixel, no compression. Everything after byte 54 is `pixels`; the image itself is
      meaningless, only the bytes matter.
   2. **Find the start.** `h = |String.hashCode(app_key)|` (Java's 32-bit `s[0]*31^(n-1) + ... + s[n-1]`, signed, then
      absolute value). `start = (h mod len(pixels)) / 2`. A bitmap made for another app key therefore starts in the
      wrong place and decodes to junk (or fails the checks below).
   3. **Read the format byte** at `pixels[start]`: 1 or 2, anything else is an error. `pos = start + 1`.
      - Format 1 reads a value byte as one pixel byte.
      - Format 2 reads a value byte from eight consecutive pixel bytes, taking the lowest bit of each (bit i of the
        value is bit 0 of pixel byte `pos+i`): the data hides in the image's least significant bits.
      - All positions wrap modulo `len(pixels)`.
   4. **Read the header.** `count` (number of keys, must be 1 to 5) and `total` (number of points, non-zero, a multiple
      of `count`). Each point belongs to exactly one key, `total / count` points per key.
   5. **Find the first point.** Format 2: skip 32 bytes (`pos += 32`). Format 1: the next position comes from a
      big-endian 32-bit word at `start + 3` XOR `start`, modulo `len(pixels)`.
   6. **Read the points.** Each point is two big-endian integers `x` and `y`, each stored as a one-byte length
      followed by that many bytes (so up to 255 bytes, enough for a 2040-bit number). Format 1 then moves to the next
      point with `pos = (word(pos) XOR previousPos) mod len(pixels)`, a chained pointer; format 2 simply continues.
   7. **Recover each key.** The points of one key lie on a polynomial whose value at x = 0 is the key. Lagrange
      interpolation over the rationals (exact, no modulus), and the result must be a non-negative integer, else the
      bitmap and app key do not match. The key is that integer as big-endian bytes, minimal length. This is Shamir
      secret sharing: with fewer than `total/count` points you learn nothing about the key.
   8. **Use key 0.** Keys 1 to 4, if present, are not used by the account calls (**UNKNOWN** what they are for).
   Why the SDK does this instead of storing a string: a literal in the dex or a resource is found by a text search in
   seconds; this needs the layout, the app key and the arithmetic. It is obfuscation, not encryption: the key is rebuilt
   in memory at start-up, and the script does the same offline.
2. **Identity.** `identity = package + "_" + certSHA256`.
3. **Signing key.** `identity + "_" + bitmapKey + "_" + app_secret`. A different package, certificate, bitmap or secret
   gives a different key, and the server rejects the request.
4. **Channel key.** `chKey = hex(HMAC-SHA256(key = app_key, msg = identity))[8:16]` (8 characters, verified against the SDK's debug log)``, sent with every request.

### 4.3 One API call

Every call is `POST application/x-www-form-urlencoded` to the gateway. The API name and version are form fields, not
part of the URL.

1. **Fields.** `a` (API name; the SDK rewrites a leading `thing` to `smartlife`, so `thing.m.user.x` goes out as `smartlife.m.user.x`), `v` (version), `clientId` (= app_key), `os` = `Android`, `appVersion`, `sdkVersion`,
   `lang`, `deviceId` (random UUID kept for the install), `requestId` (fresh UUID per call), `time` (Unix seconds),
   `et` = `3`, `chKey`, `channel` = `sdk`, `timeZoneId`, `ttid` = `android` (signed), `cp` = `gzip`, `nd` = `1`, `deviceCoreVersion`, `osSystem`, `platform`, `bizData` (`{"brand":..,"customDomainSupport":"1","nd":"1","sdkInt":..}`) and `postData`. After login, `sid` (the session id) is also
   sent (**INFERRED**: it is in the signed-field list, and the script never reaches a call that needs it).
2. **Request key.** `reqKey = hex(HMAC-SHA256(key = requestId, msg = signingKey))[:16]`, used as an AES-128 key. When
   the server hands out an `ecode` for a session, it is appended to the message (`signingKey + "_" + ecode`); the
   script supports the formula but never uses it.
3. **`postData`.** The JSON body is encrypted with AES-128-GCM under `reqKey` with a random 12-byte nonce, and sent as
   `base64(nonce || ciphertext+tag)`.
4. **Signature.** `sign = hex(HMAC-SHA256(signingKey, canonical))`. `canonical` joins the present, non-empty fields
   among `a v lat lon lang deviceId appVersion ttid isH5 h5Token os clientId postData time requestId et n4h5 sid chKey
   sp`, sorted by name, as `name=value` separated by `||`. For `postData` the value is the MD5 hex of the string with
   its four 8-character blocks reordered (blocks 2, 1, 4, 3).
5. **Response.** JSON with `result` (base64), `t` and `sign`. `sign` must equal `MD5("result=" + result + "||t=" + t +
   "||" + reqKey)`. The result decrypts with AES-GCM under the same `reqKey` (nonce = first 12 bytes), and is gunzipped
   if it starts with `1f 8b`. A plain `{"success": true}` without a signature is not trusted.
6. **Errors.** `success: false` with `errorCode` and `errorMsg`.

### 4.4 Sign-up and login by e-mail

| Step | API | Notes |
|---|---|---|
| Region list (probe) | `thing.m.user.region.list` v3.0 | `countryCode`; read-only |
| Send code | `thing.m.user.username.code.get` v3.0 | `countryCode`, `username` (e-mail), `codeType` 1 (register); optional `server` |
| Password token | `thing.m.user.username.token.get` v2.0 | returns `token`, RSA `publicKey` (decimal modulus), `exponent` |
| Register | `thing.m.user.email.register` v2.0 | `email`, `countryCode`, `passwd`, `token`, `ifencrypt` 1, `authCode` (the e-mailed code), `options` `{"group": 1}` |
| Login | `thing.m.user.email.password.login` v3.0 | same fields without `authCode` |

#### Encoding of the e-mail, password and code (checked against `ThingUserRegister`, `UserCloudRequests`, `RSAUtil`, `MD5Util`)

| Field | Wire value | How it is made |
|---|---|---|
| `username` / `email` | the address as typed, UTF-8 | Not hashed or encrypted at the field level. It is only protected by `postData` (4.3). No case folding was seen in the code: **UNKNOWN** whether the server does it |
| `countryCode` | digits, for example `972` | Calling code, not the ISO code |
| `codeType` | `1` | Register. Other values (login, reset) were not mapped |
| `authCode` | the e-mailed code, as a string | Sent as typed; a short numeric code |
| `passwd` | 128 or 256 lowercase hex digits | steps below |
| `token` | string from `username.token.get` | One-time, tied to this password exchange |
| `ifencrypt` | `1` | `0` if the RSA step fails (see below) |
| `options` | `{"group": 1}` | Literal JSON string |

How `passwd` is made, step by step:
1. `md5hex = lowercase hex of MD5(UTF-8 password)`, 32 characters. (The Java method is called `md5AsBase64` but returns
   hex through `HexUtil.bytesToHexString`, which zero-pads each byte.)
2. `username.token.get` v2.0 returns `publicKey` (the modulus) and `exponent`, both as **decimal** strings. The SDK
   joins them as `publicKey + "\n" + exponent`, reads two lines into `BigInteger` and builds an RSA public key
   (`RSAUtil.generateRSAPublicKey`, `RSAPublicKeySpec(modulus, exponent)`).
3. The 32 ASCII bytes of `md5hex` (not the raw 16 digest bytes) are encrypted with RSA PKCS#1 v1.5, type 2 padding.
   The SDK's `RSAUtil.encrypt` splits the input into cipher-block-sized pieces, but 32 bytes fit one block, so the
   output is a single block. Its random source is a `FixedSecureRandom`, so the padding bytes are not random: the same
   key and password give the same ciphertext (**INFERRED** from the class name; not tested). The script uses the
   `cryptography` library's PKCS#1 v1.5, which is random, and the server accepts either because it only decrypts.
4. The ciphertext is lowercase hex (`HexUtil`), 2 hex digits per byte, so 256 digits for a 1024-bit key.
5. If steps 2 to 4 throw, the SDK falls back to sending the plain `md5hex` and sets `ifencrypt` to `0`. The server
   accepting that was not tested: **UNKNOWN**.

The e-mail code flow is two calls: `username.code.get` makes the server e-mail a code (no password involved), and the
code is later returned in `authCode` together with the encrypted `passwd` and the `token`. All of these are fields
inside the JSON that becomes `postData`, so on the wire they are inside the AES-GCM blob. The JSON is compact, UTF-8,
no ASCII escaping (`ensure_ascii=False`), with the fields in any order.

### 4.5 What happens after login (not covered by the port)

- **Homes and devices.** The pairing calls in sections 1 and 2 use the same transport (4.3) with the session's `sid`.
  Which home they belong to is **UNKNOWN** (the home-creation and listing calls were not traced).
- **Local and live control.** The SDK also keeps an MQTT connection to the cloud and controls devices on the LAN. The
  endpoint, authentication and encoding were not analysed: **UNKNOWN**.
- **Session lifetime.** Token refresh and expiry: **UNKNOWN**.

### 4.6 Properties that matter

- It is obfuscation, not secrecy: anyone with the app key, secret, bitmap, package and certificate can sign requests,
  which is why the script works. It stops copied or repackaged apps (a different certificate gives a different key).
- Tuya can change the scheme in a new SDK version. The script is written against 7.11.3.

### 4.7 Function index

Names are given as in the code. The SDK's classes are obfuscated; the file and the obfuscated name are in brackets.
"Script" is `~/smartlife-re/scripts/tuya_sdk_account.py`; "SDK" is the decompiled SDK 7.11.3.

| Step | Script function | SDK counterpart | Evidence |
|---|---|---|---|
| Start the SDK | (none) | `ThingHomeSdk.init(app, appKey, appSecret)`, calls native `libthing_security` | **CODE** (`SmartLifeApp.kt`, SDK) |
| Read the bitmap keys | `decode_bitmap(app_key, bitmap)` | native `read_keys_from_content` (`libthing_security.so`, `libthing_security.so.c` in `own-sdk/`) | ported; the native code was read |
| Reconstruct a key | `interpolate_zero(points)` | same native routine (Shamir/Lagrange) | ported |
| Certificate fingerprint | `normalize_fingerprint`, `certificate_from_apk` | native reads `android.content.pm.Signature` and hashes it (SHA-256) | **INFERRED** |
| Build the signing key | `SdkClient.__init__` (`identity`, `signing_key`, `ch_key`) | native, behind `SecureNativeApi` | ported; **INFERRED** names |
| Per-request AES key | `SdkClient.encryption_key(request_id, ecode)` | `SecureNativeApi.getEncryptoKey` | **INFERRED** pairing |
| Encrypt `postData` | `SdkClient.prepare` | `SecureNativeApi.encryptPostData` (AES-GCM) | **INFERRED** pairing |
| Sign a request | `canonical_request`, `SdkClient.prepare` | `SecureNativeApi.computeDigest` | **INFERRED** pairing |
| Send | `SdkClient.exchange` (`python` or `curl` transport) | the SDK's HTTP client (`network.jar`, OkHttp 3) | **CODE** |
| Verify and decrypt the response | `SdkClient.decode_response` | native decrypt, same key as the request | **INFERRED** |
| One call | `SdkClient.call(api, version, payload)` | `Business.asyncRequest(ApiParams, Class, ResultListener)` | **CODE** (`UserCloudRequests.java`) |
| Send the register code | `SdkClient.send_code` | `IThingUser.getRegisterEmailValidateCode(country, email, IResultCallback)` (called in `SdkAuth.sendCode`) then `username.code.get` | API pairing **INFERRED** |
| Get the RSA token | `SdkClient.password_request` (first call) | `username.token.get` v2.0 | **CODE** (`UserCloudRequests`, `dbppbbp`) |
| Hash the password | `hashlib.md5(...).hexdigest()` | `MD5Util.md5AsBase64(String)` (returns hex) | **CODE** |
| Encrypt the hash | `rsa.RSAPublicNumbers(...).encrypt(..., PKCS1v15())` `.hex()` | `RSAUtil.generateRSAPublicKey("", modulus + "\n" + exponent)`, `RSAUtil.encrypt("RSA/NONE/PKCS1Padding", md5hex)`, `HexUtil.bytesToHexString` | **CODE** (`ThingUserRegister.java`) |
| Register | `SdkClient.password_request(..., code)` | `IThingUser.registerAccountWithEmail(country, email, password, code, IRegisterCallback)` then `email.register` v2.0 | name **CODE** (`SdkAuth.kt`); API **CODE** (`UserCloudRequests`) |
| Log in | `SdkClient.password_request(..., None)` | `IThingUser.loginWithEmail(country, email, password, ILoginCallback)` then `email.password.login` v3.0 | same |
| Log out | (none) | `IThingUser.logout(ILogoutCallback)`, API `thing.m.user.loginout` v1.0 (`uniqueKey`) | API **CODE**; the pairing is **INFERRED** |
| Check configuration | `main` action `check` | none | local only |
| Region probe | `main` action `probe` | `thing.m.user.region.list` v3.0 | **CODE** |
| Save the session | `save_private` | the SDK keeps it in its own database (**UNKNOWN** where) | |

### 4.8 Complete user API catalogue (`UserCloudRequests`, class `pqdbppq` in `UserBusiness.java`)

All are posted through the transport in 4.3. "Fields" are the `postData` keys seen in the code; `options` is the
obfuscated constant `qbpppdb.pppbppp.dpdbqdp` (**INFERRED** from the register call, where it carries `{"group": 1}`).
Versions come from the call sites; an API with two versions shows both. An empty field list means none were seen, not
that the API takes none.

**E-mail and user-name accounts (the ones this app uses)**

| API | Ver | Fields |
|---|---|---|
| `thing.m.user.username.code.get` | 3.0 | `countryCode`, `username`, `codeType`, `server` |
| `m.life.user.username.code.get` | 1.0 | `countryCode`, `captchaContext`, `server` (the captcha variant) |
| `thing.m.user.username.code.verify` | 1.0 | `username`, `server` (plus the code) |
| `thing.m.user.username.token.get` | 2.0 | `countryCode`, `username`, `isUid`, `server` |
| `thing.m.user.username.register` | 3.0 | `countryCode`, `username`, `passwd`, `options` |
| `thing.m.user.email.register` | 1.0 and 2.0 | `countryCode`, `email`, `passwd`, `token`, `ifencrypt`, `authCode` (2.0), `options` |
| `thing.m.user.email.password.login` | 3.0 | `countryCode`, `email`, `passwd`, `token`, `ifencrypt`, `options` |
| `thing.m.user.email.code.login` | 3.0 | `countryCode`, `email`, `code` |
| `thing.m.user.email.token.create` | 1.0 | `email`, `countryCode` |
| `thing.m.user.email.code.send` | 1.0 | `email`, `title` |
| `thing.m.user.email.auth.code` | 1.0 | `countryCode`, `email` |
| `thing.m.user.email.password.reset` | 1.0 | `email`, `emailCode`, `newPasswd`, `token`, `ifencrypt` |
| `thing.m.user.email.bind.code.send` | 1.0 | `email`, `countryCode` |
| `thing.m.user.bind.email` | 1.0 | `countryCode`, `email`, `sId`, `code` |
| `thing.m.user.username.change` | 1.0 | `username`, `sId`, `code` |
| `thing.m.user.region.list` | 3.0 | `countryCode` |
| `thing.m.user.area.select` | 1.0 | `server` |

**Mobile and user-id accounts**

| API | Ver | Fields |
|---|---|---|
| `thing.m.user.mobile.register` | 1.0 | `mobile`, `code`, `passwd`, `options` |
| `thing.m.user.mobile.passwd.login` | 3.0 | `countryCode`, `mobile`, `passwd`, `options` |
| `thing.m.user.mobile.code.login` | 3.0 | `countryCode`, `mobile`, `code` |
| `thing.m.user.mobile.sendcode` | 1.0 | `countryCode`, `mobile` |
| `thing.m.user.mobile.sendcode.whitelist` | 2.0 | |
| `thing.m.user.mobile.token.get` | 1.0 | `mobile` |
| `thing.m.user.mobile.passwd.reset` | 1.0 | `mobile`, `code`, `newPasswd` |
| `s.m.user.mobile.check.code` | 1.0 | `mobile`, `code` |
| `s.m.user.bind.mobile` | | |
| `thing.m.user.vas.bind.mobile.sendcode` | 1.0 | `countryCode`, `mobile` |
| `m.life.user.vas.bind.mobile.code.get` | 1.0 | `countryCode`, `mobile`, `captchaContext` |
| `thing.m.user.uid.register` | 1.0 | `uid`, `token`, `options` |
| `thing.m.user.uid.token.create` | 1.0 | `uid` |
| `thing.m.user.uid.password.login` | 1.0 | `uid`, `passwd`, `options` |
| `thing.m.user.uid.password.login.reg` | 1.0 | `uid`, `passwd`, `createGroup`, `options` |
| `thing.m.user.guest.register` | 1.0 | `countryCode`, `nickName`, `options` |
| `thing.m.user.guest.bind.username` | 1.0 | `username`, `code`, `passwd` |
| `thing.m.user.code.login` | | |

**Third-party and QR sign-in**

`thing.m.user.third.login` 1.0 (`countryCode`, `accessToken`, `type`, `extraInfo`, `options`); `thing.m.user.third.bind` 1.0;
`thing.m.user.wx.login`, `qq.login`, `facebook.login`, `twitter.login`, `instagram.login` (each 1.0, with `accessToken`
and the provider's id or secret); `airtake.user.login.weibo` 1.0; `thing.m.user.qr.token.create` 1.0, `qr.token.info`
1.0, `qr.token.login` 1.0 and 2.0 (`token`, `homeId`), `qr.token.user.get` 1.0; `m.life.user.qrcode.login` 1.0 (`qrCode`,
`homeId`, `terminalId`); `m.life.hybrid.user.unify.qrcode.info` 1.0 (`qrcode`); `m.life.hybrid.user.unify.qrcode.login` 1.0
(`qrcode`, `homeId`, `terminalId`); `thing.m.user.sso.ticket.user.get`.

**Session, profile and account**

| API | Ver | Fields |
|---|---|---|
| `thing.m.user.loginout` | 1.0 | `uniqueKey` |
| `thing.m.user.apply.logout` | 1.0 and 2.0 | `uniqueKey` (1.0) |
| `m.life.user.apply.logout` | 1.0 | `username`, `code` |
| `m.life.user.terminal.login.list` | 1.0 | |
| `m.life.user.terminal.login.out` | 1.0 | `loginOutCode` |
| `m.life.user.terminal.login.out.verify` | 1.0 | `username`, `code`, `token`, `ifencrypt`, `type`, `verifyType` |
| `thing.m.user.info.get` | 1.0 | |
| `thing.m.user.update` | 1.0 | `nickName`, and other profile fields |
| `thing.m.user.unit.temp.update` | 2.0 | `tempUnit` |
| `thing.m.user.data.upgrade` | 1.0 | `dataVersion` |
| `m.life.hybrid.user.upgrade` | | |
| `thing.m.user.password.check` | 1.0 | `passwd`, `token`, `ifencrypt` |
| `thing.m.user.password.check.token.create` | 1.0 | |

**Other calls in the same class**

`thing.m.app.domain.query` 3.0 (`bizCode`), `thing.m.app.build.common.get` 2.0, `m.life.device.count` 1.0,
`thing.m.storage.upload.sign`, `m.life.sdk.privacy.export.device.list` 1.0 (`devIdList`).

Not yet traced: the home, device, pairing and control APIs outside the user class (the ones in sections 1 and 2 are
**CODE** in `hardware/pqdqqbd.java` and `bluetooth/pdbbqdp.java`). Fields and versions for rows without them were not
read, and the regex used to list them was approximate, so check a row against the decompile before relying on it.

## 5. Where the evidence lives

Not committed (the decompile is large and derived from a third-party app): `~/smartlife-re/jadx_out/sources/com/thingclips/sdk/`,
files `hardware/pqdqqbd.java` and `bluetooth/pdbbqdp.java`. The jadx run was stopped at about 75%, so absence of a class
in that output does not mean absence from the app.

The SDK transport and account code: `~/smartlife-re/analysis/own-sdk/` (decompiled SDK 7.11.3 and the native libraries)
and `~/smartlife-re/scripts/tuya_sdk_account.py` (the port). `analysis/test-account.json` holds credentials and is not
to be committed.
