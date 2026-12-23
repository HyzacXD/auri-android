#!/usr/bin/env bash
# Every instrumented test, in small groups on fresh emulators: one long run wears the emulator out and hides hung tests.
# Usage: scripts/test_all.sh [part of class names, a|b for several]     build first, see push.md
# Settings: AURI_AVD (auri34), AURI_EMULATOR_MB (limit for the emulator, 7000), AURI_LOGS (folder for the logs)
set -u
cd "$(dirname "$0")/.." && source scripts/env.sh
avd="${AURI_AVD:-auri34}"; limit="${AURI_EMULATOR_MB:-7000}"; logs="${AURI_LOGS:-app/build/test-all}"; port=5554
mkdir -p "$logs"; rm -f "$logs"/group*.txt

python3 scripts/test_groups.py "${1:-}" > "$logs/groups.txt" || exit 1
groups=$(wc -l < "$logs/groups.txt"); expected=$(grep -o '#' "$logs/groups.txt" | wc -l)
echo "$expected tests in $groups groups, logs in $logs"

e() { adb -s emulator-$port "$@" </dev/null; }
stop() { e emu kill >/dev/null 2>&1; for _ in $(seq 20); do e get-state >/dev/null 2>&1 || return 0; sleep 1; done; }
trap stop EXIT
boot() {
    stop; sleep 3
    local free; free=$(awk '/MemAvailable/ {print int($2 / 1024)}' /proc/meminfo)
    [ "$free" -ge $((limit - 1000)) ] || { echo "only $free MB of memory free, the emulator may need $limit"; exit 1; }
    # In a box of its own where systemd offers one: out of memory then ends the emulator and nothing else
    local box=(); systemd-run --user --scope -q true 2>/dev/null && box=(systemd-run --user --scope -q -p "MemoryMax=${limit}M")
    # shellcheck disable=SC2086
    nohup "${box[@]}" "$ANDROID_HOME/emulator/emulator" -avd "$avd" -port $port -memory 2048 -gpu swangle_indirect \
        -feature GLESDynamicVersion -no-window -no-audio -no-boot-anim -no-snapshot > "$logs/emulator.log" 2>&1 </dev/null 3<&- &
    for _ in $(seq 90); do [ "$(e shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && break; sleep 1.5; done
    e shell "wm size 720x1560; wm density 280"; sleep 8
    # A release build left on the emulator has another key and would refuse the test build
    e uninstall com.auri.camera >/dev/null 2>&1; e uninstall com.auri.camera.test >/dev/null 2>&1
}

passed=0; failed=0; n=0; used=999
while read -r group <&3; do
    n=$((n + 1)); log="$logs/group$n.txt"; start=$SECONDS; note=
    if [ $used -gt 420 ]; then boot; used=0; fi
    if ! emu_test "$group" > "$log" 2>&1 </dev/null; then
        mv "$log" "$logs/group$n.first.txt"; note=" (second try)"; boot; used=0
        emu_test "$group" > "$log" 2>&1 </dev/null
    fi
    want=$(grep -o '#' <<< "$group" | wc -l); ok=$(sed -nE 's/^OK \(([0-9]+) tests?\).*/\1/p' "$log")
    if [ "${ok:-0}" = "$want" ]; then passed=$((passed + want)); result=ok; else failed=$((failed + 1)); result=FAILED; fi
    used=$((used + SECONDS - start)); echo "$n/$groups ${group%%#*} $result, $want tests, $((SECONDS - start)) s$note"
done 3< "$logs/groups.txt"

# Counted, not assumed: a run that ends early must not look like a good one
echo "passed: $passed of $expected, groups run: $n of $groups"
[ "$passed" = "$expected" ] && [ "$failed" = 0 ]
