#!/usr/bin/env bash
# 不依赖 Gradle 的最小构建：aapt2 → javac → d8 → zipalign → apksigner。
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
SDK=${ANDROID_SDK:-$HOME/.local/opt/android-sdk}
BT=$SDK/build-tools/36.0.0
PLATFORM=$SDK/platforms/android-36/android.jar
JAVA_HOME=${JAVA_HOME:-$HOME/.local/opt/jdk-21}
export PATH=$JAVA_HOME/bin:$PATH

APP=$HERE/app
OUT=$HERE/build
KEYSTORE=${WATCH_VIDEO_KEYSTORE:-$HOME/.local/share/watch-video/release.keystore}
MIN_SDK=33
TARGET_SDK=36
VERSION_CODE=${VERSION_CODE:-1}
VERSION_NAME=${VERSION_NAME:-1.0}

rm -rf "$OUT"
mkdir -p "$OUT/res" "$OUT/gen" "$OUT/classes" "$OUT/dex"

"$BT/aapt2" compile --dir "$APP/res" -o "$OUT/res/res.zip"
"$BT/aapt2" link -o "$OUT/unsigned.apk" -I "$PLATFORM" \
  --manifest "$APP/AndroidManifest.xml" \
  --min-sdk-version "$MIN_SDK" --target-sdk-version "$TARGET_SDK" \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
  --java "$OUT/gen" "$OUT/res/res.zip"

find "$APP/src" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
javac --release 17 -encoding UTF-8 -Xlint:all,-options -Werror \
  -classpath "$PLATFORM" -d "$OUT/classes" @"$OUT/sources.txt"

"$BT/d8" --release --min-api "$MIN_SDK" --lib "$PLATFORM" --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class')
(cd "$OUT/dex" && zip -q -j "$OUT/unsigned.apk" classes.dex)

"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

if [ ! -f "$KEYSTORE" ]; then
  mkdir -p "$(dirname "$KEYSTORE")"
  chmod 700 "$(dirname "$KEYSTORE")"
  keytool -genkeypair -keystore "$KEYSTORE" -storepass:env WATCH_VIDEO_STOREPASS \
    -alias watchvideo -keyalg RSA -keysize 3072 -validity 36500 \
    -dname "CN=Frank Watch Video" >/dev/null 2>&1 || {
      echo "无法生成签名密钥：请先设置 WATCH_VIDEO_STOREPASS" >&2; exit 1; }
  chmod 600 "$KEYSTORE"
fi
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-key-alias watchvideo \
  --ks-pass env:WATCH_VIDEO_STOREPASS --out "$OUT/watch-video.apk" "$OUT/aligned.apk"
"$BT/apksigner" verify "$OUT/watch-video.apk"
echo "已生成: $OUT/watch-video.apk"
