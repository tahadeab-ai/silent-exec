"""Host-only negative regression for the scoped reader runner's cleanup.

The exact current Bash verification/cleanup excerpt runs with inert files and
strict local test doubles. No Android SDK, APK, actual adb, emulator, network,
or application action is used. A passing test is not a device qualification.
"""

import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

RUNNER = Path(__file__).with_name("run_scoped_reader_fixture.sh")
ROLES = ("app", "test", "alpha", "beta")
PACKAGES = {
    "app": "com.silentexec.android.debug",
    "test": "com.silentexec.android.debug.test",
    "alpha": "com.silentexec.fixture.scopedreader.alpha",
    "beta": "com.silentexec.fixture.scopedreader.beta",
}
ROLE_FOR_PACKAGE = {value: key for key, value in PACKAGES.items()}
SECURE = {"enabled_accessibility_services": "null", "accessibility_enabled": "0"}
GLOBAL = {"airplane_mode_on": "1", "mobile_data": "0", "wifi_on": "0"}
FAKE_ADB = "/__scoped_reader_mock_no_real_adb__"
SERIAL = "emulator-5554"


def _fixture_mock(kind, args):
    """A deliberately small command allowlist; all state is synthetic."""
    state_file = Path(os.environ["MOCK_STATE"])
    state = json.loads(state_file.read_text(encoding="ascii"))
    events = state["events"]
    packages = state["packages"]
    paths = state["paths"]

    def finish(code=0, output=""):
        state_file.write_text(json.dumps(state, sort_keys=True), encoding="ascii")
        sys.stdout.write(output)
        return code

    def unexpected():
        # No raw args or paths in output, even for a failing command.
        events.append(["unexpected"])
        return finish(97)

    if kind == "timeout":
        if args == ["15", FAKE_ADB, "-s", SERIAL, "shell", "pm", "list",
                    "packages", "-u", "--user", "0"]:
            phase = "preflight" if state["list_calls"] == 0 else "cleanup"
            state["list_calls"] += 1
            mode = state[phase + "_list"]
            events.append(["list", phase, mode])
            lines = ["package:android",
                     # A similarly prefixed unrelated package must not be
                     # matched by substring or removed by cleanup.
                     "package:com.silentexec.android.debug.extra"]
            lines.extend("package:" + PACKAGES[role] for role in packages)
            if mode == "empty":
                return finish()
            if mode == "malformed":
                lines.append("not a package record")
            elif mode == "no_anchor":
                lines.remove("package:android")
            elif mode == "duplicate_anchor":
                lines.append("package:android")
            elif mode == "embedded_cr":
                lines.append("package:com.example.bad\rname")
            elif mode == "residual":
                lines.append("package:" + PACKAGES["beta"])
            output = "\n".join(lines) + "\n"
            if mode == "partial_error":
                # Even a plausible listing is not authority if the command
                # returned a failure, before install or in final cleanup.
                return finish(1, output)
            if mode == "timeout":
                return finish(124, output)
            return finish(0, output)

        if args[:5] != ["120", FAKE_ADB, "-s", SERIAL, "install"]:
            return unexpected()
        role = next((which for which in ROLES
                     if args[5:] == ["-R"] + (["-t"] if which == "test" else [])
                     + ["--no-streaming", paths[which]]), None)
        if role is None:
            # This fails if -R is missing, -r is added, -t is misplaced,
            # a different path is used, or the exact install shape drifts.
            return unexpected()

        events.append(["install", role])
        if state["collision_install"] == role:
            # An unrelated installation appeared after initial absence proof.
            # Model -R refusing replacement; preserve its foreign ownership.
            packages[role] = "foreign"
        if role in packages:
            events.append(["install_refused", role])
            return finish(1, "Failure\n")
        if state["fail_install"] == role:
            return finish(1, "Failure\n")
        if state["uncertain_install"] == role:
            # The shell returned failure after possible side effects. The
            # runner must not infer this install is owned.
            packages[role] = "uncertain"
            return finish(124)
        packages[role] = "owned"
        return finish(0, "Success\n")

    if kind != "adb":
        return unexpected()

    if len(args) == 4 and args[:3] == ["shell", "pm", "path"]:
        role = ROLE_FOR_PACKAGE.get(args[3])
        if role is None or role not in packages:
            return unexpected()
        events.append(["path", role])
        return finish(0, "package:/data/app/" + role + "/base.apk\n")

    if len(args) == 3 and args[:2] == ["shell", "sha256sum"]:
        role = next((which for which in ROLES
                     if args[2] == "/data/app/" + which + "/base.apk"), None)
        if role is None or role not in packages:
            return unexpected()
        mismatch = state["fail_verify"] == role
        events.append(["hash", role, "mismatch" if mismatch else "match"])
        digest = ("0" * 64 if mismatch else
                  hashlib.sha256(Path(paths[role]).read_bytes()).hexdigest())
        # Only an inert synthetic digest is returned to the real shell check.
        return finish(0, digest + "  mock\n")

    if len(args) == 2 and args[0] == "uninstall":
        role = ROLE_FOR_PACKAGE.get(args[1])
        if role is None or packages.get(role) != "owned":
            return unexpected()
        events.append(["uninstall", role])
        if state["fail_uninstall"] == role:
            return finish(1, "Failure\n")
        del packages[role]
        return finish(0, "Success\n")

    if len(args) == 5 and args[:4] == ["shell", "settings", "delete", "secure"]:
        if args[4] not in SECURE:
            return unexpected()
        events.append(["restore", args[4]])
        state["settings"][args[4]] = "null"
        return finish()
    if len(args) == 6 and args[:4] == ["shell", "settings", "put", "secure"]:
        if args[4] not in SECURE or args[5] != SECURE[args[4]]:
            return unexpected()
        events.append(["restore", args[4]])
        state["settings"][args[4]] = args[5]
        return finish()

    if len(args) == 5 and args[:3] == ["shell", "settings", "get"]:
        zone, key = args[3:]
        if zone == "secure" and key in SECURE:
            events.append(["secure_read", key])
            return finish(1 if state["fail_setting"] == key else 0,
                          state["settings"][key] + "\n")
        if zone == "global" and key in GLOBAL:
            phase = "preflight" if state["list_calls"] == 0 else "cleanup"
            events.append(["offline_read", phase, key])
            failed = state["fail_offline"] == [phase, key]
            # Failure deliberately returns matching text, not an obvious
            # empty/mismatched setting, to test command status handling.
            return finish(1 if failed else 0, GLOBAL[key] + "\n")
        return unexpected()

    if args == ["shell", "cmd", "wifi", "status"]:
        events.append(["wifi_status"])
        return finish(0, "Wi-Fi is disabled\n")
    if args == ["shell", "dumpsys", "connectivity"]:
        events.append(["connectivity"])
        return finish(0, "Active default network: none\n")

    # No instrument, pm clear, force-stop, wildcard uninstall, or other
    # action is permitted by this negative host-only regression.
    return unexpected()


