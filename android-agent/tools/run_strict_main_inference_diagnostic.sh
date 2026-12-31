#!/usr/bin/env bash
set -euo pipefail
# Explicit, isolated GitHub Actions API31 emulator only. Caller built debug
# app and androidTest using the same disposable signer pin and opt-in flag.
[[ "${GITHUB_ACTIONS:-}" == true && "${STRICT_CLICK_DISPOSABLE_EMULATOR:-}" == true ]]
: "${RUNNER_TEMP:?}"
fixture="${1:?Disposable fixture output directory}"
model="${2:?Previously staged exact approved GGUF fixture}"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
adb_bin="$sdk/platform-tools/adb"
build_tools="$(find "$sdk/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
serial="${STRICT_CLICK_EMULATOR_SERIAL:-emulator-5554}"
[[ "$serial" =~ ^emulator-[0-9]+$ ]]
adb() { "$adb_bin" -s "$serial" "$@"; }
read_setting() { adb shell settings get "$1" "$2" | tr -d '\r'; }
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
[[ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" == 31 ]]
[[ "$(adb shell getprop ro.product.cpu.abi | tr -d '\r')" == x86_64 ]]
[[ "$(read_setting global airplane_mode_on)" == 1 ]]
[[ "$(read_setting global mobile_data)" == 0 ]]
wifi="$(read_setting global wifi_on)"
[[ "$wifi" == 0 || "$wifi" == 3 ]]
adb shell cmd wifi status | tr -d '\r' | grep -Eix 'Wi-?fi is disabled'
default_network="$(adb shell dumpsys connectivity | tr -d '\r')"
[[ "$(grep -Ec '^[[:space:]]*Active default network:[[:space:]]*(none|null)[[:space:]]*$' <<< "$default_network")" == 1 ]]
[[ "$(grep -Ec '^[[:space:]]*Active default network:' <<< "$default_network")" == 1 ]]
old_services="$(read_setting secure enabled_accessibility_services)"
old_enabled="$(read_setting secure accessibility_enabled)"
[[ "$old_services" == null || -z "$old_services" ]]
[[ "$old_enabled" == null || "$old_enabled" == 0 ]]

expected=aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223
[[ -f "$model" && ! -L "$model" && "$(stat -c%s "$model")" == 1280835840 ]]
printf '%s  %s\n' "$expected" "$model" | sha256sum -c -
signer="$(cat "$fixture/signer.sha256")"
[[ "$signer" =~ ^[a-f0-9]{64}$ ]]
for suffix in alpha beta; do
    apk="$fixture/$suffix.apk"
    [[ -f "$apk" && ! -L "$apk" ]]
    target="com.silentexec.fixture.strictclick.$suffix"
    python3 "$(dirname "$0")/verify_strict_click_fixture_apk.py" "$build_tools" "$apk" "$signer" "$target"
    if adb shell pm path "$target" | grep -q '^package:'; then
        echo 'Existing fixture package: never overwrite' >&2; exit 1
    fi
done
pkg=com.silentexec.android.debug
instrumentation="$pkg.test/androidx.test.runner.AndroidJUnitRunner"
adb shell pm list instrumentation | grep -F "$instrumentation (target=$pkg)"
# Prove ownership of the exact freshly installed debug APK before any
# disposable profile clear. Never address the production application.
: "${SMOKE_APK:?Missing exact approved debug APK}"
[[ -f "$SMOKE_APK" && ! -L "$SMOKE_APK" ]]
"$build_tools/apksigner" verify "$SMOKE_APK"
badging="$("$build_tools/aapt2" dump badging "$SMOKE_APK")"
grep -q "^package: name='$pkg' " <<< "$badging"
installed_path="$(adb shell pm path "$pkg" | tr -d '\r')"
[[ "$installed_path" =~ ^package:/data/app/[^[:space:]]+/base\.apk$ ]]
host_apk_sha="$(sha256sum "$SMOKE_APK" | cut -d ' ' -f 1)"
guest_apk_sha="$(adb shell sha256sum "${installed_path#package:}" | tr -d '\r' | cut -d ' ' -f 1)"
[[ "$host_apk_sha" =~ ^[0-9a-f]{64}$ && "$guest_apk_sha" == "$host_apk_sha" ]]
owned_debug=true

guest_kib="$(adb shell df -k /data | tr -d '\r' | awk 'END {print $4}')"
[[ "$guest_kib" =~ ^[0-9]+$ && "$guest_kib" -ge 3670016 ]]
installed_alpha=false
installed_beta=false
started=false
staged=false
restore_setting() {
    [[ "$1" == secure && ( "$2" == enabled_accessibility_services || "$2" == accessibility_enabled ) ]] || return 1
    if [[ "$3" == null ]]; then adb shell settings delete "$1" "$2" >/dev/null
    elif [[ -z "$3" ]]; then adb shell "settings put $1 $2 ''" >/dev/null
    else adb shell settings put "$1" "$2" "$3" >/dev/null
    fi
}
cleanup() {
    local status=$?
    if [[ "$started" == true ]]; then adb shell am force-stop "$pkg" >/dev/null || status=1; fi
    if [[ "$staged" == true ]]; then
        # The in-app test removes its exact external model only after owner
        # retirement. On every exit, clear only the hash-verified, freshly
        # installed disposable debug app after process termination. Android
        # owns external app-specific storage; do not bypass it with run-as.
        if [[ "$owned_debug" == true ]]; then
            adb shell pm clear "$pkg" | tr -d '\r' | grep -Fx Success >/dev/null || status=1
            adb shell run-as "$pkg" test ! -e files/ci-strict-click-fixture.gguf || status=1
            adb shell run-as "$pkg" test ! -e files/models/Qwen3.5-2B-Q4_K_M.gguf || status=1
        else status=1
        fi
    fi
    [[ "$installed_alpha" != true ]] || adb uninstall com.silentexec.fixture.strictclick.alpha >/dev/null || status=1
    [[ "$installed_beta" != true ]] || adb uninstall com.silentexec.fixture.strictclick.beta >/dev/null || status=1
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
adb shell pm clear "$pkg" | tr -d '\r' | grep -Fx Success
# Same actual pipe-stage protocol as Android adaptive integration fixture.
staged=true
timeout 180 "$adb_bin" -s "$serial" shell -T \
  "run-as $pkg sh -c 'mkdir -p files && cat > files/ci-strict-click-fixture.gguf'" < "$model"
observed="$(adb shell run-as "$pkg" sha256sum files/ci-strict-click-fixture.gguf | tr -d '\r' | cut -d ' ' -f 1)"
[[ "$observed" == "$expected" ]]
report="$RUNNER_TEMP/silentexec-strict-main-inference-diagnostic.txt"
started=true
timeout 975 "$adb_bin" -s "$serial" shell am instrument -w -r \
  -e strictClickFixture true -e strictMainInferenceDiagnostic true -e class com.silentexec.android.StrictMainActivityInferenceDiagnosticTest "$instrumentation" \
  | tr -d '\r' | tee "$report"
grep -Fx 'OK (1 test)' "$report"
grep -Fx 'INSTRUMENTATION_CODE: -1' "$report"
! grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|Short Msg:' "$report"
for phase in actual_main_dialog_cancel_no_action actual_main_owned_preload_stop_no_action actual_main_inference_only_pair_observed actual_main_owned_model_cleanup_verified; do
    [[ "$(grep -Fxc "INSTRUMENTATION_STATUS: strict_main_fixture=$phase" "$report")" == 1 ]]
done

for suffix in beta alpha; do
    [[ "$(grep -Ec "^INSTRUMENTATION_STATUS: strict_main_fixture=actual_main_inference_only_${suffix}_focus_id=[1-9][0-9]{0,2}_decoy_id=[1-9][0-9]{0,2}_selected=[0-9]{1,3}_role=(target|decoy|no_selection)_before_loaded=(true|false)_before_generation=[0-9]+_after_generation=[1-9][0-9]*_context=[1-9][0-9]{0,3}_requested_kv=[A-Z0-9_]+_effective_kv=[A-Z0-9_]+_no_effect=true$" "$report")" == 1 ]]
done
! grep -Fq 'strict_main_fixture=actual_main_checked_effect_' "$report"

# The instrumented app stayed in the disposable offline guest; fail on changed connectivity.
[[ "$(read_setting global airplane_mode_on)" == 1 && "$(read_setting global mobile_data)" == 0 ]]
adb shell cmd wifi status | tr -d '\r' | grep -Eix 'Wi-?fi is disabled'
default_network="$(adb shell dumpsys connectivity | tr -d '\r')"
[[ "$(grep -Ec '^[[:space:]]*Active default network:[[:space:]]*(none|null)[[:space:]]*$' <<< "$default_network")" == 1 ]]
[[ "$(grep -Ec '^[[:space:]]*Active default network:' <<< "$default_network")" == 1 ]]
