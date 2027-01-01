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
adb() {
    local rc=0
    assert_owned_emulator || return 1
    "$adb_bin" -s "$serial" "$@" || rc=$?
    assert_owned_emulator || return 1
    return "$rc"
}
read_setting() { adb shell settings get "$1" "$2" | sed 's/\r$//'; }
[[ "$(adb shell getprop ro.kernel.qemu | sed 's/\r$//')" == 1 ]]
[[ "$(adb shell getprop ro.build.version.sdk | sed 's/\r$//')" == 31 ]]
[[ "$(adb shell getprop ro.product.cpu.abi | sed 's/\r$//')" == x86_64 ]]
[[ "$(adb shell getprop sys.boot_completed | sed 's/\r$//')" == 1 ]]
offline() {
    local airplane mobile wifi default_network
    airplane="$(read_setting global airplane_mode_on)" || return 1
    mobile="$(read_setting global mobile_data)" || return 1
    [[ "$airplane" == 1 && "$mobile" == 0 ]] || return 1
    wifi="$(read_setting global wifi_on)" || return 1
    [[ "$wifi" == 0 || "$wifi" == 3 ]] || return 1
    adb shell cmd wifi status | sed 's/\r$//' | grep -Eix 'Wi-?fi is disabled' || return 1
    default_network="$(adb shell dumpsys connectivity | sed 's/\r$//')" || return 1
    [[ "$(grep -Ec '^[[:space:]]*Active default network:[[:space:]]*(none|null)[[:space:]]*$' <<< "$default_network")" == 1 ]] || return 1
    [[ "$(grep -Ec '^[[:space:]]*Active default network:' <<< "$default_network")" == 1 ]]
}
offline
old_services="$(read_setting secure enabled_accessibility_services)"
old_enabled="$(read_setting secure accessibility_enabled)"
[[ "$old_services" == null || -z "$old_services" ]]
[[ "$old_enabled" == null || "$old_enabled" == 0 ]]
guest_available="$(adb shell cat /proc/meminfo | awk '/^MemAvailable:/ {print $2}' | sed 's/\r$//')"
guest_kib="$(adb shell df -k /data | sed 's/\r$//' | awk 'END {print $4}')"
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
# Retain exact preverified host bytes across install and postrun proof.
app_sha="$(sha256sum "$SMOKE_APK" | cut -d ' ' -f 1)"
test_sha="$(sha256sum "$SMOKE_TEST_APK" | cut -d ' ' -f 1)"
alpha_sha="$(sha256sum "$fixture/alpha.apk" | cut -d ' ' -f 1)"
beta_sha="$(sha256sum "$fixture/beta.apk" | cut -d ' ' -f 1)"
for digest in "$app_sha" "$test_sha" "$alpha_sha" "$beta_sha"; do [[ "$digest" =~ ^[a-f0-9]{64}$ ]]; done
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
# A disposable guest is never a reason to mutate an uncertain package.
# No force-stop/clear/uninstall/setting changes in outer cleanup. The exact
# owned emulator root is the only teardown boundary; unknown state is retained.
declare -A owned_path=() owned_uid=()
started=false
cleanup() {
    local status=$?
    # No guest or host capture deletion on uncertainty. All captures are
    # private bounded files in the disposable hosted job, never uploaded.
    # The exact owned emulator teardown is the sole guest retirement.
    echo 'SCOPED_READER_GUEST_RETAINED_FOR_EXACT_ROOT_TEARDOWN_NO_MUTATION'
    trap - EXIT
    exit "$status"
}
trap cleanup EXIT
package_uid() {
    local target="$1" mode="$2" packages line anchors=0 found=0 uid=""
    local -A seen=()
    [[ "$mode" == absent || "$mode" == present ]] || return 1
    packages="$(adb shell pm list packages -u -U --user 0 2>/dev/null)" || return 1
    [[ "${#packages}" -gt 0 && "${#packages}" -le 262144 ]] || return 1
    while IFS= read -r line; do
        line="${line%$'\r'}"
        [[ "$line" =~ ^package:([A-Za-z0-9_]+(\.[A-Za-z0-9_]+)*)\ uid:([0-9]+)$ ]] || return 1
        local name="${BASH_REMATCH[1]}" value="${BASH_REMATCH[3]}"
        [[ "$value" =~ ^(0|[1-9][0-9]{0,5})$ && -z "${seen[$name]+present}" ]] || return 1
        seen[$name]=1
        if [[ "$name" == android ]]; then
            [[ "$value" == 1000 ]] || return 1
            anchors=$((anchors+1))
        fi
        if [[ "$name" == "$target" ]]; then
            found=$((found+1))
            uid="$value"
        fi
    done <<< "$packages"
    [[ "$anchors" == 1 ]] || return 1
    if [[ "$mode" == absent ]]; then
        [[ "$found" == 0 ]]
    else
        [[ "$found" == 1 && "$uid" =~ ^[1-9][0-9]{4}$ && "$uid" -ge 10000 ]] || return 1
        printf '%s\n' "$uid"
    fi
}
verify_installed() {
    local target="$1" apk="$2" mode="${3:-reprove}" installed_path host_sha expected guest uid uid_after path_after
    case "$target" in
        "$pkg") expected="$app_sha" ;;
        "$test_pkg") expected="$test_sha" ;;
        "$alpha") expected="$alpha_sha" ;;
        "$beta") expected="$beta_sha" ;;
        *) return 1 ;;
    esac
    [[ "$mode" == admit || "$mode" == reprove ]] || return 1
    [[ -f "$apk" && ! -L "$apk" ]] || return 1
    host_sha="$(sha256sum "$apk" | cut -d ' ' -f 1)" || return 1
    [[ "$host_sha" == "$expected" ]] || return 1
    uid="$(package_uid "$target" present)" || return 1
    installed_path="$(adb shell pm path --user 0 "$target" | sed 's/\r$//')" || return 1
    [[ "$installed_path" =~ ^package:/data/app/([A-Za-z0-9_+=~.-]+/)+base\.apk$ ]] || return 1
    [[ "$installed_path" != *'/../'* && "$installed_path" != *'/./'* ]] || return 1
    guest="$(adb shell sha256sum "${installed_path#package:}" | sed 's/\r$//')" || return 1
    [[ "$guest" == "$expected  ${installed_path#package:}" ]] || return 1
    uid_after="$(package_uid "$target" present)" || return 1
    path_after="$(adb shell pm path --user 0 "$target" | sed 's/\r$//')" || return 1
    [[ "$uid_after" == "$uid" && "$path_after" == "$installed_path" ]] || return 1
    if [[ "$mode" == admit ]]; then
        [[ -z "${owned_uid[$target]+present}" && -z "${owned_path[$target]+present}" ]] || return 1
        owned_uid[$target]="$uid"
        owned_path[$target]="$installed_path"
    else
        [[ "${owned_uid[$target]:-}" == "$uid" && "${owned_path[$target]:-}" == "$installed_path" ]]
    fi
}
reprove_admitted() {
    local target apk
    for target in "$pkg" "$test_pkg" "$alpha" "$beta"; do
        [[ -n "${owned_uid[$target]+present}" ]] || continue
        case "$target" in
            "$pkg") apk="$SMOKE_APK" ;;
            "$test_pkg") apk="$SMOKE_TEST_APK" ;;
            "$alpha") apk="$fixture/alpha.apk" ;;
            "$beta") apk="$fixture/beta.apk" ;;
        esac
        verify_installed "$target" "$apk" || return 1
    done
}
install_owned() {
    local target="$1" apk="$2" role="$3" rc=0 expected observed
    local out="$RUNNER_TEMP/scoped-reader-install-$target-output.txt" err="$RUNNER_TEMP/scoped-reader-install-$target-errors.txt"
    local -a flags=(-R --no-streaming)
    case "$target:$role" in
        "$pkg:app") expected="$app_sha" ;;
        "$test_pkg:test") expected="$test_sha" ;;
        "$alpha:synthetic") expected="$alpha_sha" ;;
        "$beta:synthetic") expected="$beta_sha" ;;
        *) return 1 ;;
    esac
    [[ "$role" != test ]] || flags=(-R -t --no-streaming)
    assert_owned_emulator || return 1
    reprove_admitted || return 1
    package_uid "$target" absent || return 1
    [[ -f "$apk" && ! -L "$apk" ]] || return 1
    observed="$(sha256sum "$apk" | cut -d ' ' -f 1)" || return 1
    [[ "$observed" == "$expected" ]] || return 1
    test ! -e "$out" && test ! -L "$out" && test ! -e "$err" && test ! -L "$err" || return 1
    umask 077
    assert_owned_emulator || return 1
    set -C
    (
        ulimit -f 8 || exit 125
        exec timeout 120 "$adb_bin" -s "$serial" install "${flags[@]}" "$apk"
    ) </dev/null >"$out" 2>"$err" || rc=$?
    # First operation after the exact install attempt, success or failure.
    assert_owned_emulator || return 1
    set +C
    if (( rc != 0 )); then echo 'SCOPED_READER_INSTALL_STATUS_HOLD'; return 1; fi
    [[ -f "$out" && ! -L "$out" && -f "$err" && ! -L "$err" ]] || return 1
    # --no-streaming prints one exact push-progress row (observed in the
    # prior actual run) and fixed status. It may arrive on either stream.
    # Only its exact source path and size are accepted; never emit raw output.
    if ! python3 -B -I - "$out" "$err" "$apk" <<'PY'