def _unique_index(text, marker):
    if text.count(marker) != 1:
        raise AssertionError("scoped reader fixture boundary changed: " + marker)
    return text.index(marker)


def _runner_excerpt():
    text = RUNNER.read_text(encoding="utf-8")
    read_begin = _unique_index(text, "\nread_setting() {") + 1
    read_end = text.index("\n", read_begin)
    read_setting = text[read_begin:read_end]
    if not read_setting.endswith(" }"):
        raise AssertionError("read_setting boundary changed")
    offline_begin = _unique_index(text, "\noffline() {\n") + 1
    offline_end = _unique_index(text, "\n}\noffline\n") + 2
    if offline_end <= offline_begin:
        raise AssertionError("offline helper boundary changed")
    offline = text[offline_begin:offline_end]
    begin = _unique_index(text, "\nexact_packages_absent() {\n") + 1
    end = _unique_index(text, '\nadb shell pm list instrumentation |')
    body = text[begin:end]
    if (end <= begin or body.count("trap cleanup EXIT") != 1
            or body.count("verify_installed() {") != 1):
        raise AssertionError("install/cleanup fixture boundary changed")
    # The selected real source ends before instrumentation, pm clear,
    # activity startup, event capture, or any other device workflow.
    return read_setting + "\n" + offline + "\noffline\n" + body + "\nexit 0\n"


BOOTSTRAP = r"""set -euo pipefail
# Only the inert extracted shell is exercised here. This synthetic owner
# predicate is not the hosted emulator ownership guard, and cannot reach adb,
# ports, process metadata, or a device. Keep the fake boundary explicit.
assert_owned_emulator() {
    [[ "$MOCK_EMULATOR_OWNER" == owned &&
       "$adb_bin" == /__scoped_reader_mock_no_real_adb__ &&
       "$serial" == emulator-5554 ]]
}
adb() {
    assert_owned_emulator || return 1
    "$MOCK_PYTHON" "$MOCK_SCRIPT" --scoped-reader-mock adb "$@"
}
timeout() {
    assert_owned_emulator || return 1
    "$MOCK_PYTHON" "$MOCK_SCRIPT" --scoped-reader-mock timeout "$@"
}
adb_bin=/__scoped_reader_mock_no_real_adb__
serial=emulator-5554
pkg=com.silentexec.android.debug
test_pkg=com.silentexec.android.debug.test
alpha=com.silentexec.fixture.scopedreader.alpha
beta=com.silentexec.fixture.scopedreader.beta
fixture="$RUNNER_TEMP/fixtures"
old_services=null
old_enabled=0
"""


