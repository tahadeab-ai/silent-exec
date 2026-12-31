#!/usr/bin/env python3
"""Windows hosted-CI-only standalone text inference qualification.

This exercises the existing Rust admission/staging path and an isolated local
llama-server, NOT desktop Chat IPC, the production Ollama adapter, Agent, or UX.
No model/runtime distribution, no user data, no model/API credentials are used.
"""
import contextlib
import ctypes
from ctypes import wintypes as w
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import stat
import struct
import subprocess
import sys
import tempfile
import time
import unicodedata
import urllib.error
import urllib.parse
import urllib.request
import zipfile


MODEL = {
    "name": "qwen2.5-0.5b-instruct-q4_k_m.gguf",
    "url": "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/9217f5db79a29953eb74d5343926648285ec7e67/qwen2.5-0.5b-instruct-q4_k_m.gguf",
    "revision": "9217f5db79a29953eb74d5343926648285ec7e67",
    "license": "Apache-2.0",
    "size": 491_400_032,
    "sha": "74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db",
    "magic": b"GGUF",
}
RUNTIME = {
    "name": "llama-b13368-bin-win-cpu-x64.zip",
    "url": "https://github.com/ggml-org/llama.cpp/releases/download/b13368/llama-b13368-bin-win-cpu-x64.zip",
    "revision": "7b923e60af99239b876f33c192b736623ab573cf",
    "tag": "b13368",
    "asset_id": 890029202,
    "license": "MIT",
    "size": 27_446_602,
    "sha": "6ddc1b22f4d41c191097cb1474e6ccc64d76f006c2b178cb04c61e64cddc103f",
    "magic": b"PK\x03\x04",
}
# Immutable HF blob and GitHub tag assets may redirect only to these known
# provider-owned HTTPS delivery hosts. Unknown CDN changes fail closed.
DOWNLOAD_HOSTS = frozenset({
    "huggingface.co", "cas-bridge.xethub.hf.co", "us.aws.cdn.hf.co",
    "cdn-lfs.huggingface.co", "cdn-lfs-us-1.hf.co", "cdn-lfs-eu-1.hf.co",
    "github.com", "release-assets.githubusercontent.com",
})
MAX_BODY = 1024 * 1024
MAX_UNPACK = 256 * 1024 * 1024
MAX_ENTRY = 128 * 1024 * 1024
MAX_ENTRIES = 256
JOB_MEM_LIMIT = 3 * 1024 * 1024 * 1024
COMPONENT = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,126}\Z")
DEVICE = re.compile(r"(?:con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\.|$)", re.I)


class FixtureFailure(Exception):
    pass


def require(ok, stage):
    if not ok:
        raise FixtureFailure(stage)


def regular(path):
    st = path.lstat()
    require(stat.S_ISREG(st.st_mode) and not getattr(st, "st_file_attributes", 0) & 0x400,
            "non-regular or reparse file")


def real_dir(path):
    st = path.lstat()
    require(stat.S_ISDIR(st.st_mode) and not getattr(st, "st_file_attributes", 0) & 0x400,
            "non-directory or reparse root")


def check_url(url):
    u = urllib.parse.urlsplit(url)
    require(u.scheme == "https" and u.hostname in DOWNLOAD_HOSTS
            and u.port in (None, 443) and u.username is None and u.password is None
            and not u.fragment, "unapproved download URL")


class ApprovedRedirect(urllib.request.HTTPRedirectHandler):
    max_redirections = 5
    max_repeats = 1

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        check_url(newurl)
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def digest_stream(f, expected_size, expected_sha=None, magic=None):
    h = hashlib.sha256()
    total = 0
    first = True
    while True:
        block = f.read(1024 * 1024)
        if not block:
            break
        if first and magic:
            require(block.startswith(magic), "artifact header mismatch")
        first = False
        total += len(block)
        require(total <= expected_size, "artifact exceeds exact size")
        h.update(block)
    digest = h.hexdigest()
    require(total == expected_size, "artifact exact size mismatch")
    if expected_sha is not None:
        require(digest == expected_sha, "artifact SHA-256 mismatch")
    return digest


