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
# Reuse the existing verified internal run-as staging path pattern.
# Android resolves and verifies the exact canonical model inside the target
# app context; run-as never attempts external app-specific storage access.
target_dir=files
target="$target_dir/ci-qwen-chat-continuity.gguf"
host_file="$RUNNER_TEMP/rc39-gobal-qwen35-2b-fixture.gguf"
report="$RUNNER_TEMP/rc39-gobal-qwen35-2b-fixture.txt"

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
preflight_value sdk "$(adb_value getprop ro.build.version.sdk || true)" 31 eq || failed=1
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
guest_internal_disk_raw="$(adb_value df -k /data)" || guest_internal_disk_raw=
guest_internal_disk="$(awk 'NF>=6 && $4 ~ /^[0-9]+$/ {v=$4} END{print v}' <<<"$guest_internal_disk_raw")" || guest_internal_disk=
preflight_value host_mem_available_kib "$host_mem" 2097152 ge || failed=1
preflight_value host_disk_available_kib "$host_disk" 2097152 ge || failed=1
guest_total="$(awk '/^MemTotal:/ {print $2}' <<<"$guest_mem")" || guest_total=
guest_available="$(awk '/^MemAvailable:/ {print $2}' <<<"$guest_mem")" || guest_available=
preflight_value guest_mem_total_kib "$guest_total" 3500000 ge || failed=1
preflight_value guest_mem_available_kib "$guest_available" 2500000 ge || failed=1
# Require headroom for transient staging+canonical copies even if the two
# app-owned directories are backed by the same guest filesystem.
preflight_value guest_external_disk_available_kib "$guest_disk" 3500000 ge || failed=1
preflight_value guest_internal_disk_available_kib "$guest_internal_disk" 3500000 ge || failed=1
# Only inspect/create the private staging directory if the exact emulator and
# offline gate have passed. Never inspect user storage outside this fixed path.
preflight_bool host_fixture_absent test ! -e "$host_file" || failed=1
if (( ! safe_scope )); then
  printf 'QWEN_PREFLIGHT emulator_or_offline_gate=FAIL; private path probe and download skipped\n'
  exit 1
fi
if adb shell run-as "$app" sh -c "'test -d $target_dir'" >/dev/null 2>&1; then
  printf 'QWEN_PREFLIGHT internal_staging_directory_preexisting=1 observation_only\n'
else
  printf 'QWEN_PREFLIGHT internal_staging_directory_preexisting=0_or_unavailable observation_only\n'
fi
preflight_bool internal_fixture_absent_before_create adb shell run-as "$app" sh -c "'test ! -e $target'" || failed=1
if (( failed != 0 )); then
  printf 'QWEN_PREFLIGHT resources_or_staging_path=FAIL; download skipped\n'
  exit 1
fi
preflight_bool internal_staging_directory_create adb shell run-as "$app" sh -c "'mkdir -p $target_dir'" || failed=1
preflight_bool internal_staging_directory_verified adb shell run-as "$app" sh -c "'test -d $target_dir'" || failed=1
preflight_bool internal_staging_directory_writable adb shell run-as "$app" sh -c "'test -w $target_dir'" || failed=1
preflight_bool internal_fixture_absent adb shell run-as "$app" sh -c "'test ! -e $target'" || failed=1
if (( failed )); then
  printf 'QWEN_PREFLIGHT staging_path=FAIL; download skipped\n'
  exit 1
fi
printf 'QWEN_PREFLIGHT complete=PASS\n'
host_owned=0
stage_owned=0
cleanup_fixture() {
  local status=$?
  set +e
  # Remove only the exact internal and host files atomically reserved here.
  # The target-app test separately removes its owned canonical file; if it
  # is killed, discard the disposable emulator at job exit rather than
  # deleting any path whose prior absence/ownership cannot be verified.
  if (( stage_owned )); then
    local qemu sdk
    if qemu="$(adb_value getprop ro.kernel.qemu)" && sdk="$(adb_value getprop ro.build.version.sdk)" &&
       [[ "$qemu" == 1 && "$sdk" == 31 ]]; then
      timeout 30 "$adb_bin" -s emulator-5554 shell am force-stop "$app" >/dev/null 2>&1 || true
      if timeout 30 "$adb_bin" -s emulator-5554 shell run-as "$app" rm -f "$target" >/dev/null 2>&1; then
        printf 'QWEN_CLEANUP internal_staging_owned_removed=1\n'
      else printf 'QWEN_CLEANUP internal_staging_owned_removed=0; disposable_emulator_will_stop\n'; fi
    else printf 'QWEN_CLEANUP guest_identity_unavailable; disposable_emulator_will_stop\n'; fi
  fi
  if (( host_owned )); then rm -f -- "$host_file"; fi
  exit "$status"
}
trap cleanup_fixture EXIT
# Atomically reserve both empty files. If reservation fails or ownership is
# uncertain, do not overwrite or remove a potentially preexisting file.
if (set -C; : > "$host_file"); then host_owned=1; else exit 1; fi
if adb shell run-as "$app" sh -c "'set -C; : > $target'" >/dev/null 2>&1; then
  stage_owned=1
else
  printf 'QWEN_PREFLIGHT internal_fixture_reservation=FAIL; download skipped\n'
  exit 1
fi
printf 'QWEN_PREFLIGHT internal_fixture_reservation=PASS\n'
printf 'QWEN_STAGE host_download_started\n'
curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
  --max-filesize "$size" --max-time 480 --output "$host_file" "$url"
