"""Check source-manifest privacy defaults; no device or user data required."""

from pathlib import Path
import unittest
import xml.etree.ElementTree as ET


APP = Path(__file__).resolve().parents[1] / "app" / "src" / "main"
ANDROID = "{http://schemas.android.com/apk/res/android}"


class AndroidManifestPrivacyTest(unittest.TestCase):
    def setUp(self):
        self.app = ET.parse(APP / "AndroidManifest.xml").getroot().find("application")
        self.assertIsNotNone(self.app)

    def test_only_declared_entry_points_are_exported(self):
        exported = {
            (component.tag, component.get(ANDROID + "name"))
            for component in self.app
            if component.get(ANDROID + "exported") == "true"
        }
        self.assertEqual(
            {("activity", ".ui.MainActivity"), ("service", ".ui.SilentExecTileService")},
            exported,
        )
        services = {service.get(ANDROID + "name"): service for service in self.app.findall("service")}
        self.assertEqual("false", services[".exec.SilentExecAccessibilityService"].get(ANDROID + "exported"))
        self.assertEqual(
            "android.permission.BIND_ACCESSIBILITY_SERVICE",
            services[".exec.SilentExecAccessibilityService"].get(ANDROID + "permission"),
        )
        self.assertEqual(
            "android.permission.BIND_QUICK_SETTINGS_TILE",
            services[".ui.SilentExecTileService"].get(ANDROID + "permission"),
        )

    def test_file_provider_limits_grants_to_cached_updates(self):
        provider = next(
            p for p in self.app.findall("provider")
            if p.get(ANDROID + "name") == "androidx.core.content.FileProvider"
        )
        self.assertEqual("false", provider.get(ANDROID + "exported"))
        self.assertEqual("true", provider.get(ANDROID + "grantUriPermissions"))
        metadata = provider.find("meta-data")
        self.assertEqual("@xml/file_paths", metadata.get(ANDROID + "resource"))
        paths = ET.parse(APP / "res" / "xml" / "file_paths.xml").getroot()
        self.assertEqual([("cache-path", "updates/")], [(entry.tag, entry.get("path")) for entry in paths])

    def test_device_transfer_and_cloud_backup_exclude_app_data(self):
        self.assertEqual("false", self.app.get(ANDROID + "allowBackup"))
        self.assertEqual("@xml/private_data_extraction_rules", self.app.get(ANDROID + "dataExtractionRules"))
        rules = ET.parse(APP / "res" / "xml" / "private_data_extraction_rules.xml").getroot()
        expected = {
            "root", "file", "database", "sharedpref", "external",
            "device_root", "device_file", "device_database", "device_sharedpref",
        }
        for section in ("cloud-backup", "device-transfer"):
            with self.subTest(section=section):
                policy = rules.find(section)
                self.assertIsNotNone(policy)
                self.assertEqual([], policy.findall("include"))
                self.assertEqual(expected, {p.get("domain") for p in policy.findall("exclude") if p.get("path") == "."})


if __name__ == "__main__":
    unittest.main()