def download(pin, dest):
    check_url(pin["url"])
    # No ambient proxy, no credential handling, no custom authorization headers.
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), ApprovedRedirect())
    deadline = time.monotonic() + 300
    req = urllib.request.Request(pin["url"], headers={
        "Accept-Encoding": "identity", "User-Agent": "SilentExec-CI-public-fixture/1",
    })
    try:
        with opener.open(req, timeout=25) as response, dest.open("xb") as target:
            check_url(response.geturl())
            require(response.status == 200, "download HTTP status")
            require(response.headers.get("Content-Encoding", "identity") == "identity",
                    "unexpected download encoding")
            length = response.headers.get("Content-Length")
            require(length is None or length == str(pin["size"]), "download length mismatch")
            h = hashlib.sha256()
            total = 0
            while True:
                require(time.monotonic() < deadline, "download exceeded deadline")
                block = response.read(min(1024 * 1024, pin["size"] + 1 - total))
                if not block:
                    break
                if not total:
                    require(block.startswith(pin["magic"]), "download header mismatch")
                total += len(block)
                require(total <= pin["size"], "download exceeded exact bytes")
                h.update(block)
                target.write(block)
            require(total == pin["size"] and h.hexdigest() == pin["sha"],
                    "download size/digest mismatch")
            target.flush()
            os.fsync(target.fileno())
    except (urllib.error.URLError, TimeoutError, OSError, ValueError) as exc:
        # Do not print remote errors/temporary signed CDN URLs.
        raise FixtureFailure("pinned public artifact download failed") from None


def zip_members(z):
    infos = z.infolist()
    require(0 < len(infos) <= MAX_ENTRIES, "ZIP entry count")
    seen = {}
    directory_prefixes = {}
    total = 0
    for info in infos:
        name = info.filename
        require(info.orig_filename == name and "\\" not in name and not name.startswith("/"),
                "ZIP path not canonical")
        parts = name.rstrip("/").split("/")
        require(0 < len(parts) <= 8 and all(
            COMPONENT.fullmatch(p) and not p.endswith(".") and not DEVICE.match(p)
            for p in parts), "ZIP path unsafe")
        # Detect case variations, parents represented by files, symlinks,
        # reparse points and special modes before creating any file.
        key = "/".join(parts).casefold()
        require(key not in seen, "duplicate ZIP member")
        for i in range(1, len(parts) + 1):
            spelling = "/".join(parts[:i])
            lower = spelling.casefold()
            require(directory_prefixes.get(lower, spelling) == spelling,
                    "ZIP case collision")
            directory_prefixes[lower] = spelling
        unix_mode = (info.external_attr >> 16) & 0xFFFF
        kind = stat.S_IFMT(unix_mode)
        require(not info.external_attr & 0x400 and kind in (0, stat.S_IFREG, stat.S_IFDIR)
                and (kind == 0 or (kind == stat.S_IFDIR) == info.is_dir()),
                "ZIP link/reparse/special entry")
        require(not info.flag_bits & 1 and info.compress_type in (
            zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED), "ZIP entry format unsupported")
        require(0 <= info.file_size <= MAX_ENTRY and (not info.is_dir() or info.file_size == 0),
                "ZIP entry size")
        total += info.file_size
        require(total <= MAX_UNPACK, "ZIP expanded-size budget")
        seen[key] = (info, parts)
    for key, (_, parts) in seen.items():
        for i in range(1, len(parts)):
            parent = "/".join(parts[:i]).casefold()
            require(parent not in seen or seen[parent][0].is_dir(), "ZIP file/dir conflict")
    servers = [(i, p) for i, p in seen.values()
               if not i.is_dir() and p[-1].casefold() == "llama-server.exe"]
    require(len(servers) == 1 and servers[0][1][-1] == "llama-server.exe",
            "expected exactly one llama-server.exe")
    server_info, server_parts = servers[0]
    # All runtime DLLs must reside beside the server. Fail closed rather than
    # silently inheriting arbitrary loader paths or copying foreign libraries.
    dlls = [(i, p) for i, p in seen.values()
            if not i.is_dir() and p[-1].lower().endswith(".dll")]
    require(bool(dlls) and all(p[:-1] == server_parts[:-1] for _, p in dlls),
            "unexpected runtime DLL layout")
    return [(server_info, server_parts), *dlls]


