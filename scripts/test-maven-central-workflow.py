#!/usr/bin/env python3
"""Exercise the Maven Central publish/verify script with local fake Gradle/curl."""
import hashlib
import io
import json
import os
import shutil
import subprocess
import tempfile
import unittest
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
MODULES = {
    "releasekite-core": "jar",
    "releasekite": "aar",
    "releasekite-compose": "aar",
    "releasekite-source-gitea": "jar",
    "releasekite-source-gitee": "jar",
}
VERSION = "0.13.0"


class MavenCentralWorkflowTest(unittest.TestCase):
    def run_script(
        self,
        initial=None,
        after=None,
        *,
        version=VERSION,
        env_overrides=None,
        transport_error=False,
        validator_exit=0,
    ):
        initial = initial or {}
        after = after or {}
        with tempfile.TemporaryDirectory() as directory:
            temp = Path(directory)
            (temp / "scripts").mkdir()
            shutil.copy(ROOT / "scripts/publish-maven-central.sh", temp / "scripts/publish-maven-central.sh")
            (temp / "scripts/validate_fake.py").write_text(
                f"import sys\nsys.exit({validator_exit})\n"
            )
            (temp / "gradle.properties").write_text(f"VERSION_NAME={version}\nGROUP=com.github.IAmKings.ReleaseKite\n")
            state = temp / "state.json"
            state.write_text(json.dumps({
                "initial": initial,
                "after": after,
                "transport_error": transport_error,
            }))
            curl = temp / "curl"
            curl.write_text('''#!/usr/bin/env python3
import json, os, pathlib, sys
state = json.loads(pathlib.Path(os.environ["FAKE_STATE"]).read_text())
if state["transport_error"]:
    print("000", end="")
    sys.exit(28)
name = sys.argv[-1].rsplit("/", 1)[-1]
published = pathlib.Path("published").exists()
responses = state["after"] if published else state["initial"]
print(responses.get(name, "200" if published else "404"), end="")
''')
            gradlew = temp / "gradlew"
            gradlew.write_text('''#!/usr/bin/env python3
import json, os, pathlib, sys
root = pathlib.Path.cwd()
args = sys.argv[1:]
with (root / "gradle-calls.jsonl").open("a") as f:
    f.write(json.dumps(args) + "\\n")
if "nmcpZipAggregation" in args:
    bundle = root / "build/nmcp/zip/aggregation.zip"
    bundle.parent.mkdir(parents=True)
    bundle.write_bytes(b"fake-bundle")
if "publishAggregationToCentralPortal" in args:
    (root / "published").touch()
sys.exit(int(os.environ.get("FAKE_GRADLE_EXIT", "0")))
''')
            curl.chmod(0o755)
            gradlew.chmod(0o755)
            env = dict(
                os.environ,
                PATH=str(temp) + os.pathsep + os.environ["PATH"],
                FAKE_STATE=str(state),
                MAVEN_CENTRAL_USERNAME="test-user",
                MAVEN_CENTRAL_PASSWORD="test-password",
                MAVEN_GPG_PRIVATE_KEY="test-private-key",
                MAVEN_GPG_PASSPHRASE="test-passphrase",
                MAVEN_CENTRAL_VALIDATOR=str(temp / "scripts/validate_fake.py"),
                MAVEN_CENTRAL_VERIFY_ATTEMPTS="1",
                MAVEN_CENTRAL_VERIFY_INTERVAL="0",
            )
            env.update(env_overrides or {})
            for key in [k for k, v in env.items() if v is None]:
                env.pop(key)
            result = subprocess.run(
                ["bash", str(temp / "scripts/publish-maven-central.sh")],
                cwd=temp,
                env=env,
                capture_output=True,
                text=True,
                timeout=20,
            )
            calls = []
            calls_file = temp / "gradle-calls.jsonl"
            if calls_file.exists():
                calls = [json.loads(line) for line in calls_file.read_text().splitlines() if line]
            return result, calls

    def all_artifacts(self, status="200"):
        return {
            f"{module}-{VERSION}{suffix}": status
            for module, binary in MODULES.items()
            for suffix in (".pom", ".module", f".{binary}", "-sources.jar", "-javadoc.jar")
        }

    def test_fresh_version_stages_validates_and_publishes(self):
        result, calls = self.run_script()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual(2, len(calls))
        self.assertIn("nmcpZipAggregation", calls[0])
        self.assertIn("publishAggregationToCentralPortal", calls[1])
        for args in calls:
            self.assertIn("-PGROUP=io.github.iamkings", args)
            self.assertIn("-PMAVEN_CENTRAL_PUBLISH=true", args)
            self.assertIn("-PMAVEN_CENTRAL_PUBLISHING_TYPE=AUTOMATIC", args)
        self.assertNotIn("test-password", result.stdout + result.stderr)

    def test_complete_existing_version_skips_upload(self):
        result, calls = self.run_script(self.all_artifacts())
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual([], calls)
        self.assertIn("already exists", result.stdout)

    def test_partially_present_version_is_rejected(self):
        result, calls = self.run_script({"releasekite-core-0.13.0.pom": "200"})
        self.assertNotEqual(0, result.returncode)
        self.assertEqual([], calls)
        self.assertIn("partially present", result.stderr)

    def test_probe_http_error_aborts_before_publish(self):
        result, calls = self.run_script({"releasekite-core-0.13.0.pom": "500"})
        self.assertNotEqual(0, result.returncode)
        self.assertEqual([], calls)
        self.assertIn("cannot determine Maven Central state", result.stderr)

    def test_missing_secret_aborts_before_gradle(self):
        result, calls = self.run_script(env_overrides={"MAVEN_GPG_PASSPHRASE": None})
        self.assertNotEqual(0, result.returncode)
        self.assertEqual([], calls)
        self.assertIn("MAVEN_GPG_PASSPHRASE", result.stderr)

    def test_post_publish_missing_artifact_fails_verification(self):
        result, calls = self.run_script(
            after={"releasekite-compose-0.13.0-javadoc.jar": "404"},
        )
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(2, len(calls))
        self.assertIn("unavailable", result.stderr)

    def test_snapshot_version_is_rejected(self):
        result, calls = self.run_script(version="0.13.0-SNAPSHOT")
        self.assertNotEqual(0, result.returncode)
        self.assertEqual([], calls)
        self.assertIn("snapshot", result.stderr)

    def test_user_managed_stops_after_validation_without_publication(self):
        result, calls = self.run_script(
            env_overrides={"MAVEN_CENTRAL_PUBLISHING_TYPE": "USER_MANAGED"},
        )
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual(2, len(calls))
        self.assertIn("UPLOADED/VALIDATED", result.stdout)
        for args in calls:
            self.assertIn("-PMAVEN_CENTRAL_PUBLISHING_TYPE=USER_MANAGED", args)

    @staticmethod
    def _zip_bytes(entries):
        out = io.BytesIO()
        with zipfile.ZipFile(out, "w") as archive:
            for name, data in entries.items():
                archive.writestr(name, data)
        return out.getvalue()

    def _central_bundle(self, version="0.13.0", dep_version=None):
        files = {}
        dep_version = dep_version or version
        for module, binary in MODULES.items():
            base = f"io/github/iamkings/{module}/{version}/{module}-{version}"
            pom = (
                '<project xmlns="http://maven.apache.org/POM/4.0.0">'
                f"<groupId>io.github.iamkings</groupId><artifactId>{module}</artifactId>"
                f"<version>{version}</version><packaging>{binary}</packaging>"
                "<dependencies><dependency><groupId>io.github.iamkings</groupId>"
                f"<artifactId>releasekite-core</artifactId><version>{dep_version}</version>"
                "</dependency></dependencies></project>"
            ).encode()
            artifacts = {
                ".pom": pom,
                ".module": b'{"formatVersion":"1.1"}',
                f".{binary}": b"binary",
                "-sources.jar": self._zip_bytes({"A.kt": b"class A"}),
                "-javadoc.jar": self._zip_bytes({"README.md": b"readme"}),
            }
            for suffix, data in artifacts.items():
                files[base + suffix] = data
                files[base + suffix + ".asc"] = b"signature"
                files[base + suffix + ".md5"] = hashlib.md5(data).hexdigest().encode()
                files[base + suffix + ".sha1"] = hashlib.sha1(data).hexdigest().encode()
        return self._zip_bytes(files)

    def _run_validator(self, bundle, version="0.13.0"):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "bundle.zip"
            path.write_bytes(bundle)
            return subprocess.run(
                [
                    "python3",
                    str(ROOT / "scripts/validate-maven-central-bundle.py"),
                    str(path),
                    "--group",
                    "io.github.iamkings",
                    "--version",
                    version,
                ],
                capture_output=True,
                text=True,
                timeout=20,
            )

    def test_bundle_validator_checks_checksums_and_module_versions(self):
        valid = self._run_validator(self._central_bundle())
        self.assertEqual(0, valid.returncode, valid.stdout + valid.stderr)

        corrupt = self._run_validator(
            self._central_bundle(version="0.13.0", dep_version="0.12.1"),
        )
        self.assertNotEqual(0, corrupt.returncode)
        self.assertIn("module dependency version mismatch", corrupt.stderr)


if __name__ == "__main__":
    unittest.main()
