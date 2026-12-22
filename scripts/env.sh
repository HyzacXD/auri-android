#!/usr/bin/env bash
# Environment setup for Auri Android builds.
# Usage: source scripts/env.sh

_AURI_TOOLCHAIN="${HOME}/.local/android-toolchain"

export JAVA_HOME="${_AURI_TOOLCHAIN}/jdk17"
export ANDROID_HOME="${_AURI_TOOLCHAIN}/sdk"
export ANDROID_SDK_ROOT="${ANDROID_HOME}"
export GRADLE_HOME="${_AURI_TOOLCHAIN}/gradle-8.7"

export PATH="${JAVA_HOME}/bin:${GRADLE_HOME}/bin:${ANDROID_HOME}/platform-tools:${ANDROID_HOME}/cmdline-tools/latest/bin:${PATH}"

unset _AURI_TOOLCHAIN

# One build at a time across all worktrees, so parallel lanes cannot exhaust memory. Always call `gradle`, not ./gradlew.
gradle() {
    mkdir -p "${HOME}/.cache/auri"
    # In a box of its own where systemd offers one: a build out of memory then ends alone, not the terminal with it
    local box=()
    systemd-run --user --scope -q true 2>/dev/null && box=(systemd-run --user --scope -q -p "MemoryMax=${AURI_BUILD_MB:-6000}M")
    flock "${HOME}/.cache/auri/gradle.lock" "${box[@]}" "${GRADLE_HOME}/bin/gradle" "$@"
}
export -f gradle

# Installs this worktree's APKs on the shared emulator and runs tests, one lane at a time. Never targets a phone.
# Usage: emu_test com.auri.camera.engine.FooTest[,com.auri.camera.engine.BarTest]   (no argument = all tests)
emu_test() (
    set -o pipefail
    root="$(git rev-parse --show-toplevel)" || exit 1
    apk="${root}/app/build/outputs/apk"
    filter=(); [ -n "${1:-}" ] && filter=(-e class "$1")
    mkdir -p "${HOME}/.cache/auri"
    exec 9>"${HOME}/.cache/auri/emulator.lock"; flock 9
    e() { adb -s emulator-5554 "$@" 9>&-; }
    e get-state >/dev/null || { echo "emulator-5554 is not running"; exit 1; }
    e install -r -t "${apk}/debug/app-debug.apk" >/dev/null || exit 1
    e install -r -t "${apk}/androidTest/debug/app-debug-androidTest.apk" >/dev/null || exit 1
    out="$(timeout 600 adb -s emulator-5554 shell am instrument -w "${filter[@]}" \
        com.auri.camera.test/androidx.test.runner.AndroidJUnitRunner 9>&-)"
    echo "${out}"
    grep -q '^OK (' <<<"${out}"
)
export -f emu_test
