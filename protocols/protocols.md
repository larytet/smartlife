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

Status of each statement: **OBSERVED** = seen in a real pairing (Android HCI snoop log of the Tuya App SDK pairing an EARU
module with service `0xFD50`, 2026-11-29; every one of the 11 decodable frames passed its CRC under the keys derived below);
**UNKNOWN** = not established. `tools/tuya_ble_session.py` implements all of it and rebuilds the captured first request,
pair request and Wi-Fi message byte for byte. `python3 tools/btsnoop_att.py <log>` lists ATT traffic from a snoop log.

The phone talks to the module over BLE, gives it the Wi-Fi name, password and the cloud's pairing token, and the module then
joins Wi-Fi and activates itself against the cloud. The phone learns the result by polling the cloud, as in AP mode. The
module's own key and the device ID come back from that poll (section 1), not over Bluetooth.

### 2.1 Sequence

```
Phone                              Cloud                                    Module (advertises 0xFD50, name "TUYA_")
 | scan: product key, uuid                                                    |
 | m.thing.device.bind.status.get.batch (uuid, encryptValue) ->  {deviceBind, resetFactory}
 | s.m.gw.token.create (home gid)  ->  {token, secret}            (the Wi-Fi pairing token, as in section 1)
 | m.thing.device.auth.key.get (uuid) -> {encryptedAuthKey, random}   = key11 and the IV for the first message
 | smartlife.m.device.security.config  ->  {code, pub, url0}           (regional server, sent on to the module)
 | connect, MTU 247, enable notifications on the notify characteristic
 | 1 device info request  (key11, IV = random) ------------------------------>|
 |<------------------------------ 2 device info reply: pair_rand, ...  (key11) |   key12 = MD5(key11 || pair_rand)
 | 3 pair request: uuid (key12) --------------------------------------------->|
 |<------------------------------------------ 4 pair reply: 0 = success (key12)|
 | 5 Wi-Fi: {ccode, mac, pwd, reg, ssid, token} (key12) --------------------->|
 |<------------------- 6 status notifications 0x801F, 0x801C, 0x001E (key12)   |  module joins Wi-Fi, activates
 | smartlife.m.device.list.token (token), every 2 s  ->  {} ... {successDevices:[...]}   (device id, local key)
```

### 2.2 Cloud calls (OBSERVED in the SDK's debug log; request bodies as sent, values shown are formats)

| Step | API | Body | Result |
|---|---|---|---|
| Already bound? | `m.thing.device.bind.status.get.batch` v2.0 | `{"data":"[{\"encryptValue\":\"<32 hex>\",\"uuid\":\"<16 chars>\"}]"}` | `[{"deviceBind":bool,"resetFactory":bool,"success":true,"uuid":".."}]` |
| Wi-Fi token | `s.m.gw.token.create` v1.0, form field `gid` = home id | `{"timeZone":"+02:00"}` | `{"token":"<8>","secret":"<4>"}`; the module gets `region(2) + token + secret` (14 characters, for example `WE` + 8 + 4) |
| **Keys** | `m.thing.device.auth.key.get` v3.0 | `{"mac":"","uuid":"<16 chars>"}` | `{"encryptedAuthKey":"<32 hex>","random":"<32 hex>"}` |
| Server config | `smartlife.m.device.security.config` v1.0 | `{"securityLevel":0}` | `{"code":"WE-PROD","pub":1,"url0":"h3-we.iot-dns.com"}` (the `reg` object of message 5) |
| Result | `smartlife.m.device.list.token` v5.0 | `{"token":"<8>"}` | `{}` until the device registers, then `{"errorDevices":[],"successDevices":[{...}]}`; a device has `id`, `uuid`, `name`, `localKey`, `productId`, `isOnline`, `activeTime`, `ip`, `pv`, `uid` |

`encryptedAuthKey` is **used directly as the 16-byte AES key** (`key11`), and `random` as the IV of the first message. Despite the
name, the app never decrypts it: the cloud has already derived the key the module expects. (**OBSERVED**: the key decrypts the
captured first request to a frame with a valid CRC. The firmware notes in `EARU/tuya-ble.md` section 6.3 describe
`key_11 = MD5(auth_key || BLE_ID || IV)`; the cloud evaluates that, the phone never sees `auth_key`.) The older call
`thing.m.device.blu.preactive` (returns `key11`, `localKey`, `devId`) belongs to the beacon flow and was not used here.
The `uuid` comes from the module's advertisement (section 2.2.1). `encryptValue` (only for the optional bound check) is not derived yet (section 2.8).

