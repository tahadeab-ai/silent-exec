#!/usr/bin/env python3
"""Black-box process-death independent navigation and composer recovery on a disposable Android API 34 emulator.

Host-side only: never instrument the target process or manipulate app draft storage.
The ActivityManager kill happens only after the actual stopped Activity reports
saved state. No force-stop, clear-task, clear-data or direct process signal.
"""
import argparse
import json
import re
import shlex
import subprocess
import time
import xml.etree.ElementTree as ET

APP = "com.silentexec.android.debug"
COMPONENT = APP + "/com.silentexec.android.ui.MainActivity"
A = "PDNavAgentAX7"
READINESS = {"Permissions & System Readiness", "مركز الصلاحيات والجاهزية"}
SEND = {"Send", "إرسال"}
STOP = {"Stop", "إيقاف", "Stop agent task", "إيقاف مهمة الوكيل"}
SWITCH_TO_CHAT = {"Switch to Chat mode", "التبديل إلى وضع المحادثة"}
SWITCH_TO_AGENT = {"Switch to Agent mode", "التبديل إلى وضع الوكيل"}
SERIAL = "emulator-5554"
DUMP = "/sdcard/silentexec-nav-process-death.xml"
NAV_CHAT = {"Chat", "محادثة"}
NAV_SETTINGS = {"Settings", "الإعدادات"}
SETTINGS_SIMPLE = {"Simple", "بسيط"}
SETTINGS_ADVANCED = {"Advanced", "متقدم"}
SETTINGS_DEVELOPER = {"Developer", "المطور"}
SETTINGS_SIMPLE_PANEL = {"Agent mode", "وضع الوكيل"}
SETTINGS_DEV_PANEL = {"4-Metric Performance Dashboard", "لوحة قياس الأداء (4 مقاييس)"}
# AOSP 14 TaskFragment passes "Hist " (trailing space), and
# ActivityRecord.dumpActivity prints label then " #" (a second space).
# Parse the complete identity, not substring matches to another component/task.
ACTIVITY_ID = re.compile(
    r"ActivityRecord\{[0-9a-fA-F]+\s+u\d+\s+(?P<component>\S+)\s+t(?P<task>\d+)(?=[ \t}])"
)
HISTORY_HEADING = re.compile(r"^\s*\*\s+Hist\s+#\d+:\s+ActivityRecord\{")
RESUMED_HEADING = re.compile(r"^\s*(?:topResumedActivity=|mResumedActivity[=:]|ResumedActivity:|Resumed:)\s*")
BASE = None


def adb(*args, check=True, timeout=20):
    p = subprocess.run(
        [BASE, "-s", SERIAL, *args],
        capture_output=True, text=True, timeout=timeout,
    )
    if check and p.returncode:
        # Do not print UI hierarchy, intent payloads, or arbitrary logs.
        raise RuntimeError(f"ADB {args[0]} returned {p.returncode}")
    return p


def shell(*args, check=True, timeout=20):
    return adb("shell", shlex.join(args), check=check, timeout=timeout)


def await_value(label, fn, seconds=40):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        result = fn()
        if result is not None:
            return result
        time.sleep(0.5)
    raise AssertionError(label)


def app_pid():
    p = shell("pidof", APP, check=False)
    parts = p.stdout.strip().split()
    if p.returncode == 1 and not parts and not p.stderr.strip():
        return None
    assert p.returncode == 0 and len(parts) == 1 and parts[0].isdigit(), "Unexpected app process inventory"
    return int(parts[0])


def activities():
    return shell("dumpsys", "activity", "-a", "activities").stdout


def resumed_task(dump):
    found = set()
    for line in dump.splitlines():
        heading = RESUMED_HEADING.match(line)
        if not heading:
            continue
        identity = ACTIVITY_ID.search(line, heading.end())
        if identity and identity.group("component") == COMPONENT:
            found.add(int(identity.group("task")))
        elif not identity and COMPONENT in line:
            # Do not turn an unrecognized target heading into a false
            # negative of the pre-kill "not resumed" predicate.
            raise AssertionError("Target resumed ActivityRecord identity unrecognized")
    assert len(found) <= 1, "App has multiple resumed task IDs"
    return next(iter(found)) if found else None


