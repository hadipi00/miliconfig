#!/usr/bin/env bash
# Build the MiliConfig Android debug APK with the proven manual pipeline
# (aapt2 + javac + d8 + zipalign + apksigner) — no Gradle daemon needed.
# Adapted from the jasaz build pipeline; sources compile identically under
# Gradle/Android Studio (android/ carries the full Gradle project files).
#
# Optional env: API_BASE — replaces the API_BASE_DEFAULT placeholder in a
# TEMP COPY of the sources inside OUT (the committed source is never modified).
set -euo pipefail

JDK=/home/z/my-project/.tools/jdk-17
SDK=/home/z/my-project/.tools/android-sdk
BTDIR=$SDK/build-tools/34.0.0
AJAR=$SDK/platforms/android-34/android.jar
export PATH="$JDK/bin:$PATH"

SRC=/home/z/my-project/MiliConfig/android/app/src/main
PROJ=/home/z/my-project/MiliConfig/release-out
OUT=$PROJ/android-build   # intermediates — wiped on every run
VER=${VER:-1.0.9}
VCODE=${VCODE:-10}
FINAL=/home/z/my-project/MiliConfig/release-out/MiliConfig-$VER-debug.apk
PKG=ir.miliconfig.app

KS=$PROJ/keystore/miliconfig.jks
KSPF=$PROJ/keystore/pass

LIBS=/home/z/my-project/MiliConfig/android/libs
WK_AAR="$LIBS/webkit-1.11.0.aar"
CORE_AAR="$LIBS/core-1.1.0.aar"
ANN_JAR="$LIBS/annotation-1.2.0.jar"
for f in "$WK_AAR" "$CORE_AAR" "$ANN_JAR"; do
  [ -f "$f" ] || { echo "missing vendored lib: $f"; exit 1; }
done

echo "== keystore (one-time) =="
mkdir -p "$(dirname "$KS")"
if [ ! -f "$KS" ]; then
  KSP=$(python3 -c "import secrets;print(secrets.token_urlsafe(24))")
  printf '%s\n' "$KSP" > "$KSPF"
  chmod 600 "$KSPF"
  keytool -genkeypair -keystore "$KS" -alias miliconfig -keyalg RSA -keysize 2048 \
    -validity 10950 -storepass "$KSP" -keypass "$KSP" \
    -dname "CN=MiliConfig, O=MiliConfig, C=IR" >/dev/null 2>&1
  echo "keystore created: $KS"
else
  KSP=$(cat "$KSPF")
fi

rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex" "$OUT/classpath" "$OUT/srcgen"

echo "== vendored lib classes (aar -> classes.jar) =="
unzip -oq "$WK_AAR"   classes.jar -d "$OUT/wk"    && mv "$OUT/wk/classes.jar"    "$OUT/classpath/webkit.jar"
unzip -oq "$CORE_AAR" classes.jar -d "$OUT/corex" && mv "$OUT/corex/classes.jar" "$OUT/classpath/core.jar"
if unzip -l "$ANN_JAR" 2>/dev/null | grep -q classes.jar; then
  unzip -oq "$ANN_JAR" classes.jar -d "$OUT/annx" && mv "$OUT/annx/classes.jar" "$OUT/classpath/annotation.jar"
else
  cp "$ANN_JAR" "$OUT/classpath/annotation.jar"
fi
CP="$AJAR:$OUT/classpath/webkit.jar:$OUT/classpath/core.jar:$OUT/classpath/annotation.jar"

echo "== source copy (API_BASE replacement target) =="
cp -r "$SRC/java" "$OUT/srcgen/java"
if [ -n "${API_BASE:-}" ]; then
  sed -i "s#https://miliconfig-api.NOT-SET-YET.workers.dev#${API_BASE}#g" \
    "$OUT/srcgen/java/ir/miliconfig/app/Constants.java"
  echo "API_BASE injected: $API_BASE (temp copy only — committed source untouched)"
fi

echo "== aapt2 compile =="
"$BTDIR/aapt2" compile --dir "$SRC/res" -o "$OUT/res.zip"

echo "== manifest (inject package for manual build) =="
sed 's#<manifest xmlns:android="http://schemas.android.com/apk/res/android">#<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="'"$PKG"'">#' \
  "$SRC/AndroidManifest.xml" > "$OUT/AndroidManifest.xml"

echo "== aapt2 link =="
"$BTDIR/aapt2" link -o "$OUT/base.apk" -I "$AJAR" \
  --manifest "$OUT/AndroidManifest.xml" \
  -R "$OUT/res.zip" \
  --java "$OUT/gen" \
  -A "$SRC/assets" \
  --min-sdk-version 26 --target-sdk-version 34 \
  --version-code "$VCODE" --version-name "$VER" \
  --auto-add-overlay

echo "== javac (--release 11) =="
find "$OUT/gen" "$OUT/srcgen/java" -name '*.java' > "$OUT/sources.txt"
javac --release 11 -encoding UTF-8 -Xlint:-options \
  -classpath "$CP" -d "$OUT/classes" @"$OUT/sources.txt"

echo "== d8 (dex, incl. vendored webkit/core/annotation) =="
"$BTDIR/d8" --release --min-api 26 --lib "$AJAR" \
  --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class') \
  "$OUT/classpath/webkit.jar" "$OUT/classpath/core.jar" "$OUT/classpath/annotation.jar"

echo "== package (assets/, res/, resources.arsc, classes.dex, AndroidManifest.xml) =="
unzip -q "$OUT/base.apk" -d "$OUT/apk"
PKG_FILE="$OUT/pkg.apk"
rm -f "$PKG_FILE"
(
  cd "$OUT/apk"
  zip -q -X "$PKG_FILE" AndroidManifest.xml
  [ -d res ]    && zip -q -X -r "$PKG_FILE" res
  [ -d assets ] && zip -q -X -r "$PKG_FILE" assets
  # resources.arsc MUST be stored uncompressed (required for targetSdk 30+)
  [ -f resources.arsc ] && zip -q -X -0 "$PKG_FILE" resources.arsc
)
(cd "$OUT/dex" && zip -q -X -j "$PKG_FILE" classes.dex)

echo "== zipalign =="
"$BTDIR/zipalign" -f 4 "$PKG_FILE" "$OUT/aligned.apk"

echo "== sign =="
"$BTDIR/apksigner" sign \
  --ks "$KS" --ks-pass "pass:$KSP" --ks-key-alias miliconfig \
  --out "$FINAL" "$OUT/aligned.apk"

echo "== verify =="
"$BTDIR/apksigner" verify --print-certs "$FINAL" | head -4
"$BTDIR/aapt" dump badging "$FINAL" | head -5

echo "== artifact =="
ls -la "$FINAL"
sha256sum "$FINAL"
echo "APK BUILD OK: $FINAL"
