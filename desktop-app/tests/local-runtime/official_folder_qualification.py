#!/usr/bin/env python3
"""Hosted exact official runtime folder fixture: data extraction and staging only.

No model/weights, native runtime execution, user files, artifact upload, or
production capability. The exact prior inventory/helper source is retained.
"""
import contextlib
import hashlib
import json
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

REPO = "tahadeab-ai/silent-exec"
BRANCH = "refs/heads/qual/official-folder-9b439d-v2"
INVENTORY_NAME = "runtime_archive_inventory.py"
INVENTORY_SIZE = 15272
INVENTORY_SHA = "366f82c78b525deed3dc86f6d6866a44139a919fc8cdc8fd85b1fd7d3e8a4b35"
REPORT_SHA = "6054d055a223afd2c1064bf88148ec548f34b61f632a40285a9caebe9767035a"
EXTRACTOR_NAME = "official_folder_extract.ps1"
EXTRACTOR_SIZE = 4099
EXTRACTOR_SHA = "ab7c1458bfbda90672cbc24eb6561a7e5f221d8139e881c1144abbe1ee2107cd"
TEST = "local_chat::native_admission::stage::manual_folder::tests::official_folder_stage_exact_inventory_no_launch"
MAX_CHILD_OUTPUT = 256 * 1024


class FixtureFailure(Exception):
    pass


def require(ok):
    if not ok:
        raise FixtureFailure()


def exact_source(name, expected_size, expected_sha):
    path = Path(__file__).with_name(name)
    with path.open("rb") as stream:
        raw = stream.read(expected_size * 2 + 1)
    require(len(raw) <= expected_size * 2)
    if len(raw) != expected_size or hashlib.sha256(raw).hexdigest() != expected_sha:
        raw = raw.replace(b"\r\n", b"\n")
    require(len(raw) == expected_size and hashlib.sha256(raw).hexdigest() == expected_sha)
    return path, raw


def load_inventory():
    path, raw = exact_source(INVENTORY_NAME, INVENTORY_SIZE, INVENTORY_SHA)
    module = types.ModuleType("silentexec_official_folder_inventory")
    module.__file__ = str(path)
    exec(compile(raw, INVENTORY_NAME, "exec"), module.__dict__)
    require(module.REPO == REPO and module.RUNTIME_SIZE == 27_446_602 and
            module.RUNTIME_SHA == "6ddc1b22f4d41c191097cb1474e6ccc64d76f006c2b178cb04c61e64cddc103f")
    return module


def exact_image(frozen, repo, image):
    require(image.is_absolute() and image.resolve(strict=True) == image)
    leaf = re.fullmatch(r"silent_exec_desktop-([0-9a-f]{16})\.exe", image.name)
    require(leaf is not None)
    expected = repo / "desktop-app" / "src-tauri" / "target" / "x86_64-pc-windows-msvc" / "debug" / "build" / "silent-exec-desktop" / leaf.group(1) / "out"
    require(image.parent == expected)
    current = repo
    frozen.real_dir(current)
    for part in expected.relative_to(repo).parts:
        current = current / part
        frozen.real_dir(current)
        require(current.resolve(strict=True) == current)
    frozen.regular(image)


def run_child(args, cwd, env, seconds, *, trusted_extractor=False):
    # Fixed trusted hosted extractor or exact compiler-emitted test image.
    # No shell, child output is private, no raw errors/paths/tokens emitted.
    deadline = time.monotonic() + seconds
    with tempfile.TemporaryFile() as output:
        child = subprocess.Popen([str(arg) for arg in args], cwd=str(cwd), env=env,
            shell=False, close_fds=True, creationflags=0 if trusted_extractor else 0x8,
            stdin=subprocess.DEVNULL, stdout=output, stderr=subprocess.STDOUT)
        try:
            while child.poll() is None:
                require(time.monotonic() < deadline and os.fstat(output.fileno()).st_size <= MAX_CHILD_OUTPUT)
                time.sleep(0.05)
            require(child.returncode == 0 and time.monotonic() < deadline and
                    os.fstat(output.fileno()).st_size <= MAX_CHILD_OUTPUT)
            output.seek(0)
            return output.read(MAX_CHILD_OUTPUT + 1)
        finally:
            if child.poll() is None:
                child.kill()
                child.wait(timeout=10)