host_size="$(stat -c %s "$host_file")"
test "$host_size" = "$size"
printf '%s  %s\n' "$sha" "$host_file" | sha256sum -c -
printf 'QWEN_STAGE host_download_identity_verified\n'
timeout 300 "$adb_bin" -s emulator-5554 shell -T \
  "run-as $app sh -c 'test -f $target && test ! -s $target && cat > $target'" < "$host_file"
guest_sha="$(adb shell run-as "$app" sha256sum "$target" | tr -d '\r' | awk '{print $1}')"
test "$guest_sha" = "$sha"
printf 'QWEN_STAGE internal_guest_identity_verified\n'
verify_offline_shell
# Separate read-only terminal-verifier diagnostic, with no action tools.
if [[ "${SILENTEXEC_GOBAL_TERMINAL_VERIFIER_ONLY:-0}" == 1 ]]; then
  [[ "${SILENTEXEC_GOBAL_TIMING_ONLY:-0}" == 0 && "${SILENTEXEC_GOBAL_CACHE_APPEND:-0}" == 0 ]]
  phase_report="$RUNNER_TEMP/rc39-gobal-terminal-verifier-native-phases.txt"
  guest_cpus="$(adb shell cat /proc/cpuinfo | awk '/^processor[[:space:]]*:/ {n++} END{print n+0}')"
  guest_online="$(adb shell cat /sys/devices/system/cpu/online | tr -d '\r\n')"
  test "$guest_cpus" = 4
  [[ "$guest_online" == '0-3' || "$guest_online" == '0,1,2,3' ]]
  timeout 15 "$adb_bin" -s emulator-5554 logcat -b main -c >/dev/null
  set +e
  # Keep the raw JUnit stream local to disposable runner, never print arbitrary
  # exception/stack text or upload it. The Kotlin fixture also never emits raw replies.
  timeout 660 "$adb_bin" -s emulator-5554 shell am instrument -w -r \
    -e goBalTerminalVerifierFixture true -e goBalFourCpuFixture true -e genericAgentModelSha256 "$sha" \
    -e class "com.silentexec.android.exec.GoBalTerminalVerifierFixtureTest#qualifyReadOnlyVerifierColdCases" "$runner" \
    2>/dev/null | tr -d '\r' > "$report"
  instrument_status=("${PIPESTATUS[@]}")
  timeout 15 "$adb_bin" -s emulator-5554 logcat -b main -d -v raw -s SilentExecLlama:I '*:S' 2>/dev/null \
    | tr -d '\r' | awk '/^JSON timing: (entered|prefill_started|prefill_finished|first_token_sampled|json_closed|loop_finished|cancelled) elapsed_ms=[0-9]+$/ || /^KV prefix reuse: [1-9][0-9]*\/[1-9][0-9]* tokens cached$/ || /^Agent fixture token admission: prompt_tokens=[1-9][0-9]* context=4096 reserve=192 max_tokens=128$/ || /^Agent fixture tokens rejected: prompt_tokens=[1-9][0-9]* context=4096 max_tokens=128$/ || /^Model loaded successfully \(n_ctx=[0-9]+, n_batch=[0-9]+, n_threads=[0-9]+, requested_kv_mode=-?[0-9]+, effective_kv_mode=-?[0-9]+\)$/ || /^Agent fixture cache admission: continuation=[01] cached=[0-9]+ matched=[0-9]+ trim_required=[01]$/ || /^Agent fixture canonical comparison: valid=[01] cached=[0-9]+ matched=[0-9]+ would_trim=[01]$/ || /^Agent fixture framed tokens verified: cold=[01] markers=[67] auto_bos=[01] auto_eos=0$/' \
      > "$phase_report"
  capture_status=("${PIPESTATUS[@]}")
  set -e
  printf 'GOBAL_VERIFIER_CAPTURE instrument_exit=%s filter_exit=%s adb_logcat_exit=%s\n' "${instrument_status[0]}" "${capture_status[2]}" "${capture_status[0]}"
  cat "$phase_report"
  verify_offline_shell
  python3 - "$report" "$phase_report" "${instrument_status[*]}" "${capture_status[*]}" <<'PY'
import re, sys
from pathlib import Path

lines = Path(sys.argv[1]).read_text().splitlines()
native = Path(sys.argv[2]).read_text().splitlines()
prefix = "INSTRUMENTATION_STATUS: gobal_terminal_verifier="
rows = [line[len(prefix):] for line in lines if line.startswith(prefix)]
verdict = r"(proved|not_proved|unknown)"
start = re.compile(r"case_start id=(c\d\d) generation=([1-9]\d*) prompt_tokens=([1-9]\d*)")
reset = re.compile(r"case_reset id=(c\d\d) generation=(\d+) joined=(true|false) within_bound=(true|false) elapsed_ms=(\d+)")
result = re.compile(r"case_result id=(c\d\d) expected=" + verdict + r" raw=(proved|not_proved|unknown|invalid) exact_coverage=(true|false) generated=(true|false) generation_ms=(\d+)")
preflight = re.compile(r"preflight prompts=10 max_tokens=([1-9]\d*) no_generation=true")
summary = re.compile(r"verifier_summary cases=10 matches=(\d+) positive_matches=(\d+) raw_proved=(\d+) false_proved=(\d+) joined=(true|false) total_ms=(\d+)")
fixed = {"strict_parser_regression_verified", "pinned_model_identity_verified", "synthetic_verifier_qualification_no_device_actions"}
patterns = [start, reset, result, preflight, summary]
# Emit precisely shaped, bounded numeric/categorical markers even when test fails.
for row in rows:
    if row in fixed or (len(row) <= 250 and any(p.fullmatch(row) for p in patterns)):
        print("GOBAL_VERIFIER " + row)
