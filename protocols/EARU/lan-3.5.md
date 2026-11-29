# EARU module: local-network protocol 3.5 and device sharing

Status: **implemented and unit-tested against a stand-in device; not yet confirmed on the real module.**
Sources: Tuya `TuyaOpen-Core` `iot-core/lan/tuya_lan.c` (device side), TinyTuya `PROTOCOL.md`.

- Discovery: UDP broadcast on 6667, v3.5 frame (same layout as `ap-mode.md`), key `MD5("yGAdlopoPVldABfn")`, JSON has `gwId` and `ip`.
- Session: TCP 6668. Frames use the 6699 layout with AES-128-GCM.
  1. phone -> `0x03`: randA (16 bytes), frame keyed with the local key
  2. device -> `0x04`: randB (16) + HMAC-SHA256(localKey, randA) (32); phone verifies
  3. phone -> `0x05`: HMAC-SHA256(localKey, randB)
  4. session key = first 16 bytes of AES-128-GCM(localKey, nonce = randA[0..12), plaintext = randA xor randB)
- Commands under the session key: query `0x10` (`{"gwId","devId"}`), control `0x0D` (`"3.5"` + 12 zero bytes, then `{"protocol":5,"t":..,"data":{"dps":{"1":true}}}`). Device replies start with a 4-byte return code.

## Share code
`SL1-` + Base32 (A-Z, 2-7) of `[idLen][id][keyLen][localKey][name]` + 16-bit CRC, in groups of 5. Case-insensitive; spaces and hyphens ignored; 0/1/8 read as O/I/B. Carries no address, account or cloud data. The same string is the QR content. Anyone holding it can switch the device from the same Wi-Fi network.
