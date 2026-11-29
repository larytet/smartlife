# EARU module: EZ (SmartConfig) Wi-Fi provisioning

Status: **the encoder is implemented and unit-tested; it has not yet been run against the EARU module.**
Source of the scheme: the open-source `tuya-convert` project (`scripts/smartconfig/`, MIT), itself ported from
`tuyapi/link`. Why EZ and not Bluetooth: see `tuya-ble.md` section 4 (Bluetooth provisioning needs a per-device secret
that is not available to us). EZ needs only Wi-Fi details and the cloud pairing token.

## Idea

A module in EZ mode (LED blinking fast) sniffs 2.4 GHz Wi-Fi frames. A sender on the same band transmits UDP packets
whose **lengths** (broadcast) and **destination addresses** (multicast) carry the data. Wi-Fi encryption hides payloads
but not these two properties, which is why it works on a normal WPA2 network.

## Data sent

```
token_group = region + token + secret          region/token/secret come from the cloud pairing-token call
```

The pairing token call: `POST /v1.0/device/paring/token` (Tuya's own spelling) with `{uid, timeZoneId, paring_type: "EZ"}`
using the project token and the uid of an account linked to the project. It returns `region`, `token` (8 characters),
`secret` and `expire_time`. Verified working with this project's keys on 2026-11-29. The token is short-lived.

## Broadcast channel (UDP to 255.255.255.255:30011, payload `0x00` repeated N times, N is the value)

- Head, repeated 40 times: lengths `1, 3, 6, 10`.
- Body, repeated 10 times. Let `P = [len(password), password..., len(token_group), token_group..., ssid...]`, `n = len(P)`:
  - 4 header values: `(n >> 4) | 16`, `(n & 15) | 32`, `(crc8([n]) >> 4) | 48`, `(crc8([n]) & 15) | 64`.
  - For each group of 4 bytes of `P` with sequence number `s` (from 0): `(crc8([s, b0..b3]) & 0x7F) | 128`,
    `s | 128`, then each byte as `byte | 256`.
  - Then `n - i` filler values of 256, where `i` is the start index of the last group (reference behavior).
- `crc8` is the reference's bitwise CRC-8 with polynomial constant `0x18` (reflected, right-shifting).

## Multicast channel (UDP to 226.x.y.z:30012, payload one `0x00` byte, IP carries two bytes)

- Head, repeated: `"TYST01"` as bytes, pairs mapped to `226.<seq>.<second>.<first>`, sequence starting at 120.
- Body sections, each preceded by `len, len, crc32(plaintext) little-endian`:
  - SSID, plaintext, sequence starting at 64.
  - Password, AES-128-ECB with the fixed key `a3c6794oiu876t54` after zero padding to 16 bytes, sequence starting at 0.
  - `token_group`, plaintext, sequence starting at 32.
- Packets are sent 5 ms apart. The whole sequence is repeated for about a minute.

## Using the tool

```
export WIFI_SSID='...' WIFI_PASSWORD='...'
python3 tools/tuya_ez.py              # dry run: nothing is transmitted
python3 tools/tuya_ez.py --send       # fresh token, then transmit, then wait for the device to appear in the cloud
python3 -m unittest tools.test_tuya_ez -v
```

Before `--send`: the module's LED must blink fast, and this machine must be associated with a **2.4 GHz** access point.
The tool polls the project's device list afterwards and prints the new device when the module registers.

## If nothing appears

- LED not fast-blinking: hold the module's button until it is (a slower blink is AP mode, a different procedure).
- Sender on 5 GHz, or on a different network than the one given: the module hears nothing.
- Router with "client isolation" or "AP isolation" on: broadcast and multicast frames may be dropped.
- Wrong password: the module joins nothing and the LED stays in EZ mode.
- Token expired: run `--send` again; it fetches a new one each time.
- Module on firmware that dropped EZ support: AP mode (hotspot `SmartLife-XXXX`, not yet implemented) is the fallback.
