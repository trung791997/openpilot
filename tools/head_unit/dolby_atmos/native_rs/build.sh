#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"

export PATH="$HOME/.cargo/bin:$PATH"
NDK=${NDK:-/opt/homebrew/share/android-ndk}
BIN="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin"
CC_ARM32="$BIN/armv7a-linux-androideabi21-clang"
READELF="$BIN/llvm-readelf"
OBJDUMP="$BIN/llvm-objdump"

echo "=== Host Rust tests: dolby_atmos/native_rs ==="
cargo test --release --workspace --lib -- --nocapture

mkdir -p out/armeabi-v7a

COMMON_RF="-C target-cpu=cortex-a9 -C force-unwind-tables=no -C link-arg=-Wl,--hash-style=sysv -C link-arg=-Wl,--pack-dyn-relocs=none -C link-arg=-Wl,--no-rosegment -C link-arg=-Wl,-z,noexecstack -C link-arg=-U_FORTIFY_SOURCE -C link-arg=-D_FORTIFY_SOURCE=0 -C link-arg=-fno-stack-protector"

echo "=== Building libstdcda.so (Android 4.2.2 shim) ==="
CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$CC_ARM32" \
RUSTFLAGS="$COMMON_RF -C link-arg=-Wl,-soname,libstdcda.so -C link-arg=-Wl,--no-as-needed -C link-arg=-lc -C link-arg=-Wl,--as-needed" \
  cargo build --release --target armv7-linux-androideabi -p stdcda_shim
cp target/armv7-linux-androideabi/release/libstdcda.so out/armeabi-v7a/libstdcda.so

echo "=== Building libdlbatmos_v2.so (Android 4.2.2 API 2.0 Rust bridge) ==="
CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$CC_ARM32" \
RUSTFLAGS="$COMMON_RF -C link-arg=-Wl,-soname,libdlbatmos_v2.so -C link-arg=-Wl,--no-as-needed -C link-arg=-ldl -C link-arg=-lc -C link-arg=-Wl,--as-needed" \
  cargo build --release --target armv7-linux-androideabi -p dlbatmos_v2
cp target/armv7-linux-androideabi/release/libdlbatmos_v2.so out/armeabi-v7a/libdlbatmos_v2.so

echo "=== Building dolby_probe (ARMv7 API 17 pre-flight verifier) ==="
"$CC_ARM32" -Os -mcpu=cortex-a9 -fPIE -pie \
  -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=0 -fno-stack-protector \
  -Wl,--hash-style=sysv -Wl,--pack-dyn-relocs=none -Wl,--no-rosegment -Wl,-z,noexecstack \
  -o out/armeabi-v7a/dolby_probe dolby_probe.c -ldl

check_abi() {
  local f="$1"
  local label="$2"
  local DYN SYMS
  DYN=$("$READELF" -d "$f")
  echo "$DYN" | grep -q "(HASH)" || { echo "FAIL [$label]: missing SysV HASH"; exit 1; }
  echo "$DYN" | grep -qE "\(NEEDED\).*\[libc\.so\]" || { echo "FAIL [$label]: missing NEEDED libc.so"; echo "$DYN"; exit 1; }
  ! echo "$DYN" | grep -qE "GNU_HASH|\(RELR\)|RELRSZ|ANDROID_REL|ANDROID_RELA|libc\+\+_shared\.so|LIBC_O" \
    || { echo "FAIL [$label]: forbidden dynamic tag"; echo "$DYN"; exit 1; }
  SYMS=$("$READELF" --dyn-syms "$f")
  if echo "$SYMS" | grep " UND " | grep -qE "(rust_eh_personality|__[a-z0-9_]+_chk|getauxval|arc4random_buf|dl_iterate_phdr|_Unwind_|bsd_signal|\bsignal@|\brand@|\bsrand@|\batof@|\bstrtof@|\bstrtold@|\blog2@|\blog2f@|\bexp2@|\bexp2f@|aligned_alloc|posix_fadvise|pthread_condattr_setclock|clock_nanosleep|epoll_create1|\bsplice|LIBC_O)($|@| )"; then
    echo "FAIL [$label]: forbidden API 18+ or unwind UND symbol"
    echo "$SYMS" | grep " UND "
    exit 1
  fi
  echo "ABI gate PASSED [$label]: $(ls -lh "$f" | awk '{print $5, $9}')"
}

check_abi out/armeabi-v7a/libstdcda.so "libstdcda.so"
SHIM_SYMS=$("$READELF" --dyn-syms out/armeabi-v7a/libstdcda.so)
for sym in _Znwj _Znaj _ZdlPv _ZdaPv __cxa_pure_virtual __aeabi_lasr; do
  echo "$SHIM_SYMS" | grep -qE "FUNC[[:space:]]+GLOBAL[[:space:]]+DEFAULT[[:space:]]+[0-9]+[[:space:]]+${sym}$" \
    || { echo "FAIL [libstdcda.so]: missing exported $sym"; exit 1; }
done
if "$OBJDUMP" --triple=thumbv7-linux-androideabi -d out/armeabi-v7a/libstdcda.so | grep -E "[[:space:]](bl|blx|b(\.w)?)[[:space:]]+.*__aeabi_"; then
  echo "FAIL [libstdcda.so]: unexpected branch to __aeabi_ helper"
  exit 1
fi
echo "Disassembly check PASSED [libstdcda.so]: zero __aeabi_ branch calls"

check_abi out/armeabi-v7a/libdlbatmos_v2.so "libdlbatmos_v2.so"
V2_SYMS=$("$READELF" --dyn-syms out/armeabi-v7a/libdlbatmos_v2.so)
echo "$V2_SYMS" | grep -qE "[[:space:]]36[[:space:]]+OBJECT[[:space:]]+GLOBAL[[:space:]]+DEFAULT[[:space:]]+[0-9]+[[:space:]]+AELI$" \
  || { echo "FAIL [libdlbatmos_v2.so]: AELI missing or not 36 bytes (API 2.0)"; echo "$V2_SYMS" | grep "AELI$"; exit 1; }
echo "Exported AELI:"
echo "$V2_SYMS" | grep "AELI$"

check_abi out/armeabi-v7a/dolby_probe "dolby_probe"