### 2.2.1 The advertisement and the `uuid` (OBSERVED; layout confirmed by Tuya's device firmware, `tuya/agentic-kit`, `tuya_ble_prov.c`)

The module advertises two packets. The `uuid` the cloud calls and the pair request need is the module's **BLE ID**, sent encrypted:

| Packet | Field | Bytes |
|---|---|---|
| Advertising data | service data, UUID `0xFD50` | 4 bytes `43 04 00 10` (frame control, `00`, length 16) then the 16-character **product key** (`key7mapd9sdpyyf9` here): 20 bytes in all |
| Scan response | manufacturer data, company `0x07D0` | encryption mode `00`, ability `00 04`, flags `28`, then the **16-byte encrypted BLE ID**; then the local name `TUYA_` |

```
key = iv = MD5( the 20 bytes of service data )
BLE ID = AES-128-CBC-decrypt( key, iv, the 16 encrypted bytes )          = the 16-character uuid, in ASCII
flags bit 0 set  ->  the ID was a 20-character uuid packed into 15 bytes (six bits a character, 0-9 a-z A-Z, then 0xFF)
```

Checked on the real module (the decryption gives its uuid, which the cloud accepted) and implemented in
`uuid_from_advertisement` of `tools/tuya_ble_session.py`. Example with dummy values:

| | |
|---|---|
| service data | `430400106b6579376d6170643973647079796639` |
| key = iv | `23274d0139ac50fc50d0130d04982168` |
| manufacturer data (without company id) | `00000428edd65aae87e0b23a95afa5363013201c` |
| uuid | `0123456789abcdef` |

### 2.3 GATT (OBSERVED; matches `EARU/tuya-ble.md` section 1)

| Item | Value |
|---|---|
| Service | `0xFD50` (`0000fd50-0000-1000-8000-00805f9b34fb`) |
| Write | `00000001-0000-1001-8001-00805f9b07d0` (ATT handle 0x0003), the SDK uses Write Command (no response) |
| Notify | `00000002-0000-1001-8001-00805f9b07d0` (handle 0x0005), CCCD handle 0x0006 written `0100` |
| Read | `00000003-0000-1001-8001-00805f9b07d0` (handle 0x0008), empty, not used |
| MTU | the phone requests 247 (sends `f600` = 246, module answers `f700` = 247) |
| Largest packet | the phone tells the module 243 in message 1 (MTU 247 minus the 3-byte ATT header minus 1) |

### 2.4 Chunks, messages and frames (OBSERVED)

```
GATT write / notification = varint(chunk number) | payload
  chunk 0:  0x00 | varint(total length) | (protocol version << 4) | first part of the message
  chunk n:  varint(n) | next part                     (messages up to 243 bytes fit in one chunk, as in all captured writes)
message   = mode (1) | IV (16) | AES-128-CBC( frame, zero-padded to a multiple of 16 )
frame     = sn (4) | ack (4) | cmd (2) | data length (2) | data | CRC-16/MODBUS (2)       all big-endian, CRC over sn..data
```

- Protocol version nibble: the phone sends `2` (byte `0x20`), the module `4` (`0x40`).
- `mode` selects the key: `0x0B` = key11, `0x0C` = key12. Mode `0x0F` also appears (section 2.8).
- First message: IV = `random` from the cloud. Later phone messages used a fresh random IV each.
- `key12 = MD5(key11 || pair_rand)`, `pair_rand` = bytes 6 to 11 of the module's device-info reply data.
- Phone `sn` counts 1, 2, 3, ... The module answers with `sn` = its own counter and `ack` = the phone `sn` it answers (message 2
  has sn 1 / ack 1, message 4 has sn 2 / ack 2); its later unsolicited notifications use `ack` 0.

### 2.5 Commands (OBSERVED)

| cmd | Direction | Mode | Data |
|---|---|---|---|
| `0x0000` request | phone | key11 | 2 bytes: largest packet size (`00f3` = 243) |
| `0x0000` reply | module | key11 | 121 bytes, below |
| `0x0001` pair | phone | key12 | 86 bytes, below; reply 1 byte, `00` = success |
| `0x801B` Wi-Fi | phone | key12 | 4 bytes `00000001`, then the JSON below |
| `0x801F` status | module | key12 | 4 bytes `00000004`, then `{"type":0,"stage":0,"status":0}`; later `"stage":2` |
| `0x801C` | module | key12 | `0000000100` (meaning **UNKNOWN**) |
| `0x001E` | module | key12 | 1 byte `00` (net status, as in the firmware notes) |
| `0x0022` | module, then phone | key12 | module sends `0009`, phone answers `00` (meaning **UNKNOWN**) |

