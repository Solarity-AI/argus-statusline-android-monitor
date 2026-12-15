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
        lsof -nP -iTCP:"$port" -sTCP:LISTEN 2>/dev/null | grep -q '^adb' || return 0
    fi
    [[ "$(adb get-state 2>/dev/null)" == device ]] || return 0
    "$here/start-helper.sh" >/dev/null 2>&1 || true
}

if [[ "${1:-}" == --once ]]; then check; exit 0; fi
while true; do
    check
    sleep 60
done
