#!/usr/bin/env bash
# VM-side Kotlin compile check for ytdlp-downloader-test.
# Same pattern as yt-client's ci/kotlin-check.sh: kotlinc compiles every
# app Kotlin source against android.jar plus the real dependency jars
# and a stub BuildConfig, catching type/syntax/reference errors locally
# in ~30 s instead of after a full CI round trip. No Gradle, no APK.
set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TC="$HOME/workspace/toolchains"
export JAVA_HOME="${JAVA_HOME:-$TC/jdk-21}"
export PATH="$JAVA_HOME/bin:$PATH"
KOTLINC="$TC/kotlinc/bin/kotlinc"
ANDROID_JAR="$TC/android-sdk/platforms/android-35/android.jar"
LIBS="${KCHECK_LIBS:-$TC/yt-client-kcheck/jars}"

if [ ! -d "$LIBS" ] || [ -z "$(ls "$LIBS"/*.jar 2>/dev/null)" ]; then
  echo "kotlin-check: dependency jars not found in $LIBS" >&2
  exit 2
fi

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/stub/dev/moriya/ytdltest"
cat > "$WORK/stub/dev/moriya/ytdltest/BuildConfig.java" <<'JAVA'
package dev.moriya.ytdltest;
public final class BuildConfig {
    public static final boolean DEBUG = true;
    public static final String APPLICATION_ID = "dev.moriya.ytdltest";
    public static final String BUILD_TYPE = "debug";
    public static final int VERSION_CODE = 1;
    public static final String VERSION_NAME = "0.1.0";
    public static final String YTDLP_VERSION = "2026.11.23";
}
JAVA

CP="$(ls "$LIBS"/*.jar | tr '\n' ':')$ANDROID_JAR"
START=$(date +%s)
"$KOTLINC" -classpath "$CP" -d "$WORK/out" \
    "$ROOT"/app/src/main/java/dev/moriya/ytdltest/*.kt \
    "$WORK/stub/dev/moriya/ytdltest/BuildConfig.java" > "$WORK/log.txt" 2>&1
RC=$?
ELAPSED=$(( $(date +%s) - START ))
if [ $RC -eq 0 ]; then
  echo "kotlin-check: PASS (${ELAPSED}s)"
else
  echo "kotlin-check: FAIL (${ELAPSED}s) - first errors:"
  grep "error:" "$WORK/log.txt" | head -20
fi
exit $RC
