#!/usr/bin/env python3
"""Runtime-only official llama.cpp archive inventory; no binary extraction or launch.

Only the isolated reviewed hosted branch may invoke the exact runtime-only
download helper. The sole output artifact is bounded JSON metadata, not
archive contents, model bytes, executable files, or license text.
"""
import ctypes
import hashlib
import io
import json
import os
from pathlib import Path
import re
import secrets
import stat
import struct
import sys
import time
import types
import warnings
import zipfile
import zlib

HOLDER_NAME = "owned_gguf_artifacts.py"
HOLDER_SIZE = 25607
HOLDER_SHA = "f335f35ecf34d8b6a7096c48ebb0643c0be6ed82d0b874200e6ba7b6047bb59f"
BRANCH = "refs/heads/qual/runtime-inventory-b13368-ff7567-v1"
REPO = "tahadeab-ai/silent-exec"
RUNTIME_NAME = "llama-b13368-bin-win-cpu-x64.zip"
RUNTIME_TAG = "b13368"
RUNTIME_REV = "7b923e60af99239b876f33c192b736623ab573cf"
RUNTIME_ID = 890029202
RUNTIME_SIZE = 27_446_602
RUNTIME_SHA = "6ddc1b22f4d41c191097cb1474e6ccc64d76f006c2b178cb04c61e64cddc103f"
SOURCE_LICENSE_SHA = "94f29bbed6a22c35b992c5c6ebf0e7c92f13b836b90f36f461c9cf2f0f1d010d"
SOURCE_LICENSE_BLOB = "e7dca554bcb802f98408383a864404e3aa4eacca"
REPORT_NAME = "silentexec-runtime-inventory-report.json"
MAX_REPORT = 256 * 1024
MAX_PREFIX = 1024 * 1024
MAX_ENTRIES = 256
MAX_ENTRY = 128 * 1024 * 1024
MAX_EXPANSION = 256 * 1024 * 1024


class InventoryFailure(Exception):
    """No remote, path, SID, or artifact contents in error output."""


def require(value):
    if not value:
        raise InventoryFailure()


def load_holder():
    path = Path(__file__).with_name(HOLDER_NAME)
    with path.open("rb") as f:
        content = f.read(HOLDER_SIZE * 2 + 1)
    require(len(content) <= HOLDER_SIZE * 2)
    if len(content) != HOLDER_SIZE or hashlib.sha256(content).hexdigest() != HOLDER_SHA:
        content = content.replace(b"\r\n", b"\n")
    require(len(content) == HOLDER_SIZE and hashlib.sha256(content).hexdigest() == HOLDER_SHA)
    module = types.ModuleType("silentexec_exact_runtime_inventory_holder")
    module.__file__ = str(path)
    exec(compile(content, HOLDER_NAME, "exec"), module.__dict__)
    expected = {
        "name": RUNTIME_NAME, "revision": RUNTIME_REV, "tag": RUNTIME_TAG,
        "asset_id": RUNTIME_ID, "size": RUNTIME_SIZE, "sha": RUNTIME_SHA,
        "magic": b"PK\x03\x04",
        "url": "https://github.com/ggml-org/llama.cpp/releases/download/b13368/" + RUNTIME_NAME,
    }
    require(module.RUNTIME == expected)
    return module


def hosted():
    require(os.name == "nt" and sys.maxsize > 2**32 and
            os.environ.get("GITHUB_ACTIONS") == "true" and
            os.environ.get("RUNNER_OS") == "Windows" and
            os.environ.get("GITHUB_REPOSITORY") == REPO and
            os.environ.get("GITHUB_REF") == BRANCH and
            os.environ.get("GITHUB_EVENT_NAME") == "push" and
            os.environ.get("GITHUB_RUN_ATTEMPT") == "1")


def fence(deadline):
    require(time.monotonic() < deadline)


