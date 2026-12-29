#!/usr/bin/env bash
# Isolated, explicitly authorized hosted emulator only. Does not boot an emulator,
# build an APK, run a model download on the owner's device, or create a Git ref.
# Requires existing debug+androidTest installation, single emulator serial and
# verified air-gapped app. Start with an empty disposable debug profile.
set -euo pipefail
: "${ANDROID_HOME:?Android SDK required}"
: "${RUNNER_TEMP:?Hosted runner temporary directory required}"
[[ "${SILENTEXEC_EXACT_QWEN_FIXTURE:-}" == 1 ]]
[[ "${GITHUB_ACTIONS:-}" == true && "${GITHUB_REPOSITORY:-}" == tahadeab-ai/silent-exec ]]
adb_bin="$ANDROID_HOME/platform-tools/adb"
adb() { "$adb_bin" -s emulator-5554 "$@"; }
app=com.silentexec.android.debug
runner="$app.test/androidx.test.runner.AndroidJUnitRunner"
filename=Qwen3.5-2B-Q4_K_M.gguf
revision=f6d5376be1edb4d416d56da11e5397a961aca8ae
size=1280835840
sha=aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223
url="https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/resolve/$revision/$filename"
# Standard Android emulated external app-specific directory. The fixture
# independently resolves and hashes the actual canonical path. No guessed
# fallback model, or duplicate large copy into internal storage.
target_dir="/storage/emulated/0/Android/data/$app/files/models"
target="$target_dir/$filename"
host_file="$RUNNER_TEMP/exact-qwen35-2b-chat-fixture.gguf"
report="$RUNNER_TEMP/exact-qwen35-2b-chat-fixture.txt"