from pathlib import Path
import re,sys
out,err,apk=map(Path,sys.argv[1:])
def rows(p):
    with p.open("rb") as f: data=f.read(8193)
    if len(data)>8192: raise ValueError()
    if not data: return []
    if b"\r" in data:
        if data.count(b"\r\n")!=data.count(b"\n") or data.count(b"\r")!=data.count(b"\n"): raise ValueError()
        data=data.replace(b"\r\n",b"\n")
    if not data.endswith(b"\n"): raise ValueError()
    return data[:-1].decode("utf-8",errors="strict").split("\n")
try:
    a,b=rows(out),rows(err)
    size=apk.stat().st_size
    progress=re.compile(re.escape(str(apk))+r": 1 file pushed, 0 skipped\. [0-9]+(?:\.[0-9]+)? (?:B|KB|MB|GB)/s \("+str(size)+r" bytes in [0-9]+\.[0-9]{3}s\)")
    count=sum(progress.fullmatch(x) is not None for x in a+b)
    if count>1 or any(progress.fullmatch(x) is None for x in b):
        raise ValueError()
    if [x for x in a if progress.fullmatch(x) is None]!=["Performing Push Install","Success"]:
        raise ValueError()
except (OSError,ValueError,UnicodeError):
    raise SystemExit(1)
