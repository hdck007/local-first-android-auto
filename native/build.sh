#!/bin/bash
# Builds app/src/main/jniLibs/arm64-v8a/libneedle_jni.so from needle_jni.c and
# the official Cactus engine (native/cactus/libcactus.a, from
# `cactus download android-arm64`). Needs an Android NDK (r27+):
#   ANDROID_NDK_HOME=/path/to/android-ndk-r27d native/build.sh
set -euo pipefail
cd "$(dirname "$0")"
NDK="${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME}"
TC="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin"
[ -d "$TC" ] || TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
OUT=../app/src/main/jniLibs/arm64-v8a
mkdir -p "$OUT"
"$TC/aarch64-linux-android30-clang++" -shared -fPIC -O2 \
  -o "$OUT/libneedle_jni.so" \
  -x c needle_jni.c -x none \
  -Wl,--whole-archive cactus/libcactus.a -Wl,--no-whole-archive \
  -static-libstdc++ -llog -lm -ldl \
  -Wl,--gc-sections -Wl,-z,max-page-size=16384 -s
ls -la "$OUT/libneedle_jni.so"
