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
    timeout 15 "$adb_bin" -s "$serial" "$@" || rc=$?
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
instrumentation="$test_pkg/androidx.test.runner.AndroidJUnitRunner"
[[ -f "$SMOKE_APK" && ! -L "$SMOKE_APK" && -f "$SMOKE_TEST_APK" && ! -L "$SMOKE_TEST_APK" ]]
: "${VOICE_FIXTURE_SCRATCH:?}"
# Verify every signed APK and exact manifest package before any install.
python3 - "$build_tools/apksigner" "$apkanalyzer" "$build_tools/aapt2" "$SCOPED_READER_SIGNER_SHA256" \
    "$SMOKE_APK" "$SMOKE_TEST_APK" "$VOICE_FIXTURE_SCRATCH/android-agent/app/build/intermediates/packaged_manifests" <<'PY'
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path, PurePosixPath

signer, analyzer, aapt2, expected, app, test, manifest_root = sys.argv[1:]
ns = "{http://schemas.android.com/apk/res/android}"
app_pkg = "com.silentexec.android.debug"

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
def permissions(document, package, compiled):
    tags={"uses-permission","uses-permission-sdk-23","uses-permission-sdk-m","permission","permission-group","permission-tree"}
    dynamic=package+".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
    rows={}
    normalized=0
    for element in document:
        if element.tag not in tags:
            require(not (element.tag.startswith("uses-permission") or element.tag.startswith("permission")),
                    "unknown_permission_tag")
            continue
        attrs=dict(element.attrib)
        name=attrs.get(ns+"name")
        require(isinstance(name,str) and re.fullmatch(r"[A-Za-z_][A-Za-z0-9_.]*",name) is not None,
                "permission_name")
        key=(element.tag,name)
        require(key not in rows, "duplicate_permission_identity")
        if element.tag=="permission" and name==dynamic:
            # The AndroidX core receiver permission must be exactly signature.
            # Only this package-specific declaration and this single attribute
            # may use the SDK decoder's equivalent typed decimal/hex spelling.
            require(set(attrs)=={ns+"name",ns+"protectionLevel"}, "dynamic_signature_attributes")
            protection=attrs[ns+"protectionLevel"]
            require(protection in (("signature","2","0x2") if compiled else ("signature",)),
                    "dynamic_signature_value")
            if compiled and protection!="signature": normalized+=1
            attrs[ns+"protectionLevel"]="signature"
        rows[key]=tuple(sorted(attrs.items()))
    return rows,normalized
def compare_permissions(source, apk, package, role, emit):
    before,_=permissions(source,package,False)
    after,normalized=permissions(apk,package,True)
    missing=len(before.keys()-after.keys())
    extra=len(after.keys()-before.keys())
    common=before.keys()&after.keys()
    keys_changed=sum(dict(before[k]).keys()!=dict(after[k]).keys() for k in common)
    values_changed=sum(dict(before[k]).keys()==dict(after[k]).keys() and before[k]!=after[k] for k in common)
    if missing or extra or keys_changed or values_changed:
        if emit:
            print(f"VOICE_DIALOG_PERMISSION_COMPARE_HOLD role={role} missing={missing} extra={extra} attr_keys_changed={keys_changed} attr_values_changed={values_changed} typed_signature={normalized}")
        require(False,"packaged_permission_inventory")
    if emit:
        print(f"VOICE_DIALOG_PERMISSION_COMPARE_PASS role={role} rows={len(before)} typed_signature={normalized}")
    return normalized