@unittest.skipUnless(os.name == "posix", "Hosted Bash regression requires POSIX")
class ScopedReaderCleanupTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.bash = shutil.which("bash")
        if not cls.bash:
            raise AssertionError("Bash required for scoped-reader host regression")
        # Only ordinary host utilities used by the exact extracted shell.
        # Do not expose adb, curl, other device tools, or inherited PATH.
        cls.host_tools = {}
        for command in ("rm", "tr", "cut", "grep", "sha256sum"):
            location = shutil.which(command)
            if not location:
                raise AssertionError("Missing host utility " + command)
            cls.host_tools[command] = location
        cls.shell = BOOTSTRAP + _runner_excerpt()

    def run_case(self, *, mock_owner="owned", **overrides):
        with tempfile.TemporaryDirectory(prefix="scoped-reader-cleanup-") as directory:
            root = Path(directory)
            isolated_bin = root / "bin"
            isolated_bin.mkdir()
            for command, path in self.host_tools.items():
                (isolated_bin / command).symlink_to(Path(path).resolve())

            runner_temp = root / "runner"
            fixture = runner_temp / "fixtures"
            fixture.mkdir(parents=True)
            paths = {
                "app": runner_temp / "host.apk",
                "test": runner_temp / "test.apk",
                "alpha": fixture / "alpha.apk",
                "beta": fixture / "beta.apk",
            }
            for role, path in paths.items():
                path.write_bytes(("inert synthetic bytes for " + role).encode("ascii"))
            captures = [runner_temp / "scoped-reader-activity-events.txt",
                        runner_temp / "scoped-reader-instrumentation.txt"]
            for path in captures:
                path.write_text("inert synthetic capture", encoding="ascii")
            keep = runner_temp / "unrelated-keep.txt"
            keep.write_text("unrelated sentinel", encoding="ascii")

            state = {
                "events": [],
                "packages": {},
                "paths": {role: str(path) for role, path in paths.items()},
                "settings": dict(SECURE),
                "list_calls": 0,
                "preflight_list": "ok",
                "cleanup_list": "ok",
                "fail_verify": None,
                "fail_install": None,
                "uncertain_install": None,
                "collision_install": None,
                "fail_uninstall": None,
                "fail_setting": None,
                "fail_offline": None,
            }
            state.update(overrides)
            state_file = root / "state.json"
            state_file.write_text(json.dumps(state, sort_keys=True), encoding="ascii")
            script = root / "fixture.sh"
            script.write_text(self.shell, encoding="utf-8")
            # No inherited SDK, ADB, credential, network, shell startup,
            # Python import, or user HOME environment variables.
            env = {
                "PATH": str(isolated_bin), "HOME": str(root), "LANG": "C",
                "LC_ALL": "C", "PYTHONDONTWRITEBYTECODE": "1",
                "MOCK_PYTHON": sys.executable, "MOCK_SCRIPT": str(Path(__file__).resolve()),
                "MOCK_STATE": str(state_file), "RUNNER_TEMP": str(runner_temp),
                "MOCK_EMULATOR_OWNER": mock_owner,
                "SMOKE_APK": str(paths["app"]), "SMOKE_TEST_APK": str(paths["test"]),
            }
            result = subprocess.run([self.bash, "--noprofile", "--norc", str(script)],
                                    cwd=root, env=env, capture_output=True, text=True,
                                    encoding="utf-8", timeout=20)
            final = json.loads(state_file.read_text(encoding="ascii"))
            self.assertNotEqual(result.returncode, 0, "negative case must fail closed")
            self.assertNotIn("SCOPED_READER_EXACT_CLEANUP_PASS", result.stdout)
            self.assertNotIn("SCOPED_READER_NATIVE_SCOPE_CASE_PASS", result.stdout)
            self.assertNotIn("package:", result.stdout + result.stderr)
            self.assertNotIn(["unexpected"], final["events"], "unexpected mock command")
            self.assertEqual(keep.read_text(encoding="ascii"), "unrelated sentinel")
            final["captures_removed"] = all(not path.exists() for path in captures)
            return final

    @staticmethod
    def roles(final, kind):
        return [event[1] for event in final["events"] if event[0] == kind]

    def assert_cleanup(self, final, installs, hashes, uninstalls, remaining=None):
        self.assertEqual(self.roles(final, "install"), list(installs))
        self.assertEqual(self.roles(final, "path"), list(hashes))
        self.assertEqual(self.roles(final, "hash"), list(hashes))
        self.assertEqual(self.roles(final, "uninstall"), list(uninstalls))
        self.assertEqual(final["packages"], remaining or {})
        self.assertTrue(final["captures_removed"])
        self.assertEqual(final["settings"], SECURE)
        self.assertEqual(self.roles(final, "restore"), list(SECURE))
        self.assertEqual(self.roles(final, "secure_read"), list(SECURE))
        self.assertEqual(self.roles(final, "list"), ["preflight", "cleanup"])
        # Actual offline() runs before install and again during cleanup,
        # even after another failure. It may abort early on a probe error.
        self.assertIn(["offline_read", "cleanup", "airplane_mode_on"],
                      final["events"])

    def test_successful_install_then_hash_mismatch_still_removes_owned_package(self):
        for index, role in enumerate(ROLES):
            with self.subTest(role=role):
                admitted = ROLES[:index + 1]
                final = self.run_case(fail_verify=role)
                self.assert_cleanup(final, admitted, admitted, reversed(admitted))
                self.assertIn(["hash", role, "mismatch"], final["events"])

    def test_failed_install_does_not_claim_or_remove_uninstalled_role(self):
        for index, role in enumerate(ROLES):
            with self.subTest(role=role):
                prior = ROLES[:index]
                final = self.run_case(fail_install=role)
                self.assert_cleanup(final, ROLES[:index + 1], prior, reversed(prior))

    def test_nonreplacing_collision_and_uncertain_install_preserve_unowned_role(self):
        for mode, owner in (("collision_install", "foreign"),
                            ("uncertain_install", "uncertain")):
            with self.subTest(mode=mode):
                role = "beta"
                final = self.run_case(**{mode: role})
                self.assert_cleanup(final, ROLES, ROLES[:-1], reversed(ROLES[:-1]),
                                    {role: owner})

    def assert_preflight_denial(self, final, packages=None):
        for kind in ("install", "path", "hash", "uninstall", "restore", "secure_read"):
            self.assertEqual(self.roles(final, kind), [], kind)
        self.assertEqual(final["packages"], packages or {})
        self.assertFalse(final["captures_removed"])
        self.assertNotIn(["offline_read", "cleanup", "airplane_mode_on"],
                         final["events"])

    def test_synthetic_owner_denial_never_reaches_mock_device_commands(self):
        final = self.run_case(mock_owner="unowned")
        self.assert_preflight_denial(final)
        self.assertEqual(final["events"], [])

    def test_preflight_requires_successful_well_formed_anchored_listing(self):
        for mode in ("partial_error", "timeout", "empty", "malformed",
                     "no_anchor", "duplicate_anchor", "embedded_cr"):
            with self.subTest(mode=mode):
                final = self.run_case(preflight_list=mode)
                self.assert_preflight_denial(final)
                self.assertEqual(self.roles(final, "list"), ["preflight"])

    def test_preflight_denies_each_exact_existing_package(self):
        for role in ROLES:
            with self.subTest(role=role):
                present = {role: "foreign"}
                final = self.run_case(packages=present)
                self.assert_preflight_denial(final, present)
                self.assertEqual(self.roles(final, "list"), ["preflight"])

    def test_cleanup_package_list_failure_or_residual_cannot_report_success(self):
        # All mocked installs/hashes pass, then a synthetic exit 0 exercises
        # the exact cleanup trap, without any actual app/test setup or action.
        for mode in ("partial_error", "timeout", "empty", "malformed",
                     "no_anchor", "duplicate_anchor", "embedded_cr", "residual"):
            with self.subTest(mode=mode):
                final = self.run_case(cleanup_list=mode)
                self.assert_cleanup(final, ROLES, ROLES, reversed(ROLES))
        final = self.run_case(fail_uninstall="beta")
        self.assert_cleanup(final, ROLES, ROLES, reversed(ROLES), {"beta": "owned"})

    def test_cleanup_setting_read_failure_with_matching_text_cannot_report_success(self):
        for key in SECURE:
            with self.subTest(key=key):
                final = self.run_case(fail_setting=key)
                self.assert_cleanup(final, ROLES, ROLES, reversed(ROLES))

    def test_offline_read_failure_with_matching_text_denies_preflight_and_cleanup(self):
        for key in GLOBAL:
            with self.subTest(phase="preflight", key=key):
                final = self.run_case(fail_offline=["preflight", key])
                self.assert_preflight_denial(final)
                self.assertEqual(self.roles(final, "list"), [])
                self.assertIn(["offline_read", "preflight", key], final["events"])
            with self.subTest(phase="cleanup", key=key):
                final = self.run_case(fail_offline=["cleanup", key])
                self.assert_cleanup(final, ROLES, ROLES, reversed(ROLES))
                self.assertIn(["offline_read", "cleanup", key], final["events"])


if __name__ == "__main__":
    if len(sys.argv) >= 3 and sys.argv[1] == "--scoped-reader-mock":
        raise SystemExit(_fixture_mock(sys.argv[2], sys.argv[3:]))
    unittest.main()
