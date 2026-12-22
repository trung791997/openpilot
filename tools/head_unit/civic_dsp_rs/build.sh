#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"

export PATH="$HOME/.cargo/bin:$PATH"
NDK=${NDK:-/opt/homebrew/share/android-ndk}
BIN="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin"
CC_ARM32="$BIN/armv7a-linux-androideabi21-clang"
CC_ARM64="$BIN/aarch64-linux-android21-clang"
READELF="$BIN/llvm-readelf"

echo "=== Host Rust tests: civic_dsp ==="
cargo test --release --lib -- --nocapture

mkdir -p out/armeabi-v7a out/arm64-v8a

echo "=== Building Rust no_std AudioFlinger DSP: armv7-linux-androideabi (API 17 ABI gate) ==="
CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$CC_ARM32" \
RUSTFLAGS="-C target-cpu=cortex-a9 -C force-unwind-tables=no -C link-arg=-Wl,--hash-style=sysv -C link-arg=-Wl,--pack-dyn-relocs=none -C link-arg=-Wl,--no-rosegment -C link-arg=-Wl,-z,noexecstack -C link-arg=-Wl,-soname,libcivic_dsp.so -C link-arg=-Wl,--no-as-needed -C link-arg=-lc -C link-arg=-Wl,--as-needed -C link-arg=-U_FORTIFY_SOURCE -C link-arg=-D_FORTIFY_SOURCE=0 -C link-arg=-fno-stack-protector" \
  cargo build --release --target armv7-linux-androideabi
cp target/armv7-linux-androideabi/release/libcivic_dsp.so out/armeabi-v7a/libcivic_dsp.so

echo "=== ABI gate: armeabi-v7a/libcivic_dsp.so ==="
DYN=$("$READELF" -d out/armeabi-v7a/libcivic_dsp.so)
echo "$DYN" | grep -q "(HASH)" || { echo "FAIL: missing SysV HASH"; exit 1; }
echo "$DYN" | grep -qE "\(NEEDED\).*\[libc\.so\]" || { echo "FAIL: missing NEEDED libc.so"; echo "$DYN"; exit 1; }
! echo "$DYN" | grep -qE "GNU_HASH|\(RELR\)|RELRSZ|ANDROID_REL|ANDROID_RELA|libc\+\+_shared\.so" \
  || { echo "FAIL: forbidden dynamic tag in libcivic_dsp.so"; echo "$DYN"; exit 1; }
SYMS=$("$READELF" --dyn-syms out/armeabi-v7a/libcivic_dsp.so)
echo "$SYMS" | grep -qE "[[:space:]]36[[:space:]]+OBJECT[[:space:]]+GLOBAL[[:space:]]+DEFAULT[[:space:]]+[0-9]+[[:space:]]+AELI$" \
  || { echo "FAIL: AELI symbol missing or not 36 bytes (API 2.0)"; echo "$SYMS" | grep "AELI$"; exit 1; }
if echo "$SYMS" | grep " UND " | grep -qE "(rust_eh_personality|__[a-z0-9_]+_chk|getauxval|arc4random_buf|dl_iterate_phdr|_Unwind_|stdin|stdout|stderr|bsd_signal|\bsignal@|\brand@|\bsrand@|\batof@|\bstrtof@|\bstrtold@|\blog2@|\blog2f@|\bexp2@|\bexp2f@|aligned_alloc|posix_fadvise|pthread_condattr_setclock|clock_nanosleep|epoll_create1|\bsplice)($|@| )"; then
  echo "FAIL: forbidden API 18+ or unwind UND symbol in libcivic_dsp.so"
  echo "$SYMS" | grep " UND "
  exit 1
fi
echo "ABI gate PASSED: $(ls -lh out/armeabi-v7a/libcivic_dsp.so | awk '{print $5, $9}')"
echo "Exported AELI:"
echo "$SYMS" | grep "AELI$"

echo "=== Building Rust no_std AudioFlinger DSP: aarch64-linux-android ==="
CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CC_ARM64" \
RUSTFLAGS="-C force-unwind-tables=no -C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-z,noexecstack -C link-arg=-Wl,-soname,libcivic_dsp.so -C link-arg=-Wl,--no-as-needed -C link-arg=-lc -C link-arg=-Wl,--as-needed" \
  cargo build --release --target aarch64-linux-android
cp target/aarch64-linux-android/release/libcivic_dsp.so out/arm64-v8a/libcivic_dsp.so
echo "Built: $(ls -lh out/arm64-v8a/libcivic_dsp.so | awk '{print $5, $9}')"

if [ -f bench/civic_dsp_bench.c ]; then
  "$CC_ARM64" -O2 -fPIE -pie -o out/arm64-v8a/civic_dsp_bench bench/civic_dsp_bench.c -ldl -lm
  echo "Built: $(ls -lh out/arm64-v8a/civic_dsp_bench | awk '{print $5, $9}')"
fi