def permission_comparator_selftest():
    pkg="com.silentexec.android.debug"
    def doc(protection, name=None, more=""):
        name=name or pkg+".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        return ET.fromstring(f'<manifest xmlns:android="http://schemas.android.com/apk/res/android"><permission android:name="{name}" android:protectionLevel="{protection}" {more}/></manifest>')
    source=doc("signature")
    require(compare_permissions(source,doc("signature"),pkg,"fixture",False)==0,"permission_selftest")
    require(compare_permissions(source,doc("2"),pkg,"fixture",False)==1,"permission_selftest")
    require(compare_permissions(source,doc("0x2"),pkg,"fixture",False)==1,"permission_selftest")
    def rejected(action):
        try: action()
        except SystemExit: return
        require(False,"permission_selftest")
    for value in ("normal","dangerous","signature|privileged","0x12","0x00000002","02","0x3"):
        rejected(lambda value=value: compare_permissions(source,doc(value),pkg,"fixture",False))
    rejected(lambda: compare_permissions(source,doc("signature",more='android:permissionFlags="0"'),pkg,"fixture",False))
    rejected(lambda: compare_permissions(doc("2"),doc("2"),pkg,"fixture",False))
    rejected(lambda: compare_permissions(doc("signature",name=pkg+".OTHER"),doc("2",name=pkg+".OTHER"),pkg,"fixture",False))
    rejected(lambda: compare_permissions(source,doc("signature",name=pkg+".OTHER"),pkg,"fixture",False))
    duplicated=doc("signature")
    duplicated.append(ET.fromstring(ET.tostring(duplicated[0])))
    rejected(lambda: compare_permissions(source,duplicated,pkg,"fixture",False))
    absent=ET.fromstring("<manifest/>")
    rejected(lambda: compare_permissions(source,absent,pkg,"fixture",False))
    print("VOICE_DIALOG_PERMISSION_COMPARATOR_SELF_TEST_PASS cases=16")
