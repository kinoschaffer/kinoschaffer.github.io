#!/usr/bin/env bash
# Compila Mi Producción en un APK firmado, sin Gradle (aapt2 + javac + d8 + apksigner).
# Uso: KEYSTORE=... KS_PASS=... ./build.sh
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
WWW="$HERE/../www"
SDK="${ANDROID_HOME:-/root/android-sdk}"
BT="$SDK/build-tools/35.0.0"
PLAT="$SDK/platforms/android-35/android.jar"
OUT="$HERE/build"
KEYSTORE="${KEYSTORE:?falta KEYSTORE}"
KS_PASS="${KS_PASS:?falta KS_PASS}"
KS_ALIAS="${KS_ALIAS:-miproduccion}"
APK_NAME="${APK_NAME:-mi-produccion.apk}"

rm -rf "$OUT"; mkdir -p "$OUT"/{res,gen,classes,dex,assets/www,src}

# Ícono desde icon-512.png
cp -r "$HERE/res/." "$OUT/res/"
for d in mdpi:48 hdpi:72 xhdpi:96 xxhdpi:144 xxxhdpi:192; do
  mkdir -p "$OUT/res/mipmap-${d%%:*}"
  convert "$WWW/icon-512.png" -resize "${d##*:}x${d##*:}" "PNG32:$OUT/res/mipmap-${d%%:*}/ic_launcher.png"
done

# Colores de barras desde theme_color del manifest
THEME=$(python3 -I -c 'import json,sys;print(json.load(open(sys.argv[1])).get("theme_color","#ffffff"))' "$WWW/manifest.webmanifest" 2>/dev/null || echo "#ffffff")
LIGHT=$(python3 -I -c 'import sys;h=sys.argv[1].lstrip("#");h=h if len(h)==6 else "".join(c*2 for c in h[:3]);r,g,b=(int(h[i:i+2],16) for i in (0,2,4));print("true" if 0.299*r+0.587*g+0.114*b>150 else "false")' "$THEME")
cp -r "$HERE/src/." "$OUT/src/"
cat > "$OUT/src/com/kinoschaffer/miproduccion/BuildConfigColors.java" <<J
package com.kinoschaffer.miproduccion;
final class BuildConfigColors {
    static final String BAR = "$THEME";
    static final boolean LIGHT_BARS = $LIGHT;
}
J

cp -r "$WWW/." "$OUT/assets/www/"
cp "$HERE/assets/android_bridge.js" "$OUT/assets/"

"$BT/aapt2" compile --dir "$OUT/res" -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/base.apk" -I "$PLAT" --manifest "$HERE/AndroidManifest.xml" \
  -A "$OUT/assets" --java "$OUT/gen" "$OUT/res.zip" --auto-add-overlay -0 json -0 webmanifest
javac -nowarn --release 11 -classpath "$PLAT" -d "$OUT/classes" \
  $(find "$OUT/src" "$OUT/gen" -name '*.java')
"$BT/d8" --release --min-api 24 --lib "$PLAT" --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')
cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q -j "$OUT/unsigned.apk" classes.dex)
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-key-alias "$KS_ALIAS" --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
  --out "$OUT/$APK_NAME" "$OUT/aligned.apk"
"$BT/apksigner" verify --print-certs "$OUT/$APK_NAME" | head -3
echo "APK: $OUT/$APK_NAME"
