#!/usr/bin/env python3
"""Single comparative Windows CI-only qualification; no production admission.

The failed original 0.5B fixture remains immutable. Reuse exactly its
audited parser, fetcher, Windows ownership/authentication, and semantic tasks.
No user data, model credentials, remote inference, app activation or release.
"""
import contextlib
import ctypes
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import sys
import tempfile

FROZEN_SHA256 = "df8048cb284de15205c2872ff92d51a2c26de2fd6aaeb01f8fcd00f68d058ff1"

# Verify reviewed original source before loading it. Do not allow arbitrary
# test module selection, Python path injection, or weak criteria fallback.
original = Path(__file__).with_name("real_gguf_fixture.py")
if hashlib.sha256(original.read_bytes()).hexdigest() != FROZEN_SHA256:
    raise SystemExit("Frozen fixture source differs; refusing comparison")
spec = importlib.util.spec_from_file_location("frozen_real_gguf_fixture", original)
if spec is None or spec.loader is None:
    raise SystemExit("Frozen fixture loader unavailable")
base = importlib.util.module_from_spec(spec)
spec.loader.exec_module(base)
if hashlib.sha256(original.read_bytes()).hexdigest() != FROZEN_SHA256:
    raise SystemExit("Frozen fixture source changed; refusing comparison")

FixtureFailure = base.FixtureFailure
require = base.require
real_dir = base.real_dir
download = base.download
extract_runtime = base.extract_runtime
WindowsKernel = base.WindowsKernel
OwnedServer = base.OwnedServer
ready = base.ready
bilingual = base.bilingual
RUNTIME = base.RUNTIME
JOB_MEM_LIMIT = base.JOB_MEM_LIMIT

MODEL = {
    "name": "qwen2.5-1.5b-instruct-q4_k_m.gguf",
    "url": "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/91cad51170dc346986eccefdc2dd33a9da36ead9/qwen2.5-1.5b-instruct-q4_k_m.gguf",
    "revision": "91cad51170dc346986eccefdc2dd33a9da36ead9",
    "license": "Apache-2.0",
    "size": 1_117_320_736,
    "sha": "6a1a2eb6d15622bf3c96857206351ba97e1af16c30d7a74ee38970e434e9407e",
    "magic": b"GGUF",
}

def fixture():
    require(os.name == "nt" and ctypes.sizeof(ctypes.c_void_p) == 8
            and os.environ.get("GITHUB_ACTIONS") == "true"
            and os.environ.get("RUNNER_OS") == "Windows"
            and os.environ.get("RUNNER_ARCH") == "X64", "hosted Windows x64 only")
    runner_temp = Path(os.environ["RUNNER_TEMP"]).resolve(strict=True)
    real_dir(runner_temp)
    require(shutil.disk_usage(runner_temp).free >= 2_000_000_000, "fixture disk headroom")
    # Set timeout/deadline and process memory budgets separately. The download
    # and model runtime never enter repo files, persistent local app storage,
    # or Actions artifacts.
    result = {"fixture": "standalone-local-real-gguf-comparative-1.5b",
              "production_staging_tested": False, "production_ipc_tested": False,
              "agent_or_tool_qualified": False,
              "model_revision": MODEL["revision"], "model_sha256": MODEL["sha"],
              "runtime_revision": RUNTIME["revision"], "runtime_sha256": RUNTIME["sha"]}
    win = WindowsKernel()
    with tempfile.TemporaryDirectory(prefix="silentexec-real-model-ci-", dir=runner_temp) as tmp:
        root = Path(tmp).resolve(strict=True)
        require(root.parent == runner_temp, "fixture root outside runner temp")
        real_dir(root)
        inputs = root / "selected"
        inputs.mkdir()
        download(MODEL, inputs / MODEL["name"])
        download(RUNTIME, inputs / RUNTIME["name"])
        result["downloaded_exact_bytes"] = MODEL["size"] + RUNTIME["size"]
        # Candidate is not admitted by the production allowlist. It is tested
        # directly in the same isolated fixture after exact hash verification.
        # Do not claim production staging, configuration or activation.
        model_path = inputs / MODEL["name"]
        archive_path = inputs / RUNTIME["name"]
        runtime_root = root / "runtime"
        with contextlib.ExitStack() as handles:
            handles.enter_context(win.lock_verified(
                model_path, MODEL["size"], MODEL["sha"], MODEL["magic"]))
            archive = handles.enter_context(win.lock_verified(
                archive_path, RUNTIME["size"], RUNTIME["sha"], RUNTIME["magic"]))
            runtime_files = extract_runtime(archive, runtime_root)
            for file, size, sha in runtime_files:
                handles.enter_context(win.lock_verified(file, size, sha, b"MZ"))
            exe = runtime_root / "llama-server.exe"
            result["runtime_files"] = [
                {"name": file.name, "bytes": size, "sha256": sha}
                for file, size, sha in runtime_files
            ]
            result["verified_artifacts_read_locked"] = True
            alias = "silentexec-ci-" + secrets.token_hex(16)
            key = secrets.token_hex(32)
            key_file = root / "fixture-auth.txt"
            with key_file.open("xb") as file:
                file.write((key + "\n").encode("ascii"))
            with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as reservation:
                reservation.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
                reservation.bind(("127.0.0.1", 0))
                port = reservation.getsockname()[1]
            # Released briefly for bind; a race with a foreign listener is
            # fail-closed by the kernel ownership test, never reused.
            server = OwnedServer(win, exe, model_path, key_file, alias, port, root)
            try:
                ready(server, key, alias)
                result["owned_listener_and_auth_verified"] = True
                result["bilingual_turns"] = bilingual(server, key, alias)
            finally:
                server.close()
                key_file.unlink(missing_ok=True)
            result["job_cleanup_verified"] = True
            result["peak_process_commit_bytes"] = server.peak_bytes
            result["job_memory_budget_bytes"] = JOB_MEM_LIMIT
    # Output is fixed, structured qualification metadata only: no key, alias,
    # port, path, raw model reply, prompts, archive or user information.
    print("SILENTEXEC_COMPARATIVE_GGUF_RESULT " + json.dumps(result, ensure_ascii=True, sort_keys=True))
    print("SILENTEXEC_COMPARATIVE_GGUF_FIXTURE_PASS")


if __name__ == "__main__":
    try:
        fixture()
    except FixtureFailure as exc:
        # FixtureFailure strings are fixed local categories.
        print("SILENTEXEC_COMPARATIVE_GGUF_FIXTURE_FAIL " + str(exc), file=sys.stderr)
        sys.exit(1)
    except Exception as exc:
        # Avoid exception values/tracebacks which might contain signed URLs,
        # temporary paths or secrets.
        print("SILENTEXEC_COMPARATIVE_GGUF_FIXTURE_FAIL " + type(exc).__name__, file=sys.stderr)
        sys.exit(1)
