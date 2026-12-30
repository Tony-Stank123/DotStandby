#!/usr/bin/env bash
# Builds DotStandby with plain Android SDK tools (no Gradle needed).
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-$LOCALAPPDATA/Android/Sdk}"
BT="$SDK/build-tools/36.0.0"
PLAT="$SDK/platforms/android-36/android.jar"
OUT="$HERE/build"
rm -rf "$OUT"; mkdir -p "$OUT/res" "$OUT/gen" "$OUT/classes" "$OUT/dex"

"$BT/aapt2.exe" compile --dir "$HERE/res" -o "$OUT/res/res.zip"
"$BT/aapt2.exe" link -o "$OUT/base.apk" -I "$PLAT" --manifest "$HERE/AndroidManifest.xml" \
  -A "$HERE/assets" --java "$OUT/gen" --custom-package com.dotstandby.app "$OUT/res/res.zip"

find "$HERE/src" "$OUT/gen" -name '*.java' | while read -r f; do cygpath -m "$f"; done > "$OUT/sources.txt"
javac -nowarn -Xlint:-options -source 8 -target 8 -encoding UTF-8 -bootclasspath "$PLAT" \
  -d "$OUT/classes" @"$OUT/sources.txt"

CLASSES=$(cd "$OUT/classes" && find . -name '*.class' | sed 's|^\./||')
(cd "$OUT/classes" && "$BT/d8.bat" --release --min-api 23 --lib "$PLAT" --output "$OUT/dex" $CLASSES)

cp "$OUT/base.apk" "$OUT/unsigned.apk"
python -c "import sys,zipfile; z=zipfile.ZipFile(sys.argv[1],'a',zipfile.ZIP_DEFLATED); z.write(sys.argv[2],'classes.dex'); z.close()" "$(cygpath -w "$OUT/unsigned.apk")" "$(cygpath -w "$OUT/dex/classes.dex")"
"$BT/zipalign.exe" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

KS="$HERE/dotstandby.keystore"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -storepass dotstandby -keypass dotstandby -alias dotstandby \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=DotStandby" >/dev/null 2>&1
fi
"$BT/apksigner.bat" sign --ks "$KS" --ks-pass pass:dotstandby --key-pass pass:dotstandby \
  --out "$HERE/../DotStandby-v4.1.apk" "$OUT/aligned.apk"
echo "Built: $(cd "$HERE/.." && pwd)/DotStandby-v4.1.apk"
