#!/usr/bin/env bash
# Isolated, explicitly authorized hosted emulator only. Does not boot an emulator,
# build an APK, run a model download on the owner's device, or create a Git ref.
# Requires existing debug+androidTest installation, single emulator serial and
# verified air-gapped app. Start with an empty disposable debug profile.
set -euo pipefail
: "${ANDROID_HOME:?Android SDK required}"
: "${RUNNER_TEMP:?Hosted runner temporary directory required}"
[[ "${SILENTEXEC_EXACT_QWEN_FIXTURE:-}" == 1 && "${SILENTEXEC_RC39_APP_SELECTION_ONLY:-0}" == 1 ]]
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
host_file="$RUNNER_TEMP/rc39-app-selection-qwen35-2b-fixture.gguf"
report="$RUNNER_TEMP/rc39-app-selection-qwen35-2b-fixture.txt"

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
# Dedicated read-only synthetic selection only; no legacy verifier or agent fallback.
phase_report="$RUNNER_TEMP/rc39-app-selection-native-phases.txt"
guest_cpus="$(adb shell cat /proc/cpuinfo | awk '/^processor[[:space:]]*:/ {n++} END{print n+0}')"
guest_online="$(adb shell cat /sys/devices/system/cpu/online | tr -d '\r\n')"
test "$guest_cpus" = 4
[[ "$guest_online" == '0-3' || "$guest_online" == '0,1,2,3' ]]
timeout 15 "$adb_bin" -s emulator-5554 logcat -b main -c >/dev/null
set +e
timeout 540 "$adb_bin" -s emulator-5554 shell am instrument -w -r \
  -e rc39LocalAppSelection true -e goBalFourCpuFixture true -e genericAgentModelSha256 "$sha" \
  -e class "com.silentexec.android.exec.Rc39LocalAppSelectionFixtureTest#qualifyReadOnlyAppSelection" "$runner" \
  2>/dev/null | tr -d '\r' > "$report"
instrument_status=("${PIPESTATUS[@]}")
  timeout 15 "$adb_bin" -s emulator-5554 logcat -b main -d -v raw -s SilentExecLlama:I '*:S' 2>/dev/null \
    | tr -d '\r' | awk '/^JSON timing: (entered|prefill_started|prefill_finished|first_token_sampled|json_closed|loop_finished|cancelled) elapsed_ms=[0-9]+$/ || /^KV prefix reuse: [1-9][0-9]*\/[1-9][0-9]* tokens cached$/ || /^Agent fixture token admission: prompt_tokens=[1-9][0-9]* context=4096 reserve=192 max_tokens=128$/ || /^Agent fixture tokens rejected: prompt_tokens=[1-9][0-9]* context=4096 max_tokens=128$/ || /^Model loaded successfully \(n_ctx=[0-9]+, n_batch=[0-9]+, n_threads=[0-9]+, requested_kv_mode=-?[0-9]+, effective_kv_mode=-?[0-9]+\)$/ || /^Agent fixture cache admission: continuation=[01] cached=[0-9]+ matched=[0-9]+ trim_required=[01]$/ || /^Agent fixture canonical comparison: valid=[01] cached=[0-9]+ matched=[0-9]+ would_trim=[01]$/ || /^Agent fixture framed tokens verified: cold=[01] markers=[67] auto_bos=[01] auto_eos=0$/' \
      > "$phase_report"

capture_status=("${PIPESTATUS[@]}")
set -e
printf 'APP_SELECTION_CAPTURE instrument_exit=%s filter_exit=%s adb_logcat_exit=%s\n' "${instrument_status[0]}" "${capture_status[2]}" "${capture_status[0]}"
cat "$phase_report"
verify_offline_shell
python3 - "$report" "$phase_report" "${instrument_status[*]}" "${capture_status[*]}" <<'PY'
import re,sys
from pathlib import Path
lines=Path(sys.argv[1]).read_text().splitlines()
native=Path(sys.argv[2]).read_text().splitlines()
prefix="INSTRUMENTATION_STATUS: rc39_app_selection="
rows=[line[len(prefix):] for line in lines if line.startswith(prefix)]
id_pattern=r"(preflight|c[1-6])"
stage=re.compile(r"stage id="+id_pattern+r" name=(load_begin|load_returned|owner_verified)")
begin=re.compile(r"count_begin id=(c[1-6])")
count=re.compile(r"count_result id=(c[1-6]) tokens=([0-9]+)")
ready=re.compile(r"all_preflight max_tokens=([0-9]+) no_generation=true")
start=re.compile(r"case_start id=(c[1-6]) generation=([1-9][0-9]*) tokens=([1-9][0-9]*)")
result=re.compile(r"case_result id=(c[1-6]) class=(invalid|selected|abstain) exact=(true|false) generation_ms=([0-9]+)")
reset=re.compile(r"reset id="+id_pattern+r" generation=([0-9]+) joined=(true|false) within_bound=(true|false) elapsed_ms=([0-9]+)")
summary=re.compile(r"selection_summary cases=([0-9]+) positive=([0-9]+) abstain=([0-9]+) total_ms=([0-9]+)")
fixed={"strict_parser_regression_verified","pinned_model_identity_verified","synthetic_selection_only_no_device_actions"}
patterns=(stage,begin,count,ready,start,result,reset,summary)
for row in rows:
    if row in fixed or (len(row)<=200 and any(p.fullmatch(row) for p in patterns)):
        print("APP_SELECTION "+row)
