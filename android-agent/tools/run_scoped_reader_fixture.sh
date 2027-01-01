#!/usr/bin/env bash
set -euo pipefail
# Hosted disposable API31 x86_64 guest only. No user device, model, release,
# external package fixture or network is allowed.
[[ "${GITHUB_ACTIONS:-}" == true && "${SCOPED_READER_DISPOSABLE_EMULATOR:-}" == true ]]
[[ "$#" == 0 ]]
: "${RUNNER_TEMP:?}" "${SMOKE_APK:?}" "${SMOKE_TEST_APK:?}" "${SCOPED_READER_SIGNER_SHA256:?}"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
adb_bin="$sdk/platform-tools/adb"
build_tools="$(find "$sdk/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
apkanalyzer="$sdk/cmdline-tools/latest/bin/apkanalyzer"
if [[ ! -x "$apkanalyzer" ]]; then
    apkanalyzer="$(find "$sdk/cmdline-tools" -type f -path '*/bin/apkanalyzer' -print | sort -V | tail -n 1)"
fi
[[ -x "$apkanalyzer" && -x "$build_tools/apksigner" ]]
serial=emulator-5554
adb() { assert_owned_emulator || return 1; "$adb_bin" -s "$serial" "$@"; }
read_setting() { adb shell settings get "$1" "$2" | tr -d '\r'; }
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
[[ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" == 31 ]]
[[ "$(adb shell getprop ro.product.cpu.abi | tr -d '\r')" == x86_64 ]]
[[ "$(adb shell getprop sys.boot_completed | tr -d '\r')" == 1 ]]
offline() {
    local airplane mobile wifi default_network
    airplane="$(read_setting global airplane_mode_on)" || return 1
    mobile="$(read_setting global mobile_data)" || return 1
    [[ "$airplane" == 1 && "$mobile" == 0 ]] || return 1
    wifi="$(read_setting global wifi_on)" || return 1
    [[ "$wifi" == 0 || "$wifi" == 3 ]] || return 1
    adb shell cmd wifi status | tr -d '\r' | grep -Eix 'Wi-?fi is disabled' || return 1
    default_network="$(adb shell dumpsys connectivity | tr -d '\r')" || return 1
    [[ "$(grep -Ec '^[[:space:]]*Active default network:[[:space:]]*(none|null)[[:space:]]*$' <<< "$default_network")" == 1 ]] || return 1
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
[[ "$SCOPED_READER_SIGNER_SHA256" =~ ^[a-f0-9]{64}$ ]]
pkg=com.silentexec.android.debug
test_pkg="$pkg.test"
alpha=com.silentexec.fixture.scopedreader.alpha
beta=com.silentexec.fixture.scopedreader.beta
fixture="$RUNNER_TEMP/scoped-reader-fixtures"
instrumentation="$test_pkg/androidx.test.runner.AndroidJUnitRunner"
[[ -f "$SMOKE_APK" && ! -L "$SMOKE_APK" && -f "$SMOKE_TEST_APK" && ! -L "$SMOKE_TEST_APK" ]]
# Build and verify two small job-owned, permission-free target APKs.
bash "$(dirname "$0")/build_scoped_reader_fixture_apks.sh" "$fixture"
# Verify every signed APK and exact manifest package before any install.
python3 - "$build_tools/apksigner" "$apkanalyzer" "$build_tools/aapt2" "$SCOPED_READER_SIGNER_SHA256" \
    "$SMOKE_APK" "$SMOKE_TEST_APK" "$fixture/alpha.apk" "$fixture/beta.apk" <<'PY'
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile
from pathlib import PurePosixPath

signer, analyzer, aapt2, expected, app, test, alpha, beta = sys.argv[1:]
ns = "{http://schemas.android.com/apk/res/android}"
app_pkg = "com.silentexec.android.debug"
target_packages = {"com.silentexec.fixture.scopedreader.alpha", "com.silentexec.fixture.scopedreader.beta"}
def require(ok, label):
    if not ok:
        raise SystemExit("SCOPED_READER_APK_VERIFY " + label)
def run(args):
    result = subprocess.run(args, capture_output=True, text=True, timeout=45)
    require(result.returncode == 0 and len(result.stdout) <= 262144, "tool_failed")
    return result.stdout
pattern = re.compile(
    r"(?:Signer (?:#1|\(minSdkVersion=[0-9]+(?: \(dev release=true\))?, "
    r"maxSdkVersion=[0-9]+\))|V2 Signer:|V3\.0 Signer:|"
    r"V3\.0 Signer: \(minSdkVersion=[0-9]+, maxSdkVersion=[0-9]+\))"
    r" certificate SHA-256 digest: ([0-9a-fA-F]{64})")
def check_apk(apk, package, role):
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
        if role == "target":
            require("classes.dex" in names and sum(x.endswith(".dex") for x in names) == 1,
                    "unexpected_target_dex")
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
    if role == "test":
        require(not launchers, "unexpected_test_launcher")
        instruments = root.findall("instrumentation")
        require(len(instruments) == 1 and
                instruments[0].get(ns + "name") == "androidx.test.runner.AndroidJUnitRunner" and
                instruments[0].get(ns + "targetPackage") == app_pkg, "instrumentation")
    elif role == "target":
        require(package in target_packages and not root.findall("instrumentation"), "target_package")
        require(run([aapt2, "dump", "permissions", apk]).strip().splitlines() == [f"package: {package}"],
                "target_permissions")
        require(application.get(ns + "allowBackup") == "false" and
                application.get(ns + "usesCleartextTraffic") == "false", "target_manifest_safety")
        components = [element for element in application if element.tag in
                      ("activity", "activity-alias", "provider", "service", "receiver")]
        require(len(components) == 1 and len(launchers) == 1, "target_components")
        tag, name, exported, actions, categories = launchers[0]
        if name and name.startswith("."):
            name = package + name
        require((tag, name, exported, actions, categories) == (
            "activity", package + ".ScopedFixtureActivity", "true",
            {"android.intent.action.MAIN"}, {"android.intent.category.LAUNCHER"}), "target_launcher")
        require(0 < __import__("os").stat(apk).st_size <= 2 * 1024 * 1024, "target_apk_size")
    else:
        require(not root.findall("instrumentation") and
                len(launchers) == 1 and launchers[0][0] == "activity" and
                launchers[0][1] == "com.silentexec.android.ui.MainActivity" and
                launchers[0][2] == "true", "host_launcher")
    print("SCOPED_READER_APK_VERIFY " + role + " PASS")
check_apk(app, app_pkg, "host")
check_apk(test, app_pkg + ".test", "test")
check_apk(alpha, "com.silentexec.fixture.scopedreader.alpha", "target")
check_apk(beta, "com.silentexec.fixture.scopedreader.beta", "target")
PY
# A failed pm-path probe is not proof of absence. Require a successful,
# bounded and well-formed user-0 package listing (including uninstalled)
# with the framework package anchor; never write that inventory to logs.
exact_packages_absent() {
    local packages line anchors=0
    assert_owned_emulator || return 1
    packages="$(timeout 15 "$adb_bin" -s "$serial" shell pm list packages -u --user 0 2>/dev/null)" || return 1
    [[ "${#packages}" -gt 0 && "${#packages}" -le 262144 ]] || return 1
    while IFS= read -r line; do
        line="${line%$'\r'}"
        [[ "$line" =~ ^package:[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)*$ ]] || return 1
        case "$line" in
            package:android) anchors=$((anchors + 1)) ;;
            "package:$pkg"|"package:$test_pkg"|"package:$alpha"|"package:$beta") return 1 ;;
        esac
    done <<< "$packages"
    [[ "$anchors" == 1 ]]
}
if ! exact_packages_absent; then
    echo 'Fresh guest package absence not proved' >&2; exit 1
fi
installed_app=false
installed_test=false
owned_app=false
owned_test=false
owned_alpha=false
owned_beta=false
started=false
restore_setting() {
    [[ "$1" == secure && ( "$2" == enabled_accessibility_services || "$2" == accessibility_enabled ) ]] || return 1
    if [[ "$3" == null ]]; then adb shell settings delete "$1" "$2" >/dev/null
    elif [[ -z "$3" ]]; then adb shell "settings put $1 $2 ''" >/dev/null
    else adb shell settings put "$1" "$2" "$3" >/dev/null
    fi
}
cleanup() {
    local status=$?
    local restored_services restored_enabled
    # Remove only the exact disposable capture, even on parser failure.
    rm -f "$RUNNER_TEMP/scoped-reader-activity-events.txt" "$RUNNER_TEMP/scoped-reader-instrumentation.txt" || status=1
    if [[ "$started" == true && "$owned_app" == true ]]; then
        adb shell am force-stop "$pkg" >/dev/null || status=1
        adb shell pm clear "$pkg" | tr -d '\r' | grep -Fx Success >/dev/null || status=1
    fi
    if [[ "$owned_beta" == true ]]; then adb uninstall "$beta" >/dev/null || status=1; fi
    if [[ "$owned_alpha" == true ]]; then adb uninstall "$alpha" >/dev/null || status=1; fi
    if [[ "$installed_test" == true && "$owned_test" == true ]]; then adb uninstall "$test_pkg" >/dev/null || status=1; fi
    if [[ "$installed_app" == true && "$owned_app" == true ]]; then adb uninstall "$pkg" >/dev/null || status=1; fi
    restore_setting secure enabled_accessibility_services "$old_services" || status=1
    restore_setting secure accessibility_enabled "$old_enabled" || status=1
    restored_services="$(read_setting secure enabled_accessibility_services)" || status=1
    restored_enabled="$(read_setting secure accessibility_enabled)" || status=1
    [[ "$restored_services" == "$old_services" ]] || status=1
    [[ "$restored_enabled" == "$old_enabled" ]] || status=1
    exact_packages_absent || status=1
    offline || status=1
    if [[ "$status" == 0 ]]; then echo 'SCOPED_READER_EXACT_CLEANUP_PASS'; fi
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
# API31's package manager defaults to replacement, even without -r.
# -R disallows replacement; each successful fresh install of the exact
# preverified APK is owned immediately, before installed-byte verification.
# verify_installed still gates every later action.
assert_owned_emulator
timeout 120 "$adb_bin" -s "$serial" install -R --no-streaming "$SMOKE_APK"
installed_app=true
owned_app=true
verify_installed "$pkg" "$SMOKE_APK"
assert_owned_emulator
timeout 120 "$adb_bin" -s "$serial" install -R -t --no-streaming "$SMOKE_TEST_APK"
installed_test=true
owned_test=true
verify_installed "$test_pkg" "$SMOKE_TEST_APK"
assert_owned_emulator
timeout 120 "$adb_bin" -s "$serial" install -R --no-streaming "$fixture/alpha.apk"
owned_alpha=true
verify_installed "$alpha" "$fixture/alpha.apk"
assert_owned_emulator
timeout 120 "$adb_bin" -s "$serial" install -R --no-streaming "$fixture/beta.apk"
owned_beta=true
verify_installed "$beta" "$fixture/beta.apk"
adb shell pm list instrumentation | tr -d '\r' | grep -Fx "instrumentation:$instrumentation (target=$pkg)"
adb shell pm clear "$pkg" | tr -d '\r' | grep -Fx Success
offline
# Capture only fresh disposable guest activity creation events, never dump
# private logs. Host creation event is mandatory (no empty-log false pass).
adb logcat -b events -c
started=true
report="$RUNNER_TEMP/scoped-reader-instrumentation.txt"
assert_owned_emulator
timeout 150 "$adb_bin" -s "$serial" shell am instrument -w -r \
  -e scopedReaderFixture true -e foregroundProductFixture true -e scopedReaderSigner "$SCOPED_READER_SIGNER_SHA256" \
  -e class 'com.silentexec.android.StrictForegroundProductFixtureTest#actualConsentCaptureReturnStopAndCompetingAdmission' \
  "$instrumentation" | tr -d '\r' | tee "$report"
grep -Fx 'OK (1 test)' "$report"
grep -Fx 'INSTRUMENTATION_CODE: -1' "$report"
if grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|Short Msg:' "$report"; then exit 1; fi
for phase in actual_service_connected actual_product_repeat_1_visible_review_start_and_admission_denied actual_product_repeat_1_count_only_return_closed actual_product_repeat_2_visible_review_start_and_admission_denied actual_product_repeat_2_count_only_return_closed actual_product_repeat_3_visible_review_start_and_admission_denied actual_product_repeat_3_count_only_return_closed actual_product_stop_before_switch_no_result actual_product_early_wrong_target_return_no_result actual_product_read_only_state_unchanged; do
    [[ "$(grep -Fxc "INSTRUMENTATION_STATUS: scoped_reader_fixture=$phase" "$report")" == 1 ]]
done
[[ "$(grep -c '^INSTRUMENTATION_STATUS: scoped_reader_fixture=' "$report")" == 10 ]]
[[ "$(grep -Fxc 'INSTRUMENTATION_STATUS_CODE: 0' "$report")" == 1 ]]
events="$RUNNER_TEMP/scoped-reader-activity-events.txt"
assert_owned_emulator
timeout 15 "$adb_bin" -s "$serial" logcat -b events -d -v brief wm_create_activity:V am_create_activity:V '*:S' > "$events"
# Android 12 r1 EventLogTags.logtags tag 30005:
# (User int, Token int, Task ID int, Component Name string, Action string,
#  MIME Type string, URI string, Flags int). ActivityRecord.logStartActivity
# emits shortComponentName = intent.getComponent().flattenToShortString().
# Exact AOSP r1 schema blob 40b80f75c814b8ba76e5f3a82b0b4baac3e96379.
# Require exact host, alpha, alpha, alpha, beta creations (one fresh owned
# setup per actual switch), distinct event tokens, no extra/foreign creation.
# Unknown/malformed records fail closed. No force-stop/reuse retry.
# This is a bounded captured creation-event oracle, not proof of all possible
# foreground/resume events or behavior outside the isolated test window.
python3 - "$events" <<'PY'
import re
import sys
from pathlib import Path

host = "com.silentexec.android.debug/com.silentexec.android.ui.MainActivity"
alpha = "com.silentexec.fixture.scopedreader.alpha/.ScopedFixtureActivity"
beta = "com.silentexec.fixture.scopedreader.beta/.ScopedFixtureActivity"
expected = [host, alpha, alpha, alpha, beta]
header = "--------- beginning of events"
brief = re.compile(r"I/wm_create_activity\( *([1-9][0-9]{0,9})\): \[([^\[\]\r\n]*)\]")
integer = re.compile(r"-?(?:0|[1-9][0-9]{0,9})")

def check(data):
    if not 0 < len(data) <= 1048576 or not data.endswith(b"\n"):
        raise ValueError("event_buffer_size_or_termination")
    decoded = data.decode("utf-8", errors="strict")
    if any(byte != 10 and not 32 <= byte <= 126 for byte in data):
        raise ValueError("non_ascii_or_control_event_byte")
    count = 0
    seen_tokens = set()
    seen_header = False
    for line in decoded[:-1].split("\n"):
        if line == header and not seen_header and count == 0:
            seen_header = True
            continue
        match = brief.fullmatch(line)
        if match is None or not 1 <= int(match.group(1)) <= 2**31 - 1:
            raise ValueError("unknown_or_malformed_creation_event")
        fields = match.group(2).split(",")
        if len(fields) != 8:
            raise ValueError("unexpected_creation_event_field_count")
        if any(any(ord(ch) < 32 or ord(ch) == 127 for ch in field) for field in fields):
            raise ValueError("malformed_creation_event_field")
        for idx in (0, 1, 2, 7):
            field = fields[idx]
            if integer.fullmatch(field) is None or not -(2**31) <= int(field) < 2**31:
                raise ValueError("malformed_creation_event_integer")
        if fields[0] != "0" or int(fields[2]) < 0:
            raise ValueError("unexpected_guest_user_or_task")
        token = int(fields[1])
        if token in seen_tokens:
            raise ValueError("duplicate_creation_token")
        seen_tokens.add(token)
        if count >= len(expected) or fields[3] != expected[count]:
            raise ValueError("unexpected_creation_sequence")
        if any(field != field.strip() or '"' in field or "\\" in field for field in fields[4:7]):
            raise ValueError("ambiguous_creation_event_string")
        count += 1
    if count != len(expected):
        raise ValueError("missing_exact_creation")
    return count

def line(component=host, user="0", token="123", task="42", flags="268435456"):
    return f"I/wm_create_activity(  701): [{user},{token},{task},{component},NULL,NULL,NULL,{flags}]\n"

suffix = line(alpha, token="124") + line(alpha, token="125") + line(alpha, token="126") + line(beta, token="127")
valid = line() + suffix
assert check((header + "\n" + valid).encode("ascii")) == 5
assert check(valid.encode("ascii")) == 5
assert check((line(token="-7") + suffix).replace("  701", "2147483647").encode("ascii")) == 5
denied = [
    "", header + "\n", valid.rstrip("\n"), line(), line() + line(alpha),
    line(alpha) + line() + line(beta), line() + line(beta) + line(alpha),
    line() + line(alpha, token="124") + line(alpha, token="125") + line(beta, token="127"),
    line() + line(alpha, token="124") + line(beta, token="125") + line(alpha, token="126") + line(alpha, token="127"),
    line() + line(alpha, token="124") + line(alpha, token="124") + line(alpha, token="126") + line(beta, token="127"),
    valid + line(alpha), valid + line(), valid + line("com.example.foreign/.Main"),
    line("com.example.foreign/.Main") + suffix,
    line().replace("wm_create_activity", "am_create_activity") + suffix,
    line().replace("NULL,NULL,NULL", "NULL,NULL") + suffix,
    line().replace("NULL,NULL,NULL", "NULL,a,b,NULL") + suffix,
    line().replace("NULL,NULL,NULL", "NULL,[a],NULL") + suffix,
    line(user="10") + suffix, line(token="2147483648") + suffix,
    line(task="-1") + suffix, line(flags="bad") + suffix,
    valid + "unknown event\n", line() + header + "\n" + suffix,
    valid.replace("  701", "2147483648"), valid.replace("  701", "\t701"),
    valid.replace("\n", "\r\n"), valid.replace("\n", "\v\n"),
    valid.replace("\n", "\u2028"), valid.replace("\n", "\x00\n"),
    valid + "\n",
]
for sample in [s.encode("utf-8") for s in denied] + [b"\xff\n"]:
    try:
        check(sample)
    except ValueError:
        continue
    raise SystemExit("SCOPED_READER_CREATION_EVENT parser_self_test_failed")
try:
    with Path(sys.argv[1]).open("rb") as capture:
        count = check(capture.read(1048577))
except (ValueError, UnicodeError, OSError) as exc:
    print("SCOPED_READER_CREATION_EVENT result=FAIL type=" + type(exc).__name__, file=sys.stderr)
    raise SystemExit(1)
print(f"SCOPED_READER_CREATION_EVENT parser_self_test=PASS denied={len(denied) + 1} exact_count={count} result=PASS")
PY
rm -f "$events"
echo 'SCOPED_READER_EXACT_TEST_SETUP_CREATIONS'
offline
[[ "$(read_setting secure enabled_accessibility_services)" == "$old_services" ]]
[[ "$(read_setting secure accessibility_enabled)" == "$old_enabled" ]]
echo 'STRICT_FOREGROUND_PRODUCT_REPEATABILITY_PASS'