if sys.argv[3:] != ["0 0", "0 0 0"] or "OK (1 test)" not in lines or "INSTRUMENTATION_CODE: -1" not in lines:
    sys.exit("Verifier instrumentation/native capture failed")
if any("FAILURES!!!" in line or "INSTRUMENTATION_FAILED" in line or "Short Msg:" in line or
       line.startswith(("INSTRUMENTATION_STATUS: gobal_agent_fixture=", "INSTRUMENTATION_STATUS: gobal_native_timing=")) for line in lines):
    sys.exit("Unexpected failed or unrelated test")
order = ["c06", "c03", "c08", "c01", "c10", "c05", "c04", "c07", "c02", "c09"]
expected = {"c01":"proved","c02":"not_proved","c03":"proved","c04":"unknown","c05":"proved",
            "c06":"not_proved","c07":"proved","c08":"unknown","c09":"unknown","c10":"not_proved"}
if len(rows) != 35 or rows[:2] != ["strict_parser_regression_verified", "pinned_model_identity_verified"]:
    sys.exit("Missing initial verifier isolation/parser gates")
m = preflight.fullmatch(rows[2])
if not m or not 1 <= int(m[1]) <= 320:
    sys.exit("Whole corpus native token preflight failed")
last_generation = 0
counts = []
for k, case_id in enumerate(order):
    a, b, c = (p.fullmatch(rows[3 + 3*k + i]) for i,p in enumerate([start,reset,result]))
    if not a or not b or not c or not a[1] == b[1] == c[1] == case_id:
        sys.exit("Wrong, repeated or missing case")
    gen, tokens = int(a[2]), int(a[3])
    if not gen > last_generation or not 0 < tokens <= int(m[1]) or int(b[2]) != gen or b.groups()[2:4] != ("true","true") or int(b[5]) > 60000:
        sys.exit("Cold model ownership or case deadline failed")
    if c[2] != expected[case_id] or c[3] != expected[case_id] or c.groups()[3:5] != ("true","true") or not 0 <= int(c[6]) <= int(b[5]):
        sys.exit("Raw verdict/evidence coverage failed")
    last_generation = gen
    counts.append(tokens)
m = summary.fullmatch(rows[-2])
if not m or m.groups()[:5] != ("10","4","4","0","true") or int(m[6]) > 600000 or rows[-1] != "synthetic_verifier_qualification_no_device_actions":
    sys.exit("Full locked verdict metrics or total deadline failed")
# Native sequence is independently pinned to ten cold loads/calls, no warm
# prefix reuse, no overflow, exact frame admission and finished JSON phase.
loads = [re.fullmatch(r"Model loaded successfully \(n_ctx=(\d+), n_batch=(\d+), n_threads=(\d+), requested_kv_mode=-?\d+, effective_kv_mode=-?\d+\)", line) for line in native if line.startswith("Model loaded successfully")]
if len(loads) != 10 or any(not x or x[1] != "4096" or x[2] != "256" or x[3] != "2" for x in loads):
    sys.exit("Native CPU, context or load count failed")
if any(line.startswith(("KV prefix reuse:", "Agent fixture canonical comparison:", "Agent fixture tokens rejected:")) or line.startswith("JSON timing: cancelled") for line in native):
    sys.exit("Cross-case cache or failed native generation observed")
calls = []
current = None
for line in native:
    if line.startswith("Model loaded successfully"):
        if current is not None:
            calls.append(current)
        current = []
    elif current is None:
        sys.exit("Native event before fresh model load")
    else:
        current.append(line)
if current is not None:
    calls.append(current)
if len(calls) != 10:
    sys.exit("Incorrect native cold case partitions")
for k, call in enumerate(calls):
    stages = []
    admitted = []
    frames = []
    caches = []
    for line in call:
        t = re.fullmatch(r"JSON timing: ([a-z_]+) elapsed_ms=(\d+)", line)
        f = re.fullmatch(r"Agent fixture framed tokens verified: cold=1 markers=7 auto_bos=[01] auto_eos=0", line)
        a = re.fullmatch(r"Agent fixture token admission: prompt_tokens=(\d+) context=4096 reserve=192 max_tokens=128", line)
        if t: stages.append((t[1], int(t[2])))
        elif f: frames.append(line)
        elif a: admitted.append(int(a[1]))
        elif line == "Agent fixture cache admission: continuation=0 cached=0 matched=0 trim_required=0": caches.append(line)
        else: sys.exit("Unexpected native state")
    if [x[0] for x in stages] != ["entered","prefill_started","prefill_finished","first_token_sampled","json_closed","loop_finished"] or any(a[1]>b[1] for a,b in zip(stages, stages[1:])) or stages[-1][1] > 60000:
        sys.exit("Incomplete ordered native JSON phases")
    if len(frames) != 1 or len(caches) != 1 or admitted != [counts[k]]:
        sys.exit("Native cold frame, cache or exact token evidence missing")
print("GOBAL_TERMINAL_VERIFIER 10_locked_cold_synthetic_cases_verified_no_device_actions")
PY
  exit 0