def task_record(dump, task):
    # AOSP 14 emits "* Hist  #N: ActivityRecord{... tID}" and the
    # dump body from r.dump with prefix + two spaces.
    # https://github.com/aosp-mirror/platform_frameworks_base/blob/android-14.0.0_r1/services/core/java/com/android/server/wm/TaskFragment.java#L3010-L3012
    # https://github.com/aosp-mirror/platform_frameworks_base/blob/android-14.0.0_r1/services/core/java/com/android/server/wm/ActivityRecord.java
    lines = dump.splitlines()
    matching = []
    for i, line in enumerate(lines):
        if not HISTORY_HEADING.match(line):
            continue
        identity = ACTIVITY_ID.search(line)
        if not identity:
            if COMPONENT in line:
                raise AssertionError("Target history ActivityRecord identity unrecognized")
            continue
        if identity.group("component") != COMPONENT or int(identity.group("task")) != task:
            continue
        indent = len(line) - len(line.lstrip())
        content = []
        for nested in lines[i + 1:]:
            if nested.strip() and len(nested) - len(nested.lstrip()) <= indent:
                break
            content.append(nested)
        matching.append("\n".join(content))
    assert len(matching) <= 1, "Duplicate target ActivityRecords"
    return matching[0] if matching else None


def dump_structure(dump, task):
    # Counts/booleans only; never print raw dump lines, IDs of other
    # components, activity contents, Bundles, intents, or UI hierarchy.
    headings = [line for line in dump.splitlines()
                if HISTORY_HEADING.match(line)]
    targets = []
    for line in headings:
        identity = ACTIVITY_ID.search(line)
        if identity and identity.group("component") == COMPONENT:
            targets.append(int(identity.group("task")) == task)
    return {
        "history_heading_count": len(headings),
        "aosp_double_space_history_heading": any(
            re.search(r"\bHist  #\d+:", line) for line in headings
        ),
        "target_history_component_count": len(targets),
        "target_history_task_count": sum(targets),
        "target_component_token_in_history_heading": any(COMPONENT in line for line in headings),
    }


def record_status(dump, task):
    record = task_record(dump, task)
    # API 34 ActivityRecord.dump() prints state but no legacy stopped boolean.
    # Its setSavedState() sets mHaveState iff mIcicle is non-null.
    # https://github.com/aosp-mirror/platform_frameworks_base/blob/android-14.0.0_r1/services/core/java/com/android/server/wm/ActivityRecord.java#L1187-L1191
    body = record or ""
    # Match the top-level AOSP state and Bundle rows, not arbitrary embedded
    # intent text or values that merely contain state-like substrings.
    saved_row = re.search(r"^\s*(?:mHaveState|haveState)=(true|false)\s+mIcicle=(\S+)", body, re.MULTILINE)
    state_row = re.search(r"^\s*state=(\w+)\s+delayedResume=(?:true|false)\s+finishing=(true|false)\b", body, re.MULTILINE)
    return {
        "target_resumed": resumed_task(dump) is not None,
        "target_record_found": record is not None,
        "state_stopped": bool(state_row and state_row.group(1) == "STOPPED"),
        "saved_state_true": bool(saved_row and saved_row.group(1) == "true"),
        "bundle_present": bool(saved_row and re.match(r"Bundle\b", saved_row.group(2))),
        "finishing_false": bool(state_row and state_row.group(2) == "false"),
        # Reject explicit contradictory legacy field, but API34 omits it.
        "legacy_stopped_present": bool(re.search(r"\bstopped=(?:true|false)\b", body)),
        "legacy_stopped_false": bool(re.search(r"\bstopped=false\b", body)),
    }


def is_saved_background(status):
    return (
        not status["target_resumed"]
        and status["target_record_found"]
        and status["saved_state_true"]
        and status["bundle_present"]
        and status["finishing_false"]
    )


