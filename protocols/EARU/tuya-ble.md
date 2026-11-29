# EARU switch: Tuya Bluetooth LE protocol notes

Status of every statement is marked:

- **OBSERVED**: seen on the EARU module itself (laptop, BlueZ `bluetoothctl`, 2026-11-29).
- **REFERENCE**: taken from the open-source `ha_tuya_ble` library (MIT, PlusPlus-ua, file
  `custom_components/tuya_ble/tuya_ble/tuya_ble.py` and `const.py`). Not yet exercised against the EARU module.
- **UNKNOWN**: not established. Do not build on it.

The pairing exchange of this variant has since been captured and decoded in full: see `protocols/protocols.md` section 2 (key11 comes from the cloud's `m.thing.device.auth.key.get`, so the per-device secret problem of section 4 is solved for the App SDK's account). Nothing in this app sends these frames yet.

## 1. The module (OBSERVED)

| Item | Value |
|---|---|
| Advertised local name | `TUYA_` |
| Address | `00:33:7A:xx:xx:xx` (last 3 bytes withheld; the repository is public) |
| Signal at ~2 m | about -64 dBm |
| Address type | public |
| Pairing required to connect | **no**: a plain connect without pairing succeeds and services resolve |

### Advertisement

| Field | Value |
|---|---|
| Service UUID (16-bit) | `0xFD50` (`0000fd50-0000-1000-8000-00805f9b34fb`) |
| Manufacturer ID | `0x07D0` (Tuya) |
| Manufacturer data | `00 00 04 28 c2 57` followed by 14 device-specific bytes (withheld) |
| Service data, UUID `0xFD50` | `43 04 00 10` + 16 ASCII bytes, the 16 bytes being a Tuya **product ID (PID)** |

The PID is a product-type identifier shared by all units of a product, not a per-device secret. Its value is
`key7mapd9sdpyyf9`.

Reading of the bytes (partly inferred):

- `43 04` then `00 10`: looks like a type/length record, type `00` = product ID, length `0x10` = 16 bytes. **Inferred**,
  not confirmed by documentation.
- Manufacturer data byte 0 is `0x00`. In the reference library bit 7 of this byte means "bound to an account", so the
  module appears **not bound**. The reference expects a different layout (service `0xA201`, a 16-byte-multiple encrypted
  UUID tail), and this module's data does not fit it, so treat the "not bound" reading as **unconfirmed**.

### GATT table (OBSERVED)

One primary service, three characteristics, all vendor specific:

| UUID | Properties | Role (by analogy with the reference) |
|---|---|---|
| service `0000fd50-0000-1000-8000-00805f9b34fb` | n/a | Tuya BLE service |
| `00000001-0000-1001-8001-00805f9b07d0` | write, write-without-response | phone to device |
| `00000002-0000-1001-8001-00805f9b07d0` | notify (has a CCCD) | device to phone |
| `00000003-0000-1001-8001-00805f9b07d0` | read | UNKNOWN purpose; reads as **empty (0 bytes)** while unpaired (OBSERVED) |

**Which protocol variant this is.** `ha_tuya_ble` (section 2) uses service `0xA201` and characteristics `0x2B11`/`0x2B10`.
This module instead matches the **newer variant implemented in Tuya's own device-side firmware** (section 6): service
`0xFD50`, advertisement carrying the 16-character product key, scan response carrying the name, the company ID `0x07D0`
and an encrypted BLE ID. So **section 6 is the relevant specification for this module, and the encryption-mode and key
details of section 2.3 probably do not apply to it.** The record layout (frame header, CRC-16, AES-CBC, chunking) is
shared by both.

## 2. Framing (REFERENCE)

