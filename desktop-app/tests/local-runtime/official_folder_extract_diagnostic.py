#!/usr/bin/env python3
"""Synthetic-only diagnostic for the exact hosted .NET extraction boundary.

No official archive/model transfer, Rust compile/test, native runtime launch,
user path, production capability, or uploaded artifact.
"""
import hashlib
import io
import os
from pathlib import Path
import re
import secrets
import stat
import subprocess
import sys
import tempfile
import time
import types
import zipfile

REPO = "tahadeab-ai/silent-exec"
BRANCH = "refs/heads/qual/extractor-diagnostic-d67d-v1"
INVENTORY_NAME = "runtime_archive_inventory.py"
INVENTORY_SIZE = 15272
INVENTORY_SHA = "366f82c78b525deed3dc86f6d6866a44139a919fc8cdc8fd85b1fd7d3e8a4b35"
EXTRACTOR_NAME = "official_folder_extract_diagnostic.ps1"
EXTRACTOR_SIZE = 6286
EXTRACTOR_SHA = "5d4111500ada3c9bfee64742fd85e48a1e579b4c5e6f5e0afecee6614bb0cf2b"
ZIP_NAME = "llama-b13368-bin-win-cpu-x64.zip"  # same fixture pathname, NOT real bytes
ZIP_SIZE = 260
ZIP_SHA = "13d737fcf138a35d5bd1c70c5f40929437f9c3b7638775e77b57ad7aab1143dc"
ZIP_HEX = "504b03041400000000000000210034a43a9111000000110000000d000000666978747572652d612e747874496e657274206669787475726520412e0a504b0304140000000000000021006d1a7c9311000000110000000d000000666978747572652d622e747874496e657274206669787475726520422e0a504b010214001400000000000000210034a43a9111000000110000000d0000000000000000002000000000000000666978747572652d612e747874504b01021400140000000000000021006d1a7c9311000000110000000d000000000000000000200000003c000000666978747572652d622e747874504b0506000000000200020076000000780000000000"
ENTRIES = {
    "fixture-a.txt": (b"Inert fixture A.\n", "07b8891c1a91328fe7502e549f451cb02cd9eec2e703206bbe55a9fd49693ad9"),
    "fixture-b.txt": (b"Inert fixture B.\n", "a9a133735bf7af168b9045d98a02fbb4813505f3b37757eb91f6d264b2676c1f"),
}
MAX_CHILD_OUTPUT = 256 * 1024
MARKS = [
    "EXTRACTOR_DIAG_ENTRY", "EXTRACTOR_DIAG_PATHS_PASS", "EXTRACTOR_DIAG_ARCHIVE_SHA_PASS",
    "EXTRACTOR_DIAG_OWNER_SID_PASS", "EXTRACTOR_DIAG_ACL_DESCRIPTOR_PASS", "EXTRACTOR_DIAG_ACL_SET_PASS",
    "EXTRACTOR_DIAG_ACL_PRECHECK_PASS", "EXTRACTOR_DIAG_DOTNET_EXTRACT_PASS",
    "EXTRACTOR_DIAG_ACL_POSTCHECK_PASS", "EXTRACTOR_DIAG_PASS",
]
FAIL = re.compile(r"EXTRACTOR_DIAG_FAIL (ENTRY|PATHS|ARCHIVE_SHA|OWNER_SID|ACL_DESCRIPTOR(?:_NEW|_OWNER|_PROTECT|_RULE)?|ACL_SET|ACL_PRECHECK(?:_READ|_OWNER|_IDENTITIES|_RULES)?|DOTNET_EXTRACT|ACL_POSTCHECK(?:_READ|_OWNER|_IDENTITIES|_RULES)?) (OTHER|UNAUTHORIZED|SECURITY|COMMAND_MISSING|METHOD_MISSING|TYPE_LOAD|IO|ARGUMENT|METHOD_INVOCATION)\Z")


class DiagnosticFailure(Exception):
    pass


def require(ok):
    if not ok:
        raise DiagnosticFailure()


def exact_source(name, size, sha):
    path = Path(__file__).with_name(name)
    with path.open("rb") as stream:
        raw = stream.read(size * 2 + 1)
    require(len(raw) <= size * 2)
    if len(raw) != size or hashlib.sha256(raw).hexdigest() != sha:
        raw = raw.replace(b"\r\n", b"\n")
    require(len(raw) == size and hashlib.sha256(raw).hexdigest() == sha)
    return path, raw


def load_inventory():
    path, raw = exact_source(INVENTORY_NAME, INVENTORY_SIZE, INVENTORY_SHA)
    module = types.ModuleType("silentexec_extractor_diagnostic_inventory")
    module.__file__ = str(path)
    exec(compile(raw, INVENTORY_NAME, "exec"), module.__dict__)
    return module


def namespace(path, expected):
    metadata = path.lstat()
    require(stat.S_ISDIR(metadata.st_mode) and not getattr(metadata, "st_file_attributes", 0) & 0x400 and
            path.resolve(strict=True) == path)
    names = []
    for item in path.iterdir():
        require(len(names) < len(expected))
        names.append(item.name)
    require(sorted(names) == sorted(expected))


