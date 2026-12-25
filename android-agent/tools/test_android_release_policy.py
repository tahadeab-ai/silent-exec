import hashlib
import json
from pathlib import Path
import tempfile
import unittest

from android_release_policy import APK, FILES, gradle_version, validate_dispatch, verify_uploaded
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
