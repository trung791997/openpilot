#!/bin/sh
# Build static Dropbear 2026.95 multi-binaries (dropbear + dropbearkey) for:
#   - ARMv7 (2019 Civic HU, Android 4.2.2 / Linux 3.1.10+): /tmp/hu_ssh_build/dropbearmulti-armv7
#   - ARM64 (freddy36 Android emulator):                    /tmp/hu_ssh_build/dropbearmulti-arm64
# Uses zig cc + musl (static ELF, zero libc dependency on target Android kernel).
set -eu

V=2026.95
SUM=931b8ed5e8f5493951af656bf0e52164e7cc49a073f8942fabb580472680ad36
HERE=$(cd "$(dirname "$0")" && pwd)
W=${BUILD_DIR:-/tmp/hu_ssh_build}
mkdir -p "$W/src"
cd "$W"

if [ ! -f "dropbear-$V.tar.bz2" ]; then
  curl -sfL -O "https://matt.ucc.asn.au/dropbear/releases/dropbear-$V.tar.bz2"
fi
echo "$SUM  dropbear-$V.tar.bz2" | shasum -a 256 -c -

build_arch() {
  ARCH="$1"
  ZIG_TARGET="$2"
  ZIG_EXTRA="$3"
  HOST="$4"
  OUT="$W/dropbearmulti-$ARCH"
  SRC="$W/src/dropbear-$V-$ARCH"

  echo "=== Building Dropbear $V for $ARCH ($ZIG_TARGET $ZIG_EXTRA) ==="
  rm -rf "$SRC"
  mkdir -p "$SRC"
  tar xjf "$W/dropbear-$V.tar.bz2" -C "$SRC" --strip-components=1
  (
    cd "$SRC"
    patch -p1 < "$HERE/android42.patch"
    cp "$HERE/localoptions.h" .
    cat > "$W/cc-$ARCH.sh" <<EOF
#!/bin/sh
exec zig cc -target $ZIG_TARGET $ZIG_EXTRA "\$@"
EOF
    cat > "$W/ar-$ARCH.sh" <<EOF
#!/bin/sh
exec zig ar "\$@"
EOF
    cat > "$W/ranlib-$ARCH.sh" <<EOF
#!/bin/sh
exec zig ranlib "\$@"
EOF
    chmod +x "$W/cc-$ARCH.sh" "$W/ar-$ARCH.sh" "$W/ranlib-$ARCH.sh"
    CC="$W/cc-$ARCH.sh" AR="$W/ar-$ARCH.sh" RANLIB="$W/ranlib-$ARCH.sh" \
      CFLAGS="-Os" LDFLAGS="-static -s" \
      ./configure \
        --host="$HOST" \
        --disable-zlib --disable-lastlog --disable-utmp --disable-utmpx \
        --disable-wtmp --disable-wtmpx --disable-pututline --disable-pututxline \
        --disable-harden >/dev/null
    # Linux 3.1.10+ (Civic HU) lacks getrandom(2), sys/random.h, and fexecve(2).
    sed -i '' \
      's|^#define HAVE_GETRANDOM 1|/* no getrandom */|; s|^#define HAVE_SYS_RANDOM_H 1|/* no sys/random.h */|; s|^#define HAVE_FEXECVE 1|/* no fexecve */|' \
      config.h
    make -j8 PROGRAMS="dropbear dropbearkey" MULTI=1 STATIC=1 >/dev/null
    cp dropbearmulti "$OUT"
    rm -f "$OUT.stripped"
    LLVM_STRIP=""
    if command -v llvm-strip >/dev/null 2>&1; then
      LLVM_STRIP=$(command -v llvm-strip)
    else
      for cand in \
        /opt/homebrew/Cellar/llvm/*/bin/llvm-strip \
        /opt/homebrew/Caskroom/android-ndk/*/AndroidNDK*.app/Contents/NDK/toolchains/llvm/prebuilt/*/bin/llvm-strip; do
        if [ -x "$cand" ]; then
          LLVM_STRIP="$cand"
          break
        fi
      done
    fi
    if [ -n "$LLVM_STRIP" ]; then
      "$LLVM_STRIP" --strip-all "$OUT"
    else
      echo "WARN: llvm-strip not found; relying on LDFLAGS=-s only" >&2
    fi
  )
  ls -lh "$OUT"
  file "$OUT"
}

build_arch armv7 arm-linux-musleabihf "-mcpu=cortex_a9" arm-linux-musleabihf
build_arch arm64 aarch64-linux-musl "" aarch64-linux-musl
