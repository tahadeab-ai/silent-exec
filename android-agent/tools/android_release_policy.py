"""Pure Android release policy and uploaded-asset verification. Does not publish."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re

APK = "silent-exec-android-arm64.apk"
FILES = {APK, "SHA256SUMS.txt", "android-verification.json", "release.json"}
MIN_NEW_CODE = 35  # Highest source versionCode found in existing APK releases/tags: 34.
SHA = re.compile(r"[0-9a-f]{40}")
VERSION = r"[0-9]{1,6}\.[0-9]{1,6}\.[0-9]{1,6}"


def gradle_version(text):
    codes = re.findall(r"^\s*versionCode\s*=\s*([1-9][0-9]{0,9})\s*$", text, re.M)
    names = re.findall(r'^\s*versionName\s*=\s*"(' + VERSION + r')"\s*$', text, re.M)
    if len(codes) != 1 or len(names) != 1 or int(codes[0]) > 2147483647:
        raise ValueError("Expected one valid Android source version")
    return names[0], int(codes[0])


def validate_dispatch(*, channel, ref_type, tag, commit, reviewed_commit,
                      stable_confirmation, acceptance, version_name, version_code):
    if ref_type != "tag" or not SHA.fullmatch(commit):
        raise ValueError("Select an exact existing Android tag")
    if type(version_code) is not int or not MIN_NEW_CODE <= version_code <= 2147483647:
        raise ValueError("New Android versionCode must exceed the prior code 34")
    if not re.fullmatch(VERSION, version_name):
        raise ValueError("Invalid Android version name")
    stable_tag = f"v{version_name}-android"
    if channel == "prerelease":
        if not re.fullmatch(re.escape(stable_tag) + r"-rc[1-9][0-9]*", tag):
            raise ValueError("Prerelease requires a matching Android RC tag")
    elif channel == "stable":
        if (tag != stable_tag or reviewed_commit != commit or stable_confirmation != tag
                or acceptance != "true"):
            raise ValueError("Stable requires matching tag, exact reviewed SHA and explicit acceptance")
    else:
        raise ValueError("Unknown release channel")
    return version_name, version_code


def sha256(path):
    h = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def verify_uploaded(directory, assets, *, tag, version_name, version_code):
    from verify_release_apk import BASELINE_SIGNER, PACKAGE

    if not isinstance(assets, list) or len(assets) != len(FILES):
        raise ValueError("Expected exactly four uploaded assets")
    names = [asset["name"] for asset in assets]
    if set(names) != FILES or len(names) != len(set(names)):
        raise ValueError("Unexpected or duplicate release assets")
    local = {}
    for asset in assets:
        name = asset["name"]
        path = directory / name
        if not path.is_file() or path.is_symlink():
            raise ValueError("Missing local release asset")
        size = path.stat().st_size
        digest = sha256(path)
        if (asset.get("state") != "uploaded" or type(asset.get("size")) is not int
                or asset["size"] != size or asset.get("digest") != "sha256:" + digest):
            raise ValueError(f"Uploaded asset integrity failed: {name}")
        local[name] = (size, digest)
    apk_size, apk_digest = local[APK]
    if not 0 < apk_size <= 512 * 1024 * 1024:
        raise ValueError("Unsupported APK size")
    manifest = json.loads((directory / "release.json").read_text(encoding="utf-8"))
    expected = {
        "schemaVersion": 1, "applicationId": PACKAGE, "tag": tag, "apkFilename": APK,
        "versionCode": version_code, "versionName": version_name,
        "apkUrl": f"https://github.com/tahadeab-ai/silent-exec/releases/download/{tag}/{APK}",
        "sha256": apk_digest, "sizeBytes": apk_size, "signerSha256": BASELINE_SIGNER,
    }
    if (set(manifest) != set(expected) | {"changelog"} or any(type(manifest[k]) is not type(v) or manifest[k] != v for k, v in expected.items())):
        raise ValueError("OTA manifest does not match exact release artifact")
    if not isinstance(manifest["changelog"], str) or len(manifest["changelog"]) > 2000:
        raise ValueError("Invalid OTA changelog")
    report = json.loads((directory / "android-verification.json").read_text(encoding="utf-8"))
    required = {"application_id": PACKAGE, "version_code": version_code, "version_name": version_name,
                "signer_sha256": BASELINE_SIGNER, "apk_sha256": apk_digest, "abi": "arm64-v8a"}
    if any(report.get(k) != v for k, v in required.items()):
        raise ValueError("APK verification record does not match released bytes")
    if (directory / "SHA256SUMS.txt").read_text(encoding="utf-8") != f"{apk_digest}  {APK}\n":
        raise ValueError("APK checksum file does not match released bytes")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="operation", required=True)
    dispatch = sub.add_parser("dispatch")
    dispatch.add_argument("gradle", type=Path)
    dispatch.add_argument("commit")
    version = sub.add_parser("published-code")
    version.add_argument("gradle", type=Path)
    verify = sub.add_parser("verify-assets")
    verify.add_argument("directory", type=Path)
    verify.add_argument("assets", type=Path)
    args = parser.parse_args()
    if args.operation == "published-code":
        print(gradle_version(args.gradle.read_text())[1])
    elif args.operation == "dispatch":
        version_name, code = gradle_version(args.gradle.read_text())
        validate_dispatch(channel=os.environ["RELEASE_CHANNEL"], ref_type=os.environ["GITHUB_REF_TYPE"],
                          tag=os.environ["GITHUB_REF_NAME"], commit=args.commit,
                          reviewed_commit=os.environ.get("REVIEWED_COMMIT", ""),
                          stable_confirmation=os.environ.get("STABLE_TAG_CONFIRMATION", ""),
                          acceptance=os.environ.get("STABLE_ACCEPTANCE_CONFIRMED", "false"),
                          version_name=version_name, version_code=code)
        print(f"EXPECTED_VERSION_NAME={version_name}")
        print(f"EXPECTED_VERSION_CODE={code}")
        print(f"RELEASE_COMMIT={args.commit}")
    else:
        verify_uploaded(args.directory, json.loads(args.assets.read_text()),
                        tag=os.environ["GITHUB_REF_NAME"],
                        version_name=os.environ["EXPECTED_VERSION_NAME"],
                        version_code=int(os.environ["EXPECTED_VERSION_CODE"]))
        print("Verified uploaded asset digests and exact OTA metadata")


if __name__ == "__main__":
    main()