fi
[[ "${SILENTEXEC_GOBAL_TERMINAL_VERIFIER_ONLY:-0}" == 0 ]]
# Exactly one diagnostic or proof test. This branch measures native phases
# only, never dispatches device actions or interprets a GoBal task outcome.
if [[ "${SILENTEXEC_GOBAL_TIMING_ONLY:-0}" == 1 ]]; then
  phase_report="$RUNNER_TEMP/rc39-gobal-native-phases.txt"
  cache_append="${SILENTEXEC_GOBAL_CACHE_APPEND:-0}"
  [[ "$cache_append" == 0 || "$cache_append" == 1 ]]
  cache_arg=false
  if [[ "$cache_append" == 1 ]]; then cache_arg=true; fi
  host_cpus="$(nproc 2>/dev/null || true)"
  guest_cpus="$(adb shell cat /proc/cpuinfo 2>/dev/null | awk '/^processor[[:space:]]*:/ {n++} END{print n+0}' || true)"
  [[ "$host_cpus" =~ ^[1-9][0-9]*$ ]] || host_cpus=unknown
  [[ "$guest_cpus" =~ ^[1-9][0-9]*$ ]] || guest_cpus=unknown
  printf 'GOBAL_NATIVE_RESOURCE host_cpu_count=%s guest_cpu_count=%s inference_threads=2\n' "$host_cpus" "$guest_cpus"
  # Fresh, air-gapped disposable emulator only. Clear just its main log
  # buffer before the one test, so matching prior samples cannot contaminate it.
  timeout 15 "$adb_bin" -s emulator-5554 logcat -b main -c >/dev/null
  set +e
  timeout 420 "$adb_bin" -s emulator-5554 shell am instrument -w -r \
    -e goBalNativeTimingFixture true -e goBalNativeCacheAppendFixture "$cache_arg" -e genericAgentModelSha256 "$sha" \
    -e class "com.silentexec.android.exec.GoBalLoopExternalFixtureTest#compactNativeTwoCallTimingOnly" "$runner" \
    | tr -d '\r' | tee "$report"
  instrument_status=("${PIPESTATUS[@]}")
  # Collect even on test/host timeout BEFORE existing process cleanup. No raw
  # logcat is stored, printed or uploaded; only anchored numeric native metadata.
  timeout 15 "$adb_bin" -s emulator-5554 logcat -b main -d -v raw -s SilentExecLlama:I '*:S' 2>/dev/null \
    | tr -d '\r' | awk '/^JSON timing: (entered|prefill_started|prefill_finished|first_token_sampled|json_closed|loop_finished|cancelled) elapsed_ms=[0-9]+$/ || /^KV prefix reuse: [1-9][0-9]*\/[1-9][0-9]* tokens cached$/' \
      > "$phase_report"
  capture_status=("${PIPESTATUS[@]}")
  set -e
  printf 'GOBAL_NATIVE_CAPTURE instrument_exit=%s filter_exit=%s adb_logcat_exit=%s\n' "${instrument_status[0]}" "${capture_status[2]}" "${capture_status[0]}"
  cat "$phase_report"
  verify_offline_shell
  [[ "${instrument_status[*]}" == "0 0 0" && "${capture_status[*]}" == "0 0 0" ]]
  grep -Fx 'OK (1 test)' "$report"
  grep -Fx 'INSTRUMENTATION_CODE: -1' "$report"
  if grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|Short Msg:' "$report"; then exit 1; fi
  for stage in pinned_model_identity_verified 'pinned_model_loaded context=4096 threads=2 max_tokens=128' two_valid_calls_no_device_actions; do
    test "$(grep -Fxc "INSTRUMENTATION_STATUS: gobal_native_timing=$stage" "$report")" = 1
  done
  # No false positive from the original functional proof or a partial native
  # reply. Two independent, valid, non-action timing observations are required.
  if grep -Fq 'INSTRUMENTATION_STATUS: gobal_agent_fixture=' "$report"; then exit 1; fi
  python3 - "$report" "$phase_report" "$cache_append" <<'PY'
import re
import sys
from pathlib import Path

report = Path(sys.argv[1]).read_text().splitlines()
phase_lines = Path(sys.argv[2]).read_text().splitlines()
append_only = sys.argv[3] == "1"
prefix = "INSTRUMENTATION_STATUS: gobal_native_timing="
starts = []
ends = []
watchdogs = []
start_chars = {}
append_prefix = []
for line in report:
    if not line.startswith(prefix):
        continue
    value = line[len(prefix):]
    start = re.fullmatch(r"call_start=([12]) prompt_chars=([0-9]+) prompt_bytes=([0-9]+) context=4096 max_tokens=128", value)
    end = re.fullmatch(r"call_end=([12]) elapsed_ms=([0-9]+) generation_ok=true protocol_valid=true", value)
    watchdog = re.fullmatch(r"watchdog_fired=false joined=true total_ms=([0-9]+)", value)
    appended = re.fullmatch(r"append_only_prefix first_prompt_chars=([0-9]+) raw_reply_chars=([0-9]+) prefix_chars=([0-9]+) next_prompt_chars=([0-9]+)", value)
    if start:
        call, chars, size = map(int, start.groups())
        if not (0 < chars <= 7500 and 0 < size <= 3712):
            sys.exit("Native timing prompt exceeded the exact bounds")
        starts.append(call)
        start_chars[call] = chars
    elif end:
        call, ms = map(int, end.groups())
        if ms > 300000:
            sys.exit("Native timing call exceeded the deadline")
        ends.append(call)
    elif watchdog:
        watchdogs.append(int(watchdog.group(1)))
    elif appended:
        append_prefix.append(tuple(map(int, appended.groups())))
if starts != [1, 2] or ends != [1, 2] or len(watchdogs) != 1 or watchdogs[0] > 300000:
    sys.exit("Missing two exact bounded timing calls or joined watchdog")
