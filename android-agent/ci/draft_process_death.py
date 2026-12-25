#!/usr/bin/env python3
"""Black-box process-death draft recovery on a disposable Android API 34 emulator.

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
A, B, C = "PDOriginalAX7", "PDEditedBX8", "PDNewCX9"
READINESS = {"Permissions & System Readiness", "مركز الصلاحيات والجاهزية"}
SEND = {"Send", "إرسال"}
STOP = {"Stop", "إيقاف", "Stop agent task", "إيقاف مهمة الوكيل"}
SERIAL = "emulator-5554"
DUMP = "/sdcard/silentexec-process-death.xml"
TASK = re.compile(r"\bt(\d+)\b")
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
        if ("topResumedActivity" in line or "mResumedActivity" in line
                or re.search(r"\bResumedActivity:", line)):
            if COMPONENT in line:
                match = TASK.search(line)
                assert match, "Resumed app task ID absent"
                found.add(int(match.group(1)))
    assert len(found) <= 1, "App has multiple resumed task IDs"
    return next(iter(found)) if found else None


def task_record(dump, task):
    # API34 dumps each ActivityRecord as '* Hist #N: ActivityRecord{... tID}'.
    # Restrict the detail block to that record's indentation to avoid accidentally
    # attributing another activity's saved state to the target.
    lines = dump.splitlines()
    matching = []
    for i, line in enumerate(lines):
        if not re.match(r"^\s*\*\s+Hist #\d+:\s+ActivityRecord\{", line):
            continue
        match = TASK.search(line)
        if COMPONENT not in line or not match or int(match.group(1)) != task:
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


def record_status(dump, task):
    record = task_record(dump, task)
    # API 34 ActivityRecord.dump() prints state but no legacy stopped boolean.
    # Its setSavedState() sets mHaveState iff mIcicle is non-null.
    # https://github.com/aosp-mirror/platform_frameworks_base/blob/android-14.0.0_r1/services/core/java/com/android/server/wm/ActivityRecord.java#L1187-L1191
    body = record or ""
    return {
        "target_resumed": resumed_task(dump) is not None,
        "target_record_found": record is not None,
        "state_stopped": bool(re.search(r"\bstate=STOPPED\b", body)),
        "saved_state_true": bool(re.search(r"\b(?:mHaveState|haveState)=true\b", body)),
        "bundle_present": bool(re.search(r"\bmIcicle=Bundle\b", body)),
        "finishing_false": bool(re.search(r"\bfinishing=false\b", body)),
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
            status = record_status(activities(), task)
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


def wait_edit(expected, *, first_launch=False, focused=False, idle=False):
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
        if idle:
            if has_label(items, STOP):
                raise AssertionError("Unexpected running action in unsent draft fixture")
            send = [n for n in items if n.get("enabled") == "true"
                    and (n.get("text") in SEND or n.get("content-desc") in SEND)]
            if not send:
                return None
            # A second visible node bearing any sentinel would indicate an
            # unexpected message/trace outside the one editable composer.
            if any(any(s in (n.get("text") or "") for s in (A, B, C))
                   and n is not matches[0] for n in items):
                raise AssertionError("Unexpected extra visible sentinel outside composer")
        return matches[0]

    return await_value("Expected exact editable composer text/idle controls not visible", check, 60)


def tap_node(node):
    points = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
    assert points, "Invalid composer bounds"
    l, t, r, b = map(int, points.groups())
    assert l < r and t < b, "Empty composer bounds"
    shell("input", "tap", str((l + r) // 2), str((t + b) // 2))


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


def main():
    global BASE
    parser = argparse.ArgumentParser()
    parser.add_argument("--adb", required=True)
    BASE = parser.parse_args().adb
    assert_offline_permissions()
    assert app_pid() is None, "Fresh APK unexpectedly running before initial share"
    assert_no_persisted_submission()
    share(A)
    original = await_value("App process not started", app_pid)
    task = await_value("App task not resumed", task_now)
    field = wait_edit(A, first_launch=True, idle=True)
    marker("initial_real_share_visible")
    tap_node(field)
    wait_edit(A, focused=True)
    # Real edit through dispatched keyboard events. Never set VM fields directly.
    shell("input", "keyevent", "KEYCODE_MOVE_END")
    shell("input", "keyevent", *(["KEYCODE_DEL"] * len(A)))
    shell("input", "text", B)
    wait_edit(B, idle=True)
    assert app_pid() == original and task_now() == task
    assert_no_persisted_submission()
    marker("real_input_replaces_original_with_edited_draft")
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
    wait_edit(B, idle=True)
    assert_no_persisted_submission()
    print(f"PROCESS_DEATH_DRAFT pid_transition={original}->{restarted} task={task}", flush=True)
    marker("new_pid_same_task_edited_draft_no_replay")
    share(C)
    # Exact two newlines; do not silently strip or normalize characters. If
    # UIAutomator serialization on this image cannot preserve newlines this
    # check fails and must be reported as a measurement limitation.
    wait_edit(B + "\n\n" + C, idle=True)
    time.sleep(2)
    wait_edit(B + "\n\n" + C, idle=True)
    assert app_pid() == restarted and task_now() == task
    assert_offline_permissions()
    assert_no_persisted_submission()
    marker("fresh_share_appends_exact_edited_draft_no_observed_submission")
    shell("rm", "-f", DUMP)


if __name__ == "__main__":
    main()
