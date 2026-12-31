#!/usr/bin/env python3
"""Replay only the already-published 6,322-byte public inventory metadata artifact.

No runtime/model artifact request, no on-disk ZIP extraction, no executable,
no raw report/credential/URL/error output. Fixed GitHub metadata endpoints.
"""
import hashlib
import io
import json
import os
import re
import stat
import sys
import urllib.error
import urllib.parse
import urllib.request
import zipfile
import zlib

REPO = "tahadeab-ai/silent-exec"
REPO_ID = 1467377665
BRANCH = "refs/heads/qual/runtime-inventory-replay-ab6a8190-v1"
SOURCE_HEAD = "ab6a819040dfe50a8de8a5693775667815ef0675"
SOURCE_BRANCH = "qual/runtime-inventory-b13368-ff7567-v1"
SOURCE_RUN = 53032103012
ARTIFACT_ID = 18357745768
ARTIFACT_NAME = "llama-b13368-windows-runtime-inventory"
ZIP_SIZE = 6322
ZIP_SHA = "6be3aecd92e34ef12f0c9c9a54e1ba2e1f1873db8bd9c5569f549878652f091b"
REPORT_NAME = "silentexec-runtime-inventory-report.json"
REPORT_SHA = "6054d055a223afd2c1064bf88148ec548f34b61f632a40285a9caebe9767035a"
API = "https://api.github.com/repos/" + REPO + "/actions"
ARTIFACT_URL = API + "/artifacts/" + str(ARTIFACT_ID)
DOWNLOAD_URL = ARTIFACT_URL + "/zip"
RUN_URL = API + "/runs/" + str(SOURCE_RUN)

RUNTIME = {
    "name": "llama-b13368-bin-win-cpu-x64.zip",
    "tag": "b13368",
    "revision": "7b923e60af99239b876f33c192b736623ab573cf",
    "asset_id": 890029202,
    "size": 27_446_602,
    "sha256": "6ddc1b22f4d41c191097cb1474e6ccc64d76f006c2b178cb04c61e64cddc103f",
}
SOURCE_LICENSE = {
    "spdx": "MIT",
    "source_revision": RUNTIME["revision"],
    "git_blob": "e7dca554bcb802f98408383a864404e3aa4eacca",
    "sha256": "94f29bbed6a22c35b992c5c6ebf0e7c92f13b836b90f36f461c9cf2f0f1d010d",
}
MAX_REPORT = 256 * 1024
MAX_ENTRY = 128 * 1024 * 1024
MAX_EXPANSION = 256 * 1024 * 1024
EMPTY_SHA = hashlib.sha256(b"").hexdigest()
HEX64 = re.compile(r"[0-9a-f]{64}\Z")
HEX8 = re.compile(r"[0-9a-f]{8}\Z")
COMPONENT = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,126}\Z")
DEVICE = re.compile(r"(?:con|prn|aux|nul|conin\$|conout\$|com[0-9]|lpt[0-9])(?:\.|$)", re.I)
NOTICE = re.compile(r"(?:licen[sc]es?|copying|notices?|third[-_]?party[-_]?notices?|third[-_]?party[-_]?licen[sc]es?)(?:[._-][A-Za-z0-9._-]+)?\Z", re.I)
ENTRY_KEYS = {
    "name", "kind", "size", "compressed_size", "sha256", "crc32",
    "compression", "flags", "external_attributes", "create_system", "header_offset",
    "central_extra_size", "central_extra_sha256", "role", "runtime_basename", "pe",
    "license_notice",
}


class ReplayFailure(Exception):
    pass


def require(ok):
    if not ok:
        raise ReplayFailure()


def exact_int(value, lo, hi):
    return type(value) is int and lo <= value <= hi


def sha_text(value):
    return isinstance(value, str) and HEX64.fullmatch(value) is not None


def strict_json(raw):
    def unique(pairs):
        result = {}
        for k, v in pairs:
            require(k not in result)
            result[k] = v
        return result

    def no_constants(_):
        raise ReplayFailure()

    return json.loads(raw.decode("utf-8"), object_pairs_hook=unique, parse_constant=no_constants)


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        # Never let urllib replay Authorization onto any redirect.
        return None


def opener():
    # No ambient proxy or auth handler; default TLS certificate verification.
    return urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())