def pe_kind(prefix, dll):
    # Bounded header check only; not executable/loader or signing proof.
    require(len(prefix) >= 64 and prefix[:2] == b"MZ")
    offset = struct.unpack_from("<I", prefix, 0x3C)[0]
    require(64 <= offset <= MAX_PREFIX - 26 and offset + 26 <= len(prefix))
    require(prefix[offset:offset + 4] == b"PE\0\0")
    machine, sections, _, _, _, opt_size, characteristics = struct.unpack_from(
        "<HHIIIHH", prefix, offset + 4)
    require(machine == 0x8664 and sections > 0 and opt_size >= 2 and
            offset + 24 + opt_size <= len(prefix) and
            struct.unpack_from("<H", prefix, offset + 24)[0] == 0x20B and
            bool(characteristics & 0x0002) and bool(characteristics & 0x2000) == dll)
    return "PE32+_AMD64_DLL" if dll else "PE32+_AMD64_EXE"


def notice_name(name):
    return any(re.fullmatch(r"(?:licen[sc]es?|copying|notices?|third[-_]?party[-_]?notices?|third[-_]?party[-_]?licen[sc]es?)(?:[._-][A-Za-z0-9._-]+)?",
                         piece, flags=re.IGNORECASE) for piece in name.rstrip("/").split("/"))


def inventory(archive, archive_size, frozen, deadline):
    fence(deadline)
    archive.seek(0)
    with zipfile.ZipFile(archive, "r") as z:
        # Reuse the exact already exercised full metadata preflight and
        # same-directory selection from the prior qualification. No extract.
        runtime = frozen.zip_members(z)
        selected = {info.filename: pieces[-1] for info, pieces in runtime}
        infos = z.infolist()
        require(0 < len(infos) <= MAX_ENTRIES and len(selected) >= 2)
        require(len({name.casefold() for name in selected.values()}) == len(selected))
        seen_offsets = set()
        compressed_total, total_size = 0, 0
        for info in infos:
            fence(deadline)
            name = info.filename
            require(name.isascii() and len(name) <= 1024 and not name.endswith("//") and
                    all(not re.match(r"(?:con|prn|aux|nul|conin\$|conout\$|com[0-9]|lpt[0-9])(?:\.|$)",
                                     part, re.IGNORECASE) for part in name.rstrip("/").split("/")) and
                    info.orig_filename == name and 0 <= info.header_offset < archive_size and
                    info.header_offset not in seen_offsets and
                    0 <= info.compress_size <= archive_size and 0 <= info.file_size <= MAX_ENTRY)
            seen_offsets.add(info.header_offset)
            compressed_total += info.compress_size
            total_size += info.file_size
            require(compressed_total <= archive_size and total_size <= MAX_EXPANSION)
            require(not info.flag_bits & (1 | 0x40 | 0x2000))
            require(not ((info.external_attr >> 16) & 0o7000))  # do not accept privileged mode bits
        report = []
        for info in infos:
            fence(deadline)
            name = info.filename
            size = info.file_size
            digest = hashlib.sha256()
            crc = 0
            total = 0
            prefix = bytearray()
            # ZipFile.open also checks the local header filename against
            # its central entry. Read to EOF with an independent CRC and
            # size/hash check; no extracted file or executable is created.
            with z.open(info, "r") as reader:
                while True:
                    fence(deadline)
                    block = reader.read(min(1024 * 1024, size + 1 - total))
                    fence(deadline)
                    if not block:
                        break
                    total += len(block)
                    require(total <= size)
                    digest.update(block)
                    crc = zlib.crc32(block, crc)
                    if name in selected and len(prefix) < MAX_PREFIX:
                        prefix.extend(block[:MAX_PREFIX - len(prefix)])
            require(total == size and crc == info.CRC)
            role = "ignore"
            pe = None
            if name in selected:
                basename = selected[name]
                dll = basename.lower().endswith(".dll")
                role = "dll" if dll else "server"
                require(dll or basename == "llama-server.exe")
                pe = pe_kind(prefix, dll)
            entry = {
                "name": name, "kind": "directory" if info.is_dir() else "regular",
                "size": size, "compressed_size": info.compress_size,
                "sha256": digest.hexdigest(), "crc32": f"{crc:08x}",
                "compression": "stored" if info.compress_type == zipfile.ZIP_STORED else "deflate",
                "flags": info.flag_bits, "external_attributes": info.external_attr,
                "create_system": info.create_system, "header_offset": info.header_offset,
                "central_extra_size": len(info.extra),
                "central_extra_sha256": hashlib.sha256(info.extra).hexdigest(),
                "role": role, "runtime_basename": selected.get(name), "pe": pe,
                "license_notice": not info.is_dir() and notice_name(name),
            }
            report.append(entry)
        require(sum(row["role"] == "server" for row in report) == 1 and
                any(row["role"] == "dll" for row in report))
        require(sum(row["size"] for row in report) == total_size)
        return sorted(report, key=lambda row: row["name"])


