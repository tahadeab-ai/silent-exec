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


def verify_report(output, expected, diagnostic=True):
    # AOSP studio-2026.3.2-alpha01 introduced scheme-labelled single signers,
    # including V3.0 signer SDK range and V2 Signer:. Retain the exact older
    # report forms. Do not accept numbered multi-signers, PQC, or source stamps.
    rows = [line.strip() for line in output.splitlines()
            if "certificate SHA-256 digest" in line]
    require(1 <= len(rows) <= 8, "STRICT_CLICK_VERIFY missing or excessive signer rows")
    pattern = re.compile(
        r"(?:Signer (?:#1|\(minSdkVersion=[0-9]+(?: \(dev release=true\))?, "
        r"maxSdkVersion=[0-9]+\))|V2 Signer:|V3\.0 Signer:|"
        r"V3\.0 Signer: \(minSdkVersion=[0-9]+, maxSdkVersion=[0-9]+\))"
        r" certificate SHA-256 digest: ([0-9a-fA-F]{64})"
    )
    for line in rows:
        # Build-tools 37.0.0 actually emitted this plain single-signer label
        # for the reviewed synthetic APK. Never mix the plain form with
        # another reported signer row.
        if line.startswith("V3.0 Signer: certificate SHA-256 digest:"):
            require(len(rows) == 1, "STRICT_CLICK_VERIFY mixed plain single-signer rows")
        if diagnostic:
            # Report only the bounded, printable label before the digest.
            # Neither certificate digest nor DN nor private-key material.
            label = line.partition("certificate SHA-256 digest")[0].strip()[:128]
            label = "".join(c if 32 <= ord(c) <= 126 else "?" for c in label)
            print(f"STRICT_CLICK_VERIFY signer_label={label!r} digest=<redacted>", flush=True)
        match = pattern.fullmatch(line)
        require(match is not None, "STRICT_CLICK_VERIFY unrecognized signer schema")
        require(match.group(1).lower() == expected,
                "STRICT_CLICK_VERIFY generated certificate mismatch")
    lines = output.splitlines()
    counts = [line.strip() for line in lines if line.strip().startswith("Number of signers")]
    require(counts == ["Number of signers: 1"],
            "STRICT_CLICK_VERIFY signer count is not exactly one")
    require(lines.count("Verifies") == 1, "STRICT_CLICK_VERIFY missing verified success marker")


def self_test():
    # Synthetic reports test the parser deterministically, not APK validity.
    # Actual apksigner verification and DER comparison remain mandatory.
    expected = "a" * 64
    marker = "Verifies\nNumber of signers: 1\n"
    def row(label, digest=expected):
        return f"{label} certificate SHA-256 digest: {digest}\n"

    accepted = [
        marker + row("Signer #1"),
        marker + row("Signer (minSdkVersion=24, maxSdkVersion=32)"),
        marker + row("V2 Signer:"),
        marker + row("V3.0 Signer:"),
        marker + row("V3.0 Signer: (minSdkVersion=28, maxSdkVersion=2147483647)"),
    ]
    denied = [
        marker,
        marker + row("Signer #2"),
        marker + row("V2 Signer #1:"),
        marker + row("V3.1 Signer: (minSdkVersion=33, maxSdkVersion=2147483647)"),
        marker + row("Source Stamp Signer:"),
        marker + row("V3.0 Signer: (minSdkVersion=28, maxSdkVersion=2147483647)", "b" * 64),
        marker + row("V2 Signer:", "a" * 63),
        marker + row("V3.0 Signer:", "b" * 64),
        marker + row("V3.0 Signer:") + row("Signer #1"),
        marker + row("V3.0 Signer #1:"),
        marker + row("V2 Signer:") + row("Signer #2"),
        marker + row("V2 Signer:") + row("V2 Signer:", "b" * 64),
        marker + row("V2 Signer:") + "Number of signers: 2\n",
        "Number of signers: 1\n" + row("V2 Signer:"),
        "Verifies\nNumber of signers: 2\n" + row("V2 Signer:"),
        "Verifies\nNumber of signers: 1 extra\n" + row("V2 Signer:"),
    ]
    for report in accepted:
        verify_report(report, expected, diagnostic=False)
    for report in denied:
        try:
            verify_report(report, expected, diagnostic=False)
        except SystemExit:
            continue
        raise SystemExit("STRICT_CLICK_VERIFY self-test accepted forbidden report")
    print(f"STRICT_CLICK_VERIFY parser_self_test accepted={len(accepted)} denied={len(denied)} PASS")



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
    if sys.argv[1:] == ["--self-test"]:
        self_test()
    else:
        main()
