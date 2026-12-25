"""Create OTA sidecar from the already verified signed APK; never publish or change release state."""
import hashlib
import json
import re
import sys
from pathlib import Path
from verify_release_apk import BASELINE_SIGNER, PACKAGE

def generate(directory, tag):
    match = re.fullmatch(r"v([0-9]{1,6}\.[0-9]{1,6}\.[0-9]{1,6})-android(?:-rc[1-9][0-9]*)?", tag)
    if not match:
        raise ValueError("Invalid Android release tag")
    filename = "silent-exec-android-arm64.apk"
    apk = directory / filename
    report = json.loads((directory / "android-verification.json").read_text())
    code = report["version_code"]
    if (report["application_id"] != PACKAGE or report["signer_sha256"] != BASELINE_SIGNER
            or report["version_name"] != match[1] or type(code) is not int
            or not 33 < code <= 2147483647 or report["abi"] != "arm64-v8a"):
        raise ValueError("Unexpected verified APK identity")
    size = apk.stat().st_size
    if not 0 < size <= 512 * 1024 * 1024:
        raise ValueError("Unsupported APK size")
    digest = hashlib.sha256()
    with apk.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    sha = digest.hexdigest()
    if sha != report["apk_sha256"]:
        raise ValueError("APK changed after verification")
    manifest = {
        "schemaVersion": 1, "applicationId": PACKAGE, "tag": tag,
        "apkFilename": filename, "versionCode": code, "versionName": match[1],
        "apkUrl": f"https://github.com/tahadeab-ai/silent-exec/releases/download/{tag}/{filename}",
        "sha256": sha, "sizeBytes": size, "signerSha256": BASELINE_SIGNER,
        "changelog": f"SilentExec Android {match[1]}. See the verified release notes.",
    }
    with (directory / "release.json").open("x", encoding="utf-8") as target:
        json.dump(manifest, target, indent=2, ensure_ascii=False)
        target.write("\n")

if __name__ == "__main__":
    generate(Path(sys.argv[1]), sys.argv[2])