def synthetic_pe(dll=False):
    # Inert synthetically constructed header bytes, not a runnable image.
    data = bytearray(96)
    data[:2] = b"MZ"
    struct.pack_into("<I", data, 0x3C, 64)
    data[64:68] = b"PE\0\0"
    struct.pack_into("<HHIIIHH", data, 68, 0x8664, 1, 0, 0, 0, 2,
                     0x0002 | (0x2000 if dll else 0))
    struct.pack_into("<H", data, 88, 0x20B)
    return bytes(data)


def synthetic(frozen):
    server = synthetic_pe()
    dll = synthetic_pe(True)
    valid = [("runtime/", b""), ("runtime/llama-server.exe", server), ("runtime/ggml.dll", dll),
             ("LICENSE.txt", b"synthetic notice"), ("ignored.txt", b"ignore")]
    def make(items, compression=zipfile.ZIP_DEFLATED):
        stream = io.BytesIO()
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            with zipfile.ZipFile(stream, "w", compression=compression) as z:
                for name, data in items:
                    z.writestr(name, data)
        return stream
    def examine(stream):
        return inventory(stream, len(stream.getvalue()), frozen, time.monotonic() + 10)
    rows = examine(make(valid))
    stored = examine(make(valid, zipfile.ZIP_STORED))
    require(len(stored) == len(rows) and all(row["compression"] == "stored" for row in stored) and
            all(a["name"] == b["name"] and a["sha256"] == b["sha256"] for a, b in zip(rows, stored)))
    require(len(rows) == 5 and sum(row["kind"] == "directory" for row in rows) == 1 and
            sum(row["role"] == "server" for row in rows) == 1 and
            sum(row["role"] == "dll" for row in rows) == 1 and
            sum(row["license_notice"] for row in rows) == 1 and
            next(row for row in rows if row["role"] == "server")["sha256"] == hashlib.sha256(server).hexdigest())
    symlink = zipfile.ZipInfo("runtime/unsafe")
    symlink.create_system = 3
    symlink.external_attr = (stat.S_IFLNK | 0o777) << 16
    attacks = [
        valid + [("../escape", b"x")],
        valid + [("runtime/GGML.dll", dll)],
        valid + [("runtime/ggml.dll", dll)],
        valid + [(symlink, b"outside")],
        [("runtime/llama-server.exe", b"MZnot-pe"), ("runtime/ggml.dll", dll)],
        [("runtime/llama-server.exe", server), ("other/ggml.dll", dll)],
    ]
    for items in attacks:
        rejected = False
        try:
            examine(make(items))
        except (InventoryFailure, frozen.FixtureFailure, zipfile.BadZipFile):
            rejected = True
        require(rejected)
    print("SILENTEXEC_RUNTIME_INVENTORY_SYNTHETIC_PASS", flush=True)


class FileId(ctypes.Structure):
    _fields_ = [("volume", ctypes.c_uint64), ("file_id", ctypes.c_ubyte * 16)]


def file_id(win, file):
    import msvcrt
    api = win.k.GetFileInformationByHandleEx
    api.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_void_p, ctypes.c_uint32]
    api.restype = ctypes.c_int
    result = FileId()
    require(ctypes.sizeof(FileId) == 24 and api(msvcrt.get_osfhandle(file.fileno()), 18,
                ctypes.byref(result), ctypes.sizeof(FileId)) and any(result.file_id))
    return result.volume, bytes(result.file_id)


