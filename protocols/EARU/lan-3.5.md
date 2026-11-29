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

## Push updates (status listener)
The app keeps the TCP session open while a screen shows the device (`LanUpdates`), instead of polling.
- Heartbeat: command `0x09`, empty payload, under the session key, every 10 s. Any frame received within 5 s counts as the answer; otherwise the socket is closed and reopened.
- Status push: command `0x08`, JSON with the changed data points under `dps` (or `data.dps`), sent by the device without being asked. Query (`0x10`) and control (`0x0D`) replies are decoded the same way. Values are merged so the latest value of each data point is kept.
- After each (re)connect the app sends one query (`0x10`) to get the full state. Reconnect waits 1 s, doubling to 30 s.
- Requests (switch, status read) go through the open session; a second socket is opened only if that fails.

Status: **push is implemented and unit-tested against the stand-in device only. Not verified on a real EARU module:** that it sends `0x08` frames on its own and what their payload looks like (with or without a return code, `dps` or `data.dps`); that it answers `0x09` and the 10 s interval keeps the session alive (some firmware closes idle sessions sooner or later); how many simultaneous TCP connections it accepts (the design assumes one is safe, and the app's own control calls share it); whether power/voltage points are pushed or must be queried.

## Share code
`SL1-` + Base32 (A-Z, 2-7) of `[idLen][id][keyLen][localKey][name]` + 16-bit CRC, in groups of 5. Case-insensitive; spaces and hyphens ignored; 0/1/8 read as O/I/B. Carries no address, account or cloud data. The same string is the QR content. Anyone holding it can switch the device from the same Wi-Fi network.
