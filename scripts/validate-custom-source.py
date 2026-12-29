#!/usr/bin/env python3
"""Validate a custom ReleaseKite update source manifest and optional APK/update.json.

Usage:
  python3 scripts/validate-custom-source.py manifest.json \
      [--allow-host files.example.com ...] [--apk path/to/app.apk] [--update-json update.json]

Exit code 0 means validation passed; errors are printed to stderr.
"""

import argparse
import hashlib
import json
import re
import sys
from pathlib import Path
from urllib.parse import urlparse


VERSION_RE = re.compile(r"^[vV]?\d+(?:\.\d+)*(?:-[0-9A-Za-z.-]+)?(?:\+[0-9A-Za-z.-]+)?$")
SHA256_RE = re.compile(r"^[0-9a-fA-F]{64}$")
HOST_RE = re.compile(r"^[A-Za-z0-9.-]+$")


class ValidationError(Exception):
    pass


def _text(data, key, required=False, nullable=False):
    if key not in data:
        if required:
            raise ValidationError(f"missing field: {key}")
        return None
    value = data[key]
    if value is None:
        if required and not nullable:
            raise ValidationError(f"field must be a string: {key}")
        return None
    if not isinstance(value, str):
        raise ValidationError(f"field must be a string: {key}")
    if required and not value.strip():
        raise ValidationError(f"field must not be blank: {key}")
    return value


def _https_url(value, label, allow_hosts):
    if not isinstance(value, str) or not value:
        raise ValidationError(f"{label} must be an HTTPS URL")
    parsed = urlparse(value)
    if parsed.scheme.lower() != "https" or not parsed.hostname:
        raise ValidationError(f"{label} must use HTTPS: {value}")
    if allow_hosts and parsed.hostname.lower() not in allow_hosts:
        raise ValidationError(f"{label} host not in allow-list: {parsed.hostname}")
    return parsed


def validate_manifest(data, allow_hosts=(), require_checksum=True):
    if not isinstance(data, dict):
        raise ValidationError("manifest root must be a JSON object")

    version = _text(data, "versionName", required=True)
    if not VERSION_RE.match(version):
        raise ValidationError(f"versionName is not a supported version: {version}")
    tag = _text(data, "tagName", required=True)
    if not tag:
        raise ValidationError("tagName must not be blank")
    for key in ("title", "notes"):
        _text(data, key, required=True)
    _text(data, "publishedAt", nullable=True)

    for key in ("htmlUrl", "apkUrl"):
        _https_url(_text(data, key, required=True), key, allow_hosts)
    for key in ("sha256Url", "metaUrl"):
        value = _text(data, key, nullable=True)
        if value is not None:
            _https_url(value, key, allow_hosts)

    size = data.get("apkSizeBytes")
    if isinstance(size, bool) or not isinstance(size, int) or size <= 0:
        raise ValidationError("apkSizeBytes must be a positive integer")

    sha = _text(data, "sha256", nullable=True)
    sha_url = _text(data, "sha256Url", nullable=True)
    if sha is not None and not SHA256_RE.match(sha):
        raise ValidationError("sha256 must be 64 hex characters")
    if require_checksum and sha is None and sha_url is None:
        raise ValidationError("sha256 or sha256Url is required when checksum is enabled")

    channel = _text(data, "channel", required=True)
    if channel not in ("STABLE", "BETA"):
        raise ValidationError("channel must be STABLE or BETA")
    rollout = data.get("rolloutPercent", 100)
    if isinstance(rollout, bool) or not isinstance(rollout, int) or not 0 <= rollout <= 100:
        raise ValidationError("rolloutPercent must be an integer in 0..100")
    min_supported = _text(data, "minSupportedVersion", nullable=True)
    if min_supported is not None and min_supported.strip() and not VERSION_RE.match(min_supported.strip()):
        raise ValidationError(f"minSupportedVersion is not parseable: {min_supported}")
    return data


def validate_apk(manifest, apk_path):
    path = Path(apk_path)
    if not path.is_file():
        raise ValidationError(f"APK not found: {path}")
    size = path.stat().st_size
    if size != manifest["apkSizeBytes"]:
        raise ValidationError(
            f"APK size mismatch: manifest={manifest['apkSizeBytes']} actual={size}"
        )
    digest = hashlib.sha256(path.read_bytes()).hexdigest()
    expected = manifest.get("sha256")
    if expected is not None:
        if expected.lower() != digest:
            raise ValidationError(
                f"APK SHA-256 mismatch: manifest={expected.lower()} actual={digest}"
            )
    else:
        print(f"OK: APK size matched; SHA-256 (not compared; manifest only has sha256Url): {digest}")
        return
    print(f"OK: APK size and SHA-256 matched ({size} bytes)")


def validate_update_json(path):
    try:
        data = json.loads(Path(path).read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise ValidationError(f"update.json cannot be parsed: {exc}") from exc
    if not isinstance(data, dict):
        raise ValidationError("update.json root must be a JSON object")
    schema = data.get("schema", 1)
    if isinstance(schema, bool) or schema != 1:
        raise ValidationError(f"update.json schema must be 1: {schema!r}")
    rollout = data.get("rolloutPercent", 100)
    if isinstance(rollout, bool) or not isinstance(rollout, int) or not 0 <= rollout <= 100:
        raise ValidationError("update.json rolloutPercent must be an integer in 0..100")
    minimum = data.get("minSupportedVersion")
    if minimum is not None:
        if not isinstance(minimum, str):
            raise ValidationError("update.json minSupportedVersion must be a string or null")
        if minimum.strip() and not VERSION_RE.match(minimum.strip()):
            raise ValidationError(f"update.json minSupportedVersion is not parseable: {minimum}")
    print("OK: update.json metadata valid")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", help="custom source manifest JSON file")
    parser.add_argument("--allow-host", action="append", default=[], help="allowed HTTPS host (repeatable)")
    parser.add_argument("--apk", help="local APK file to verify size/SHA-256")
    parser.add_argument("--update-json", help="optional -update.json metadata file to validate")
    parser.add_argument(
        "--allow-no-checksum",
        action="store_true",
        help="allow manifest without sha256/sha256Url (requires requireChecksum=false in host)",
    )
    args = parser.parse_args(argv)
    allow_hosts = {host.strip().lower() for host in args.allow_host if host.strip()}
    for host in allow_hosts:
        if not HOST_RE.match(host):
            print(f"ERROR: invalid --allow-host: {host}", file=sys.stderr)
            return 2
    try:
        manifest = json.loads(Path(args.manifest).read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        print(f"ERROR: manifest cannot be parsed: {exc}", file=sys.stderr)
        return 1
    try:
        validate_manifest(manifest, allow_hosts, require_checksum=not args.allow_no_checksum)
        print(
            "OK: manifest valid "
            f"({manifest['versionName']}, {manifest['channel']}, rollout={manifest.get('rolloutPercent', 100)}%)"
        )
        if args.apk:
            validate_apk(manifest, args.apk)
        if args.update_json:
            validate_update_json(args.update_json)
    except ValidationError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