def extract_runtime(archive_file, target):
    # A retained, verified, read-only archive handle feeds the ZIP reader.
    target.mkdir()
    real_dir(target)
    result = []
    with zipfile.ZipFile(archive_file) as z:
        entries = zip_members(z)
        for info, pieces in entries:
            # Flatten only the one reviewed server directory into a new
            # private runtime directory. No other executable or resource used.
            dest = target / pieces[-1]
            h = hashlib.sha256()
            total = 0
            with z.open(info) as reader, dest.open("xb") as output:
                while True:
                    block = reader.read(min(1024 * 1024, info.file_size + 1 - total))
                    if not block:
                        break
                    total += len(block)
                    require(total <= info.file_size, "ZIP inflated bytes too large")
                    h.update(block)
                    output.write(block)
                require(total == info.file_size, "ZIP size or integrity mismatch")
                output.flush()
                os.fsync(output.fileno())
            regular(dest)
            result.append((dest, total, h.hexdigest()))
    return result


# ctypes only used on the hosted Windows fixture. No untrusted command/process
# selection; the executable is the verified extracted server. All structures
# use Windows ABI types and size_t for pointer-width lengths.
class BasicLimits(ctypes.Structure):
    _fields_ = [
        ("PerProcessUserTimeLimit", ctypes.c_int64),
        ("PerJobUserTimeLimit", ctypes.c_int64),
        ("LimitFlags", w.DWORD),
        ("MinimumWorkingSetSize", ctypes.c_size_t),
        ("MaximumWorkingSetSize", ctypes.c_size_t),
        ("ActiveProcessLimit", w.DWORD),
        ("Affinity", ctypes.c_size_t),
        ("PriorityClass", w.DWORD),
        ("SchedulingClass", w.DWORD),
    ]


class IoCounters(ctypes.Structure):
    _fields_ = [(name, ctypes.c_uint64) for name in (
        "ReadOperationCount", "WriteOperationCount", "OtherOperationCount",
        "ReadTransferCount", "WriteTransferCount", "OtherTransferCount",
    )]


class ExtendedLimits(ctypes.Structure):
    _fields_ = [
        ("BasicLimitInformation", BasicLimits),
        ("IoInfo", IoCounters),
        ("ProcessMemoryLimit", ctypes.c_size_t),
        ("JobMemoryLimit", ctypes.c_size_t),
        ("PeakProcessMemoryUsed", ctypes.c_size_t),
        ("PeakJobMemoryUsed", ctypes.c_size_t),
    ]


class StartupInfo(ctypes.Structure):
    _fields_ = [
        ("cb", w.DWORD), ("lpReserved", w.LPWSTR), ("lpDesktop", w.LPWSTR),
        ("lpTitle", w.LPWSTR), ("dwX", w.DWORD), ("dwY", w.DWORD),
        ("dwXSize", w.DWORD), ("dwYSize", w.DWORD), ("dwXCountChars", w.DWORD),
        ("dwYCountChars", w.DWORD), ("dwFillAttribute", w.DWORD), ("dwFlags", w.DWORD),
        ("wShowWindow", w.WORD), ("cbReserved2", w.WORD), ("lpReserved2", ctypes.c_void_p),
        ("hStdInput", w.HANDLE), ("hStdOutput", w.HANDLE), ("hStdError", w.HANDLE),
    ]


class StartupInfoEx(ctypes.Structure):
    _fields_ = [("base", StartupInfo), ("attributes", ctypes.c_void_p)]


class ProcessInfo(ctypes.Structure):
    _fields_ = [
        ("hProcess", w.HANDLE), ("hThread", w.HANDLE),
        ("dwProcessId", w.DWORD), ("dwThreadId", w.DWORD),
    ]