if append_only:
    if len(append_prefix) != 1:
        sys.exit("Missing exact append-only prefix proof")
    first, raw, prefix_chars, next_chars = append_prefix[0]
    if not (first == start_chars[1] and raw > 0 and prefix_chars == first + raw and next_chars == start_chars[2] and next_chars > prefix_chars):
        sys.exit("Append-only boundary counts disagree")
elif append_prefix:
    sys.exit("Unexpected append-only timing marker in baseline mode")
expected = ["entered", "prefill_started", "prefill_finished", "first_token_sampled", "json_closed", "loop_finished"]
turns = []
current = []
cache_hits = []
current_hits = []
for line in phase_lines:
    stage = re.fullmatch(r"JSON timing: ([a-z_]+) elapsed_ms=([0-9]+)", line)
    if stage:
        name, elapsed = stage.group(1), int(stage.group(2))
        if name == "entered":
            if current:
                turns.append(current)
                cache_hits.append(current_hits)
            current = []
            current_hits = []
        current.append((name, elapsed))
    else:
        hit = re.fullmatch(r"KV prefix reuse: ([1-9][0-9]*)/([1-9][0-9]*) tokens cached", line)
        if not hit or int(hit.group(1)) > int(hit.group(2)) or not current or current[-1][0] != "entered":
            sys.exit("Unexpected filtered native cache phase record")
        current_hits.append((int(hit.group(1)), int(hit.group(2))))
if current:
    turns.append(current)
    cache_hits.append(current_hits)
if len(turns) != 2:
    sys.exit("Missing two complete independent native phase timings")
for index, turn in enumerate(turns, 1):
    if [name for name, _ in turn] != expected or any(a[1] > b[1] for a, b in zip(turn, turn[1:])):
        sys.exit("Native phase order or monotonicity invalid")
    times = dict(turn)
    print(f"GOBAL_NATIVE_PHASE call={index} entry_to_prefill_ms={times['prefill_started']-times['entered']} "
          f"prefill_ms={times['prefill_finished']-times['prefill_started']} "
          f"sampler_and_first_token_ms={times['first_token_sampled']-times['prefill_finished']} "
          f"remaining_generation_ms={times['json_closed']-times['first_token_sampled']}")
if append_only:
    cold_times = dict(turns[0])
    warm_times = dict(turns[1])
    cold_prefill = cold_times["prefill_finished"] - cold_times["prefill_started"]
    warm_prefill = warm_times["prefill_finished"] - warm_times["prefill_started"]
    # Prior exact non-append timing run 52825284403: 100929/125437ms.
    print(f"GOBAL_NATIVE_CACHE_COMPARISON prior_cold_ms=100929 prior_warm_ms=125437 "
          f"current_cold_ms={cold_prefill} current_warm_ms={warm_prefill} "
          f"warm_vs_prior_percent={100.0*warm_prefill/125437:.2f}")
    if cache_hits[0] or len(cache_hits[1]) != 1:
        print(f"GOBAL_NATIVE_CACHE call1_positive_records={len(cache_hits[0])} call2_positive_records={len(cache_hits[1])}")
        sys.exit("No unique positive native cache reuse proven for call two")
    reused, total = cache_hits[1][0]
    print(f"GOBAL_NATIVE_CACHE call=2 reused_tokens={reused} total_prompt_tokens={total} "
          f"cached_percent={100.0*reused/total:.2f} warm_vs_cold_percent={100.0*warm_prefill/max(cold_prefill,1):.2f}")
    # Demand material reuse and prefill improvement, not just a one-token
    # hit or a favourable unrelated wall-clock change. Fail closed otherwise.
    if reused * 2 < total or cold_prefill <= 0 or warm_prefill * 4 > cold_prefill * 3 or warm_prefill * 4 > 125437 * 3:
        sys.exit("Positive cache hit did not prove meaningful prefill improvement")
    print("GOBAL_NATIVE_CACHE_APPEND_ONLY two_calls_positive_cache_no_device_actions")
else:
    print("GOBAL_NATIVE_TIMING_ONLY two_calls_verified_no_device_actions")
PY
  exit 0
fi
[[ "${SILENTEXEC_GOBAL_TIMING_ONLY:-0}" == 0 ]]
# Actual imported-loop proof, one independent external synthetic target.
# Separate from inert timing: real model choices and strict synthetic dispatch.
phase_report="$RUNNER_TEMP/rc39-gobal-actual-native-phases.txt"
# Recheck actual disposable guest immediately before instrumentation.
guest_cpus="$(adb shell cat /proc/cpuinfo | awk '/^processor[[:space:]]*:/ {n++} END{print n+0}')"
guest_online="$(adb shell cat /sys/devices/system/cpu/online | tr -d '\r\n')"
test "$guest_cpus" = 4
[[ "$guest_online" == '0-3' || "$guest_online" == '0,1,2,3' ]]
timeout 15 "$adb_bin" -s emulator-5554 logcat -b main -c >/dev/null
set +e
timeout 420 "$adb_bin" -s emulator-5554 shell am instrument -w -r \
  -e goBalAgentFixture true -e goBalAgentCacheAppendFixture true -e goBalFourCpuFixture true -e genericAgentModelSha256 "$sha" \
  -e class "com.silentexec.android.exec.GoBalLoopExternalFixtureTest#importedGoBalModelLoopUsesRealVerifiedExternalApp" "$runner" \
  | tr -d '\r' | tee "$report"
