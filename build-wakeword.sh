#!/usr/bin/env bash
# まるチャーム 2.5: 公式 muse-gadget-sdk の Hey Muse ウェイクワード
# ランナーを Android (arm64-v8a / armeabi-v7a) 向けにビルドし、
# app/src/main/jniLibs/<abi>/libmaru_wake.so を作る。
#
# 中身は公式 Linux 版 (linux/wakeword/build.sh) と同じ部品:
#   esp32/components/muse_wakeword の ww_runner_espnn.cpp / ww_frontend.c /
#   ww_detector.c / models/hey_muse.pte (Apache-2.0) を、同じ版固定の
#   ESP Component Registry アーカイブ (ExecuTorch / esp-nn /
#   esp-micro-speech-features) と一緒に NDK clang でコンパイルし、
#   app/src/main/cpp/wake_jni.c の JNI ブリッジを足したもの。
#
# 必要なもの: Android NDK (NDK_HOME)、公式SDKのチェックアウト
# (MUSE_GADGET_SDK、既定は ../muse-gadget-sdk)、curl/unzip/sha256sum。
# アーカイブは ~/.cache/maru-charm-wakeword に版固定+SHA-256検証で置く。
set -euo pipefail
cd "$(dirname "$0")"

SDK="${MUSE_GADGET_SDK:-../muse-gadget-sdk}"
WW="$SDK/esp32/components/muse_wakeword"
NDK="${NDK_HOME:-$HOME/workspace/tools/android-ndk-r27c}"
BIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
CACHE="${XDG_CACHE_HOME:-$HOME/.cache}/maru-charm-wakeword"
mkdir -p "$CACHE/archives"

# name|version|archive|sha256 (公式 linux/wakeword/build.sh のピンと同じ)
ARCHIVES=(
  "pytorch/executorch|1.6.0-dev.20261112|pytorch__executorch-v1.6.0-dev.20261112.zip|7885747a7a47fe81b72f52b52884c122439a3304b117d0774dc05af3e03ba312"
  "espressif/esp-nn|1.5.0|espressif__esp-nn-v1.5.0.zip|50bdc2b89b54c1fae5d308a5961bb7a261453bbcc4e384ff1c696dea7514e1ce"
  "esphome/esp-micro-speech-features|1.2.3|esphome__esp-micro-speech-features-v1.2.3.zip|052a8f32e7a82f49593bfdc067638a8cee6542443726d1a7e5b01b3bd9d67eac"
)
REGISTRY="https://components-file.espressif.com/components"

WORK=$(mktemp -d)
trap 'rm -rf -- "$WORK"' EXIT
SRC="$WORK/src"
mkdir -p "$SRC"
for entry in "${ARCHIVES[@]}"; do
    IFS='|' read -r name version file sha <<<"$entry"
    archive="$CACHE/archives/$file"
    if [[ ! -f $archive ]]; then
        echo "Downloading $name $version"
        curl -fsSL --retry 3 -o "$archive.part" "$REGISTRY/$name/$version/$file"
        mv -- "$archive.part" "$archive"
    fi
    actual=$(sha256sum -- "$archive" | awk '{print $1}')
    if [[ $actual != "$sha" ]]; then
        echo "$file doesn't match its SHA-256 (got $actual)" >&2
        exit 1
    fi
    dir="$SRC/${name#*/}"
    mkdir -p "$dir"
    unzip -q -o "$archive" -d "$dir"
done

ET="$SRC/executorch"
NN="$SRC/esp-nn"
MF="$SRC/esp-micro-speech-features"