class FileInfo(ctypes.Structure):
    _fields_ = [
        ("attributes", w.DWORD), ("creation", w.FILETIME), ("access", w.FILETIME),
        ("write", w.FILETIME), ("volume", w.DWORD), ("size_high", w.DWORD),
        ("size_low", w.DWORD), ("links", w.DWORD), ("index_high", w.DWORD),
        ("index_low", w.DWORD),
    ]


class Tcp4Row(ctypes.Structure):
    _fields_ = [(name, w.DWORD) for name in ("state", "local_addr", "local_port",
                                             "remote_addr", "remote_port", "pid")]


class Tcp6Row(ctypes.Structure):
    _fields_ = [
        ("local_addr", ctypes.c_ubyte * 16), ("local_scope", w.DWORD),
        ("local_port", w.DWORD), ("remote_addr", ctypes.c_ubyte * 16),
        ("remote_scope", w.DWORD), ("remote_port", w.DWORD),
        ("state", w.DWORD), ("pid", w.DWORD),
    ]


class WindowsKernel:
    def __init__(self):
        self.k = ctypes.WinDLL("kernel32", use_last_error=True)
        self.ip = ctypes.WinDLL("iphlpapi", use_last_error=True)

        def proto(name, result, args, lib=self.k):
            fn = getattr(lib, name)
            fn.restype, fn.argtypes = result, args

        handle, ptr, dword = w.HANDLE, ctypes.c_void_p, w.DWORD
        proto("CreateJobObjectW", handle, [ptr, w.LPCWSTR])
        proto("SetInformationJobObject", w.BOOL, [handle, ctypes.c_int, ptr, dword])
        proto("QueryInformationJobObject", w.BOOL,
              [handle, ctypes.c_int, ptr, dword, ctypes.POINTER(dword)])
        proto("InitializeProcThreadAttributeList", w.BOOL,
              [ptr, dword, dword, ctypes.POINTER(ctypes.c_size_t)])
        proto("UpdateProcThreadAttribute", w.BOOL,
              [ptr, dword, ctypes.c_size_t, ptr, ctypes.c_size_t, ptr, ptr])
        proto("DeleteProcThreadAttributeList", None, [ptr])
        proto("TerminateJobObject", w.BOOL, [handle, w.UINT])
        proto("TerminateProcess", w.BOOL, [handle, w.UINT])
        proto("CloseHandle", w.BOOL, [handle])
        proto("WaitForSingleObject", dword, [handle, dword])
        proto("ResumeThread", dword, [handle])
        proto("CreateProcessW", w.BOOL, [
            w.LPCWSTR, w.LPWSTR, ptr, ptr, w.BOOL, dword, ptr, w.LPCWSTR,
            ctypes.POINTER(StartupInfo), ctypes.POINTER(ProcessInfo),
        ])
        proto("CreateFileW", handle,
              [w.LPCWSTR, dword, dword, ptr, dword, dword, handle])
        proto("GetFileInformationByHandle", w.BOOL, [handle, ctypes.POINTER(FileInfo)])
        proto("GetExtendedTcpTable", dword,
              [ptr, ctypes.POINTER(dword), w.BOOL, dword, ctypes.c_int, dword], self.ip)

    @contextlib.contextmanager
    def lock_verified(self, path, size, sha, magic=None):
        import msvcrt

        regular(path)
        # GENERIC_READ, FILE_SHARE_READ (no write/delete sharing), OPEN_EXISTING,
        # OPEN_REPARSE_POINT. Hold the handle through model execution.
        h = self.k.CreateFileW(str(path), 0x80000000, 1, None, 3, 0x00200000, None)
        require(h not in (None, ctypes.c_void_p(-1).value), "open read-locked artifact")
        try:
            info = FileInfo()
            require(self.k.GetFileInformationByHandle(h, ctypes.byref(info))
                    and not info.attributes & (0x400 | 0x10)
                    and info.links == 1
                    and ((info.size_high << 32) | info.size_low) == size,
                    "locked file identity/size")
            fd = msvcrt.open_osfhandle(h, os.O_RDONLY | os.O_BINARY)
            h = None  # fd owns it
            with os.fdopen(fd, "rb") as file:
                digest_stream(file, size, sha, magic)
                file.seek(0)
                yield file
        finally:
            if h is not None:
                self.k.CloseHandle(h)

    def listeners(self):
        result = []
        for af, row_type in ((socket.AF_INET, Tcp4Row), (socket.AF_INET6, Tcp6Row)):
            size = w.DWORD(0)
            status = self.ip.GetExtendedTcpTable(None, ctypes.byref(size), False, af, 3, 0)
            require(status == 122 and 4 <= size.value <= 1_048_576, "TCP table sizing")
            for _ in range(3):
                allocated = size.value
                table = ctypes.create_string_buffer(allocated)
                status = self.ip.GetExtendedTcpTable(
                    table, ctypes.byref(size), False, af, 3, 0)
                if status == 0:
                    break
                require(status == 122 and 4 <= size.value <= 1_048_576, "TCP table refresh")
            require(status == 0, "TCP table read")
            count = struct.unpack_from("<I", table.raw)[0]
            width = ctypes.sizeof(row_type)
            require(4 + count * width <= allocated, "TCP table layout")
            for index in range(count):
                row = row_type.from_buffer_copy(table, 4 + index * width)
                if row.state != 2:  # MIB_TCP_STATE_LISTEN
                    continue
                addr = (socket.inet_ntoa(struct.pack("<I", row.local_addr))
                        if af == socket.AF_INET else
                        socket.inet_ntop(socket.AF_INET6, bytes(row.local_addr)))
                result.append((addr, socket.ntohs(row.local_port & 0xFFFF), row.pid))
        return result