PY
    then echo 'SCOPED_READER_INSTALL_RECEIPT_HOLD'; return 1; fi
    verify_installed "$target" "$apk" admit || return 1
    echo "SCOPED_READER_EXACT_INSTALL_UID_PATH_BYTES_PASS role=$role"
}
install_owned "$pkg" "$SMOKE_APK" app
install_owned "$test_pkg" "$SMOKE_TEST_APK" test
install_owned "$alpha" "$fixture/alpha.apk" synthetic
install_owned "$beta" "$fixture/beta.apk" synthetic
reprove_admitted
adb shell pm list instrumentation | sed 's/\r$//' | grep -Fx "instrumentation:$instrumentation (target=$pkg)"
offline
# Capture only fresh disposable guest activity creation events after exact
# package UID/path/bytes and offline reproof. This is the isolated guest.
reprove_admitted
offline
adb logcat -b events -c
started=true
report="$RUNNER_TEMP/scoped-reader-instrumentation.txt"
errors="$RUNNER_TEMP/scoped-reader-instrumentation-errors.txt"
test ! -e "$report" && test ! -L "$report" && test ! -e "$errors" && test ! -L "$errors"
umask 077
assert_owned_emulator
set -C
set +e
(
    ulimit -f 64 || exit 125
    exec timeout 180 "$adb_bin" -s "$serial" shell am instrument -w -r \
      -e scopedReaderFixture true -e foregroundLauncherReturnFixture true -e scopedReaderSigner "$SCOPED_READER_SIGNER_SHA256" \
      -e class 'com.silentexec.android.StrictForegroundProductFixtureTest#actualLauncherRecentsNewWorkAndEarlyReturn' \
      "$instrumentation"
) </dev/null >"$report" 2>"$errors"
instrument_status=$?
# First operation after exact instrumentation, even abnormal exit.
assert_owned_emulator || exit 1
set +C
set -e
# Reprove guest, offline and all installed exact APK bytes even after failure.
offline
reprove_admitted
[[ "${#owned_uid[@]}" == 4 && "${#owned_path[@]}" == 4 ]]
[[ "$(read_setting secure enabled_accessibility_services)" == "$old_services" ]]
[[ "$(read_setting secure accessibility_enabled)" == "$old_enabled" ]]
echo 'SCOPED_READER_LAUNCHER_POSTRUN_OWNERSHIP_OFFLINE_BYTES_PASS'
python3 -B -I - "$report" "$errors" "$instrument_status" <<'PY'
import re,stat,sys
from pathlib import Path
def reject(reason):
    print("SCOPED_READER_LAUNCHER_RECEIPT_HOLD_"+reason)
    raise SystemExit(1)
def bounded(path):
    p=Path(path)
    st=p.lstat()
    if not stat.S_ISREG(st.st_mode) or st.st_size>65536: reject("BOUND")
    with p.open("rb") as fp: data=fp.read(65537)
    if len(data)>65536: reject("BOUND")
    return data
