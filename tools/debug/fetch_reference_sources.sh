#!/usr/bin/env bash
# Downloads the OFFICIAL open-source references the protocol notes in protocols/EARU were derived from, into
# .reference/ (gitignored). Needs the GitHub CLI (`gh`) logged in. Read-only; nothing is executed.
#   - tuya/TuyaOpen            AP-mode device side: ap_netcfg.c (Apache-2.0)
#   - tuya/TuyaOpen-Core       v3.5 frame definitions and (de)serialisation (Apache-2.0)
#   - PlusPlus-ua/ha_tuya_ble  Tuya BLE framing and key derivation as used by Home Assistant (MIT)
#   - tuya/agentic-kit         BLE provisioning device side: tuya_ble_prov.c and its CONTEXT.md (Apache-2.0)
set -eu
OUT="$(cd "$(dirname "$0")/../.." && pwd)/.reference"
mkdir -p "$OUT"
get() { gh api "repos/$1/contents/$2" -q .content | base64 -d > "$OUT/$3"; echo "  $3"; }
get tuya/TuyaOpen src/tuya_service/netmgr/src/ap_netcfg.c TuyaOpen_ap_netcfg.c
get tuya/TuyaOpen-Core iot-core/protocol/tuya_protocol.h TuyaOpenCore_tuya_protocol.h
get tuya/TuyaOpen-Core iot-core/protocol/tuya_protocol.c TuyaOpenCore_tuya_protocol.c
get PlusPlus-ua/ha_tuya_ble custom_components/tuya_ble/tuya_ble/tuya_ble.py ha_tuya_ble_tuya_ble.py
get PlusPlus-ua/ha_tuya_ble custom_components/tuya_ble/tuya_ble/const.py ha_tuya_ble_const.py
get tuya/agentic-kit modules/tuya-ble/src/tuya_ble_prov.c agentic_kit_tuya_ble_prov.c
get tuya/agentic-kit modules/tuya-ble/CONTEXT.md agentic_kit_CONTEXT.md
echo "saved under $OUT"