def exact_report(inv, held, frozen):
    rows = inv.inventory(held, inv.RUNTIME_SIZE, frozen, time.monotonic() + 120)
    report = {
        "schema": 1,
        "archive": {"name": inv.RUNTIME_NAME, "tag": inv.RUNTIME_TAG, "revision": inv.RUNTIME_REV,
                    "asset_id": inv.RUNTIME_ID, "size": inv.RUNTIME_SIZE, "sha256": inv.RUNTIME_SHA},
        "source_license": {"spdx": "MIT", "source_revision": inv.RUNTIME_REV,
                           "git_blob": inv.SOURCE_LICENSE_BLOB, "sha256": inv.SOURCE_LICENSE_SHA},
        "member_count": len(rows), "total_uncompressed": sum(row["size"] for row in rows),
        "runtime_count": sum(row["role"] in ("server", "dll") for row in rows),
        "notice_count": sum(row["license_notice"] for row in rows),
        "redistribution_qualified": False, "native_zip_extraction_qualified": False,
        "members": rows,
    }
    payload = (json.dumps(report, ensure_ascii=True, sort_keys=True, separators=(",", ":")) + "\n").encode("ascii")
    require(len(payload) == 25871 and hashlib.sha256(payload).hexdigest() == REPORT_SHA)
    require(len(rows) == 52 and len({row["name"].casefold() for row in rows}) == 52 and
            all(row["kind"] == "regular" and "/" not in row["name"] and "\\" not in row["name"] for row in rows))
    require(report["total_uncompressed"] == 71_961_885 and report["runtime_count"] == 30 and report["notice_count"] == 1)
    notice = next(row for row in rows if row["license_notice"])
    require(notice["name"] == "LICENSE-LLVM-OpenMP" and notice["size"] == 19741 and
            notice["sha256"] == "fdad1758a9e1f9d5a81e18879b3406772115edc92c24bfa36b70c654f325e8e4")
    return rows


def namespace(path, expected):
    metadata = path.lstat()
    require(stat.S_ISDIR(metadata.st_mode) and not getattr(metadata, "st_file_attributes", 0) & 0x400 and
            path.resolve(strict=True) == path)
    names = []
    for item in path.iterdir():
        require(len(names) < len(expected))
        names.append(item.name)
    require(sorted(names) == sorted(expected))


def test_markers(raw):
    lines = raw.decode("utf-8", errors="strict").splitlines()
    test_row = "test " + TEST + " ... ok"
    marks = [
        "NATIVE_OFFICIAL_FOLDER_EXACT_SOURCE_52_VERIFIED",
        "NATIVE_OFFICIAL_FOLDER_PRIVATE_31_NOTICE_VERIFIED",
        "NATIVE_OFFICIAL_FOLDER_STAGE_CLEANUP_VERIFIED",
    ]
    summary = [line for line in lines if re.fullmatch(
        r"test result: ok\. 1 passed; 0 failed; 0 ignored; 0 measured; [0-9]+ filtered out; finished in [0-9.]+s", line)]
    require(lines.count("running 1 test") == 1 and lines.count(test_row) == 1 and
            len(summary) == 1 and all(lines.count(mark) == 1 for mark in marks) and
            [line for line in lines if line in marks] == marks)
    print(test_row, flush=True)
    for mark in marks:
        print(mark, flush=True)
    print(summary[0], flush=True)


