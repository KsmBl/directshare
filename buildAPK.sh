#!/usr/bin/env bash
# Build the Android app and put the APK into the project root as DirectShare-<version>.apk
#
#   ./buildAPK.sh            debug build (installable right away, signed with the debug key)
#
# Needs JDK 17+ and the Android SDK. Uses JAVA_HOME / ANDROID_HOME if set; otherwise the
# toolchain in ~/.cache/directshare-toolchain-tmp (env.sh) if it exists.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
TOOLCHAIN_ENV="$HOME/.cache/directshare-toolchain-tmp/env.sh"

if { [ -z "${JAVA_HOME:-}" ] || [ -z "${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}" ]; } && [ -f "$TOOLCHAIN_ENV" ]; then
    # shellcheck source=/dev/null
    . "$TOOLCHAIN_ENV"
fi
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"

command -v java >/dev/null || [ -n "${JAVA_HOME:-}" ] || { echo "No JDK found: install JDK 17+ or set JAVA_HOME." >&2; exit 1; }
[ -n "$SDK" ] && [ -d "$SDK" ] || { echo "No Android SDK found: set ANDROID_HOME." >&2; exit 1; }

cd "$ROOT/android"
./gradlew --quiet :app:assembleDebug

VERSION="$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' app/build.gradle.kts | head -1)"
OUT="$ROOT/DirectShare-${VERSION:-dev}.apk"
cp app/build/outputs/apk/debug/app-debug.apk "$OUT"
echo "APK: $OUT ($(du -h "$OUT" | cut -f1))"
echo "Install: adb install -r \"$OUT\"   (or copy it to the phone and open it)"
