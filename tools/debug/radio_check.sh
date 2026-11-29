#!/usr/bin/env bash
# One-shot check of everything the radio side of pairing depends on, from the laptop and (if connected) the phone.
# Read-only. It answers: is the module in AP mode, is it advertising over Bluetooth, which Wi-Fi band is the laptop on,
# and what does the phone itself see?
#
#   tools/debug/radio_check.sh [phone-app-package]          e.g.  tools/debug/radio_check.sh com.smartlife.relay.real
set -u
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
PKG="${1:-}"

echo "== laptop: Tuya setup hotspot (slow-blinking module in AP mode shows an open SmartLife-XXXX network)"
nmcli -t -f SSID,FREQ,SIGNAL dev wifi list --rescan yes 2>/dev/null | grep -iE '^(smartlife|sl-)' | sort -u | sed 's/^/   /' || true
nmcli -t -f SSID dev wifi list 2>/dev/null | grep -qiE '^(smartlife|sl-)' || echo "   none visible"

echo "== laptop: current Wi-Fi band (a device can only join 2.4 GHz; EZ mode also needs the SENDER on 2.4 GHz)"
nmcli -t -f ACTIVE,FREQ,CHAN,SIGNAL dev wifi 2>/dev/null | grep '^yes' | awk -F: '{printf "   connected: %s, channel %s, signal %s\n", $2, $3, $4}'

echo "== laptop: Bluetooth LE advertisers with Tuya's manufacturer id 0x07D0 or service 0xFD50 (addresses shown in full)"
python3 "$ROOT/tools/tuya_ble_probe.py" scan --seconds 8 2>&1 | sed 's/^/   /'

ADB_SERIAL="$(adb devices 2>/dev/null | awk 'NR>1 && $2=="device" && $1 !~ /^emulator/ {print $1; exit}')"
if [ -z "$ADB_SERIAL" ]; then
  echo "== phone: not connected over adb (enable USB debugging and accept the prompt, or use: adb pair / adb connect)"
  exit 0
fi
A="adb -s $ADB_SERIAL"
echo "== phone ($($A shell getprop ro.product.model | tr -d '\r'), Android $($A shell getprop ro.build.version.release | tr -d '\r')): what ITS Wi-Fi scan sees"
$A shell cmd wifi list-scan-results 2>/dev/null | grep -iE 'smartlife|sl-' | awk '{printf "   %s MHz  %s  %s\n", $2, $3, $5}' || true
echo "   location services (3 = on; scanning and joining a hotspot need it on before Android 13): $($A shell settings get secure location_mode | tr -d '\r')"
if [ -n "$PKG" ]; then
  echo "== phone: permissions granted to $PKG"
  $A shell dumpsys package "$PKG" 2>/dev/null | grep -E 'granted=' | grep -E 'FINE_LOCATION|NEARBY_WIFI|BLUETOOTH_(SCAN|CONNECT)|CHANGE_NETWORK' | sed 's/^ */   /; s/, flags=.*//'
fi