**Device-info reply data (121 bytes).** `[0:2]` device version (`0 0`), `[2:4]` protocol version (`4 8`), `[4]` flags (`0x25`),
`[5]` bound (`0`), `[6:12]` **pair_rand**, `[12:14]` hardware version (`0 0`), `[14:30]` a 16-byte key block (derived from the
module's auth key; not needed by the phone), `[30:121]` constants and the 16-character **product key** (`key7mapd9sdpyyf9`
for this module, preceded by length `0x10`), ending `00 00 02 03 c0 01 00 01 0f`. Fields after `[30]` other than the product
key were not interpreted.

**Pair request data (86 bytes).** `[0:16]` the module's `uuid` as ASCII, `[45]` = `01`, `[82]` = `01`, `[83]` = `01`, every other
byte `00`. The three `01` flags were copied from the capture; their meaning is **UNKNOWN**, and the other firmware variant in
`EARU/tuya-ble.md` section 3.2 uses a 44-byte layout (`uuid`, local key prefix, device id), which this module does not.

**Wi-Fi data.** `00 00 00 01` then compact JSON, keys sorted (as fastjson writes them):
`{"ccode":"IL","mac":"","pwd":"<password>","reg":{"code":"WE-PROD","pub":1,"url0":"h3-we.iot-dns.com"},"ssid":"<name>","token":"<14 chars>"}`.
`ccode` is the country code of the phone's region, `mac` stays empty, `reg` is the cloud's security-config answer, `token` is
`region + token + secret` from `s.m.gw.token.create`.

### 2.6 Full transcript (dummy values, reproducible)

The frames below are a complete exchange built by `tools/ble_transcript.py` with dummy values:
`key11 = 000102030405060708090a0b0c0d0e0f`, IV `f0..ff`, `uuid = 0123456789abcdef`, `pair_rand = a1b2c3d4e5f6`, SSID `HomeNet`,
password `correct horse`, token `WEabcdefghijkl`. The device-info reply carries the byte layout observed from the real
module with a dummy key block. Real keys, IDs and Wi-Fi details are not published. Messages are shown as the sealed message and
as the GATT chunk written or notified (chunk header `00 | length | version`).

#### Message 1: phone: device info request, cmd 0x0000
plaintext frame (16 bytes): `00000001000000000000000200f3784e`
key: key11 (mode 0x0B)
message (33 bytes): `0bf0f1f2f3f4f5f6f7f8f9fafbfcfdfeffe425d923cd811ee1afbfaec9d6532185`
GATT write (36 bytes): `0021200bf0f1f2f3f4f5f6f7f8f9fafbfcfdfeffe425d923cd811ee1afbfaec9d6532185`

#### Message 2: module: device info reply, cmd 0x0000
plaintext frame (135 bytes): `000000010000000100000079000004082500a1b2c3d4e5f60000555555555555555555555555555555550000000000000000000000000000000000000000000000040200000000000000000000000000000000000000000000000000000000010008012000000000000000106b6579376d617064397364707979663900000203c00100010f469e`
key: key11 (mode 0x0B)
message (161 bytes): `0b101112131415161718191a1b1c1d1e1f96b84f2104868983ae07a44adf9e1957268ab023ca4ed97a3eaa973c15c2c9abde1f374cb93c75fb1496fca6c4cee53cffd37d760198f523053098a127ecb78d83acb46d9289b5d8b1329d3ce5b72ed6120651839ab9bdc1c4b69ba29bd80642408c120d0d783cc154c6264df3751feb6273927d42178afcc81a9c614ed1ecba5dbbb52069cdc8c32ff64d0906b4ba5f`
GATT notification (165 bytes): `00a101200b101112131415161718191a1b1c1d1e1f96b84f2104868983ae07a44adf9e1957268ab023ca4ed97a3eaa973c15c2c9abde1f374cb93c75fb1496fca6c4cee53cffd37d760198f523053098a127ecb78d83acb46d9289b5d8b1329d3ce5b72ed6120651839ab9bdc1c4b69ba29bd80642408c120d0d783cc154c6264df3751feb6273927d42178afcc81a9c614ed1ecba5dbbb52069cdc8c32ff64d0906b4ba5f`

key12 = MD5(key11 || pair_rand) = `b7fe422ae30f23d7c2ba8220a09fccd0`