permission_comparator_selftest()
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
    require(Path(apk).is_file() and not Path(apk).is_symlink() and 0<Path(apk).stat().st_size<=256*1024*1024, "apk_size")
    with zipfile.ZipFile(apk) as archive:
        names = archive.namelist()
        require(len(names) == len(set(names)), "duplicate_zip_entry")
        require(not any(PurePosixPath(x).suffix.lower() in (".gguf", ".litertlm", ".onnx", ".tflite", ".safetensors")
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
    if role == "test":
        require(not launchers, "unexpected_test_launcher")
        instruments = root.findall("instrumentation")
        require(len(instruments) == 1 and
                instruments[0].get(ns + "name") == "androidx.test.runner.AndroidJUnitRunner" and
                instruments[0].get(ns + "targetPackage") == app_pkg, "instrumentation")
    else:
        require(not root.findall("instrumentation") and
                len(launchers) == 1 and launchers[0][0] == "activity" and
                launchers[0][1] == "com.silentexec.android.ui.MainActivity" and
                launchers[0][2] == "true", "host_launcher")
    variant="debug" if role=="host" else "debugAndroidTest"
    variant_dir=Path(manifest_root)/variant
    require(variant_dir.is_dir() and not variant_dir.is_symlink(), "packaged_manifest_variant")
    candidates=list(variant_dir.rglob("AndroidManifest.xml"))
    require(len(candidates)==1 and candidates[0].is_file() and not candidates[0].is_symlink(), "packaged_manifest_identity")
    source=ET.parse(candidates[0]).getroot()
    require(source.tag=="manifest" and source.get("package")==package, "packaged_manifest_package")
    compare_permissions(source,root,package,role,True)
    requests=[x.get(ns+"name") for x in root if x.tag.startswith("uses-permission")]
    if role=="host":
        required={"android.permission."+name for name in (
            "INTERNET","ACCESS_NETWORK_STATE","MODIFY_AUDIO_SETTINGS","RECORD_AUDIO",
            "SYSTEM_ALERT_WINDOW","FOREGROUND_SERVICE","FOREGROUND_SERVICE_SPECIAL_USE",
            "POST_NOTIFICATIONS","REQUEST_IGNORE_BATTERY_OPTIMIZATIONS","REQUEST_INSTALL_PACKAGES",
            "QUERY_ALL_PACKAGES")}
        require(required.issubset(requests) and requests.count("android.permission.RECORD_AUDIO")==1, "host_permission_scope")
    else:
        require("android.permission.RECORD_AUDIO" not in requests, "test_audio_permission")
    print("VOICE_DIALOG_APK_VERIFY " + role + " PASS")
check_apk(app, app_pkg, "host")
check_apk(test, app_pkg + ".test", "test")
PY
# Retain exact preverified host bytes across install and postrun proof.
app_sha="$(sha256sum "$SMOKE_APK" | cut -d ' ' -f 1)"
test_sha="$(sha256sum "$SMOKE_TEST_APK" | cut -d ' ' -f 1)"
for digest in "$app_sha" "$test_sha"; do [[ "$digest" =~ ^[a-f0-9]{64}$ ]]; done
# A failed pm-path probe is not proof of absence. Require a successful,
# bounded and well-formed user-0 package listing (including uninstalled)
# with the framework package anchor; never write that inventory to logs.
exact_packages_absent() {
    local packages line anchors=0
    assert_owned_emulator || return 1
    packages="$(adb shell pm list packages -u --user 0 2>/dev/null)" || return 1
    [[ "${#packages}" -gt 0 && "${#packages}" -le 262144 ]] || return 1
    while IFS= read -r line; do
        line="${line%$'\r'}"
        [[ "$line" =~ ^package:[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)*$ ]] || return 1
        case "$line" in
            package:android) anchors=$((anchors + 1)) ;;
            "package:$pkg"|"package:$test_pkg") return 1 ;;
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
    for target in "$pkg" "$test_pkg"; do
        [[ -n "${owned_uid[$target]+present}" ]] || continue
        case "$target" in
            "$pkg") apk="$SMOKE_APK" ;;
            "$test_pkg") apk="$SMOKE_TEST_APK" ;;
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
    if (( rc != 0 )); then echo 'VOICE_DIALOG_INSTALL_STATUS_HOLD'; return 1; fi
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
    then echo 'VOICE_DIALOG_INSTALL_RECEIPT_HOLD'; return 1; fi
    verify_installed "$target" "$apk" admit || return 1
    echo "VOICE_DIALOG_EXACT_INSTALL_UID_PATH_BYTES_PASS role=$role"
}
install_owned "$pkg" "$SMOKE_APK" app
install_owned "$test_pkg" "$SMOKE_TEST_APK" test
reprove_admitted
adb shell pm list instrumentation | sed 's/\r$//' | grep -Fx "instrumentation:$instrumentation (target=$pkg)"
offline
# Verify exact denied/granted state of the new guest's own package.
# No direct permission mutation.
runtime_permission() {
    local expected="$1" report
    reprove_admitted || return 1
    report="$(adb shell dumpsys package "$pkg" 2>/dev/null)" || return 1
    [[ "${#report}" -gt 0 && "${#report}" -le 262144 ]] || return 1
    printf '%s\n' "$report" | python3 -B -I -c '
import re,sys
data=sys.stdin.read()
if len(data)>262144: raise SystemExit(1)
rows=[x.removesuffix("\r") for x in data.split("\n")]
matching=[x.strip() for x in rows if re.match(r"^\s*android\.permission\.RECORD_AUDIO: granted=",x)]
if len(matching)!=1: raise SystemExit(1)
m=re.fullmatch(r"android\.permission\.RECORD_AUDIO: granted=(true|false), flags=\[[A-Z0-9_| ]*\]",matching[0])
if not m or m.group(1)!=sys.argv[1]: raise SystemExit(1)
' "$expected" || return 1
    reprove_admitted
}
runtime_permission false
echo 'VOICE_DIALOG_ACTUAL_INITIAL_MIC_PERMISSION_DENIED'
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
      -e voicePermissionDialogFixture true \
      -e class 'com.silentexec.android.VoicePermissionDialogFixtureTest#actualSettingsGrantRequiresFreshMicTapToDispatchOnlyFakeVoice' \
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
[[ "${#owned_uid[@]}" == 2 && "${#owned_path[@]}" == 2 ]]
[[ "$(read_setting secure enabled_accessibility_services)" == "$old_services" ]]
[[ "$(read_setting secure accessibility_enabled)" == "$old_enabled" ]]
echo 'VOICE_DIALOG_POSTRUN_OWNERSHIP_OFFLINE_BYTES_PASS'
receipt_rc=0
python3 -B -I - "$report" "$errors" "$instrument_status" <<'PY' || receipt_rc=$?
import re,stat,sys
from pathlib import Path
def reject(reason):
    print("VOICE_DIALOG_RECEIPT_HOLD_"+reason)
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
allowed_status={"class","test","numtests","current","id","stream","stack","voice_permission_fixture","voice_permission_stage"}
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
if len(grouped)<2 or len(grouped)>7: reject("STATUS_COUNT")
klass="com.silentexec.android.VoicePermissionDialogFixtureTest"
test="actualSettingsGrantRequiresFreshMicTapToDispatchOnlyFakeVoice"
held=grouped[-1][0]=="-2"
if grouped[0][0]!="1" or grouped[-1][0] not in ("0","-2"): reject("STATUS_CODES")
identity={"class":klass,"test":test,"numtests":"1","current":"1","id":"AndroidJUnitRunner"}
for i in (0,len(grouped)-1):
    fields=grouped[i][1]
    keys=set(identity)|{"stream"}
    if held and i==len(grouped)-1: keys.add("stack")
    if set(fields)!=keys or any(fields[k]!=v for k,v in identity.items()): reject("TEST_IDENTITY")
