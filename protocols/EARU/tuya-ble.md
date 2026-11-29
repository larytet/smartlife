# EARU switch: Tuya Bluetooth LE protocol notes

Status of every statement is marked:

- **OBSERVED**: seen on the EARU module itself (laptop, BlueZ `bluetoothctl`, 2026-11-29).
- **REFERENCE**: taken from the open-source `ha_tuya_ble` library (MIT, PlusPlus-ua, file
  `custom_components/tuya_ble/tuya_ble/tuya_ble.py` and `const.py`). Not yet exercised against the EARU module.
- **UNKNOWN**: not established. Do not build on it.

Nothing in this app sends these frames yet. This document is the specification the first test tool will follow.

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

**Difference from the reference**: `ha_tuya_ble` uses service `0xA201` and characteristics `0x2B11` (write) and `0x2B10`
(notify). This module uses the newer `0xFD50` service with `0000000N-0000-1001-8001-00805f9b07d0` characteristics. The
framing below may or may not carry over unchanged. Verify before relying on it.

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

The device-info request is encrypted with a key derived from `local_key`, and the pair request needs the `uuid` and
`device_id`. The reference library gets all three from the Tuya cloud for the owning account. They are **not** in the BLE
advertisement. Therefore:

- Without those credentials the module will not answer a correctly keyed device-info request. Whether it answers an
  incorrectly keyed one with anything useful is UNKNOWN.
- Putting new Wi-Fi credentials (SSID, password, registration token) onto a combo module is a **different** message set
  that this reference does **not** contain. Its format is UNKNOWN. The EZ-mode (UDP) and AP-mode paths are separate and
  also not covered here.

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
