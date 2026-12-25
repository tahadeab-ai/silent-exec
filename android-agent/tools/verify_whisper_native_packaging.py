#!/usr/bin/env python3
"""Verify the actual APK's separate experimental Whisper JNI packaging."""
import hashlib
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import zipfile

NAME = "libsilentexec_whisper_small_native.so"
EXPORTS = {
    "Java_com_silentexec_android_voice_WhisperSmallNative_nativeIsIdle",
    "Java_com_silentexec_android_voice_WhisperSmallNative_nativeVAD",
    "Java_com_silentexec_android_voice_WhisperSmallNative_nativeDecode",
}
NOTICES = {
    "Whisper.cpp-LICENSE.txt": "acb96ce78e0486e9dc7602cdcdd2f491c34f335a",
    "OpenAI-Whisper-LICENSE.txt": "d25552598bb9c5400612159ed4bab92ce12a5ce5",
    "Silero-VAD-LICENSE.txt": "0bf5e90cac691b999d4a35044f97167d7bbbf0b9",
}


def need(ok, label):
    if not ok:
        raise SystemExit(label)


def run(tool, *args):
    return subprocess.run([str(tool), *map(str, args)], check=True,
                          text=True, capture_output=True).stdout


def verify(apk_path: Path, abi: str, llvm: Path):
    machines = {"arm64-v8a": "AArch64", "x86_64": "Advanced Micro Devices X86-64"}
    need(abi in machines, "Unsupported expected ABI")
    target = f"lib/{abi}/{NAME}"
    llama = f"lib/{abi}/libllama_jni.so"
    with zipfile.ZipFile(apk_path) as apk:
        names = apk.namelist()
        need(len(names) == len(set(names)), "Duplicate APK entries")
        libraries = [name for name in names if name.startswith("lib/") and name.endswith(".so")]
        need(target in libraries and llama in libraries, "Missing required native libraries")
        need(all(name.startswith(f"lib/{abi}/") for name in libraries), "Unexpected packaged ABI")
        for name in names:
            lower = name.lower()
            basename = lower.rsplit("/", 1)[-1]
            need(
                basename not in {"ggml-small-q5_1.bin", "ggml-silero-v5.1.2.bin"}
                and not (basename.endswith(".bin") and
                         (basename.startswith("ggml-") or basename.startswith("whisper-")))
                and "/offline-voice/" not in lower
                and "/whisper-jni-fixture/" not in lower,
                "Unexpected bundled speech model or fixture",
            )
        for name, git_sha in NOTICES.items():
            path = "assets/third-party-notices/" + name
            need(path in names, "Missing exact upstream voice notice")
            raw = apk.read(path)
            observed = hashlib.sha1(f"blob {len(raw)}\0".encode() + raw).hexdigest()
            need(observed == git_sha, "Packaged upstream notice changed")
        with tempfile.TemporaryDirectory() as folder:
            local = Path(folder) / NAME
            local_llama = Path(folder) / "libllama_jni.so"
            data = apk.read(target)
            local.write_bytes(data)
            local_llama.write_bytes(apk.read(llama))
            header = run(llvm / "llvm-readelf", "-h", local)
            need(machines[abi] in header, "Wrong Whisper ELF ABI")
            dynamic = run(llvm / "llvm-readelf", "-d", local)
            deps = re.findall(r"NEEDED.*?\[(.*?)\]", dynamic)
            need(bool(deps), "Missing ELF dynamic dependency record")
            need(not any(re.search(r"ggml|whisper|llama|libc\+\+_shared", dep, re.I)
                         for dep in deps), "Whisper depends on an external ggml/llama/C++ runtime")
            llama_dynamic = run(llvm / "llvm-readelf", "-d", local_llama)
            llama_deps = re.findall(r"NEEDED.*?\[(.*?)\]", llama_dynamic)
            need(not any("whisper" in dep.lower() for dep in llama_deps),
                 "llama unexpectedly depends on Whisper")
            nm = run(llvm / "llvm-nm", "--dynamic", "--defined-only", local)
            symbols = [line.split()[-1] for line in nm.splitlines() if line.strip()]
            need(len(symbols) == len(EXPORTS) and set(symbols) == EXPORTS,
                 "Whisper exported unexpected symbols")
            print("WHISPER_NATIVE_PACKAGING", abi,
                  f"bytes={len(data)}", f"sha256={hashlib.sha256(data).hexdigest()}",
                  "private_ggml_exact_jni_exports_no_model_assets_exact_notices")


if __name__ == "__main__":
    if len(sys.argv) != 4:
        raise SystemExit("usage: verify_whisper_native_packaging.py APK ABI NDK_LLVM_BIN")
    verify(Path(sys.argv[1]), sys.argv[2], Path(sys.argv[3]))