def read_body(response, cap, exact=None):
    require(response.headers.get("Content-Encoding", "identity") == "identity")
    lengths = response.headers.get_all("Content-Length", [])
    require(len(lengths) <= 1)
    if lengths:
        require(lengths[0].isascii() and lengths[0].isdigit())
        declared = int(lengths[0])
        require(declared <= cap and (exact is None or declared == exact))
    raw = response.read(cap + 1)
    require(len(raw) <= cap and (exact is None or len(raw) == exact) and
            (not lengths or len(raw) == declared))
    return raw


def api_request(url, token):
    require(url in (RUN_URL, ARTIFACT_URL, DOWNLOAD_URL))
    return urllib.request.Request(url, headers={
        "Accept": "application/vnd.github+json", "Authorization": "Bearer " + token,
        "X-GitHub-Api-Version": "2026-03-10", "Accept-Encoding": "identity",
        "User-Agent": "SilentExec-public-inventory-replay/1",
    })


def api_json(url, token):
    require(url in (RUN_URL, ARTIFACT_URL))
    with opener().open(api_request(url, token), timeout=20) as response:
        require(response.status == 200 and response.geturl() == url and
                response.headers.get_content_type() == "application/json")
        return strict_json(read_body(response, MAX_REPORT))


def verify_provenance(token):
    run = api_json(RUN_URL, token)
    require(isinstance(run, dict) and run.get("id") == SOURCE_RUN and
            run.get("status") == "completed" and run.get("conclusion") == "success" and
            run.get("event") == "push" and run.get("run_attempt") == 1 and
            run.get("head_sha") == SOURCE_HEAD and run.get("head_branch") == SOURCE_BRANCH and
            isinstance(run.get("repository"), dict) and run["repository"].get("id") == REPO_ID and
            run["repository"].get("full_name") == REPO and
            isinstance(run.get("head_repository"), dict) and run["head_repository"].get("id") == REPO_ID)
    artifact = api_json(ARTIFACT_URL, token)
    require(isinstance(artifact, dict) and artifact.get("id") == ARTIFACT_ID and
            artifact.get("name") == ARTIFACT_NAME and artifact.get("size_in_bytes") == ZIP_SIZE and
            artifact.get("digest") == "sha256:" + ZIP_SHA and artifact.get("expired") is False and
            artifact.get("url") == ARTIFACT_URL and artifact.get("archive_download_url") == DOWNLOAD_URL)
    source = artifact.get("workflow_run")
    require(isinstance(source, dict) and source.get("id") == SOURCE_RUN and
            source.get("head_sha") == SOURCE_HEAD and source.get("head_branch") == SOURCE_BRANCH and
            source.get("repository_id") == REPO_ID and source.get("head_repository_id") == REPO_ID)


def signed_location(token):
    # Exact official endpoint returns one 302 with a short-lived signed
    # download URL. The authenticated opener refuses all redirects.
    try:
        with opener().open(api_request(DOWNLOAD_URL, token), timeout=20):
            raise ReplayFailure()
    except urllib.error.HTTPError as error:
        try:
            require(error.code == 302 and error.geturl() == DOWNLOAD_URL)
            locations = error.headers.get_all("Location", [])
            require(len(locations) == 1)
            location = locations[0]
        finally:
            error.close()
    require(isinstance(location, str) and 0 < len(location) <= 8192 and
            all(0x21 <= ord(c) <= 0x7E for c in location))
    parsed = urllib.parse.urlsplit(location)
    host = parsed.hostname
    # Official hosted runner network reference lists these artifact hosts.
    require(parsed.scheme == "https" and parsed.port in (None, 443) and
            parsed.username is None and parsed.password is None and not parsed.fragment and
            isinstance(host, str) and
            (host == "results-receiver.actions.githubusercontent.com" or
             re.fullmatch(r"[a-z0-9]{3,63}\.blob\.core\.windows\.net", host) is not None))
    require(parsed.netloc == host or parsed.netloc == host + ":443")
    return location


def download_zip(location):
    # Construct a fresh unauthenticated request; token is not an argument.
    # Refuse secondary redirects. No local file, no signed URL printed.
    request = urllib.request.Request(location, headers={
        "Accept-Encoding": "identity", "User-Agent": "SilentExec-public-inventory-replay/1",
    })
    require(not request.has_header("Authorization"))
    with opener().open(request, timeout=25) as response:
        require(response.status == 200 and response.geturl() == location)
        raw = read_body(response, ZIP_SIZE, ZIP_SIZE)
    require(hashlib.sha256(raw).hexdigest() == ZIP_SHA)
    return raw


