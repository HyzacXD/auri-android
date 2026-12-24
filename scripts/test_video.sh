#!/usr/bin/env bash
# The video tests: rules and mathematics on the computer, then GPU, files, camera and screen on one emulator.
# Usage: scripts/test_video.sh [unit|gpu|person|camera|screen ...]     without an argument: everything. Pictures end up in AURI_LOGS.
# AURI_PERSON: a square photo of a person for the portrait tests, which are skipped without it. scikit-image's "astronaut" (NASA, public domain) fits.
set -u
cd "$(dirname "$0")/.." && source scripts/env.sh
parts="${*:-unit gpu person camera screen}"; logs="${AURI_LOGS:-app/build/test-video}"; mkdir -p "$logs"
failed=0
e() { adb -s emulator-5554 "$@" </dev/null; }

e emu kill >/dev/null 2>&1
goals=(:app:assembleDebug :app:assembleDebugAndroidTest)
[[ $parts == *unit* ]] && goals=(:app:testDebugUnitTest --tests '*.video.*' --tests '*ScreenRulesTest' --tests '*AppModelsTest' "${goals[@]}")
gradle --offline -q "${goals[@]}" > "$logs/build.txt" 2>&1 || { grep -vE '^w:|^$' "$logs/build.txt" | head -40; exit 1; }
gradle --stop >/dev/null
echo "built$([[ $parts == *unit* ]] && echo ', unit tests passed')"
[[ $parts == *gpu* || $parts == *person* || $parts == *camera* || $parts == *screen* ]] || exit 0

nohup "$ANDROID_HOME/emulator/emulator" -avd "${AURI_AVD:-auri34}" -port 5554 -memory 2048 -gpu swangle_indirect -feature GLESDynamicVersion \
    -no-window -no-audio -no-boot-anim -no-snapshot > "$logs/emulator.txt" 2>&1 </dev/null &
trap 'e emu kill >/dev/null 2>&1' EXIT
for _ in $(seq 90); do [ "$(e shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && break; sleep 1; done
e shell "wm size 720x1560; wm density 280" >/dev/null; sleep 4

run() {
    local start=$SECONDS
    e logcat -c
    if emu_test "$2" > "$logs/$1.txt" 2>&1; then echo "$1: $(grep '^OK' "$logs/$1.txt"), $((SECONDS - start)) s"
    else failed=1; echo "$1 FAILED"; grep -E "^[0-9]+\) |Error|Exception|at com.auri" "$logs/$1.txt" | cut -c1-420 | head -40; fi
    e logcat -d -s AuriVideo AuriVideoTest AuriCamera AndroidRuntime > "$logs/$1.log"
}
P=com.auri.camera
[[ $parts == *gpu* ]] && run gpu "$P.video.VideoGpuInstrumentedTest,$P.camera.LiveFramesInstrumentedTest,$P.camera.CameraEngineInstrumentedTest#longExposure"
[[ $parts == *person* && -f ${AURI_PERSON:-} ]] && e push "$AURI_PERSON" /data/local/tmp/auri_person.png >/dev/null && e shell chmod 644 /data/local/tmp/auri_person.png \
    && run person $P.video.VideoPersonInstrumentedTest
[[ $parts == *camera* ]] && run camera $P.video.VideoRecordingInstrumentedTest
[[ $parts == *screen* ]] && run screen "$P.ui.CameraScreenInstrumentedTest#aVideoIsSetUpAndRecordedByHand"
for n in $(e shell run-as $P ls files/shots 2>/dev/null | tr -d '\r' | grep -E '^(video|person|failed)'); do e exec-out run-as $P cat "files/shots/$n" > "$logs/$n"; done
exit $failed
