#!/usr/bin/env bash
# Publish (or verify/skip) the five ReleaseKite modules on Maven Central.
#
# Environment:
#   MAVEN_CENTRAL_USERNAME / MAVEN_CENTRAL_PASSWORD  Central Portal user-token pair
#   MAVEN_GPG_PRIVATE_KEY / MAVEN_GPG_PASSPHRASE     in-memory signing key and passphrase
#   MAVEN_CENTRAL_GROUP                 optional, default io.github.iamkings
#   MAVEN_CENTRAL_PUBLISHING_TYPE       AUTOMATIC (default) or USER_MANAGED
#   MAVEN_CENTRAL_REPO_BASE             optional, default https://repo1.maven.org/maven2
#   MAVEN_CENTRAL_VERIFY_ATTEMPTS       optional, default 30
#   MAVEN_CENTRAL_VERIFY_INTERVAL       optional seconds, default 10
#   MAVEN_CENTRAL_VALIDATOR             optional, default scripts/validate-maven-central-bundle.py
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
GROUP="${MAVEN_CENTRAL_GROUP:-io.github.iamkings}"
PUBLISHING_TYPE="${MAVEN_CENTRAL_PUBLISHING_TYPE:-AUTOMATIC}"
REPO_BASE="${MAVEN_CENTRAL_REPO_BASE:-https://repo1.maven.org/maven2}"
REPO_BASE="${REPO_BASE%/}"
VERIFY_ATTEMPTS="${MAVEN_CENTRAL_VERIFY_ATTEMPTS:-30}"
VERIFY_INTERVAL="${MAVEN_CENTRAL_VERIFY_INTERVAL:-10}"
VALIDATOR="${MAVEN_CENTRAL_VALIDATOR:-$ROOT/scripts/validate-maven-central-bundle.py}"

[ -f "$ROOT/gradle.properties" ] || { echo "ERROR: gradle.properties not found" >&2; exit 1; }
VERSION="${MAVEN_CENTRAL_VERSION:-$(sed -n 's/^VERSION_NAME=//p' "$ROOT/gradle.properties" | head -1)}"
[ -n "$VERSION" ] || { echo "ERROR: VERSION_NAME is empty" >&2; exit 1; }
case "$VERSION" in
  *-SNAPSHOT*) echo "ERROR: snapshot versions must not be published to Maven Central: $VERSION" >&2; exit 1 ;;
esac
[ -n "$GROUP" ] || { echo "ERROR: MAVEN_CENTRAL_GROUP is empty" >&2; exit 1; }
case "$PUBLISHING_TYPE" in
  AUTOMATIC|USER_MANAGED) ;;
  *) echo "ERROR: MAVEN_CENTRAL_PUBLISHING_TYPE must be AUTOMATIC or USER_MANAGED: $PUBLISHING_TYPE" >&2; exit 1 ;;
esac

MODULES=(
  "releasekite-core:jar"
  "releasekite:aar"
  "releasekite-compose:aar"
  "releasekite-source-gitea:jar"
  "releasekite-source-gitee:jar"
)

GROUP_PATH="${GROUP//./\/}"
BASE="${REPO_BASE}/${GROUP_PATH}"

http_code() {
  local code
  code="$(curl -sSL -m 30 -o /dev/null -w '%{http_code}' "$1" 2>/dev/null || true)"
  printf '%s' "${code:-000}"
}

artifact_url() {
  local module="$1" suffix="$2"
  printf '%s/%s/%s/%s-%s%s' "$BASE" "$module" "$VERSION" "$module" "$VERSION" "$suffix"
}

verify_all() {
  local attempt module binary suffix url code missing
  for attempt in $(seq 1 "$VERIFY_ATTEMPTS"); do
    missing=""
    for spec in "${MODULES[@]}"; do
      module="${spec%%:*}"
      binary="${spec##*:}"
      for suffix in ".pom" ".module" ".$binary" "-sources.jar" "-javadoc.jar"; do
        url="$(artifact_url "$module" "$suffix")"
        code="$(http_code "$url")"
        if [ "$code" != "200" ]; then
          missing="${missing}${module}${suffix}(${code}) "
        fi
      done
    done
    if [ -z "$missing" ]; then
      echo "OK: verified 5 modules (pom/module/binary/sources/javadoc) under ${BASE}"
      return 0
    fi
    if [ "$attempt" -lt "$VERIFY_ATTEMPTS" ]; then
      echo "Waiting for Maven Central sync (attempt ${attempt}/${VERIFY_ATTEMPTS}): ${missing}"
      sleep "$VERIFY_INTERVAL"
    fi
  done
  echo "ERROR: Maven Central artifacts unavailable after ${VERIFY_ATTEMPTS} attempts: ${missing}" >&2
  return 1
}

# 1) Detect existing coordinates. Central versions are immutable: never overwrite or
#    upload a half-published version.
found=0
total=0
for spec in "${MODULES[@]}"; do
  module="${spec%%:*}"
  binary="${spec##*:}"
  for suffix in ".pom" ".$binary"; do
    total=$((total + 1))
    code="$(http_code "$(artifact_url "$module" "$suffix")")"
    case "$code" in
      200) found=$((found + 1)) ;;
      404) ;;
      *) echo "ERROR: cannot determine Maven Central state for ${module}${suffix} (HTTP ${code})" >&2; exit 1 ;;
    esac
  done
done

if [ "$found" -eq "$total" ]; then
  echo "Maven Central ${GROUP}:${VERSION} already exists; skipping upload and verifying artifacts."
  verify_all
  exit 0
fi
if [ "$found" -ne 0 ]; then
  echo "ERROR: ${GROUP}:${VERSION} is partially present on Maven Central (${found}/${total}); refusing to overwrite. Bump the version." >&2
  exit 1
fi

# 2) Publish all five modules as one deployment. Credentials/signing keys are required
#    only on this path. USER_MANAGED stops after Portal validation for manual release.
for var in MAVEN_CENTRAL_USERNAME MAVEN_CENTRAL_PASSWORD MAVEN_GPG_PRIVATE_KEY MAVEN_GPG_PASSPHRASE; do
  if [ -z "${!var:-}" ]; then
    echo "ERROR: missing required secret environment variable: ${var}" >&2
    exit 1
  fi
done

echo "Staging and validating Maven Central bundle for ${GROUP}:${VERSION} (${PUBLISHING_TYPE})"
(cd "$ROOT" && ./gradlew --no-daemon --stacktrace \
  -PGROUP="$GROUP" \
  -PMAVEN_CENTRAL_PUBLISH=true \
  -PMAVEN_CENTRAL_PUBLISHING_TYPE="$PUBLISHING_TYPE" \
  nmcpZipAggregation)
python3 "$VALIDATOR" "$ROOT/build/nmcp/zip/aggregation.zip" --group "$GROUP" --version "$VERSION"

(cd "$ROOT" && ./gradlew --no-daemon --stacktrace \
  -PGROUP="$GROUP" \
  -PMAVEN_CENTRAL_PUBLISH=true \
  -PMAVEN_CENTRAL_PUBLISHING_TYPE="$PUBLISHING_TYPE" \
  publishAggregationToCentralPortal)

if [ "$PUBLISHING_TYPE" = "USER_MANAGED" ]; then
  echo "UPLOADED/VALIDATED: Maven Central deployment is waiting for manual publish in the Central Portal."
  exit 0
fi
verify_all
