#!/usr/bin/env python3
"""One opt-in hosted qualification using exact prebuilt owned native tests.

No model execution here: Rust owns the actual process Job, listener, auth,
ChatStore, transport, and Stop/reap. Python only prepares and holds verified
artifacts and supervises the exact test child. Never prints child diagnostics,
keys, paths, inference output, or remote error bodies.
"""
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import tempfile
import time
import types

SOURCE = Path(__file__).resolve(strict=True).parent
HOLDER_SHA = "f335f35ecf34d8b6a7096c48ebb0643c0be6ed82d0b874200e6ba7b6047bb59f"
HOLDER_SIZE = 25_607
PROBE_TEST = "local_chat::live::llama_candidate::tests::synthetic_probe_requires_complete_curl_and_exact_b13368_error_shape"
PROBE_MARKERS = ["SILENTEXEC_NATIVE_REAL_PROBE_RESPONSE_REGRESSION_PASS"]
STAGE_TEST = "managed_admission::tests::ci_stage_exact_native_qwen35_pair"
REAL_TEST = "local_chat::live::llama_candidate::owned_win::owned_real::native_real_qwen35_owned_bilingual_chat"
GATE = "SILENTEXEC_NATIVE_REAL_QUALIFICATION"
STAGE_ROOT = "SILENTEXEC_NATIVE_OWNED_STAGE_ROOT"
MAX_LOG = 128 * 1024
TARGET_TRIPLE = "x86_64-pc-windows-msvc"
STAGE_MARKERS = ["SILENTEXEC_NATIVE_QWEN35_EXACT_MANAGED_STAGE_PASS"]
REAL_MARKERS = [
    "SILENTEXEC_NATIVE_REAL_STAGED_HASH_AND_ID_PASS",
    "SILENTEXEC_NATIVE_REAL_AUTH_AND_MODEL_READY_PASS",
    "SILENTEXEC_NATIVE_REAL_TURN_PASS EN1",
    "SILENTEXEC_NATIVE_REAL_TURN_PASS AR1",
    "SILENTEXEC_NATIVE_REAL_TURN_PASS EN2",
    "SILENTEXEC_NATIVE_REAL_TURN_PASS AR2",
    "SILENTEXEC_NATIVE_REAL_HISTORY_REOPEN_PASS",
    "SILENTEXEC_NATIVE_REAL_STOP_NONCOMMIT_PASS",
    "SILENTEXEC_NATIVE_REAL_OWNED_RUNTIME_REAP_PASS",
    "SILENTEXEC_NATIVE_REAL_BILINGUAL_CHAT_PASS",
]

class Failure(Exception): pass
def require(ok, message):
    if not ok:
        raise Failure(message)

def load_holder():
    path = SOURCE/"owned_gguf_artifacts.py"
    data = path.read_bytes().replace(b"\r\n",b"\n")
    require(len(data)==HOLDER_SIZE and hashlib.sha256(data).hexdigest()==HOLDER_SHA,"Artifact holder identity")
    holder=types.ModuleType("reviewed_owned_gguf_artifacts")
    holder.__file__=str(path)
    sys.modules[holder.__name__]=holder
    exec(compile(data,str(path),"exec"),holder.__dict__)
    return holder

def exact_binary(raw, target, pattern):
    # This string is from the exact locked Cargo compiler-artifact result
    # validated by the workflow, never from user/provider/local config.
    path=Path(raw)
    require(path.is_absolute() and path.parent.resolve(strict=True)==target.resolve(strict=True) and
            re.fullmatch(pattern,path.name),"Native test image admission")
    require(path.is_file() and not path.is_symlink(),"Native test image missing")
    require(not (path.stat().st_file_attributes & 0x400),"Native test image reparse")
    return path.resolve(strict=True)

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

def admit_modern_binary(raw, build_root, package, crate):
    # Same proven modern layout and independent component checks as the
    # synthetic diagnostic, with the original exact_binary at the boundary.
    target, pattern = modern_artifact_target(raw, build_root, package, crate)
    expected = exact_directory_components(SOURCE.parents[2], target)
    path = Path(raw)
    require(path.is_absolute() and path.parent == expected and
            path.parent.resolve(strict=True) == expected, "Native modern artifact parent mismatch")
    metadata = path.lstat()
    require(stat.S_ISREG(metadata.st_mode) and not path.is_symlink() and
            not (metadata.st_file_attributes & 0x400), "Native modern artifact file invalid")
    image = exact_binary(raw,target,pattern)
    require(image.parent == exact_directory_components(SOURCE.parents[2],target),
            "Native modern artifact components changed")
    return image