instrument_status=("${PIPESTATUS[@]}")
timeout 15 "$adb_bin" -s emulator-5554 logcat -b main -d -v raw -s SilentExecLlama:I '*:S' 2>/dev/null \
  | tr -d '\r' | awk '/^JSON timing: (entered|prefill_started|prefill_finished|first_token_sampled|json_closed|loop_finished|cancelled) elapsed_ms=[0-9]+$/ || /^KV prefix reuse: [1-9][0-9]*\/[1-9][0-9]* tokens cached$/ || /^Agent fixture token admission: prompt_tokens=[1-9][0-9]* context=4096 reserve=192 max_tokens=128$/ || /^Agent fixture tokens rejected: prompt_tokens=[1-9][0-9]* context=4096 max_tokens=128$/ || /^Model loaded successfully \(n_ctx=[0-9]+, n_batch=[0-9]+, n_threads=[0-9]+, requested_kv_mode=-?[0-9]+, effective_kv_mode=-?[0-9]+\)$/ || /^Agent fixture cache admission: continuation=[01] cached=[0-9]+ matched=[0-9]+ trim_required=[01]$/ || /^Agent fixture canonical comparison: valid=[01] cached=[0-9]+ matched=[0-9]+ would_trim=[01]$/ || /^Agent fixture framed tokens verified: cold=[01] markers=[67] auto_bos=[01] auto_eos=0$/' \
    > "$phase_report"
capture_status=("${PIPESTATUS[@]}")
set -e
printf 'GOBAL_ACTUAL_NATIVE_CAPTURE instrument_exit=%s filter_exit=%s adb_logcat_exit=%s\n' "${instrument_status[0]}" "${capture_status[2]}" "${capture_status[0]}"
cat "$phase_report"
verify_offline_shell
[[ "${instrument_status[*]}" == "0 0 0" && "${capture_status[*]}" == "0 0 0" ]]
grep -Fx 'OK (1 test)' "$report"
grep -Fx 'INSTRUMENTATION_CODE: -1' "$report"
if grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|Short Msg:|INSTRUMENTATION_STATUS: gobal_native_timing=' "$report"; then exit 1; fi
for stage in plan_progress_regression_verified_no_device host_self_tree_rejected 'cpu_profile guest_available=4 requested_threads=4 expected_effective_threads=2' pinned_local_model_loaded native_exact_token_boundaries_verified 'passive_catalog_visible_initial=true' 'native_exact_divergent_probe rejected_without_prefill=true' 'native_exact_role_probe rejected_without_prefill=true' imported_gobal_model_loop_real_external_toggle_verified; do
  test "$(grep -Fxc "INSTRUMENTATION_STATUS: gobal_agent_fixture=$stage" "$report")" = 1
  grep -Fx "INSTRUMENTATION_STATUS: gobal_agent_fixture=$stage" "$report"
done
python3 - "$report" "$phase_report" <<'PY'
import re, sys
from pathlib import Path

prefix = "INSTRUMENTATION_STATUS: gobal_agent_fixture="
rows = [x[len(prefix):] for x in Path(sys.argv[1]).read_text().splitlines() if x.startswith(prefix)]
prompts, replies, appends, generations = {}, {}, {}, {}
actions, watchdog, outcomes, overflow_probes, compact_counts, passive_catalogs, plan_fences = [], [], [], [], [], [], []
def unique(table, key, value):
    if key in table:
        sys.exit("Duplicate Agent turn marker")
    table[key] = value

for row in rows:
    p = re.fullmatch(r"brain_turn=(\d+) prompt_chars=(\d+) message_count=(\d+) prompt_bytes=(\d+) context=4096 max_tokens=128 grammar=compact", row)
    a = re.fullmatch(r"append_turn=(\d+) previous_prompt_chars=(\d+) previous_raw_chars=(\d+) prefix_chars=(\d+) prompt_chars=(\d+)", row)
    r = re.fullmatch(r"brain_turn=(\d+) action=([a-z_]+) raw_chars=(\d+) clean_chars=(\d+)", row)
    g = re.fullmatch(r"brain_turn=(\d+) generation_ms=(\d+) generation_ok=true", row)
    w = re.fullmatch(r"agent_watchdog_fired=false joined=true total_ms=(\d+)", row)
    o = re.fullmatch(r"outcome=DONE turns=(\d+) approvals=1 verified_actions=1 initial_unchecked=true final_evidence=true", row)
    probe = re.fullmatch(r"native_exact_overflow_probe tokens=(\d+) rejected_without_reply=true", row)
    compaction = re.fullmatch(r"initial_prompt_compaction historical_tokens=(\d+) same_catalog_legacy_tokens=(\d+) compact_tokens=(\d+) saved_tokens=(\d+) historical_chars=(\d+) legacy_chars=(\d+) compact_chars=(\d+)", row)
    passive = re.fullmatch(r"passive_catalog_observed rows=([12]) approved=false launched=false", row)
    plan_fence = re.fullmatch(r"plan_fence decision=(ADOPT|DUPLICATE|STOP) proposals=(\d+) fresh_screen=(true|false)", row)
    if p:
        n, chars, messages, size = map(int, p.groups())
        if not (0 < chars <= 7500 and chars <= size <= min(22500, 3 * chars) and messages >= 2):
            sys.exit("Agent prompt exceeded exact bounds")
        unique(prompts, n, chars)
    elif a:
        n, prev, raw, pre, chars = map(int, a.groups())
        unique(appends, n, (prev, raw, pre, chars))
    elif r:
        n, action, raw, clean = r.groups()
        if not 0 < int(clean) <= int(raw):
            sys.exit("Invalid native reply counts")
        unique(replies, int(n), int(raw))
        actions.append(action)
    elif g:
        n, ms = map(int, g.groups())
        unique(generations, n, ms)
    elif w:
        watchdog.append(int(w.group(1)))
    elif o:
        outcomes.append(int(o.group(1)))
    elif probe:
        overflow_probes.append(int(probe.group(1)))
    elif compaction:
        compact_counts.append(tuple(map(int, compaction.groups())))
    elif passive:
        passive_catalogs.append(int(passive.group(1)))
    elif plan_fence:
        decision, proposed, fresh = plan_fence.groups()
        if decision == "STOP" or not 1 <= int(proposed) <= 3 or ("open_app" in actions and fresh != "true"):
            sys.exit("Plan-only transition exceeded no-progress bound or lost current screen")
        plan_fences.append((decision, int(proposed), fresh))
    elif "rejected=" in row or row.startswith("brain_stop ") or row.startswith("fixture_denial=") or row.startswith("fixture_gate_refused="):
        sys.exit("Model or strict tool boundary rejected the attempted sequence")
