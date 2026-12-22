#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"

NDK=${NDK:-/opt/homebrew/share/android-ndk}
BIN="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin"
CC_ARM32="$BIN/armv7a-linux-androideabi21-clang"
CC_ARM64="$BIN/aarch64-linux-android21-clang"
AR="$BIN/llvm-ar"
RANLIB="$BIN/llvm-ranlib"
STRIP="$BIN/llvm-strip"
READELF="$BIN/llvm-readelf"

FF_VER=6.1.2
WORK=/tmp/hu_neon_build
SRC="$WORK/ffmpeg-$FF_VER"
TAR="$WORK/ffmpeg-$FF_VER.tar.xz"
HERE=$(pwd)

echo "=== Host test: test_neon_blur ==="
cc -O3 -Wall -Wextra test_neon_blur.c neon_blur.c -o /tmp/test_neon_blur
/tmp/test_neon_blur
rm -f /tmp/test_neon_blur

echo "=== Host test: test_neon_cull ==="
cc -O3 -ffp-contract=off -Wall -Wextra test_neon_cull.c neon_cull.c -lm -o /tmp/test_neon_cull
/tmp/test_neon_cull
rm -f /tmp/test_neon_cull

mkdir -p "$WORK" libs/armeabi-v7a libs/arm64-v8a

if [ ! -f "$SRC/configure" ]; then
  if [ ! -f "$TAR" ]; then
    echo "=== Downloading FFmpeg $FF_VER ==="
    curl -fL "https://ffmpeg.org/releases/ffmpeg-$FF_VER.tar.xz" -o "$TAR"
  fi
  echo "=== Extracting FFmpeg $FF_VER ==="
  rm -rf "$SRC"
  tar xf "$TAR" -C "$WORK"
fi

build_ffmpeg_arch() {
  local ABI="$1"
  local ARCH="$2"
  local CC_BIN="$3"
  local EXTRA_CFG="$4"
  local EXTRA_CF="$5"
  local EXTRA_LF="$6"
  local BDIR="$WORK/build-$ABI"
  local PREFIX="$WORK/prefix-$ABI"

  if [ -f "$PREFIX/lib/libavcodec.a" ] && [ -f "$PREFIX/lib/libavutil.a" ]; then
    echo "=== Reusing cached FFmpeg static libs for $ABI ==="
    return 0
  fi

  echo "=== Configuring & building FFmpeg $FF_VER H.264-only NEON for $ABI ==="
  rm -rf "$BDIR" "$PREFIX"
  mkdir -p "$BDIR"
  (
    cd "$BDIR"
    "$SRC/configure" \
      --prefix="$PREFIX" \
      --target-os=android \
      --arch="$ARCH" \
      --enable-cross-compile \
      --cc="$CC_BIN" \
      --ar="$AR" \
      --ranlib="$RANLIB" \
      --strip="$STRIP" \
      --sysroot="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/sysroot" \
      --disable-everything \
      --disable-programs \
      --disable-doc \
      --disable-network \
      --disable-avdevice \
      --disable-avformat \
      --disable-swresample \
      --disable-swscale \
      --disable-avfilter \
      --disable-postproc \
      --disable-vulkan \
      --disable-v4l2-m2m \
      --disable-zlib \
      --disable-symver \
      --disable-shared \
      --enable-static \
      --enable-pic \
      --enable-avcodec \
      --enable-avutil \
      --enable-decoder=h264 \
      --enable-neon \
      --enable-asm \
      --enable-pthreads \
      --disable-runtime-cpudetect \
      --disable-debug \
      --enable-small \
      --extra-cflags="$EXTRA_CF" \
      --extra-ldflags="$EXTRA_LF" \
      $EXTRA_CFG
    if [ "$ABI" = "armeabi-v7a" ]; then
      # Ensure zero API 18+ symbols when compiling with NDK r30 (min clang target API 21) for Android 4.2.2 (API 17).
      sed -i '' \
        -e 's/^#define HAVE_GETAUXVAL 1/#define HAVE_GETAUXVAL 0/' \
        -e 's/^#define HAVE_ARC4RANDOM_BUF 1/#define HAVE_ARC4RANDOM_BUF 0/' \
        -e 's/^#define HAVE_LOG2 1/#define HAVE_LOG2 0/' \
        -e 's/^#define HAVE_LOG2F 1/#define HAVE_LOG2F 0/' \
        -e 's/^#define HAVE_EXP2 1/#define HAVE_EXP2 0/' \
        -e 's/^#define HAVE_EXP2F 1/#define HAVE_EXP2F 0/' \
        config.h
    fi
    make -j8
    make install
  )
}

