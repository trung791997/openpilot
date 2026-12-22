use alloc::vec::Vec;
use miniz_oxide::inflate::decompress_to_vec_zlib_with_limit;

pub const SPRT_MAX_VERSION: u8 = 6;
pub const SPRT_MAX_DECOMPRESSED: usize = 64 * 1024 * 1024;

pub fn inflate_sprt(raw: &[u8]) -> Option<Vec<u8>> {
    if raw.len() < 6 {
        return None;
    }
    if &raw[..4] != b"SPRT" || raw[4] < 1 || raw[4] > SPRT_MAX_VERSION {
        return None;
    }
    decompress_to_vec_zlib_with_limit(&raw[6..], SPRT_MAX_DECOMPRESSED).ok()
}

// Unpacks `count` little-endian <i4 dx, <i4 dy delta pairs into `out` (length >= count * 2),
// updating wrapping running accumulators `(ax, ay)`.
pub fn unpack_delta_chunk(src: &[u8], ax: &mut i32, ay: &mut i32, out: &mut [f32]) -> usize {
    let pairs = (src.len() / 8).min(out.len() / 2);
    let mut x = *ax;
    let mut y = *ay;
    for i in 0..pairs {
        let base = i * 8;
        let dx = i32::from_le_bytes([src[base], src[base + 1], src[base + 2], src[base + 3]]);
        let dy = i32::from_le_bytes([src[base + 4], src[base + 5], src[base + 6], src[base + 7]]);
        x = x.wrapping_add(dx);
        y = y.wrapping_add(dy);
        out[2 * i] = x as f32;
        out[2 * i + 1] = y as f32;
    }
    *ax = x;
    *ay = y;
    pairs
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn inflate_roundtrip_and_guards() {
        // Build a valid zlib payload containing 200 bytes.
        let mut payload = Vec::with_capacity(200);
        for i in 0..200u8 {
            payload.push(i.wrapping_mul(3));
        }
        let z = miniz_oxide::deflate::compress_to_vec_zlib(&payload, 6);
        let mut raw = Vec::with_capacity(6 + z.len());
        raw.extend_from_slice(b"SPRT");
        raw.push(6);
        raw.push(1);
        raw.extend_from_slice(&z);

        let out = inflate_sprt(&raw).unwrap();
        assert_eq!(out, payload);

        // Bad magic / bad version / truncated
        let mut bad = raw.clone();
        bad[0] = b'X';
        assert!(inflate_sprt(&bad).is_none());
        let mut badv = raw.clone();
        badv[4] = 9;
        assert!(inflate_sprt(&badv).is_none());
        assert!(inflate_sprt(&raw[..raw.len() - 4]).is_none());
    }

    #[test]
    fn delta_unpack_accumulates_and_wraps() {
        let deltas: [(i32, i32); 4] = [(100, -50), (-25, 75), (i32::MAX, 0), (2, -25)];
        let mut src = Vec::new();
        for &(dx, dy) in &deltas {
            src.extend_from_slice(&dx.to_le_bytes());
            src.extend_from_slice(&dy.to_le_bytes());
        }
        let mut ax = 0i32;
        let mut ay = 0i32;
        let mut out = [0f32; 8];
        assert_eq!(unpack_delta_chunk(&src, &mut ax, &mut ay, &mut out), 4);
        assert_eq!(out[0], 100.0);
        assert_eq!(out[1], -50.0);
        assert_eq!(out[2], 75.0);
        assert_eq!(out[3], 25.0);
        let x2 = 75i32.wrapping_add(i32::MAX);
        assert_eq!(out[4], x2 as f32);
        assert_eq!(out[5], 25.0);
        let x3 = x2.wrapping_add(2);
        assert_eq!(out[6], x3 as f32);
        assert_eq!(out[7], 0.0);
    }
}