def report_json(raw):
    # Examine the already hash-pinned ZIP only in memory: exactly one
    # known JSON member, no extraction, no nested archive or binary file.
    require(len(raw) == ZIP_SIZE and hashlib.sha256(raw).hexdigest() == ZIP_SHA)
    with zipfile.ZipFile(io.BytesIO(raw), "r") as z:
        infos = z.infolist()
        require(len(infos) == 1)
        entry = infos[0]
        mode = stat.S_IFMT((entry.external_attr >> 16) & 0xFFFF)
        require(entry.filename == REPORT_NAME and entry.orig_filename == REPORT_NAME and
                not entry.is_dir() and mode in (0, stat.S_IFREG) and
                not entry.external_attr & 0x400 and
                not entry.flag_bits & (1 | 0x40 | 0x2000) and
                entry.compress_type in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED) and
                0 < entry.file_size <= MAX_REPORT and 0 < entry.compress_size <= ZIP_SIZE)
        with z.open(entry, "r") as member:
            content = member.read(MAX_REPORT + 1)
            require(len(content) == entry.file_size and not member.read(1))
        require(zlib.crc32(content) == entry.CRC and hashlib.sha256(content).hexdigest() == REPORT_SHA)
    report = strict_json(content)
    canonical = (json.dumps(report, ensure_ascii=True, sort_keys=True, separators=(",", ":")) + "\n").encode("ascii")
    require(canonical == content)
    return report


def member_schema(report):
    require(isinstance(report, dict) and set(report) == {
        "schema", "archive", "source_license", "member_count", "total_uncompressed",
        "runtime_count", "notice_count", "redistribution_qualified", "native_zip_extraction_qualified",
        "members",
    } and exact_int(report["schema"], 1, 1) and report["archive"] == RUNTIME and
        report["source_license"] == SOURCE_LICENSE and
        report["redistribution_qualified"] is False and report["native_zip_extraction_qualified"] is False and
        exact_int(report["member_count"], 52, 52) and exact_int(report["runtime_count"], 30, 30) and
        exact_int(report["notice_count"], 1, 1) and exact_int(report["total_uncompressed"], 0, MAX_EXPANSION))
    rows = report["members"]
    require(isinstance(rows, list) and len(rows) == 52)
    seen, prefixes, offsets = {}, {}, set()
    names, runtime, notices = [], [], 0
    total, compressed_total = 0, 0
    for row in rows:
        require(isinstance(row, dict) and set(row) == ENTRY_KEYS)
        name = row["name"]
        require(isinstance(name, str) and name.isascii() and 0 < len(name) <= 1024 and
                not name.endswith("//"))
        parts = name.rstrip("/").split("/")
        require(0 < len(parts) <= 8 and all(COMPONENT.fullmatch(p) and not p.endswith(".") and
                not DEVICE.match(p) for p in parts))
        key = "/".join(parts).casefold()
        require(key not in seen)
        for i in range(1, len(parts) + 1):
            spelling = "/".join(parts[:i])
            low = spelling.casefold()
            require(prefixes.get(low, spelling) == spelling)
            prefixes[low] = spelling
        seen[key] = (row, parts)
        names.append(name)
        kind, role = row["kind"], row["role"]
        require(kind in ("directory", "regular") and (kind == "directory") == name.endswith("/") and
                role in ("server", "dll", "ignore"))
        require(exact_int(row["size"], 0, MAX_ENTRY) and exact_int(row["compressed_size"], 0, RUNTIME["size"]) and
                exact_int(row["flags"], 0, 65535) and not row["flags"] & (1 | 0x40 | 0x2000) and
                exact_int(row["external_attributes"], 0, 2**32-1) and not row["external_attributes"] & 0x400 and
                exact_int(row["create_system"], 0, 255) and
                exact_int(row["header_offset"], 0, RUNTIME["size"]-1) and row["header_offset"] not in offsets and
                exact_int(row["central_extra_size"], 0, 65535) and
                sha_text(row["sha256"]) and sha_text(row["central_extra_sha256"]) and
                isinstance(row["crc32"], str) and HEX8.fullmatch(row["crc32"]) is not None and
                row["compression"] in ("stored", "deflate") and
                (row["compression"] != "stored" or row["size"] == row["compressed_size"]))
        offsets.add(row["header_offset"])
        mode = (row["external_attributes"] >> 16) & 0xFFFF
        unix_kind = stat.S_IFMT(mode)
        require(not mode & 0o7000 and unix_kind in (0, stat.S_IFREG, stat.S_IFDIR) and
                (unix_kind == 0 or (unix_kind == stat.S_IFDIR) == (kind == "directory")))
        if kind == "directory":
            require(row["size"] == 0 and row["sha256"] == EMPTY_SHA and row["crc32"] == "00000000" and role == "ignore")
        if row["central_extra_size"] == 0:
            require(row["central_extra_sha256"] == EMPTY_SHA)
        expected_notice = kind == "regular" and any(NOTICE.fullmatch(p) for p in parts)
        require(type(row["license_notice"]) is bool and row["license_notice"] == expected_notice)
        notices += int(row["license_notice"])
        expected_role = "ignore"
        if kind == "regular" and parts[-1] == "llama-server.exe":
            expected_role = "server"
        elif kind == "regular" and parts[-1].lower().endswith(".dll"):
            expected_role = "dll"
        require(role == expected_role)
        if role == "ignore":
            require(row["runtime_basename"] is None and row["pe"] is None)
        else:
            require(row["runtime_basename"] == parts[-1] and row["size"] > 0 and
                    row["pe"] == ("PE32+_AMD64_EXE" if role == "server" else "PE32+_AMD64_DLL"))
            runtime.append((row, parts))
        total += row["size"]
        compressed_total += row["compressed_size"]
        require(total <= MAX_EXPANSION and compressed_total <= RUNTIME["size"])
    require(names == sorted(names) and total == report["total_uncompressed"] and notices == 1 and len(runtime) == 30)
    for row, parts in seen.values():
        for i in range(1, len(parts)):
            parent = "/".join(parts[:i]).casefold()
            require(parent not in seen or seen[parent][0]["kind"] == "directory")
    servers = [(row, parts) for row, parts in runtime if row["role"] == "server"]
    require(len(servers) == 1 and all(parts[:-1] == servers[0][1][:-1] for _, parts in runtime) and
            len({parts[-1].casefold() for _, parts in runtime}) == 30)
    return rows


