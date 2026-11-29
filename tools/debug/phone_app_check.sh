#!/usr/bin/env bash
# Launches an app on the connected phone and reports whether it stays alive, with the crash text if it does not.
# This is the check that found the "real" flavor crashing on start (a Context used before it existed).
#
#   tools/debug/phone_app_check.sh com.smartlife.relay.real [activity]     (activity defaults to com.smartlife.relay.MainActivity)
set -u
PKG="${1:?usage: phone_app_check.sh <package> [activity]}"
ACT="${2:-com.smartlife.relay.MainActivity}"
S="$(adb devices | awk 'NR>1 && $2=="device" && $1 !~ /^emulator/ {print $1; exit}')"
[ -n "$S" ] || { echo "no phone connected over adb"; exit 1; }
adb -s "$S" logcat -c
adb -s "$S" shell am start -W -n "$PKG/$ACT" 2>&1 | grep -E 'Status|Error' | sed 's/^/launch: /'
sleep 6
if adb -s "$S" shell pidof "$PKG" | tr -d '\r' | grep -q .; then echo "running: YES"; else echo "running: NO"; fi
echo "crash lines from the log (none = clean):"
adb -s "$S" logcat -d 2>/dev/null | grep -E 'FATAL EXCEPTION|Unable to instantiate|AndroidRuntime: Caused|AndroidRuntime: java' | head -8 | sed 's/^/   /'
