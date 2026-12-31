#!/usr/bin/env python3
"""Ephemeral Windows ZIP dependency resolution, not production integration.

No package compilation, runtime/model file, ZIP extraction, or executable
launch. Only an admitted candidate Cargo.lock and sanitized evidence may be
published; no commit or production lock modification.
"""
import datetime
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
import tomllib
import urllib.request

REPO = "tahadeab-ai/silent-exec"
BRANCH = "refs/heads/qual/zip-miniz-dependency-988d-v5"
TARGET = "x86_64-pc-windows-msvc"
TOOLCHAIN = "1.101.0-" + TARGET
REGISTRY = "registry+https://github.com/rust-lang/crates.io-index"
BASE = "988d61c32f5aa5262434833d8b16ed5addf4f78e"
MANIFEST = "desktop-app/src-tauri/Cargo.toml"
LOCK = "desktop-app/src-tauri/Cargo.lock"
MANIFEST_SHA = "c242a57197c3e4cb0457910260d7ddef28aa27d71a5bccad0e0e1e924649aa30"
LOCK_SHA = "d5bf2fd5dde05c4b5ce54bb80a0dcceeddd5003b3f82dd5746d993e1a06fe0c6"
ADDITION = """
[target.'cfg(all(windows, target_arch = "x86_64"))'.dev-dependencies]
zip = { version = "=9.10.1", default-features = false, features = ["deflate-flate2"] }
flate2 = { version = "=1.1.11", default-features = false, features = ["rust_backend"] }
"""
NEW = {
    ("zip", "9.10.1", REGISTRY): "2818a6b0a5ec71ca380f55ac6af397b26bfdb8e3764115e2e628245e096a6611",
    ("constant_time_eq", "0.6.2", REGISTRY): "144e7f1de087984240b7816d47f698b414979faa6f40839c5b86d6bd47db57b7",
    ("typed-path", "0.13.0", REGISTRY): "9ce898823d8cd0f028662d2f349694b1af0a5cc9be83f1d213a00d3147445e1e",
    ("zeroize", "1.9.2", REGISTRY): "85ccff8a4805aba1eaa4cd4afcd49f7557dd2cf5fd79ffc37f8959466effc5aa",
    ("zeroize_derive", "1.5.0", REGISTRY): "3c50655cbb0fe3fc43170059e702f1ce5e19b84cec58dc87b037a09935c2f328",
}
ROOT = ("silent-exec-desktop", "5.0.0", None)
# Actual diagnostic V4 ab7e1920, run 53037344535, job 164228147596:
# the only non-root existing-record difference was this exact lock union.
# zip 9.10.1 requests getrandom wasm_js only for wasm32; getrandom 0.4.3
# wasm_js enables js-sys and wasm-bindgen, both already locked. No other
# existing fields/records are exempted; the Windows closure must still
# reject these wasm packages and any unexpected linked dependency.
GETRANDOM = ("getrandom", "0.4.3", REGISTRY)
GETRANDOM_BEFORE = ["cfg-if", "libc", "r-efi 6.0.0"]
GETRANDOM_AFTER = ["cfg-if", "js-sys", "libc", "r-efi 6.0.0", "wasm-bindgen"]
EXISTING_ALLOWED = {
    ("flate2", "1.1.11"), ("miniz_oxide", "0.9.1"), ("adler2", "2.0.1"),
    ("simd-adler32", "0.3.10"), ("crc32fast", "1.5.5"), ("indexmap", "2.14.2"),
    ("memchr", "2.8.3"), ("getrandom", "0.4.3"), ("windows-sys", "0.61.2"),
    ("rustversion", "1.0.23"), ("proc-macro2", "1.0.107"), ("quote", "1.0.47"),
    ("syn", "2.0.119"), ("syn", "3.0.10"), ("unicode-ident", "1.0.27"),
    ("windows-link", "0.2.1"), ("cfg-if", "1.0.5"), ("equivalent", "1.0.3"),
    ("hashbrown", "0.17.2"), ("serde", "1.0.229"), ("serde_core", "1.0.229"),
    ("serde_derive", "1.0.229"),
}
OSV_URL = "https://api.osv.dev/v1/querybatch"
OUTPUT_DIR = "silentexec-zip-miniz-dependency-report"
MAX_METADATA = 32 * 1024 * 1024
MAX_LOCK = 512 * 1024
MAX_LICENSE = 2 * 1024 * 1024
SAFE_NAME = re.compile(r"[A-Za-z0-9_-]{1,100}\Z")
SAFE_VERSION = re.compile(r"[A-Za-z0-9.+-]{1,60}\Z")
SAFE_FEATURE = re.compile(r"[A-Za-z0-9_.+-]{1,100}\Z")
HEX64 = re.compile(r"[0-9a-f]{64}\Z")


