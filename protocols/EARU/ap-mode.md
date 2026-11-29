# EARU module: AP-mode Wi-Fi provisioning

Status: **specification read from Tuya's official open-source device-side code; no packet has been sent to the EARU
module yet.** Nothing here is run or tested in this repository.

Sources (Apache-2.0, Tuya): `tuya/TuyaOpen`, `src/tuya_service/netmgr/src/ap_netcfg.c`; `tuya/TuyaOpen-Core`,
`iot-core/protocol/tuya_protocol.h`; `tuya/tuya-iotos-embeded-sdk-wifi-ble-bk7231n`, `sdk/include/lan_protocol.h`;
`tuya/tuya-iotos-embeded-multimedia-demo` (Wi-Fi driver adapter, MIT).

## Why this matters

Unlike Bluetooth provisioning (`tuya-ble.md`, needs a per-device `auth_key`), the **default AP mode uses only fixed,
public constants**. So it is a route that does not need any secret held by Tuya for the device. The cloud pairing token
is still needed to activate the device afterwards, and the project keys can issue it.

## Observed on the EARU module (2026-11-29)

- It broadcasts an **open** hotspot `SmartLife-XXXX` on 2.4 GHz (channel 6). The suffix equals the last two bytes of its
  Wi-Fi MAC, one less than its Bluetooth address.
- Its LED blinks 1 s on, 2 s off while in this state.

## Observed on the module's broadcast and ports (2026-11-29, verified by running `tools/tuya_ap.py`)

- Address `192.168.176.1` (the newer default, not `192.168.175.1`).
- Broadcast on UDP 6667 decoded successfully with the fixed frame key, which **confirms the v3.5 frame layout,
  AES-GCM use and key**. Fields: `version "3.5"`, `active 0`, `productKey` equal to the Bluetooth product key,
  `apConfigType 3`, `CombosFlag 56`, `sl 0`, `encrypt true`, `token true`, `wf_cfg true`. The broadcast also carries the
  device id (`gwId`) and `uuid`.
- `apConfigType` is **3** here; the reference firmware advertises **1**. Tuya's public code does not define 3, so this
  module runs a firmware variant that is not published.
- TCP 6668 and 7001 are both open. **As soon as a client connects, the module sends a TLS ClientHello** (`16 03 03 ...
  01 ...`, TLS 1.2). So on this connection the **module is the TLS client and the phone side must be the TLS server**,
  even though the phone opens the TCP connection. An ordinary TLS client (`openssl s_client`) fails with
  "unexpected message", which is what the first attempt hit.
- Correction: earlier in this note the device was described as a TLS server. That was a misreading of
  `tuya_tls_connect(...)` being called on an accepted socket, which is a client-side handshake.

## The exchange (device side, newer "v3.5" firmware generation)

```
phone joins the device's hotspot
device  -> UDP broadcast, port 6667, every 1 s : v3.5 frame, JSON describing itself
phone   -> TCP connect to the device, port 6668. The DEVICE then opens TLS as the client (ClientHello first);
           the phone answers as the TLS SERVER with the pre-shared key
phone   -> v3.5 frame, type 0x14 (FRM_AP_CFG_WF_V40) : JSON {"ssid": ..., "passwd": ..., "token": ...}
device  -> v3.5 frame, same type, ret_code 0 on success
device  -> leaves AP mode, joins the Wi-Fi, activates against the cloud with the token
```

Constants (all public, from the source):

| Item | Value |
|---|---|
| Hotspot address | `192.168.175.1` in Tuya's older adapter code; `192.168.176.1` is the default in the newer code. Read the address from the broadcast. |
| Discovery port | UDP `6667` |
| Config port | TCP `6668` (TLS with PSK) |
| Pincode variant port | TCP `7001`. Used only when the device is configured with a pincode or QR code. The PSK is then derived from the pincode and the device uuid, which would need per-device data. |
| TLS PSK (default) | key = ASCII `123456`, identity = ASCII `psk_identity` |
| Frame key (`app_key`) | `MD5("OXLvslCvUxcTPLGO")`, 16 bytes |

### v3.5 frame (all integers big-endian)

```
00 00 66 99 | version/reserved (1) | reserved (1) | sequence (4) | type (4) | length (4)
            | nonce (12) | ciphertext | tag (16) | 00 00 99 66
```

- Cipher: AES-128-GCM with `app_key`. The 14 bytes from the version byte through `length` are the associated data.
  (The GCM detail is from the shape of the structures and the known v3.5 LAN format; confirm against a real frame.)
- Plaintext: `ret_code` (4 bytes) followed by the data. Phone to device frames carry `0` as the code.
- Discovery JSON fields: `ip`, `uuid`, `active` (0 when not activated), `version`, `sl`, `apConfigType`, `CombosFlag`.
- Config JSON: `ssid` required and non-empty, `token` required, `passwd` optional (open networks). The firmware also
  reads an optional `reg` object.
- Other frame types seen in the same header: `0x16` get device info, `0x17` set device schema, `0x18` set time,
  `0x19` set activation info.

## Unknowns

1. ~~Which firmware generation.~~ Resolved: the broadcast says `version 3.5`. What is still unknown is what
   `apConfigType 3` changes compared with the reference's 1.
2. ~~The exact AES-GCM details.~~ Resolved for the broadcast frame (decoded with the documented layout). Which TLS-PSK
   cipher suite the module offers is recorded when `tools/tuya_ap.py --diagnose` or a failed `--send` prints its
   ClientHello. Whether the module accepts the config frame is not yet known.
3. Whether the module's firmware has AP mode enabled in the same way as the open reference code.

## What the sender machine has to do

1. Fetch the pairing token first (needs internet): `POST /v1.0/device/paring/token`.
2. Join `SmartLife-XXXX`. The hotspot has no internet, so the machine is offline during this step.
3. Listen for the 6667 broadcast to learn the module's address and version, then send the config.
4. Rejoin the home network and poll the project for the new device.
