#!/usr/bin/env python3
"""Artifact-only prerequisite for future native Windows owned GGUF qualification.

This module never launches llama-server or a model. The only routine entry
point is --synthetic (no model/runtime transfer). A later independently
reviewed, owner-gated hosted workflow may call prepare_inputs() and hold_staged()
around the actual Rust managed stage and native-owned process qualification.
No production defaults, credentials, installer, artifact upload, or user data.
"""
import contextlib
import ctypes
import hashlib
import io
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
import time
import types
import urllib.error
import urllib.parse
import urllib.request
import zipfile

FROZEN_NAME = "real_gguf_fixture.py"
FROZEN_BYTES = 35_195
FROZEN_SHA = "df8048cb284de15205c2872ff92d51a2c26de2fd6aaeb01f8fcd00f68d058ff1"
MODEL = {
    "name": "Qwen3.5-2B-Q4_K_M.gguf",
    "repo": "unsloth/Qwen3.5-2B-GGUF",
    "revision": "f6d5376be1edb4d416d56da11e5397a961aca8ae",
    "license": "apache-2.0",
    "base_model": "Qwen/Qwen3.5-2B",
    "size": 1_280_835_840,
    "sha": "aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223",
    "magic": b"GGUF",
    "url": "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/resolve/f6d5376be1edb4d416d56da11e5397a961aca8ae/Qwen3.5-2B-Q4_K_M.gguf",
}
RUNTIME = {
    "name": "llama-b13368-bin-win-cpu-x64.zip",
    "revision": "7b923e60af99239b876f33c192b736623ab573cf",
    "tag": "b13368",
    "asset_id": 890029202,
    "size": 27_446_602,
    "sha": "6ddc1b22f4d41c191097cb1474e6ccc64d76f006c2b178cb04c61e64cddc103f",
    "magic": b"PK\x03\x04",
    "url": "https://github.com/ggml-org/llama.cpp/releases/download/b13368/llama-b13368-bin-win-cpu-x64.zip",
}
HF_MODEL_JSON = "https://huggingface.co/api/models/unsloth/Qwen3.5-2B-GGUF/revision/f6d5376be1edb4d416d56da11e5397a961aca8ae"
HF_TREE_JSON = "https://huggingface.co/api/models/unsloth/Qwen3.5-2B-GGUF/tree/f6d5376be1edb4d416d56da11e5397a961aca8ae"
GH_ASSET_JSON = "https://api.github.com/repos/ggml-org/llama.cpp/releases/assets/890029202"
GH_TAG_JSON = "https://api.github.com/repos/ggml-org/llama.cpp/git/ref/tags/b13368"
MAX_METADATA = 256 * 1024
ROOT_PREFIX = "silentexec-native-owned-gguf-"
ROOT_ENV = "SILENTEXEC_NATIVE_OWNED_STAGE_ROOT"
INTERNAL_ENV = "SILENTEXEC_NATIVE_ARTIFACT_INTERNAL"

class ArtifactFailure(Exception):
    """Local fixed failure category, never remote response or raw URL."""

def require(ok, category):
    if not ok:
        raise ArtifactFailure(category)

def frozen_helpers():
    # Hash exact user-repository source bytes before executing the frozen,
    # previously reviewed module. No path-based reimport or __main__ execution.
    source = Path(__file__).with_name(FROZEN_NAME)
    with source.open("rb") as f:
        data = f.read(2 * FROZEN_BYTES + 1)
    # Windows Git may check out CRLF. Admit only an exact canonical LF byte
    # stream after this deterministic conversion, never arbitrary edits.
    require(len(data) <= 2 * FROZEN_BYTES,"frozen artifact helper exceeds bound")
    if len(data) != FROZEN_BYTES or hashlib.sha256(data).hexdigest() != FROZEN_SHA:
        data = data.replace(b"\r\n",b"\n")
    require(len(data) == FROZEN_BYTES and hashlib.sha256(data).hexdigest() == FROZEN_SHA,
            "frozen artifact helper identity mismatch")
    module = types.ModuleType("silentexec_verified_frozen_artifact_helper")
    module.__file__ = str(source)
    exec(compile(data, FROZEN_NAME, "exec"), module.__dict__)
    return module

def hosted():
    require(os.name == "nt" and sys.maxsize > 2**32 and
            os.environ.get("GITHUB_ACTIONS") == "true" and
            os.environ.get("RUNNER_OS") == "Windows",
            "dedicated hosted Windows worker required")