def run():
    require(len(sys.argv) == 4 and os.name == "nt" and sys.maxsize > 2**32 and
            os.environ.get("GITHUB_ACTIONS") == "true" and os.environ.get("RUNNER_OS") == "Windows" and
            os.environ.get("GITHUB_REPOSITORY") == REPO and os.environ.get("GITHUB_REF") == BRANCH and
            os.environ.get("GITHUB_EVENT_NAME") == "push" and os.environ.get("GITHUB_RUN_ATTEMPT") == "1")
    image = Path(sys.argv[1])
    expected_sha = sys.argv[2]
    expected_size = int(sys.argv[3])
    require(re.fullmatch(r"[0-9a-f]{64}", expected_sha) is not None and 0 < expected_size <= 512 * 1024 * 1024)
    repo = Path(os.environ["GITHUB_WORKSPACE"]).resolve(strict=True)
    runner = Path(os.environ["RUNNER_TEMP"])
    require(runner.is_absolute())
    system = Path(os.environ["SystemRoot"])
    pwsh = Path(os.environ["ProgramFiles"]) / "PowerShell" / "7" / "pwsh.exe"
    require(system.is_absolute() and pwsh.is_absolute())
    inv = load_inventory()
    holder = inv.load_holder()
    frozen = holder.frozen_helpers()
    exact_image(frozen, repo, image)
    frozen.real_dir(runner)
    runner = runner.resolve(strict=True)
    frozen.regular(pwsh)
    require(pwsh.resolve(strict=True) == pwsh)
    extractor, _ = exact_source(EXTRACTOR_NAME, EXTRACTOR_SIZE, EXTRACTOR_SHA)
    frozen.regular(extractor)
    inv.synthetic(frozen)
    # The previous synthetic four native tests are enforced by the parent
    # workflow before this driver is invoked. Re-admit the same image here.
    win = frozen.WindowsKernel()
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
    archive_path = downloads / inv.RUNTIME_NAME
    extracted = root / "extracted"
    with win.lock_verified(image, expected_size, expected_sha, b"MZ") as image_handle:
        image_id = inv.file_id(win, image_handle)
        # Exact prior live public metadata and runtime-only transfer worker.
        # No model/prepare_inputs path or native runtime invocation.
        holder.bounded_child(["--internal-download", "runtime"], root, 300)
        namespace(downloads, [inv.RUNTIME_NAME])
        namespace(root, ["downloads"])
        print("OFFICIAL_FOLDER_RUNTIME_ONLY_TRANSFER_PASS", flush=True)
        with win.lock_verified(archive_path, inv.RUNTIME_SIZE, inv.RUNTIME_SHA, b"PK\x03\x04") as archive:
            archive_id = inv.file_id(win, archive)
            rows = exact_report(inv, archive, frozen)
            archive.seek(0)
            frozen.digest_stream(archive, inv.RUNTIME_SIZE, inv.RUNTIME_SHA, b"PK\x03\x04")
            require(inv.file_id(win, archive) == archive_id)
            with win.lock_verified(archive_path, inv.RUNTIME_SIZE, inv.RUNTIME_SHA, b"PK\x03\x04") as reopened:
                require(inv.file_id(win, reopened) == archive_id)
            print("OFFICIAL_FOLDER_EXACT_FLAT_REPORT_PASS", flush=True)
            # Exact already-verified public fixture ZIP. Trusted hosted .NET
            # extractor, no overwrite, no product ZIP parser or crate.
            extracted.mkdir()
            frozen.real_dir(extracted)
            namespace(extracted, [])
            # Verify source script bytes again immediately before invocation;
            # no ambient shell profile or arbitrary command construction.
            exact_source(EXTRACTOR_NAME, EXTRACTOR_SIZE, EXTRACTOR_SHA)
            raw = run_child([pwsh, "-NoProfile", "-NonInteractive", "-File", extractor,
                             "-Archive", archive_path, "-Destination", extracted],
                            root, env, 120, trusted_extractor=True)
            require(len(raw) <= MAX_CHILD_OUTPUT)
            namespace(extracted, [row["name"] for row in rows])
            namespace(root, ["downloads", "extracted"])
            archive.seek(0)
            frozen.digest_stream(archive, inv.RUNTIME_SIZE, inv.RUNTIME_SHA, b"PK\x03\x04")
            require(inv.file_id(win, archive) == archive_id)
            with win.lock_verified(archive_path, inv.RUNTIME_SIZE, inv.RUNTIME_SHA, b"PK\x03\x04") as reopened:
                require(inv.file_id(win, reopened) == archive_id)
            print("OFFICIAL_FOLDER_TRUSTED_EXTRACTION_PASS", flush=True)
            # Retain every exact extracted source file against normal write
            # and delete throughout the native test. The native test also
            # independently re-admits the source folder and private stage.
            records = []
            with contextlib.ExitStack() as stack:
                for row in rows:
                    path = extracted / row["name"]
                    magic = b"MZ" if row["role"] in ("server", "dll") else None
                    held = stack.enter_context(win.lock_verified(path, row["size"], row["sha256"], magic))
                    identity = inv.file_id(win, held)
                    require(all(identity != item[3] for item in records))
                    records.append((path, row, magic, identity, held))
                namespace(extracted, [row["name"] for row in rows])
                print("OFFICIAL_FOLDER_HELD_SOURCE_52_PASS", flush=True)
                exact_image(frozen, repo, image)
                child_env = dict(env)
                child_env["SILENTEXEC_OFFICIAL_FOLDER_ROOT"] = root.name
                raw = run_child([image, TEST, "--exact", "--ignored", "--test-threads=1", "--show-output"],
                                root, child_env, 300)
                test_markers(raw)
                for path, row, magic, identity, held in records:
                    held.seek(0)
                    frozen.digest_stream(held, row["size"], row["sha256"], magic)
                    require(inv.file_id(win, held) == identity)
                    with win.lock_verified(path, row["size"], row["sha256"], magic) as reopened:
                        require(inv.file_id(win, reopened) == identity)
                namespace(extracted, [row["name"] for row in rows])
                print("OFFICIAL_FOLDER_SOURCE_IDENTITY_AND_BYTES_UNCHANGED_PASS", flush=True)
            # Native test did not delete the input folder. Only holder-owned
            # known exact files are eligible for cleanup, never recursion.
            namespace(root, ["downloads", "extracted"])
            namespace(downloads, [inv.RUNTIME_NAME])
            namespace(extracted, [row["name"] for row in rows])
            for path, row, magic, identity, _ in records:
                with win.lock_verified(path, row["size"], row["sha256"], magic) as reopened:
                    require(inv.file_id(win, reopened) == identity)
            for path, row, magic, identity, _ in records:
                with win.lock_verified(path, row["size"], row["sha256"], magic) as reopened:
                    require(inv.file_id(win, reopened) == identity)
                path.unlink()
            namespace(extracted, [])
            extracted.rmdir()
            archive.seek(0)
            frozen.digest_stream(archive, inv.RUNTIME_SIZE, inv.RUNTIME_SHA, b"PK\x03\x04")
            require(inv.file_id(win, archive) == archive_id)
        namespace(root, ["downloads"])
        namespace(downloads, [inv.RUNTIME_NAME])
        with win.lock_verified(archive_path, inv.RUNTIME_SIZE, inv.RUNTIME_SHA, b"PK\x03\x04") as reopened:
            require(inv.file_id(win, reopened) == archive_id)
        archive_path.unlink()
        downloads.rmdir()
        namespace(root, [])
        root.rmdir()
        print("OFFICIAL_FOLDER_OWNED_FIXTURE_CLEANUP_PASS", flush=True)
        exact_image(frozen, repo, image)
        image_handle.seek(0)
        frozen.digest_stream(image_handle, expected_size, expected_sha, b"MZ")
        require(inv.file_id(win, image_handle) == image_id)
        with win.lock_verified(image, expected_size, expected_sha, b"MZ") as reopened:
            require(inv.file_id(win, reopened) == image_id)
        print("OFFICIAL_FOLDER_EXACT_TEST_IMAGE_REVALIDATED_PASS", flush=True)
    print("OFFICIAL_FOLDER_QUALIFICATION_PASS", flush=True)


if __name__ == "__main__":
    try:
        run()
    except Exception:
        print("OFFICIAL_FOLDER_QUALIFICATION_FAIL", flush=True)
        sys.exit(1)