mapfile -t et_core < <(sed -n '/^set(ET_CORE_SRCS/,/^)/p' "$ET/et_generated.cmake" | grep -o '"src/[^"]*"' | tr -d '"')
mapfile -t et_espnn < <(sed -n '/^set(ET_ESPNN_SRCS/,/^)/p' "$ET/et_generated.cmake" | grep -o '"src/[^"]*"' | tr -d '"')
(( ${#et_core[@]} > 10 && ${#et_espnn[@]} == 3 )) || { echo "unexpected ExecuTorch source lists" >&2; exit 1; }

build_abi() {
    local abi="$1" triple="$2"
    local CC="$BIN/${triple}33-clang"
    local CXX="$BIN/${triple}33-clang++"
    local OBJ="$WORK/obj-$abi"
    mkdir -p "$OBJ"
    local COMMON=(-O2 -fPIC -ffunction-sections -fdata-sections -DNDEBUG -w)
    local ETDEF=(-DC10_USING_CUSTOM_GENERATED_MACROS -DET_USE_BUILTIN_FUNCTION_NAME=0
                 -DFLATBUFFERS_MAX_ALIGNMENT=1024 -DET_ENABLE_PROGRAM_VERIFICATION=1
                 -DET_LOG_ENABLED=0 -DET_MIN_LOG_LEVEL=Error)
    local CXXONLY=(-std=c++17 -fno-exceptions -fno-rtti -fno-threadsafe-statics)
    local INC_ET=(-I"$ET/include" -I"$ET/priv_include")
    local INC_NN=(-I"$NN/include" -I"$NN/src/common")
    local INC_MF=(-I"$MF/include")

    local pids=() failed=0
    compile() {
        local lang=$1 src=$2; shift 2
        local obj="$OBJ/$(printf '%s' "$src" | sha256sum | cut -c1-12)-$(basename "$src").o"
        if [[ $lang == c++ ]]; then
            "$CXX" "${COMMON[@]}" "${CXXONLY[@]}" "$@" -c "$src" -o "$obj"
        else
            "$CC" "${COMMON[@]}" -std=c11 "$@" -c "$src" -o "$obj"
        fi
    }
    add() {
        compile "$@" &
        pids+=("$!")
        if (( ${#pids[@]} >= $(nproc 2>/dev/null || echo 2) )); then
            wait "${pids[0]}" || failed=1
            pids=("${pids[@]:1}")
        fi
    }
    local f
    for f in "${et_core[@]}" "${et_espnn[@]}"; do
        add c++ "$ET/$f" -I"$WW/host" "${INC_ET[@]}" "${INC_NN[@]}" "${ETDEF[@]}"
    done
    add c++ "$WW/host/et_pal.cpp" "${INC_ET[@]}" "${ETDEF[@]}"
    for f in "$NN"/src/*/*_ansi.c "$NN"/src/convolution/esp_nn_conv_opt.c \
             "$NN"/src/convolution/esp_nn_depthwise_conv_opt.c \
             "$NN"/src/softmax/esp_nn_softmax_opt.c \
             "$NN"/src/common/esp_nn_multicore.c; do
        add cc "$f" -I"$WW/host" "${INC_NN[@]}" -DCONFIG_NN_OPTIMIZED=1
    done
    for f in "$MF"/src/*.c; do
        add cc "$f" "${INC_MF[@]}" -I"$MF/src"
    done
    add cc "$WW/ww_frontend.c" -I"$WW" -I"$WW/include" "${INC_MF[@]}" -ffp-contract=off
    add cc "$WW/ww_detector.c" -I"$WW" -I"$WW/include"
    add c++ "$WW/ww_runner_espnn.cpp" -I"$WW" -I"$WW/include" "${INC_ET[@]}" "${ETDEF[@]}"
    add cc "app/src/main/cpp/wake_jni.c" -I"$WW/include"
    local pte="$WW/models/hey_muse.pte"
    sed -e "s|@HEY_MUSE_PTE_PATH@|$pte|" -e "s|@HEY_MUSE_PTE_LEN@|$(stat -c %s "$pte")|" \
        "$WW/hey_muse_pte.S.in" > "$OBJ/hey_muse_pte.S"
    add cc "$OBJ/hey_muse_pte.S"
    local pid
    for pid in "${pids[@]}"; do
        wait "$pid" || failed=1
    done
    (( ! failed )) || { echo "compilation failed ($abi)" >&2; exit 1; }

    local out="app/src/main/jniLibs/$abi/libmaru_wake.so"
    mkdir -p "$(dirname "$out")"
    # 2.5: libc++ を静的リンクする。共有STLのままだと libc++_shared.so が
    # NEEDED に入り、APKに同梱していないため実機で UnsatisfiedLinkError に
    # なった (2.4)。16KBページ端末向けに max-page-size も合わせる。
    "$CXX" -shared -o "$out.part" "$OBJ"/*.o \
        -static-libstdc++ \
        -Wl,--gc-sections -Wl,-O1 -Wl,-z,defs -Wl,-z,noexecstack \
        -Wl,-z,relro,-z,now -Wl,-z,max-page-size=16384 \
        -Wl,-soname,libmaru_wake.so -lm -llog
    "$BIN/llvm-strip" --strip-unneeded "$out.part"
    mv -- "$out.part" "$out"
    echo "Built $out ($(stat -c %s "$out") bytes)"
}

build_abi arm64-v8a aarch64-linux-android
build_abi armeabi-v7a armv7a-linux-androideabi
