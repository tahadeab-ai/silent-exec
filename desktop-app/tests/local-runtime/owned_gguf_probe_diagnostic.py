#!/usr/bin/env python3
"""Synthetic-only diagnosis of the exact failed native probe preflight.

Load the reviewed parent source as an inert, hash-pinned module. Never call
its main, download/stage helpers, actual model test, or network APIs. Reuse
its exact binary admission and exact synthetic run_test. Only fixed phase
codes and bounded non-sensitive fixture assertion categories leave the runner.
"""
import hashlib
import os
from pathlib import Path
import re
import stat
import sys
import tempfile
import types

SOURCE = Path(__file__).resolve(strict=True).parent
PARENT = SOURCE / "owned_gguf_qualification.py"
PARENT_SIZE = 9627
PARENT_SHA = "3a21d085f595e50e89a3d10af7ddadb2e548a3a06ed743101da006300870605f"
DIAG_BRANCH = "refs/heads/qual/native-real-probe-modern-layout-331959-v1"
TARGET_TRIPLE = "x86_64-pc-windows-msvc"
PROBE_LOG = "native-probe-test.log"
MAX_LOG = 128 * 1024

class DiagnosticFailure(Exception):
    pass

def mark(code):
    # Every caller supplies a fixed literal or a bounded whitelisted category.
    print("SILENTEXEC_PROBE_DIAG_" + code, flush=True)

def require(ok, code):
    if not ok:
        raise DiagnosticFailure(code)

def parent_module():
    data = PARENT.read_bytes().replace(b"\r\n", b"\n")
    require(len(data) == PARENT_SIZE and hashlib.sha256(data).hexdigest() == PARENT_SHA,
            "PARENT_SOURCE_IDENTITY_FAIL")
    mod = types.ModuleType("reviewed_native_probe_parent")
    mod.__file__ = str(PARENT)
    sys.modules[mod.__name__] = mod
    exec(compile(data, str(PARENT), "exec"), mod.__dict__)
    require(mod.PROBE_TEST ==
            "local_chat::live::llama_candidate::tests::synthetic_probe_requires_complete_curl_and_exact_b13368_error_shape"
            and mod.PROBE_MARKERS == ["SILENTEXEC_NATIVE_REAL_PROBE_RESPONSE_REGRESSION_PASS"],
            "PARENT_PROBE_IDENTITY_FAIL")
    mark("PARENT_SOURCE_IDENTITY_PASS")
    return mod

def exact_directory_components(repo, target):
    # Each component is a regular non-reparse directory below the canonical
    # checkout root. Resolve only after rejecting a link/reparse at this step;
    # don't accept expected and actual paths resolving through one redirect.
    require(repo.is_absolute() and target.is_absolute(), "TARGET_COMPONENT_ABSOLUTE_FAIL")
    relative = target.relative_to(repo)
    require(relative.parts and all(part not in ("", ".", "..") for part in relative.parts),
            "TARGET_COMPONENT_RELATIVE_FAIL")
    current = repo
    for part in (None, *relative.parts):
        if part is not None:
            current = current / part
        meta = current.lstat()
        require(stat.S_ISDIR(meta.st_mode) and not current.is_symlink() and
                not (meta.st_file_attributes & 0x400), "TARGET_COMPONENT_REPARSE_OR_NONDIR")
        resolved = current.resolve(strict=True)
        require(resolved == current and (part is None or resolved.parent == current.parent),
                "TARGET_COMPONENT_CANONICAL_FAIL")
    require(current == target, "TARGET_COMPONENT_DESCENDANT_FAIL")
    return current

def modern_artifact_target(raw, build_root, package, crate):
    # Pinned Cargo 1.101 compilation_files.rs Metadata::pkg_dir and
    # c_extra_filename both use the identical 16-hex unit_id for tests.
    # The emitted filename constrains a single package/unit/out directory;
    # no search, legacy deps fallback, or arbitrary parent admission.
    pattern = re.escape(crate) + r"-([0-9a-f]{16})\.exe"
    match = re.fullmatch(pattern, Path(raw).name)
    require(match is not None, "MODERN_TEST_BASENAME_FAIL")
    return build_root / package / match[1] / "out", pattern