#### Message 3: phone: pair request, cmd 0x0001
plaintext frame (100 bytes): `00000002000000000001005630313233343536373839616263646566000000000000000000000000000000000000000000000000000000000001000000000000000000000000000000000000000000000000000000000000000000000000010100008c65`
key: key12 (mode 0x0C)
message (129 bytes): `0c202122232425262728292a2b2c2d2e2f8524def124c8b1704bca2361ba0c1b995116c1889cc893d61919889defdb0a5ee6488610765c57bc51c130fe43c4b4a4b0113d9989dc5fc0abefa8aedc6dfb011b49df85a296e5851656bacbfaad66695d41e0409a78e3c26b3307becc454dfcdba9d361cfb9073f6c23a52031ed6c18`
GATT write (133 bytes): `008101200c202122232425262728292a2b2c2d2e2f8524def124c8b1704bca2361ba0c1b995116c1889cc893d61919889defdb0a5ee6488610765c57bc51c130fe43c4b4a4b0113d9989dc5fc0abefa8aedc6dfb011b49df85a296e5851656bacbfaad66695d41e0409a78e3c26b3307becc454dfcdba9d361cfb9073f6c23a52031ed6c18`

#### Message 4: module: pair reply, cmd 0x0001 (0 = success)
plaintext frame (15 bytes): `00000002000000020001000100afa3`
key: key12 (mode 0x0C)
message (33 bytes): `0c202122232425262728292a2b2c2d2e2f982dbfc8cae6dff54b452dd2c688a3a5`
GATT notification (36 bytes): `0021200c202122232425262728292a2b2c2d2e2f982dbfc8cae6dff54b452dd2c688a3a5`

#### Message 5: phone: Wi-Fi credentials, cmd 0x801B
plaintext frame (165 bytes): `0000000300000000801b0097000000017b2263636f6465223a22494c222c226d6163223a22222c22707764223a22636f727265637420686f727365222c22726567223a7b22636f6465223a2257452d50524f44222c22707562223a312c2275726c30223a2268332d77652e696f742d646e732e636f6d227d2c2273736964223a22486f6d654e6574222c22746f6b656e223a2257456162636465666768696a6b6c227df467`
key: key12 (mode 0x0C)
message (193 bytes): `0c202122232425262728292a2b2c2d2e2f6efeb506f8979453811b5bb45a3d3b83772c3d58b280d64eaec64022e15b85ca1ea4003a170cd7718da7a99527ca6cd311a764dd5a8c5641ed28bda54ca88fe949907f1ff3c902ab8cc275e7e8fefc1751bd421de57ded75e6e098239345c35b3a01cfc3d1d8dd01a8587092f5a7b1f63fea1d561ef65146a4cb10d0f0708435b998fa585d3aad03552c3bfa3ce63c25ce932ff03556cbfe9b05f20830675992f2f3b1efef730b34b4fcec1fb13e1e80`
GATT write (197 bytes): `00c101200c202122232425262728292a2b2c2d2e2f6efeb506f8979453811b5bb45a3d3b83772c3d58b280d64eaec64022e15b85ca1ea4003a170cd7718da7a99527ca6cd311a764dd5a8c5641ed28bda54ca88fe949907f1ff3c902ab8cc275e7e8fefc1751bd421de57ded75e6e098239345c35b3a01cfc3d1d8dd01a8587092f5a7b1f63fea1d561ef65146a4cb10d0f0708435b998fa585d3aad03552c3bfa3ce63c25ce932ff03556cbfe9b05f20830675992f2f3b1efef730b34b4fcec1fb13e1e80`

Wi-Fi data as text: `{"ccode":"IL","mac":"","pwd":"correct horse","reg":{"code":"WE-PROD","pub":1,"url0":"h3-we.iot-dns.com"},"ssid":"HomeNet","token":"WEabcdefghijkl"}`

#### Message 6: module: notification, cmd 0x801f
plaintext frame (49 bytes): `0000000300000000801f0023000000047b2274797065223a302c227374616765223a302c22737461747573223a307d60c7`
key: key12 (mode 0x0C)
message (81 bytes): `0c606162636465666768696a6b6c6d6e6f6021e9616cbe7f6a2c39a08ad9ae65624c0fa6c661de66dcd2e668e5c8abeafbff2259c6475392418ac96cf6677670f1168f0aa4f6800b6839d9bbf07109ca09`
GATT notification (84 bytes): `0051200c606162636465666768696a6b6c6d6e6f6021e9616cbe7f6a2c39a08ad9ae65624c0fa6c661de66dcd2e668e5c8abeafbff2259c6475392418ac96cf6677670f1168f0aa4f6800b6839d9bbf07109ca09`