ARM32_CF="-O3 -march=armv7-a -mfpu=neon -mfloat-abi=softfp -fPIC -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=0 -fno-stack-protector -include $HERE/api17_compat.h"
ARM32_LF="-Wl,--hash-style=sysv -Wl,--pack-dyn-relocs=none -Wl,--no-rosegment -Wl,-z,noexecstack"
build_ffmpeg_arch "armeabi-v7a" "arm" "$CC_ARM32" "--cpu=cortex-a9 --enable-thumb" "$ARM32_CF" "$ARM32_LF"

ARM64_CF="-O3 -fPIC -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=0 -fno-stack-protector"
ARM64_LF="-Wl,-z,max-page-size=16384 -Wl,-z,noexecstack"
build_ffmpeg_arch "arm64-v8a" "aarch64" "$CC_ARM64" "" "$ARM64_CF" "$ARM64_LF"

echo "=== Linking libs/armeabi-v7a/libaaroad_neon.so ==="
"$CC_ARM32" $ARM32_CF -ffp-contract=off \
  -I"$WORK/prefix-armeabi-v7a/include" \
  -shared $ARM32_LF \
  -Wl,-soname,libaaroad_neon.so \
  neon_blur.c neon_cull.c neon_h264.c aaroad_neon_jni.c \
  "$WORK/prefix-armeabi-v7a/lib/libavcodec.a" \
  "$WORK/prefix-armeabi-v7a/lib/libavutil.a" \
  -lGLESv2 -ljnigraphics -llog -lm \
  -o libs/armeabi-v7a/libaaroad_neon.so
"$STRIP" --strip-unneeded libs/armeabi-v7a/libaaroad_neon.so

echo "=== ABI & NEON gate: armeabi-v7a/libaaroad_neon.so ==="
DYN=$("$READELF" -d libs/armeabi-v7a/libaaroad_neon.so)
echo "$DYN" | grep -q "(HASH)" || { echo "FAIL: missing SysV HASH"; exit 1; }
! echo "$DYN" | grep -qE "GNU_HASH|\(RELR\)|RELRSZ|ANDROID_REL|ANDROID_RELA|libc\+\+_shared\.so" \
  || { echo "FAIL: forbidden dynamic tag in libaaroad_neon.so"; echo "$DYN"; exit 1; }
SYMS=$("$READELF" --dyn-syms libs/armeabi-v7a/libaaroad_neon.so)
if echo "$SYMS" | grep " UND " | grep -qE "(__[a-z0-9_]+_chk|getauxval|arc4random_buf|stdin|stdout|stderr|bsd_signal|\bsignal@|\brand@|\bsrand@|\batof@|\bstrtof@|\bstrtold@|\blog2@|\blog2f@|\bexp2@|\bexp2f@|aligned_alloc|posix_fadvise|pthread_condattr_setclock|clock_nanosleep|epoll_create1)($|@| )"; then
  echo "FAIL: forbidden API 18+ UND symbol in libaaroad_neon.so"
  echo "$SYMS" | grep " UND "
  exit 1
fi
echo "Checking NEON H.264 symbols in libavcodec.a..."
"$BIN/llvm-nm" "$WORK/prefix-armeabi-v7a/lib/libavcodec.a" | grep -E "h264.*neon" | head -n 5
echo "ABI gate PASSED: $(ls -lh libs/armeabi-v7a/libaaroad_neon.so | awk '{print $5, $9}')"

echo "=== Linking libs/arm64-v8a/libaaroad_neon.so ==="
"$CC_ARM64" $ARM64_CF -ffp-contract=off \
  -I"$WORK/prefix-arm64-v8a/include" \
  -shared $ARM64_LF \
  -Wl,-soname,libaaroad_neon.so \
  neon_blur.c neon_cull.c neon_h264.c aaroad_neon_jni.c \
  "$WORK/prefix-arm64-v8a/lib/libavcodec.a" \
  "$WORK/prefix-arm64-v8a/lib/libavutil.a" \
  -lGLESv2 -ljnigraphics -llog -lm \
  -o libs/arm64-v8a/libaaroad_neon.so
"$STRIP" --strip-unneeded libs/arm64-v8a/libaaroad_neon.so
echo "Built: $(ls -lh libs/arm64-v8a/libaaroad_neon.so | awk '{print $5, $9}')"