# Print only numeric and Boolean summaries, not raw connectivity, settings,
# directory listings, shell errors, model output, or signed response URLs.
preflight_value() {
  local label="$1" observed="$2" expected="$3" comparison="$4"
  if [[ ! "$observed" =~ ^[0-9]+$ ]]; then
    printf 'QWEN_PREFLIGHT %s=unknown comparison=%s expected=%s result=FAIL\n' "$label" "$comparison" "$expected"
    return 1
  fi
  local good=0
  if [[ "$comparison" == eq ]]; then [[ "$observed" == "$expected" ]] && good=1
  else (( 10#$observed >= 10#$expected )) && good=1; fi
  printf 'QWEN_PREFLIGHT %s=%s comparison=%s expected=%s result=%s\n' \
    "$label" "$observed" "$comparison" "$expected" "$(if (( good )); then echo PASS; else echo FAIL; fi)"
  (( good ))
}
preflight_bool() {
  local label="$1"
  shift
  if "$@" >/dev/null 2>&1; then printf 'QWEN_PREFLIGHT %s=1 result=PASS\n' "$label"
  else printf 'QWEN_PREFLIGHT %s=0 result=FAIL\n' "$label"; return 1; fi
}
adb_value() {
  local observed
  # Do not emit partial valid-looking values after a failed ADB command.
  if ! observed="$(adb shell "$@" 2>/dev/null | tr -d '\r')"; then
    return 1
  fi
  printf '%s\n' "$observed"
}
count_records() {
  local count status=0
  count="$(grep -Ec "$1" <<<"$2")" || status=$?
  # grep status 1 means a legitimate zero matches; other errors must fail.
  (( status <= 1 )) || return 1
  printf '%s\n' "$count"
}
verify_offline_shell() {
  local conn wifi enabled airplane mobile accessibility counts_none counts_total failed=0
  conn="$(adb_value dumpsys connectivity)" || conn=
  wifi="$(adb_value cmd wifi status)" || wifi=
  enabled="$(adb shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r')" || enabled=unavailable
  airplane="$(adb_value settings get global airplane_mode_on)" || airplane=
  mobile="$(adb_value settings get global mobile_data)" || mobile=
  accessibility="$(adb_value settings get secure accessibility_enabled)" || accessibility=
  preflight_value airplane_mode "$airplane" 1 eq || failed=1
  if grep -Fxq 'Wifi is disabled' <<<"$wifi"; then
    preflight_value wifi_disabled 1 1 eq || failed=1
  else preflight_value wifi_disabled 0 1 eq || failed=1; fi
  preflight_value mobile_data "$mobile" 0 eq || failed=1
  counts_none="$(count_records '^[[:space:]]*Active default network:[[:space:]]*(none|null)[[:space:]]*$' "$conn")" || counts_none=
  counts_total="$(count_records '^[[:space:]]*Active default network:' "$conn")" || counts_total=
  preflight_value default_network_absent_count "$counts_none" 1 eq || failed=1
  preflight_value default_network_record_count "$counts_total" 1 eq || failed=1
  preflight_value accessibility_enabled "$accessibility" 0 eq || failed=1
  if [[ -z "$enabled" || "$enabled" == null ]]; then
    preflight_value accessibility_services_empty 1 1 eq || failed=1
  else preflight_value accessibility_services_empty 0 1 eq || failed=1; fi
  (( failed == 0 ))
}
failed=0
preflight_value emulator_qemu "$(adb_value getprop ro.kernel.qemu || true)" 1 eq || failed=1
preflight_value sdk "$(adb_value getprop ro.build.version.sdk || true)" 34 eq || failed=1
if instrumentation_listing="$(adb_value pm list instrumentation)"; then
  preflight_bool expected_debug_instrumentation grep -Fx "instrumentation:$runner (target=$app)" <<<"$instrumentation_listing" || failed=1
else
  printf 'QWEN_PREFLIGHT expected_debug_instrumentation=unknown result=FAIL\n'
  failed=1
fi
verify_offline_shell || failed=1
safe_scope=$(( 1 - failed ))
# Keep all original numerical thresholds. Collect all measurements before
# returning failure, even when an earlier preflight failed.
host_mem="$(awk '/^MemAvailable:/ {print $2}' /proc/meminfo)" || host_mem=
host_disk="$(df -Pk "$RUNNER_TEMP" | awk 'NR==2{print $4}')" || host_disk=
guest_mem="$(adb_value cat /proc/meminfo)" || guest_mem=
guest_disk_raw="$(adb_value df -k /storage/emulated/0)" || guest_disk_raw=
guest_disk="$(awk 'NF>=6 && $4 ~ /^[0-9]+$/ {v=$4} END{print v}' <<<"$guest_disk_raw")" || guest_disk=
preflight_value host_mem_available_kib "$host_mem" 2097152 ge || failed=1
preflight_value host_disk_available_kib "$host_disk" 2097152 ge || failed=1
guest_total="$(awk '/^MemTotal:/ {print $2}' <<<"$guest_mem")" || guest_total=
guest_available="$(awk '/^MemAvailable:/ {print $2}' <<<"$guest_mem")" || guest_available=
preflight_value guest_mem_total_kib "$guest_total" 3500000 ge || failed=1
preflight_value guest_mem_available_kib "$guest_available" 2500000 ge || failed=1
preflight_value guest_disk_available_kib "$guest_disk" 2097152 ge || failed=1
# Only inspect/create the private staging directory if the exact emulator and
# offline gate have passed. Never inspect user storage outside this fixed path.
preflight_bool host_fixture_absent test ! -e "$host_file" || failed=1
if (( ! safe_scope )); then
  printf 'QWEN_PREFLIGHT emulator_or_offline_gate=FAIL; private path probe and download skipped\n'
  exit 1
fi
if adb shell run-as "$app" sh -c "'test -d $target_dir'" >/dev/null 2>&1; then
  printf 'QWEN_PREFLIGHT canonical_directory_preexisting=1 observation_only\n'
else
  printf 'QWEN_PREFLIGHT canonical_directory_preexisting=0_or_unavailable observation_only\n'
fi
preflight_bool canonical_fixture_absent_before_create adb shell run-as "$app" sh -c "'test ! -e $target'" || failed=1
if (( failed != 0 )); then
  printf 'QWEN_PREFLIGHT resources_or_staging_path=FAIL; download skipped\n'
  exit 1
fi
preflight_bool canonical_directory_create adb shell run-as "$app" sh -c "'mkdir -p $target_dir'" || failed=1
preflight_bool canonical_directory_verified adb shell run-as "$app" sh -c "'test -d $target_dir'" || failed=1
preflight_bool canonical_directory_writable adb shell run-as "$app" sh -c "'test -w $target_dir'" || failed=1
preflight_bool canonical_fixture_absent adb shell run-as "$app" sh -c "'test ! -e $target'" || failed=1
if (( failed )); then
  printf 'QWEN_PREFLIGHT staging_path=FAIL; download skipped\n'
  exit 1
fi
printf 'QWEN_PREFLIGHT complete=PASS\n'
cleanup_fixture() {
  local status=$?
  set +e
  # The path was previously proven absent; clean only the synthetic model copy.
  adb shell am force-stop "$app"
  adb shell run-as "$app" rm -f "$target"
  rm -f -- "$host_file"
  exit "$status"
}
trap cleanup_fixture EXIT
printf 'QWEN_STAGE host_download_started\n'
curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
  --max-filesize "$size" --max-time 480 --output "$host_file" "$url"
host_size="$(stat -c %s "$host_file")"
test "$host_size" = "$size"
printf '%s  %s\n' "$sha" "$host_file" | sha256sum -c -
printf 'QWEN_STAGE host_download_identity_verified\n'
timeout 300 "$adb_bin" -s emulator-5554 shell -T \
  "run-as $app sh -c 'set -C; cat > $target'" < "$host_file"
guest_sha="$(adb shell run-as "$app" sha256sum "$target" | tr -d '\r' | awk '{print $1}')"
test "$guest_sha" = "$sha"
printf 'QWEN_STAGE guest_identity_verified\n'
verify_offline_shell
# Three answers, two actual model loads (fresh Activity/VM), bounded 300 s
# each. No blind resubmission. Test prints separate structure/semantic gates.
timeout 1160 "$adb_bin" -s emulator-5554 shell am instrument -w -r \
  -e realQwenContinuityFixture true \
  -e class com.silentexec.android.RealQwenChatContinuityFixtureTest "$runner" \
  | tr -d '\r' | tee "$report"
verify_offline_shell
grep -Fx 'OK (1 test)' "$report"
grep -Fx 'INSTRUMENTATION_CODE: -1' "$report"
for stage in pinned_model_verified_offline actual_pdf_extracted primary_pdf_answer:PASS \
    history_evidence_verified_source_deleted fresh_vm_reopened_exact_history \
    retained_pdf_answer:PASS prior_text_answer:PASS prior_reply_contamination:PASS \
    all_turns_saved_without_reattachment; do
  test "$(grep -Fxc "INSTRUMENTATION_STATUS: real_qwen_continuity=$stage" "$report")" = 1
done
test "$(grep -c '^INSTRUMENTATION_STATUS: real_qwen_continuity=' "$report")" = 9
test "$(grep -c '^INSTRUMENTATION_STATUS: real_qwen_context=' "$report")" = 2
test "$(grep -c '^INSTRUMENTATION_STATUS: real_qwen_metrics=' "$report")" = 3
