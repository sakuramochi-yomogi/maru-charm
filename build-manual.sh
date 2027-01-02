#!/usr/bin/env bash
# Gradleデーモンが使えない環境向けの手動ビルド(まるガジェット方式)。
# 依存は deps/ に取得済みの AAR/JAR を使う(版固定、sha256はREADME参照)。
# core + media-rtc の2つのAARを展開し、ネイティブ.soとassetsもAPKへ入れる。
set -euo pipefail
cd "$(dirname "$0")"

: "${JAVA_HOME:?JAVA_HOME (JDK 17) を設定してね}"
: "${ANDROID_HOME:?ANDROID_HOME (Android SDK) を設定してね}"
: "${KOTLINC_HOME:?KOTLINC_HOME (Kotlinコンパイラ) を設定してね}"

export PATH="$JAVA_HOME/bin:$PATH"
BT="$ANDROID_HOME/build-tools/35.0.0"
ANDROID_JAR="$ANDROID_HOME/platforms/android-35/android.jar"
WORK="app/build/manual"
OUT="app/build/outputs/apk/debug/app-debug.apk"
PKG="jp.maruclaude.charm"
DEPS="deps"

# 5.2: 日本語ウェイクワード (Vosk) のモデルとAARを用意する
# (モデル本体はGitに入れず、公式配布元から取得してassetsへ配置)
./fetch-vosk-model.sh

rm -rf "$WORK"
mkdir -p "$WORK/gen" "$WORK/classes" "$WORK/dex" "$WORK/aar-core" "$WORK/aar-media" "$WORK/aar-vosk" "$WORK/aar-jna" "$(dirname "$OUT")"

echo "[1/7] aapt2 compile"
"$BT/aapt2" compile --dir app/src/main/res -o "$WORK/res.zip"

echo "[2/7] aapt2 link"
sed "s|<manifest |<manifest package=\"$PKG\" |" \
  app/src/main/AndroidManifest.xml > "$WORK/AndroidManifest.xml"
"$BT/aapt2" link -o "$WORK/base.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$WORK/AndroidManifest.xml" \
  --java "$WORK/gen" \
  --min-sdk-version 33 --target-sdk-version 35 \
  --version-code 75 --version-name 6.15 \
  "$WORK/res.zip"

echo "[3/7] AAR展開 (core + media-rtc + vosk + jna)"
(cd "$WORK/aar-core" && unzip -qo "../../../../$DEPS/core-v0.4.0.aar")
(cd "$WORK/aar-media" && unzip -qo "../../../../$DEPS/media-rtc-v0.4.0.aar")
(cd "$WORK/aar-vosk" && unzip -qo "../../../../$DEPS/vosk-android-0.3.75.aar")
(cd "$WORK/aar-jna" && unzip -qo "../../../../$DEPS/jna-5.18.1.aar")

CP="$ANDROID_JAR:$WORK/classes:$WORK/aar-core/classes.jar:$WORK/aar-media/classes.jar:$WORK/aar-vosk/classes.jar:$WORK/aar-jna/classes.jar:$DEPS/coroutines.jar:$DEPS/coroutines-core.jar:$DEPS/okhttp.jar:$DEPS/okio.jar:$DEPS/gson.jar:$DEPS/bcprov.jar:$DEPS/annotations.jar:$KOTLINC_HOME/lib/kotlin-stdlib.jar"

echo "[4/7] javac (R.java)"
find "$WORK/gen" -name '*.java' > "$WORK/java-sources.txt"
"$JAVA_HOME/bin/javac" -classpath "$ANDROID_JAR" -d "$WORK/classes" @"$WORK/java-sources.txt"

