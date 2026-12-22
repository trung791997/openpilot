#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"

NDK=${NDK:-/opt/homebrew/share/android-ndk}
BIN="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin"
CC_ARM32="$BIN/armv7a-linux-androideabi21-clang"
CC_ARM64="$BIN/aarch64-linux-android21-clang"
READELF="$BIN/llvm-readelf"
STRIP="$BIN/llvm-strip"

echo "=== Host test: test_waa_relay ==="
cc -O2 -Wall -Wextra -pthread test_waa_relay.c waa_relay_core.c -o /tmp/test_waa_relay
/tmp/test_waa_relay
rm -f /tmp/test_waa_relay

mkdir -p libs/armeabi-v7a libs/arm64-v8a

echo "=== Building libs/armeabi-v7a/libwaarelay.so (API 17 ABI gate) ==="
"$CC_ARM32" \
  -O3 -march=armv7-a -mfpu=neon -mfloat-abi=softfp -fPIC \
  -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=0 -fno-stack-protector \
  -Wall -Wextra \
  -shared -Wl,--hash-style=sysv -Wl,--pack-dyn-relocs=none -Wl,--no-rosegment -Wl,-z,noexecstack \
  -Wl,-soname,libwaarelay.so \
  waa_relay_core.c waa_relay_jni.c \
  -o libs/armeabi-v7a/libwaarelay.so
"$STRIP" --strip-unneeded libs/armeabi-v7a/libwaarelay.so

echo "=== ABI gate: armeabi-v7a/libwaarelay.so ==="
DYN=$("$READELF" -d libs/armeabi-v7a/libwaarelay.so)
echo "$DYN" | grep -q "(HASH)" || { echo "FAIL: missing SysV HASH"; exit 1; }
! echo "$DYN" | grep -qE "GNU_HASH|\(RELR\)|RELRSZ|ANDROID_REL|ANDROID_RELA|libc\+\+_shared\.so" \
  || { echo "FAIL: forbidden dynamic tag in libwaarelay.so"; echo "$DYN"; exit 1; }
SYMS=$("$READELF" --dyn-syms libs/armeabi-v7a/libwaarelay.so)
if echo "$SYMS" | grep " UND " | grep -qE "(__[a-z0-9_]+_chk|getauxval|stdin|stdout|stderr|bsd_signal|\bsignal@|\brand@|\bsrand@|\batof@|\bstrtof@|\bstrtold@|\blog2@|\blog2f@|\bexp2@|\bexp2f@|aligned_alloc|posix_fadvise|pthread_condattr_setclock|clock_nanosleep|epoll_create1)($|@| )"; then
  echo "FAIL: forbidden API 18+ UND symbol in libwaarelay.so"
  echo "$SYMS" | grep " UND "
  exit 1
fi
echo "ABI gate PASSED: $(ls -lh libs/armeabi-v7a/libwaarelay.so | awk '{print $5, $9}')"

echo "=== Building libs/arm64-v8a/libwaarelay.so ==="
"$CC_ARM64" \
  -O3 -fPIC \
  -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=0 -fno-stack-protector \
  -Wall -Wextra \
  -shared -Wl,-z,max-page-size=16384 -Wl,-z,noexecstack \
  -Wl,-soname,libwaarelay.so \
  waa_relay_core.c waa_relay_jni.c \
  -o libs/arm64-v8a/libwaarelay.so
"$STRIP" --strip-unneeded libs/arm64-v8a/libwaarelay.so
echo "Built: $(ls -lh libs/arm64-v8a/libwaarelay.so | awk '{print $5, $9}')"