def member_line(index, row):
    # Every field has been checked before *any* member line is emitted.
    # No arbitrary JSON, local path, URL, content, or credentials.
    return " ".join([
        "SILENTEXEC_RUNTIME_REPLAY_MEMBER", f"{index:02d}", row["kind"], row["role"],
        str(row["size"]), str(row["compressed_size"]), row["sha256"], row["crc32"],
        row["compression"], str(row["flags"]), str(row["external_attributes"]),
        str(row["create_system"]), str(row["header_offset"]), str(row["central_extra_size"]),
        row["central_extra_sha256"], row["pe"] or "-", str(int(row["license_notice"])),
        row["runtime_basename"] or "-", row["name"],
    ])


def run():
    require(len(sys.argv) == 1 and os.environ.get("GITHUB_ACTIONS") == "true" and
            os.environ.get("RUNNER_OS") == "Windows" and os.environ.get("GITHUB_REPOSITORY") == REPO and
            os.environ.get("GITHUB_REF") == BRANCH and os.environ.get("GITHUB_RUN_ATTEMPT") == "1" and
            os.environ.get("GITHUB_EVENT_NAME") == "push")
    token = os.environ.pop("GITHUB_TOKEN", "")
    require(0 < len(token) <= 1024 and all(0x21 <= ord(c) <= 0x7E for c in token))
    verify_provenance(token)
    location = signed_location(token)
    del token
    print("SILENTEXEC_RUNTIME_REPLAY_PROVENANCE_PASS", flush=True)
    raw = download_zip(location)
    del location
    print("SILENTEXEC_RUNTIME_REPLAY_ZIP_HASH_PASS", flush=True)
    report = report_json(raw)
    print("SILENTEXEC_RUNTIME_REPLAY_JSON_HASH_PASS", flush=True)
    rows = member_schema(report)
    lines = [member_line(i, row) for i, row in enumerate(rows)]
    print("SILENTEXEC_RUNTIME_REPLAY_COUNTS 52 30 1 " + str(report["total_uncompressed"]), flush=True)
    for line in lines:
        print(line, flush=True)
    print("SILENTEXEC_RUNTIME_REPLAY_MANIFEST_PASS", flush=True)


if __name__ == "__main__":
    try:
        run()
    except Exception:
        print("SILENTEXEC_RUNTIME_REPLAY_FAIL", flush=True)
        sys.exit(1)