class OwnedServer:
    """Create suspended inside bounded kill-on-close job, then resume."""
    def __init__(self, win, exe, model, key_file, alias, port, root):
        self.win = win
        self.job = None
        self.proc = ProcessInfo()
        self.assigned = False
        self.resumed = False
        self.peak_bytes = None
        self.port = port
        if any(row[1] == port for row in win.listeners()):
            raise FixtureFailure("reserved listener port unexpectedly occupied")
        k = win.k
        try:
            self.job = k.CreateJobObjectW(None, None)
            require(self.job, "create owned job")
            limits = ExtendedLimits()
            # KILL_ON_JOB_CLOSE | ACTIVE_PROCESS | PROCESS_MEMORY | JOB_MEMORY
            limits.BasicLimitInformation.LimitFlags = 0x2000 | 0x8 | 0x100 | 0x200
            limits.BasicLimitInformation.ActiveProcessLimit = 1
            limits.ProcessMemoryLimit = JOB_MEM_LIMIT
            limits.JobMemoryLimit = JOB_MEM_LIMIT
            require(k.SetInformationJobObject(self.job, 9, ctypes.byref(limits),
                                              ctypes.sizeof(limits)), "configure bounded job")
            args = [
                str(exe), "--model", str(model), "--alias", alias,
                "--host", "127.0.0.1", "--port", str(port),
                "--api-key-file", str(key_file),
                "--threads", "2", "--ctx-size", "2048", "--parallel", "1",
                "--n-gpu-layers", "0",
                "--no-agent", "--no-webui", "--no-webui-mcp-proxy", "--no-slots",
                "--no-context-shift", "--cache-ram", "0", "--no-cache-prompt",
                "--log-disable",
            ]
            system_root = Path(os.environ["SystemRoot"]).resolve(strict=True)
            # No inherited HF, GitHub, proxy, model provider or user config
            # environment. Explicit local executable, no shell/PATH search.
            env = {
                "SystemRoot": str(system_root),
                "WINDIR": str(system_root),
                "PATH": str(exe.parent) + ";" + str(system_root / "System32"),
                "TEMP": str(root), "TMP": str(root),
            }
            envblock = ctypes.create_unicode_buffer(
                "\0".join(f"{key}={value}" for key, value in sorted(env.items(),
                    key=lambda item: item[0].upper())) + "\0\0")
            cmd = ctypes.create_unicode_buffer(subprocess.list2cmdline(args))
            # PROC_THREAD_ATTRIBUTE_JOB_LIST assigns the owned job during
            # creation (Windows 10+); no cancellation gap outside the job.
            attr_size = ctypes.c_size_t()
            require(not k.InitializeProcThreadAttributeList(None, 1, 0, ctypes.byref(attr_size))
                    and 0 < attr_size.value <= 65536, "size startup attributes")
            attr = ctypes.create_string_buffer(attr_size.value)
            require(k.InitializeProcThreadAttributeList(attr, 1, 0, ctypes.byref(attr_size)),
                    "initialize startup attributes")
            try:
                handles = (w.HANDLE * 1)(self.job)
                require(k.UpdateProcThreadAttribute(attr, 0, 0x0002000D,
                        ctypes.byref(handles), ctypes.sizeof(handles), None, None),
                        "set creation-time owned job")
                start = StartupInfoEx()
                start.base.cb = ctypes.sizeof(start)
                start.attributes = ctypes.cast(attr, ctypes.c_void_p)
                # SUSPENDED | UNICODE_ENVIRONMENT | NO_WINDOW | EXTENDED_STARTUPINFO
                require(k.CreateProcessW(str(exe), cmd, None, None, False,
                                         0x4 | 0x400 | 0x08000000 | 0x00080000,
                                         ctypes.cast(envblock, ctypes.c_void_p),
                                         str(exe.parent), ctypes.byref(start.base),
                                         ctypes.byref(self.proc)), "create runtime inside owned job")
                self.assigned = True
            finally:
                k.DeleteProcThreadAttributeList(attr)
            require(k.ResumeThread(self.proc.hThread) == 1,
                    "resume the single suspended runtime thread")
            self.resumed = True
            require(k.CloseHandle(self.proc.hThread), "close runtime thread handle")
            self.proc.hThread = None
        except BaseException:
            self.close()
            raise

    def owned_listener(self, waiting=False):
        require(self.win.k.WaitForSingleObject(self.proc.hProcess, 0) == 258,
                "owned runtime exited")
        listeners = self.win.listeners()
        at_port = [row for row in listeners if row[1] == self.port]
        owned = [row for row in listeners if row[2] == self.proc.dwProcessId]
        if waiting and not at_port:
            require(not owned, "owned runtime bound unexpected listener")
            return False
        require(at_port == owned == [("127.0.0.1", self.port, self.proc.dwProcessId)],
                "listener is not uniquely owned IPv4 loopback")
        return True

    def close(self):
        # A failed creation is fail-closed; kill only the exact
        # process handle. On cancellation the job's kill-on-close is a
        # fail-safe even if Python never reaches this finally block.
        k = self.win.k
        cleanup_ok = True
        if self.job:
            if self.assigned:
                info = ExtendedLimits()
                if k.QueryInformationJobObject(
                    self.job, 9, ctypes.byref(info), ctypes.sizeof(info), None
                ):
                    self.peak_bytes = info.PeakProcessMemoryUsed
                if self.proc.hProcess and k.WaitForSingleObject(self.proc.hProcess, 0) == 258:
                    cleanup_ok = bool(k.TerminateJobObject(self.job, 1))
            cleanup_ok = bool(k.CloseHandle(self.job)) and cleanup_ok
            self.job = None
        if self.proc.hProcess:
            if not self.assigned and k.WaitForSingleObject(self.proc.hProcess, 0) == 258:
                cleanup_ok = bool(k.TerminateProcess(self.proc.hProcess, 1)) and cleanup_ok
            cleanup_ok = k.WaitForSingleObject(self.proc.hProcess, 10_000) == 0 and cleanup_ok
            if self.proc.hThread:
                cleanup_ok = bool(k.CloseHandle(self.proc.hThread)) and cleanup_ok
                self.proc.hThread = None
            cleanup_ok = bool(k.CloseHandle(self.proc.hProcess)) and cleanup_ok
            self.proc.hProcess = None
        # Do not contact any unexpected listener or kill its PID.
        require(not self.proc.dwProcessId or not any(row[2] == self.proc.dwProcessId and row[1] == self.port
                        for row in self.win.listeners()), "owned listener survived cleanup")
        require(cleanup_ok, "owned runtime cleanup failed")


