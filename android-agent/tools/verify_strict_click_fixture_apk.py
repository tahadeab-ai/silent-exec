#!/usr/bin/env python3
"""Verify a disposable strict-click APK; never accept an unknown signer format."""
import re
import subprocess
import sys
from pathlib import Path


def require(ok, message):
    if not ok:
        raise SystemExit(message)


def run(tool, *args):
    try:
        p = subprocess.run([str(tool), *args], check=False,
                           capture_output=True, text=True, timeout=30)
    except (OSError, subprocess.TimeoutExpired) as exc:
        raise SystemExit(f"STRICT_CLICK_VERIFY tool={tool.name} error={type(exc).__name__}")
    require(p.returncode == 0,
            f"STRICT_CLICK_VERIFY tool={tool.name} exit={p.returncode}")
    require(len(p.stdout) <= 16384, "STRICT_CLICK_VERIFY report oversized")
    return p.stdout


def verify_report(output, expected):
    # AOSP release tools recognizes numbered and API-range signer labels.
    # Restrict these fixtures to one signer identity: reject every additional
    # numbered signer, unfamiliar label, absent or malformed digest, mismatch.
    rows = [line.strip() for line in output.splitlines()
            if "certificate SHA-256 digest" in line]
    require(1 <= len(rows) <= 8, "STRICT_CLICK_VERIFY missing or excessive signer rows")
    pattern = re.compile(
        r"Signer (?:#1|\(minSdkVersion=[0-9]+(?: \(dev release=true\))?, "
        r"maxSdkVersion=[0-9]+\)) certificate SHA-256 digest: ([0-9a-fA-F]{64})"
    )
    for line in rows:
        match = pattern.fullmatch(line)
        require(match is not None, "STRICT_CLICK_VERIFY unrecognized signer schema")
        require(match.group(1).lower() == expected,
                "STRICT_CLICK_VERIFY generated certificate mismatch")
    lines = output.splitlines()
    counts = [line.strip() for line in lines if line.strip().startswith("Number of signers")]
    require(counts == ["Number of signers: 1"],
            "STRICT_CLICK_VERIFY signer count is not exactly one")
    require(lines.count("Verifies") == 1, "STRICT_CLICK_VERIFY missing verified success marker")


def main():
    require(len(sys.argv) == 5, "STRICT_CLICK_VERIFY invalid arguments")
    tools, apk = Path(sys.argv[1]), Path(sys.argv[2])
    expected, pkg = sys.argv[3:]
    require(re.fullmatch(r"[a-f0-9]{64}", expected) is not None,
            "STRICT_CLICK_VERIFY malformed independent expected digest")
    require(pkg in {"com.silentexec.fixture.strictclick.alpha",
                    "com.silentexec.fixture.strictclick.beta"},
            "STRICT_CLICK_VERIFY target is not a synthetic fixture")
    require(apk.is_file() and not apk.is_symlink() and 0 < apk.stat().st_size <= 2 * 1024 * 1024,
            "STRICT_CLICK_VERIFY invalid fixture APK")
    print("STRICT_CLICK_VERIFY stage=verified_certificate_report", flush=True)
    report = run(tools / "apksigner", "verify", "--verbose", "--print-certs", str(apk))
    verify_report(report, expected)
    print("STRICT_CLICK_VERIFY stage=manifest_package_permissions", flush=True)
    permissions = run(tools / "aapt2", "dump", "permissions", str(apk))
    require(permissions.strip().splitlines() == [f"package: {pkg}"],
            "STRICT_CLICK_VERIFY package mismatch or manifest declares permissions")
    print("STRICT_CLICK_VERIFY result=PASS", flush=True)


if __name__ == "__main__":
    main()