def stopped_with_saved_state(task):
    status = record_status(activities(), task)
    if (is_saved_background(status) and status["state_stopped"]
            and not status["legacy_stopped_false"]):
        return True
    return None


def retained_saved_task(task):
    status = record_status(activities(), task)
    return True if is_saved_background(status) else None


def await_saved_activity(label, task, verify):
    try:
        await_value(label, lambda: verify(task))
    except AssertionError:
        # One bounded diagnostic with booleans only. Never log the record,
        # Bundle contents, UI hierarchy, intents, or another task's data.
        try:
            dump = activities()
            structure = dump_structure(dump, task)
            print("PROCESS_DEATH_DIAGNOSTIC_STRUCTURE " + json.dumps(structure, sort_keys=True), flush=True)
            status = record_status(dump, task)
            print("PROCESS_DEATH_DIAGNOSTIC " + json.dumps(status, sort_keys=True), flush=True)
        except (AssertionError, RuntimeError, subprocess.TimeoutExpired):
            print("PROCESS_DEATH_DIAGNOSTIC target_record_unavailable=true", flush=True)
        raise


def nodes():
    # Remove the last disposable hierarchy so a failed dump cannot reuse stale data.
    shell("rm", "-f", DUMP)
    p = shell("uiautomator", "dump", DUMP, check=False, timeout=20)
    if p.returncode:
        return None
    p = adb("exec-out", "cat", DUMP, check=False)
    if p.returncode:
        return None
    try:
        root = ET.fromstring(p.stdout)
    except ET.ParseError:
        return None
    return [node.attrib for node in root.iter("node") if node.get("package") == APP]


def has_label(items, labels):
    return any(node.get("text") in labels or node.get("content-desc") in labels for node in items)


def editors(items):
    return [
        n for n in items
        if n.get("class") == "android.widget.EditText"
        and n.get("enabled") == "true"
        and n.get("focusable") == "true"
    ]


def wait_edit(expected, *, first_launch=False, focused=False, idle=False, mode=None):
    dismissed = False

    def check():
        nonlocal dismissed
        items = nodes()
        if items is None:
            return None
        if has_label(items, READINESS):
            # Actual first-launch modal only. Never Back out of the Activity
            # unless the observed accessibility label confirms the modal.
            if first_launch and not dismissed:
                shell("input", "keyevent", "KEYCODE_BACK")
                dismissed = True
            return None
        matches = [n for n in editors(items) if n.get("text") == expected
                   and (not focused or n.get("focused") == "true")]
        if len(matches) != 1:
            return None
        if mode is not None:
            expected_switch = SWITCH_TO_CHAT if mode == "agent" else SWITCH_TO_AGENT
            other_switch = SWITCH_TO_AGENT if mode == "agent" else SWITCH_TO_CHAT
            if not has_label(items, expected_switch) or has_label(items, other_switch):
                return None
        if idle:
            if has_label(items, STOP):
                raise AssertionError("Unexpected running action in unsent draft fixture")
            send = [n for n in items if n.get("enabled") == "true"
                    and (n.get("text") in SEND or n.get("content-desc") in SEND)]
            if not send:
                return None
            # A second visible node bearing any sentinel would indicate an
            # unexpected message/trace outside the one editable composer.
            if any(A in (n.get("text") or "")
                   and n is not matches[0] for n in items):
                raise AssertionError("Unexpected extra visible sentinel outside composer")
        return matches[0]

    return await_value("Expected exact editable composer text, selected mode and idle controls not visible", check, 60)