data,stderr=bounded(sys.argv[1]),bounded(sys.argv[2])
try:
    if b"\r" in data:
        if data.count(b"\r\n")!=data.count(b"\n") or data.count(b"\r")!=data.count(b"\n"):
            reject("LINE_ENDINGS")
        data=data.replace(b"\r\n",b"\n")
    lines=data.decode("utf-8",errors="strict").split("\n")
except UnicodeError: reject("UTF8")
if len(lines)<2 or lines[-2:]!=["INSTRUMENTATION_CODE: -1",""]: reject("TERMINAL_LINE")
status_prefix="INSTRUMENTATION_STATUS: "
code_prefix="INSTRUMENTATION_STATUS_CODE: "
result_prefix="INSTRUMENTATION_RESULT: "
terminal_prefix="INSTRUMENTATION_CODE: "
allowed_status={"class","test","numtests","current","id","stream","stack","scoped_reader_fixture","foreground_capture_redacted","launcher_preconsent_stage","launcher_postconsent_stage"}
grouped=[]
group={}
stream=[]
stack=[]
result_lines=[]
result_seen=False
terminal_seen=False
continuing=None
for row_index,row in enumerate(lines):
    if row.startswith(status_prefix):
        if result_seen or terminal_seen: reject("STATUS_AFTER_RESULT")
        key,sep,value=row.removeprefix(status_prefix).partition("=")
        if not sep or key not in allowed_status or key in group: reject("STATUS_FIELDS")
        group[key]=value
        if key=="stream": stream=[value]
        if key=="stack": stack=[value]
        continuing=key if key in ("stream","stack") else None
    elif row.startswith(code_prefix):
        if result_seen or terminal_seen or not group: reject("STATUS_PHASE")
        code=row.removeprefix(code_prefix)
        if code not in ("1","2","0","-2"): reject("STATUS_CODES")
        grouped.append((code,group,stream,stack))
        group={}
        stream=[]
        stack=[]
        continuing=None
    elif row.startswith(result_prefix):
        if result_seen or terminal_seen or group or not grouped or grouped[-1][0] not in ("0","-2"):
            reject("RESULT_PHASE")
        key,sep,value=row.removeprefix(result_prefix).partition("=")
        if not sep or key!="stream": reject("RESULT_FIELDS")
        result_seen=True
        result_lines.append(value)
        continuing="result"
    elif row.startswith(terminal_prefix):
        if terminal_seen or not result_seen or group or row!=terminal_prefix+"-1": reject("TERMINAL_PROTOCOL")
        terminal_seen=True
        continuing=None
    elif row.lstrip().startswith("INSTRUMENTATION_"):
        reject("RESERVED_PROTOCOL")
    elif continuing=="result":
        result_lines.append(row)
    elif continuing=="stream":
        stream.append(row)
    elif continuing=="stack":
        stack.append(row)
    elif not (row=="" and terminal_seen and row_index==len(lines)-1):
        reject("UNATTRIBUTED_TEXT")
if group or not result_seen or not terminal_seen: reject("INCOMPLETE_PROTOCOL")
if sys.argv[3]!="0" or stderr: reject("INSTRUMENTATION_TERMINAL")
if len(grouped)<2 or len(grouped)>17: reject("STATUS_COUNT")
klass="com.silentexec.android.StrictForegroundProductFixtureTest"
test="actualLauncherRecentsNewWorkAndEarlyReturn"
held=grouped[-1][0]=="-2"
if grouped[0][0]!="1" or grouped[-1][0] not in ("0","-2"): reject("STATUS_CODES")
identity={"class":klass,"test":test,"numtests":"1","current":"1","id":"AndroidJUnitRunner"}
for i in (0,len(grouped)-1):
    fields=grouped[i][1]
    keys=set(identity)|{"stream"}
    if held and i==len(grouped)-1: keys.add("stack")
    if set(fields)!=keys or any(fields[k]!=v for k,v in identity.items()): reject("TEST_IDENTITY")
if grouped[0][2]!=["",klass+":"] or grouped[0][3]: reject("START_STREAM")
expected=[
    {"actual_service_connected"},
    {"actual_launcher_visible_consent"},
    {"actual_launcher_icon_clicked"},
    {"actual_launcher_intent_count_closed"},
    {"actual_recents_visible_consent"},
    {"actual_recents_task_clicked"},
    {"actual_recents_plain_intent_count_closed","actual_recents_no_intent_count_closed"},
    {"actual_new_work_visible_consent"},
    {"actual_new_work_intent_requested"},
    {"actual_new_work_intent_revoked_review_ignored"},
    {"actual_early_launcher_visible_consent"},
    {"actual_early_launcher_icon_clicked"},
    {"actual_early_launcher_intent_no_count_closed"},
    {"actual_read_only_state_unchanged"}]
