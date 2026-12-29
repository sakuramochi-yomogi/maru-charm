#!/usr/bin/env bash
# まるチャーム 5.2: 日本語ウェイクワード (Vosk) のモデルと手動ビルド用
# AAR を公式配布元から取得する。モデル本体 (約48MB) と AAR は Git に
# 直接入れず (.gitignore 対象)、ビルド時 (手動 / CI) にここで用意する。
#
# - vosk-model-small-ja-0.22 (Apache-2.0)
#   https://alphacephei.com/vosk/models/vosk-model-small-ja-0.22.zip
# - com.alphacephei:vosk-android:0.3.75 (Apache-2.0, Maven Central)
# - net.java.dev.jna:jna:5.18.1 (vosk-android の依存, Maven Central)
# すべて SHA-256 を検証してから使う。
set -euo pipefail
cd "$(dirname "$0")"

MODEL_NAME="vosk-model-small-ja-0.22"
MODEL_ZIP_SHA256="efa092d280153a77615e9e0c7d7283e93e600de3d19d3bec686c57ef19d52eac"
MODEL_DIR="app/src/main/assets/model-ja"
# StorageService.sync が再コピー要否を判定する uuid ファイルの中身
MODEL_UUID="$MODEL_NAME+$MODEL_ZIP_SHA256"
CACHE="${XDG_CACHE_HOME:-$HOME/.cache}/maru-charm-vosk"
mkdir -p "$CACHE" deps

fetch() { # url dest sha256
    local url="$1" dest="$2" sha="$3"
    if [[ -f $dest ]] && [[ $(sha256sum -- "$dest" | awk '{print $1}') == "$sha" ]]; then
        return
    fi
    echo "Downloading $url"
    curl -fsSL --retry 3 -o "$dest.part" "$url"
    local actual
    actual=$(sha256sum -- "$dest.part" | awk '{print $1}')
    if [[ $actual != "$sha" ]]; then
        echo "$dest doesn't match its SHA-256 (got $actual)" >&2
        rm -f -- "$dest.part"
        exit 1
    fi
    mv -- "$dest.part" "$dest"
}

# 手動ビルド用 AAR (Gradle ビルドでは Maven Central から取得される)
fetch "https://repo1.maven.org/maven2/com/alphacephei/vosk-android/0.3.75/vosk-android-0.3.75.aar" \
    "deps/vosk-android-0.3.75.aar" \
    "ab2f8b91ac8051561aa325546b35fed9a68b36b8121bac5c6fb927525c4adfad"
fetch "https://repo1.maven.org/maven2/net/java/dev/jna/jna/5.18.1/jna-5.18.1.aar" \
    "deps/jna-5.18.1.aar" \
    "7f053e3ec99e14dd71259c82c1c8a02738d64a13c31226b2acc170f3060951e0"

# モデル本体: assets/model-ja/ へ展開 (uuid が一致すれば何もしない)
if [[ -f $MODEL_DIR/uuid ]] && [[ $(cat "$MODEL_DIR/uuid") == "$MODEL_UUID" ]]; then
    echo "Vosk model already in $MODEL_DIR"
    exit 0
fi
fetch "https://alphacephei.com/vosk/models/$MODEL_NAME.zip" \
    "$CACHE/$MODEL_NAME.zip" "$MODEL_ZIP_SHA256"
rm -rf -- "$MODEL_DIR"
mkdir -p "$MODEL_DIR"
unzip -qo "$CACHE/$MODEL_NAME.zip" -d "$CACHE/extract"
# zip 内のトップフォルダ (vosk-model-small-ja-0.22/) を剥がして配置する
cp -a "$CACHE/extract/$MODEL_NAME/." "$MODEL_DIR/"
rm -rf -- "$CACHE/extract"
printf '%s' "$MODEL_UUID" > "$MODEL_DIR/uuid"
echo "Vosk model ready: $MODEL_DIR"