def validated_root(root):
    frozen = frozen_helpers()
    runner = Path(os.environ["RUNNER_TEMP"])
    require(root.is_absolute() and runner.is_absolute(), "invalid hosted root")
    frozen.real_dir(runner)
    frozen.real_dir(root)
    runner = runner.resolve(strict=True)
    require(root.resolve(strict=True).parent == runner and
            re.fullmatch(ROOT_PREFIX + r"[0-9a-f]{32}", root.name) is not None,
            "artifact root is not the exclusive hosted child")
    return root.resolve(strict=True)

class MemStatus(ctypes.Structure):
    _fields_ = [
        ("length", ctypes.c_uint32), ("load", ctypes.c_uint32),
        ("total_phys", ctypes.c_uint64), ("avail_phys", ctypes.c_uint64),
        ("total_page", ctypes.c_uint64), ("avail_page", ctypes.c_uint64),
        ("total_virtual", ctypes.c_uint64), ("avail_virtual", ctypes.c_uint64),
        ("avail_ext_virtual", ctypes.c_uint64),
    ]

def resources(root):
    # Keep >=4 GiB available for the Rust stage copy after both downloads,
    # plus conservative pre-download margin. No paid or unlimited compute.
    require(shutil.disk_usage(root).free >= 6 * 1024**3,
            "insufficient hosted artifact disk budget")
    kernel = ctypes.WinDLL("kernel32", use_last_error=True)
    api = kernel.GlobalMemoryStatusEx
    api.argtypes = [ctypes.POINTER(MemStatus)]
    api.restype = ctypes.c_int
    status = MemStatus()
    status.length = ctypes.sizeof(status)
    require(api(ctypes.byref(status)) and status.avail_phys >= 5 * 1024**3,
            "insufficient hosted available RAM budget")

def strict_json(raw):
    def unique(pairs):
        seen = {}
        for k, v in pairs:
            require(k not in seen, "duplicate metadata field")
            seen[k] = v
        return seen
    try:
        return json.loads(raw.decode("utf-8"), object_pairs_hook=unique)
    except (UnicodeError, ValueError):
        raise ArtifactFailure("public metadata JSON invalid") from None

class NoMetadataRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise ArtifactFailure("public metadata redirect refused")

def metadata_json(url):
    # Fixed primary-source JSON endpoints, not a general URL reader. The
    # caller may supply only these literals or one validated annotated tag SHA.
    tag_prefix = "https://api.github.com/repos/ggml-org/llama.cpp/git/tags/"
    allowed = url in (HF_MODEL_JSON, HF_TREE_JSON, GH_ASSET_JSON, GH_TAG_JSON) or (
        url.startswith(tag_prefix) and re.fullmatch(r"[0-9a-f]{40}",url[len(tag_prefix):]) is not None)
    parsed = urllib.parse.urlsplit(url)
    require(allowed and parsed.scheme == "https" and
            parsed.hostname in ("huggingface.co","api.github.com") and
            parsed.port in (None,443) and not parsed.username and not parsed.password,
            "unapproved public metadata endpoint")
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoMetadataRedirect())
    request = urllib.request.Request(url, headers={
        "Accept": "application/json", "Accept-Encoding": "identity",
        "User-Agent": "SilentExec-owned-native-artifact-fixture/1",
    })
    try:
        with opener.open(request, timeout=20) as result:
            require(result.status == 200 and result.geturl() == url and
                    result.headers.get("Content-Encoding", "identity") == "identity",
                    "public metadata status/encoding mismatch")
            length = result.headers.get("Content-Length")
            require(length is None or (length.isdecimal() and int(length) <= MAX_METADATA),
                    "public metadata size exceeds bound")
            data = result.read(MAX_METADATA + 1)
            require(len(data) <= MAX_METADATA and (length is None or len(data)==int(length)),
                    "public metadata size exceeds bound or declared length differs")
        return strict_json(data)
    except (urllib.error.URLError, TimeoutError, OSError, ValueError):
        raise ArtifactFailure("public metadata unavailable") from None

