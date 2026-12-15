#!/usr/bin/env bash
# Disposable emulator only. Runs the instrumentation on 1 explicit transport.
set -euo pipefail
: "${ANDROID_SERIAL:?Choose the disposable emulator}"
[[ "$ANDROID_SERIAL" =~ ^emulator-[0-9]+$ ]] || { echo "Requires a disposable emulator"; exit 1; }
device() { adb -s "$ANDROID_SERIAL" "$@"; }
[[ "$(device shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]] || exit 1
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest
device install -r app/build/outputs/apk/debug/app-debug.apk
device install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
device shell cmd appops set ai.solarity.statusline.debug SYSTEM_ALERT_WINDOW allow
if (( $(device shell getprop ro.build.version.sdk | tr -d '\r') >= 33 )); then
    device shell pm grant ai.solarity.statusline.debug android.permission.POST_NOTIFICATIONS
fi
result="$(device shell am instrument -w ai.solarity.statusline.debug.test/androidx.test.runner.AndroidJUnitRunner)"
printf '%s\n' "$result"
grep -qE 'OK \([1-9][0-9]* tests\)' <<< "$result"