# Protocol success is not a scripted trajectory: check only necessary actual
# task outcomes and one physical effect. Additional genuine read/plan calls may occur.
if len(outcomes) != 1 or not 4 <= outcomes[0] <= 16 or len(watchdog) != 1 or not 0 < watchdog[0] <= 300000:
    sys.exit("Missing exact completed bounded task")
if len(overflow_probes) != 1 or overflow_probes[0] <= 3904:
    sys.exit("Missing exact native oversized-prompt rejection")
if len(compact_counts) != 1:
    sys.exit("Missing exact initial prompt token comparison")
historical, legacy, compact, saved, historical_chars, old_chars, new_chars = compact_counts[0]
if not (historical == 386 and historical_chars == 1642 and legacy > historical and old_chars > historical_chars
        and saved == legacy - compact and saved >= 32 and 0 < new_chars < old_chars):
    sys.exit("Initial prompt compaction did not match pinned baseline or same-catalog reduction")
if len(passive_catalogs) != 1:
    sys.exit("Missing authentic read-only initial catalog before approval")
n = outcomes[0]
sequence = list(range(1, n + 1))
if list(prompts) != sequence or list(replies) != sequence or list(generations) != sequence or list(appends) != sequence[1:]:
    sys.exit("Agent turn continuity or exact append proof missing")
for k in sequence[1:]:
    prev, raw, pre, chars = appends[k]
    if (prev, raw, chars) != (prompts[k-1], replies[k-1], prompts[k]) or pre != prev + raw or chars <= pre:
        sys.exit("Exact append-only counts disagree")
if (actions.count("click_node") != 1 or actions.count("open_app") != 1 or actions[-1] != "done"
        or "plan" not in actions or actions.index("plan") > actions.index("open_app")):
    sys.exit("Missing necessary model-driven choices")
if len(plan_fences) != actions.count("plan") or not plan_fences or plan_fences[0] != ("ADOPT", 1, "false"):
    sys.exit("Missing bounded actual plan transition evidence")
if sum(generations.values()) > 300000:
    sys.exit("Native cumulative generation exceeded absolute bound")
# Verify each actual native call and the inert rejected oversized probe.
# The latter occurs after the first real generation, before any valid second
# turn. It has an entry+typed rejection only, no cache change/prefill phases.
expected = ["entered", "prefill_started", "prefill_finished", "first_token_sampled", "json_closed", "loop_finished"]
turns, hits, admissions, rejections, cache_admissions, canonical_comparisons, frame_verifications, loads = [], [], [], [], [], [], [], []
current, current_hits, current_admissions, current_rejections, current_cache, current_canonical, current_frames = [], [], [], [], [], [], []
def finish():
    turns.append(current.copy()); hits.append(current_hits.copy())
    admissions.append(current_admissions.copy()); rejections.append(current_rejections.copy())
    cache_admissions.append(current_cache.copy()); canonical_comparisons.append(current_canonical.copy())
    frame_verifications.append(current_frames.copy())

