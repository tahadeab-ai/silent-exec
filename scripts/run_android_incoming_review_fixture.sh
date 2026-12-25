#!/usr/bin/env bash
set -euo pipefail
sdk_root="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
: "${sdk_root:?Android SDK root is required}"
: "${SMOKE_APK:?app APK is required}"
: "${SMOKE_TEST_APK:?test APK is required}"
: "${RUNNER_TEMP:?runner temp is required}"
adb_bin="$sdk_root/platform-tools/adb"
adb() { "$adb_bin" -s emulator-5554 "$@"; }
instrumentation='com.silentexec.android.debug.test/androidx.test.runner.AndroidJUnitRunner'
adb shell getprop ro.build.version.sdk | tr -d '\r' | grep -Fx 34
adb shell getprop ro.product.cpu.abi | tr -d '\r' | grep -Fx x86_64
adb shell pm list instrumentation | grep -F "$instrumentation (target=com.silentexec.android.debug)"
verify_installed_apk() {
  local package="$1" local_apk="$2" path expected actual
  path="$(adb shell pm path "$package" | tr -d '\r' | sed -n 's/^package://p')"
  test -n "$path"
  test "$(printf '%s\n' "$path" | wc -l)" -eq 1
  expected="$(sha256sum "$local_apk" | awk '{print $1}')"
  actual="$(adb shell sha256sum "$path" | tr -d '\r' | awk '{print $1}')"
  test "$expected" = "$actual"
}
verify_offline() {
  test "$(adb shell settings get global airplane_mode_on | tr -d '\r')" = 1
  adb shell cmd wifi status | tr -d '\r' | grep -Fx 'Wifi is disabled'
  test "$(adb shell settings get global mobile_data | tr -d '\r')" = 0
  local service_settings
  service_settings="$(adb shell settings get secure enabled_accessibility_services | tr -d '\r')"
  [[ -z "$service_settings" || "$service_settings" == null ]]
}
reset_fixture() {
  adb shell am force-stop com.silentexec.android.debug
  adb shell am force-stop com.silentexec.android.debug.test
  adb shell pm clear com.silentexec.android.debug | tr -d '\r' | grep -Fx Success
  adb shell pm clear com.silentexec.android.debug.test | tr -d '\r' | grep -Fx Success
  test -z "$(adb shell pidof com.silentexec.android.debug | tr -d '\r')"
  test -z "$(adb shell pidof com.silentexec.android.debug.test | tr -d '\r')"
  adb shell cmd connectivity airplane-mode enable
  adb shell svc wifi disable
  adb shell svc data disable
  adb shell settings put global mobile_data 0
  verify_offline
  verify_installed_apk com.silentexec.android.debug "$SMOKE_APK"
  verify_installed_apk com.silentexec.android.debug.test "$SMOKE_TEST_APK"
}
run_fixture() {
  local name="$1" arg="$2" method="$3" key="$4"; shift 4
  local report="$RUNNER_TEMP/silentexec-$name.txt"
  reset_fixture
  timeout 180 "$adb_bin" -s emulator-5554 shell am instrument -w -r \
    -e "$arg" true -e class "com.silentexec.android.$name" "$instrumentation" \
    | tr -d '\r' | tee "$report"
  grep -Fx 'OK (1 test)' "$report"
  grep -Fx 'INSTRUMENTATION_CODE: -1' "$report"
  grep -Fx "INSTRUMENTATION_STATUS: test=$method" "$report"
  if grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|Short Msg:' "$report"; then exit 1; fi
  python3 - "$report" "$key" "$@" <<'PYTHON'
import sys
prefix = "INSTRUMENTATION_STATUS: " + sys.argv[2] + "="
actual = [line[len(prefix):] for line in open(sys.argv[1]).read().splitlines() if line.startswith(prefix)]
assert actual == sys.argv[3:], actual
for marker in actual: print("INCOMING_REVIEW " + marker)
PYTHON
  verify_offline
  verify_installed_apk com.silentexec.android.debug "$SMOKE_APK"
  verify_installed_apk com.silentexec.android.debug.test "$SMOKE_TEST_APK"
}
run_fixture IncomingDraftLifecycleFixtureTest incomingDraftLifecycleFixture \
  realRelaunchAndSavedStatePreserveSingleEditableComposer incoming_draft_lifecycle \
  same_task_real_intent_reuses_owner document_real_intent_reuses_owner \
  real_recreation_preserves_edited_composer actual_saved_bundle_fresh_vm_rejects_replay \
  fresh_real_delivery_after_recreation_no_execution
run_fixture IncomingDraftWaitingFixtureTest incomingDraftWaitingFixture \
  acceptedSharesAreSavedBeforeAdmission incoming_draft_waiting \
  fresh_real_share_preserved_before_admission actual_waiting_bundle_restores_both_shares_without_replay \
  admission_preserves_draft_without_execution
echo 'Actual incoming consent lifecycle and blocked-owner fixtures verified; no execution, model, remote service, or device claim.'
