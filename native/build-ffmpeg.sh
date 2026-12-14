#!/usr/bin/env bash
# Cross-compiles an Android-native (bionic) FFmpeg with MediaCodec into
# app/src/main/jniLibs/<abi>/libffmpeg.so, for hardware-accelerated transcoding.
#
# Alpine's FFmpeg can't use MediaCodec: it's only reachable through Android's own libraries
# (libmediandk) and binder. This build links against them; the app's ffmpeg shim runs it for
# hardware encodes and uses Alpine's FFmpeg for everything else.
#
# Vulkan is on for GPU filters (scale_vulkan; see FfmpegShim.kt). FFmpeg compiles their shaders at
# build time, which needs glslangValidator on the build machine (Ubuntu: apt install
# glslang-tools) and newer Vulkan headers than the NDK's, pinned here like build-llama.sh.
# At run time FFmpeg loads the phone's libvulkan.so itself; a phone without a usable Vulkan 1.3
# driver fails the shim's one-time test and keeps CPU filters.
set -euo pipefail

FFMPEG_VERSION="${FFMPEG_VERSION:-9.0.2}"
FFMPEG_SHA256="${FFMPEG_SHA256:-8c3850283eb25fa026482078a04051e0be17347b09ef81a0849bec15a96e002e}"
API=26
VULKAN_HEADERS=(vulkan-sdk-1.4.363.0 6802bb4733b63ed5efd3adb308a6c885ef180ea1)
SPIRV_HEADERS=(vulkan-sdk-1.4.363.0 496543121ce6419f23d6fa5d7194ba66c36212d2)

here="$(cd "$(dirname "$0")" && pwd)"
work="$here/.work"
out="$(dirname "$here")/app/src/main/jniLibs"

ndk="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [[ -z "$ndk" ]]; then
  sdk="${ANDROID_HOME:-$HOME/Android/Sdk}"
  ndk="$(ls -d "$sdk"/ndk/* 2>/dev/null | sort -V | tail -1 || true)"
fi
[[ -d "$ndk" ]] || { echo "Android NDK not found; set ANDROID_NDK_HOME" >&2; exit 1; }
tc="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
glslang="${GLSLANG:-$(command -v glslangValidator || true)}"
[[ -x "$glslang" ]] || { echo "glslangValidator not found (Ubuntu: apt install glslang-tools)" >&2; exit 1; }

if (($#)); then abis=("$@"); else abis=(arm64-v8a armeabi-v7a x86_64); fi

mkdir -p "$work"
cd "$work"
tarball="ffmpeg-$FFMPEG_VERSION.tar.xz"
[[ -f "$tarball" ]] || curl -fsSL -o "$tarball" "https://ffmpeg.org/releases/$tarball"
echo "$FFMPEG_SHA256  $tarball" | sha256sum -c --quiet
if [[ ! -d "ffmpeg-$FFMPEG_VERSION" ]]; then
  tar -xJf "$tarball"
  for p in "$here"/patches/ffmpeg-*.patch; do patch -s -p1 -d "ffmpeg-$FFMPEG_VERSION" < "$p"; done
fi

# Clones repo $1 at tag $2 into $3 and checks it is exactly commit $4.
fetch() {
  local repo=$1 tag=$2 dir=$3 commit=$4
  if [[ ! -d "$dir" ]]; then
    git clone -q --depth 1 --branch "$tag" "https://github.com/$repo.git" "$dir"
  fi
  local got
  got="$(git -C "$dir" rev-parse HEAD)"
  [[ "$got" == "$commit" ]] || { echo "$repo $tag is $got, expected $commit" >&2; exit 1; }
}
fetch KhronosGroup/Vulkan-Headers "${VULKAN_HEADERS[0]}" vulkan-headers "${VULKAN_HEADERS[1]}"
fetch KhronosGroup/SPIRV-Headers "${SPIRV_HEADERS[0]}" spirv-headers "${SPIRV_HEADERS[1]}"

for abi in "${abis[@]}"; do
  extra=()
  case $abi in
    arm64-v8a)   triple=aarch64-linux-android;    arch=aarch64 ;;
    armeabi-v7a) triple=armv7a-linux-androideabi; arch=arm; extra=(--cpu=armv7-a --enable-neon) ;;
    # Emulator builds only: skip nasm, speed doesn't matter there.
    x86_64)      triple=x86_64-linux-android;     arch=x86_64; extra=(--disable-x86asm) ;;
    *) echo "unsupported ABI: $abi" >&2; exit 1 ;;
  esac
  echo "==> ffmpeg ($abi)"
  build="$work/ffmpeg-build-$abi"
  rm -rf "$build" && mkdir -p "$build"
  (
    cd "$build"
    "$work/ffmpeg-$FFMPEG_VERSION/configure" \
      --target-os=android --arch="$arch" --enable-cross-compile "${extra[@]}" \
      --cc="$tc/$triple$API-clang" --cxx="$tc/$triple$API-clang++" \
      --ar="$tc/llvm-ar" --nm="$tc/llvm-nm" --ranlib="$tc/llvm-ranlib" --strip="$tc/llvm-strip" \
      --enable-static --disable-shared --enable-pic --disable-debug --disable-doc \
      --disable-ffplay --disable-ffprobe --disable-avdevice \
      --enable-vulkan --glslc="$glslang" \
      --extra-cflags="-I$work/vulkan-headers/include -I$work/spirv-headers/include" \
      `# jni is required by configure; with no Java VM at runtime it uses the NDK API` \
      --enable-mediacodec --enable-jni --pkg-config=false \
      --extra-ldflags="-Wl,-z,max-page-size=16384" >/dev/null
    grep -q "CONFIG_SCALE_VULKAN_FILTER 1" config_components.h ||
      { echo "scale_vulkan wasn't enabled; see $build/ffbuild/config.log" >&2; exit 1; }
    make -j"$(nproc)" ffmpeg >/dev/null 2>&1 || make ffmpeg
    mkdir -p "$out/$abi"
    "$tc/llvm-strip" ffmpeg -o "$out/$abi/libffmpeg.so"
  )
done
ls -l "$out"/*/libffmpeg.so
