#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"

export PATH="$HOME/.cargo/bin:$PATH"
NDK=${NDK:-/opt/homebrew/share/android-ndk}
BIN="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin"
CC_ARM32="$BIN/armv7a-linux-androideabi21-clang"
CC_ARM64="$BIN/aarch64-linux-android21-clang"
READELF="$BIN/llvm-readelf"

echo "=== Host Rust tests: native_feed_rs ==="
cargo test --release --lib -- --nocapture

mkdir -p ../native/libs/armeabi-v7a ../native/libs/arm64-v8a

echo "=== Building Rust no_std cdylib: armv7-linux-androideabi (API 17 ABI gate) ==="
CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$CC_ARM32" \
RUSTFLAGS="-C target-cpu=cortex-a9 -C force-unwind-tables=no -C link-arg=-Wl,--hash-style=sysv -C link-arg=-Wl,--pack-dyn-relocs=none -C link-arg=-Wl,--no-rosegment -C link-arg=-Wl,-z,noexecstack -C link-arg=-Wl,-soname,libaaroad_feed_rs.so -C link-arg=-Wl,--no-as-needed -C link-arg=-lc -C link-arg=-lGLESv2 -C link-arg=-Wl,--as-needed -C link-arg=-U_FORTIFY_SOURCE -C link-arg=-D_FORTIFY_SOURCE=0 -C link-arg=-fno-stack-protector" \
  cargo build --release --target armv7-linux-androideabi
cp target/armv7-linux-androideabi/release/libaaroad_feed_rs.so ../native/libs/armeabi-v7a/libaaroad_feed_rs.so

echo "=== ABI gate: armeabi-v7a/libaaroad_feed_rs.so (Rust no_std) ==="
DYN=$("$READELF" -d ../native/libs/armeabi-v7a/libaaroad_feed_rs.so)
echo "$DYN" | grep -q "(HASH)" || { echo "FAIL: missing SysV HASH"; exit 1; }
echo "$DYN" | grep -qE "\(NEEDED\).*\[libc\.so\]" || { echo "FAIL: missing NEEDED libc.so"; echo "$DYN"; exit 1; }
echo "$DYN" | grep -qE "\(NEEDED\).*\[libGLESv2\.so\]" || { echo "FAIL: missing NEEDED libGLESv2.so"; echo "$DYN"; exit 1; }
! echo "$DYN" | grep -qE "GNU_HASH|\(RELR\)|RELRSZ|ANDROID_REL|ANDROID_RELA|libc\+\+_shared\.so" \
  || { echo "FAIL: forbidden dynamic tag in Rust libaaroad_feed_rs.so"; echo "$DYN"; exit 1; }
SYMS=$("$READELF" --dyn-syms ../native/libs/armeabi-v7a/libaaroad_feed_rs.so)
if echo "$SYMS" | grep " UND " | grep -qE "(rust_eh_personality|__[a-z0-9_]+_chk|getauxval|arc4random_buf|dl_iterate_phdr|_Unwind_|stdin|stdout|stderr|bsd_signal|\bsignal@|\brand@|\bsrand@|\batof@|\bstrtof@|\bstrtold@|\blog2@|\blog2f@|\bexp2@|\bexp2f@|aligned_alloc|posix_fadvise|pthread_condattr_setclock|clock_nanosleep|epoll_create1)($|@| )"; then
  echo "FAIL: forbidden API 18+ or unwind UND symbol in Rust libaaroad_feed_rs.so"
  echo "$SYMS" | grep " UND "
  exit 1
fi
echo "ABI gate PASSED: $(ls -lh ../native/libs/armeabi-v7a/libaaroad_feed_rs.so | awk '{print $5, $9}')"
echo "UND symbols:"
echo "$SYMS" | grep " UND " | awk '{print "  " $8}'

echo "=== Building Rust no_std cdylib: aarch64-linux-android ==="
CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CC_ARM64" \
RUSTFLAGS="-C force-unwind-tables=no -C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-z,noexecstack -C link-arg=-Wl,-soname,libaaroad_feed_rs.so -C link-arg=-Wl,--no-as-needed -C link-arg=-lc -C link-arg=-lGLESv2 -C link-arg=-Wl,--as-needed" \
  cargo build --release --target aarch64-linux-android
cp target/aarch64-linux-android/release/libaaroad_feed_rs.so ../native/libs/arm64-v8a/libaaroad_feed_rs.so
DYN64=$("$READELF" -d ../native/libs/arm64-v8a/libaaroad_feed_rs.so)
echo "$DYN64" | grep -qE "\(NEEDED\).*\[libc\.so\]" || { echo "FAIL: arm64 missing NEEDED libc.so"; echo "$DYN64"; exit 1; }
echo "$DYN64" | grep -qE "\(NEEDED\).*\[libGLESv2\.so\]" || { echo "FAIL: arm64 missing NEEDED libGLESv2.so"; echo "$DYN64"; exit 1; }
if "$READELF" --dyn-syms ../native/libs/arm64-v8a/libaaroad_feed_rs.so | grep " UND " | grep -qE "(rust_eh_personality|_Unwind_)"; then
  echo "FAIL: arm64 forbidden unwind UND symbol"
  exit 1
fi
echo "Built: $(ls -lh ../native/libs/arm64-v8a/libaaroad_feed_rs.so | awk '{print $5, $9}')"