def model_metadata(repo, tree):
    require(isinstance(repo,dict) and repo.get("sha") == MODEL["revision"] and
            repo.get("id",repo.get("modelId")) == MODEL["repo"] and
            repo.get("private") is False and repo.get("gated") is False,
            "Qwen immutable public model metadata mismatch")
    card = repo.get("cardData")
    require(isinstance(card,dict) and card.get("license") == MODEL["license"],
            "Qwen model license metadata mismatch")
    base = card.get("base_model")
    require(base == MODEL["base_model"] or base == [MODEL["base_model"]],
            "Qwen model base metadata mismatch")
    # GGUF metadata can be omitted by a repository revision API response. If
    # returned, do not accept a different declared architecture.
    gguf = repo.get("gguf")
    require(gguf is None or (isinstance(gguf,dict) and gguf.get("architecture") == "qwen35"),
            "Qwen architecture metadata mismatch")
    require(isinstance(tree,list) and len(tree) <= 256 and all(isinstance(item,dict) for item in tree),
            "Qwen immutable file tree shape mismatch")
    entries = [item for item in tree if item.get("path") == MODEL["name"]]
    require(len(entries) == 1 and entries[0].get("type") == "file" and
            entries[0].get("size") == MODEL["size"], "Qwen exact file metadata mismatch")
    lfs = entries[0].get("lfs")
    # The file tree's top-level oid is a Git object ID, NOT a weight digest.
    # Require the explicit LFS content hash, never substitute Git/pointer oid.
    require(isinstance(lfs,dict) and lfs.get("size") == MODEL["size"] and
            (lfs.get("oid") or lfs.get("sha256")) == MODEL["sha"] and
            (not lfs.get("oid") or lfs["oid"] == MODEL["sha"]) and
            (not lfs.get("sha256") or lfs["sha256"] == MODEL["sha"]),
            "Qwen exact weight SHA metadata missing or different")

def runtime_metadata(asset, ref, tag=None):
    require(isinstance(asset,dict) and asset.get("id") == RUNTIME["asset_id"] and
            asset.get("name") == RUNTIME["name"] and asset.get("size") == RUNTIME["size"] and
            asset.get("state") == "uploaded" and
            asset.get("digest") == "sha256:" + RUNTIME["sha"] and
            asset.get("browser_download_url") == RUNTIME["url"],
            "llama exact official asset metadata mismatch")
    require(isinstance(ref,dict) and ref.get("ref") == "refs/tags/" + RUNTIME["tag"],
            "llama official tag metadata mismatch")
    obj = ref.get("object")
    require(isinstance(obj,dict), "llama official tag object missing")
    if obj.get("type") == "tag":
        require(isinstance(tag,dict) and tag.get("sha") == obj.get("sha") and
                tag.get("tag") == RUNTIME["tag"], "llama annotated tag identity mismatch")
        obj = tag.get("object")
    require(isinstance(obj,dict) and obj.get("type") == "commit" and
            obj.get("sha") == RUNTIME["revision"], "llama exact source tag mismatch")

