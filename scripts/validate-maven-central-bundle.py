#!/usr/bin/env python3
"""Validate a staged nmcp Central bundle before uploading it to Maven Central.

Checks the five ReleaseKite modules for required main/sources/javadoc artifacts,
GPG signatures, md5/sha1 checksums, POM group/dependency coordinates and non-empty
sources/javadoc content. It deliberately does not verify PGP signatures themselves
(nmcp/Gradle signing performs signing; workflow/CI validates the signature files exist).
"""
import argparse
import hashlib
import io
import sys
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

MODULES = {
    "releasekite-core": "jar",
    "releasekite": "aar",
    "releasekite-compose": "aar",
    "releasekite-source-gitea": "jar",
    "releasekite-source-gitee": "jar",
}


def fail(message: str) -> None:
    print(f"ERROR: {message}", file=sys.stderr)
    raise SystemExit(1)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("bundle", type=Path)
    parser.add_argument("--group", required=True)
    parser.add_argument("--version", required=True)
    args = parser.parse_args()

    if not args.bundle.is_file():
        fail(f"bundle not found: {args.bundle}")
    if "-SNAPSHOT" in args.version:
        fail(f"snapshot version is not allowed: {args.version}")

    group_path = args.group.replace(".", "/")
    version = args.version
    prefix = f"{group_path}/"
    with zipfile.ZipFile(args.bundle) as archive:
        names = set(archive.namelist())
        files = {name: archive.read(name) for name in names if not name.endswith("/")}

        for module, binary in MODULES.items():
            base = f"{prefix}{module}/{version}/{module}-{version}"
            required = [".pom", ".module", f".{binary}", "-sources.jar", "-javadoc.jar"]
            for suffix in required:
                artifact = base + suffix
                if artifact not in files:
                    fail(f"missing artifact in bundle: {artifact}")
                for meta in (".asc", ".md5", ".sha1"):
                    if artifact + meta not in files:
                        fail(f"missing {meta} for {artifact}")
                data = files[artifact]
                if not data:
                    fail(f"empty artifact: {artifact}")
                expected_md5 = hashlib.md5(data).hexdigest()
                expected_sha1 = hashlib.sha1(data).hexdigest()
                if files[artifact + ".md5"].decode("ascii").strip().lower() != expected_md5:
                    fail(f"md5 mismatch: {artifact}")
                if files[artifact + ".sha1"].decode("ascii").strip().lower() != expected_sha1:
                    fail(f"sha1 mismatch: {artifact}")

            pom_data = files[base + ".pom"]
            try:
                root = ET.fromstring(pom_data)
            except ET.ParseError as exc:
                fail(f"invalid POM {base}.pom: {exc}")
            ns = ""
            if root.tag.startswith("{"):
                ns = root.tag.split("}", 1)[0] + "}"
            group_id = root.findtext(ns + "groupId")
            if group_id != args.group:
                fail(f"POM group mismatch for {module}: {group_id!r} != {args.group!r}")
            packaging = root.findtext(ns + "packaging") or "jar"
            if packaging != binary:
                fail(f"POM packaging mismatch for {module}: {packaging!r} != {binary!r}")
            deps = root.findall(ns + "dependencies/" + ns + "dependency")
            for dep in deps:
                artifact_id = dep.findtext(ns + "artifactId")
                if artifact_id in MODULES:
                    dep_group = dep.findtext(ns + "groupId")
                    if dep_group != args.group:
                        fail(
                            f"module dependency group mismatch in {module}: "
                            f"{dep_group}:{artifact_id} (expected {args.group})"
                        )
                    dep_version = dep.findtext(ns + "version")
                    if dep_version != args.version:
                        fail(
                            f"module dependency version mismatch in {module}: "
                            f"{dep_group}:{artifact_id}:{dep_version} (expected {args.version})"
                        )

            sources = zipfile.ZipFile(io.BytesIO(files[base + "-sources.jar"]))
            if not any(name.endswith(".kt") for name in sources.namelist()):
                fail(f"sources jar has no Kotlin sources: {module}")
            javadoc = zipfile.ZipFile(io.BytesIO(files[base + "-javadoc.jar"]))
            if "README.md" not in javadoc.namelist():
                fail(f"javadoc placeholder jar missing README.md: {module}")

    print(
        f"OK: {args.bundle} contains {len(MODULES)} modules with required artifacts, "
        f"signatures, checksums and {args.group} coordinates"
    )


if __name__ == "__main__":
    main()
