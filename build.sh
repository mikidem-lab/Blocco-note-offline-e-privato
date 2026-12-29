#!/usr/bin/env bash
# Compila l'APK senza Gradle: javac + aapt2 + d8 + zipalign + apksigner.
# Variabili richieste: JAVA_HOME, ANDROID_SDK_ROOT,
# KEYSTORE_PATH, KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD.
set -euo pipefail

PROJECT="$(cd "$(dirname "$0")" && pwd)"
: "${JAVA_HOME:?Imposta JAVA_HOME}"
: "${ANDROID_SDK_ROOT:?Imposta ANDROID_SDK_ROOT}"
: "${KEYSTORE_PATH:?Imposta KEYSTORE_PATH}"
: "${KEYSTORE_PASSWORD:?Imposta KEYSTORE_PASSWORD}"
: "${KEY_ALIAS:?Imposta KEY_ALIAS}"
: "${KEY_PASSWORD:?Imposta KEY_PASSWORD}"
export PATH="$JAVA_HOME/bin:$PATH"
BT="$ANDROID_SDK_ROOT/build-tools/36.0.0"
ANDROID_JAR="$ANDROID_SDK_ROOT/platforms/android-36/android.jar"
OUT="$PROJECT/build"

rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/gen"

"$BT/aapt2" compile --dir "$PROJECT/app/src/main/res" -o "$OUT/res.zip"
"$BT/aapt2" link -I "$ANDROID_JAR" \
  --manifest "$PROJECT/app/src/main/AndroidManifest.xml" \
  --java "$OUT/gen" -o "$OUT/app-unsigned.apk" "$OUT/res.zip"

find "$PROJECT/app/src/main/java" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
javac -encoding UTF-8 -source 8 -target 8 \
  -classpath "$ANDROID_JAR" -d "$OUT/classes" @"$OUT/sources.txt"

"$BT/d8" --release --lib "$ANDROID_JAR" --min-api 26 \
  --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')
(cd "$OUT/dex" && zip -q "$OUT/app-unsigned.apk" classes.dex)

"$BT/zipalign" -f 4 "$OUT/app-unsigned.apk" "$OUT/app-aligned.apk"
"$BT/apksigner" sign --ks "$KEYSTORE_PATH" \
  --ks-pass "pass:$KEYSTORE_PASSWORD" \
  --key-pass "pass:$KEY_PASSWORD" --ks-key-alias "$KEY_ALIAS" \
  --out "$OUT/blocco-note-offline.apk" "$OUT/app-aligned.apk"
"$BT/apksigner" verify --verbose "$OUT/blocco-note-offline.apk"
ls -lh "$OUT/blocco-note-offline.apk"
