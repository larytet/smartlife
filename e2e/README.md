# Pairing end-to-end tests

Two parts. **A** runs anywhere, in Docker, with no hardware. **B** repeats pairing against the real EARU module and needs the laptop's Bluetooth.

```
docker compose -f e2e/docker-compose.yml run --rm pairing-sim            # part A, about 3 minutes the first time
PAIR_SOAK=1000 docker compose -f e2e/docker-compose.yml run --rm pairing-sim
./gradlew :app:testDebugUnitTest -Ptuya.backend=kotlin --tests '*PairingMatrixTest*'   # the same without Docker
```

Reports land in `e2e/reports/` (gitignored).

## A. Simulated pairing

### What is under test
The real `TuyaBlePairer`, `TuyaBle.Session` and the Wi-Fi/JSON/framing code, driven the way `TuyaAppPairing` drives them. Replaced by simulators: the Bluetooth link (`SimModule`), the phone's cloud and the module's own route to the cloud (`SimCloud`). The Android GATT layer (`AndroidBle.kt`) and the real HTTP transport are not covered here; part B and the phone cover them.

### Cloud reachability: three independent legs
Pairing touches the cloud in three places that can fail separately.

| Leg | Who talks to the cloud | When | States |
|---|---|---|---|
| `pre` | phone | before Bluetooth: Wi-Fi token, region config, BLE keys | `UP`, `DOWN` (unreachable), `FLAKY` (first call of each kind fails, retry works), `REJECTED` (server error, retry does not help) |
| `device` | the module, over the router | after it joined Wi-Fi: registering | `UP`, `DOWN` (joins Wi-Fi, cannot reach the cloud), `SLOW` (registers late, inside the wait) |
| `poll` | phone | waiting for the device to show up | `UP`, `DOWN`, `FLAKY` (every other poll fails), `REJECTED` |

The matrix runs all 4 x 3 x 4 = 48 combinations, each with a well-behaved module and with one that drops the link after the Wi-Fi details (as the real one does).

