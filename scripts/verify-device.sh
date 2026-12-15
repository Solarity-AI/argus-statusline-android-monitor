#!/usr/bin/env bash
# Read-only check of a device that adb can reach. Keep its output local: it describes your device.
# Choose the device with ANDROID_SERIAL. adb itself honors ANDROID_ADB_SERVER_PORT if you run
# its server on a non-default port.
set -euo pipefail
: "${ANDROID_SERIAL:?Set ANDROID_SERIAL to the device to check (see adb devices)}"
device() { adb -s "$ANDROID_SERIAL" "$@"; }
[[ "$(device get-state 2>/dev/null)" == device ]] || { echo "Device unavailable" >&2; exit 1; }
device shell 'echo "Android $(getprop ro.build.version.release) · API $(getprop ro.build.version.sdk)"; wm size; wm density'
device shell 'dumpsys window displays | grep -E "mDisplayCutout=|type=statusBars|mDisplayFrames=" | head -8'
device shell 'dumpsys package ai.solarity.statusline | grep -E "versionName=|versionCode=|POST_NOTIFICATIONS: granted=" | head -4; cmd appops get ai.solarity.statusline SYSTEM_ALERT_WINDOW'
device shell 'dumpsys activity services ai.solarity.statusline | grep -E "isForeground=|startRequested=" | head -3'
device shell 'for i in 1 2 3; do head -1 /proc/stat; grep -E "^Mem(Total|Available):" /proc/meminfo; sleep 1; done'
if [[ "${PROBE_GPU:-0}" == 1 ]]; then
    # Stop the monitor and any other GPU reader before selecting this option.
    device shell 'head -c 96 /sys/class/kgsl/kgsl-3d0/gpu_busy_percentage; echo; sleep 1; head -c 96 /sys/class/kgsl/kgsl-3d0/gpubusy; echo'
fi
if [[ "${DEBUG_REPORT:-0}" == 1 ]]; then
    device shell am broadcast -n ai.solarity.statusline.debug/ai.solarity.statusline.TestReport
fi
echo "Shell output cannot prove app access. Compare against the app report after disconnecting."
