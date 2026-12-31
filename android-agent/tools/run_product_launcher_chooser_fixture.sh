#!/usr/bin/env bash
set -euo pipefail
# Hosted disposable API31 x86_64 guest only. No user device, model, release,
# external package fixture or network is allowed.
[[ "${GITHUB_ACTIONS:-}" == true && "${PRODUCT_CHOOSER_DISPOSABLE_EMULATOR:-}" == true ]]
[[ "$#" == 1 ]]
mode="$1"
[[ "$mode" == normal || "$mode" == postclaim || "$mode" == review200 ]]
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
phases=(actual_automation_registration_preflight actual_visible_draft_only actual_open_review_cancel_no_dispatch actual_open_review_positive_no_dispatch)
if [[ "$mode" == normal ]]; then
    phases+=(actual_rotation_revoked_no_dispatch actual_held_read_rotation_new_owner_blocked actual_held_read_drain_new_owner_available actual_selection_cancel_no_dispatch actual_open_expired_no_dispatch actual_open_stop_before_dispatch actual_selected_app_observed_no_control actual_same_host_truthful_terminal actual_new_draft_clears_previous_success)
elif [[ "$mode" == postclaim ]]; then
    phases+=(actual_postclaim_app_visible_no_control actual_postclaim_stop_review_marker_retained actual_scoped_foreign_root_and_previous_warning)
else
    phases+=(actual_large_review_presented_no_dispatch)
fi
for phase in "${phases[@]}"; do
    [[ "$(grep -Fxc "INSTRUMENTATION_STATUS: product_chooser_fixture=$phase" "$report")" == 1 ]]
done
[[ "$(grep -Ec '^INSTRUMENTATION_STATUS: product_chooser_fixture=' "$report")" == "${#phases[@]}" ]]
[[ "$(grep -Fxc 'INSTRUMENTATION_STATUS_CODE: 0' "$report")" == 1 ]]
# On a successful actual named test, prove every native picker sequence
# consisted solely of bounded exact-forward/idle pairs and one final
# contained-row touch admission. Failure categories remain in the
# instrumentation stream; they can never qualify a successful run.
python3 - "$report" "$mode" <<'PY'
import re
import sys
from pathlib import Path

prefix = "INSTRUMENTATION_STATUS: product_chooser_scroll_iteration="
numbers = {"picker", "iteration", "generation", "after_generation", "target_exact_count", "target_visible_count"}
booleans = {"root_refreshed", "list_refreshed", "root_same", "list_same", "idle",
            "target_contained", "target_parent_exact", "forward", "backward", "list_nonempty", "list_within_root"}
expected_keys = numbers | booleans | {"category"}
categories = {"target_contained", "forward_ready", "forward_advanced"}
chunks = {"normal": 6, "postclaim": 1, "review200": 1}
try:
    expected_pickers = chunks[sys.argv[2]]
    raw = Path(sys.argv[1]).read_bytes()
    if len(raw) > 1048576:
        raise ValueError()
    lines = [line[len(prefix):] for line in raw.decode("utf-8", errors="strict").splitlines()
             if line.startswith(prefix)]
    if not expected_pickers <= len(lines) <= expected_pickers * 63:
        raise ValueError()
    records = []
    for line in lines:
        if len(line) > 1024 or not line.isascii():
            raise ValueError()
        fields = {}
        for part in line.split(";"):
            key, sep, value = part.partition("=")
            if not sep or key in fields or not re.fullmatch("[a-z_]+", key):
                raise ValueError()
            fields[key] = value
        if set(fields) != expected_keys or fields["category"] not in categories:
            raise ValueError()
        for key in numbers:
            value = fields[key]
            if not re.fullmatch(r"-1|0|[1-9][0-9]{0,3}", value) or not -1 <= int(value) <= 1024:
                raise ValueError()
            fields[key] = int(value)
        if any(fields[key] not in {"true", "false"} for key in booleans):
            raise ValueError()
        if not 1 <= fields["picker"] <= expected_pickers or not 1 <= fields["iteration"] <= 32:
            raise ValueError()
        if fields["generation"] < 0 or not 0 <= fields["target_visible_count"] <= fields["target_exact_count"] <= 1:
            raise ValueError()
        if any(fields[key] != "true" for key in ("root_refreshed", "list_refreshed", "root_same", "list_same",
                                          "idle", "list_nonempty", "list_within_root")):
            raise ValueError()
        if (fields["target_parent_exact"] == "true") != (fields["target_visible_count"] == 1):
            raise ValueError()
        records.append(fields)
    cursor = 0
    total_forward = 0
    for picker in range(1, expected_pickers + 1):
        expected_generation = None
        final_touch = False
        for iteration in range(1, 33):
            if cursor >= len(records):
                raise ValueError()
            first = records[cursor]
            cursor += 1
            if first["picker"] != picker or first["iteration"] != iteration or first["after_generation"] != -1:
                raise ValueError()
            if expected_generation is not None and first["generation"] != expected_generation:
                raise ValueError()
            if first["category"] == "target_contained":
                if first["target_contained"] != "true" or first["target_visible_count"] != 1:
                    raise ValueError()
                final_touch = True
                break
            if first["category"] != "forward_ready" or first["forward"] != "true" or first["target_contained"] != "false":
                raise ValueError()
            if cursor >= len(records):
                raise ValueError()
            second = records[cursor]
            cursor += 1
            if second["category"] != "forward_advanced" or second["after_generation"] <= first["generation"]:
                raise ValueError()
            if any(first[k] != second[k] for k in expected_keys - {"category", "after_generation"}):
                raise ValueError()
            expected_generation = second["after_generation"]
            total_forward += 1
        if not final_touch:
            raise ValueError()
    if cursor != len(records):
        raise ValueError()
