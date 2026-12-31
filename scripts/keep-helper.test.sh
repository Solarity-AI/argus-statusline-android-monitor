#!/usr/bin/env bash
# Tests keep-helper.sh against a fake adb: no phone and no adb server are needed.
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd -P)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/bin" "$work/phones"
export FAKE="$work" STATUSLINE_KEEP_DIR="$work/state" PATH="$work/bin:$PATH"
unset ANDROID_SERIAL

cat > "$work/bin/lsof" <<'S'
#!/usr/bin/env bash
[[ -e "$FAKE/no-server" ]] || echo "adb 1 me 9u IPv4 0 0t0 TCP 127.0.0.1:5037 (LISTEN)"
S
# phones/<serial> holds: on, seconds since the last report, last status, status of the next send.
cat > "$work/bin/adb" <<'S'
#!/usr/bin/env bash
if [[ "$1" == devices ]]; then echo "List of devices attached"; for f in "$FAKE"/phones/*; do [[ -e "$f" ]] && printf '%s\tdevice\n' "${f##*/}"; done; exit 0; fi
[[ -n "${ANDROID_SERIAL:-}" ]] || { echo "error: more than one device" >&2; exit 1; }
[[ "$1" == get-state ]] && { echo device; exit 0; }
read -r on age status next < "$FAKE/phones/$ANDROID_SERIAL"
now="$(date +%s)"
state() { printf 'Result: Bundle[{token_readable=true, last_at=%s000, on=%s, token_set=true, last_status=%s}]\r\n' "$1" "$on" "$2"; }
case "$*" in
    *"--method status"*) echo "Result: Bundle[{connected=true}]" ;;
    *"pm path"*) echo "package:/app.apk" ;;
    *olympus_send*) echo "$ANDROID_SERIAL" >> "$FAKE/sent"; state "$now" "$next" ;;
    *"--method olympus"*) printf 'S-%s\r\n%s\r\n' "$ANDROID_SERIAL" "$now"; state "$((now - age))" "$status" ;;
esac
S
chmod +x "$work/bin/lsof" "$work/bin/adb"

failed=0
run() { rm -f "$work/sent"; bash "$here/keep-helper.sh" --once; }
sent() { [[ -e "$work/sent" ]] && tr '\n' ' ' < "$work/sent" || true; }
alarm() { cat "$STATUSLINE_KEEP_DIR/alarm" 2>/dev/null || true; }
is() { if [[ "$2" == "$3" ]]; then echo "ok - $1"; else echo "not ok - $1: expected [$3], got [$2]"; failed=1; fi; }

echo "true 400 200 200" > "$work/phones/a"; echo "true 60 200 200" > "$work/phones/b"; echo "false 9000 200 200" > "$work/phones/c"
run
is "with 3 phones only the late one with its heartbeat on sends" "$(sent)" "a "
is "no alarm while reports arrive" "$(alarm)" ""
is "each ask is 1 line in the log, with the phone, the age and the answer" "$(sed -E 's/^[-0-9]+ [:0-9]+ //; s/ 40[0-9] s / 400 s /' "$STATUSLINE_KEEP_DIR/keep-helper.log")" "phone S_a: asked for 1 report, the last one was 400 s old, answer 200"

echo "true 400 200 -1" > "$work/phones/a"
run
is "a failed send is no alarm yet" "$(alarm)" ""
echo $(( $(date +%s) - 1900 )) > "$STATUSLINE_KEEP_DIR/ok-S_a"
run; run
is "30 minutes without an accepted report is an alarm" "$(alarm)" "phone S_a: no accepted report for over 30 minutes"
is "an alarm is written once, not each minute" "$(grep -c ALARM "$STATUSLINE_KEEP_DIR/keep-helper.log")" 1

rm "$work/phones/a"
run
is "a phone that lost its link stays an alarm while others are linked" "$(alarm)" "phone S_a: no accepted report for over 30 minutes"

echo "false 9000 200 200" > "$work/phones/a"
run
is "turning the heartbeat off sends nothing" "$(sent)" ""
is "turning the heartbeat off ends the alarm" "$(alarm)" ""

for _ in {1..4001}; do echo old; done >> "$STATUSLINE_KEEP_DIR/keep-helper.log"
echo "true 400 200 200" > "$work/phones/a"
run
is "the log keeps its newest lines only" "$(wc -l < "$STATUSLINE_KEEP_DIR/keep-helper.log" | tr -d ' ') $(tail -n 1 "$STATUSLINE_KEEP_DIR/keep-helper.log" | grep -c 'asked for 1 report')" "2000 1"

rm "$work"/phones/*
run
is "no phone is an alarm" "$(head -n 1 <<< "$(alarm)")" "no phone is linked"
touch "$work/no-server"
run
is "no adb server is an alarm and starts none" "$(alarm)" "no adb server listens on port 5037"
exit "$failed"