#### Message 7: module: notification, cmd 0x801c
plaintext frame (19 bytes): `0000000400000000801c00050000000100ee14`
key: key12 (mode 0x0C)
message (49 bytes): `0c707172737475767778797a7b7c7d7e7f0cf3766af4094d1e7a06721ebd987684e4d9300d7330d0160869d72a5fbb7f4a`
GATT notification (52 bytes): `0031200c707172737475767778797a7b7c7d7e7f0cf3766af4094d1e7a06721ebd987684e4d9300d7330d0160869d72a5fbb7f4a`

#### Message 8: module: notification, cmd 0x001e
plaintext frame (15 bytes): `0000000500000000001e0001004314`
key: key12 (mode 0x0C)
message (33 bytes): `0c808182838485868788898a8b8c8d8e8f2a71977919d8f6ea6826611b503c0f21`
GATT notification (36 bytes): `0021200c808182838485868788898a8b8c8d8e8f2a71977919d8f6ea6826611b503c0f21`

#### Message 9: module: notification, cmd 0x801f
plaintext frame (49 bytes): `0000000600000000801f0023000000047b2274797065223a302c227374616765223a322c22737461747573223a307d7406`
key: key12 (mode 0x0C)
message (81 bytes): `0c909192939495969798999a9b9c9d9e9fcbb925de744d1630a02dbc7027fc4c655bf246d8b06b2aa53a55c774a7865877fe9569292086beeab935cdda96ba8c4c8bf34b27e2e15b9e2df115b982e2a6d7`
GATT notification (84 bytes): `0051200c909192939495969798999a9b9c9d9e9fcbb925de744d1630a02dbc7027fc4c655bf246d8b06b2aa53a55c774a7865877fe9569292086beeab935cdda96ba8c4c8bf34b27e2e15b9e2df115b982e2a6d7`


### 2.7 Verification

- **Run from a laptop** (`tools/tuya_ble_pair.py`, BlueZ, 2026-11-29): scan, `uuid` from the advertisement, sign-in, three cloud calls, then device info, pair (`00`) and Wi-Fi messages. The module answered with the same notifications as in the phone capture (`0x801F` stage 0 and 2, `0x801C`, `0x001E` `00` then `01`, `0x0022`), joined Wi-Fi, and appeared in the account with its local key within seconds.
- Real capture: 11 of 11 decodable frames passed the CRC under key11 or key12 as derived above; the first request was rebuilt
  identically from `encryptedAuthKey`, `random` and `uuid`; the pair data and the Wi-Fi data were rebuilt identically from the
  `uuid`, SSID, password, token and `reg` values the SDK used.
- `python3 -m unittest test_tuya_ble_session` (in `tools/`): CRC, varint, chunking at several sizes, and a full exchange with a
  simulated module.

### 2.8 Not known yet

- **How `encryptValue` is made** (the argument of the optional `bind.status.get.batch` check; the SDK sent a 16-byte value). AES under
  MD5 of the product key, of the service data, of the uuid or of the MAC did not reproduce it. The pairing does not need it: the
  module's own reply says whether it is bound (`[5]` of the device-info data).
- Mode `0x0F` messages (about a dozen, module to phone, after the module joined Wi-Fi) were not decoded; key unknown.
- What the pair request's three `01` flags, `0x801C` and `0x0022` mean.
- Whether `auth.key.get` needs the `mac`; the SDK sent it empty.
- Which other modules use this variant. The module here advertises product key `key7mapd9sdpyyf9`, while the cloud lists the
  device under product `aqzzdswzlecsgtqf` (a metering breaker).

## 3. Differences

| | Wi-Fi (EZ/AP) | Bluetooth |
|---|---|---|
| App to device | EZ broadcast/multicast, or AP hotspot with HTTP/UDP | BLE, key11/key12 AES frames (section 2.4) |
| Pairing token | yes: `token`, `key`, `secret` from `device.token.create` | yes: `s.m.gw.token.create` (module also needs `auth.key.get`) |
| Who registers with the cloud | the device | the device (this module); `blu.active` belongs to the beacon flow |
| Completion check | poll `device.list.token`, returns the device | the same poll |
| Device ID and `localKey` | in the `device.list.token` response | in the same response |
| Needs the device on Wi-Fi | yes | the module joins Wi-Fi afterwards |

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
