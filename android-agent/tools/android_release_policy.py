"""Pure Android release policy and uploaded-asset verification. Does not publish."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re

APK = "silent-exec-android-arm64.apk"
FILES = {APK, "SHA256SUMS.txt", "android-verification.json", "release.json"}
MIN_NEW_CODE = 35  # Conservative floor; additionally inspect the distributed APKs.
# Actual archive evidence: GitHub Actions 51954989764 (all 33 historical APKs).
# These exact public debug asset IDs have a different Android package namespace.
LEGACY_DEBUG_APKS = {
    780004616: ("v0.1.0-android", 1, 6155623, "sha256:4634cc38f2a5c1c8b66a30210dc7016a3e0cd9a5353c00164e7d258164936dec"),
    780461171: ("v0.2.0-android", 2, 11994542, "sha256:899f41fe074302557c3ad433742037cb464bcba33021a84dd755b88cf4e5bd52"),
    782619553: ("v0.3.0-android", 3, 12095229, "sha256:00d0165152dd0cc05d8754561a14d67b3125423c9f7d78729ea7f6bb33f40038"),
    786162914: ("v0.4.0-android", 4, 12147681, "sha256:f05181fe3b79515a3146f915d574374fa2f81e0ccbf6a7a525b3bdcb6ea37c24"),
}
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


def assert_latest_reservation(text):
    """Require the known legacy publisher's single release action to opt out of latest."""
    blocks = re.split(r"(?m)^      - name: ", text)
    release = [block for block in blocks if re.search(r"(?m)^        uses: softprops/action-gh-release@", block)]
    if len(release) != 1 or not re.search(r"(?m)^          make_latest: (?:false|[\"']false[\"'])\s*$", release[0]):
        raise ValueError("Legacy publisher must explicitly opt out of repository latest")


def historical_assets(releases, repo):
    """Return a bounded, exact public APK census, never deriving a code from the source tag."""
    if not isinstance(releases, list):
        raise ValueError("Invalid release census")
    records = []
    seen = set()
    total = 0
    for release in releases:
        if release.get("draft") is not False:
            continue
        tag = release.get("tag_name", "")
        for asset in release.get("assets", []):
            name = asset.get("name", "")
            if not isinstance(name, str) or not name.lower().endswith(".apk"):
                continue
            # Historical codes come from APK manifests, not tag names. Accept
            # legacy/custom tags only when they are one unambiguous URL segment.
            # Never decode percent escapes or allow path/query/fragment separators.
            if (not isinstance(tag, str)
                    or not re.fullmatch(r"[A-Za-z0-9_-][A-Za-z0-9._-]{0,127}", tag)
                    or ".." in tag or tag.endswith(".")
                    or not re.fullmatch(r"[A-Za-z0-9._-]+\.apk", name, re.I)):
                raise ValueError("Unrecognized public APK asset identity")
            asset_id, size, digest = asset.get("id"), asset.get("size"), asset.get("digest")
            url = f"https://github.com/{repo}/releases/download/{tag}/{name}"
            if (type(asset_id) is not int or asset_id <= 0 or asset_id in seen
                    or type(size) is not int or not 0 < size <= 512 * 1024 * 1024
                    or asset.get("state") != "uploaded"
                    or asset.get("browser_download_url") != url
                    or not isinstance(asset.get("updated_at"), str)
                    or (digest is not None and not re.fullmatch(r"sha256:[0-9a-f]{64}", digest))):
                raise ValueError("Invalid public APK asset descriptor")
            if asset_id in LEGACY_DEBUG_APKS:
                expected_tag, _, expected_size, expected_digest = LEGACY_DEBUG_APKS[asset_id]
                if (tag, size, digest, name) != (expected_tag, expected_size, expected_digest, APK):
                    raise ValueError("Pinned historical debug APK descriptor mismatch")
            seen.add(asset_id)
            total += size
            records.append({"id": asset_id, "size": size, "digest": digest,
                            "updated_at": asset["updated_at"], "url": url})
    # Allow the current 33-APK history and bounded growth without relaxing byte budgets.
    if not records or len(records) > 64 or total > 2 * 1024 * 1024 * 1024:
        raise ValueError("Historical APK census empty or exceeds bounded budget")
    return sorted(records, key=lambda row: row["id"])


def assert_historical_code(package, published_code, new_code, asset_id, digest):
    if (type(asset_id) is not int or asset_id <= 0
            or type(new_code) is not int or not MIN_NEW_CODE <= new_code <= 2147483647
            or not isinstance(published_code, str) or not re.fullmatch(r"[1-9][0-9]{0,9}", published_code)
            or not 0 < int(published_code) <= 2147483647):
        raise ValueError("Invalid historical APK identity or versionCode")
    if asset_id in LEGACY_DEBUG_APKS:
        _, expected_code, _, expected_digest = LEGACY_DEBUG_APKS[asset_id]
        if package != "com.silentexec.android.debug" or int(published_code) != expected_code or digest != expected_digest:
            raise ValueError("Pinned historical debug APK manifest or digest mismatch")
        return "legacy-debug"
    if package != "com.silentexec.android":
        raise ValueError("Unknown historical APK package; owner review required")
    if int(published_code) >= new_code:
        raise ValueError("VersionCode must exceed every distributed production Android APK version")
    return "production"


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
    legacy = sub.add_parser("latest-reservation")
    legacy.add_argument("publisher", type=Path)
    census = sub.add_parser("historical-assets")
    census.add_argument("releases", type=Path)
    compare = sub.add_parser("historical-code")
    compare.add_argument("package")
    compare.add_argument("code")
    compare.add_argument("asset_id", type=int)
    compare.add_argument("digest")
    verify = sub.add_parser("verify-assets")
    verify.add_argument("directory", type=Path)
    verify.add_argument("assets", type=Path)
    args = parser.parse_args()
    if args.operation == "latest-reservation":
        assert_latest_reservation(args.publisher.read_text())
    elif args.operation == "historical-assets":
        print(json.dumps(historical_assets(json.loads(args.releases.read_text()), os.environ["GITHUB_REPOSITORY"]), sort_keys=True))
    elif args.operation == "historical-code":
        namespace = assert_historical_code(args.package, args.code, int(os.environ["EXPECTED_VERSION_CODE"]), args.asset_id, args.digest)
        print(f"Verified historical APK id={args.asset_id} namespace={namespace} versionCode={args.code}")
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
