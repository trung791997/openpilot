// Bit-for-bit Douglas-Peucker polyline simplification matching `FreeView.simplify` in Java,
// using zero-allocation stack scratch buffers for typical road polylines (<= 256 points)
// and falling back cleanly to `alloc::vec!` for longer polylines.

use alloc::vec;
#[cfg(test)]
use alloc::vec::Vec;

const STACK_MAX_PTS: usize = 256;

/// Simplifies `n` (x, y) float pairs from `pts` (len >= 2 * n) with tolerance `tol`,
/// writing kept (x, y) pairs into `out` and returning the number of kept floats (2 * kept_pts).
fn simplify_core(
    pts: &[f32],
    n: usize,
    tol: f64,
    keep: &mut [u8],
    stack: &mut [usize],
    out: &mut [f32],
) -> usize {
    if n == 0 {
        return 0;
    }
    if n <= 2 {
        let count = 2 * n;
        out[..count].copy_from_slice(&pts[..count]);
        return count;
    }
    keep[..n].fill(0);
    keep[0] = 1;
    keep[n - 1] = 1;

    let mut top: usize = 0;
    stack[top] = 0;
    top += 1;
    stack[top] = n - 1;
    top += 1;

    // Match Java's `tol2 = tol * tol` (if tol is negative/NaN, guard to 0.0 so nothing crashes).
    let tol2 = if tol.is_finite() && tol > 0.0 { tol * tol } else { 0.0 };

    while top > 0 {
        top -= 1;
        let j = stack[top];
        top -= 1;
        let i = stack[top];

        let ax = pts[2 * i] as f64;
        let ay = pts[2 * i + 1] as f64;
        let dx = (pts[2 * j] as f64) - ax;
        let dy = (pts[2 * j + 1] as f64) - ay;
        let len2 = dx * dx + dy * dy;

        let mut worst = tol2;
        let mut at: isize = -1;

        for m in (i + 1)..j {
            let px = (pts[2 * m] as f64) - ax;
            let py = (pts[2 * m + 1] as f64) - ay;
            let d2 = if len2 == 0.0 {
                px * px + py * py
            } else {
                let mut t = (px * dx + py * dy) / len2;
                if t < 0.0 {
                    t = 0.0;
                } else if t > 1.0 {
                    t = 1.0;
                }
                let qx = px - t * dx;
                let qy = py - t * dy;
                qx * qx + qy * qy
            };
            if d2 > worst {
                worst = d2;
                at = m as isize;
            }
        }

        if at < 0 {
            continue;
        }
        let at_u = at as usize;
        keep[at_u] = 1;
        stack[top] = i;
        top += 1;
        stack[top] = at_u;
        top += 1;
        stack[top] = at_u;
        top += 1;
        stack[top] = j;
        top += 1;
    }

    let mut o = 0usize;
    for m in 0..n {
        if keep[m] != 0 {
            out[o] = pts[2 * m];
            out[o + 1] = pts[2 * m + 1];
            o += 2;
        }
    }
    o
}

/// Simplifies a polyline on the stack when `n <= 256` (zero heap allocation), calling `cb` with
/// the exact output slice `&[f32]`. Falls back to heap buffers for `n > 256`.
pub fn simplify_with<R, F: FnOnce(&[f32]) -> R>(pts: &[f32], n: usize, tol: f64, cb: F) -> R {
    if n <= STACK_MAX_PTS {
        let mut keep = [0u8; STACK_MAX_PTS];
        let mut stack = [0usize; STACK_MAX_PTS * 2];
        let mut out = [0f32; STACK_MAX_PTS * 2];
        let out_len = simplify_core(pts, n, tol, &mut keep, &mut stack, &mut out);
        cb(&out[..out_len])
    } else {
        let mut keep = vec![0u8; n];
        let mut stack = vec![0usize; n * 2];
        let mut out = vec![0f32; n * 2];
        let out_len = simplify_core(pts, n, tol, &mut keep, &mut stack, &mut out);
        cb(&out[..out_len])
    }
}

#[cfg(test)]
pub fn simplify_vec(pts: &[f32], n: usize, tol: f64) -> Vec<f32> {
    simplify_with(pts, n, tol, |s| s.to_vec())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn straight_line_reduces_to_endpoints() {
        let mut line = Vec::with_capacity(200);
        for i in 0..100 {
            line.push(i as f32 * 2.0);
            line.push(i as f32 * 0.5);
        }
        let out = simplify_vec(&line, 100, 1.0);
        assert_eq!(out, vec![0.0, 0.0, 198.0, 49.5]);
    }

    #[test]
    fn sharp_corner_is_preserved() {
        let pts = [0.0f32, 0.0, 50.0, 0.2, 50.0, 20.0, 100.0, 20.1, 150.0, 20.0];
        let out = simplify_vec(&pts, 5, 1.0);
        assert_eq!(out, vec![0.0, 0.0, 50.0, 0.2, 50.0, 20.0, 150.0, 20.0]);
    }

    #[test]
    fn handles_degenerate_and_large_polylines() {
        // n <= 2
        assert_eq!(simplify_vec(&[1.0, 2.0, 3.0, 4.0], 2, 1.0), vec![1.0, 2.0, 3.0, 4.0]);
        // Coincident endpoints (len2 == 0) with bulge in middle
        let loop_pts = [0.0f32, 0.0, 10.0, 0.0, 0.0, 0.0];
        assert_eq!(simplify_vec(&loop_pts, 3, 1.0), vec![0.0, 0.0, 10.0, 0.0, 0.0, 0.0]);
        // Large polyline > STACK_MAX_PTS (exercises heap fallback)
        let n = 600usize;
        let mut big = Vec::with_capacity(n * 2);
        for i in 0..n {
            let x = i as f32;
            let y = if i == 300 { 25.0 } else { 0.0 };
            big.push(x);
            big.push(y);
        }
        let out = simplify_vec(&big, n, 1.0);
        // Should keep start, 299, 300 (peak), 301, and end
        assert_eq!(out, vec![0.0, 0.0, 299.0, 0.0, 300.0, 25.0, 301.0, 0.0, 599.0, 0.0]);
    }
}
