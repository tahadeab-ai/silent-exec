#!/usr/bin/env bash
set -euo pipefail
# Run only inside a disposable GitHub Actions emulator after the existing
# offline proof. Never target a user device, local desktop, or stable APK.
[[ "${GITHUB_ACTIONS:-}" == true && "${LOCAL_PICKER_DISPOSABLE_EMULATOR:-}" == true ]]
: "${RUNNER_TEMP:?}"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
adb_bin="$sdk/platform-tools/adb"
serial="${LOCAL_PICKER_EMULATOR_SERIAL:-emulator-5554}"
[[ "$serial" =~ ^emulator-[0-9]+$ ]]
adb() { "$adb_bin" -s "$serial" "$@"; }
read_setting() { adb shell settings get "$1" "$2" | tr -d '\r'; }
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
[[ "$(read_setting global airplane_mode_on)" == 1 ]]
[[ "$(read_setting global mobile_data)" == 0 ]]
wifi_setting="$(read_setting global wifi_on)"
[[ "$wifi_setting" == 0 || "$wifi_setting" == 3 ]]
adb shell cmd wifi status | tr -d '\r' | grep -Eix 'Wi-?fi is disabled'
default_network="$(adb shell dumpsys connectivity | tr -d '\r')"
[[ "$(grep -Ec '^[[:space:]]*Active default network:[[:space:]]*(none|null)[[:space:]]*$' <<< "$default_network")" == 1 ]]
[[ "$(grep -Ec '^[[:space:]]*Active default network:' <<< "$default_network")" == 1 ]]
old_services="$(read_setting secure enabled_accessibility_services)"
old_enabled="$(read_setting secure accessibility_enabled)"
[[ "$old_services" == null || -z "$old_services" ]]
[[ "$old_enabled" == null || "$old_enabled" == 0 ]]
pkg=com.silentexec.android.debug
instrumentation="$pkg.test/androidx.test.runner.AndroidJUnitRunner"
adb shell pm list instrumentation | grep -F "$instrumentation (target=$pkg)"
for pkg_fixture in com.silentexec.fixture.picker.alpha com.silentexec.fixture.picker.beta; do
    if adb shell pm path "$pkg_fixture" | grep -q '^package:'; then
        echo 'Existing fixture package: do not overwrite' >&2
        exit 1
    fi
done
fixture="$(mktemp -d "$RUNNER_TEMP/local-picker-apks.XXXXXX")"
rmdir "$fixture" # builder requires a new output directory
bash "$(dirname "$0")/build_local_picker_fixture_apks.sh" "$fixture"
installed_alpha=false
installed_beta=false
instrument_started=false
restore_setting() {
    [[ "$1" == secure && ( "$2" == enabled_accessibility_services || "$2" == accessibility_enabled ) ]] || return 1
    if [[ "$3" == null ]]; then
        adb shell settings delete "$1" "$2" >/dev/null
    elif [[ -z "$3" ]]; then
        # adb joins arguments into a remote shell command; preserve the empty value.
        adb shell "settings put $1 $2 ''" >/dev/null
    else
        adb shell settings put "$1" "$2" "$3" >/dev/null
    fi
}
cleanup() {
    local status=$?
    # A host timeout/failure can leave the instrumentation target alive. Stop
    # only the exact disposable debug target before restoring its settings.
    if [[ "$status" -ne 0 && "$instrument_started" == true ]]; then
        adb shell am force-stop "$pkg" >/dev/null || status=1
    fi
    [[ "$installed_alpha" != true ]] || adb uninstall com.silentexec.fixture.picker.alpha >/dev/null || status=1
    [[ "$installed_beta" != true ]] || adb uninstall com.silentexec.fixture.picker.beta >/dev/null || status=1
    restore_setting secure enabled_accessibility_services "$old_services" || status=1
    restore_setting secure accessibility_enabled "$old_enabled" || status=1
    [[ "$(read_setting secure enabled_accessibility_services)" == "$old_services" ]] || status=1
    [[ "$(read_setting secure accessibility_enabled)" == "$old_enabled" ]] || status=1
    trap - EXIT
    exit "$status"
}
trap cleanup EXIT
adb install --no-streaming "$fixture/alpha.apk"
installed_alpha=true
adb install --no-streaming "$fixture/beta.apk"
installed_beta=true
# This is a fresh, isolated debug-app fixture as in existing CI phases.
adb shell pm clear "$pkg" | tr -d '\r' | grep -Fx Success
# Do not enable the target service before am instrument force-stops/starts
# the target process. The fixture enables exactly its own component after
# startup using non-suppressing UiAutomation and verifies the live binding.
[[ "$(read_setting secure enabled_accessibility_services)" == "$old_services" ]]
[[ "$(read_setting secure accessibility_enabled)" == "$old_enabled" ]]
live="${LOCAL_PICKER_LIVE_EXPIRY:-false}"
timeout_seconds=100
[[ "$live" == false || "$live" == true ]]
[[ "$live" == false ]] || timeout_seconds=220
report="$RUNNER_TEMP/silentexec-local-picker.txt"
instrument_started=true
timeout "$timeout_seconds" "$adb_bin" -s "$serial" shell am instrument -w -r \
    -e localLauncherFixture true -e livePickerExpiry "$live" \
    -e class com.silentexec.android.LocalLauncherPickerUiFixtureTest "$instrumentation" \
    | tr -d '\r' | tee "$report"
grep -Fx 'OK (1 test)' "$report"
grep -Fx 'INSTRUMENTATION_CODE: -1' "$report"
! grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|Short Msg:' "$report"
for phase in in_process_service_settings_verified actual_service_connection_verified choice_draft_only_verified fresh_send_confirmation_required; do
    [[ "$(grep -Fxc "INSTRUMENTATION_STATUS: local_picker_phase=$phase" "$report")" == 1 ]]
done
if [[ "$live" == true ]]; then
    [[ "$(grep -Fxc 'INSTRUMENTATION_STATUS: local_picker_phase=actual_expiry_preserved_draft' "$report")" == 1 ]]
fi