class Hold(Exception):
    def __init__(self, category, name="-", version="-", detail="-"):
        self.category = category
        self.name = name if isinstance(name, str) and SAFE_NAME.fullmatch(name) else "-"
        self.version = version if isinstance(version, str) and SAFE_VERSION.fullmatch(version) else "-"
        self.detail = detail if isinstance(detail, str) and SAFE_FEATURE.fullmatch(detail) else "-"


def require(ok, category, key=None, detail="-"):
    if not ok:
        raise Hold(category, key[0] if key else "-", key[1] if key else "-", detail)


def strict_json(raw):
    def unique(items):
        result = {}
        for k, v in items:
            require(k not in result, "JSON_INVALID")
            result[k] = v
        return result

    def bad(_):
        raise Hold("JSON_INVALID")

    return json.loads(raw.decode("utf-8"), object_pairs_hook=unique, parse_constant=bad)


def regular(path):
    try:
        st = path.lstat()
        return stat.S_ISREG(st.st_mode) and not getattr(st, "st_file_attributes", 0) & 0x400
    except OSError:
        return False


def directory(path):
    try:
        st = path.lstat()
        return stat.S_ISDIR(st.st_mode) and not getattr(st, "st_file_attributes", 0) & 0x400
    except OSError:
        return False


def read_file(path, cap):
    require(regular(path), "SOURCE_INVALID")
    with path.open("rb") as f:
        raw = f.read(cap + 1)
    require(len(raw) <= cap, "SOURCE_INVALID")
    return raw


def normalized(path, cap, digest):
    raw = read_file(path, cap).replace(b"\r\n", b"\n")
    require(hashlib.sha256(raw).hexdigest() == digest, "SOURCE_INVALID")
    return raw


def run_command(args, cwd, env, seconds, cap, category):
    # Actual subprocess only for git/Cargo metadata/tree, never compile or
    # run any crate build scripts. Redact raw stdout/stderr. Bounded private
    # outputs polled while the directly owned process runs.
    with tempfile.TemporaryFile(dir=env["TEMP"]) as stdout, tempfile.TemporaryFile(dir=env["TEMP"]) as stderr:
        proc = subprocess.Popen(args, cwd=str(cwd), env=env, shell=False,
                                stdin=subprocess.DEVNULL, stdout=stdout, stderr=stderr)
        deadline = time.monotonic() + seconds
        try:
            while proc.poll() is None:
                if (time.monotonic() >= deadline or os.fstat(stdout.fileno()).st_size > cap or
                        os.fstat(stderr.fileno()).st_size > 4 * 1024 * 1024):
                    proc.kill()
                    proc.wait(timeout=10)
                    raise Hold(category, detail="BOUND")
                time.sleep(0.1)
        finally:
            if proc.poll() is None:
                proc.kill()
                proc.wait(timeout=10)
        require(proc.returncode == 0 and os.fstat(stdout.fileno()).st_size <= cap and
                os.fstat(stderr.fileno()).st_size <= 4 * 1024 * 1024, category)
        stdout.seek(0)
        return stdout.read(cap + 1)


def package_key(record):
    name, version, source = record.get("name"), record.get("version"), record.get("source")
    require(isinstance(name, str) and SAFE_NAME.fullmatch(name) is not None and
            isinstance(version, str) and SAFE_VERSION.fullmatch(version) is not None and
            (source is None or source == REGISTRY), "LOCK_SOURCE_INVALID")
    return name, version, source


