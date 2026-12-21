#!/usr/bin/env bash
# Keeps StatusLine's helper running from a computer that stays connected to the phone.
# Every 60 seconds it checks the adb link and runs start-helper.sh, which does nothing while the
# helper is connected. So the helper comes back by itself after a reboot, an app update or a
# dropped wireless-debugging link, as soon as adb sees the phone again.
#
#   scripts/keep-helper.sh          run until stopped (for a login item or a terminal)
#   scripts/keep-helper.sh --once   1 check, for a scheduler that runs it every minute
#
# It never starts an adb server: when none is listening on ANDROID_ADB_SERVER_PORT (default 5037)
# it waits, so an adb server you manage yourself is left alone.
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd -P)"
port="${ANDROID_ADB_SERVER_PORT:-5037}"

check() {
    if command -v lsof >/dev/null 2>&1; then
        # A here-string, not a pipe: with pipefail, grep -q stopping early can fail the pipe on a match.
        grep -q '^adb' <<< "$(lsof -nP -iTCP:"$port" -sTCP:LISTEN 2>/dev/null)" || return 0
    fi
    # `adb get-state` fails with "more than one device" once a 2nd phone is linked, so the helper
    # never came back. Check each linked phone by serial unless ANDROID_SERIAL picks one.
    local serial
    for serial in ${ANDROID_SERIAL:-$(adb devices 2>/dev/null | awk 'NR > 1 && $2 == "device" { print $1 }')}; do
        [[ "$(ANDROID_SERIAL="$serial" adb get-state 2>/dev/null)" == device ]] || continue
        ANDROID_SERIAL="$serial" "$here/start-helper.sh" >/dev/null 2>&1 || true
    done
}

if [[ "${1:-}" == --once ]]; then check; exit 0; fi
while true; do
    check
    sleep 60
done