def run_child(args, cwd, env):
    # Same child command, environment, creation flags and 120s boundary as
    # the original. Unlike production fixture, retain bounded diagnostic
    # output after a failed exit so the fixed child stage can be classified.
    deadline = time.monotonic() + 120
    with tempfile.TemporaryFile() as output:
        try:
            child = subprocess.Popen([str(arg) for arg in args], cwd=str(cwd), env=env,
                shell=False, close_fds=True, creationflags=0x8,
                stdin=subprocess.DEVNULL, stdout=output, stderr=subprocess.STDOUT)
        except OSError:
            return "START_ERROR", b""
        status = None
        try:
            while child.poll() is None:
                if time.monotonic() >= deadline:
                    status = "TIMEOUT"
                    break
                if os.fstat(output.fileno()).st_size > MAX_CHILD_OUTPUT:
                    status = "OUTPUT_BOUND"
                    break
                time.sleep(0.05)
            if status is None:
                if time.monotonic() >= deadline:
                    status = "TIMEOUT"
                elif os.fstat(output.fileno()).st_size > MAX_CHILD_OUTPUT:
                    status = "OUTPUT_BOUND"
                else:
                    status = "EXIT_ZERO" if child.returncode == 0 else "EXIT_NONZERO"
        finally:
            if child.poll() is None:
                child.kill()
                child.wait(timeout=10)
        require(child.poll() is not None)
        output.seek(0)
        return status, output.read(MAX_CHILD_OUTPUT + 1)


def classify(status, raw):
    print("DIAG_CHILD_STATUS " + status, flush=True)
    try:
        lines = raw.decode("utf-8", errors="strict").splitlines()
    except UnicodeError:
        print("DIAG_CHILD_OUTPUT_UNCLASSIFIED", flush=True)
        return False
    prefix = 0
    for expected in MARKS:
        if prefix >= len(lines) or lines[prefix] != expected:
            break
        print(expected, flush=True)
        prefix += 1
    failure = FAIL.fullmatch(lines[prefix]) if len(lines) == prefix + 1 else None
    phases = ["ENTRY", "PATHS", "ARCHIVE_SHA", "OWNER_SID", "ACL_DESCRIPTOR", "ACL_SET",
              "ACL_PRECHECK", "DOTNET_EXTRACT", "ACL_POSTCHECK"]
    if failure is not None and prefix < len(phases) and (
            failure.group(1) == phases[prefix] or failure.group(1).startswith(phases[prefix] + "_")):
        print(lines[prefix], flush=True)
    else:
        if prefix == 0:
            print("DIAG_CHILD_NO_SCRIPT_ENTRY", flush=True)
        if len(lines) != prefix:
            print("DIAG_CHILD_OUTPUT_UNCLASSIFIED", flush=True)
    return status == "EXIT_ZERO" and prefix == len(MARKS) and len(lines) == len(MARKS)


def destination_state(win, inv, path):
    try:
        metadata = path.lstat()
        require(stat.S_ISDIR(metadata.st_mode) and not getattr(metadata, "st_file_attributes", 0) & 0x400 and
                path.resolve(strict=True) == path)
        names = []
        for item in path.iterdir():
            require(len(names) < len(ENTRIES) and item.name in ENTRIES)
            names.append(item.name)
        require(len(names) == len(set(names)))
    except Exception:
        return "UNEXPECTED_NAMESPACE", []
    if not names:
        return "EMPTY", []
    identities = []
    try:
        for name in sorted(names):
            data, sha = ENTRIES[name]
            with win.lock_verified(path / name, len(data), sha, None) as held:
                identity = inv.file_id(win, held)
                require(all(identity != prior[1] for prior in identities))
                identities.append((name, identity))
    except Exception:
        return "OUTPUT_BYTES_UNVERIFIED", []
    return ("EXACT" if len(names) == len(ENTRIES) else "EXPECTED_PARTIAL"), identities


