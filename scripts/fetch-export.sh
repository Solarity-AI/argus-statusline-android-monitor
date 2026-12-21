#!/usr/bin/env bash
# Fetches StatusLine's history (30 days of samples plus every alert) from a phone that adb can reach.
# The app writes a fresh export into its private cache; only the adb shell may read those 3 files.
#
#   scripts/fetch-export.sh [folder]    writes statusline-export.json, samples.csv and alerts.csv
#
# The 1-command form for the JSON alone:
#   adb shell content call --uri content://ai.solarity.statusline.helper --method export && \
#     adb exec-out content read --uri content://ai.solarity.statusline.helper/statusline-export.json > statusline-export.json
#
# Choose the phone with ANDROID_SERIAL when more than 1 device is connected. adb honours
# ANDROID_ADB_SERVER_PORT if you run adb on a non-default port.
set -euo pipefail
uri=content://ai.solarity.statusline.helper
out="${1:-statusline-export-$(date +%Y-%m-%d-%H-%M)}"

if [[ -z "${ANDROID_SERIAL:-}" ]] && (( $(adb devices 2>/dev/null | awk 'NR > 1 && $2 == "device"' | wc -l) > 1 )); then
    echo "More than 1 phone is connected: set ANDROID_SERIAL to 1 serial from 'adb devices'." >&2; exit 10
fi
[[ "$(adb get-state 2>/dev/null)" == device ]] || { echo "No phone is connected through adb." >&2; exit 9; }
reply="$(adb shell "content call --uri $uri --method export" | tr -d '\r')"
[[ "$reply" == *files=* ]] || { echo "StatusLine did not export: $reply" >&2; exit 3; }
mkdir -p "$out"
for name in statusline-export.json samples.csv alerts.csv; do
    adb exec-out "content read --uri $uri/$name" > "$out/$name"
done
wc -c "$out"/* | sed '$d'
echo "Saved to $out"
