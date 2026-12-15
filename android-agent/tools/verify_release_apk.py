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
ANDROID_NOTICE_NAMES = (
    "README.txt", "SilentExec-LICENSE.txt", "llama.cpp-LICENSE.txt",
    "PDFBox-Android-LICENSE.txt", "PDFBox-Android-NOTICE.txt",
    "LiteRT-LM-LICENSE.txt", "Shizuku-API-LICENSE.txt", "OpenPhoneUse-LICENSE.txt",
)
CERT_PREFIX = re.compile(
    r"^(?:Signer\b|V[0-9][0-9.]* [^:]*\bSigner\b).*? certificate SHA-256 digest:"
)
SCHEME_CERT_LINE = re.compile(
    r"^(V1|V2|V3\.0) Signer(?: #1)?: certificate SHA-256 digest:\s*"
    r"([0-9a-fA-F]{64}|[0-9a-fA-F]{2}(?::[0-9a-fA-F]{2}){31})$"
)
CERT_LINE = re.compile(
    r"^Signer (?:(#\d+)|\(minSdkVersion=(\d+)(?: \(dev release=true\))?, maxSdkVersion=(\d+)\))"
    r" certificate SHA-256 digest:\s*([0-9a-fA-F]{64}|[0-9a-fA-F]{2}(?::[0-9a-fA-F]{2}){31})$"
)


def tool_output(tool, args):
    result = subprocess.run(
        [tool, *args], capture_output=True, text=True, encoding="utf-8",
        errors="strict", env={**os.environ, "LC_ALL": "C"}, timeout=90, check=False,
    )
    if result.returncode != 0:
        raise ValueError(f"{Path(tool).name} rejected the APK ({result.returncode})")
    return result.stdout.strip()


def verify_signer(output):
    signers = []
    schemes = set()
    signer_counts = []
    for raw in output.splitlines():
        line = raw.strip()
        if line.startswith("Number of signers:"):
            signer_counts.append(line.partition(":")[2].strip())
        if not CERT_PREFIX.match(line):
            continue
        scheme_match = SCHEME_CERT_LINE.fullmatch(line)
        if scheme_match:
            scheme, digest = scheme_match.groups()
            if digest.replace(":", "").lower() != BASELINE_SIGNER:
                raise ValueError("APK signer differs from the pinned public v6.7.0 Android signer")
            if scheme in schemes:
                raise ValueError("Duplicate APK scheme signer certificate records")
            schemes.add(scheme)
            continue
        match = CERT_LINE.fullmatch(line)
        if match is None:
            raise ValueError("Unrecognized APK signer certificate record")
        number, min_sdk, max_sdk, digest = match.groups()
        if digest.replace(":", "").lower() != BASELINE_SIGNER:
            raise ValueError("APK signer differs from the pinned public v6.7.0 Android signer")
        if min_sdk is not None and int(min_sdk) > int(max_sdk):
            raise ValueError("Invalid APK signer SDK range")
        signers.append((number, min_sdk, max_sdk))
    # Android Build Tools 37 groups the same signer by signature scheme.
    # Do not accept rotation, unknown records, mixed formats, or extra signers.
    if schemes:
        if signers or signer_counts != ["1"]:
            raise ValueError("Expected one pinned APK signer across the reported schemes")
        return BASELINE_SIGNER
    if signer_counts and signer_counts != ["1"]:
        raise ValueError("Expected one pinned APK signer")
    # Classic output must contain exactly one numbered signer. SDK-scoped output
    # may repeat the pinned certificate on separate, distinct ranges.
    if not signers or (any(number for number, _, _ in signers) and len(signers) != 1):
        raise ValueError("Expected exactly the pinned public v6.7.0 Android signer")
    if len(signers) != len(set(signers)):
        raise ValueError("Duplicate APK signer certificate records")
    return BASELINE_SIGNER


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


def verify_android_notices(path):
    with zipfile.ZipFile(path) as apk:
        entries = apk.infolist()
        for name in ANDROID_NOTICE_NAMES:
            expected = f"assets/third-party-notices/{name}"
            matches = [entry for entry in entries if entry.filename == expected]
            if len(matches) != 1 or matches[0].file_size <= 0:
                raise ValueError(f"Expected one nonempty packaged Android notice: {name}")
    return len(ANDROID_NOTICE_NAMES)


def verify(path, apksigner, apkanalyzer, *, expected_version_name=None, expected_version_code=None):
    candidate = Path(path).resolve(strict=True)
    if not candidate.is_file():
        raise ValueError("Expected a regular APK file")
    name = str(candidate)
    signer = verify_signer(tool_output(apksigner, ["verify", "--verbose", "--print-certs", name]))
    manifest_fields = ("application-id", "version-code", "debuggable")
    code = verify_manifest(*(tool_output(apkanalyzer, ["manifest", field, name]) for field in manifest_fields))
    if expected_version_code is not None and code != expected_version_code:
        raise ValueError(f"Expected APK version code {expected_version_code}, found {code}")
    version_name = None
    if expected_version_name is not None:
        version_name = tool_output(apkanalyzer, ["manifest", "version-name", name])
        if version_name != expected_version_name:
            raise ValueError("APK version name does not match the intended release")
    native_count = verify_abi(candidate)
    notice_count = verify_android_notices(candidate)
    digest = hashlib.sha256()
    with candidate.open("rb") as apk:
        for chunk in iter(lambda: apk.read(1024 * 1024), b""):
            digest.update(chunk)
    return {
        "application_id": PACKAGE,
        "version_code": code,
        **({"version_name": version_name} if version_name is not None else {}),
        "signer_sha256": signer,
        "apk_sha256": digest.hexdigest(),
        "abi": "arm64-v8a",
        "native_library_count": native_count,
        "packaged_notice_count": notice_count,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", help="Existing signed APK; this command never signs or uploads")
    parser.add_argument("--apksigner", default="apksigner", help="Trusted Android SDK apksigner executable")
    parser.add_argument("--apkanalyzer", default="apkanalyzer", help="Trusted Android SDK apkanalyzer executable")
    parser.add_argument("--expected-version-name", help="Require the exact intended version name")
    parser.add_argument("--expected-version-code", type=int, help="Require the exact intended version code")
    args = parser.parse_args()
    try:
        result = verify(
            args.apk, args.apksigner, args.apkanalyzer,
            expected_version_name=args.expected_version_name,
            expected_version_code=args.expected_version_code,
        )
    except (OSError, ValueError, subprocess.SubprocessError, zipfile.BadZipFile) as exc:
        print(f"Android APK preflight failed: {exc}", file=sys.stderr)
        return 1
    print(json.dumps(result, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
