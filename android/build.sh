#!/usr/bin/env bash
# Manual build (no Gradle): aapt2 -> javac -> d8 -> zipalign -> apksigner.
# Toolchain: ~/workspace/android-toolchain/{jdk,sdk} (JDK 17 + build-tools 34 + platform 34).
set -euo pipefail
cd "$(dirname "$0")"
TC="${ANDROID_TOOLCHAIN:-$HOME/workspace/android-toolchain}"
export JAVA_HOME="$TC/jdk"
export PATH="$JAVA_HOME/bin:$PATH"
BT="$TC/sdk/build-tools/34.0.0"
ANDROID_JAR="$TC/sdk/platforms/android-34/android.jar"
VERSION_NAME="${VERSION_NAME:-1.0.11}"
VERSION_CODE="${VERSION_CODE:-12}"
OUT="dist/xiaoshuo-app-v${VERSION_NAME}.apk"
rm -rf build && mkdir -p build/compiled build/classes build/dex dist

# 离线保底（v1.0.7）：把当前网页拷进 assets/web/ 打进 APK。
# 网页源位置：$WEB_SRC，或同级 ../xiaoshuo（独立安卓工程），
# 或上级目录本身（仓库内 android/ 子目录构建时网页在仓库根）。
WEB_SRC="${WEB_SRC:-}"
if [ -z "$WEB_SRC" ]; then
  if [ -f ../xiaoshuo/index.html ]; then WEB_SRC=../xiaoshuo;
  elif [ -f ../index.html ]; then WEB_SRC=..;
  fi
fi
if [ -n "$WEB_SRC" ] && [ -f "$WEB_SRC/index.html" ]; then
  mkdir -p app/src/main/assets/web/icons
  cp "$WEB_SRC/index.html" "$WEB_SRC/sw.js" "$WEB_SRC/manifest.webmanifest" \
     "$WEB_SRC/CHANGELOG.md" app/src/main/assets/web/
  cp "$WEB_SRC/icons/icon-192.png" "$WEB_SRC/icons/icon-512.png" \
     app/src/main/assets/web/icons/
  echo "bundled web: $(grep -o 'APP_VERSION = \"[0-9.]*\"' app/src/main/assets/web/index.html | head -1) from $WEB_SRC"
elif [ ! -f app/src/main/assets/web/index.html ]; then
  echo "ERROR: 找不到网页源（设 WEB_SRC 或把网页仓库放在 ../xiaoshuo），离线保底无从打包" >&2
  exit 1
fi

"$BT/aapt2" compile --dir app/src/main/res -o build/compiled/res.zip
"$BT/aapt2" link -o build/unsigned.apk \
  -I "$ANDROID_JAR" \
  --manifest app/src/main/AndroidManifest.xml \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
  --min-sdk-version 26 --target-sdk-version 34 \
  -A app/src/main/assets \
  build/compiled/res.zip

find app/src/main/java -name '*.java' > build/sources.txt
"$JAVA_HOME/bin/javac" -source 8 -target 8 -encoding UTF-8 \
  -classpath "$ANDROID_JAR" -d build/classes @build/sources.txt
"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 --output build/dex \
  $(find build/classes -name '*.class')
cd build && zip -q unsigned.apk -j dex/classes.dex && cd ..

"$BT/zipalign" -f 4 build/unsigned.apk build/aligned.apk
# Signing credentials live in signing/signing.properties (NOT in git).
# shellcheck disable=SC1091
source signing/signing.properties
"$BT/apksigner" sign \
  --ks signing/xiaoshuo.keystore --ks-key-alias "$KEY_ALIAS" \
  --ks-pass "pass:$KEYSTORE_PASSWORD" --key-pass "pass:$KEY_PASSWORD" \
  --out "$OUT" build/aligned.apk
"$BT/apksigner" verify --verbose "$OUT"
"$BT/aapt2" dump badging "$OUT" | head -8
ls -lh "$OUT"
sha256sum "$OUT"