def request(server, verb, suffix, api_key=None, payload=None, timeout=20):
    require(suffix in ("/health", "/v1/models", "/v1/chat/completions"),
            "unexpected inference API endpoint")
    server.owned_listener()
    headers = {"Accept": "application/json", "Accept-Encoding": "identity", "Connection": "close"}
    if api_key is not None:
        headers["Authorization"] = "Bearer " + api_key
    body = None
    if payload is not None:
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        require(len(body) < 4096, "request budget")
        headers["Content-Type"] = "application/json"
    conn = http.client.HTTPConnection("127.0.0.1", server.port, timeout=timeout)
    start = time.monotonic()
    try:
        conn.request(verb, suffix, body=body, headers=headers)
        response = conn.getresponse()
        require(response.getheader("Content-Encoding", "identity") == "identity",
                "unexpected local response encoding")
        # Max total size and a bounded deadline while consuming raw response.
        data = bytearray()
        while True:
            require(time.monotonic() - start <= timeout, "local response timeout")
            part = response.read(min(8192, MAX_BODY + 1 - len(data)))
            if not part:
                break
            data.extend(part)
            require(len(data) <= MAX_BODY, "local response too large")
        status_code = response.status
    finally:
        conn.close()
    server.owned_listener()
    return status_code, json.loads(data.decode("utf-8"))


