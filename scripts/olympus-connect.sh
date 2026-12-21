#!/usr/bin/env bash
# Connects StatusLine to an Olympus command center as 1 more machine on its Machines page.
# Optional and off by default. Run it once from a computer with adb; the phone then sends 1 heartbeat
# every 5 minutes while monitoring is on (CPU, memory, storage, battery, uptime, Android version).
#
#   scripts/olympus-connect.sh <olympus-url> <collector-id> [name]   connect and send 1 heartbeat now
#   scripts/olympus-connect.sh --off                                  stop sending and delete the token
#
# The collector token is read from the terminal without echo (or from stdin when piped) and goes to the
# phone on a pipe: it never appears in a command line, a log or this computer's shell history. The app
# keeps it encrypted with an Android Keystore key.
set -euo pipefail
uri=content://ai.solarity.statusline.helper
if [[ -z "${ANDROID_SERIAL:-}" ]] && (( $(adb devices 2>/dev/null | awk 'NR > 1 && $2 == "device"' | wc -l) > 1 )); then
    echo "More than 1 phone is connected: set ANDROID_SERIAL to 1 serial from 'adb devices'." >&2; exit 10
fi
[[ "$(adb get-state 2>/dev/null)" == device ]] || { echo "No phone is connected through adb." >&2; exit 9; }

if [[ "${1:-}" == --off ]]; then
    adb shell "content call --uri $uri --method olympus_forget" | tr -d '\r'
    exit 0
fi
[[ $# -ge 2 ]] || { sed -n '5,6p' "$0" >&2; exit 2; }
url="$1" collector="$2" name="${3:-Android phone}"
[[ "$url" =~ ^https://[A-Za-z0-9.-]+(:[0-9]+)?/?$ ]] || { echo "Use the https address of Olympus." >&2; exit 2; }
[[ "$collector" =~ ^[A-Za-z0-9_-]{1,80}$ ]] || { echo "The collector id has letters, digits, - and _ only." >&2; exit 2; }
[[ "$name" =~ ^[A-Za-z0-9\ ._-]{1,60}$ ]] || { echo "Use letters, digits, spaces, . _ and - in the name." >&2; exit 2; }

if [[ -t 0 ]]; then read -r -s -p "Collector token: " token; echo; else read -r token; fi
[[ -n "$token" ]] || { echo "No token given." >&2; exit 2; }
printf '%s' "$token" | adb shell "content write --uri $uri/olympus-token"
unset token
sleep 1
adb shell "content call --uri $uri --method olympus --extra 'url:s:${url//:/\\:}' --extra collector:s:$collector --extra 'name:s:$name' --extra on:b:true" | tr -d '\r'
reply="$(adb shell "content call --uri $uri --method olympus_send" | tr -d '\r')"
echo "$reply"
if [[ "$reply" == *status=200* ]]; then
    echo "Olympus accepted the heartbeat."
else
    echo "Olympus did not accept it; check the address, id and token." >&2; exit 3
fi
