#!/bin/bash
# Gradle-free local build: javac -> d8 -> aapt2 compile/link -> zipalign -> apksigner.
#
# Why this exists: the app has one library dependency (ZXing core, for the QR
# scan) and no R-class references in code (the UI is built programmatically;
# resources are only named from the manifest and XML), so the whole Gradle job
# is these five tools plus one jar. CI still builds with Gradle/AGP; this is
# for a machine that has the SDK tools but no Gradle.
#
# The jar is not in the repository. It is fetched once from Maven Central into
# .deps/ (gitignored, or $MUSEDIVE_DEPS) and its SHA256 is checked against the
# value pinned below - on every build, not only after a download, so a jar that
# was swapped on disk fails the build instead of joining the APK. Offline with
# no cached jar is an error that says so, not a silent skip.
#
# Tools are found in this order:
#   $MUSEDIVE_TOOLS, then $ANDROID_HOME
# Expected inside a tools dir: jdk/ (JDK 17), android-14/ (build-tools 34),
# android-34/android.jar. With ANDROID_HOME: build-tools/34.0.0, platforms/android-34.
#
# Usage: ./build-local.sh [output.apk]     (default: ./musedive-android.apk)
# Signing: with MUSEDIVE_KEYSTORE + MUSEDIVE_KEYSTORE_PASSWORD set (keystore
# kept OUTSIDE the repo; optional MUSEDIVE_KEY_ALIAS, default
# musedive-release, and MUSEDIVE_KEY_PASSWORD, default the store password)
# the APK gets the fixed release signature, so it updates a previous
# fixed-key install in place and keeps the pairing. Passwords reach
# apksigner through the environment (env:), never argv. With neither set it
# is debug-signed with a keystore generated next to this script, which
# cannot update a fixed-key install. Half-configured signing is an error.
set -euo pipefail
cd "$(dirname "$0")"
OUT="${1:-$PWD/musedive-android.apk}"
case "$OUT" in /*) ;; *) OUT="$PWD/$OUT" ;; esac

TOOLS="${MUSEDIVE_TOOLS:-}"
if [ -n "$TOOLS" ] && [ -x "$TOOLS/jdk/bin/javac" ] && [ -f "$TOOLS/android-34/android.jar" ]; then
  JAVA_HOME="$TOOLS/jdk"
  BT="$TOOLS/android-14"
  JAR="$TOOLS/android-34/android.jar"
elif [ -n "${ANDROID_HOME:-}" ] && [ -f "$ANDROID_HOME/platforms/android-34/android.jar" ]; then
  JAVA_HOME="${JAVA_HOME:?set JAVA_HOME to a JDK 17}"
  BT="$ANDROID_HOME/build-tools/34.0.0"
  JAR="$ANDROID_HOME/platforms/android-34/android.jar"
else
  echo "Android tools not found." >&2
  echo "Set MUSEDIVE_TOOLS to a dir with jdk/, android-14/ (build-tools 34)," >&2
  echo "android-34/android.jar - or set ANDROID_HOME + JAVA_HOME (JDK 17)." >&2
  exit 1
fi
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"
for t in "$BT/d8" "$BT/aapt2" "$BT/zipalign" "$BT/apksigner"; do
  [ -x "$t" ] || { echo "missing tool: $t" >&2; exit 1; }
done

SRC="app/src/main"
rm -rf build && mkdir -p build/classes build/dex build/res

# ZXing core: pure Java, no transitive dependencies, Apache-2.0. Same version
# as app/build.gradle - keep them in step. The SHA256 was measured on the jar
# Maven Central serves, whose SHA1 matches the one Maven publishes beside it
# (ca1349214a356cd7958651b2d5a0e1f3811a9c4b); Maven publishes no .sha256.
ZXING_VERSION="3.5.3"
ZXING_SHA256="8d8064c1636fdaef7189dd9055c7d59950a8940a12f2293956446ec3c109fd82"
ZXING_URL="https://repo1.maven.org/maven2/com/google/zxing/core/$ZXING_VERSION/core-$ZXING_VERSION.jar"
DEPS="${MUSEDIVE_DEPS:-$PWD/.deps}"
ZXING_JAR="$DEPS/core-$ZXING_VERSION.jar"

sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | cut -d' ' -f1
  elif command -v shasum >/dev/null 2>&1; then shasum -a 256 "$1" | cut -d' ' -f1
  else echo "no sha256sum or shasum: cannot verify $1" >&2; exit 1; fi
}

if [ ! -f "$ZXING_JAR" ] || [ "$(sha256_of "$ZXING_JAR")" != "$ZXING_SHA256" ]; then
  echo "[deps] fetching ZXing core $ZXING_VERSION from Maven Central"
  mkdir -p "$DEPS"
  TMP_JAR="$DEPS/.core-$ZXING_VERSION.jar.part"
  rm -f "$TMP_JAR"
  if command -v curl >/dev/null 2>&1; then
    curl -fsSL --retry 2 --max-time 120 -o "$TMP_JAR" "$ZXING_URL" || rm -f "$TMP_JAR"
  elif command -v wget >/dev/null 2>&1; then
    wget -q -T 120 -O "$TMP_JAR" "$ZXING_URL" || rm -f "$TMP_JAR"
  else
    echo "no curl or wget to fetch ZXing." >&2
  fi
  if [ ! -s "$TMP_JAR" ]; then
    echo "Could not download ZXing core $ZXING_VERSION." >&2
    echo "  $ZXING_URL" >&2
    echo "Offline? Put that jar at $ZXING_JAR yourself (SHA256 $ZXING_SHA256)" >&2
    echo "or point MUSEDIVE_DEPS at a directory that already has it." >&2
    exit 1
  fi
  GOT="$(sha256_of "$TMP_JAR")"
  if [ "$GOT" != "$ZXING_SHA256" ]; then
    rm -f "$TMP_JAR"
    echo "ZXing SHA256 mismatch - refusing to build with it." >&2
    echo "  expected $ZXING_SHA256" >&2
    echo "  got      $GOT" >&2
    exit 1
  fi
  mv "$TMP_JAR" "$ZXING_JAR"
fi
echo "[deps] ZXing core $ZXING_VERSION verified ($ZXING_JAR)"

echo "[1/6] javac (Java 11, android-34)"
find "$SRC/java" -name '*.java' > build/sources.txt
wc -l < build/sources.txt | xargs echo "  sources:"
"$JAVA_HOME/bin/javac" -J-Xmx512m -source 11 -target 11 -encoding UTF-8 \
  -Xlint:-options -classpath "$JAR:$ZXING_JAR" -d build/classes @build/sources.txt

echo "[2/6] d8 (min-api 30)"
find build/classes -name '*.class' > build/classes.txt
# The whole jar goes in, unshrunk, as the Gradle build does (minifyEnabled
# false). One dex either way at this size.
JAVA_OPTS="-Xmx512m" "$BT/d8" --lib "$JAR" --min-api 30 --output build/dex \
  @build/classes.txt "$ZXING_JAR"

echo "[3/6] aapt2 compile resources"
"$BT/aapt2" compile --dir "$SRC/res" -o build/res/

echo "[4/6] aapt2 link"
# The repo manifest has no package= (AGP takes it from namespace); aapt2 alone
# needs it, so link against a copy with the attribute put back.
sed 's|<manifest |<manifest package="io.github.papilion.musedive" |' \
  "$SRC/AndroidManifest.xml" > build/AndroidManifest.xml
# versionCode/Name live here and in app/build.gradle - keep them in step.
"$BT/aapt2" link -o build/unsigned.apk -I "$JAR" \
  --manifest build/AndroidManifest.xml \
  --min-sdk-version 30 --target-sdk-version 34 \
  --version-code 4 --version-name 0.1.3 \
  build/res/*.flat
(cd build/dex && zip -q ../unsigned.apk classes.dex)

echo "[5/6] zipalign + sign"
"$BT/zipalign" -f 4 build/unsigned.apk build/aligned.apk
if [ -n "${MUSEDIVE_KEYSTORE:-}" ] || [ -n "${MUSEDIVE_KEYSTORE_PASSWORD:-}" ]; then
  if [ -z "${MUSEDIVE_KEYSTORE:-}" ] || [ -z "${MUSEDIVE_KEYSTORE_PASSWORD:-}" ]; then
    echo "Set both MUSEDIVE_KEYSTORE and MUSEDIVE_KEYSTORE_PASSWORD, or neither (debug fallback)." >&2
    exit 1
  fi
  [ -f "$MUSEDIVE_KEYSTORE" ] || { echo "MUSEDIVE_KEYSTORE is not a file: $MUSEDIVE_KEYSTORE" >&2; exit 1; }
  export MUSEDIVE_KEY_PASSWORD="${MUSEDIVE_KEY_PASSWORD:-$MUSEDIVE_KEYSTORE_PASSWORD}"
  echo "  fixed release key (alias ${MUSEDIVE_KEY_ALIAS:-musedive-release})"
  JAVA_OPTS="-Xmx512m" "$BT/apksigner" sign --ks "$MUSEDIVE_KEYSTORE" \
    --ks-key-alias "${MUSEDIVE_KEY_ALIAS:-musedive-release}" \
    --ks-pass env:MUSEDIVE_KEYSTORE_PASSWORD --key-pass env:MUSEDIVE_KEY_PASSWORD \
    --out "$OUT" build/aligned.apk
else
  echo "  debug key (no MUSEDIVE_KEYSTORE): cannot update a fixed-key install"
  if [ ! -f debug.keystore ]; then
    "$JAVA_HOME/bin/keytool" -genkeypair -keystore debug.keystore -storepass android \
      -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
      -dname "CN=Android Debug,O=MuseDive,C=KR" >/dev/null 2>&1
  fi
  JAVA_OPTS="-Xmx512m" "$BT/apksigner" sign --ks debug.keystore --ks-pass pass:android \
    --key-pass pass:android --out "$OUT" build/aligned.apk
fi

echo "[6/6] verify"
JAVA_OPTS="-Xmx512m" "$BT/apksigner" verify --verbose "$OUT" | sed -n '1,6p'
"$BT/aapt2" dump badging "$OUT" | sed -n '1,8p'
sha256sum "$OUT"
ls -lh "$OUT"
