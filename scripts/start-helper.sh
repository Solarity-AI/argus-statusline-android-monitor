#!/usr/bin/env bash
# Starts StatusLine's own shell-level helper on a phone that adb can reach (USB or wireless debugging).
# The helper is this app's code run by app_process as the adb shell user, the way Shizuku starts
# its server. It reads only the CPU and GPU counter files and hands them to StatusLine. Nothing is
# installed. Run it again after a reboot or an app update; it does nothing when the helper already runs.
#
#   scripts/start-helper.sh            start the helper if it is not running
#   scripts/start-helper.sh --check    print what the helper can read, start nothing
#
# Choose the phone with ANDROID_SERIAL when more than 1 device is connected. adb honours
# ANDROID_ADB_SERVER_PORT if you run adb on a non-default port.
set -euo pipefail
package=ai.solarity.statusline
uri="content://$package.helper"
name=statusline_helper

if [[ -z "${ANDROID_SERIAL:-}" ]] && (( $(adb devices 2>/dev/null | awk 'NR > 1 && $2 == "device"' | wc -l) > 1 )); then
    echo "More than 1 phone is connected: set ANDROID_SERIAL to 1 serial from 'adb devices'." >&2; exit 10
fi
[[ "$(adb get-state 2>/dev/null)" == device ]] || { echo "No phone is connected through adb." >&2; exit 9; }
apk="$(adb shell pm path "$package" | tr -d '\r' | sed -n 's/^package://p' | head -n 1)"
[[ -n "$apk" ]] || { echo "StatusLine is not installed on this phone." >&2; exit 8; }
start="CLASSPATH=$apk app_process /system/bin --nice-name=$name $package.Helper"

if [[ "${1:-}" == --check ]]; then
    # Calling the app's provider also starts the app process when Android has stopped it.
    adb shell "content call --uri $uri --method status" | tr -d '\r'
    adb shell "$start --check" | tr -d '\r'
    exit 0
fi

# A here-string, not a pipe: with pipefail, grep -q stopping early can fail the pipe on a match.
connected() { grep -q 'connected=true' <<< "$(adb shell "content call --uri $uri --method status" 2>/dev/null)"; }
if connected; then echo "Helper already connected."; exit 0; fi
# A helper from an older build exits by itself after an update. Stop a stuck one before a fresh start.
adb shell "pidof $name >/dev/null && kill \$(pidof $name)" || true
adb shell "$start </dev/null >/dev/null 2>&1 &" </dev/null
for _ in 1 2 3 4 5 6 7 8 9 10; do
    if connected; then echo "Helper connected."; exit 0; fi
    sleep 1
done
echo "The helper started but StatusLine has not accepted it yet. Open StatusLine once, then run this again." >&2
exit 3