Chunks written to the write characteristic are at most **20 bytes** (the reference's `GATT_MTU`). Notifications from the
device use the same chunking.

### 2.1 Chunk layout

```
chunk 0:  varint(packet_num = 0) | varint(total_length) | 1 byte (protocol_version << 4) | data...
chunk N:  varint(packet_num = N) | data...
```

- `total_length` is the length of the whole encrypted message below (security flag + IV + ciphertext).
- `varint`: little-endian base-128, 7 data bits per byte, high bit set means "more bytes follow".
- `protocol_version` is the high nibble of the byte after the length. The reference takes the value from the device-info
  reply (`data[2]`).
- The receiver concatenates chunk data until `total_length` bytes have arrived. A chunk number lower than expected
  discards the partial message.

### 2.2 Message layout (before fragmentation)

```
security_flag (1) | IV (16, random) | AES-128-CBC( plaintext )
```

Plaintext, zero-padded to a multiple of 16 bytes:

```
seq_num (4, big-endian) | response_to (4) | code (2) | data_length (2) | data | crc16 (2)
```

- `crc16` covers `seq_num` through `data`. It is CRC-16/MODBUS: init `0xFFFF`, reflected polynomial `0xA001`, stored
  big-endian.
- `seq_num` increases by 1 per message sent. `response_to` is `0` for a command, otherwise the `seq_num` it answers.
- Padding bytes are `0x00` and are not part of `data_length`.

### 2.3 Keys and security flags

| Flag | Key | Used for |
|---|---|---|
| `0x01` | auth key, the 32 bytes at `data[14:46]` of the device-info reply | not used for sending in the reference |
| `0x04` | **login key** = `MD5(local_key[:6])` (ASCII of the first 6 characters of the account's local key) | the device-info request (code `0x0000`) only |
| `0x05` | **session key** = `MD5(local_key[:6] + srand)` where `srand` is the 6 bytes at `data[6:12]` of the device-info reply | every other message |

Incoming messages carry their own flag in byte 0, which selects the key for decryption.

## 3. Message codes (REFERENCE)

| Code | Name | Direction |
|---|---|---|
| `0x0000` | device info | request and reply |
| `0x0001` | pair | request and reply |
| `0x0002` | data points | send |
| `0x0003` | device status | request and reply |
| `0x0005` | unbind | send |
| `0x0006` | device reset | send |
| `0x0027` | data points v4 | send |
| `0x8001`, `0x8003`, `0x8004`, `0x8005`, `0x8006`, `0x8007` | data-point reports (several encodings) | device to phone |
| `0x8011`, `0x8012` | time requests | device to phone |

Codes `0x000C` to `0x0010` are firmware-update steps and are out of scope.

### 3.1 Device info (code `0x0000`)

Request: empty data, sent with flag `0x04`. Reply, at least 46 bytes:

| Bytes | Meaning |
|---|---|
| `[0]`, `[1]` | device version, `major.minor` |
| `[2]`, `[3]` | protocol version, `major.minor` |
| `[4]` | flags |
| `[5]` | non-zero means bound |
| `[6:12]` | `srand`, input to the session key |
| `[12]`, `[13]` | hardware version |
| `[14:46]` | auth key (32 bytes) |

### 3.2 Pair (code `0x0001`)

Request data is exactly **44 bytes**: ASCII `uuid`, then `local_key[:6]`, then ASCII `device_id`, zero-padded to 44.
Reply is one byte: `0` success, `2` already paired (treated as success), anything else failure.

### 3.3 Data points (code `0x0002` and reports)

A data point carries an id and a type: `0` raw, `1` bool, `2` value, `3` string, `4` enum, `5` bitmap. For a relay the
switch is a bool data point. **Which data point id the EARU module uses is UNKNOWN**; the cloud API names it
`switch_1` (see `doc/system_requirements.md` F4), the BLE id has to be read from the device.

## 4. What is needed to actually talk to the module

**Verified answer (from Tuya's device firmware, section 6): yes, a per-device secret is required, and a random or
placeholder key cannot work.**

- The first request must itself be encrypted with `key_11 = MD5(auth_key || BLE_ID || IV)`. The module checks the
  encryption mode and CRC and **silently drops** anything that does not decrypt correctly. This matches what was observed:
  no reply and no disconnect.
- `auth_key` is a 32-byte secret burned into the module at the factory. It is **not** in the advertisement and is **not**
  the cloud project's Access ID/Secret. It is held by Tuya's cloud; the official app obtains it for the signed-in user.
  Whether a third-party project can obtain it through the public OpenAPI is **not established** and nothing found so
  far suggests it can.
- The cloud pairing token (the third value in the credentials message) is a separate credential. It does not help the
  BLE handshake.
- The `local_key`, `uuid` and `device_id` of an **already activated** device are available from the cloud project once the
  account is linked (done for two other devices on this account), but they unlock the post-activation control path, not
  provisioning of a new module.

Consequences:
- Provisioning this module **over Bluetooth** needs its `auth_key`. Until that is obtained, the BLE route is closed.
- Routes that do **not** use a per-device secret are EZ mode (UDP broadcast, verified in the open-source tuya-convert
  `smartconfig` code) and AP mode (not verified). They need only the cloud pairing token and Wi-Fi details, and EZ needs a
  2.4 GHz sender.

## 5. Test plan on the laptop (no phone)

1. Scan, filter on manufacturer ID `0x07D0` or service `0xFD50`, print the advertisement. **Done by hand, see section 1.**
2. Connect without pairing, resolve services, compare the GATT table with section 1. **Done by hand.**
3. Enable notifications on `...0002`. Expect success. Read `...0003` and record the value.
4. Send a device-info request (flag `0x04`) built as in section 2 with a placeholder login key. Record any notification,
   or the disconnect, to learn how the module reacts to a wrongly keyed message.
5. Only with real credentials from a linked Tuya account: send device-info with the correct login key, derive the
   session key, send pair, then a status request, then a switch data point.

Steps 3 and 4 are safe to run: they only enable notifications, read, and send a message the module cannot decrypt.
Step 5 changes device state and needs account credentials.

### Results so far (OBSERVED, 2026-11-29, `tools/tuya_ble_probe.py`)

| Step | Result |
|---|---|
| 1 scan | Module found, advertisement as in section 1. It advertises only for a few minutes after being put in pairing mode. |
| 2 connect | Connects without pairing; services resolve; GATT table matches section 1 exactly. |
| 3 notify and read | Notifications enable without error. Reading `...0003` returns 0 bytes. |
| 4 device info with placeholder key `000000`, protocol version 2 | Both chunks (20 + 17 bytes) accepted by the write characteristic. **No notification within 10 s and the module did not drop the link.** A wrongly keyed message is silently ignored. |

Consequences: the transport and chunk sizes are accepted, but nothing yet confirms the framing in section 2. That needs a
reply to a correctly keyed message, which needs the account's local key (section 4). It is also still unknown whether an
unbound module expects a different first message or key than the reference uses.

### Tools

`tools/tuya_ble_probe.py` (Linux, BlueZ over D-Bus) implements steps 1 to 4:

```
python3 tools/tuya_ble_probe.py scan                       # step 1
python3 tools/tuya_ble_probe.py inspect <ADDRESS>          # steps 2 and 3
python3 tools/tuya_ble_probe.py info <ADDRESS> --dry-run   # step 4, prints the frames only
python3 tools/tuya_ble_probe.py info <ADDRESS>             # step 4, sends the device-info request
```

`tools/tuya_ble_frame.py` holds the framing from section 2, and `python3 -m unittest tools.test_tuya_ble_frame`
runs its 19 self-consistency tests. The tool has no pair or data-point command on purpose.

The module only advertises while it is in pairing mode (it stops after a few minutes), and BlueZ forgets an unpaired
device about 30 seconds after its last advertisement. Put the module back into pairing mode before each run.

## 6. Provisioning protocol of the 0xFD50 variant (SOURCE: Tuya device firmware, Apache-2.0)

Source: `tuya/agentic-kit`, `modules/tuya-ble/` (`tuya_ble_prov.c` and `CONTEXT.md`), the device side of the exchange.
Status: **read from source, not yet run against the EARU module** (that needs `auth_key`). The advertisement observed in
section 1 matches this firmware's description, which is why it is believed to apply.

### 6.1 Advertising (matches section 1)

| Packet | Content |
|---|---|
| Advertising data | flags, service `0xFD50`, the 16-character **product key** (here `key7mapd9sdpyyf9`) |
| Scan response | encrypted BLE ID, device name, company ID `0x07D0`, capability bytes |

### 6.2 Packet and frame

```
Packet = [encryption mode (1)] [IV (16)] [AES-128-CBC( Frame )]       (mode 0x00 has no IV and no encryption)
Frame  = sn (4) | ack_sn (4) | cmd (2) | data_len (2) | data | crc16 (2)    (big-endian, CRC-16/MODBUS over header+data)
```

- Encryption modes: `0x00` none, `0x0B` key_11, `0x0C` key_12. Anything else is dropped.
- CBC padding: sender pads only a frame that is not block-aligned; the receiver locates the CRC from `data_len` and
  ignores trailing bytes.
- `sn` must be non-zero and strictly increasing, or the frame is dropped as a replay.
- Chunking over GATT uses the same `packet number | length | version | data` scheme as section 2.1, default 20 bytes.

### 6.3 Keys (all need `auth_key`)

```
BLE_ID   = 16 bytes derived from the module's uuid (used directly if 16 chars, compressed if 20)
key_11   = MD5( auth_key || BLE_ID || IV_of_the_packet )          IV doubles as the app's "server_rand"
key_12   = MD5( key_11 || pair_rand )                              pair_rand = 6 bytes chosen by the module
```

### 6.4 Command sequence

| Step | cmd | Mode | Detail |
|---|---|---|---|
| 1 device info request | `0x0000` | **must be `0x0B`** | data starts with the app's maximum packet size, 2 bytes big-endian, range 20 up to the module's buffer. Otherwise dropped. |
| 1 reply | `0x0000` | `0x0B` | contains protocol version, `pair_rand` at bytes 6 to 11, a register key = AES-ECB(`auth_key` first 16 bytes, server_rand) at bytes 14 to 29, radio capability, BLE ID length and capability tail. |
| 2 pair request | `0x0001` | `0x0C` | data is the 16-byte BLE ID, which must equal the module's. Reply is 1 byte, `0` on success. After a success the module also sends net status `0x001E`. |
| 3 Wi-Fi credentials | `0x0021` (direct) or `0x801B` (transparent) | `0x0C`, only after pairing | JSON `{"ssid": "...", "pwd": "...", "token": "..."}`. The token is at most 16 characters, SSID and password have length limits, and all three must be non-empty strings (the password may be empty). |
| optional Wi-Fi list | `0x801E` big-data, subcommand `0x0003` | `0x0C` | the module scans and returns nearby networks as JSON `ssid`, `rssi`, `sec`. This is what a phone app uses to offer a network list. |
| optional status | `0x801E`, subcommand `0x0004` | `0x0C` | returns a fixed `{"type":1,"stage":0,"status":0}`. It is not live join progress. |

After step 3 the module joins Wi-Fi and activates against the cloud using the token. The firmware's own documentation says
the credentials callback firing is not proof that the Wi-Fi join or the activation succeeded.

### 6.5 Why the earlier probe got no answer

`tools/tuya_ble_probe.py` sent a frame with security flag `0x04` and a placeholder login key, which is the other
variant's scheme. For this module the first request must use mode `0x0B` and `key_11`, so the module dropped it silently.
Both explanations give the same observation, so that test cannot tell the variants apart. Do not read the silence as proof
that the framing in section 2 is right.
