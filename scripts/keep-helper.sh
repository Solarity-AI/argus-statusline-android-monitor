#!/usr/bin/env bash
# Keeps StatusLine's helper and its optional Olympus heartbeat running from a computer that stays
# connected to 1 or more phones. Every 60 seconds it checks each phone that adb sees:
#   1. start-helper.sh, which does nothing while the helper is connected. So the helper comes back by
#      itself after a reboot, an app update or a dropped wireless-debugging link.
#   2. when the heartbeat is on and the last report is older than 5 minutes (Android ended the app, or
#      monitoring is off), it asks the app to send 1 report. A phone whose heartbeat is off is left
#      alone, and monitoring that you stopped is never started again.
#
#   scripts/keep-helper.sh          run until stopped (for a login item or a terminal)
#   scripts/keep-helper.sh --once   1 check, for a scheduler that runs it every minute
#
# It never starts an adb server: when none is listening on ANDROID_ADB_SERVER_PORT (default 5037)
# it waits, so an adb server you manage yourself is left alone.
#
# Alarms go to keep-helper.log in STATUSLINE_KEEP_DIR (default ~/.local/state/statusline), 1 line per
# change: no adb server, no phone, or a phone without an accepted report for 30 minutes. The file
# `alarm` there holds the alarms of now and is missing when all is well. A phone counts from its 1st
# accepted report on; delete its ok-<serial> file there when you retire it. The log also gets 1 line
# each time the keeper asks a phone for a report, with the answer; it keeps its newest lines only.
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd -P)"
port="${ANDROID_ADB_SERVER_PORT:-5037}"
state="${STATUSLINE_KEEP_DIR:-$HOME/.local/state/statusline}"
uri=content://ai.solarity.statusline.helper
due_s=300
silent_s=1800

# A phone that stops answering must not hold up the others. macOS has no `timeout`, but it has perl.
bounded() {
    local seconds="$1"; shift
    if command -v perl >/dev/null 2>&1; then perl -e 'alarm shift; exec @ARGV or exit 127' "$seconds" "$@"; else "$@"; fi
}

field() { sed -n "s/.*[{ ]$1=\([^,}]*\).*/\1/p" <<< "$2" | head -n 1; }

# 1 line in the log. The log keeps its newest 2,000 to 4,000 lines.
note() {
    local log="$state/keep-helper.log"
    echo "$(date '+%Y-%m-%d %H:%M:%S') $1" >> "$log"
    if (( $(wc -l < "$log") > 4000 )); then tail -n 2000 "$log" > "$log.new" && mv "$log.new" "$log"; fi
}

# Uses the phone's own clock, because last_at is written with it.
heartbeat() {
    local answer id now on at status age
    answer="$(bounded 20 adb shell "getprop ro.serialno; date +%s; content call --uri $uri --method olympus" 2>/dev/null </dev/null | tr -d '\r')"
    on="$(field on "$answer")"
    [[ -n "$on" ]] || return 0
    id="$(sed -n 1p <<< "$answer" | tr -c 'A-Za-z0-9\n' '_')"
    now="$(sed -n 2p <<< "$answer")"
    [[ -n "$id" && "$now" =~ ^[0-9]+$ ]] || return 0
    if [[ "$on" != true ]]; then rm -f "$state/ok-$id"; return 0; fi
    at="$(field last_at "$answer")"; [[ "$at" =~ ^[0-9]+$ ]] || at=0
    status="$(field last_status "$answer")"
    age=$(( now - at / 1000 ))
    # A negative age means the phone's clock was set back. Send then too.
    if (( age > due_s || age < 0 )); then
        local before="$age s old"; (( at > 0 )) || before=none
        answer="$(bounded 45 adb shell "content call --uri $uri --method olympus_send" 2>/dev/null </dev/null | tr -d '\r')"
        status="$(field last_status "$answer")"
        at="$(field last_at "$answer")"; [[ "$at" =~ ^[0-9]+$ ]] || at=0
        note "phone $id: asked for 1 report, the last one was $before, answer ${status:-none}"
    fi
    if [[ "$status" =~ ^2[0-9][0-9]$ ]] && (( at > 0 )); then echo "$(( at / 1000 ))" > "$state/ok-$id"
    elif [[ ! -e "$state/ok-$id" ]]; then echo "$now" > "$state/ok-$id"
    fi
}

silent() {
    local file ok now
    now="$(date +%s)"
    for file in "$state"/ok-*; do
        [[ -e "$file" ]] || continue
        ok="$(cat "$file")"
        [[ "$ok" =~ ^[0-9]+$ ]] && (( now - ok <= silent_s )) && continue
        echo "phone ${file##*/ok-}: no accepted report for over 30 minutes"
    done
}

report() {
    local before=""
    [[ -e "$state/alarm" ]] && before="$(cat "$state/alarm")"
    [[ "$1" == "$before" ]] && return 0
    if [[ -n "$1" ]]; then echo "$1" > "$state/alarm"; else rm -f "$state/alarm"; fi
    while IFS= read -r line; do
        note "${line:+ALARM · }${line:-ok again}"
    done <<< "$1"
}

check() {
    mkdir -p "$state"
    if command -v lsof >/dev/null 2>&1; then
        # A here-string, not a pipe: with pipefail, grep -q stopping early can fail the pipe on a match.
        grep -q '^adb' <<< "$(lsof -nP -iTCP:"$port" -sTCP:LISTEN 2>/dev/null)" || { report "no adb server listens on port $port"; return 0; }
    fi
    # `adb get-state` fails with "more than one device" once a 2nd phone is linked, so the helper
    # never came back. Check each linked phone by serial unless ANDROID_SERIAL picks one.
    local serial seen=""
    for serial in ${ANDROID_SERIAL:-$(bounded 20 adb devices 2>/dev/null </dev/null | awk 'NR > 1 && $2 == "device" { print $1 }')}; do
        [[ "$(ANDROID_SERIAL="$serial" bounded 20 adb get-state 2>/dev/null </dev/null)" == device ]] || continue
        seen=1
        ANDROID_SERIAL="$serial" bounded 60 "$here/start-helper.sh" >/dev/null 2>&1 </dev/null || true
        ANDROID_SERIAL="$serial" heartbeat
    done
    local alarms; alarms="$(silent)"
    [[ -n "$seen" ]] || alarms="no phone is linked${alarms:+$'\n'$alarms}"
    report "$alarms"
}

if [[ "${1:-}" == --once ]]; then check; exit 0; fi
while true; do
    check
    sleep 60
done
