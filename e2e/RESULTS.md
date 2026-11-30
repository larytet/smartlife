# Pairing tests: what was tried, what did not work, what worked

Session of 2026-11-30. Setup: Kotlin pairing code from `main`, the laptop's Bluetooth (BlueZ, system `python3`), the real EARU module, account larytet.android on the Smart Life app gateway. Plan: `e2e/README.md`.

## Worked

**Simulated pairing (part A).** 209 matrix scenarios and 100 random ones against the real `TuyaBlePairer`: every combination of the three cloud legs (phone before Bluetooth, module to cloud, phone polling; up, down, flaky, rejected) with 19 module faults, chunk sizes 20 to 243, awkward SSIDs and passwords, a wrong password, 5 GHz, and cancel at seven points. All pass: no hang, a typed result every time, the link closed, no stray cloud calls, Wi-Fi details unchanged. About 20 s on the host.
- The same test also passes inside `docker compose -f e2e/docker-compose.yml run --rm pairing-sim` (image `ghcr.io/cirruslabs/android-sdk:34`, 9 min 42 s including the image download and a cold Gradle build).
- The full Kotlin-build unit suite passes.
- Hardening that came with it: unreachable cloud is a `CloudUnreachable` (an `IOException` used to escape); cloud calls before Bluetooth are retried; the device poll tolerates a few failures; damaged module data is a `BLUETOOTH_ERROR`; a connect that never finishes times out.

**Laptop pairing.** `tools/tuya_ble_pair.py` paired the real module three times in this session. The LED went from fast blink to solid green each time, and the cloud listed the device under the new token.

**BLE reset, 0x0006: probably, one observation.** Three runs of `tools/tuya_ble_reset.py` in total. Two were on a module in pairing mode (unbound, so they show nothing). One was on the online module (solid green, per the user): the LED then started blinking, and the next `tuya_ble_pair.py` run paired it again. That is consistent with a reset over Bluetooth with no cloud call and no button press, but it rests on that single run and on the user's "blinking" (fast or slow was not asked). The module's answer to the command was not decoded and nothing in the cloud showed an unbind. Needs repeating, with the user stating fast or slow blink, before it is relied on.

## Did not work

**Reset when the module has been online for a while.** Once the module is solid green it stops advertising over Bluetooth, so neither the BLE reset nor a new pairing can reach it. Scans of 30 s and 60 s found nothing.
- The loop (`tools/tuya_ble_loop.py`, `e2e/logs/`) failed 3 of 3. In iteration 1 the module paired and registered (42.9 s), then the scan for the reset found no module. Iterations 2 and 3 found none either, because the module was still online. It stopped after 3 failures in a row, as designed.
- The one probable reset came soon after a pairing; the loop's reset came about 90 s after the module joined Wi-Fi (40 s of listening in `run_ble`, then the 43 s registration wait). How long the window stays open is not measured.
- To get the module advertising again, the user has to reset it by hand (button or power cycle).

**Cloud reset-factory.** `PUT /v1.0/devices/{id}/reset-factory` could not be tried: the project API answers `1106 permission deny` for the device, and `authorized-login` for the account fails with `2427 the user did not scan the code to bind the cloud project`. The account has never been linked under the project's Devices, Link App Account. Not an answer about the endpoint itself.

**Reading the module's answers.** After `0x0006` the module sends one 33-byte message in mode `0x0F` that does not decrypt with key11 or key12. A bound module once answered device info in mode `0x0E` (33 bytes), also unreadable. Both are unexplained.

**Loop startup.** The first start crashed because `e2e/reports/` was root-owned (created by Docker). The loop now writes to `e2e/logs/`.

## Unknown

- How long after joining Wi-Fi the module keeps advertising, and what keeps it advertising (the one successful reset came soon after a pairing, which suggests a window of a minute or two).
- Whether the device record stays in the cloud account after a BLE reset.
- Whether `0x0005` (unbind) or a reset payload of `00` or `01` behaves differently from the empty `0x0006`.
- Whether the cloud reset-factory endpoint exists for this product.
- The Android Bluetooth layer (`AndroidBle.kt`) is not covered by the simulation.

## Next

1. Measure the advertising window: pair, then scan every 10 s and log when it disappears.
2. Make the loop reset straight after the registration check, without the 40 s listen, and retry the scan while the window may still be open.
3. Link the account under the project to try the cloud reset-factory and remove calls.
4. Capture the Smart Life app's own remove call with the SDK debug build.