def ready(server, key, alias):
    deadline = time.monotonic() + 100
    while time.monotonic() < deadline:
        if server.owned_listener(waiting=True):
            code, status = request(server, "GET", "/health", key, timeout=10)
            if code == 200 and status.get("status") == "ok":
                break
            require(code == 503, "unexpected health status")
        time.sleep(0.5)
    else:
        raise FixtureFailure("owned runtime readiness deadline")
    for wrong in (None, secrets.token_hex(32)):
        code, _ = request(server, "GET", "/v1/models", wrong)
        require(code == 401, "runtime authentication was not enforced")
    code, response = request(server, "GET", "/v1/models", key)
    data = response.get("data")
    require(code == 200 and isinstance(data, list) and len(data) == 1
            and data[0].get("id") == alias, "runtime exact model identity mismatch")


def normalize_answer(text):
    require(isinstance(text, str) and 0 < len(text) <= 128, "text response budget")
    # One-word answers only (optional terminal punctuation and Arabic
    # diacritics). Do not silently accept a wrong or contradictory answer.
    text = unicodedata.normalize("NFC", text).strip().lower()
    text = "".join(c for c in text if unicodedata.category(c) != "Mn")
    return text.rstrip(".!؟").strip()


def complete(server, key, alias, messages):
    code, out = request(server, "POST", "/v1/chat/completions", key, {
        "model": alias,
        "messages": messages,
        "stream": False,
        "cache_prompt": False,
        "temperature": 0.0,
        "seed": 141,
        "max_tokens": 32,
    }, timeout=45)
    choices = out.get("choices")
    require(code == 200 and out.get("model") == alias
            and isinstance(choices, list) and len(choices) == 1,
            "invalid real inference response")
    msg = choices[0].get("message")
    require(choices[0].get("finish_reason") == "stop" and isinstance(msg, dict)
            and msg.get("role") == "assistant" and not msg.get("tool_calls"),
            "real text inference did not complete")
    content = msg.get("content")
    normalize_answer(content)
    return content


