import hashlib
import json
from pathlib import Path
import tempfile
import unittest

from android_release_policy import APK, FILES, LEGACY_DEBUG_APKS, gradle_version, validate_dispatch, verify_uploaded, historical_assets, assert_historical_code, assert_latest_reservation
from generate_ota_manifest import generate
from verify_release_apk import BASELINE_SIGNER, PACKAGE

COMMIT = "a" * 40
STABLE = "v6.8.1-android"


class AndroidReleasePolicyTest(unittest.TestCase):
    def stable(self, **changes):
        args = dict(channel="stable", ref_type="tag", tag=STABLE, commit=COMMIT,
                    reviewed_commit=COMMIT, stable_confirmation=STABLE, acceptance="true",
                    version_name="6.8.1", version_code=35)
        args.update(changes)
        return validate_dispatch(**args)

    def test_explicit_stable_and_exact_rc_channels(self):
        self.assertEqual(("6.8.1", 35), self.stable())
        self.assertEqual(("6.8.1", 35), self.stable(
            channel="prerelease", tag=STABLE+"-rc1", reviewed_commit="",
            stable_confirmation="", acceptance="false"))
        for changes in ({'tag': STABLE+"-rc1"}, {'channel': "prerelease"},
                        {'reviewed_commit': "b"*40}, {'stable_confirmation': ""},
                        {'acceptance': "false"}, {'ref_type': "branch"},
                        {'version_name': "6.8.0"}, {'version_code': 34},
                        {'version_code': True}, {'commit': "short"}):
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                self.stable(**changes)

    def test_source_version_must_be_unique(self):
        text = 'versionCode = 35\nversionName = "6.8.1"\n'
        self.assertEqual(("6.8.1", 35), gradle_version(text))
        with self.assertRaises(ValueError):
            gradle_version(text+'versionCode = 36\n')

    def test_legacy_latest_reservation(self):
        publisher = "      - name: Publish\\n        uses: softprops/action-gh-release@v2\\n        with:\\n          make_latest: false\\n"
        assert_latest_reservation(publisher.replace("\\n", "\n"))
        with self.assertRaises(ValueError):
            assert_latest_reservation(publisher.replace("make_latest: false", "make_latest: true").replace("\\n", "\n"))

    def test_historical_asset_and_actual_manifest_code(self):
        repo = "tahadeab-ai/silent-exec"
        asset = {"id": 42, "name": "SilentExec-v5.0.0-android.apk", "size": 1024,
                 "state": "uploaded", "digest": None, "updated_at": "2026-12-25T00:00:00Z",
                 "browser_download_url": f"https://github.com/{repo}/releases/download/v5.0.0/SilentExec-v5.0.0-android.apk"}
        release = {"draft": False, "tag_name": "v5.0.0", "assets": [asset]}
        self.assertEqual(42, historical_assets([release], repo)[0]["id"])
        for changes in ({"size": 0}, {"digest": "wrong"}, {"browser_download_url": "https://example.com/a.apk"}, {"state": "starter"}):
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                historical_assets([{**release, "assets": [{**asset, **changes}]}], repo)
        with self.assertRaises(ValueError):
            historical_assets([release, release], repo)
        self.assertEqual("production", assert_historical_code("com.silentexec.android", "34", 35, 42, ""))
        for package, code in (("com.other", "34"), ("com.silentexec.android", "35"), ("com.silentexec.android", "36"), ("com.silentexec.android", "invalid")):
            with self.subTest(package=package, code=code), self.assertRaises(ValueError):
                assert_historical_code(package, code, 35, 42, "")

    def test_pinned_legacy_debug_assets_are_separate_from_production(self):
        repo = "tahadeab-ai/silent-exec"
        expected_ids = {780004616, 780461171, 782619553, 786162914}
        self.assertEqual(expected_ids, set(LEGACY_DEBUG_APKS))
        for asset_id, (tag, code, size, digest) in LEGACY_DEBUG_APKS.items():
            asset = {"id": asset_id, "name": APK, "size": size, "digest": digest,
                     "state": "uploaded", "updated_at": "2026-12-26T00:00:00Z",
                     "browser_download_url": f"https://github.com/{repo}/releases/download/{tag}/{APK}"}
            release = {"draft": False, "tag_name": tag, "assets": [asset]}
            self.assertEqual(asset_id, historical_assets([release], repo)[0]["id"])
            self.assertEqual("legacy-debug", assert_historical_code("com.silentexec.android.debug", str(code), 35, asset_id, digest))
            for package, actual_code, actual_digest in (
                    ("com.silentexec.android", str(code), digest),
                    ("com.silentexec.android.debug", str(code + 1), digest),
                    ("com.silentexec.android.debug", str(code), ""),
                    ("com.silentexec.android.debug", str(code), "sha256:" + "0" * 64)):
                with self.subTest(asset_id=asset_id, package=package, code=actual_code), self.assertRaises(ValueError):
                    assert_historical_code(package, actual_code, 35, asset_id, actual_digest)
            for changes in ({"size": size + 1}, {"digest": None}, {"digest": "sha256:" + "0" * 64}):
                with self.subTest(asset_id=asset_id, changes=changes), self.assertRaises(ValueError):
                    historical_assets([{**release, "assets": [{**asset, **changes}]}], repo)
        for package in ("com.silentexec.android.debug", "com.foreign"):
            with self.subTest(package=package), self.assertRaises(ValueError):
                assert_historical_code(package, "1", 35, 999999, "")
        self.assertEqual("production", assert_historical_code("com.silentexec.android", "34", 35, 885656320, ""))
        for code in ("35", "36"):
            with self.subTest(code=code), self.assertRaises(ValueError):
                assert_historical_code("com.silentexec.android", code, 35, 885656320, "")

    def test_historical_custom_tags_without_relaxing_asset_identity(self):
        repo = "tahadeab-ai/silent-exec"

        def release(tag, name="SilentExec-preview_2027-android.apk", **changes):
            return {"draft": False, "tag_name": tag, "assets": [{
                "id": 47, "name": name, "size": 4096, "state": "uploaded",
                "digest": "sha256:" + "b" * 64,
                "updated_at": "2026-12-26T00:00:00Z",
                "browser_download_url": f"https://github.com/{repo}/releases/download/{tag}/{name}",
                **changes,
            }]}

        for tag in ("preview_2027", "legacy-android.QA", "v6.7.0-android-rc2"):
            with self.subTest(tag=tag):
                records = historical_assets([release(tag)], repo)
                self.assertEqual(47, records[0]["id"])
                self.assertEqual(release(tag)["assets"][0]["browser_download_url"], records[0]["url"])
        for tag in ("", ".", "..", ".hidden", "x..y", "legacy.", "../preview",
                    "preview/2027", "preview%2F2027", "x?y", "x#y", r"x\\y",
                    "with space", "عربي", "a" * 129):
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                historical_assets([release(tag)], repo)
        for name in ("../app.apk", "a/b.apk", "a%2fapp.apk", "x?y.apk"):
            with self.subTest(name=name), self.assertRaises(ValueError):
                historical_assets([release("preview_2027", name)], repo)
        for changes in ({"browser_download_url": "https://example.com/app.apk"},
                        {"browser_download_url": f"https://github.com/{repo}/releases/download/other/SilentExec-preview_2027-android.apk"},
                        {"browser_download_url": f"https://github.com/{repo}/releases/download/preview_2027/SilentExec-preview_2027-android.apk?extra=1"},
                        {"digest": "not-sha256"}, {"id": 0}, {"size": 0}):
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                historical_assets([release("preview_2027", **changes)], repo)

    def test_historical_count_and_byte_budget_boundaries(self):
        repo = "tahadeab-ai/silent-exec"

        def releases(sizes):
            tag = "v6.7.0-android"
            assets = []
            for i, size in enumerate(sizes, 1):
                name = f"fixture-{i}.apk"
                assets.append({"id": i, "name": name, "size": size,
                               "state": "uploaded", "digest": None,
                               "updated_at": "2026-12-26T00:00:00Z",
                               "browser_download_url": f"https://github.com/{repo}/releases/download/{tag}/{name}"})
            return [{"draft": False, "tag_name": tag, "assets": assets}]

        # Synthetic descriptors matching the measured count and aggregate byte size,
        # without depending on live release metadata or downloading the APKs.
        current = [34_000_000] * 32 + [1_148_323_007 - 34_000_000 * 32]
        records = historical_assets(releases(current), repo)
        self.assertEqual(33, len(records))
        self.assertEqual(1_148_323_007, sum(record["size"] for record in records))
        self.assertEqual(64, len(historical_assets(releases([1024] * 64), repo)))
        mib = 1024 * 1024
        self.assertEqual(4, len(historical_assets(releases([512 * mib] * 4), repo)))
        for sizes in ([1024] * 65, [512 * mib + 1], [512 * mib] * 4 + [1]):
            with self.subTest(sizes=sizes), self.assertRaises(ValueError):
                historical_assets(releases(sizes), repo)

    def test_exact_uploaded_assets_and_manifest_gate(self):
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            apk = directory / APK
            apk.write_bytes(b"synthetic signed-report fixture, not a real APK")
            digest = hashlib.sha256(apk.read_bytes()).hexdigest()
            (directory / "SHA256SUMS.txt").write_text(f"{digest}  {APK}\n")
            report = {"application_id": PACKAGE, "version_code": 35, "version_name": "6.8.1",
                      "signer_sha256": BASELINE_SIGNER, "apk_sha256": digest, "abi": "arm64-v8a"}
            (directory / "android-verification.json").write_text(json.dumps(report))
            generate(directory, STABLE)
            def assets():
                return [{"name": name, "state": "uploaded", "size": (directory/name).stat().st_size,
                         "digest": "sha256:" + hashlib.sha256((directory/name).read_bytes()).hexdigest()}
                        for name in sorted(FILES)]
            def verify(values):
                verify_uploaded(directory, values, tag=STABLE, version_name="6.8.1", version_code=35)
            verify(assets())
            for key, value in (("state", "starter"), ("digest", None), ("digest", "sha256:"+"b"*64), ("size", 0)):
                bad = assets()
                bad[0][key] = value
                with self.subTest(key=key, value=value), self.assertRaises(ValueError):
                    verify(bad)
            with self.assertRaises(ValueError):
                verify(assets()[:-1])
            duplicate = assets()
            duplicate[0]["name"] = duplicate[1]["name"]
            with self.assertRaises(ValueError):
                verify(duplicate)
            manifest_path = directory / "release.json"
            manifest = json.loads(manifest_path.read_text())
            manifest["tag"] = STABLE+"-rc1"
            manifest_path.write_text(json.dumps(manifest))
            # Even if wrong manifest bytes match the server digest, semantic gate refuses.
            with self.assertRaises(ValueError):
                verify(assets())


if __name__ == "__main__":
    unittest.main()