marks=[]
redacted=False
preconsent_stage=None
postconsent_stage=None
capture_redacted=False
allowed_preconsent={
    "SETTINGS",
    "FRESH_CHECKPOINT",
    "HOST_LAUNCH",
    "HOST_VIEWMODEL",
    "HOST_READY_AND_ROOT",
    "AGENT_NAVIGATION",
    "DRAFT_OWNER_EMPTY",
    "DRAFT_MATCH",
    "DRAFT_REPLACEMENT",
    "DRAFT_IDLE",
    "DRAFT_IME",
    "DRAFT_VERIFY",
    "SYSTEM_HOME_IDENTITY",
    "LAUNCHER_LABEL",
    "LAUNCHER_IDENTITY",
    "BASELINE_STATE",
    "CAPTURE_HOST_READY",
    "CAPTURE_OPEN_UI",
    "CAPTURE_RESERVATION",
    "COMPETING_ADMISSION",
    "PRECONSENT_NO_EFFECT",
    "APP_QUERY_EDIT",
    "QUERY_IME",
    "REVIEW_APP",
    "REVIEW_IDENTITY",
    "REVIEW_COPY",
    "START_INSPECTION",
    "ARMED_COPY",
    "ARMED_WORKER",
    "ARMED_HOST_ROOT",
    "ARMED_SCOPE",
    "ARMED_NO_EFFECT",
}
allowed_postconsent={
    "LAUNCHER_SWITCH:TARGET_START":2,
    "LAUNCHER_SWITCH:HOST_PAUSE":2,
    "LAUNCHER_SWITCH:WORKER_FINISH":2,
    "LAUNCHER_SWITCH:WORKER_RECORD_STATE":2,
    "LAUNCHER_SWITCH:TARGET_CONTROLS":2,
    "LAUNCHER_SWITCH:TARGET_ROOT":2,
    "LAUNCHER_RETURN:HOME_KEY":2,
    "LAUNCHER_RETURN:HOME_ROOT":2,
    "LAUNCHER_RETURN:HOME_ICON_LOOKUP":2,
    "LAUNCHER_RETURN:HOME_DRAWER_LOOKUP":2,
    "LAUNCHER_RETURN:HOME_DRAWER_CLICK":2,
    "LAUNCHER_RETURN:HOME_DRAWER_WAIT":2,
    "LAUNCHER_RETURN:HOME_ICON_RELOOKUP":2,
    "LAUNCHER_RETURN:HOME_ICON_CLICK":2,
    "LAUNCHER_RETURN:HOST_RETURN":3,
    "LAUNCHER_VERIFY:COUNT_VISIBLE":3,
    "LAUNCHER_VERIFY:COUNT_COPY":3,
    "LAUNCHER_VERIFY:COUNT_VALUE":3,
    "LAUNCHER_VERIFY:COUNT_STATE":3,
    "LAUNCHER_VERIFY:RESERVATION_EFFECT":3,
    "LAUNCHER_VERIFY:CLOSE":3,
    "LAUNCHER_VERIFY:CLOSED_DRAIN":3,
    "LAUNCHER_VERIFY:CLOSED_NO_EFFECT":3,
    "RECENTS_PREPARE:PREPARE_ENTRY":4,
    "RECENTS_PREPARE:CAPTURE_HOST_READY":4,
    "RECENTS_PREPARE:CAPTURE_OPEN_UI":4,
    "RECENTS_PREPARE:CAPTURE_RESERVATION":4,
    "RECENTS_PREPARE:COMPETING_ADMISSION":4,
    "RECENTS_PREPARE:PRECONSENT_NO_EFFECT":4,
    "RECENTS_PREPARE:APP_QUERY_EDIT":4,
    "RECENTS_PREPARE:QUERY_IME":4,
    "RECENTS_PREPARE:REVIEW_APP":4,
    "RECENTS_PREPARE:REVIEW_IDENTITY":4,
    "RECENTS_PREPARE:REVIEW_COPY":4,
    "RECENTS_PREPARE:START_INSPECTION":4,
    "RECENTS_PREPARE:ARMED_COPY":4,
    "RECENTS_PREPARE:ARMED_WORKER":4,
    "RECENTS_PREPARE:ARMED_HOST_ROOT":4,
    "RECENTS_PREPARE:ARMED_SCOPE":4,
    "RECENTS_PREPARE:ARMED_NO_EFFECT":4,
    "RECENTS_SWITCH:TARGET_START":5,
    "RECENTS_SWITCH:HOST_PAUSE":5,
    "RECENTS_SWITCH:WORKER_FINISH":5,
    "RECENTS_SWITCH:WORKER_RECORD_STATE":5,
    "RECENTS_SWITCH:TARGET_CONTROLS":5,
    "RECENTS_SWITCH:TARGET_ROOT":5,
    "RECENTS_RETURN:RECENTS_KEY":5,
    "RECENTS_RETURN:RECENTS_ROOT":5,
    "RECENTS_RETURN:RECENTS_TASK_WAIT":5,
    "RECENTS_RETURN:RECENTS_TASK_LOOKUP":5,
    "RECENTS_RETURN:RECENTS_TASK_CLICK":5,
    "RECENTS_RETURN:HOST_RETURN":6,
    "RECENTS_VERIFY:RECENTS_INTENT":6,
    "RECENTS_VERIFY:COUNT_VISIBLE":6,
    "RECENTS_VERIFY:COUNT_COPY":6,
    "RECENTS_VERIFY:COUNT_VALUE":6,
    "RECENTS_VERIFY:COUNT_STATE":6,
    "RECENTS_VERIFY:RESERVATION_EFFECT":6,
    "RECENTS_VERIFY:CLOSE":6,
    "RECENTS_VERIFY:CLOSED_DRAIN":6,
    "RECENTS_VERIFY:CLOSED_NO_EFFECT":6,
    "NEW_WORK_PREPARE:PREPARE_ENTRY":7,
    "NEW_WORK_PREPARE:CAPTURE_HOST_READY":7,
    "NEW_WORK_PREPARE:CAPTURE_OPEN_UI":7,
    "NEW_WORK_PREPARE:CAPTURE_RESERVATION":7,
    "NEW_WORK_PREPARE:COMPETING_ADMISSION":7,
    "NEW_WORK_PREPARE:PRECONSENT_NO_EFFECT":7,
    "NEW_WORK_PREPARE:APP_QUERY_EDIT":7,
    "NEW_WORK_PREPARE:QUERY_IME":7,
    "NEW_WORK_PREPARE:REVIEW_APP":7,
    "NEW_WORK_PREPARE:REVIEW_IDENTITY":7,
    "NEW_WORK_PREPARE:REVIEW_COPY":7,
    "NEW_WORK_PREPARE:START_INSPECTION":7,
    "NEW_WORK_PREPARE:ARMED_COPY":7,
    "NEW_WORK_PREPARE:ARMED_WORKER":7,
    "NEW_WORK_PREPARE:ARMED_HOST_ROOT":7,
    "NEW_WORK_PREPARE:ARMED_SCOPE":7,
    "NEW_WORK_PREPARE:ARMED_NO_EFFECT":7,
    "NEW_WORK_SWITCH:TARGET_START":8,
    "NEW_WORK_SWITCH:HOST_PAUSE":8,
    "NEW_WORK_SWITCH:WORKER_FINISH":8,
    "NEW_WORK_SWITCH:WORKER_RECORD_STATE":8,
    "NEW_WORK_SWITCH:TARGET_CONTROLS":8,
    "NEW_WORK_SWITCH:TARGET_ROOT":8,
    "NEW_WORK_INTENT:NEW_INTENT_REQUEST":8,
    "NEW_WORK_REVIEW:NEW_REVOKED_REVIEW":9,
    "NEW_WORK_REVIEW:NEW_INTENT_STATE":9,
    "NEW_WORK_REVIEW:NEW_DRAFT":9,
    "NEW_WORK_REVIEW:NEW_DIALOG_ROOT":9,
    "NEW_WORK_REVIEW:NEW_REVIEW_TITLE":9,
    "NEW_WORK_REVIEW:NEW_IGNORE_LOOKUP":9,
    "NEW_WORK_REVIEW:NEW_IGNORE_CLICK":9,
    "NEW_WORK_REVIEW:HOST_RETURN":9,
    "NEW_WORK_REVIEW:NEW_REVIEW_CLEARED":9,
    "NEW_WORK_REVIEW:NEW_NO_COUNT":9,
    "NEW_WORK_REVIEW:CLOSED_DRAIN":9,
    "NEW_WORK_REVIEW:CLOSED_NO_EFFECT":9,
    "EARLY_PREPARE:PREPARE_ENTRY":10,
    "EARLY_PREPARE:CAPTURE_HOST_READY":10,
    "EARLY_PREPARE:CAPTURE_OPEN_UI":10,
    "EARLY_PREPARE:CAPTURE_RESERVATION":10,
    "EARLY_PREPARE:COMPETING_ADMISSION":10,
    "EARLY_PREPARE:PRECONSENT_NO_EFFECT":10,
    "EARLY_PREPARE:APP_QUERY_EDIT":10,
    "EARLY_PREPARE:QUERY_IME":10,
    "EARLY_PREPARE:REVIEW_APP":10,
    "EARLY_PREPARE:REVIEW_IDENTITY":10,
    "EARLY_PREPARE:REVIEW_COPY":10,
    "EARLY_PREPARE:START_INSPECTION":10,
    "EARLY_PREPARE:ARMED_COPY":10,
    "EARLY_PREPARE:ARMED_WORKER":10,
    "EARLY_PREPARE:ARMED_HOST_ROOT":10,
    "EARLY_PREPARE:ARMED_SCOPE":10,
    "EARLY_PREPARE:ARMED_NO_EFFECT":10,
    "EARLY_SWITCH:TARGET_START":11,
    "EARLY_SWITCH:HOST_PAUSE":11,
    "EARLY_SWITCH:EARLY_OUTSTANDING":11,
    "EARLY_SWITCH:TARGET_ROOT":11,
    "EARLY_RETURN:HOME_KEY":11,
    "EARLY_RETURN:HOME_ROOT":11,
    "EARLY_RETURN:HOME_ICON_LOOKUP":11,
    "EARLY_RETURN:HOME_DRAWER_LOOKUP":11,
    "EARLY_RETURN:HOME_DRAWER_CLICK":11,
    "EARLY_RETURN:HOME_DRAWER_WAIT":11,
    "EARLY_RETURN:HOME_ICON_RELOOKUP":11,
    "EARLY_RETURN:HOME_ICON_CLICK":11,
    "EARLY_RETURN:HOST_RETURN":12,
    "EARLY_VERIFY:EARLY_INTENT_STATE":12,
    "EARLY_VERIFY:EARLY_UNAVAILABLE":12,
    "EARLY_VERIFY:EARLY_NO_COUNT":12,
    "EARLY_VERIFY:EARLY_RETURN_STATE":12,
    "EARLY_VERIFY:CLOSE":12,
    "EARLY_VERIFY:CLOSED_DRAIN":12,
    "EARLY_VERIFY:CLOSED_NO_EFFECT":12,
    "EARLY_VERIFY:EARLY_SCOPE_COUNT":12,
    "FINAL:FINAL_MARKER":13,
}
allowed_capture_postconsent={
    "LAUNCHER_VERIFY:COUNT_VISIBLE",
    "LAUNCHER_VERIFY:COUNT_COPY",
    "LAUNCHER_VERIFY:COUNT_VALUE",
    "LAUNCHER_VERIFY:COUNT_STATE",
    "RECENTS_VERIFY:COUNT_VISIBLE",
    "RECENTS_VERIFY:COUNT_COPY",
    "RECENTS_VERIFY:COUNT_VALUE",
    "RECENTS_VERIFY:COUNT_STATE",
}
for code,fields,stream,stack in grouped[1:-1]:
    if code!="2" or stream or stack: reject("MARKER_CODE")
    if set(fields)=={"scoped_reader_fixture"} and not redacted:
        mark=fields["scoped_reader_fixture"]
        if len(marks)>=len(expected) or mark not in expected[len(marks)]: reject("MARKER_ORDER")
        marks.append(mark)
    elif held and set(fields)=={"launcher_preconsent_stage"} and not redacted:
        if marks!=["actual_service_connected"] or fields["launcher_preconsent_stage"] not in allowed_preconsent:
            reject("PRECONSENT_DIAGNOSTIC_SCHEMA")
        preconsent_stage=fields["launcher_preconsent_stage"]
        redacted=True
    elif held and set(fields)=={"launcher_postconsent_stage"} and postconsent_stage is None and preconsent_stage is None:
        phase_stage=fields["launcher_postconsent_stage"]
        if allowed_postconsent.get(phase_stage)!=len(marks):
            reject("POSTCONSENT_DIAGNOSTIC_SCHEMA")
        if redacted and (not capture_redacted or phase_stage not in allowed_capture_postconsent):
            reject("POSTCONSENT_CAPTURE_DIAGNOSTIC_ORDER")
        postconsent_stage=phase_stage
        redacted=True
    elif held and set(fields)=={"foreground_capture_redacted"} and not redacted:
        if len(marks) not in (3,6): reject("CAPTURE_DIAGNOSTIC_PREFIX")
        diag=fields["foreground_capture_redacted"]
        if not re.fullmatch(r"phase=[A-Z_]+;reason=[A-Z_]+;denial=[A-Z_]+;stage=[A-Z_]+;platform_phase=[A-Z_]+;platform_reason=[A-Z_]+;lifecycle=[A-Z_]+;clear=[A-Z_]+;visible=[A-Z_]+",diag) or len(diag)>512:
            reject("DIAGNOSTIC_SCHEMA")
        capture_redacted=True
        redacted=True
    else: reject("MARKER_GROUP")