def parse_lock(raw):
    parsed = tomllib.loads(raw.decode("utf-8"))
    require(isinstance(parsed.get("package"), list), "LOCK_INVALID")
    by_key = {}
    for item in parsed["package"]:
        key = package_key(item)
        require(key not in by_key, "LOCK_INVALID", key)
        if key[2] == REGISTRY:
            require(isinstance(item.get("checksum"), str) and HEX64.fullmatch(item["checksum"]) is not None,
                    "LOCK_INVALID", key)
        by_key[key] = item
    return parsed, by_key


def compare_locks(old, candidate):
    old_doc, before = parse_lock(old)
    candidate_doc, after = parse_lock(candidate)
    require({k: v for k, v in old_doc.items() if k != "package"} ==
            {k: v for k, v in candidate_doc.items() if k != "package"}, "LOCK_HEADER_CHANGED")
    for key in sorted(before.keys() - after.keys(), key=str):
        raise Hold("LOCK_EXISTING_REMOVED", key[0], key[1])
    for key in sorted(after.keys() - before.keys(), key=str):
        require(key in NEW, "LOCK_UNEXPECTED_NEW", key)
        require(after[key].get("checksum") == NEW[key], "LOCK_NEW_CHECKSUM", key)
    for key in NEW:
        require(key in after and key not in before, "LOCK_EXPECTED_NEW_MISSING", key)
    require(len(after) == len(before) + len(NEW), "LOCK_COUNT_CHANGED")
    require(GETRANDOM in before and GETRANDOM in after, "LOCK_GETRANDOM_DIFF", GETRANDOM)
    for key in before:
        if key == ROOT:
            previous = before[key].get("dependencies", [])
            current = after[key].get("dependencies", [])
            require(isinstance(previous, list) and isinstance(current, list) and
                    sorted(current) == sorted(previous + ["flate2", "zip"]) and
                    {k: v for k, v in before[key].items() if k != "dependencies"} ==
                    {k: v for k, v in after[key].items() if k != "dependencies"},
                    "LOCK_ROOT_DIFF", key)
        elif key == GETRANDOM:
            require(before[key].get("dependencies") == GETRANDOM_BEFORE and
                    after[key].get("dependencies") == GETRANDOM_AFTER and
                    {k: v for k, v in before[key].items() if k != "dependencies"} ==
                    {k: v for k, v in after[key].items() if k != "dependencies"},
                    "LOCK_GETRANDOM_DIFF", key)
        elif before[key] != after[key]:
            changed = sorted(k for k in set(before[key]) | set(after[key]) if before[key].get(k) != after[key].get(k))
            raise Hold("LOCK_EXISTING_CHANGED", key[0], key[1], changed[0] if changed else "UNKNOWN")
    return after