if sys.argv[3:]!=["0 0","0 0 0"] or "OK (1 test)" not in lines or "INSTRUMENTATION_CODE: -1" not in lines:
    sys.exit("Selection instrumentation/native capture failed; examine redacted stage markers")
if any("FAILURES!!!" in l or "INSTRUMENTATION_FAILED" in l or "Short Msg:" in l or l.startswith(("INSTRUMENTATION_STATUS: gobal_terminal_verifier=","INSTRUMENTATION_STATUS: gobal_agent_fixture=","INSTRUMENTATION_STATUS: gobal_native_timing=")) for l in lines):
    sys.exit("Failed or unrelated test")
i=0
def take_exact(expected):
    global i
    if i>=len(rows) or rows[i]!=expected: sys.exit("Missing ordered selection proof marker")
    i+=1
def take(p):
    global i
    match=p.fullmatch(rows[i]) if i<len(rows) else None
    if not match: sys.exit("Missing shaped selection proof marker")
    i+=1
    return match
def entered(case):
    for name in ("load_begin","load_returned","owner_verified"):
        take_exact("stage id="+case+" name="+name)
def counted(case):
    take_exact("count_begin id="+case)
    c=take(count)
    if c[1]!=case or not 0<int(c[2])<=256: sys.exit("Exact token gate failed")
    return int(c[2])
order=["c5","c2","c3","c6","c1","c4"]
take_exact("strict_parser_regression_verified")
take_exact("pinned_model_identity_verified")
entered("preflight")
counts=[counted(case) for case in order]
p=take(reset)
if p[1]!="preflight" or int(p[2])<=0 or p.groups()[2:4]!=("true","true") or int(p[5])>60000:
    sys.exit("Preflight cold owner cleanup invalid")
last_generation=int(p[2])
if int(take(ready)[1])!=max(counts): sys.exit("Preflight counts inconsistent")
for k,case in enumerate(order):
    entered(case)
    if counted(case)!=counts[k]: sys.exit("Cold count drift")
    a=take(start)
    b=take(result)
    r=take(reset)
    expected="abstain" if case in {"c5","c6"} else "selected"
    if not (a[1]==b[1]==r[1]==case and int(a[2])>last_generation and int(a[3])==counts[k] and
        b[2]==expected and b[3]=="true" and int(b[4])<=int(r[5])<=60000 and int(r[2])==int(a[2]) and r.groups()[2:4]==("true","true")):
        sys.exit("Selection, ownership or bound failed")
    last_generation=int(a[2])
m=take(summary)
if m.groups()[:3]!=("6","4","2") or int(m[4])>480000: sys.exit("Selection summary invalid")
take_exact("synthetic_selection_only_no_device_actions")
if i!=len(rows): sys.exit("Unexpected selection markers")
# Native independent proof: seven cold loads, first count-only, six exact generation calls.
calls=[]
current=None
for line in native:
    if re.fullmatch(r"Model loaded successfully \(n_ctx=4096, n_batch=256, n_threads=2, requested_kv_mode=-?[0-9]+, effective_kv_mode=-?[0-9]+\)",line):
        if current is not None: calls.append(current)
        current=[]
    elif current is None: sys.exit("Unexpected native event before cold load")
    else: current.append(line)
if current is not None: calls.append(current)
if len(calls)!=7 or calls[0]: sys.exit("Preflight must be native count-only with no generation")
for k,call in enumerate(calls[1:]):
    stages=[]; admitted=[]; frames=[]; caches=[]
    for line in call:
        t=re.fullmatch(r"JSON timing: ([a-z_]+) elapsed_ms=([0-9]+)",line)
        f=re.fullmatch(r"Agent fixture framed tokens verified: cold=1 markers=7 auto_bos=[01] auto_eos=0",line)
        a=re.fullmatch(r"Agent fixture token admission: prompt_tokens=([0-9]+) context=4096 reserve=192 max_tokens=128",line)
        if t: stages.append((t[1],int(t[2])))
        elif f: frames.append(line)
        elif a: admitted.append(int(a[1]))
        elif line=="Agent fixture cache admission: continuation=0 cached=0 matched=0 trim_required=0": caches.append(line)
        else: sys.exit("Unexpected native state")
    if [x[0] for x in stages]!=["entered","prefill_started","prefill_finished","first_token_sampled","json_closed","loop_finished"] or any(a[1]>b[1] for a,b in zip(stages,stages[1:])) or stages[-1][1]>60000:
        sys.exit("Incomplete native generation stages")
    if len(frames)!=1 or len(caches)!=1 or admitted!=[counts[k]]: sys.exit("Cold exact native admission missing")
print("APP_SELECTION 6_locked_cold_synthetic_cases_verified_no_device_actions")
PY
