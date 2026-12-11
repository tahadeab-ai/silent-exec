"""Read-only upgrade checks for an already signed SilentExec Android APK."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import zipfile

PACKAGE = "com.silentexec.android"
BASELINE_CODE = 32
BASELINE_SIGNER = "440ee7e95d6a0d83ab05346261adf69c057c27561f60fed5b919edae8b38cd49"
LLAMA_LIBRARY = "lib/arm64-v8a/libllama_jni.so"
CERT_LINE = re.compile(r"^\s*Signer #\d+ certificate SHA-256 digest:\s*([0-9a-fA-F:]+)\s*$", re.MULTILINE)


def tool_output(tool, args):
    result = subprocess.run(
        [tool, *args], capture_output=True, text=True, encoding="utf-8",
        errors="strict", env={**os.environ, "LC_ALL": "C"}, timeout=90, check=False,
    )
    if result.returncode != 0:
        raise ValueError(f"{Path(tool).name} rejected the APK ({result.returncode})")
    return result.stdout.strip()


def verify_signer(output):
    certs = [s.replace(":", "").lower() for s in CERT_LINE.findall(output)]
    if certs != [BASELINE_SIGNER]:
        raise ValueError("Expected exactly the pinned public v6.7.0 Android signer")
    return certs[0]


def verify_manifest(package, version_code, debuggable):
    if package != PACKAGE:
        raise ValueError(f"Expected Android application ID {PACKAGE}")
    if not re.fullmatch(r"[0-9]{1,10}", version_code) or int(version_code) <= BASELINE_CODE:
        raise ValueError(f"Expected version code greater than {BASELINE_CODE}")
    if debuggable != "false":
        raise ValueError("Expected a non-debuggable Android release APK")
    return int(version_code)


def verify_abi(path):
    with zipfile.ZipFile(path) as apk:
        libraries = [entry for entry in apk.namelist() if entry.startswith("lib/") and entry.endswith(".so")]
        if not libraries or len(libraries) != len(set(libraries)):
            raise ValueError("Missing or duplicate native library entries")
        if LLAMA_LIBRARY not in libraries or any(not re.fullmatch(r"lib/arm64-v8a/[^/]+\.so", entry) for entry in libraries):
            raise ValueError("Expected ARM64-only native libraries including libllama_jni.so")
        for entry in libraries:
            with apk.open(entry) as binary:
                header = binary.read(20)
            if len(header) != 20 or header[:6] != b"\x7fELF\x02\x01" or int.from_bytes(header[18:20], "little") != 183:
                raise ValueError("An ARM64 library does not have an AArch64 ELF header")
    return len(libraries)


def verify(path, apksigner, apkanalyzer):
    candidate = Path(path).resolve(strict=True)
    if not candidate.is_file():
        raise ValueError("Expected a regular APK file")
    name = str(candidate)
    signer = verify_signer(tool_output(apksigner, ["verify", "--verbose", "--print-certs", name]))
    manifest_fields = ("application-id", "version-code", "debuggable")
    code = verify_manifest(*(tool_output(apkanalyzer, ["manifest", field, name]) for field in manifest_fields))
    native_count = verify_abi(candidate)
    digest = hashlib.sha256()
    with candidate.open("rb") as apk:
        for chunk in iter(lambda: apk.read(1024 * 1024), b""):
            digest.update(chunk)
    return {
        "application_id": PACKAGE,
        "version_code": code,
        "signer_sha256": signer,
        "apk_sha256": digest.hexdigest(),
        "abi": "arm64-v8a",
        "native_library_count": native_count,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", help="Existing signed APK; this command never signs or uploads")
    parser.add_argument("--apksigner", default="apksigner", help="Trusted Android SDK apksigner executable")
    parser.add_argument("--apkanalyzer", default="apkanalyzer", help="Trusted Android SDK apkanalyzer executable")
    args = parser.parse_args()
    try:
        result = verify(args.apk, args.apksigner, args.apkanalyzer)
    except (OSError, ValueError, subprocess.SubprocessError, zipfile.BadZipFile) as exc:
        print(f"Android APK preflight failed: {exc}", file=sys.stderr)
        return 1
    print(json.dumps(result, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