def licenses_for(package, key, cargo_home):
    expression = package.get("license")
    require(isinstance(expression, str) and len(expression) <= 128, "LICENSE_UNKNOWN", key)
    expected_new_licenses = {
        "zip": {"MIT"},
        "constant_time_eq": {"CC0-1.0", "MIT-0", "Apache-2.0"},
        "typed-path": {"MIT", "Apache-2.0"},
        "zeroize": {"Apache-2.0", "MIT"},
        "zeroize_derive": {"Apache-2.0", "MIT"},
    }
    if key in NEW:
        require(set(expression.split(" OR ")) == expected_new_licenses[key[0]],
                "LICENSE_NEW_EXPRESSION_CHANGED", key)
    # Explicit SPDX alternatives. Existing Unicode-ident generated data has
    # its pre-existing mandatory Unicode notice; never claim it is MIT-only.
    if key[:2] == ("unicode-ident", "1.0.27"):
        require(expression in ("(MIT OR Apache-2.0) AND Unicode-3.0",
            "(Apache-2.0 OR MIT) AND Unicode-3.0",
            "Unicode-3.0 AND (MIT OR Apache-2.0)", "Unicode-3.0 AND (Apache-2.0 OR MIT)"),
            "LICENSE_UNICODE_CHANGED", key)
        choice = "MIT AND Unicode-3.0"
    else:
        choices = expression.split(" OR ")
        require(all(x in ("MIT", "Apache-2.0", "Zlib", "0BSD", "CC0-1.0", "MIT-0", "Unlicense")
                    for x in choices) and ("MIT" in choices or "Apache-2.0" in choices),
                "LICENSE_NOT_MIT_APACHE", key)
        choice = "MIT" if "MIT" in choices else "Apache-2.0"
    path = Path(package["manifest_path"])
    require(path.is_absolute() and regular(path), "LICENSE_SOURCE_UNKNOWN", key)
    package_root = path.parent
    registry_src = (cargo_home / "registry" / "src").resolve(strict=True)
    require(package_root.resolve(strict=True).parent.parent == registry_src and
            package_root.name == key[0] + "-" + key[1] and directory(package_root),
            "LICENSE_SOURCE_UNKNOWN", key)
    notices = []
    for file in sorted(package_root.iterdir(), key=lambda p: p.name):
        if re.fullmatch(r"(?:license|copying|notice)[A-Za-z0-9._-]{0,100}", file.name, re.I):
            require(regular(file), "LICENSE_NOTICE_INVALID", key)
            data = read_file(file, MAX_LICENSE)
            require(0 < len(data) <= MAX_LICENSE, "LICENSE_NOTICE_INVALID", key)
            notices.append({"name": file.name, "bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()})
    require(0 < len(notices) <= 16, "LICENSE_NOTICE_MISSING", key)
    return {"expression": expression, "choice": choice, "notices": notices}


def verify_registry_archive(package, key, cargo_home, checksum):
    # Cargo verifies registry checksums during fetch. Independently hash
    # the exact compressed registry cache entry for every admitted closure
    # package; no archive extraction or package source execution here.
    source_root = Path(package["manifest_path"]).parent
    cache = cargo_home / "registry" / "cache" / source_root.parent.name / (key[0] + "-" + key[1] + ".crate")
    require(regular(cache), "REGISTRY_ARCHIVE_MISSING", key)
    require(0 < cache.stat().st_size <= 32 * 1024 * 1024, "REGISTRY_ARCHIVE_BOUND", key)
    digest = hashlib.sha256()
    total = 0
    with cache.open("rb") as archive:
        while True:
            data = archive.read(min(1024 * 1024, 32 * 1024 * 1024 + 1 - total))
            if not data:
                break
            total += len(data)
            require(total <= 32 * 1024 * 1024, "REGISTRY_ARCHIVE_BOUND", key)
            digest.update(data)
    require(total > 0 and digest.hexdigest() == checksum, "REGISTRY_ARCHIVE_CHECKSUM", key)
    return total


def feature_graph(metadata, tree, lock, cargo_home):
    packages = {item["id"]: item for item in metadata["packages"]}
    nodes = {node["id"]: node for node in metadata["resolve"]["nodes"]}
    by_key = {package_key(item): item for item in packages.values()}
    require(len(by_key) == len(packages), "FEATURE_GRAPH_INVALID")
    root = by_key.get(ROOT)
    require(root is not None and root["id"] == metadata["resolve"]["root"], "FEATURE_GRAPH_ROOT")
    zip_key = ("zip", "9.10.1", REGISTRY)
    flate_key = ("flate2", "1.1.11", REGISTRY)
    zip_pkg, flate_pkg = by_key.get(zip_key), by_key.get(flate_key)
    require(zip_pkg is not None and flate_pkg is not None, "FEATURE_GRAPH_MISSING")
    zip_id, flate_id = zip_pkg["id"], flate_pkg["id"]
    require(zip_id in nodes and flate_id in nodes, "FEATURE_GRAPH_MISSING")
    root_edges = nodes[root["id"]]["deps"]
    for expected in (zip_id, flate_id):
        matches = [dep for dep in root_edges if dep["pkg"] == expected]
        require(len(matches) == 1 and any(k.get("kind") == "dev" for k in matches[0]["dep_kinds"]),
                "FEATURE_NOT_DEV_ONLY")
        require(all(k.get("kind") == "dev" for k in matches[0]["dep_kinds"]),
                "FEATURE_NOT_DEV_ONLY")
    zip_features = set(nodes[zip_id]["features"])
    flate_features = set(nodes[flate_id]["features"])
    require(zip_features == {"_deflate-any", "deflate-flate2"}, "ZIP_FEATURE_UNEXPECTED")
    required_flate = {"rust_backend", "miniz_oxide", "any_impl"}
    allowed_flate = required_flate | {"default", "runtime_detection"}
    require(required_flate <= flate_features and flate_features <= allowed_flate,
            "FLATE_BACKEND_UNEXPECTED")
    feature_txt = tree.decode("utf-8", errors="strict")
    tree_flate = set(re.findall(r'flate2 feature "([A-Za-z0-9_.+-]+)"', feature_txt))
    tree_zip = set(re.findall(r'zip feature "([A-Za-z0-9_.+-]+)"', feature_txt))
    require(required_flate <= tree_flate and tree_flate <= allowed_flate and
            "deflate-flate2" in tree_zip and tree_zip <= zip_features, "FEATURE_TREE_UNEXPECTED")
    # Traverse actual target-filtered ZIP normal/build dependency edges.
    pending, visited = [zip_id], set()
    closure = []
    while pending:
        identifier = pending.pop()
        if identifier in visited:
            continue
        visited.add(identifier)
        require(len(visited) <= 64 and identifier in packages and identifier in nodes, "CLOSURE_INVALID")
        package = packages[identifier]
        key = package_key(package)
        require(key in lock and key[2] == REGISTRY and
                (key in NEW or key[:2] in EXISTING_ALLOWED), "CLOSURE_UNEXPECTED", key)
        features = nodes[identifier]["features"]
        require(all(isinstance(x, str) and SAFE_FEATURE.fullmatch(x) for x in features), "CLOSURE_FEATURE_INVALID", key)
        licenses = licenses_for(package, key, cargo_home)
        crate_bytes = verify_registry_archive(package, key, cargo_home, lock[key]["checksum"])
        closure.append({"name": key[0], "version": key[1], "checksum": lock[key]["checksum"],
                        "crate_bytes": crate_bytes, "features": sorted(features), "license": licenses})
        for dep in nodes[identifier]["deps"]:
            if any(kind.get("kind") in (None, "build") for kind in dep["dep_kinds"]):
                pending.append(dep["pkg"])
    require(zip_id in visited and flate_id in visited and
            any(row["name"] == "miniz_oxide" and row["version"] == "0.9.1" for row in closure) and
            any(row["name"] == "getrandom" and row["version"] == "0.4.3" for row in closure) and
            not any(row["name"] in ("zlib-rs", "js-sys", "wasm-bindgen") for row in closure) and
            all(any(row["name"] == name and row["version"] == ver for row in closure)
                for name, ver, _ in NEW), "CLOSURE_BACKEND_UNPROVEN")
    return {"zip_features": sorted(zip_features), "flate2_features": sorted(flate_features),
            "tree_zip_features": sorted(tree_zip), "tree_flate2_features": sorted(tree_flate),
            "closure": sorted(closure, key=lambda row: (row["name"], row["version"]))}


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def advisory_scope(closure):
    # Fixed public package/version names only; no project name, source,
    # repository data, user data, token, or lockfile sent to OSV.
    queries = [{"package": {"ecosystem": "crates.io", "name": row["name"]},
                "version": row["version"]} for row in closure]
    require(0 < len(queries) <= 64, "ADVISORY_SCOPE_INVALID")
    payload = json.dumps({"queries": queries}, separators=(",", ":")).encode("ascii")
    request = urllib.request.Request(OSV_URL, data=payload, method="POST", headers={
        "Content-Type": "application/json", "Accept": "application/json",
        "Accept-Encoding": "identity", "User-Agent": "Dependency-advisory-client/1",
    })
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())
    try:
        with opener.open(request, timeout=25) as response:
            require(response.status == 200 and response.geturl() == OSV_URL and
                    response.headers.get_content_type() == "application/json" and
                    response.headers.get("Content-Encoding", "identity") == "identity", "ADVISORY_UNAVAILABLE")
            raw = response.read(1024 * 1024 + 1)
        require(len(raw) <= 1024 * 1024, "ADVISORY_UNAVAILABLE")
        body = strict_json(raw)
    except Hold:
        raise
    except Exception:
        raise Hold("ADVISORY_UNAVAILABLE") from None
    require(isinstance(body, dict) and isinstance(body.get("results"), list) and
            len(body["results"]) == len(queries), "ADVISORY_UNAVAILABLE")
    for row, result in zip(closure, body["results"]):
        key = (row["name"], row["version"])
        require(isinstance(result, dict) and not result.get("next_page_token") and
                isinstance(result.get("vulns", []), list), "ADVISORY_INCOMPLETE", key)
        if result.get("vulns"):
            first = result["vulns"][0]
            advisory = first.get("id", "UNKNOWN") if isinstance(first, dict) else "UNKNOWN"
            require(False, "ADVISORY_MATCH", key, advisory)
    return {"endpoint": OSV_URL, "queried_utc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
            "public_package_version_count": len(queries), "response_sha256": hashlib.sha256(raw).hexdigest(),
            "matches": 0, "scope": "actual ZIP-linked Windows normal/build registry closure only; not full app security"}


def run():
    require(len(sys.argv) == 1 and os.name == "nt" and
            os.environ.get("GITHUB_ACTIONS") == "true" and
            os.environ.get("RUNNER_OS") == "Windows" and
            os.environ.get("GITHUB_REPOSITORY") == REPO and os.environ.get("GITHUB_REF") == BRANCH and
            os.environ.get("GITHUB_EVENT_NAME") == "push" and os.environ.get("GITHUB_RUN_ATTEMPT") == "1",
            "ADMISSION_INVALID")
    repo = Path(os.environ["GITHUB_WORKSPACE"]).resolve(strict=True)
    runner = Path(os.environ["RUNNER_TEMP"]).resolve(strict=True)
    require(directory(repo) and directory(runner), "ADMISSION_INVALID")
    original_manifest = normalized(repo / MANIFEST, 4096, MANIFEST_SHA)
    original_lock = normalized(repo / LOCK, MAX_LOCK, LOCK_SHA)
    # No ambient Cargo/Rustup configuration or credentials, and no inherited
    # PATH, proxy, token, credential-provider, source or Git helper settings.
    # The workflow installs the exact toolchain into its own fresh runner root.
    workroot = Path(tempfile.mkdtemp(prefix="silentexec-zip-resolve-", dir=runner))
    worktree = workroot / "checkout"
    cargo_home = workroot / "cargo-home"
    user_home = workroot / "public-home"
    private_temp = workroot / "temp"
    for child in (cargo_home, user_home, private_temp):
        child.mkdir()
        require(directory(child) and not any(child.iterdir()), "ADMISSION_INVALID")
    system = Path(os.environ["SystemRoot"])
    program_files = Path(os.environ["ProgramFiles"])
    rust_bin = runner / "silentexec-zip-rust-toolchain" / "rustup" / "toolchains" / TOOLCHAIN / "bin"
    cargo = rust_bin / "cargo.exe"
    rustc = rust_bin / "rustc.exe"
    git = program_files / "Git" / "cmd" / "git.exe"
    for base in (system, program_files, rust_bin, git.parent):
        require(base.is_absolute() and directory(base), "ADMISSION_INVALID")
    for executable in (cargo, rustc, git):
        require(regular(executable) and executable.resolve(strict=True) == executable, "ADMISSION_INVALID")
    empty_git_config = user_home / "gitconfig"
    with empty_git_config.open("xb"):
        pass
    empty_hooks = user_home / "hooks"
    empty_hooks.mkdir()
    env = {
        "SystemRoot": str(system), "WINDIR": str(system),
        "ComSpec": str(system / "System32" / "cmd.exe"),
        "PATH": os.pathsep.join(str(p) for p in (rust_bin, system / "System32", system, git.parent)),
        "TEMP": str(private_temp), "TMP": str(private_temp),
        "USERPROFILE": str(user_home), "HOME": str(user_home),
        "CARGO_HOME": str(cargo_home), "RUSTC": str(rustc),
        "CARGO_REGISTRIES_CRATES_IO_PROTOCOL": "sparse", "CARGO_NET_RETRY": "0",
        "CARGO_HTTP_TIMEOUT": "30", "CARGO_HTTP_SSL_VERIFY": "true",
        "GIT_CONFIG_NOSYSTEM": "1", "GIT_CONFIG_GLOBAL": str(empty_git_config),
        "GIT_TERMINAL_PROMPT": "0", "GIT_LFS_SKIP_SMUDGE": "1",
    }
    # Clear this isolated Python process environment as well so OSV TLS
    # cannot inherit key logging, certificate overrides or proxy settings.
    os.environ.clear()
    os.environ.update(env)
    # Cargo walks every ancestor from its working directory; also inspect
    # the manifest directory and its ancestors even if not consulted today.
    # Reject all config and credential files plus redirected .cargo dirs.
    # Fresh dedicated Cargo home may gain registry cache, but not config/auth.
    def assert_no_cargo_config(paths):
        locations = {cargo_home}
        for base in paths:
            require(base.is_absolute(), "CARGO_CONFIG_UNEXPECTED")
            for ancestor in (base, *base.parents):
                location = ancestor / ".cargo"
                try:
                    location.lstat()
                except FileNotFoundError:
                    continue
                require(directory(location), "CARGO_CONFIG_UNEXPECTED")
                locations.add(location)
        for location in locations:
            for name in ("config", "config.toml", "credentials", "credentials.toml"):
                try:
                    (location / name).lstat()
                except FileNotFoundError:
                    continue
                raise Hold("CARGO_CONFIG_UNEXPECTED")

    assert_no_cargo_config((repo, repo / "desktop-app/src-tauri", workroot))
    run_command([str(git), "-c", "core.hooksPath=" + str(empty_hooks), "-c", "credential.helper=", "worktree", "add", "--detach", str(worktree), "HEAD"],
                repo, env, 60, 1024 * 1024, "WORKTREE_FAILED")
    require(directory(worktree) and normalized(worktree / MANIFEST, 4096, MANIFEST_SHA) == original_manifest and
            normalized(worktree / LOCK, MAX_LOCK, LOCK_SHA) == original_lock, "WORKTREE_FAILED")
    assert_no_cargo_config((worktree, worktree / "desktop-app/src-tauri"))
    # Only the disposable detached worktree is modified, never original checkout.
    proposed = original_manifest + ADDITION.encode("ascii")
    (worktree / MANIFEST).write_bytes(proposed)
    print("SILENTEXEC_ZIP_DEP_EPHEMERAL_MANIFEST_PASS", flush=True)
    raw = run_command([str(cargo), "metadata", "--format-version", "1",
                       "--filter-platform", TARGET, "--manifest-path", MANIFEST],
                      worktree, env, 600, MAX_METADATA, "RESOLVE_FAILED")
    assert_no_cargo_config((worktree, worktree / "desktop-app/src-tauri"))
    metadata = strict_json(raw)
    candidate = read_file(worktree / LOCK, MAX_LOCK)
    lock = compare_locks(original_lock, candidate)
    require(read_file(worktree / MANIFEST, 4096) == proposed, "MANIFEST_MUTATED")
    changes = run_command([str(git), "-c", "core.hooksPath=" + str(empty_hooks), "-c", "credential.helper=", "diff", "--name-status", "--no-renames"], worktree, env,
                          20, 8192, "WORKTREE_DIFF_FAILED").decode("utf-8").splitlines()
    require(sorted(changes) == sorted(["M\t" + MANIFEST, "M\t" + LOCK]), "WORKTREE_DIFF_FAILED")
    print("SILENTEXEC_ZIP_DEP_EXACT_FIVE_AND_GETRANDOM_DELTA_PASS", flush=True)
    tree = run_command([str(cargo), "tree", "--locked", "--offline",
                        "--target", TARGET, "--edges", "features", "--invert", "flate2@1.1.11",
                        "--manifest-path", MANIFEST], worktree, env, 60, 4 * 1024 * 1024, "FEATURE_TREE_FAILED")
    assert_no_cargo_config((worktree, worktree / "desktop-app/src-tauri"))
    graph = feature_graph(metadata, tree, lock, cargo_home)
    print("SILENTEXEC_ZIP_DEP_WINDOWS_MINIZ_FEATURE_LICENSE_PASS", flush=True)
    advisory = advisory_scope(graph["closure"])
    print("SILENTEXEC_ZIP_DEP_OSV_EXACT_CLOSURE_PASS", flush=True)
    require(read_file(worktree / LOCK, MAX_LOCK) == candidate and
            read_file(worktree / MANIFEST, 4096) == proposed, "WORKTREE_DIFF_FAILED")
    evidence = {
        "schema": 1, "base_commit": BASE, "target": TARGET, "rust_toolchain": TOOLCHAIN,
        "base_lock_sha256": LOCK_SHA, "proposed_manifest_sha256": hashlib.sha256(proposed).hexdigest(),
        "candidate_lock_sha256": hashlib.sha256(candidate).hexdigest(),
        "candidate_lock_bytes": len(candidate),
        "exact_cross_target_lock_delta": {
            "name": GETRANDOM[0], "version": GETRANDOM[1],
            "before": GETRANDOM_BEFORE, "after": GETRANDOM_AFTER,
            "diagnostic_head": "ab7e1920081f719a4966634fcea14e97a5dacde1",
            "diagnostic_run": 53037344535, "diagnostic_job": 164228147596,
            "rationale": "zip 9.10.1 wasm32-only wasm_js feature; existing js-sys and wasm-bindgen lock edges, not Windows linked packages",
        },
        "added_registry_packages": [
            {"name": key[0], "version": key[1], "checksum": NEW[key]} for key in sorted(NEW)],
        "actual_graph": graph, "advisory": advisory, "production_qualified": False,
    }
    payload = (json.dumps(evidence, sort_keys=True, separators=(",", ":")) + "\n").encode("ascii")
    require(0 < len(payload) <= 256 * 1024, "EVIDENCE_INVALID")
    output = runner / OUTPUT_DIR
    output.mkdir()
    for name, data in (("candidate-Cargo.lock", candidate), ("feature-license-advisory.json", payload)):
        with (output / name).open("xb") as out:
            out.write(data)
            out.flush()
            os.fsync(out.fileno())
    require(sorted(p.name for p in output.iterdir()) == ["candidate-Cargo.lock", "feature-license-advisory.json"],
            "EVIDENCE_INVALID")
    # No recursive cleanup of an uncertain worktree; the isolated hosted
    # worker is disposable. Original checkout remains exact and untouched.
    print("SILENTEXEC_ZIP_DEP_CANDIDATE_LOCK_SHA256 " + evidence["candidate_lock_sha256"], flush=True)
    print("SILENTEXEC_ZIP_DEP_EVIDENCE_SHA256 " + hashlib.sha256(payload).hexdigest(), flush=True)
    print("SILENTEXEC_ZIP_DEP_REPORT_PASS", flush=True)


if __name__ == "__main__":
    try:
        run()
    except Hold as hold:
        print("SILENTEXEC_ZIP_DEP_HOLD " + hold.category + " " + hold.name + " " + hold.version + " " + hold.detail,
              flush=True)
        sys.exit(1)
    except Exception:
        print("SILENTEXEC_ZIP_DEP_HOLD UNCLASSIFIED - - -", flush=True)
        sys.exit(1)