def bilingual(server, key, alias):
    # Fixed, preregistered semantic fixture: two independent conversation
    # histories interleaved; second user turn contains no answer/color.
    # Actual model-generated first replies become the assistant turns.
    cases = [
        ("en", "My box is green. What color is my box? Answer with one word.",
         "What color did I tell you about earlier? Answer with one word.", {"green"}),
        ("ar", "صندوقي أحمر. ما لون صندوقي؟ أجب بكلمة واحدة.",
         "ما اللون الذي أخبرتك به سابقًا؟ أجب بكلمة واحدة.", {"أحمر", "احمر", "الأحمر", "الاحمر"}),
    ]
    histories = []
    result = []
    for lang, first, follow, expected in cases:
        messages = [{"role": "user", "content": first}]
        started = time.monotonic()
        answer = complete(server, key, alias, messages)
        require(normalize_answer(answer) in expected, lang + ": first semantic assertion")
        result.append({"language": lang, "turn": 1, "passed": True,
                       "elapsed_ms": round((time.monotonic() - started) * 1000)})
        messages.append({"role": "assistant", "content": answer})
        messages.append({"role": "user", "content": follow})
        histories.append((lang, messages, expected))
    for lang, messages, expected in histories:
        started = time.monotonic()
        answer = complete(server, key, alias, messages)
        require(normalize_answer(answer) in expected, lang + ": follow-up semantic assertion")
        result.append({"language": lang, "turn": 2, "passed": True,
                       "elapsed_ms": round((time.monotonic() - started) * 1000)})
    return result


def fixture():
    require(os.name == "nt" and ctypes.sizeof(ctypes.c_void_p) == 8
            and os.environ.get("GITHUB_ACTIONS") == "true"
            and os.environ.get("RUNNER_OS") == "Windows"
            and os.environ.get("RUNNER_ARCH") == "X64", "hosted Windows x64 only")
    runner_temp = Path(os.environ["RUNNER_TEMP"]).resolve(strict=True)
    real_dir(runner_temp)
    require(shutil.disk_usage(runner_temp).free >= 2_000_000_000, "fixture disk headroom")
    repo = Path(__file__).resolve().parents[3]
    manifest = repo / "core-rust" / "Cargo.toml"
    require(manifest.is_file(), "exact fixture repository checkout")
    # Set timeout/deadline and process memory budgets separately. The download
    # and model runtime never enter repo files, persistent local app storage,
    # or Actions artifacts.
    result = {"fixture": "standalone-local-real-gguf", "production_ipc_tested": False,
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
        # Actual existing app-core admission code; no production config or
        # API key exists yet. Cargo uses the checked-out lock and only this
        # ignored test. Build/network dependencies are ordinary hosted CI.
        env = os.environ.copy()
        env["SILENTEXEC_CI_MANAGED_ROOT"] = str(root)
        cargo = shutil.which("cargo.exe")
        require(cargo is not None, "hosted Rust cargo unavailable")
        subprocess.run([cargo, "+stable-x86_64-pc-windows-msvc", "test", "--locked",
                        "--manifest-path", str(manifest), "-p", "silent-exec-pc",
                        "--test", "managed_windows_cpu_real_fixture", "--",
                        "--ignored", "--exact", "ci_stage_exact_approved_pair", "--nocapture"],
                       cwd=repo, env=env, check=True, timeout=480)
        result["actual_rust_staging_passed"] = True
        stage = root / "stage" / ("stage-v1-" + MODEL["sha"] + "-" + RUNTIME["sha"])
        real_dir(stage)
        model_path = stage / MODEL["name"]
        archive_path = stage / RUNTIME["name"]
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
    print("SILENTEXEC_REAL_GGUF_RESULT " + json.dumps(result, ensure_ascii=True, sort_keys=True))
    print("SILENTEXEC_REAL_GGUF_FIXTURE_PASS")


if __name__ == "__main__":
    try:
        fixture()
    except FixtureFailure as exc:
        # FixtureFailure strings are fixed local categories.
        print("SILENTEXEC_REAL_GGUF_FIXTURE_FAIL " + str(exc), file=sys.stderr)
        sys.exit(1)
    except Exception as exc:
        # Avoid exception values/tracebacks which might contain signed URLs,
        # temporary paths or secrets.
        print("SILENTEXEC_REAL_GGUF_FIXTURE_FAIL " + type(exc).__name__, file=sys.stderr)
        sys.exit(1)