def elapsed(row): return re.fullmatch(r"Time: [0-9]+(?:\.[0-9]+)?",row) is not None
if held:
    # Failure stream stays completely private. Accept only the same actual
    # JUnit exception+stack repeated in final status and result, fixed
    # method/header/footer, with well-formed Java frame continuation.
    tail=grouped[-1][3]
    if len(tail)<2 or tail[-1]!="": reject("HOLD_STACK_TERMINATION")
    core=tail[:-1]
    # The overall receipt was strictly decoded and CRLF-normalized above.
    # Stack payload is failure-only, private, and may contain tabs/LFs but no
    # other Unicode control or format characters.
    import unicodedata
    if any(ch not in ("\t", "\n") and unicodedata.category(ch) in ("Cc", "Cf") for ch in "\n".join(core)):
        reject("HOLD_STACK_CONTROLS")
    if not re.fullmatch(r"[A-Za-z_$][A-Za-z0-9_.$]*(?:Exception|Error|Throwable)(?:: [^\r\n]*)?",core[0]):
        reject("HOLD_STACK_TYPE")
    frame=re.compile(r"\s+at [A-Za-z0-9_.$<>/]+\([^\r\n()]*\)")
    chained=re.compile(r"\s*(?:Caused by: |Suppressed: )[A-Za-z_$][A-Za-z0-9_.$]*(?:Exception|Error|Throwable)(?:: [^\r\n]*)?")
    more=re.compile(r"\s+\.\.\. [1-9][0-9]* more")
    if len(core)<2 or any(not (frame.fullmatch(x) or chained.fullmatch(x) or more.fullmatch(x)) for x in core[1:]):
        reject("HOLD_STACK_FRAME")
    if grouped[-1][2]!=["",f"Error in {test}({klass}):"]+core+[""]:
        reject("HOLD_STATUS_STREAM")
    if len(result_lines)<10 or not elapsed(result_lines[2]) or result_lines != (
        ["","",result_lines[2],"There was 1 failure:",f"1) {test}({klass})"]+core+
        ["","FAILURES!!!","Tests run: 1,  Failures: 1","",""]):
        reject("HOLD_RESULT_STREAM")
