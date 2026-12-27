#!/bin/bash
# Compila EnviaTV para Mac Intel y Apple Silicon (macOS 13 o posterior).
# Resultado: build/EnviaTV.app y build/EnviaTV.zip
set -euo pipefail
cd "$(dirname "$0")"
OUT="${BUILD_DIR:-build}"
APP="$OUT/EnviaTV.app"
mkdir -p "$OUT"
rm -rf "$APP" "$OUT/EnviaTV.zip"
mkdir -p "$APP/Contents/MacOS"

SDKROOT="$(xcrun --sdk macosx --show-sdk-path)"
SWIFTC="$(xcrun --find swiftc)"
export SDKROOT

pids=()
for arch in x86_64 arm64; do
  "$SWIFTC" -O -parse-as-library -swift-version 5 -target "$arch-apple-macosx13.0" \
    -module-cache-path "$OUT/cache-$arch" Sources/*.swift -o "$OUT/EnviaTV-$arch" &
  pids+=($!)
done
for pid in "${pids[@]}"; do wait "$pid"; done

lipo -create "$OUT/EnviaTV-x86_64" "$OUT/EnviaTV-arm64" -output "$APP/Contents/MacOS/EnviaTV"
cp Info.plist "$APP/Contents/Info.plist"
codesign --force --sign - "$APP"
codesign --verify --strict "$APP"
ditto -c -k --keepParent "$APP" "$OUT/EnviaTV.zip"
echo "Listo: $OUT/EnviaTV.zip"
