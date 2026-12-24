#!/usr/bin/env bash
# Smoke test of a release APK on the emulator: starts, skips intro and tour, takes a photo, HQ and Night, opens the Lab.
# Usage: scripts/smoke.sh <apk> [folder for the screenshots]. Removes the app from the emulator first and afterwards.
set -u
source "$(dirname "$0")/env.sh"
apk="$1"; out="${2:-$(mktemp -d)}"; app="${AURI_APP:-com.auri.camera}"   # AURI_APP=com.auri.preview for Auri Preview
exec 9>"${HOME}/.cache/auri/emulator.lock"; flock 9
a() { adb -s emulator-5554 "$@" 9>&-; }
a get-state >/dev/null || { echo "emulator-5554 is not running"; exit 1; }
a uninstall ${app}.test >/dev/null 2>&1; a uninstall $app >/dev/null 2>&1
a install "$apk" >/dev/null || exit 1
a shell pm grant $app android.permission.CAMERA; a logcat -c
read -r w h < <(a shell wm size | tail -1 | grep -oE '[0-9]+x[0-9]+' | tr x ' ')
tap() { a shell input tap $((w * $1 / 1000)) $((h * $2 / 1000)); }   # in thousandths of the screen
shot() { a exec-out screencap -p > "${out}/$1.png"; }
# Waits until that many photos are saved: the first Night photo takes minutes, as the app also tries out the GPU
saved() { a shell content query --uri content://media/external/images/media --projection owner_package_name | grep -c $app; }
wait_for() { for _ in $(seq 420); do [ "$(saved)" -ge "$1" ] && break; sleep 1; done; }
mode() { a shell am start -a "com.auri.camera.action.$1" -n $app/com.auri.camera.MainActivity >/dev/null; sleep 3; tap 500 859; sleep "$2"; shot "$1"; }
a shell am start -W -n $app/com.auri.camera.MainActivity | grep -E 'Status|TotalTime'
sleep 5; shot intro; tap 900 84; sleep 7; shot tour; tap 870 617; sleep 2; shot camera
tap 500 859; wait_for 1; mode HQ 2; wait_for 2; mode NIGHT 2; wait_for 3
tap 200 859; sleep 6; shot lab
photos=$(saved)
crashes=$(a logcat -d -b crash | grep -c $app)
errors=$(a logcat -d | grep -cE 'NoSuchMethod|ClassNotFound|NoClassDef|UnsatisfiedLink')
running=$(a shell pidof $app)
echo "photos: $photos, crashes: $crashes, missing classes: $errors, running: ${running:-no}, screenshots: $out"
a uninstall $app >/dev/null
[ "$photos" -ge 3 ] && [ "$crashes" = 0 ] && [ -n "$running" ]