except (ValueError, UnicodeError, OSError, KeyError):
    raise SystemExit("PRODUCT_CHOOSER_SCROLL_ITERATION_SCHEMA_FAIL")
print(f"PRODUCT_CHOOSER_SCROLL_ITERATION_SCHEMA_PASS pickers={expected_pickers} forward_pairs={total_forward}")
PY
# Actual owned review footer proof: exact known keys, including a11y
# names (the V4 diagnostic regex rejected their literal digit). Native
# local full-button geometry remains mandatory, not a11y containment alone.
python3 - "$report" "$mode" <<'PY'
import re
import sys
from pathlib import Path

prefix = "INSTRUMENTATION_STATUS: product_chooser_review_diagnostic="
root_keys = {"root_owned", "root_class", "root_visible", "root_window_active", "root_window_focused", "root_same"}
numbers = {"tree_nodes", "scroll_class_count", "scroll_visible_count", "scroll_owned_visible_count",
           "scroll_original_candidates", "scroll_enabled_count", "scroll_forward_count",
           "scroll_backward_count", "scroll_contained_count", "positive_exact_count", "positive_visible_count",
           "positive_clickable_count", "positive_enabled_count", "scroll_refresh_success_count",
           "view_scroll_child_count", "view_content_child_count"}
booleans = {
    "positive_original_present", "positive_original_enabled", "positive_original_contained", "waited_positive",
    "seam_ready", "seam_same", "worker_drained", "engine_idle", "view_scroll_present", "view_exact_scroll_class",
    "view_scroll_accessibility_class_exact", "view_scroll_accessibility_important", "view_scroll_focusable", "view_scroll_enabled",
    "view_scroll_attached", "view_scroll_shown", "view_scroll_focus", "view_scroll_layout_ready", "view_scroll_y_zero",
    "view_viewport_visible", "view_viewport_nonempty", "view_content_present", "view_content_nonempty", "view_content_fits",
    "view_content_taller", "view_can_forward", "view_can_backward", "view_positive_present",
    "view_positive_text_exact", "view_positive_shown", "view_positive_focus", "view_positive_enabled",
    "view_positive_clickable", "view_positive_full", "view_positive_token_same",
    "view_cancel_present", "view_cancel_text_exact", "view_cancel_shown", "view_cancel_focus",
    "view_cancel_enabled", "view_cancel_clickable", "view_cancel_full", "view_cancel_token_same", "root_refreshed",
    "root_same_after_refresh",
}
row_keys = ("goal", "app", "package", "component", "limit")
for row in row_keys:
    numbers |= {row + "_" + suffix for suffix in (
        "a11y_exact", "a11y_visible", "view_exact", "view_lines", "view_global_lines", "view_local_lines")}
    booleans |= {row + "_" + suffix for suffix in (
        "view_attached", "view_shown", "view_token_same", "view_layout_exact", "view_layout_ready", "view_ellipsized",
        "view_alpha_one", "view_scroll_zero", "view_global_visible", "view_local_visible",
        "view_all_global_lines", "view_all_local_lines")}