else:
    if len(marks)!=len(expected) or redacted or grouped[-1][2]!=["."] or grouped[-1][3]:
        reject("PASS_STATUS_STREAM")
    if len(result_lines)!=7 or not elapsed(result_lines[2]) or result_lines!=["","",result_lines[2],"","OK (1 test)","",""]:
        reject("PASS_RESULT_STREAM")
if held and marks==["actual_service_connected"] and preconsent_stage is None:
    reject("PRECONSENT_DIAGNOSTIC_REQUIRED")
if held and 2<=len(marks)<len(expected) and postconsent_stage is None:
    reject("POSTCONSENT_DIAGNOSTIC_REQUIRED")
for mark in marks: print("SCOPED_READER_LAUNCHER_ACTUAL_"+mark)
if held:
    if preconsent_stage is not None:
        print("SCOPED_READER_LAUNCHER_PRECONSENT_HOLD_STAGE_"+preconsent_stage)
    if postconsent_stage is not None:
        phase,stage=postconsent_stage.split(":")
        print("SCOPED_READER_LAUNCHER_POSTCONSENT_HOLD_PHASE_"+phase+"_STAGE_"+stage)
    print("SCOPED_READER_LAUNCHER_ACTUAL_HOLD_NO_FALLBACK")
    raise SystemExit(1)
print("SCOPED_READER_LAUNCHER_EXACT_TEST_RECEIPT_PASS")
PY
events="$RUNNER_TEMP/scoped-reader-activity-events.txt"
test ! -e "$events" && test ! -L "$events"
assert_owned_emulator
set -C
events_rc=0
(
    ulimit -f 2048 || exit 125
    exec timeout 15 "$adb_bin" -s "$serial" logcat -b events -d -v brief wm_create_activity:V am_create_activity:V '*:S'
) >"$events" 2>/dev/null || events_rc=$?
assert_owned_emulator || exit 1
set +C
test "$events_rc" == 0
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
echo 'SCOPED_READER_EXACT_TEST_SETUP_CREATIONS'
offline
[[ "$(read_setting secure enabled_accessibility_services)" == "$old_services" ]]
[[ "$(read_setting secure accessibility_enabled)" == "$old_enabled" ]]
echo 'STRICT_FOREGROUND_LAUNCHER_RETURN_PASS'
