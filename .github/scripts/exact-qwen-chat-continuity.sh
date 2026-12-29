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
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = 34
adb shell pm list instrumentation | tr -d '\r' | grep -Fx "instrumentation:$runner (target=$app)"
verify_offline_shell() {
  local conn
  conn="$(adb shell dumpsys connectivity | tr -d '\r')"
  test "$(adb shell settings get global airplane_mode_on | tr -d '\r')" = 1
  adb shell cmd wifi status | tr -d '\r' | grep -Fxq 'Wifi is disabled'
  test "$(adb shell settings get global mobile_data | tr -d '\r')" = 0
  test "$(grep -Ec '^[[:space:]]*Active default network:[[:space:]]*(none|null)[[:space:]]*$' <<<"$conn" || true)" = 1
  test "$(grep -Ec '^[[:space:]]*Active default network:' <<<"$conn" || true)" = 1
  test "$(adb shell settings get secure accessibility_enabled | tr -d '\r')" = 0
  local enabled_services
  enabled_services="$(adb shell settings get secure enabled_accessibility_services | tr -d '\r')"
  [[ -z "$enabled_services" || "$enabled_services" == null ]]
}
verify_offline_shell
# Hard preflight before contacting the model endpoint. Emulation of the exact
# quant may need additional heap/native scratch/cache; these are conservative
# minimum resource thresholds, not proof a 2B model will fit.
test "$(awk '/MemAvailable:/ {print $2}' /proc/meminfo)" -ge 2097152
test "$(df -Pk "$RUNNER_TEMP" | awk 'NR==2{print $4}')" -ge 2097152
test "$(adb shell cat /proc/meminfo | tr -d '\r' | awk '/MemTotal:/ {print $2}')" -ge 3500000
test "$(adb shell cat /proc/meminfo | tr -d '\r' | awk '/MemAvailable:/ {print $2}')" -ge 2500000
test "$(adb shell df -k /storage/emulated/0 | tr -d '\r' | awk 'NR==2{print $4}')" -ge 2097152
# Parent workflow must have cleared the fresh emulator debug app *before this
# step*. Stage into the exact canonical directory, and do not overwrite.
test ! -e "$host_file"
adb shell run-as "$app" sh -c "'mkdir -p $target_dir && test ! -e $target'"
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
curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
  --max-filesize "$size" --max-time 480 --output "$host_file" "$url"
test "$(stat -c %s "$host_file")" = "$size"
printf '%s  %s\n' "$sha" "$host_file" | sha256sum -c -
timeout 300 "$adb_bin" -s emulator-5554 shell -T \
  "run-as $app sh -c 'set -C; cat > $target'" < "$host_file"
test "$(adb shell run-as "$app" sha256sum "$target" | tr -d '\r' | awk '{print $1}')" = "$sha"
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
