#!/usr/bin/env bash
# Run only on your disposable Android emulator with Wi-Fi connected, debug APK installed
# and the emulator network approved if required. Reboots it and cycles emulator Wi-Fi.
set -euo pipefail
: "${ANDROID_SERIAL:?Choose a disposable emulator}"
[[ "$ANDROID_SERIAL" =~ ^emulator-[0-9]+$ ]] || { echo "Set ANDROID_SERIAL to a disposable emulator, such as emulator-5554 from 'adb devices'." >&2; exit 1; }
device() { adb -s "$ANDROID_SERIAL" "$@"; }
[[ "$(device shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]] || {
    echo "$ANDROID_SERIAL is not a running emulator. Start one and set ANDROID_SERIAL to its name in 'adb devices'." >&2; exit 1
}
package=ai.solarity.statusline.debug
control() {
    device shell content call --uri "content://$package.helper" --method wireless_debugging --arg "$1"
}
setting() { device shell settings get global adb_wifi_enabled | tr -d '\r'; }
boot_id() { device shell cat /proc/sys/kernel/random/boot_id | tr -d '\r'; }

device shell pm grant "$package" android.permission.WRITE_SECURE_SETTINGS
state="$(control on)"
[[ "$state" == *enabled=true* && "$state" == *permission=true* ]]
sleep 2
device shell settings put global adb_wifi_enabled 0
sleep 2
[[ "$(setting)" == 0 ]]
before="$(boot_id)"
[[ -n "$before" ]]
device reboot

# No app launches, synthetic broadcasts or helper calls until the setting has recovered.
for ((attempt = 0; attempt < 120; attempt++)); do
    sleep 2
    [[ "$(device shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]] || continue
    after="$(boot_id)"
    [[ -n "$after" && "$after" != "$before" ]] || continue
    [[ "$(setting)" == 1 ]] || continue
    evidence="$(device logcat -d -s StatusLineWifi:I '*:S')"
    grep -Eq '(boot|wifi|periodic) check: requested' <<< "$evidence" || continue
    state="$(control status)"
    [[ "$state" == *enabled=true* && "$state" == *permission=true* ]]
    echo "Restart confirmed. The watcher restored Wireless debugging."
    break
done
(( attempt < 120 )) || { echo "Recovery unverified. Check Wi-Fi and network approval."; exit 1; }

# A pending network request is delivered only once. Check the next connection after
# the app was backgrounded and killed while offline. Leave the emulator Wi-Fi enabled.
device shell input keyevent KEYCODE_HOME
sleep 6
device shell settings put global adb_wifi_enabled 0
trap 'device shell svc wifi enable' EXIT
device shell svc wifi disable
sleep 5
[[ "$(setting)" == 0 ]]
device shell am kill "$package"
sleep 3
[[ -z "$(device shell pidof -s "$package" || true)" ]]
device shell svc wifi enable
trap - EXIT
for ((attempt = 0; attempt < 60; attempt++)); do
    sleep 1
    [[ "$(setting)" == 1 ]] || continue
    pid="$(device shell pidof -s "$package" | tr -d '\r')"
    [[ "$pid" =~ ^[0-9]+$ ]]
    evidence="$(device logcat -d --pid="$pid" -s StatusLineWifi:I '*:S')"
    grep -Fq 'wifi check: requested' <<< "$evidence"
    echo "Wi-Fi recovery confirmed after app process death."
    exit 0
done
echo "No Wi-Fi recovery after process death."
exit 1
