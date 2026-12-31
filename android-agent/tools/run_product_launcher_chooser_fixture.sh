#!/usr/bin/env bash
set -euo pipefail
# Hosted disposable API31 x86_64 guest only. No user device, model, release,
# external package fixture or network is allowed.
[[ "${GITHUB_ACTIONS:-}" == true && "${PRODUCT_CHOOSER_DISPOSABLE_EMULATOR:-}" == true ]]
[[ "$#" == 1 ]]
mode="$1"
[[ "$mode" == scrollDiagnostic ]]
: "${RUNNER_TEMP:?}" "${SMOKE_APK:?}" "${SMOKE_TEST_APK:?}" "${PRODUCT_CHOOSER_SIGNER_SHA256:?}"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
adb_bin="$sdk/platform-tools/adb"
build_tools="$(find "$sdk/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
apkanalyzer="$sdk/cmdline-tools/latest/bin/apkanalyzer"
if [[ ! -x "$apkanalyzer" ]]; then
    apkanalyzer="$(find "$sdk/cmdline-tools" -type f -path '*/bin/apkanalyzer' -print | sort -V | tail -n 1)"
fi
[[ -x "$apkanalyzer" && -x "$build_tools/apksigner" ]]
serial=emulator-5554
adb() { "$adb_bin" -s "$serial" "$@"; }
read_setting() { adb shell settings get "$1" "$2" | tr -d '\r'; }
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
[[ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" == 31 ]]
[[ "$(adb shell getprop ro.product.cpu.abi | tr -d '\r')" == x86_64 ]]
[[ "$(adb shell getprop sys.boot_completed | tr -d '\r')" == 1 ]]
offline() {
    [[ "$(read_setting global airplane_mode_on)" == 1 ]]
    [[ "$(read_setting global mobile_data)" == 0 ]]
    local wifi default_network
    wifi="$(read_setting global wifi_on)"
    [[ "$wifi" == 0 || "$wifi" == 3 ]]
    adb shell cmd wifi status | tr -d '\r' | grep -Eix 'Wi-?fi is disabled'
    default_network="$(adb shell dumpsys connectivity | tr -d '\r')"
    [[ "$(grep -Ec '^[[:space:]]*Active default network:[[:space:]]*(none|null)[[:space:]]*$' <<< "$default_network")" == 1 ]]
    [[ "$(grep -Ec '^[[:space:]]*Active default network:' <<< "$default_network")" == 1 ]]
}
offline
old_services="$(read_setting secure enabled_accessibility_services)"
old_enabled="$(read_setting secure accessibility_enabled)"
[[ "$old_services" == null || -z "$old_services" ]]
[[ "$old_enabled" == null || "$old_enabled" == 0 ]]
guest_available="$(adb shell cat /proc/meminfo | awk '/^MemAvailable:/ {print $2}' | tr -d '\r')"
guest_kib="$(adb shell df -k /data | tr -d '\r' | awk 'END {print $4}')"
[[ "$guest_available" =~ ^[0-9]+$ && "$guest_kib" =~ ^[0-9]+$ ]]
[[ "$guest_available" -ge 1048576 && "$guest_kib" -ge 2097152 ]]
[[ "$PRODUCT_CHOOSER_SIGNER_SHA256" =~ ^[a-f0-9]{64}$ ]]
pkg=com.silentexec.android.debug
test_pkg="$pkg.test"
fixture_class=com.silentexec.android.ProductChooserFixtureActivity
instrumentation="$test_pkg/androidx.test.runner.AndroidJUnitRunner"
[[ -f "$SMOKE_APK" && ! -L "$SMOKE_APK" && -f "$SMOKE_TEST_APK" && ! -L "$SMOKE_TEST_APK" ]]
# Validate each actual APK against the independent, job-local debug certificate,
# official successful apksigner report, exact manifest package, no embedded
# model, and the sole synthetic launcher in the test APK.
python3 - "$build_tools/apksigner" "$apkanalyzer" "$PRODUCT_CHOOSER_SIGNER_SHA256" "$SMOKE_APK" "$SMOKE_TEST_APK" <<'PY'
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile
from pathlib import PurePosixPath

signer, analyzer, expected, app, test = sys.argv[1:]
ns = "{http://schemas.android.com/apk/res/android}"
app_pkg = "com.silentexec.android.debug"
fixture = "com.silentexec.android.ProductChooserFixtureActivity"
def require(ok, label):
    if not ok:
        raise SystemExit("PRODUCT_CHOOSER_APK_VERIFY " + label)
def run(args):
    result = subprocess.run(args, capture_output=True, text=True, timeout=45)
    require(result.returncode == 0 and len(result.stdout) <= 262144, "tool_failed")
    return result.stdout
pattern = re.compile(
    r"(?:Signer (?:#1|\(minSdkVersion=[0-9]+(?: \(dev release=true\))?, "
    r"maxSdkVersion=[0-9]+\))|V2 Signer:|V3\.0 Signer:|"
    r"V3\.0 Signer: \(minSdkVersion=[0-9]+, maxSdkVersion=[0-9]+\))"
    r" certificate SHA-256 digest: ([0-9a-fA-F]{64})")
def check_apk(apk, package, test_apk):
    report = run([signer, "verify", "--verbose", "--print-certs", apk])
    lines = report.splitlines()
    require(lines.count("Verifies") == 1, "missing_verifies")
    require([x.strip() for x in lines if x.strip().startswith("Number of signers")] ==
            ["Number of signers: 1"], "signer_count")
    rows = [x.strip() for x in lines if "certificate SHA-256 digest" in x]
    require(1 <= len(rows) <= 8, "signer_rows")
    for row in rows:
        match = pattern.fullmatch(row)
        require(match is not None and match.group(1).lower() == expected, "signer_mismatch_or_schema")
    with zipfile.ZipFile(apk) as archive:
        names = archive.namelist()
        require(len(names) == len(set(names)), "duplicate_zip_entry")
        require(not any(PurePosixPath(x).suffix.lower() in (".gguf", ".litertlm")
                        for x in names), "embedded_model")
    root = ET.fromstring(run([analyzer, "manifest", "print", apk]))
    require(root.tag == "manifest" and root.get("package") == package, "package")
    application = root.find("application")
    require(application is not None, "application")
    launchers = []
    for component in application:
        if component.tag not in ("activity", "activity-alias"):
            continue
        for intent in component.findall("intent-filter"):
            actions = {x.get(ns + "name") for x in intent.findall("action")}
            categories = {x.get(ns + "name") for x in intent.findall("category")}
            if "android.intent.action.MAIN" in actions and "android.intent.category.LAUNCHER" in categories:
                launchers.append((component.tag, component.get(ns + "name"),
                                  component.get(ns + "exported"), actions, categories))
    if test_apk:
        require(len(launchers) == 1 and launchers[0] == (
            "activity", fixture, "true", {"android.intent.action.MAIN"},
            {"android.intent.category.LAUNCHER"}), "synthetic_launcher")
        require(sum(x.get(ns + "name") == fixture for x in application) == 1, "fixture_duplicate")
        require([x.get(ns + "label") for x in application if x.get(ns + "name") == fixture] ==
                ["SilentExec chooser fixture accessibility test"], "fixture_long_label")
        instruments = root.findall("instrumentation")
        require(len(instruments) == 1 and
                instruments[0].get(ns + "name") == "androidx.test.runner.AndroidJUnitRunner" and
                instruments[0].get(ns + "targetPackage") == app_pkg, "instrumentation")
    else:
        require(not root.findall("instrumentation") and
                all(x.get(ns + "name") != fixture for x in application), "fixture_in_host")
    print("PRODUCT_CHOOSER_APK_VERIFY " + ("test" if test_apk else "host") + " PASS")
check_apk(app, app_pkg, False)
check_apk(test, app_pkg + ".test", True)
PY
# A fresh guest must not contain either package. Never overwrite any app.
for target in "$pkg" "$test_pkg"; do
    if adb shell pm path "$target" | grep -q '^package:'; then
        echo 'Unexpected existing debug package' >&2; exit 1
    fi
done
installed_app=false
installed_test=false
owned_app=false
owned_test=false
started=false
display_changed=false
old_size=
old_density=
old_font=
restore_review_display() {
    local status=0
    [[ "$display_changed" == true ]] || return 0
    adb shell wm size reset >/dev/null || status=1
    adb shell wm density reset >/dev/null || status=1
    if [[ "$old_font" == null ]]; then
        adb shell settings delete system font_scale >/dev/null || status=1
    else
        adb shell settings put system font_scale "$old_font" >/dev/null || status=1
    fi
    [[ "$(adb shell wm size | tr -d '\r')" == "$old_size" ]] || status=1
    [[ "$(adb shell wm density | tr -d '\r')" == "$old_density" ]] || status=1
    [[ "$(read_setting system font_scale)" == "$old_font" ]] || status=1
    printf 'PRODUCT_CHOOSER_REVIEW_DISPLAY_RESTORE result=%s\n' "$(if (( status == 0 )); then echo PASS; else echo FAIL; fi)"
    return "$status"
}
restore_setting() {
    [[ "$1" == secure && ( "$2" == enabled_accessibility_services || "$2" == accessibility_enabled ) ]] || return 1
    if [[ "$3" == null ]]; then adb shell settings delete "$1" "$2" >/dev/null
    elif [[ -z "$3" ]]; then adb shell "settings put $1 $2 ''" >/dev/null
    else adb shell settings put "$1" "$2" "$3" >/dev/null
    fi
}
cleanup() {
    local status=$?
    # Remove only the exact disposable capture, even on parser failure.
    rm -f "$RUNNER_TEMP/product-chooser-activity-events.txt" || status=1
    if [[ "$started" == true && "$owned_app" == true ]]; then
        adb shell am force-stop "$pkg" >/dev/null || status=1
        adb shell pm clear "$pkg" | tr -d '\r' | grep -Fx Success >/dev/null || status=1
    fi
    if [[ "$installed_test" == true && "$owned_test" == true ]]; then adb uninstall "$test_pkg" >/dev/null || status=1; fi
    if [[ "$installed_app" == true && "$owned_app" == true ]]; then adb uninstall "$pkg" >/dev/null || status=1; fi
    restore_setting secure enabled_accessibility_services "$old_services" || status=1
    restore_setting secure accessibility_enabled "$old_enabled" || status=1
    [[ "$(read_setting secure enabled_accessibility_services)" == "$old_services" ]] || status=1
    [[ "$(read_setting secure accessibility_enabled)" == "$old_enabled" ]] || status=1
    restore_review_display || status=1
    offline || status=1
    trap - EXIT
    exit "$status"
}
trap cleanup EXIT
verify_installed() {
    local target="$1" apk="$2" installed_path host_sha guest_sha
    installed_path="$(adb shell pm path "$target" | tr -d '\r')"
    [[ "$installed_path" =~ ^package:/data/app/[^[:space:]]+/base\.apk$ ]]
    host_sha="$(sha256sum "$apk" | cut -d ' ' -f 1)"
    guest_sha="$(adb shell sha256sum "${installed_path#package:}" | tr -d '\r' | cut -d ' ' -f 1)"
    [[ "$host_sha" =~ ^[0-9a-f]{64}$ && "$guest_sha" == "$host_sha" ]]
}
timeout 120 "$adb_bin" -s "$serial" install --no-streaming "$SMOKE_APK"
installed_app=true
verify_installed "$pkg" "$SMOKE_APK"
owned_app=true
timeout 120 "$adb_bin" -s "$serial" install -t --no-streaming "$SMOKE_TEST_APK"
installed_test=true
verify_installed "$test_pkg" "$SMOKE_TEST_APK"
owned_test=true
adb shell pm list instrumentation | tr -d '\r' | grep -Fx "instrumentation:$instrumentation (target=$pkg)"
adb shell pm clear "$pkg" | tr -d '\r' | grep -Fx Success
if [[ "$mode" == review200 ]]; then
    old_size="$(adb shell wm size | tr -d '\r')"
    old_density="$(adb shell wm density | tr -d '\r')"
    old_font="$(read_setting system font_scale)"
    # Fresh disposable display only, exact physical-only baseline.
    [[ "$old_size" =~ ^Physical\ size:\ [1-9][0-9]{0,4}x[1-9][0-9]{0,4}$ ]]
    [[ "$old_density" =~ ^Physical\ density:\ [1-9][0-9]{0,3}$ ]]
    [[ "$old_font" == null || "$old_font" =~ ^[0-9]{1,2}(\.[0-9]{1,6})?$ ]]
    display_changed=true
    adb shell wm size 360x640 >/dev/null
    adb shell wm density 160 >/dev/null
    adb shell settings put system font_scale 2.0 >/dev/null
    current_size="$(adb shell wm size | tr -d '\r')"
    current_density="$(adb shell wm density | tr -d '\r')"
    [[ "$current_size" == "Physical size: 360x640" ||
        "$current_size" == "$old_size"$'\nOverride size: 360x640' ]]
    [[ "$current_density" == "Physical density: 160" ||
        "$current_density" == "$old_density"$'\nOverride density: 160' ]]
    [[ "$(read_setting system font_scale)" == 2.0 ]]
    echo 'PRODUCT_CHOOSER_REVIEW_DISPLAY_200_CONFIGURED'
fi
offline
# Capture only fresh disposable guest activity creation events, never dump
# private logs. Host creation event is mandatory (no empty-log false pass).
adb logcat -b events -c
started=true
report="$RUNNER_TEMP/product-chooser-instrumentation.txt"
timeout 360 "$adb_bin" -s "$serial" shell am instrument -w -r \
  -e productLauncherChooserFixture true \
  -e productOpenMode "$mode" \
  -e class 'com.silentexec.android.ProductLauncherDraftChooserFixtureTest#actualVisibleChooserStagesOnlyAndRotationRevokes' \
  "$instrumentation" | tr -d '\r' | tee "$report"
grep -Fx 'OK (1 test)' "$report"
grep -Fx 'INSTRUMENTATION_CODE: -1' "$report"
if grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|Short Msg:' "$report"; then exit 1; fi
phases=(actual_automation_registration_preflight actual_first_scroll_diagnostic_no_dispatch)
for phase in "${phases[@]}"; do
    [[ "$(grep -Fxc "INSTRUMENTATION_STATUS: product_chooser_fixture=$phase" "$report")" == 1 ]]
done
[[ "$(grep -Ec '^INSTRUMENTATION_STATUS: product_chooser_fixture=' "$report")" == "${#phases[@]}" ]]
[[ "$(grep -Fxc 'INSTRUMENTATION_STATUS_CODE: 0' "$report")" == 1 ]]
# Diagnostic result only: exactly three bounded redacted snapshots, no
# raw node content, bounds, package names, IDs or arbitrary values admitted.
python3 - "$report" <<'PY'
import re
import sys
from pathlib import Path

base = {"root_owned", "monitor_same", "idle", "generation"}
geometry = {
    "list_class_count", "list_eligible_count", "list_owner", "list_window",
    "list_enabled", "list_visible", "list_scrollable", "list_forward", "list_backward",
    "list_nonempty", "list_within_root", "collection_rows", "direct_children",
    "visible_index_count", "first_row_visible", "last_row_visible",
    "target_exact_count", "target_visible_count", "target_owner", "target_window",
    "target_parent_list", "target_parent_exact_list", "target_checkable", "target_enabled",
    "target_nonempty", "target_parent_contains", "target_root_contains", "target_original_contained",
}
refresh = {"root_refreshed", "list_refreshed", "same_root", "same_list", "exact_idle"}
action = {"decision", "root_at_action", "attempted", "forward_return", "settled_after_true", "generation_advanced"}
numbers = {"generation", "list_class_count", "list_eligible_count", "collection_rows", "direct_children",
           "visible_index_count", "target_exact_count", "target_visible_count"}
decisions = {"target_ambiguous_no_touch", "row_already_contained_no_touch", "original_list_unavailable",
             "row_became_contained_no_touch", "identity_or_deadline_blocked", "one_original_forward_action"}
prefix = "INSTRUMENTATION_STATUS: product_chooser_scroll_diagnostic="
path = Path(sys.argv[1])
try:
    raw = path.read_bytes()
    if len(raw) > 1048576:
        raise ValueError()
    lines = [line[len(prefix):] for line in raw.decode("utf-8", errors="strict").splitlines()
             if line.startswith(prefix)]
    if len(lines) != 3:
        raise ValueError()
    for stage, line in zip(("before_refresh", "after_refresh", "after_action"), lines):
        if len(line) > 4096 or not line.isascii():
            raise ValueError()
        fields = {}
        for field in line.split(";"):
            key, sep, value = field.partition("=")
            if not sep or key in fields or not re.fullmatch("[a-z_]+", key):
                raise ValueError()
            fields[key] = value
        if fields.pop("stage", None) != stage:
            raise ValueError()
        expected = base | (geometry if fields.get("root_owned") == "true" else set())
        expected |= refresh if stage == "after_refresh" else action if stage == "after_action" else set()
        if set(fields) != expected:
            raise ValueError()
        for key, value in fields.items():
            if key in numbers:
                if not re.fullmatch(r"-1|0|[1-9][0-9]{0,3}", value) or not -1 <= int(value) <= 1024:
                    raise ValueError()
            elif key == "decision":
                if value not in decisions:
                    raise ValueError()
            elif value not in {"true", "false"}:
                raise ValueError()
        if stage == "after_action":
            attempted = fields["attempted"] == "true"
            if attempted != (fields["decision"] == "one_original_forward_action"):
                raise ValueError()
            if fields["forward_return"] == "true" and not attempted:
                raise ValueError()
            if fields["settled_after_true"] == "true" and fields["forward_return"] != "true":
                raise ValueError()
except (ValueError, UnicodeError, OSError):
    raise SystemExit("PRODUCT_CHOOSER_SCROLL_DIAGNOSTIC_SCHEMA_FAIL")
print("PRODUCT_CHOOSER_SCROLL_DIAGNOSTIC_SCHEMA_PASS snapshots=3")
PY
events="$RUNNER_TEMP/product-chooser-activity-events.txt"
timeout 15 "$adb_bin" -s "$serial" logcat -b events -d -v brief wm_create_activity:V am_create_activity:V '*:S' > "$events"
# Android 12 r1 EventLogTags.logtags tag 30005:
# (User int, Token int, Task ID int, Component Name string, Action string,
#  MIME Type string, URI string, Flags int). ActivityRecord.logStartActivity
# emits shortComponentName = intent.getComponent().flattenToShortString().
# Exact AOSP r1 schema blob 40b80f75c814b8ba76e5f3a82b0b4baac3e96379.
# Brief-format records must parse, including the component field, and every
# captured creation must be the host component. Unknown tags, malformed or
# ambiguous list encoding (including comma-bearing fields) fail closed.
# This is a bounded captured creation-event oracle, not proof of all possible
# foreground/resume events or behavior outside the isolated test window.
expected_targets=0
python3 - "$events" "$expected_targets" <<'PY'
import re
import sys
from pathlib import Path

host = "com.silentexec.android.debug/com.silentexec.android.ui.MainActivity"
target = "com.silentexec.android.debug.test/com.silentexec.android.ProductChooserFixtureActivity"
header = "--------- beginning of events"
brief = re.compile(r"I/wm_create_activity\( *([1-9][0-9]{0,9})\): \[([^\[\]\r\n]*)\]")
integer = re.compile(r"-?(?:0|[1-9][0-9]{0,9})")

def check(data, expected_targets=1):
    if expected_targets not in (0, 1):
        raise ValueError("invalid_target_expectation")
    if not 0 < len(data) <= 1048576 or not data.endswith(b"\n"):
        raise ValueError("event_buffer_size_or_termination")
    decoded = data.decode("utf-8", errors="strict")
    # This exact disposable host emits ASCII creation records. Do not
    # normalize CRLF, VT, tabs, Unicode separators or non-ASCII whitespace.
    if any(byte != 10 and not 32 <= byte <= 126 for byte in data):
        raise ValueError("non_ascii_or_control_event_byte")
    count = 0
    host_count = 0
    target_count = 0
    seen_header = False
    for line in decoded[:-1].split("\n"):
        if line == header and not seen_header and count == 0:
            seen_header = True
            continue
        match = brief.fullmatch(line)
        if match is None:
            raise ValueError("unknown_or_malformed_creation_event")
        if not 1 <= int(match.group(1)) <= 2**31 - 1:
            raise ValueError("malformed_creation_event_pid")
        fields = match.group(2).split(",")
        if len(fields) != 8:
            raise ValueError("unexpected_creation_event_field_count")
        # Android r1 list renderer separates fields with comma. Reject
        # control characters, ambiguous bracket/nested/quoted encodings,
        # out-of-range integer fields and non-current guest user.
        if any(any(ord(ch) < 32 or ord(ch) == 127 for ch in field) for field in fields):
            raise ValueError("malformed_creation_event_field")
        for idx in (0, 1, 2, 7):
            field = fields[idx]
            if integer.fullmatch(field) is None or not -(2**31) <= int(field) < 2**31:
                raise ValueError("malformed_creation_event_integer")
        if fields[0] != "0" or int(fields[2]) < 0:
            raise ValueError("unexpected_guest_user_or_task")
        if fields[3] == host:
            host_count += 1
        elif fields[3] == target and host_count > 0:
            target_count += 1
            if target_count > expected_targets:
                raise ValueError("unexpected_or_duplicate_target_creation")
        else:
            raise ValueError("unexpected_activity_creation")
        # Strings may be empty or the renderer's null representation.
        # Quotes or leading/trailing whitespace obscure the raw schema.
        if any(field != field.strip() or '"' in field or "\\" in field for field in fields[4:7]):
            raise ValueError("ambiguous_creation_event_string")
        count += 1
        if count > 1024:
            raise ValueError("creation_event_count_limit")
    if host_count == 0 or target_count != expected_targets:
        raise ValueError("missing_exact_host_or_target_creation")
    return host_count, target_count

def line(component=host, user="0", token="123", task="42", flags="268435456"):
    return f"I/wm_create_activity(  701): [{user},{token},{task},{component},NULL,NULL,NULL,{flags}]\n"

# A parser self-test is not actual device evidence; the fresh captured
# system-server event log is mandatory below.
assert check((header + "\n" + line() + line(target)).encode("ascii")) == (1, 1)
assert check((line() + line(token="-7") + line(target)).encode("ascii")) == (2, 1)
assert check((line() + line(target)).replace("  701", "2147483647").encode("ascii")) == (1, 1)
assert check((header + "\n" + line()).encode("ascii"), 0) == (1, 0)
for sample in (line() + line(target), line("com.example.foreign/.Main"), header + "\n"):
    try:
        check(sample.encode("ascii"), 0)
    except ValueError:
        continue
    raise SystemExit("PRODUCT_CHOOSER_CREATION_EVENT zero_target_parser_self_test_failed")
denied = [
    "", header + "\n", line().rstrip("\n"), line(),
    line(target) + line(), line() + line(target) + line(target),
    line("com.example.foreign/.Main"),
    line("com.silentexec.android.debug.test/com.silentexec.android.ProductChooserFixtureActivity"),
    line() + line("com.example.foreign/.Main"),
    line().replace("wm_create_activity", "am_create_activity"),
    line().replace("NULL,NULL,NULL", "NULL,NULL"),
    line().replace("NULL,NULL,NULL", "NULL,a,b,NULL"),
    line().replace("NULL,NULL,NULL", "NULL,[a],NULL"),
    line(user="10"), line(token="2147483648"), line(task="-1"),
    line(flags="bad"), line() + "unknown event\n",
    line() + header + "\n",
    line().replace("  701", "2147483648"),
    line().replace("  701", "9999999999"),
    line().replace("  701", "0"),
    line().replace("  701", "\t701"),
    line().replace("  701", "\u00a0701"),
    line().replace("\n", "\r\n"),
    line().replace("\n", "\v\n"),
    line().replace("\n", "\r") + line(),
    line().replace("\n", "\u2028") + line(),
    line().replace("\n", "\u2029") + line(),
    line().replace("\n", "\x85") + line(),
    line().replace("\n", "\x00\n"),
    line() + "\n",
]
# The malformed/foreign variants also face a valid target suffix so a
# parser cannot appear safe merely by rejecting a missing target.
denied_with_target = [s + line(target) for s in denied[6:]]
for sample in [s.encode("utf-8") for s in denied + denied_with_target] + [b"\xff\n"]:
    try:
        check(sample)
    except ValueError:
        continue
    raise SystemExit("PRODUCT_CHOOSER_CREATION_EVENT parser_self_test_failed")
try:
    path = Path(sys.argv[1])
    with path.open("rb") as capture:
        host_count, target_count = check(capture.read(1048577), int(sys.argv[2]))
except (ValueError, UnicodeError, OSError) as exc:
    # Never echo the input, component or URI, including exception details.
    print("PRODUCT_CHOOSER_CREATION_EVENT result=FAIL type=" + type(exc).__name__, file=sys.stderr)
    raise SystemExit(1)
print(f"PRODUCT_CHOOSER_CREATION_EVENT parser_self_test=PASS denied={len(denied) + len(denied_with_target) + 1} host_count={host_count} target_count={target_count} result=PASS")
PY
rm -f "$events"
if [[ "$expected_targets" == 1 ]]; then
    echo 'PRODUCT_CHOOSER_EXACT_SYNTHETIC_LAUNCHER_CREATED_ONCE'
else
    echo 'PRODUCT_CHOOSER_EXACT_ZERO_TARGET_CREATION'
fi
offline
[[ "$(read_setting secure enabled_accessibility_services)" == "$old_services" ]]
[[ "$(read_setting secure accessibility_enabled)" == "$old_enabled" ]]
echo 'PRODUCT_CHOOSER_FIRST_SCROLL_DIAGNOSTIC_CAPTURED_NO_DISPATCH'
