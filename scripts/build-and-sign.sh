#!/usr/bin/env bash
# Build LongMaoTrans debug APK, align to 16 KB page size and re-sign with the dev keystore.
# Requirements: JDK 17+ (JAVA_HOME), Android SDK (ANDROID_HOME or ANDROID_SDK_ROOT).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

if [ -z "${JAVA_HOME:-}" ]; then
  echo "ERROR: JAVA_HOME is not set (need JDK 17+)" >&2
  exit 1
fi

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK" ]; then
  echo "ERROR: ANDROID_HOME / ANDROID_SDK_ROOT is not set" >&2
  exit 1
fi

BT="$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1 || true)"
if [ -z "$BT" ] || [ ! -d "$BT" ]; then
  echo "ERROR: Android build-tools not found under $SDK/build-tools" >&2
  exit 1
fi
ZIPALIGN=""
for cand in "$BT/zipalign" "$BT/zipalign.exe"; do
  if [ -f "$cand" ]; then ZIPALIGN="$cand"; break; fi
done
APKSIGNER=""
for cand in "$BT/apksigner" "$BT/apksigner.bat"; do
  if [ -f "$cand" ]; then APKSIGNER="$cand"; break; fi
done
if [ -z "$ZIPALIGN" ] || [ -z "$APKSIGNER" ]; then
  echo "ERROR: zipalign/apksigner not found in $BT" >&2
  exit 1
fi

if [ ! -f local.properties ]; then
  printf 'sdk.dir=%s\n' "$(printf '%s' "$SDK" | sed 's#\\#/#g')" > local.properties
  echo "created local.properties -> $SDK"
fi

if [ -x ./gradlew ]; then
  ./gradlew --no-daemon --console=plain assembleDebug
else
  gradle --no-daemon --console=plain assembleDebug
fi

ver_prop() { grep -m1 "^$1=" version.properties | cut -d= -f2- | tr -d '\r'; }
VER="$(ver_prop versionName)"
mkdir -p dist

SRC="app/build/outputs/apk/debug/app-debug.apk"
TMP="dist/.longmao-align.tmp.apk"
OUT="dist/LongMaoTrans-${VER}-debug.apk"
"$ZIPALIGN" -f -P 16 4 "$SRC" "$TMP"
"$APKSIGNER" sign \
  --ks keystore/debug.keystore \
  --ks-pass pass:android \
  --key-pass pass:android \
  --ks-key-alias androiddebugkey \
  --out "$OUT" "$TMP"
rm -f "$TMP" 2>/dev/null || true
"$ZIPALIGN" -c -P 16 4 "$OUT"
echo "OK: $OUT ($(du -h "$OUT" | cut -f1))"