def run():
    require(len(sys.argv) == 1 and os.name == "nt" and sys.maxsize > 2**32 and
            os.environ.get("GITHUB_ACTIONS") == "true" and os.environ.get("RUNNER_OS") == "Windows" and
            os.environ.get("GITHUB_REPOSITORY") == REPO and os.environ.get("GITHUB_REF") == BRANCH and
            os.environ.get("GITHUB_EVENT_NAME") == "push" and os.environ.get("GITHUB_RUN_ATTEMPT") == "1")
    runner = Path(os.environ["RUNNER_TEMP"])
    system = Path(os.environ["SystemRoot"])
    pwsh = Path(os.environ["ProgramFiles"]) / "PowerShell" / "7" / "pwsh.exe"
    require(runner.is_absolute() and system.is_absolute() and pwsh.is_absolute())
    inv = load_inventory()
    holder = inv.load_holder()
    frozen = holder.frozen_helpers()
    frozen.real_dir(runner)
    runner = runner.resolve(strict=True)
    frozen.regular(pwsh)
    require(pwsh.resolve(strict=True) == pwsh)
    extractor, _ = exact_source(EXTRACTOR_NAME, EXTRACTOR_SIZE, EXTRACTOR_SHA)
    frozen.regular(extractor)
    # Exact static inert ZIP bytes; standard library validates complete
    # member inventory and each content/CRC before the held fixture.
    raw = bytes.fromhex(ZIP_HEX)
    require(len(raw) == ZIP_SIZE and hashlib.sha256(raw).hexdigest() == ZIP_SHA)
    with zipfile.ZipFile(io.BytesIO(raw)) as archive:
        infos = archive.infolist()
        require([info.filename for info in infos] == sorted(ENTRIES) and len(infos) == len(ENTRIES))
        for info in infos:
            data, sha = ENTRIES[info.filename]
            require(info.orig_filename == info.filename and not info.is_dir() and
                    info.compress_type == zipfile.ZIP_STORED and info.flag_bits == 0 and
                    info.file_size == info.compress_size == len(data) and
                    archive.read(info) == data and hashlib.sha256(data).hexdigest() == sha)
    print("DIAG_TINY_ZIP_PIN_PASS", flush=True)
    # Identical to original official driver except this workflow's branch.
    env = {
        "SystemRoot": str(system), "WINDIR": str(system),
        "PATH": str(system / "System32") + os.pathsep + str(system),
        "TEMP": str(runner), "TMP": str(runner), "RUNNER_TEMP": str(runner),
        "GITHUB_ACTIONS": "true", "RUNNER_OS": "Windows",
        "GITHUB_REPOSITORY": REPO, "GITHUB_REF": BRANCH,
        "GITHUB_EVENT_NAME": "push", "GITHUB_RUN_ATTEMPT": "1",
    }
    root = runner / (holder.ROOT_PREFIX + secrets.token_hex(16))
    root.mkdir()
    root = holder.validated_root(root)
    downloads = root / "downloads"
    downloads.mkdir()
    frozen.real_dir(downloads)
    archive_path = downloads / ZIP_NAME
    with archive_path.open("xb") as file:
        file.write(raw)
        file.flush()
        os.fsync(file.fileno())
    extracted = root / "extracted"
    extracted.mkdir()
    frozen.real_dir(extracted)
    namespace(extracted, [])
    namespace(root, ["downloads", "extracted"])
    namespace(downloads, [ZIP_NAME])
    win = frozen.WindowsKernel()
    with win.lock_verified(archive_path, ZIP_SIZE, ZIP_SHA, b"PK\x03\x04") as archive:
        identity = inv.file_id(win, archive)
        with win.lock_verified(archive_path, ZIP_SIZE, ZIP_SHA, b"PK\x03\x04") as reopened:
            require(inv.file_id(win, reopened) == identity)
        print("DIAG_HELD_ARCHIVE_PASS", flush=True)
        exact_source(EXTRACTOR_NAME, EXTRACTOR_SIZE, EXTRACTOR_SHA)
        status, output = run_child([pwsh, "-NoProfile", "-NonInteractive", "-File", extractor,
                                    "-Archive", archive_path, "-Destination", extracted], root, env)
        ok = classify(status, output)
        archive.seek(0)
        frozen.digest_stream(archive, ZIP_SIZE, ZIP_SHA, b"PK\x03\x04")
        require(inv.file_id(win, archive) == identity)
        with win.lock_verified(archive_path, ZIP_SIZE, ZIP_SHA, b"PK\x03\x04") as reopened:
            require(inv.file_id(win, reopened) == identity)
        print("DIAG_HELD_ARCHIVE_UNCHANGED_PASS", flush=True)
        state, identities = destination_state(win, inv, extracted)
        print("DIAG_DESTINATION_STATE " + state, flush=True)
        if not ok or state != "EXACT":
            print("DIAG_HOLD", flush=True)
            return False
        namespace(root, ["downloads", "extracted"])
        namespace(downloads, [ZIP_NAME])
        namespace(extracted, ENTRIES)
        for name, expected_id in identities:
            data, sha = ENTRIES[name]
            with win.lock_verified(extracted / name, len(data), sha, None) as reopened:
                require(inv.file_id(win, reopened) == expected_id)
            (extracted / name).unlink()
        namespace(extracted, [])
        extracted.rmdir()
    namespace(root, ["downloads"])
    namespace(downloads, [ZIP_NAME])
    with win.lock_verified(archive_path, ZIP_SIZE, ZIP_SHA, b"PK\x03\x04") as reopened:
        require(inv.file_id(win, reopened) == identity)
    archive_path.unlink()
    downloads.rmdir()
    namespace(root, [])
    root.rmdir()
    print("DIAG_OWNED_FIXTURE_CLEANUP_PASS", flush=True)
    print("DIAG_EXTRACTOR_BOUNDARY_PASS", flush=True)
    return True


if __name__ == "__main__":
    try:
        sys.exit(0 if run() else 1)
    except Exception:
        print("DIAG_UNCLASSIFIED_FAILURE", flush=True)
        sys.exit(1)