def run_test(image, root, name, seconds, log_name, markers, label, ignored=True):
    # Dedicated no-credential test runner environment. No shell or inherited
    # provider keys, PATH, proxy or repository settings. The native child
    # supplies its own SystemRoot-only environment for the actual model.
    system=os.environ.get("SystemRoot")
    require(system and Path(system).is_absolute(),"Native system root")
    env={
        "SystemRoot":system,"WINDIR":system,
        "TEMP":str(root),"TMP":str(root),
        "RUNNER_TEMP":str(root.parent),"RUNNER_OS":"Windows","GITHUB_ACTIONS":"true",
        GATE:"1",STAGE_ROOT:str(root),
    }
    log=root/log_name
    deadline=time.monotonic()+seconds
    with log.open("xb") as destination:
        args=[str(image)]
        if ignored: args.append("--ignored")
        args.extend(["--exact",name,"--test-threads=1","--nocapture"])
        child=subprocess.Popen(args,
            cwd=str(root), env=env, shell=False, close_fds=True, creationflags=0x8,
            stdin=subprocess.DEVNULL,stdout=destination,stderr=subprocess.STDOUT)
        try:
            # Monitor the private log during execution as well as after
            # exit. This is a polled storage guard, not an atomic hard cap:
            # a process can write bytes between checks. Never upload it.
            while True:
                remaining=deadline-time.monotonic()
                require(remaining>0,"Native test deadline")
                require(log.stat().st_size<=MAX_LOG,"Native test log bound")
                code=child.poll()
                if code is not None:
                    require(time.monotonic()<=deadline,"Native test deadline")
                    break
                time.sleep(min(0.05,remaining))
        finally:
            if child.poll() is None:
                child.kill()
                try: child.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    raise Failure("Native test child reap unverified") from None
        require(child.poll() is not None,"Native test child reap unverified")
    require(log.stat().st_size<=MAX_LOG,"Native test log bound")
    with log.open("rb") as source:
        data=source.read(MAX_LOG+1)
    require(len(data)<=MAX_LOG,"Native test log bound")
    # --nocapture emits the first stage marker on the same line as
    # "test NAME ... ". Match either exact marker or exact prefixed row.
    text=data.decode("utf-8",errors="strict").replace("\r\n","\n")
    prefix=f"test {name} ... "
    lines=text.splitlines()
    normalized=[line[len(prefix):] if line.startswith(prefix) else line for line in lines]
    # Only known completed markers, no raw child content. On failure the
    # last actual milestone remains visible; no false overall pass.
    observed=[line for line in normalized if line in markers]
    require(observed==markers[:len(observed)],"Native marker sequence invalid")
    for marker in observed: print(marker,flush=True)
    failures=[line for line in normalized if re.fullmatch(r"SILENTEXEC_NATIVE_REAL_TURN_FAIL (EN1|AR1|EN2|AR2) (stream|history|format|semantic)",line)]
    require(len(failures)<=1,"Native failure category invalid")
    for failure in failures: print(failure,flush=True)
    require(code==0 and observed==markers and not failures,"Native exact test failed/incomplete")
    require(lines.count("running 1 test")==1 and
            sum(bool(re.fullmatch(r"test result: ok\. 1 passed; 0 failed; 0 ignored; 0 measured; \d+ filtered out; finished in [0-9.]+s",line)) for line in lines)==1,
            "Native exact result count invalid")
    # With nocapture the row's final 'ok' can be separate from initial prefix.
    require(sum(line.startswith(prefix) for line in lines)==1 and
            (normalized.count("ok")==1),"Native exact test row invalid")
    # No recursive cleanup: caller preserves this isolated hosted root
    # on any failure and never uploads the private logs/artifacts.
    print("SILENTEXEC_NATIVE_EXACT_TEST_RESULT_PASS "+label,flush=True)