for line in Path(sys.argv[2]).read_text().splitlines():
    loaded = re.fullmatch(r"Model loaded successfully \(n_ctx=(\d+), n_batch=(\d+), n_threads=(\d+), requested_kv_mode=-?\d+, effective_kv_mode=-?\d+\)", line)
    if loaded:
        loads.append(tuple(map(int, loaded.groups())))
        continue
    stage = re.fullmatch(r"JSON timing: ([a-z_]+) elapsed_ms=(\d+)", line)
    admitted = re.fullmatch(r"Agent fixture token admission: prompt_tokens=(\d+) context=4096 reserve=192 max_tokens=128", line)
    denied = re.fullmatch(r"Agent fixture tokens rejected: prompt_tokens=(\d+) context=4096 max_tokens=128", line)
    cache = re.fullmatch(r"Agent fixture cache admission: continuation=([01]) cached=(\d+) matched=(\d+) trim_required=([01])", line)
    canonical = re.fullmatch(r"Agent fixture canonical comparison: valid=([01]) cached=(\d+) matched=(\d+) would_trim=([01])", line)
    frame = re.fullmatch(r"Agent fixture framed tokens verified: cold=([01]) markers=([67]) auto_bos=([01]) auto_eos=0", line)
    if stage:
        name, elapsed = stage.group(1), int(stage.group(2))
        if name == "entered" and current:
            finish()
            current, current_hits, current_admissions, current_rejections, current_cache, current_canonical, current_frames = [], [], [], [], [], [], []
        current.append((name, elapsed))
    elif frame:
        if not current or current[-1][0] != "entered" or current_hits or current_admissions or current_rejections or current_frames:
            sys.exit("Invalid exact framed-token verification phase")
        current_frames.append(tuple(map(int, frame.groups())))
    elif admitted or denied:
        if not current or current[-1][0] != "entered" or current_hits or current_admissions or current_rejections:
            sys.exit("Invalid exact-token admission phase")
        if admitted:
            if len(current_frames) != 1:
                sys.exit("Missing exact framed-token verification preceding admission")
            count = int(admitted.group(1))
            if not 0 < count <= 3904:
                sys.exit("Native tokenizer exceeded exact reserved context")
            current_admissions.append(count)
        else:
            if current_frames:
                sys.exit("Overflow reached materialized frame verification unexpectedly")
            current_rejections.append(int(denied.group(1)))
    elif cache:
        if not current or current[-1][0] != "entered" or current_hits or len(current_admissions) != 1 or current_cache or current_rejections:
            sys.exit("Invalid exact continuation admission phase")
        current_cache.append(tuple(map(int, cache.groups())))
    elif canonical:
        if not current or current[-1][0] != "entered" or current_hits or current_rejections or len(current_cache) != 1 or current_canonical:
            sys.exit("Invalid canonical comparison phase")
        current_canonical.append(tuple(map(int, canonical.groups())))
    else:
        hit = re.fullmatch(r"KV prefix reuse: ([1-9]\d*)/([1-9]\d*) tokens cached", line)
        if not hit or not current or current[-1][0] != "entered" or len(current_admissions) != 1 or len(current_cache) != 1 or current_rejections or int(hit.group(1)) > int(hit.group(2)):
            sys.exit("Invalid native cache phase")
        current_hits.append(tuple(map(int, hit.groups())))
if current:
    finish()
if loads != [(4096, 256, 2)]:
    sys.exit("Expected one exact native load with effective two inference threads")
if len(turns) != n + 1 or [x[0] for x in turns[1]] != ["entered"] or hits[1] or admissions[1] or cache_admissions[1] or canonical_comparisons[1] or frame_verifications[1] or rejections[1] != overflow_probes:
    sys.exit("Oversized native probe reached unexpected phase or emitted no typed rejection")
for table in (turns, hits, admissions, rejections, cache_admissions, canonical_comparisons, frame_verifications):
    del table[1]
if any(rejections) or any(len(x) != 1 for x in admissions) or admissions[0] != [compact] or hits[0] or any(len(x) != 1 for x in hits[1:]):
    sys.exit("Missing exact tokenizer admission or unique native cache reuse")
for k, turn in enumerate(turns, 1):
    if [name for name, _ in turn] != expected or any(a[1] > b[1] for a,b in zip(turn,turn[1:])):
        sys.exit("Native phase order or monotonicity invalid")
    phase = dict(turn)
    prefill = phase["prefill_finished"] - phase["prefill_started"]
    token_count = admissions[k-1][0]
    cached, total = hits[k-1][0] if k > 1 else (0, token_count)
    if total != token_count:
        sys.exit("Cache and exact tokenizer counts disagree")
    frames = frame_verifications[k-1]
    if (len(frames) != 1 or (k == 1 and frames[0] not in [(1, 7, 0), (1, 7, 1)])
            or (k > 1 and frames[0] != (0, 6, 0))):
        sys.exit("Exact role-marker positions or BOS accounting not verified")
    expected_cache = (0, 0, 0, 0) if k == 1 else (1, cached, cached, 0)
    if cache_admissions[k-1] != [expected_cache]:
        sys.exit("Exact native continuation did not preserve all decoded tokens without trim")
    if k == 1 and canonical_comparisons[k-1]:
        sys.exit("Unexpected cold canonical comparison")
    if k > 1:
        if len(canonical_comparisons[k-1]) != 1:
            sys.exit("Missing read-only canonical comparison")
        valid, canonical_cached, canonical_match, would_trim = canonical_comparisons[k-1][0]
        if valid != 1 or canonical_cached != cached or not 0 <= canonical_match <= cached or would_trim != int(canonical_match < cached):
            sys.exit("Invalid canonical comparison counts")
        print(f"GOBAL_CANONICAL_COMPARISON call={k} cached={cached} canonical_match={canonical_match} would_trim={would_trim}")
    # A large *new* observation may legitimately exceed half the total.
    # Require reuse of at least half the previous admitted prompt; for the
    # first valid call after overflow require >=90% of its prior prompt.
    if k > 1 and cached * 2 < admissions[k-2][0]:
        sys.exit("Warm Agent turn did not materially reuse previous prefix")
    if k == 2 and cached * 10 < admissions[0][0] * 9:
        sys.exit("Rejected oversized probe did not preserve previous native prefix")
    print(f"GOBAL_ACTUAL_NATIVE call={k} prefill_ms={prefill} cached_tokens={cached} total_prompt_tokens={total}")
print(f"GOBAL_ACTUAL_CPU effective_native_threads=2 compact_saved_tokens={saved}")
print(f"GOBAL_ACTUAL_EXACT_TOKENS overflow_tokens={overflow_probes[0]} no_prefill=true preserved_prefix=true native_partial_rewind=false")
print(f"GOBAL_ACTUAL_APPEND_ONLY verified_turns={n} total_ms={watchdog[0]} one_exact_synthetic_toggle=true")
PY