def image_check(parent, raw, build_root, package, crate, role):
    # Same exact original admission, with independent component-wise
    # no-reparse admission of Cargo 1.101's proven modern layout.
    path = Path(raw)
    absolute = path.is_absolute()
    target = None
    pattern = re.escape(crate) + r"-([0-9a-f]{16})\.exe"
    try:
        target, pattern = modern_artifact_target(raw, build_root, package, crate)
        expected = exact_directory_components(SOURCE.parents[2], target)
        target_exists = True
        mark(role + "_TARGET_COMPONENTS_PASS")
    except (OSError, ValueError, DiagnosticFailure):
        target_exists = False
        expected = None
        mark(role + "_TARGET_COMPONENTS_FAIL")
    try:
        parent_match = absolute and expected is not None and path.parent == expected and path.parent.resolve(strict=True) == expected
    except OSError:
        parent_match = False
    name_match = re.fullmatch(pattern, path.name) is not None
    # Do not inspect a path outside the admitted exact parent.
    regular = nonreparse = False
    if parent_match and name_match:
        try:
            metadata = path.lstat()
            regular = stat.S_ISREG(metadata.st_mode) and not path.is_symlink()
            nonreparse = regular and not (metadata.st_file_attributes & 0x400)
        except OSError:
            regular = nonreparse = False
    fields = [absolute, target_exists, parent_match, name_match, regular, nonreparse]
    mark(role + "_IMAGE_FLAGS_" + "".join("1" if v else "0" for v in fields))
    # If the expected basename is wrong, disclose only known crate spelling
    # shape and digest-width category, never the path or filename.
    shape = re.fullmatch(r"(silent[-_]exec[-_](?:pc|desktop))-([0-9a-f]+)\.exe", path.name)
    if shape is None:
        mark(role + "_IMAGE_NAME_OTHER")
    else:
        spelling = "UNDERSCORE" if "_" in shape[1] and "-" not in shape[1] else "HYPHEN" if "-" in shape[1] and "_" not in shape[1] else "MIXED"
        width = "16" if len(shape[2]) == 16 else "OTHER"
        mark(role + "_IMAGE_NAME_" + spelling + "_HASH_" + width)
    if not all(fields):
        mark(role + "_IMAGE_ADMISSION_FAIL")
        return None
    try:
        image = parent.exact_binary(raw, target, pattern)
        require(image.parent == exact_directory_components(SOURCE.parents[2], target),
                role + "_IMAGE_COMPONENTS_CHANGED")
    except parent.Failure:
        mark(role + "_IMAGE_ADMISSION_FAIL")
        return None
    except (OSError, ValueError, DiagnosticFailure):
        mark(role + "_IMAGE_OS_FAIL")
        return None
    mark(role + "_IMAGE_ADMISSION_PASS")
    return image

# Exact known fixed failures from parent run_test, never arbitrary exception
# strings. Only the last four occur after verified child exit and can inspect
# the private bounded synthetic test log.
RUN_FAILURES = {
    "Native system root": "SYSTEM_ROOT_FAIL",
    "Native test deadline": "TEST_DEADLINE_FAIL",
    "Native test log bound": "TEST_LOG_BOUND_FAIL",
    "Native test child reap unverified": "CHILD_REAP_UNVERIFIED",
    "Native marker sequence invalid": "MARKER_SEQUENCE_FAIL",
    "Native failure category invalid": "MARKER_CATEGORY_FAIL",
    "Native exact test failed/incomplete": "EXACT_TEST_INCOMPLETE",
    "Native exact result count invalid": "EXACT_RESULT_COUNT_FAIL",
    "Native exact test row invalid": "EXACT_TEST_ROW_FAIL",
}
REAPED_LOG_FAILURES = {
    "MARKER_SEQUENCE_FAIL", "MARKER_CATEGORY_FAIL", "EXACT_TEST_INCOMPLETE",
    "EXACT_RESULT_COUNT_FAIL", "EXACT_TEST_ROW_FAIL",
}
FIXED_ASSERTIONS = {
    "Synthetic probe owned transfer cleanup unverified": "RUST_TRANSFER_CLEANUP",
    "Synthetic probe transfer never launched": "RUST_TRANSFER_NOT_LAUNCHED",
    "Synthetic probe response classification mismatch": "RUST_CLASSIFICATION",
    "Cancelled pre-spawn probe dispatched": "RUST_CANCEL_DISPATCH",
    "Expired pre-spawn probe dispatched": "RUST_DEADLINE_DISPATCH",
    "Synthetic llama accept failed": "RUST_PEER_ACCEPT",
}
SAFE_VALUE = re.compile(r"(?:Ok\([0-9]{1,7}\)|Err\((?:Cancelled|Deadline|InvalidInput|Spawn|Io|Http|ResponseLimit|Parser|Cleanup)\)|None|Some\((?:[0-9]{1,7}|Healthy|Warming|AuthRejected|ModelReady)\)|true|false)")

