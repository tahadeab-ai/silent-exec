import hashlib
from pathlib import Path
import tempfile
import unittest
import warnings
from unittest.mock import patch
import zipfile

import verify_release_apk as preflight


def cert_line(digest=preflight.BASELINE_SIGNER):
    return f"Signer #1 certificate SHA-256 digest: {digest}"


def elf(machine=183):
    return b"\x7fELF\x02\x01" + b"\0" * 12 + machine.to_bytes(2, "little")


def add_notices(apk):
    for name in preflight.ANDROID_NOTICE_NAMES:
        apk.writestr(f"assets/third-party-notices/{name}", "Synthetic notice")


class ReleasePreflightTest(unittest.TestCase):
    def test_signer_must_be_the_only_pinned_signer(self):
        self.assertEqual(preflight.BASELINE_SIGNER, preflight.verify_signer(cert_line()))
        for output in ("", cert_line("ab" * 32), cert_line() + "\n" + cert_line("ab" * 32)):
            with self.subTest(output=output), self.assertRaises(ValueError):
                preflight.verify_signer(output)

    def test_build_tools_37_reports_scheme_before_signer(self):
        line = f"V2 Signer: certificate SHA-256 digest: {preflight.BASELINE_SIGNER}"
        count = "Number of signers: 1\n"
        self.assertEqual(preflight.BASELINE_SIGNER, preflight.verify_signer(count + line))
        self.assertEqual(
            preflight.BASELINE_SIGNER,
            preflight.verify_signer(count + line + "\n" + line.replace("V2", "V1")),
        )
        for output in (
            line,
            count.replace("1", "2") + line,
            count + line + "\n" + line,
            count + line + "\n" + line.replace("V2", "V3.1"),
            count + line + "\n" + line.replace("Signer:", "Signer #2:"),
            count + line + "\n" + line.replace("V2", "V1").replace(preflight.BASELINE_SIGNER, "ab" * 32),
            count + line + "\n" + cert_line(),
            count + "Source Stamp " + cert_line(),
        ):
            with self.subTest(output=output), self.assertRaises(ValueError):
                preflight.verify_signer(output)

    def test_sdk_scoped_signers_must_all_match_the_pin(self):
        first = f"Signer (minSdkVersion=26, maxSdkVersion=32) certificate SHA-256 digest: {preflight.BASELINE_SIGNER}"
        second = f"Signer (minSdkVersion=33 (dev release=true), maxSdkVersion=2147483647) certificate SHA-256 digest: {preflight.BASELINE_SIGNER.upper()}"
        self.assertEqual(preflight.BASELINE_SIGNER, preflight.verify_signer(first + "\n" + second))
        for bad in (
            second.replace(preflight.BASELINE_SIGNER.upper(), "ab" * 32),
            second.replace("minSdkVersion=33", "minSdkVersion=2147483648"),
            first,
            cert_line(),
            "Signer unknown certificate SHA-256 digest: " + preflight.BASELINE_SIGNER,
            second[:-1],
        ):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                preflight.verify_signer(first + "\n" + bad)

    def test_manifest_rejects_wrong_package_old_version_and_debug(self):
        self.assertEqual(33, preflight.verify_manifest(preflight.PACKAGE, "33", "false"))
        for fields in (
            (preflight.PACKAGE + ".debug", "33", "false"),
            (preflight.PACKAGE, "32", "false"),
            (preflight.PACKAGE, "no version", "false"),
            (preflight.PACKAGE, "33", "true"),
        ):
            with self.subTest(fields=fields), self.assertRaises(ValueError):
                preflight.verify_manifest(*fields)

    def test_abi_requires_arm64_jni_and_real_elf_machine_type(self):
        cases = (
            ([("lib/x86_64/libllama_jni.so", elf(62))], False),
            ([(preflight.LLAMA_LIBRARY, elf(62))], False),
            ([(preflight.LLAMA_LIBRARY, elf()), ("lib/x86_64/other.so", elf(62))], False),
            ([(preflight.LLAMA_LIBRARY, elf())], True),
        )
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "synthetic.apk"
            for entries, expected in cases:
                with self.subTest(entries=entries):
                    with zipfile.ZipFile(path, "w") as apk:
                        for name, body in entries:
                            apk.writestr(name, body)
                    if expected:
                        self.assertEqual(1, preflight.verify_abi(path))
                    else:
                        with self.assertRaises(ValueError):
                            preflight.verify_abi(path)

    def test_notice_bundle_rejects_missing_empty_or_duplicate_entries(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "synthetic.apk"
            for case in ("present", "missing", "empty", "duplicate"):
                with self.subTest(case=case):
                    with zipfile.ZipFile(path, "w") as apk:
                        for index, name in enumerate(preflight.ANDROID_NOTICE_NAMES):
                            if case == "missing" and index == 0:
                                continue
                            body = "" if case == "empty" and index == 0 else "Fixture"
                            apk.writestr(f"assets/third-party-notices/{name}", body)
                        if case == "duplicate":
                            with warnings.catch_warnings():
                                warnings.simplefilter("ignore", UserWarning)
                                apk.writestr("assets/third-party-notices/README.txt", "Second fixture")
                    if case == "present":
                        self.assertEqual(8, preflight.verify_android_notices(path))
                    else:
                        with self.assertRaisesRegex(ValueError, "nonempty packaged Android notice"):
                            preflight.verify_android_notices(path)

    def test_preflight_checks_exact_release_identity_when_requested(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "synthetic.apk"
            with zipfile.ZipFile(path, "w") as apk:
                apk.writestr(preflight.LLAMA_LIBRARY, elf())
                add_notices(apk)
            fields = [cert_line(), preflight.PACKAGE, "34", "false"]
            options = {"expected_version_name": "6.8.0", "expected_version_code": 34}
            with patch.object(preflight, "tool_output", side_effect=[*fields, "6.8.0"]) as sdk:
                self.assertEqual("6.8.0", preflight.verify(path, "apksigner", "apkanalyzer", **options)["version_name"])
                self.assertEqual("version-name", sdk.call_args.args[1][1])
            with patch.object(preflight, "tool_output", side_effect=[*fields, "6.7.1"]):
                with self.assertRaisesRegex(ValueError, "version name"):
                    preflight.verify(path, "apksigner", "apkanalyzer", **options)
            with patch.object(preflight, "tool_output", side_effect=fields):
                with self.assertRaisesRegex(ValueError, "version code"):
                    preflight.verify(path, "apksigner", "apkanalyzer", **(options | {"expected_version_code": 35}))

    def test_preflight_reports_checksum_for_passed_fixture(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "synthetic.apk"
            with zipfile.ZipFile(path, "w") as apk:
                apk.writestr(preflight.LLAMA_LIBRARY, elf())
                add_notices(apk)
            with patch.object(preflight, "tool_output", side_effect=[cert_line(), preflight.PACKAGE, "33", "false"]) as tool:
                result = preflight.verify(path, "apksigner", "apkanalyzer")
                self.assertEqual(4, tool.call_count)
            self.assertEqual(hashlib.sha256(path.read_bytes()).hexdigest(), result["apk_sha256"])
            self.assertEqual("arm64-v8a", result["abi"])
            self.assertEqual(8, result["packaged_notice_count"])


if __name__ == "__main__":
    unittest.main()