def run():
    hosted()
    holder = load_holder()
    frozen = holder.frozen_helpers()
    synthetic(frozen)
    runner = Path(os.environ["RUNNER_TEMP"])
    require(runner.is_absolute())
    frozen.real_dir(runner)
    runner = runner.resolve(strict=True)
    root = runner / (holder.ROOT_PREFIX + secrets.token_hex(16))
    root.mkdir()
    root = holder.validated_root(root)
    downloads = root / "downloads"
    downloads.mkdir()
    frozen.real_dir(downloads)
    # The prior reviewed child verifies exact live official asset digest,
    # size, immutable tag/source commit and HTTPS transfer before return.
    # This is the sole permitted network worker call: runtime, NOT model.
    holder.bounded_child(["--internal-download", "runtime"], root, 300)
    require(sorted(p.name for p in downloads.iterdir()) == [RUNTIME_NAME])
    print("SILENTEXEC_RUNTIME_INVENTORY_PINNED_RUNTIME_TRANSFER_PASS", flush=True)
    path = downloads / RUNTIME_NAME
    win = frozen.WindowsKernel()
    with win.lock_verified(path, RUNTIME_SIZE, RUNTIME_SHA, b"PK\x03\x04") as held:
        identity = file_id(win, held)
        rows = inventory(held, RUNTIME_SIZE, frozen, time.monotonic() + 120)
        held.seek(0)
        frozen.digest_stream(held, RUNTIME_SIZE, RUNTIME_SHA, b"PK\x03\x04")
        require(file_id(win, held) == identity)
        with win.lock_verified(path, RUNTIME_SIZE, RUNTIME_SHA, b"PK\x03\x04") as reopened:
            require(file_id(win, reopened) == identity)
        print("SILENTEXEC_RUNTIME_INVENTORY_HELD_FULL_MEMBERS_PASS", flush=True)
    # Exactly one public metadata report; no raw bytes, local paths,
    # tokens, source license text, or archive contents. Runtime/notice
    # inventory is factual, not approval for redistribution or launch.
    report = {
        "schema": 1,
        "archive": {"name": RUNTIME_NAME, "tag": RUNTIME_TAG, "revision": RUNTIME_REV,
                    "asset_id": RUNTIME_ID, "size": RUNTIME_SIZE, "sha256": RUNTIME_SHA},
        "source_license": {"spdx": "MIT", "source_revision": RUNTIME_REV,
                           "git_blob": SOURCE_LICENSE_BLOB, "sha256": SOURCE_LICENSE_SHA},
        "member_count": len(rows), "total_uncompressed": sum(row["size"] for row in rows),
        "runtime_count": sum(row["role"] in ("server", "dll") for row in rows),
        "notice_count": sum(row["license_notice"] for row in rows),
        "redistribution_qualified": False, "native_zip_extraction_qualified": False,
        "members": rows,
    }
    payload = (json.dumps(report, ensure_ascii=True, sort_keys=True, separators=(",", ":")) + "\n").encode("ascii")
    require(0 < len(payload) <= MAX_REPORT)
    report_path = runner / REPORT_NAME
    with report_path.open("xb") as out:
        out.write(payload)
        out.flush()
        os.fsync(out.fileno())
    frozen.regular(report_path)
    # Child is already reaped. Cleanup only this exact exclusive runtime
    # root and known downloaded archive; no recursive deletion. Failure
    # keeps the remaining private directory on the disposable worker.
    require(sorted(p.name for p in downloads.iterdir()) == [RUNTIME_NAME] and
            sorted(p.name for p in root.iterdir()) == ["downloads"])
    frozen.regular(path)
    path.unlink()
    downloads.rmdir()
    root.rmdir()
    print("SILENTEXEC_RUNTIME_INVENTORY_NO_RUNTIME_ASSET_RETAINED_PASS", flush=True)
    print("SILENTEXEC_RUNTIME_INVENTORY_REPORT_SHA256 " + hashlib.sha256(payload).hexdigest(), flush=True)
    print("SILENTEXEC_RUNTIME_INVENTORY_REPORT_PASS", flush=True)


if __name__ == "__main__":
    try:
        require(len(sys.argv) == 1)
        run()
    except Exception:
        print("SILENTEXEC_RUNTIME_INVENTORY_FAIL", flush=True)
        sys.exit(1)