def reaped_log(root, parent):
    # Called only for the original parent failures reached after exact child
    # exit and bounded log admission. Do not disclose log lines, paths, keys,
    # raw response strings, or arbitrary panic messages.
    log = root / PROBE_LOG
    require(log.is_file() and not log.is_symlink() and
            not (log.stat().st_file_attributes & 0x400), "REAPED_LOG_UNAVAILABLE")
    with log.open("rb") as source:
        data = source.read(MAX_LOG + 1)
    require(len(data) <= MAX_LOG, "REAPED_LOG_BOUND_FAIL")
    try:
        lines = data.decode("utf-8", errors="strict").replace("\r\n", "\n").splitlines()
    except UnicodeError:
        mark("REAPED_LOG_UTF8_FAIL")
        return
    prefix = f"test {parent.PROBE_TEST} ... "
    normalized = [line[len(prefix):] if line.startswith(prefix) else line for line in lines]
    flags = [
        lines.count("running 1 test") == 1,
        sum(line.startswith(prefix) for line in lines) == 1,
        normalized.count("ok") == 1,
        normalized.count("FAILED") == 1,
        normalized.count(parent.PROBE_MARKERS[0]) == 1,
        any(re.fullmatch(r"test result: ok\. 1 passed; 0 failed; 0 ignored; 0 measured; \d+ filtered out; finished in [0-9.]+s", x) for x in lines),
        any(re.fullmatch(r"test result: FAILED\. 0 passed; 1 failed; 0 ignored; 0 measured; \d+ filtered out; finished in [0-9.]+s", x) for x in lines),
    ]
    mark("REAPED_TEST_FLAGS_" + "".join("1" if v else "0" for v in flags))
    # Only known source filename and a bounded line number from the public
    # parent source, without filesystem path, message text or backtrace.
    found = set()
    for line in lines:
        for match in re.finditer(r"chat_llama_candidate\.rs:(\d{1,4}):\d{1,4}", line):
            n = int(match[1])
            if 1 <= n <= 1200:
                found.add(n)
    for n in sorted(found)[:4]:
        mark("RUST_CANDIDATE_LINE_" + str(n))
    for literal, category in FIXED_ASSERTIONS.items():
        if any(literal in line for line in lines):
            mark(category)
    for side in ("left", "right"):
        values = {m[1] for line in lines if (m := re.fullmatch(r"\s*" + side + r":\s*(.+)\s*", line))
                  and SAFE_VALUE.fullmatch(m[1])}
        if len(values) == 1:
            value = next(iter(values))
            # Strict regex above admits only non-sensitive enum/count values.
            mark("RUST_ASSERT_" + side.upper() + "_" + value.replace("(", "_").replace(")", ""))
    if not found:
        mark("RUST_PANIC_LOCATION_UNAVAILABLE")