def bounded_child(arguments, root, seconds, *, expect_timeout=False):
    # Exact already selected hosted Python, isolated import mode, no inherited
    # credentials, proxies, user config, console handles or shell. Process()
    # creation is not preemptible; the external wait budget begins before it.
    image = Path(sys.executable).resolve(strict=True)
    system = os.environ.get("SystemRoot")
    require(system and Path(system).is_absolute(), "hosted Windows system root unavailable")
    env = {
        "SystemRoot": system, "WINDIR": system,
        "TEMP": str(root), "TMP": str(root),
        "RUNNER_TEMP": str(Path(os.environ["RUNNER_TEMP"]).resolve(strict=True)),
        "RUNNER_OS": "Windows", "GITHUB_ACTIONS": "true",
        ROOT_ENV: str(root), INTERNAL_ENV: "1",
    }
    # For the synthetic fixture only, allow bounded startup/import/hash time
    # separately; the actual sleep timeout starts after exact readiness.
    deadline = time.monotonic() + (10 if expect_timeout else seconds)
    # Suppress child stdout/stderr: even a library error cannot print signed
    # delivery redirects, host paths or process data into public CI.
    child = subprocess.Popen([str(image), "-I", "-B", str(Path(__file__).resolve(strict=True)), *arguments],
        cwd=str(root), env=env, shell=False, close_fds=True, creationflags=0x8,
        stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    timed_out = False
    kill_sent = False
    try:
        if expect_timeout:
            marker = root / "sleep-ready"
            while True:
                require(time.monotonic() < deadline and child.poll() is None,
                        "synthetic worker readiness unverified")
                try:
                    with marker.open("rb") as ready:
                        observed = ready.read(3)
                except (FileNotFoundError, PermissionError):
                    observed = b""
                if observed == b"ok":
                    require(time.monotonic() < deadline and child.poll() is None,
                            "synthetic worker readiness unverified")
                    deadline = time.monotonic() + seconds
                    break
                require(observed in (b"", b"o"), "synthetic worker readiness invalid")
                remaining = deadline - time.monotonic()
                require(remaining > 0, "synthetic worker readiness unverified")
                time.sleep(min(0.05, remaining))
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise subprocess.TimeoutExpired("owned artifact worker",seconds)
        code = child.wait(timeout=remaining)
        if time.monotonic() > deadline:
            timed_out = True
    except subprocess.TimeoutExpired:
        timed_out = True
        if child.poll() is None:
            child.kill()
            kill_sent = True
    finally:
        if child.poll() is None:
            # Exact child handle only, never enumerate or kill external PIDs.
            if not kill_sent:
                child.kill()
                kill_sent = True
            try:
                child.wait(timeout=10)
            except subprocess.TimeoutExpired:
                raise ArtifactFailure("owned artifact worker cleanup unverified") from None
    require(child.poll() is not None, "owned artifact worker cleanup unverified")
    code = child.returncode
    if expect_timeout:
        require(timed_out and kill_sent and code != 0,
                "synthetic child timeout/owned termination not proved")
    else:
        require(not timed_out and code == 0, "pinned artifact worker failed")

def child_download(kind):
    hosted()
    require(os.environ.get(INTERNAL_ENV) == "1","isolated child admission missing")
    root = validated_root(Path(os.environ[ROOT_ENV]))
    downloads = root / "downloads"
    frozen = frozen_helpers()
    frozen.real_dir(downloads)
    if kind == "model":
        model_metadata(metadata_json(HF_MODEL_JSON),metadata_json(HF_TREE_JSON))
        pin = MODEL
    elif kind == "runtime":
        asset = metadata_json(GH_ASSET_JSON)
        ref = metadata_json(GH_TAG_JSON)
        tag = None
        obj = ref.get("object") if isinstance(ref,dict) else None
        if isinstance(obj,dict) and obj.get("type") == "tag":
            sha = obj.get("sha")
            require(isinstance(sha,str) and re.fullmatch(r"[0-9a-f]{40}",sha),"llama annotated tag hash invalid")
            tag = metadata_json("https://api.github.com/repos/ggml-org/llama.cpp/git/tags/" + sha)
        runtime_metadata(asset,ref,tag)
        pin = RUNTIME
    else:
        raise ArtifactFailure("invalid artifact worker kind")
    destination = downloads / pin["name"]
    require(not destination.exists() and not destination.is_symlink(),"artifact input already exists")
    # Exact frozen helper provides allowlisted HTTPS redirects, no ambient
    # proxy, bounded response size, magic and streaming SHA256. Parent bounds
    # blocked socket/read time and owns cleanup; no fallback mirrors/retry.
    frozen.download(pin,destination)
    frozen.regular(destination)

def prepare_inputs():
    """For a FUTURE owner-gated workflow, not routine/self-test execution.
    Returns exact private artifact root. Failed roots remain isolated and are
    never reused or uploaded. Do not blindly remove a root with a live child.
    """
    hosted()
    runner = Path(os.environ["RUNNER_TEMP"])
    frozen_helpers().real_dir(runner)
    root = runner.resolve(strict=True) / (ROOT_PREFIX+secrets.token_hex(16))
    root.mkdir()
    root = validated_root(root)
    resources(root)
    (root/"downloads").mkdir()
    # One attempt each, no automatic retry. Runtime metadata first avoids
    # a large model transfer when the official runtime pin is unavailable.
    bounded_child(["--internal-download","runtime"],root,300)
    bounded_child(["--internal-download","model"],root,300)
    require(sorted(p.name for p in (root/"downloads").iterdir()) ==
            sorted([MODEL["name"],RUNTIME["name"]]),"unexpected artifact input files")
    return root

@contextlib.contextmanager
def hold_staged(root):
    """Future workflow has run EXACT ignored Rust ci_stage_exact_native_qwen35_pair.
    Keep model/archive/extracted executable+DLL read-locked while native Rust
    independently rehashes/validates and owns creation-time process Job. This
    helper does not launch or grant process admission.
    """
    hosted()
    root = validated_root(root)
    frozen = frozen_helpers()
    stage = root/"stage"/("stage-v1-"+MODEL["sha"]+"-"+RUNTIME["sha"])
    frozen.real_dir(root/"stage")
    frozen.real_dir(stage)
    require(stage.resolve(strict=True).parent == (root/"stage").resolve(strict=True),
            "staged artifact directory escaped owned stage")
    require(sorted(p.name for p in stage.iterdir()) == sorted([MODEL["name"],RUNTIME["name"]]),
            "unexpected staged artifact files")
    win = frozen.WindowsKernel()
    with contextlib.ExitStack() as handles:
        model = stage/MODEL["name"]
        archive = stage/RUNTIME["name"]
        handles.enter_context(win.lock_verified(model,MODEL["size"],MODEL["sha"],MODEL["magic"]))
        arc = handles.enter_context(win.lock_verified(archive,RUNTIME["size"],RUNTIME["sha"],RUNTIME["magic"]))
        runtime = root/"runtime"
        # Same frozen secure allowlist ZIP extraction, not extractall.
        extracted = frozen.extract_runtime(arc,runtime)
        require(len(extracted)>=2 and len(extracted)<=frozen.MAX_ENTRIES,"unexpected extracted runtime file count")
        require(sorted(p.name for p in runtime.iterdir()) == sorted(p.name for p,_,_ in extracted),
                "unexpected extracted runtime files")
        manifest = []
        for path,size,sha in extracted:
            require(path.parent == runtime and (path.name == "llama-server.exe" or path.suffix.lower() == ".dll"),
                    "unapproved extracted runtime file")
            handles.enter_context(win.lock_verified(path,size,sha,b"MZ"))
            manifest.append({"name":path.name,"size":size,"sha256":sha})
        require(sum(item["name"]=="llama-server.exe" for item in manifest)==1,
                "exact staged runtime server missing")
        # Caller receives no secret. Actual native test must verify model and
        # extracted files again and retain its own handles; a manifest marker
        # is not native ownership or binary hash admission by itself.
        yield {"root":root,"model":model,"archive":archive,"runtime":runtime,"files":manifest}

@contextlib.contextmanager
def synthetic_root(runner):
    # Never recurse into an uncertain fixture after failed child cleanup.
    # mkdtemp has no finalizer; a failure leaves this exact private CI
    # directory isolated. Only a fully successful fixture removes it.
    root = Path(tempfile.mkdtemp(prefix="silentexec-artifact-synthetic-", dir=runner))
    yield root
    shutil.rmtree(root)

def synthetic():
    # No real metadata/network call, no model, no launched executable, no
    # ignored Rust real stage test. Exercise metadata validation and the
    # actual frozen artifact parser on tiny synthetic ZIP bytes.
    frozen = frozen_helpers()
    repo = {"id":MODEL["repo"],"sha":MODEL["revision"],"private":False,"gated":False,
        "cardData":{"license":MODEL["license"],"base_model":MODEL["base_model"]},
        "gguf":{"architecture":"qwen35"}}
    tree=[{"type":"file","path":MODEL["name"],"size":MODEL["size"],
        "lfs":{"size":MODEL["size"],"oid":MODEL["sha"]}}]
    model_metadata(repo,tree)
    bad=[dict(tree[0], lfs={"size":MODEL["size"],"oid":"0"*64})]
    try: model_metadata(repo,bad)
    except ArtifactFailure: pass
    else: raise ArtifactFailure("synthetic wrong model digest admitted")
    asset={"id":RUNTIME["asset_id"],"name":RUNTIME["name"],"size":RUNTIME["size"],"state":"uploaded",
        "digest":"sha256:"+RUNTIME["sha"],"browser_download_url":RUNTIME["url"]}
    ref={"ref":"refs/tags/"+RUNTIME["tag"],"object":{"type":"commit","sha":RUNTIME["revision"]}}
    runtime_metadata(asset,ref)
    try: runtime_metadata(dict(asset,size=1),ref)
    except ArtifactFailure: pass
    else: raise ArtifactFailure("synthetic wrong runtime size admitted")
    try: strict_json(b'{"sha":"a","sha":"b"}')
    except ArtifactFailure: pass
    else: raise ArtifactFailure("synthetic duplicate metadata admitted")

    hosted()
    runner = Path(os.environ["RUNNER_TEMP"]).resolve(strict=True)
    with synthetic_root(runner) as root:
        archive=io.BytesIO()
        with zipfile.ZipFile(archive,"w",compression=zipfile.ZIP_DEFLATED) as z:
            z.writestr("runtime/llama-server.exe",b"MZsynthetic-server")
            z.writestr("runtime/ggml.dll",b"MZsynthetic-dll")
            z.writestr("runtime/ignore.exe",b"MZnot-extracted")
        data = archive.getvalue()
        archive_path = root/"synthetic-runtime.zip"
        model_path = root/"synthetic-model.gguf"
        model_bytes = b"GGUFsynthetic-not-a-model"
        archive_path.write_bytes(data)
        model_path.write_bytes(model_bytes)
        target=root/"runtime"
        win=frozen.WindowsKernel()
        with contextlib.ExitStack() as handles:
            handles.enter_context(win.lock_verified(model_path,len(model_bytes),hashlib.sha256(model_bytes).hexdigest(),b"GGUF"))
            held_archive = handles.enter_context(win.lock_verified(archive_path,len(data),hashlib.sha256(data).hexdigest(),b"PK\x03\x04"))
            entries=frozen.extract_runtime(held_archive,target)
            require(sorted(p.name for p,_,_ in entries)==["ggml.dll","llama-server.exe"],
                    "synthetic runtime allowlist extraction mismatch")
            require(not (target/"ignore.exe").exists(),"synthetic arbitrary executable extracted")
            for path,size,digest in entries:
                handles.enter_context(win.lock_verified(path,size,digest,b"MZ"))
            # Actual retained Windows handles, not mocked flags: writing or
            # deleting these exact fixture files while held must be refused.
            for path in [archive_path,model_path,*[p for p,_,_ in entries]]:
                try:
                    with path.open("r+b"): pass
                except OSError: pass
                else: raise ArtifactFailure("synthetic held artifact allowed write access")
                try: path.unlink()
                except OSError: pass
                else: raise ArtifactFailure("synthetic held artifact allowed deletion")
            require(model_path.read_bytes()==model_bytes and archive_path.read_bytes()==data,
                    "synthetic held artifact bytes changed")
        bad=io.BytesIO()
        with zipfile.ZipFile(bad,"w") as z:
            z.writestr("../escape.exe",b"MZunsafe")
        bad.seek(0)
        try:
            with zipfile.ZipFile(bad) as z: frozen.zip_members(z)
        except frozen.FixtureFailure: pass
        else: raise ArtifactFailure("synthetic ZIP traversal admitted")
        # Prove actual bounded child timeout and reaping on a tiny no-network
        # fixture. Ready marker distinguishes a killed active fixture from
        # a launch that never reached the intended worker.
        bounded_child(["--internal-sleep"],root,2,expect_timeout=True)
        require((root/"sleep-ready").is_file() and (root/"sleep-ready").read_bytes()==b"ok",
                "synthetic bounded worker never reached fixture")
    print("SILENTEXEC_NATIVE_ARTIFACT_PIN_AND_EXTRACTION_SYNTHETIC_PASS")

def main():
    if sys.argv[1:] == ["--synthetic"]:
        synthetic()
    elif len(sys.argv)==3 and sys.argv[1]=="--internal-download":
        child_download(sys.argv[2])
    elif sys.argv[1:] == ["--internal-sleep"]:
        hosted()
        require(os.environ.get(INTERNAL_ENV) == "1","isolated child admission missing")
        root = Path(os.environ[ROOT_ENV])
        frozen_helpers().real_dir(root)
        require(root.resolve(strict=True).parent == Path(os.environ["RUNNER_TEMP"]).resolve(strict=True) and
                root.name.startswith("silentexec-artifact-synthetic-"),"invalid synthetic child root")
        with (root/"sleep-ready").open("xb") as marker: marker.write(b"ok")
        time.sleep(30)
    else:
        raise ArtifactFailure("unsupported artifact fixture invocation")

if __name__=="__main__":
    try:
        main()
    except Exception:
        # All exceptions suppressed beyond one fixed category: no temporary
        # signed URLs, local paths, credentials, raw contents or tracebacks.
        print("SILENTEXEC_NATIVE_ARTIFACT_FIXTURE_FAIL",file=sys.stderr)
        sys.exit(1)