classes = {"absent", "foreign", "dialog", "frame", "linear", "group", "other"}
try:
    raw = Path(sys.argv[1]).read_bytes()
    if len(raw) > 1048576:
        raise ValueError()
    lines = [line[len(prefix):] for line in raw.decode("utf-8", errors="strict").splitlines()
             if line.startswith(prefix)]
    if len(lines) != 2:
        raise ValueError()
    mode = sys.argv[2]
    if mode not in {"normal", "postclaim", "review200"}:
        raise ValueError()
    for stage, line in zip(("identity_ready", "after_presentation"), lines):
        if len(line) > 8192 or not line.isascii():
            raise ValueError()
        fields = {}
        for part in line.split(";"):
            key, sep, value = part.partition("=")
            # EXACT allowed field names; not a widened arbitrary digit regex.
            if not sep or key in fields or key not in root_keys | numbers | booleans | {"stage"}:
                raise ValueError()
            fields[key] = value
        if fields.pop("stage", None) != stage or fields.get("root_class") not in classes:
            raise ValueError()
        if fields.get("root_owned") != "true" or set(fields) != root_keys | numbers | booleans:
            raise ValueError()
        for key, value in fields.items():
            if key == "root_class":
                continue
            if key in numbers:
                if not re.fullmatch(r"-1|0|[1-9][0-9]{0,3}", value) or not -1 <= int(value) <= 1024:
                    raise ValueError()
                fields[key] = int(value)
            elif value not in {"true", "false"}:
                raise ValueError()
        if fields["root_owned"] == "true":
            required_true = {"root_same", "root_refreshed", "root_same_after_refresh",
                "seam_ready", "seam_same", "worker_drained", "engine_idle", "view_scroll_present",
                "view_scroll_attached", "view_scroll_shown", "view_scroll_focus", "view_scroll_layout_ready",
                "view_viewport_visible", "view_viewport_nonempty", "view_content_present", "view_content_nonempty",
                "view_positive_present", "view_positive_text_exact", "view_positive_shown",
                "view_positive_focus", "view_positive_clickable", "view_positive_full", "view_positive_token_same",
                "view_cancel_present", "view_cancel_text_exact", "view_cancel_shown",
                "view_cancel_focus", "view_cancel_enabled", "view_cancel_clickable", "view_cancel_full",
                "view_cancel_token_same", "positive_original_present"}
            if any(fields[k] != "true" for k in required_true):
                raise ValueError()
            if stage == "identity_ready":
                if fields["waited_positive"] != "false" or fields["view_scroll_y_zero"] != "true":
                    raise ValueError()
            else:
                if fields["waited_positive"] != "true" or fields["view_positive_enabled"] != "true" or fields["positive_original_enabled"] != "true":
                    raise ValueError()
            if mode == "review200":
                if fields["view_content_taller"] != "true" or fields["view_content_fits"] != "false":
                    raise ValueError()
                if stage == "identity_ready":
                    if fields["view_can_forward"] != "true" or fields["scroll_original_candidates"] != 1 or fields["view_positive_enabled"] != "false" or fields["positive_original_enabled"] != "false":
                        raise ValueError()
                elif fields["view_scroll_y_zero"] != "false":
                    raise ValueError()
            else:
                if fields["view_content_fits"] != "true" or fields["view_content_taller"] != "false" or fields["view_scroll_y_zero"] != "true" or fields["view_can_forward"] != "false" or fields["view_can_backward"] != "false":
                    raise ValueError()
            if not 0 <= fields["scroll_original_candidates"] <= fields["scroll_owned_visible_count"] <= fields["scroll_visible_count"] <= fields["scroll_class_count"] <= fields["tree_nodes"] <= 1024:
                raise ValueError()
            if any(not 0 <= fields[key] <= fields["scroll_owned_visible_count"] for key in
                   ("scroll_enabled_count", "scroll_forward_count", "scroll_backward_count", "scroll_contained_count", "scroll_refresh_success_count")):
                raise ValueError()
            for row in row_keys:
                if not 0 <= fields[row + "_a11y_visible"] <= fields[row + "_a11y_exact"] <= 1024:
                    raise ValueError()
                count = fields[row + "_view_lines"]
                for scope in ("global", "local"):
                    visible = fields[row + "_view_" + scope + "_lines"]
                    all_visible = fields[row + "_view_all_" + scope + "_lines"] == "true"
                    if count < 0:
                        if visible != -1 or all_visible:
                            raise ValueError()
                    elif not 0 <= visible <= count or all_visible != (count > 0 and visible == count):
                        raise ValueError()
                if mode != "review200" and stage == "after_presentation":
                    if fields[row + "_a11y_exact"] != 1 or fields[row + "_a11y_visible"] != 1 or fields[row + "_view_exact"] != 1 or not all(fields[row + "_view_all_" + scope + "_lines"] == "true" for scope in ("global", "local")):
                        raise ValueError()
except (ValueError, UnicodeError, OSError, KeyError):
    raise SystemExit("PRODUCT_CHOOSER_REVIEW_DIAGNOSTIC_SCHEMA_FAIL")
print(f"PRODUCT_CHOOSER_REVIEW_FOOTER_SCHEMA_PASS snapshots=2 mode={mode}")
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
expected_targets=1
[[ "$mode" != review200 ]] || expected_targets=0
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
echo 'PRODUCT_CHOOSER_EXACT_UI_TEST_PASS'