def main():
    require(sys.platform == "win32" and os.environ.get("GITHUB_ACTIONS") == "true" and
            os.environ.get("RUNNER_OS") == "Windows" and
            os.environ.get("SILENTEXEC_NATIVE_REAL_QUALIFICATION") == "1" and
            os.environ.get("GITHUB_REF") == DIAG_BRANCH and
            os.environ.get("GITHUB_RUN_ATTEMPT") == "1", "HOSTED_ADMISSION_FAIL")
    require(len(sys.argv) == 3, "ARGUMENT_COUNT_FAIL")
    mark("HOSTED_ADMISSION_PASS")
    parent = parent_module()
    repo = SOURCE.parents[2]
    # Both exact original admissions are independently diagnosed. If only
    # core image admission fails, the independently admitted desktop probe
    # can still be tested safely; overall original gate remains failed.
    core_build = repo/"core-rust"/"target"/TARGET_TRIPLE/"debug"/"build"
    desktop_build = repo/"desktop-app"/"src-tauri"/"target"/TARGET_TRIPLE/"debug"/"build"
    core = image_check(parent,sys.argv[1],core_build,"silent-exec-pc","silent_exec_pc","CORE")
    desktop = image_check(parent,sys.argv[2],desktop_build,"silent-exec-desktop","silent_exec_desktop","DESKTOP")
    require(desktop is not None, "DESKTOP_PROBE_NOT_ADMITTED")
    try:
        holder = parent.load_holder()
    except parent.Failure:
        raise DiagnosticFailure("HOLDER_IDENTITY_FAIL") from None
    except OSError:
        raise DiagnosticFailure("HOLDER_SOURCE_OS_FAIL") from None
    except Exception:
        raise DiagnosticFailure("HOLDER_LOAD_UNKNOWN_FAIL") from None
    mark("HOLDER_IDENTITY_PASS")
    try:
        holder.hosted()
    except Exception:
        raise DiagnosticFailure("HOLDER_HOST_FAIL") from None
    mark("HOLDER_IDENTITY_AND_HOST_PASS")
    runner = Path(os.environ["RUNNER_TEMP"])
    require(runner.is_absolute() and runner.is_dir() and not runner.is_symlink() and
            not (runner.stat().st_file_attributes & 0x400), "RUNNER_TEMP_ADMISSION_FAIL")
    fixture = Path(tempfile.mkdtemp(prefix="silentexec-native-probe-regression-",dir=runner))
    mark("SYNTHETIC_ROOT_CREATED")
    # Recheck the same exact directory chain and image immediately before
    # the original supervised synthetic launch. Not a hostile-host lock.
    try:
        target, pattern = modern_artifact_target(str(desktop),desktop_build,"silent-exec-desktop","silent_exec_desktop")
        expected = exact_directory_components(repo,target)
        current = parent.exact_binary(str(desktop),expected,pattern)
        require(current == desktop,"DESKTOP_PRESPAWN_IMAGE_CHANGED")
    except Exception:
        raise DiagnosticFailure("DESKTOP_PRESPAWN_REVALIDATION_FAIL") from None
    mark("DESKTOP_PRESPAWN_REVALIDATION_PASS")
    mark("EXACT_PROBE_ATTEMPT")
    try:
        parent.run_test(desktop,fixture,parent.PROBE_TEST,180,PROBE_LOG,
                        parent.PROBE_MARKERS,"probe",ignored=False)
    except parent.Failure as error:
        category = RUN_FAILURES.get(str(error), "UNKNOWN_PARENT_FAILURE")
        mark(category)
        if category in REAPED_LOG_FAILURES:
            reaped_log(fixture,parent)
        raise DiagnosticFailure("EXACT_PARENT_PROBE_FAILED") from None
    except OSError:
        raise DiagnosticFailure("EXACT_PARENT_PROBE_OS_FAIL_CLEANUP_UNVERIFIED") from None
    except UnicodeError:
        raise DiagnosticFailure("EXACT_PARENT_PROBE_LOG_UTF8_FAIL") from None
    except Exception:
        raise DiagnosticFailure("EXACT_PARENT_PROBE_UNKNOWN_FAIL_CLEANUP_UNVERIFIED") from None
    mark("EXACT_PARENT_PROBE_PASS")
    require(core is not None, "CORE_IMAGE_ORIGINAL_GATE_FAIL")
    mark("ORIGINAL_PREFLIGHT_PASS_NO_ARTIFACT_TRANSFER")

if __name__ == "__main__":
    try:
        main()
    except DiagnosticFailure as error:
        # DiagnosticFailure is raised only with fixed codes above.
        mark(str(error))
        sys.exit(1)
    except OSError:
        mark("UNEXPECTED_OS_FAIL")
        sys.exit(1)
    except Exception:
        mark("UNEXPECTED_FIXED_FAIL")
        sys.exit(1)
