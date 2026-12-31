#!/usr/bin/env bash
set -euo pipefail
# Hosted disposable API31 x86_64 visual fixture only. No user device, model, release,
# external package fixture or network is allowed.
[[ "${GITHUB_ACTIONS:-}" == true && "${AGENT_REVIEW_DISPOSABLE_EMULATOR:-}" == true ]]
[[ "$#" == 0 ]]
: "${RUNNER_TEMP:?}" "${SMOKE_APK:?}" "${SMOKE_TEST_APK:?}" "${AGENT_REVIEW_SIGNER_SHA256:?}"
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
[[ "$AGENT_REVIEW_SIGNER_SHA256" =~ ^[a-f0-9]{64}$ ]]
pkg=com.silentexec.android.debug
test_pkg="$pkg.test"
instrumentation="$test_pkg/androidx.test.runner.AndroidJUnitRunner"
[[ -f "$SMOKE_APK" && ! -L "$SMOKE_APK" && -f "$SMOKE_TEST_APK" && ! -L "$SMOKE_TEST_APK" ]]
# Validate each actual APK against the independent, job-local debug certificate,
# official successful apksigner report, exact manifest package, no embedded
# model, and the sole synthetic launcher in the test APK.
python3 - "$build_tools/apksigner" "$apkanalyzer" "$AGENT_REVIEW_SIGNER_SHA256" "$SMOKE_APK" "$SMOKE_TEST_APK" <<'PY'
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile
from pathlib import PurePosixPath

signer, analyzer, expected, app, test = sys.argv[1:]
ns = "{http://schemas.android.com/apk/res/android}"
app_pkg = "com.silentexec.android.debug"
def require(ok, label):
    if not ok:
        raise SystemExit("AGENT_REVIEW_APK_VERIFY " + label)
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
        require(not launchers, "test_apk_no_launcher")
        instruments = root.findall("instrumentation")
        require(len(instruments) == 1 and
                instruments[0].get(ns + "name") == "androidx.test.runner.AndroidJUnitRunner" and
                instruments[0].get(ns + "targetPackage") == app_pkg, "instrumentation")
    else:
        require(not root.findall("instrumentation"), "host_no_instrumentation")
    print("AGENT_REVIEW_APK_VERIFY " + ("test" if test_apk else "host") + " PASS")
check_apk(app, app_pkg, False)
check_apk(test, app_pkg + ".test", True)
PY
# A fresh guest must not contain either package. Never overwrite any app.
for target in "$pkg" "$test_pkg"; do
    if adb shell pm path "$target" | grep -q '^package:'; then
        echo 'Unexpected existing debug package' >&2; exit 1
    fi
