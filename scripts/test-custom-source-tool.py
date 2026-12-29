#!/usr/bin/env python3
"""Regression tests for scripts/validate-custom-source.py."""
import hashlib
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
TOOL = ROOT / "scripts" / "validate-custom-source.py"


class CustomSourceToolTest(unittest.TestCase):
    def run_tool(self, *args):
        return subprocess.run(
            [sys.executable, str(TOOL), *map(str, args)],
            capture_output=True,
            text=True,
        )

    def make_manifest(self, directory, payload):
        sha = hashlib.sha256(payload).hexdigest()
        manifest = {
            "versionName": "1.2.3",
            "tagName": "v1.2.3",
            "title": "Example",
            "notes": "notes",
            "publishedAt": None,
            "htmlUrl": "https://files.example.com/releases/v1.2.3",
            "apkUrl": "https://files.example.com/releases/app.apk",
            "apkSizeBytes": len(payload),
            "sha256": sha,
            "sha256Url": None,
            "channel": "STABLE",
            "rolloutPercent": 100,
            "minSupportedVersion": None,
            "metaUrl": None,
        }
        path = Path(directory) / "manifest.json"
        path.write_text(json.dumps(manifest), encoding="utf-8")
        return path, manifest

    def test_valid_manifest_apk_and_update_json(self):
        with tempfile.TemporaryDirectory() as directory:
            payload = b"example-apk-payload"
            manifest, _ = self.make_manifest(directory, payload)
            apk = Path(directory) / "app.apk"
            apk.write_bytes(payload)
            update = Path(directory) / "update.json"
            update.write_text(
                json.dumps({"schema": 1, "rolloutPercent": 25, "minSupportedVersion": "1.0.0"}),
                encoding="utf-8",
            )
            result = self.run_tool(
                manifest,
                "--allow-host",
                "files.example.com",
                "--apk",
                apk,
                "--update-json",
                update,
            )
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn("OK: manifest valid", result.stdout)
            self.assertIn("APK size and SHA-256 matched", result.stdout)
            self.assertIn("update.json metadata valid", result.stdout)

    def test_rejects_unlisted_host_and_bad_apk_hash(self):
        with tempfile.TemporaryDirectory() as directory:
            payload = b"example-apk-payload"
            manifest, _ = self.make_manifest(directory, payload)
            apk = Path(directory) / "app.apk"
            apk.write_bytes(b"different-payload")
            bad_host = self.run_tool(manifest, "--allow-host", "other.example.com")
            self.assertNotEqual(0, bad_host.returncode)
            self.assertIn("host not in allow-list", bad_host.stderr)
            bad_apk = self.run_tool(manifest, "--allow-host", "files.example.com", "--apk", apk)
            self.assertNotEqual(0, bad_apk.returncode)
            self.assertIn("APK size mismatch", bad_apk.stderr)

    def test_rejects_missing_checksum_by_default_but_flag_allows_it(self):
        with tempfile.TemporaryDirectory() as directory:
            manifest, _ = self.make_manifest(directory, b"payload")
            data = json.loads(manifest.read_text(encoding="utf-8"))
            data["sha256"] = None
            manifest.write_text(json.dumps(data), encoding="utf-8")
            rejected = self.run_tool(manifest)
            self.assertNotEqual(0, rejected.returncode)
            self.assertIn("sha256 or sha256Url is required", rejected.stderr)
            allowed = self.run_tool(manifest, "--allow-no-checksum")
            self.assertEqual(0, allowed.returncode, allowed.stderr)

    def test_rejects_invalid_update_json(self):
        with tempfile.TemporaryDirectory() as directory:
            manifest, _ = self.make_manifest(directory, b"payload")
            update = Path(directory) / "update.json"
            update.write_text(json.dumps({"schema": 2, "rolloutPercent": 101}), encoding="utf-8")
            result = self.run_tool(manifest, "--update-json", update)
            self.assertNotEqual(0, result.returncode)
            self.assertIn("schema must be 1", result.stderr)


if __name__ == "__main__":
    unittest.main()