if grouped[0][2]!=["",klass+":"] or grouped[0][3]: reject("START_STREAM")
expected=["actual_permission_denied_initial_idle","actual_system_mic_dialog_foreground_grant_clicked","actual_grant_reconciled_no_voice_overlay_or_fake_dispatch","fake_dispatch_only_after_fresh_explicit_composer_tap","fixture_completed_no_platform_capture_playback_model_or_requests"]
marks=[]
stage=None
allowed_stage={
    "settings_nav_touch","settings_tab_state","privacy_category_scroll_touch",
    "manage_permissions_scroll_touch","permissions_hub_state","mic_resource_labels",
    "mic_title_scroll_visible","mic_denied_before_row","initial_mic_row_query",
    "mic_action_scroll","mic_action_idle","fresh_mic_row_query","fresh_mic_labels_visible",
    "mic_denied_before_touch","mic_exact_touch","system_label","controller_return_identity",
    "system_grant_marker","system_label_valid","system_exact_grant_click",
    "system_controller_wait","system_initial_controller_identity","system_fresh_root",
    "system_fresh_window_identity","system_fresh_controller_identity"
}
allowed_stage|={prefix+"_"+suffix for prefix in ("initial","fresh") for suffix in (
    "title_unique","subtitle_unique","other_titles_unique","action_candidates","layout_ancestry",
    "scoped_action_unique","exact_action_matcher")}
allowed_stage|={prefix+"_"+suffix for prefix in ("system_initial","system_fresh") for suffix in (
    "root_identity","node_lookup","node_unique","node_refresh","node_identity",
    "message_predicate","choice_predicate","mic_denied")}
for index,(code,fields,stream,stack) in enumerate(grouped[1:-1],start=1):
    if code!="2" or stream or stack or stage is not None: reject("MARKER_GROUP")
    if set(fields)=={"voice_permission_stage"}:
        # One failure-only stage exactly after original prefix 1 and before
        # the terminal JUnit failure; no partial stage proves a grant.
        if not held or len(marks)!=1 or index!=len(grouped)-2: reject("STAGE_PHASE")
        stage=fields["voice_permission_stage"]
        if stage not in allowed_stage: reject("STAGE_VALUE")
        continue
    if set(fields)!={"voice_permission_fixture"}: reject("MARKER_GROUP")
    mark=fields["voice_permission_fixture"]
    if len(marks)>=len(expected) or mark!=expected[len(marks)]: reject("MARKER_ORDER")
    marks.append(mark)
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
    if len(marks)!=len(expected) or grouped[-1][2]!=["."] or grouped[-1][3]:
        reject("PASS_STATUS_STREAM")
    if len(result_lines)!=7 or not elapsed(result_lines[2]) or result_lines!=["","",result_lines[2],"","OK (1 test)","",""]:
        reject("PASS_RESULT_STREAM")
for mark in marks: print("VOICE_DIALOG_ACTUAL_"+mark)
if held:
    print("VOICE_DIALOG_ACTUAL_HOLD_PREFIX_"+str(len(marks)))
    if stage is not None: print("VOICE_DIALOG_ACTUAL_HOLD_STAGE_"+stage)
    raise SystemExit(1)
print("VOICE_DIALOG_EXACT_TEST_RECEIPT_PASS")
PY
# Final actual permission grant only after genuine complete receipt.
if (( receipt_rc != 0 )); then
    exit "$receipt_rc"
fi
runtime_permission true
echo 'VOICE_DIALOG_ACTUAL_FINAL_MIC_PERMISSION_GRANTED'
echo 'VOICE_DIALOG_FIXTURE_ONLY_PASS_NO_PLATFORM_AUDIO'