echo "[5/7] kotlinc"
"$KOTLINC_HOME/bin/kotlinc" \
  app/src/main/java/jp/maruclaude/charm/*.kt \
  -classpath "$CP" \
  -jvm-target 17 \
  -d "$WORK/classes"

echo "[6/7] d8"
# shellcheck disable=SC2046
"$BT/d8" --lib "$ANDROID_JAR" --min-api 33 --output "$WORK/dex" \
  $(find "$WORK/classes" -name '*.class') \
  "$WORK/aar-core/classes.jar" \
  "$WORK/aar-media/classes.jar" \
  "$WORK/aar-vosk/classes.jar" \
  "$WORK/aar-jna/classes.jar" \
  "$DEPS/coroutines.jar" "$DEPS/coroutines-core.jar" \
  "$DEPS/okhttp.jar" "$DEPS/okio.jar" "$DEPS/gson.jar" \
  "$DEPS/bcprov.jar" "$DEPS/annotations.jar" \
  "$KOTLINC_HOME/lib/kotlin-stdlib.jar"

cp "$WORK/base.apk" "$WORK/unsigned.apk"
python3 - "$WORK/unsigned.apk" "$WORK" <<'PY'
import os, sys, zipfile
apk, work = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk, "a", zipfile.ZIP_DEFLATED) as z:
    dex_dir = os.path.join(work, "dex")
    for name in sorted(os.listdir(dex_dir)):
        if name.endswith(".dex"):
            z.write(os.path.join(dex_dir, name), name)
    # 両AARのassets(ライセンス等)
    for aar in ("aar-core", "aar-media"):
        assets_dir = os.path.join(work, aar, "assets")
        if os.path.isdir(assets_dir):
            for root, _dirs, files in os.walk(assets_dir):
                for name in files:
                    full = os.path.join(root, name)
                    arc = os.path.relpath(full, os.path.join(work, aar))
                    z.write(full, arc)
    # Hey Muse ウェイクワード (build-wakeword.sh で作る libmaru_wake.so)
    jni_libs = os.path.join("app", "src", "main", "jniLibs")
    if os.path.isdir(jni_libs):
        for root, _dirs, files in os.walk(jni_libs):
            for name in files:
                if name.endswith(".so"):
                    full = os.path.join(root, name)
                    abi = os.path.relpath(root, jni_libs)
                    z.write(full, f"lib/{abi}/{name}",
                            compress_type=zipfile.ZIP_STORED)
    # アプリのassets (5.2: Vosk日本語モデル model-ja/)
    assets_dir = os.path.join("app", "src", "main", "assets")
    if os.path.isdir(assets_dir):
        for root, _dirs, files in os.walk(assets_dir):
            for name in files:
                full = os.path.join(root, name)
                arc = os.path.join("assets", os.path.relpath(full, assets_dir))
                # 6.13: mp4 は無圧縮で入れる (圧縮assetはopenFd不可)
                if name.endswith(".mp4"):
                    z.write(full, arc, compress_type=zipfile.ZIP_STORED)
                else:
                    z.write(full, arc)
    # ネイティブライブラリ(libmuse_opus.so等)。無圧縮で入れる。
    # vosk/jna は arm64-v8a / armeabi-v7a だけ入れる (x86系は不要)
    for aar in ("aar-core", "aar-media", "aar-vosk", "aar-jna"):
        jni_dir = os.path.join(work, aar, "jni")
        if os.path.isdir(jni_dir):
            for root, _dirs, files in os.walk(jni_dir):
                for name in files:
                    if name.endswith(".so"):
                        full = os.path.join(root, name)
                        abi = os.path.relpath(root, jni_dir)
                        if abi not in ("arm64-v8a", "armeabi-v7a"):
                            continue
                        z.write(full, f"lib/{abi}/{name}",
                                compress_type=zipfile.ZIP_STORED)
PY
"$BT/zipalign" -f 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"

echo "[7/7] apksigner (debug key)"
if [ ! -f "debug.keystore" ]; then
  "$JAVA_HOME/bin/keytool" -genkeypair -keystore "debug.keystore" \
    -storepass android -keypass android -alias androiddebugkey \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "debug.keystore" \
  --ks-pass pass:android --key-pass pass:android \
  --out "$OUT" "$WORK/aligned.apk"
echo "done: $OUT"
