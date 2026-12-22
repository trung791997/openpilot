#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"

export PATH="$HOME/.cargo/bin:$PATH"
NDK=${NDK:-/opt/homebrew/share/android-ndk}
READELF="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin/llvm-readelf"

echo "=== Host Rust tests: civic-relayd ==="
cargo test --release -- --nocapture

LINK_DIR="$(mktemp -d /tmp/civic_relayd_link.XXXXXX)"
trap 'rm -rf "$LINK_DIR"' EXIT
mkdir -p out
cat > "$LINK_DIR/cc-armv7.sh" <<'EOF'
#!/bin/sh
exec zig cc -target arm-linux-musleabihf -mcpu=cortex_a9 "$@"
EOF
cat > "$LINK_DIR/cc-arm64.sh" <<'EOF'
#!/bin/sh
args=""
for a in "$@"; do
  case "$a" in
    -Wl,--fix-cortex-a53-843419) ;;
    *) args="$args \"$a\"" ;;
  esac
done
eval exec zig cc -target aarch64-linux-musl "$args"
EOF
chmod +x "$LINK_DIR/cc-armv7.sh" "$LINK_DIR/cc-arm64.sh"

echo "=== Building static musl ARMv7 (Civic HU MY16ADA) ==="
CARGO_TARGET_ARMV7_UNKNOWN_LINUX_MUSLEABIHF_LINKER="$LINK_DIR/cc-armv7.sh" \
RUSTFLAGS="-C target-feature=+crt-static -C link-self-contained=no -C link-arg=-static" \
  cargo build --release --target armv7-unknown-linux-musleabihf
cp target/armv7-unknown-linux-musleabihf/release/civic-relayd out/civic-relayd-armv7

echo "=== Building static musl ARM64 (freddy36 emulator) ==="
CARGO_TARGET_AARCH64_UNKNOWN_LINUX_MUSL_LINKER="$LINK_DIR/cc-arm64.sh" \
RUSTFLAGS="-C target-feature=+crt-static -C link-self-contained=no -C link-arg=-static" \
  cargo build --release --target aarch64-unknown-linux-musl
cp target/aarch64-unknown-linux-musl/release/civic-relayd out/civic-relayd-arm64

for bin in out/civic-relayd-armv7 out/civic-relayd-arm64; do
  echo "=== Static gate: $bin ==="
  ls -lh "$bin"
  DESC=$(file "$bin")
  echo "$DESC"
  echo "$DESC" | grep -q "statically linked" || { echo "FAIL: $bin is not statically linked"; exit 1; }
  if "$READELF" -d "$bin" 2>/dev/null | grep -q "(NEEDED)"; then
    echo "FAIL: $bin has dynamic NEEDED entries"
    "$READELF" -d "$bin"
    exit 1
  fi
done
echo "civic-relayd static gates PASSED"