def main():
    require(sys.platform=="win32" and os.environ.get("GITHUB_ACTIONS")=="true" and
            os.environ.get("RUNNER_OS")=="Windows" and os.environ.get(GATE)=="1" and
            os.environ.get("GITHUB_REF")=="refs/heads/qual/native-real-qwen35-862394-v2" and
            os.environ.get("GITHUB_RUN_ATTEMPT")=="1","Dedicated hosted qualification admission")
    require(len(sys.argv)==3,"Exact test binary arguments")
    repo=SOURCE.parents[2]
    core_build = repo/"core-rust"/"target"/TARGET_TRIPLE/"debug"/"build"
    desktop_build = repo/"desktop-app"/"src-tauri"/"target"/TARGET_TRIPLE/"debug"/"build"
    stage_image=admit_modern_binary(sys.argv[1],core_build,"silent-exec-pc","silent_exec_pc")
    print("SILENTEXEC_NATIVE_REAL_CORE_MODERN_IMAGE_ADMISSION_PASS",flush=True)
    real_image=admit_modern_binary(sys.argv[2],desktop_build,"silent-exec-desktop","silent_exec_desktop")
    print("SILENTEXEC_NATIVE_REAL_DESKTOP_MODERN_IMAGE_ADMISSION_PASS",flush=True)
    holder=load_holder()
    holder.hosted()
    # Exercise real bounded system curl and strict probe classifier on
    # owned synthetic loopback only, before any network artifact metadata
    # or transfer. Exclusive root is retained on any uncertain child exit.
    runner = Path(os.environ["RUNNER_TEMP"])
    require(runner.is_absolute() and runner.is_dir() and not runner.is_symlink() and
            not (runner.stat().st_file_attributes & 0x400), "Native synthetic runner temp admission failed")
    fixture=Path(tempfile.mkdtemp(prefix="silentexec-native-probe-regression-",dir=runner))
    require(admit_modern_binary(str(real_image),desktop_build,"silent-exec-desktop","silent_exec_desktop")==real_image,
            "Native synthetic image changed before launch")
    print("SILENTEXEC_NATIVE_REAL_PROBE_PRESPAWN_ADMISSION_PASS",flush=True)
    run_test(real_image,fixture,PROBE_TEST,180,"native-probe-test.log",PROBE_MARKERS,"probe",ignored=False)
    require(admit_modern_binary(str(stage_image),core_build,"silent-exec-pc","silent_exec_pc")==stage_image and
            admit_modern_binary(str(real_image),desktop_build,"silent-exec-desktop","silent_exec_desktop")==real_image,
            "Native exact image changed before artifact preparation")
    print("SILENTEXEC_NATIVE_REAL_PINNED_BINARY_ADMISSION_PASS_BEFORE_TRANSFER",flush=True)
    # Exact official metadata and immutable hashes checked by reviewed
    # artifact holder before respective transfer. No fallback model, mirror,
    # runtime, paid endpoint, or repeated uncertain download.
    root=holder.prepare_inputs()
    print("SILENTEXEC_NATIVE_REAL_PINNED_INPUTS_PASS",flush=True)
    require(admit_modern_binary(str(stage_image),core_build,"silent-exec-pc","silent_exec_pc")==stage_image,
            "Native stage image changed before launch")
    print("SILENTEXEC_NATIVE_REAL_STAGE_PRESPAWN_ADMISSION_PASS",flush=True)
    run_test(stage_image,root,STAGE_TEST,120,"native-stage-test.log",STAGE_MARKERS,"stage")
    with holder.hold_staged(root) as staged:
        # Derived only from the exact pinned ZIP and held extracted files.
        # Rust independently verifies every file digest/identity and both
        # immutable archive/model pins. No hostile same-account claim.
        manifest=json.dumps({"files":staged["files"]},separators=(",",":"),ensure_ascii=True).encode("ascii")
        require(0<len(manifest)<=64*1024,"Native manifest bound")
        with (root/"native-held-manifest.json").open("xb") as out:
            out.write(manifest)
            out.flush()
            os.fsync(out.fileno())
        # 120s stage hashing, 120s readiness, 5 x 120s turns, bounded
        # cleanup and scheduling margin. Child Job has its own CPU/memory.
        require(admit_modern_binary(str(real_image),desktop_build,"silent-exec-desktop","silent_exec_desktop")==real_image,
                "Native real image changed before launch")
        print("SILENTEXEC_NATIVE_REAL_CHAT_PRESPAWN_ADMISSION_PASS",flush=True)
        run_test(real_image,root,REAL_TEST,900,"native-real-test.log",REAL_MARKERS,"real")
    print("SILENTEXEC_NATIVE_REAL_ARTIFACT_HOLD_AND_NATIVE_GATE_PASS",flush=True)

if __name__=="__main__":
    try:
        main()
    except Exception:
        print("SILENTEXEC_NATIVE_REAL_QUALIFICATION_FAIL",file=sys.stderr)
        sys.exit(1)
