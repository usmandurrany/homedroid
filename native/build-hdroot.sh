#!/usr/bin/env bash
# Cross-compiles the root-mode launcher (native/hdroot/hdroot.c) into
# app/src/main/jniLibs/<abi>/libhdroot.so. It is a plain executable named like a library so
# Android extracts it to nativeLibraryDir, where it may be executed. See RootMode.kt.
set -euo pipefail

API=26
here="$(cd "$(dirname "$0")" && pwd)"
out="$(dirname "$here")/app/src/main/jniLibs"

ndk="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [[ -z "$ndk" ]]; then
  sdk="${ANDROID_HOME:-$HOME/Android/Sdk}"
  ndk="$(ls -d "$sdk"/ndk/* 2>/dev/null | sort -V | tail -1 || true)"
fi
[[ -d "$ndk" ]] || { echo "Android NDK not found; set ANDROID_NDK_HOME" >&2; exit 1; }
tc="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"

if (($#)); then abis=("$@"); else abis=(arm64-v8a armeabi-v7a x86_64); fi

for abi in "${abis[@]}"; do
  case $abi in
    arm64-v8a)   triple=aarch64-linux-android ;;
    armeabi-v7a) triple=armv7a-linux-androideabi ;;
    x86_64)      triple=x86_64-linux-android ;;
    *) echo "unsupported ABI: $abi" >&2; exit 1 ;;
  esac
  echo "==> hdroot ($abi)"
  mkdir -p "$out/$abi"
  "$tc/$triple$API-clang" -O2 -Wall -Wextra -Werror -fPIE -pie \
    -Wl,-z,max-page-size=16384 \
    -o "$out/$abi/libhdroot.so" "$here/hdroot/hdroot.c"
  "$tc/llvm-strip" "$out/$abi/libhdroot.so"
done