done
# Android 12 WindowManagerShellCommand#printInitialDisplayDensity prints
# the override row only when initialDensity != baseDensity. Parse exact
# raw canonical records, no arbitrary grep/CR stripping or raw log output.
density_probe() {
    python3 - "$adb_bin" "$serial" "$1" "$2" <<'PY'
import re
import subprocess
import sys

adb, serial, stage, original = sys.argv[1:]
physical_re = re.compile(rb"Physical density: ([1-9][0-9]{0,9})")
override_re = re.compile(rb"Override density: ([1-9][0-9]{0,9})")

def parse(raw):
    if not 0 < len(raw) <= 256:
        return None, None, "size_or_empty"
    if raw.endswith(b"\r\n"):
        rows = raw[:-2].split(b"\r\n")
    elif raw.endswith(b"\n"):
        rows = raw[:-1].split(b"\n")
    else:
        return None, None, "missing_termination"
    if any(not row or any(b < 32 or b > 126 for b in row) for row in rows):
        return None, None, "invalid_bytes"
    if len(rows) not in (1, 2):
        return None, None, "record_count"
    physical = physical_re.fullmatch(rows[0])
    if physical is None or not 1 <= int(physical.group(1)) <= 2**31 - 1:
        return None, None, "invalid_physical"
    initial = int(physical.group(1))
    if len(rows) == 1:
        return initial, initial, "physical_only"
    override = override_re.fullmatch(rows[1])
    if override is None or not 1 <= int(override.group(1)) <= 2**31 - 1:
        return None, None, "invalid_override"
    base = int(override.group(1))
    if initial == base:
        return None, None, "redundant_override"
    return initial, base, "physical_and_override"

def accepts(raw, stage, original=None):
    initial, effective, shape = parse(raw)
    if initial is None: return False, None, shape
    if stage == "baseline":
        return shape == "physical_only", initial, shape
    if stage == "restore":
        return shape == "physical_only" and initial == original, initial, shape
    return initial == original and effective == 160, initial, shape

if stage == "self_test":
    positives = [
        (b"Physical density: 160\n", "effective", 160),
        (b"Physical density: 420\nOverride density: 160\n", "effective", 420),
        (b"Physical density: 240\r\nOverride density: 160\r\n", "effective", 240),
        (b"Physical density: 420\n", "baseline", None),
        (b"Physical density: 420\r\n", "restore", 420),
    ]
    negatives = [
        (b"Physical density: 420\n", "effective", 420),
        (b"Physical density: 420\nOverride density: 160\n", "restore", 420),
        (b"Physical density: 420\nOverride density: 160\n", "baseline", None),
        (b"Physical density: 160\nOverride density: 160\n", "effective", 160),
        (b"Physical density: 420\nOverride density: 160\n", "effective", 240),
        (b"Physical density: 420\nOverride density: 180\n", "effective", 420),
        (b"Physical density: 0420\nOverride density: 160\n", "effective", 420),
        (b"Physical density: 2147483648\nOverride density: 160\n", "effective", 420),
        (b"Physical density: 0\nOverride density: 160\n", "effective", 0),
        (b"Physical density:\t160\n", "effective", 160),
        (b"Physical density: 1\r60\n", "effective", 160),
        (b"Physical density: 420\r\nOverride density: 160\n", "effective", 420),
        (b"Physical density: 160\n\n", "effective", 160),
        (b"Physical density: 160", "effective", 160),
        (b"Physical density: 420\nOverride density: 160\nOverride density: 160\n", "effective", 420),
        (b"Override density: 160\n", "effective", 420),
        (b"", "effective", 420),
    ]
    if not all(accepts(*x)[0] for x in positives) or any(accepts(*x)[0] for x in negatives):
        raise SystemExit("AGENT_REVIEW_DENSITY parser_self_test=FAIL")
    print("AGENT_REVIEW_DENSITY parser_self_test=PASS positive=5 negative=17", file=sys.stderr)
    raise SystemExit(0)
if serial != "emulator-5554" or stage not in ("baseline", "effective", "restore"):
    raise SystemExit("AGENT_REVIEW_DENSITY unexpected_scope")
if stage == "baseline":
    if original != "none": raise SystemExit("AGENT_REVIEW_DENSITY unexpected_baseline")
    expected = None
else:
    if not re.fullmatch(r"[1-9][0-9]{0,9}", original) or not 1 <= int(original) <= 2**31 - 1:
        raise SystemExit("AGENT_REVIEW_DENSITY invalid_original")
    expected = int(original)
try:
    result = subprocess.run([adb, "-s", serial, "shell", "wm", "density"], capture_output=True, timeout=10)
except (OSError, subprocess.TimeoutExpired):
    result = None
if result is None or result.returncode != 0 or result.stderr:
    print(f"AGENT_REVIEW_DENSITY stage={stage} result=FAIL shape=command_failed", file=sys.stderr)
    raise SystemExit(1)
ok, initial, shape = accepts(result.stdout, stage, expected)
print(f"AGENT_REVIEW_DENSITY stage={stage} result={'PASS' if ok else 'FAIL'} shape={shape}", file=sys.stderr)
if not ok: raise SystemExit(1)
if stage == "baseline": print(initial)
PY
}
density_probe self_test none
# Fresh disposable guest only. Preserve original display/scale semantics.
old_size="$(adb shell wm size | tr -d '\r')"
old_density="$(density_probe baseline none)"
old_font="$(read_setting system font_scale)"
[[ "$old_size" =~ ^Physical\ size:\ [0-9]+x[0-9]+$ ]]
[[ "$old_density" =~ ^[1-9][0-9]{0,9}$ ]]
[[ "$old_font" == null || "$old_font" == 1.0 ]]
artifact="$RUNNER_TEMP/agent-review-visual-artifact"
[[ ! -e "$artifact" ]]
mkdir -m 700 "$artifact"
installed_app=false
installed_test=false
owned_app=false
owned_test=false
display_changed=false
font_changed=false
restore_setting() {
    [[ "$1" == secure && ( "$2" == enabled_accessibility_services || "$2" == accessibility_enabled ) ||
       "$1" == system && "$2" == font_scale ]] || return 1
    if [[ "$3" == null ]]; then adb shell settings delete "$1" "$2" >/dev/null
    elif [[ -z "$3" ]]; then adb shell "settings put $1 $2 ''" >/dev/null
    else adb shell settings put "$1" "$2" "$3" >/dev/null
    fi
}
cleanup() {
    local status=$?
    if [[ "$owned_app" == true ]]; then
        adb shell am force-stop "$pkg" >/dev/null || status=1
        adb shell pm clear "$pkg" | tr -d '\r' | grep -Fx Success >/dev/null || status=1
    fi
    if [[ "$installed_test" == true && "$owned_test" == true ]]; then adb uninstall "$test_pkg" >/dev/null || status=1; fi
    if [[ "$installed_app" == true && "$owned_app" == true ]]; then adb uninstall "$pkg" >/dev/null || status=1; fi
    if [[ "$display_changed" == true ]]; then
        adb shell wm size reset >/dev/null || status=1
        adb shell wm density reset >/dev/null || status=1
        [[ "$(adb shell wm size | tr -d '\r')" == "$old_size" ]] || status=1
        density_probe restore "$old_density" || status=1
    fi
    if [[ "$font_changed" == true ]]; then
        restore_setting system font_scale "$old_font" || status=1
        [[ "$(read_setting system font_scale)" == "$old_font" ]] || status=1
    fi
    restore_setting secure enabled_accessibility_services "$old_services" || status=1
    restore_setting secure accessibility_enabled "$old_enabled" || status=1
    [[ "$(read_setting secure enabled_accessibility_services)" == "$old_services" ]] || status=1
    [[ "$(read_setting secure accessibility_enabled)" == "$old_enabled" ]] || status=1
    rm -f "$RUNNER_TEMP/agent-review-events.txt" "$RUNNER_TEMP/agent-review-instrumentation.txt" || status=1
    # Never retain a partial matrix in the job-owned artifact directory.
    # Remove only the exact enumerated synthetic outputs; no recursive
    # deletion and no unknown files admitted for upload.
    if (( status != 0 )) && [[ -d "$artifact" && ! -L "$artifact" ]]; then
        local language theme scale part
        for language in en ar; do
            for theme in light dark; do
                for scale in 100 200; do
                    for part in top identity current state; do
                        rm -f -- "$artifact/agent-review-$language-$theme-$scale-$part.png" || status=1
                    done
                done
            done
        done
        rm -f -- "$artifact/manifest.json" || status=1
        rmdir -- "$artifact" || status=1
    fi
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
display_changed=true
adb shell wm size 360x640
adb shell wm density 160
adb shell wm size | tr -d '\r' | grep -Fx 'Override size: 360x640'
density_probe effective "$old_density"
font_changed=true
for locale in en ar; do
    for theme in light dark; do
        for scale in 100 200; do
            if [[ "$scale" == 100 ]]; then font=1.0; else font=2.0; fi
            adb shell am force-stop "$pkg"
            adb shell pm clear "$pkg" | tr -d '\r' | grep -Fx Success
            adb shell settings put system font_scale "$font"
            [[ "$(read_setting system font_scale)" == "$font" ]]
            offline
            [[ "$(read_setting secure enabled_accessibility_services)" == "$old_services" ]]
            [[ "$(read_setting secure accessibility_enabled)" == "$old_enabled" ]]
            adb logcat -b events -c
            report="$RUNNER_TEMP/agent-review-instrumentation.txt"
            timeout 150 "$adb_bin" -s "$serial" shell am instrument -w -r \
                -e agentControlReviewVisualFixture true -e reviewLocale "$locale" -e reviewTheme "$theme" -e reviewScale "$scale" \
                -e class 'com.silentexec.android.AgentControlReviewVisualFixtureTest#actualAgentReviewVisualMatrixCase' \
                "$instrumentation" | tr -d '\r' | tee "$report"
            grep -Fx 'OK (1 test)' "$report"
            grep -Fx 'INSTRUMENTATION_CODE: -1' "$report"
            if grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|Short Msg:' "$report"; then exit 1; fi
            [[ "$(grep -Fxc 'INSTRUMENTATION_STATUS_CODE: 0' "$report")" == 1 ]]
            for phase in actual_review_screenshots actual_reject_no_action actual_cancel_no_action actual_navigation_invalidates_preview; do
                [[ "$(grep -Fxc "INSTRUMENTATION_STATUS: agent_review_fixture=$phase" "$report")" == 1 ]]
            done
            # Actual captured creation events must prove a host Activity and
            # no foreign Activity. Reuse the strict API31 brief schema.
            event="$RUNNER_TEMP/agent-review-events.txt"
            timeout 15 "$adb_bin" -s "$serial" logcat -b events -d -v brief wm_create_activity:V am_create_activity:V '*:S' > "$event"
            python3 - "$event" <<'PY'
import re
import sys
from pathlib import Path
header = "--------- beginning of events"
brief = re.compile(r"I/wm_create_activity\( *([1-9][0-9]{0,9})\): \[([^\[\]\r\n]*)\]")
integer = re.compile(r"-?(?:0|[1-9][0-9]{0,9})")
host = "com.silentexec.android.debug/com.silentexec.android.ui.MainActivity"

class Rejected(Exception):
    def __init__(self, category, count):
        self.category = category
        self.count = min(count, 1024)

def check(data):
    count = 0
    if not 0 < len(data) <= 1048576 or not data.endswith(b"\n") or any(b != 10 and not 32 <= b <= 126 for b in data):
        raise Rejected("invalid_bytes", count)
    seen_header = False
    for line in data.decode("ascii")[:-1].split("\n"):
        if line == header and not seen_header and count == 0:
            seen_header = True
            continue
        match = brief.fullmatch(line)
        if match is None or not 1 <= int(match.group(1)) <= 2**31 - 1:
            raise Rejected("invalid_record", count)
        fields = match.group(2).split(",")
        # Exactly the original host-only predicate, split for diagnosis.
        # No component/User/field value or raw record is ever reported.
        if len(fields) != 8:
            raise Rejected("field_count_invalid", count)
        if fields[0] != "0":
            raise Rejected("user_invalid", count)
        if fields[3] != host:
            raise Rejected("component_not_host", count)
        for idx in (0, 1, 2, 7):
            val = fields[idx]
            if integer.fullmatch(val) is None or not -(2**31) <= int(val) < 2**31:
                raise Rejected("invalid_integer", count)
        if int(fields[2]) < 0 or any(f != f.strip() or '"' in f or "\\" in f for f in fields[4:7]):
            raise Rejected("invalid_field", count)
        count += 1
        if count > 1024:
            raise Rejected("count_limit", count)
    if count == 0:
        raise Rejected("missing_host", 0)
    return count

def line(component=host, user="0", strings="NULL,NULL,NULL"):
    return f"I/wm_create_activity(  701): [{user},123,42,{component},{strings},268435456]\n".encode("ascii")
if check((header + "\n").encode("ascii") + line()) != 1 or check(line() + line()) != 2:
    raise SystemExit("AGENT_REVIEW_CREATION_EVENT diagnostic_self_test=FAIL")
samples = [
    (line(strings="NULL,NULL"), "field_count_invalid", 0),
    (line(strings="NULL,NULL,NULL,NULL"), "field_count_invalid", 0),
    (line(user="10"), "user_invalid", 0),
    (line() + line(user="10"), "user_invalid", 1),
    (line(component="example.foreign/.Activity"), "component_not_host", 0),
    (line() + line(component="example.foreign/.Activity"), "component_not_host", 1),
    (line().replace(b"  701", b"0"), "invalid_record", 0),
    (line().replace(b"\n", b"\r\n"), "invalid_bytes", 0),
    (line().replace(b",123,", b",bad,"), "invalid_integer", 0),
    (line(strings="NULL, NULL,NULL"), "invalid_field", 0),
    ((header + "\n").encode("ascii"), "missing_host", 0),
]
for sample, category, count in samples:
    try:
        check(sample)
    except Rejected as exc:
        if exc.category == category and exc.count == count:
            continue
    raise SystemExit("AGENT_REVIEW_CREATION_EVENT diagnostic_self_test=FAIL")
print("AGENT_REVIEW_CREATION_EVENT diagnostic_self_test=PASS positive=2 negative=11")
try:
    with Path(sys.argv[1]).open("rb") as f:
        count = check(f.read(1048577))
except Rejected as exc:
    print(f"AGENT_REVIEW_CREATION_EVENT result=FAIL category={exc.category} "
          f"validated_records={exc.count} host_seen={1 if exc.count else 0}", file=sys.stderr)
    raise SystemExit(1)
except OSError:
    print("AGENT_REVIEW_CREATION_EVENT result=FAIL category=unavailable validated_records=0 host_seen=0", file=sys.stderr)
    raise SystemExit(1)
print(f"AGENT_REVIEW_CREATION_EVENT result=PASS category=host_only validated_records={count} host_seen=1")
PY
            for part in top identity current state; do
                name="agent-review-$locale-$theme-$scale-$part.png"
                [[ ! -e "$artifact/$name" ]]
                timeout 15 "$adb_bin" -s "$serial" exec-out run-as "$pkg" cat "files/$name" > "$artifact/$name"
                [[ -s "$artifact/$name" && ! -L "$artifact/$name" ]]
            done
            offline
            [[ "$(read_setting secure enabled_accessibility_services)" == "$old_services" ]]
            [[ "$(read_setting secure accessibility_enabled)" == "$old_enabled" ]]
            printf 'AGENT_REVIEW_VISUAL_CASE_PASS locale=%s theme=%s font=%s\n' "$locale" "$theme" "$scale"
        done
    done
done
# Exact synthetic screenshots only. Validate PNG structure, CRC, dimensions,
# bounded decompression and pixel variation; no raw screenshots in logs.
python3 - "$artifact" <<'PY'
from pathlib import Path
import hashlib, json, struct, sys, zlib
root = Path(sys.argv[1])
expected = {f"agent-review-{language}-{theme}-{scale}-{part}.png" for language in ("en", "ar")
            for theme in ("light", "dark") for scale in ("100", "200") for part in ("top", "identity", "current", "state")}
if {p.name for p in root.iterdir()} != expected:
    raise SystemExit("AGENT_REVIEW_PNG unexpected_files")
manifest = []
for name in sorted(expected):
    path = root / name
    if path.is_symlink() or not path.is_file(): raise SystemExit("AGENT_REVIEW_PNG invalid_path")
    data = path.read_bytes()
    if not 1024 <= len(data) <= 2_000_000 or data[:8] != b"\x89PNG\r\n\x1a\n":
        raise SystemExit("AGENT_REVIEW_PNG invalid_header")
    offset = 8
    idat = bytearray()
    header = None
    ended = False
    while offset < len(data):
        if offset + 12 > len(data): raise SystemExit("AGENT_REVIEW_PNG truncated_chunk")
        length, kind = struct.unpack_from(">I4s", data, offset)
        end = offset + 12 + length
        if end > len(data): raise SystemExit("AGENT_REVIEW_PNG chunk_length")
        body = data[offset + 8:offset + 8 + length]
        crc, = struct.unpack_from(">I", data, offset + 8 + length)
        if zlib.crc32(kind + body) & 0xffffffff != crc: raise SystemExit("AGENT_REVIEW_PNG chunk_crc")
        if kind == b"IHDR":
            if header is not None or offset != 8 or length != 13: raise SystemExit("AGENT_REVIEW_PNG ihdr")
            header = struct.unpack(">IIBBBBB", body)
        elif kind == b"IDAT":
            if header is None or ended: raise SystemExit("AGENT_REVIEW_PNG idat_order")
            idat += body
        elif kind == b"IEND":
            if length != 0 or end != len(data): raise SystemExit("AGENT_REVIEW_PNG iend")
            ended = True
        elif not kind[0] & 32:
            raise SystemExit("AGENT_REVIEW_PNG unexpected_critical_chunk")
        offset = end
    if not ended or header is None or not idat:
        raise SystemExit("AGENT_REVIEW_PNG incomplete")
    width, height, depth, color, compression, filtering, interlace = header
    if (width, height, depth, compression, filtering, interlace) != (360, 640, 8, 0, 0, 0) or color not in (2, 6):
        raise SystemExit("AGENT_REVIEW_PNG dimensions_or_format")
    channels = 3 if color == 2 else 4
    stride = width * channels
    bound = (stride + 1) * height
    decoder = zlib.decompressobj()
    raw = decoder.decompress(idat, bound + 1)
    if len(raw) != bound or not decoder.eof or decoder.unused_data or decoder.unconsumed_tail:
        raise SystemExit("AGENT_REVIEW_PNG decompression_bound")
    # Reconstruct actual pixels to reject a blank/near-empty capture.
    prev = bytearray(stride)
    colors = set()
    for y in range(height):
        start = y * (stride + 1)
        f = raw[start]
        row = bytearray(raw[start + 1:start + 1 + stride])
        if f > 4: raise SystemExit("AGENT_REVIEW_PNG filter")
        for i in range(stride):
            a = row[i-channels] if i >= channels else 0
            b = prev[i]
            c = prev[i-channels] if i >= channels else 0
            if f == 1: p = a
            elif f == 2: p = b
            elif f == 3: p = (a+b)//2
            elif f == 4:
                q = a+b-c
                pa,pb,pc = abs(q-a),abs(q-b),abs(q-c)
                p = a if pa <= pb and pa <= pc else b if pb <= pc else c
            else: p = 0
            row[i] = (row[i] + p) & 255
        if len(colors) < 256:
            for i in range(0, stride, channels):
                colors.add(bytes(row[i:i+3]))
                if len(colors) >= 256: break
        prev = row
    if len(colors) < 16: raise SystemExit("AGENT_REVIEW_PNG near_blank")
    manifest.append({"file":name, "bytes":len(data), "sha256":hashlib.sha256(data).hexdigest(),
                     "width":width, "height":height})
(root / "manifest.json").write_text(json.dumps({"screenshots":manifest}, indent=2) + "\n")
print("AGENT_REVIEW_VISUAL_ARTIFACT_OK screenshots=32")
PY
echo 'AGENT_REVIEW_VISUAL_MATRIX_PASS cases=8'