def tap_node(node):
    points = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
    assert points, "Invalid composer bounds"
    l, t, r, b = map(int, points.groups())
    assert l < r and t < b, "Empty composer bounds"
    shell("input", "tap", str((l + r) // 2), str((t + b) // 2))


def mode_switch(labels):
    def check():
        items = nodes()
        if items is None:
            return None
        matches = [n for n in items if n.get("enabled") == "true" and
                   (n.get("text") in labels or n.get("content-desc") in labels)]
        return matches[0] if len(matches) == 1 else None
    return await_value("Expected exact mode switch not visible", check, 25)


def exact_control(items, labels):
    matches = [n for n in items if n.get("enabled") == "true" and
               (n.get("text") in labels or n.get("content-desc") in labels)]
    if len(matches) != 1:
        return None
    return matches[0]


def wait_settings():
    # Independent visible panel proof from SettingsScreen's three tier controls.
    # A Settings navigation label alone is present on every screen.
    def check():
        items = nodes()
        if items is None or not all(has_label(items, labels) for labels in
                                    (SETTINGS_SIMPLE, SETTINGS_ADVANCED, SETTINGS_DEVELOPER)):
            return None
        if has_label(items, SWITCH_TO_CHAT) or has_label(items, SWITCH_TO_AGENT):
            return None
        if has_label(items, STOP):
            raise AssertionError("Unexpected active task on Settings panel")
        if any(A in (n.get("text") or "") for n in items):
            raise AssertionError("Unexpected draft text on Settings panel")
        return items
    return await_value("Settings panel with distinct visible controls not observed", check, 30)


def wait_nav_control(labels):
    # The tested emulator is fixed 480x800 at density160. The navigation bar
    # is anchored to the bottom; the Settings heading uses the same label.
    def check():
        items = nodes()
        if items is None:
            return None
        matches = []
        for node in items:
            if node.get("enabled") != "true" or not (
                    node.get("text") in labels or node.get("content-desc") in labels):
                continue
            bounds = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
            if bounds is None:
                continue
            l, t, r, b = map(int, bounds.groups())
            if l < r and 600 <= t < b <= 800:
                matches.append(node)
        return matches[0] if len(matches) == 1 else None
    return await_value("Exact bottom navigation control not visible", check, 25)


def assert_offline_model_selection():
    # Read only the two selected settings from the freshly installed synthetic
    # app. No credential/provider fields, other preference values or raw XML.
    path = "shared_prefs/silent_exec_settings.xml"
    command = ("if [ -f " + path + " ]; then "
               "grep -oE '<string name=\"(setting_inference_source|setting_active_model_file)\">[^<]*</string>' "
               + path + "; rc=$?; [ \"$rc\" -eq 0 ] || [ \"$rc\" -eq 1 ]; fi")
    selected = shell("run-as", APP, "sh", "-c", command).stdout
    pairs = re.findall(r'<string name="([^"]+)">([^<]*)</string>', selected)
    assert len(dict(pairs)) == len(pairs), "Duplicate selected settings"
    values = dict(pairs)
    assert values.get("setting_inference_source", "OFFLINE") == "OFFLINE", "Unexpected network inference selection"
    assert values.get("setting_active_model_file", "") == "", "Unexpected active model selection"


def assert_offline_permissions():
    assert SERIAL.startswith("emulator-")
    assert any(shell("getprop", key).stdout.strip() == "1" for key in ("ro.kernel.qemu", "ro.boot.qemu"))
    assert shell("getprop", "ro.build.version.sdk").stdout.strip() == "34"
    assert shell("settings", "get", "global", "airplane_mode_on").stdout.strip() == "1"
    enabled = shell("settings", "get", "secure", "enabled_accessibility_services").stdout.strip()
    assert APP not in enabled, "Fixture unexpectedly has real screen-control permission"


def app_store(path):
    # Only two exact state files in the newly installed synthetic debug app.
    command = f"if [ -f {path} ]; then cat {path}; else printf '__MISSING__'; fi"
    p = shell("run-as", APP, "sh", "-c", command)
    return None if p.stdout == "__MISSING__" else p.stdout


def assert_no_persisted_submission():
    chats = app_store("files/chat_sessions.json")
    if chats is not None and chats.strip():
        sessions = json.loads(chats)
        assert isinstance(sessions, list)
        assert all(isinstance(s.get("messages"), list) and not s["messages"] for s in sessions), "Unexpected persisted conversation turn"
    task = app_store("shared_prefs/silentexec_task_state.xml")
    if task is not None and task.strip():
        values = ET.fromstring(task)
        assert values.tag == "map"
        assert not any(n.get("name") in {"active_task_json", "active_model_free_task_v1_json"} for n in values), "Unexpected persisted task checkpoint"


def share(payload):
    out = shell("am", "start", "-W", "-a", "android.intent.action.SEND", "-t", "text/plain",
                "--es", "android.intent.extra.TEXT", payload,
                "-f", "0x10000000", "-n", COMPONENT).stdout
    assert "Error" not in out and "Exception" not in out, "Share start failed"


def task_now():
    return resumed_task(activities())


def marker(name):
    print("PROCESS_DEATH_DRAFT " + name, flush=True)


def parser_self_test():
    # Synthetic fixtures derived from AOSP 14 printer syntax, not device
    # captures. The CI emulator must still independently prove actual state.
    record = (
        f"    * Hist  #0: ActivityRecord{{b6a39c u0 {COMPONENT} t31}}\n"
        "      mHaveState=true mIcicle=Bundle[mParcelledData.dataSize=132]\n"
        "      state=STOPPED delayedResume=false finishing=false\n"
    )
    neighbor = (
        "    * Hist  #1: ActivityRecord{de3ab u0 example.other/.Main t31}\n"
        "      mHaveState=true mIcicle=Bundle[mParcelledData.dataSize=132]\n"
        "      state=STOPPED delayedResume=false finishing=false\n"
    )
    stopped = record_status(record + neighbor, 31)
    assert is_saved_background(stopped) and stopped["state_stopped"]
    assert dump_structure(record + neighbor, 31)["target_history_task_count"] == 1
    assert not record_status(record + neighbor, 32)["target_record_found"]
    assert not record_status(neighbor, 31)["target_record_found"]
    assert not record_status(record.replace(COMPONENT, COMPONENT + "Alias"), 31)["target_record_found"]
    assert not is_saved_background(record_status(record.replace("mIcicle=Bundle[mParcelledData.dataSize=132]", "mIcicle=null") + neighbor, 31))
    assert not is_saved_background(record_status(record.replace("mHaveState=true", "mHaveState=false") + neighbor, 31))
    assert not is_saved_background(record_status(record.replace("finishing=false", "finishing=true") + neighbor, 31))
    assert not record_status(record.replace("state=STOPPED", "state=STOPPING") + neighbor, 31)["state_stopped"]
    assert record_status(record + "      stopped=false\n", 31)["legacy_stopped_false"]
    assert not is_saved_background(record_status(record + f"    Resumed: ActivityRecord{{b6a39c u0 {COMPONENT} t31}}\n", 31))
    assert resumed_task(f"      topResumedActivity=ActivityRecord{{b6a39c u0 {COMPONENT} t31}}\n") == 31
    assert resumed_task(f"      mResumedActivity: ActivityRecord{{b6a39c u0 {COMPONENT} t31}}\n") == 31
    assert resumed_task(f"      Resumed: ActivityRecord{{b6a39c u0 {COMPONENT}Alias t31}}\n") is None
    try:
        task_record(record + record, 31)
    except AssertionError:
        pass
    else:
        raise AssertionError("Duplicate target record accepted")
    print("PROCESS_DEATH_PARSER_SELF_TEST aosp14_format_and_strict_gates_verified")


def main():
    global BASE
    parser = argparse.ArgumentParser()
    parser.add_argument("--adb")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        parser_self_test()
        return
    if not args.adb:
        parser.error("--adb is required for actual emulator verification")
    BASE = args.adb
    assert_offline_permissions()
    assert app_pid() is None, "Fresh APK unexpectedly running before initial share"
    assert_no_persisted_submission()
    share(A)
    original = await_value("App process not started", app_pid)
    task = await_value("App task not resumed", task_now)
    wait_edit(A, first_launch=True, idle=True)
    marker("initial_real_share_visible")
    # An incoming share normally chooses Agent. Explicitly choose the route
    # through the actual mode switch, rather than relying on that default.
    def observed_mode_items():
        current = nodes()
        if current is None or has_label(current, SWITCH_TO_CHAT) == has_label(current, SWITCH_TO_AGENT):
            return None
        return current
    items = await_value("Mode control not visible", observed_mode_items)
    if has_label(items, SWITCH_TO_CHAT):
        tap_node(mode_switch(SWITCH_TO_CHAT))
        wait_edit(A, idle=True, mode="chat")
    else:
        wait_edit(A, idle=True, mode="chat")
    tap_node(mode_switch(SWITCH_TO_AGENT))
    wait_edit(A, idle=True, mode="agent")
    assert app_pid() == original and task_now() == task
    assert_offline_model_selection()
    assert_no_persisted_submission()
    marker("explicit_agent_mode_selected_exact_draft_no_submission")
    tap_node(wait_nav_control(NAV_SETTINGS))
    wait_settings()
    assert app_pid() == original and task_now() == task
    marker("settings_navigation_distinct_from_agent_mode_before_death")
    shell("input", "keyevent", "KEYCODE_HOME")
    await_saved_activity("Original Activity did not become stopped with non-null saved Bundle",
                         task, stopped_with_saved_state)
    assert app_pid() == original
    marker("home_stopped_same_task_with_saved_state")
    # ActivityManager kills only processes Android considers safe to kill.
    # Do not substitute force-stop, clear-data, task removal, or SIGKILL.
    shell("am", "kill", "--user", "current", APP)
    await_value("Background app did not actually die",
                lambda: True if app_pid() is None else None, 25)
    await_saved_activity("Process death removed or discarded the saved ActivityRecord",
                         task, retained_saved_task)
    assert app_pid() is None
    marker("old_pid_absent_same_saved_task_retained")
    # Launcher-equivalent explicit MAIN/LAUNCHER with NEW_TASK|RESET_TASK_IF_NEEDED.
    # No ACTION_SEND payload, no task-clearing flags, no test runner.
    result = shell("am", "start", "-W", "-a", "android.intent.action.MAIN",
                   "-c", "android.intent.category.LAUNCHER", "-f", "0x10200000",
                   "-n", COMPONENT).stdout
    assert "Error" not in result and "Exception" not in result
    restarted = await_value("New process not started", app_pid)
    assert restarted != original, "New process PID equals original"
    assert await_value("Restored Activity not resumed", task_now) == task, "Launcher created a different task"
    # The saved navigation tab must remain Settings on a genuinely fresh PID.
    # Exercise a real, transient Settings tier change (no persisted setting
    # mutation) to force recomposition, then observe the panel again.
    wait_settings()
    for labels, expected_panel, other_panel in (
            (SETTINGS_DEVELOPER, SETTINGS_DEV_PANEL, SETTINGS_SIMPLE_PANEL),
            (SETTINGS_SIMPLE, SETTINGS_SIMPLE_PANEL, SETTINGS_DEV_PANEL)):
        items = wait_settings()
        control = exact_control(items, labels)
        assert control is not None, "Expected exact Settings tier control missing or ambiguous"
        tap_node(control)
        def selected_tier():
            current = nodes()
            if current is None:
                return None
            # Independent evidence: source renders these content cards only
            # on the corresponding tier. No reliance on a selected flag.
            return True if has_label(current, expected_panel) and not has_label(current, other_panel) else None
        await_value("Actual Settings tier content did not change", selected_tier, 20)
        wait_settings()
        assert app_pid() == restarted and task_now() == task
    for _ in range(3):
        time.sleep(1)
        wait_settings()
        assert app_pid() == restarted and task_now() == task
    marker("new_pid_same_task_settings_survives_recomposition")
    tap_node(wait_nav_control(NAV_CHAT))
    wait_edit(A, idle=True, mode="agent")
    time.sleep(2)
    wait_edit(A, idle=True, mode="agent")
    assert app_pid() == restarted and task_now() == task
    assert_offline_permissions()
    assert_offline_model_selection()
    assert_no_persisted_submission()
    print(f"PROCESS_DEATH_DRAFT pid_transition={original}->{restarted} task={task}", flush=True)
    marker("actual_chat_navigation_retains_exact_agent_draft_no_submission")
    shell("rm", "-f", DUMP)


if __name__ == "__main__":
    main()
