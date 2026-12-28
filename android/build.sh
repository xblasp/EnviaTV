#!/bin/bash
# Compila EnviaTV para Android 8 o posterior, sin Gradle ni librerías externas.
# Necesita el SDK de Android (platform 34 y build-tools 36) y un JDK.
# Resultado: build/android/EnviaTV.apk
set -euo pipefail
cd "$(dirname "$0")"
SDK="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"
TOOLS="$SDK/build-tools/36.0.0"
JAR="$SDK/platforms/android-34/android.jar"
export JAVA_HOME="${JAVA_HOME:-/Library/Java/JavaVirtualMachines/temurin-25.jdk/Contents/Home}"
export PATH="$JAVA_HOME/bin:$PATH"
OUT="${BUILD_DIR:-../build}/android"
# Clave de pruebas estándar de Android. Las actualizaciones deben usar siempre la misma.
KEY="${KEYSTORE:-$HOME/.android/debug.keystore}"

rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex"
"$TOOLS/aapt2" compile --dir res -o "$OUT/res.zip"
"$TOOLS/aapt2" link -I "$JAR" --manifest AndroidManifest.xml --java "$OUT/gen" \
  --min-sdk-version 26 --target-sdk-version 34 --version-code 2 --version-name 0.2.0 \
  -o "$OUT/base.apk" "$OUT/res.zip"
javac -nowarn -Xlint:-options -encoding UTF-8 -source 8 -target 8 \
  -bootclasspath "$JAR:$TOOLS/core-lambda-stubs.jar" -d "$OUT/classes" \
  $(find src "$OUT/gen" -name '*.java')
find "$OUT/classes" -name '*.class' -print0 | xargs -0 "$TOOLS/d8" --release --min-api 26 --lib "$JAR" --output "$OUT/dex"
(cd "$OUT/dex" && zip -q ../base.apk classes.dex)
"$TOOLS/zipalign" -f 4 "$OUT/base.apk" "$OUT/aligned.apk"
"$TOOLS/apksigner" sign --ks "$KEY" --ks-pass "pass:${KEYSTORE_PASS:-android}" --out "$OUT/EnviaTV.apk" "$OUT/aligned.apk"
"$TOOLS/apksigner" verify --min-sdk-version 26 "$OUT/EnviaTV.apk"
echo "Listo: $OUT/EnviaTV.apk"