### Module faults (`Fault`)
- **Before Bluetooth:** `NOT_ADVERTISING` (the module's 100 s window closed), `CONNECT_FAILS`, `CONNECT_HANGS`.
- **Silent or dropping:** `SILENT_AT_INFO`, `SILENT_AT_PAIR`, `DROP_AT_INFO`, `DROP_AT_PAIR`, `DROP_MID_MESSAGE`.
- **Bad data:** `PAIR_REFUSED`, `PAIR_BAD_CRC`, `PAIR_WRONG_CMD`, `INFO_TRUNCATED`, `INFO_GARBAGE`, `DUP_CHUNK`, `WRONG_KEY`.
- **Benign, must still pair:** `DROP_AFTER_WIFI`, `NO_NET_STATUS`, `NOISE_AFTER_WIFI`, `SLOW_REPLIES`.

Each fault runs against all four `pre` states.

### Other axes
- **Chunk size:** 20, 21, 23, 64, 100, 185, 243 bytes.
- **Wi-Fi details:** quotes, backslashes, unicode, emoji, newlines, JSON-looking text, a 32-character SSID, a 63-character password, an empty password. The module compares what it received with what was typed, so any change on the way shows up as a failed join.
- **Wi-Fi the module cannot join:** a mistyped password and a 5 GHz network. Expected result: `TIMEOUT` after the wait.
- **Cancel:** the user gives up 0 to 300 ms in, which lands in each stage.
- **Random:** 100 seeds (`PAIR_SOAK=n` for more) mix all of the above. A failing scenario prints its id, for example `seed-58`, and reruns identically.

### Oracle and invariants
`expected(scenario)` in `sim/Scenario.kt` says what a correct app reports: paired, one of the `PairFailure` reasons, a cloud error or cancelled. Where two answers are acceptable (both the connect and the cloud failed) it returns a set. Beyond the outcome, every run checks:
1. It finishes inside 4 s (no hang).
2. It ends in a typed result: `BlePairException`, `CloudException` or cancellation. Anything else is a crash.
3. A link that was opened is closed.
4. No cloud call happens after it returns (no leaked coroutine).
5. No cloud call is made for a module that is not advertising.
6. On success, the module received the SSID and password byte for byte.

### Files
- `app/src/test/.../ble/sim/Scenario.kt`: scenario fields, `expected`, matrix and random generators.
- `.../sim/SimWorld.kt`: `World`, `SimCloud`, `SimModule`.
- `.../sim/PairingMatrixTest.kt`: the runner.

To add a case, add a `Fault` or a scenario to `Scenarios.matrix()` and extend `expected` and `SimModule`.

### Hardening that came with the harness
The harness was designed from reading the pairer, and these changes went in with it: a network error from the cloud escaped as `IOException` and crashed the pairing flow; one dropped poll aborted a pairing whose device had already registered; a damaged reply from the module raised `IllegalArgumentException`; a connect that never completed had no timeout of its own; one dropped cloud call before Bluetooth ended the attempt although a retry takes milliseconds.

### Not covered here
Double tap on Pair, the app going to the background, Bluetooth switched off mid-run, the Android 12 permission prompts, scan results (see `doc/test_plan.md`, L2 and L4).

## B. Real module, reset-factory loop

Goal: pair the real module many times without touching it. `PUT /v1.0/devices/{id}/reset-factory` is meant to unpair the device and send it back to fast-blink mode. Only a third-party mirror lists it, so step B1 settles whether it works before anything is built on it.

Preconditions: the laptop's Bluetooth works (`tools/tuya_ble_pair.py` has paired the module before), `tuya.toml` has `[cloud]` keys and `[device_earu_breaker]`, the module is registered and online, nothing dangerous is wired to the relay (a reset may switch it).

### B1. Does reset-factory exist and work?
1. `GET /v1.0/devices/{id}`: the device is `online: true`.
2. `PUT /v1.0/devices/{id}/reset-factory`. Record the HTTP answer.
   - Pass: `success: true`. The LED goes to fast blink within 30 s, the module advertises `TUYA_`, and `GET /v1.0/devices/{id}` no longer returns it, or returns it offline.
   - Permission error ("No space permission", "api not subscribed"): check the project's API subscriptions in the Tuya console, then retry.
   - Not found or unknown method: go to B2.
3. Pair it again with `tools/tuya_ble_pair.py`. Pass: it registers and answers `GET /v1.0/devices/{id}/status`.

Findings so far (laptop, `tools/tuya_ble_reset.py` and `tools/tuya_cloud_reset.py`):
- **Project API:** `GET /v1.0/devices/{id}` answers `1106 permission deny` for the device paired through the app account (larytet.android). That account has not scanned the project's link-app QR code, so the project cannot see its devices at all (`authorized-login` says code 2427). Link the account under the project's Devices, Link App Account first; until then reset-factory cannot even be tried.
- **BLE 0x0006:** on a module in pairing mode, after device info and pair, the module answers the reset message with one 33-byte mode 0x0F message that decrypts under neither key11 nor key12, and keeps advertising. Whether it reset is unknown, because a module in pairing mode is already unbound. Mode 0x0F is the unknown key from protocols.md 2.8.
- **BLE 0x0006 on a bound module (one observation, not yet repeated):** with the module online (solid green), the same sequence (device info, pair, `0x0006` with empty data) was followed by a blinking LED (fast or slow not recorded), and a second `tuya_ble_pair.py` run then paired it again. Consistent with a reset back to pairing mode with no cloud call, but based on a single run. The module's mode 0x0F answer is still unread.
- **Registered module over BLE:** a module that is still bound to the account answered device info with a mode 0x0E message (33 bytes) that does not decrypt with key11. Not understood.

### B2. Fallbacks, in this order
1. `DELETE /v1.0/devices/{id}` (remove). The module resets on its next cloud connect, so power-cycle it.
2. The app gateway's remove call: capture it from the SDK debug log (`-Ptuya.debug=true`) while removing the device in the Smart Life app, then call it from the Kotlin client.
3. BLE reset, 0x0006 (and unbind, 0x0005), after pairing over BLE. Not implemented yet. First verify the code on the module.

### B3. The loop
For i in 1..N (start at N = 10, then 100):
1. Wait for `TUYA_` to advertise (at most 60 s, else record a failure).
2. Pair with the laptop script. Record the time to advertise, the time to register, and the outcome.
3. Check the device is online and `switch_1` reads back.
4. Reset with the call that passed in B1 or B2.

Write one CSV row per iteration (index, times, outcome, error text). Stop after 3 failures in a row and hand over to the user. Do not retry blindly: a module that stays registered needs a button reset.

### B4. Variants, run once each between loops
- Wrong Wi-Fi password: expect `TIMEOUT`, then a correct pairing works with no reset.
- Router off: pairing times out and the module stays in pairing mode.
- Kill the pairing process mid-exchange, then pair again.
- Reset while the module is offline (router off): expect it to stay registered until it reconnects; record what happens.
- Reset right after pairing, and twice in a row.
- Cloud blocked on the laptop (firewall rule) during the poll: the module registers, the tool reports an error, and the next listing shows the device.

### B5. Reporting
Success rate, median and worst time to advertise and to register, and every failure with its log. Anything that differs from the simulator (part A) becomes a new scenario or fault there.
