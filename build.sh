#!/usr/bin/env bash
# Builds MythosUI-<version>-debug.apk and, if a signing key is configured
# (~/.gradle/gradle.properties, see SIGNING.txt), MythosUI-<version>.apk (release).
set -euo pipefail
cd "$(dirname "$0")"

# The Gradle wrapper jar must be the official one (SHA-256 from services.gradle.org).
JAR=gradle/wrapper/gradle-wrapper.jar
JAR_SHA256=cb0da6751c2b753a16ac168bb354870ebb1e162e9083f116729cec9c781156b8
if [ ! -s "$JAR" ]; then
  echo "Wrapper jar missing - downloading..."
  curl -fsSL -o "$JAR" https://services.gradle.org/distributions/gradle-8.7-wrapper.jar
fi
if ! echo "$JAR_SHA256  $JAR" | sha256sum -c --quiet -; then
  echo "ERROR: $JAR does not match the official Gradle 8.7 wrapper. Not building." >&2
  exit 1
fi
chmod +x gradlew
: "${ANDROID_HOME:?ANDROID_HOME not set - see README step 1}"

KEYS=no
grep -q '^MYTHOS_KEYSTORE=' "$HOME/.gradle/gradle.properties" 2>/dev/null && KEYS=yes

if [ "$KEYS" = yes ]; then ./gradlew assembleDebug assembleRelease "$@"
else ./gradlew assembleDebug "$@"; fi

echo
echo "Debug:   $(ls app/build/outputs/apk/debug/*.apk)"
if [ "$KEYS" = yes ]; then echo "Release: $(ls app/build/outputs/apk/release/*.apk)"
else echo "Release: skipped - no signing key in ~/.gradle/gradle.properties (see SIGNING.txt)"; fi
