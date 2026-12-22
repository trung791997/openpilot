#[cfg(target_os = "android")]
use core::ffi::c_void;

pub const GL_TRIANGLES: u32 = 0x0004;
pub const GL_UNSIGNED_SHORT: u32 = 0x1403;
pub const GL_FLOAT: u32 = 0x1406;

#[cfg(target_os = "android")]
#[link(name = "GLESv2")]
extern "C" {
    fn glUniform1f(location: i32, x: f32);
    fn glUniform4f(location: i32, x: f32, y: f32, z: f32, w: f32);
    fn glVertexAttribPointer(
        indx: u32,
        size: i32,
        type_: u32,
        normalized: u8,
        stride: i32,
        ptr: *const c_void,
    );
    fn glDrawElements(mode: u32, count: i32, type_: u32, indices: *const c_void);
}

pub trait GlBackend {
    fn uniform1f(&mut self, location: i32, x: f32);
    fn uniform4f(&mut self, location: i32, x: f32, y: f32, z: f32, w: f32);
    fn vertex_attrib_pointer(
        &mut self,
        indx: u32,
        size: i32,
        type_: u32,
        normalized: u8,
        stride: i32,
        offset_bytes: usize,
    );
    fn draw_elements(&mut self, mode: u32, count: i32, type_: u32, offset_bytes: usize);
}

#[cfg(target_os = "android")]
pub struct AndroidGl;

#[cfg(target_os = "android")]
impl GlBackend for AndroidGl {
    #[inline]
    fn uniform1f(&mut self, location: i32, x: f32) {
        unsafe { glUniform1f(location, x) }
    }

    #[inline]
    fn uniform4f(&mut self, location: i32, x: f32, y: f32, z: f32, w: f32) {
        unsafe { glUniform4f(location, x, y, z, w) }
    }

    #[inline]
    fn vertex_attrib_pointer(
        &mut self,
        indx: u32,
        size: i32,
        type_: u32,
        normalized: u8,
        stride: i32,
        offset_bytes: usize,
    ) {
        unsafe {
            glVertexAttribPointer(
                indx,
                size,
                type_,
                normalized,
                stride,
                offset_bytes as *const c_void,
            );
        }
    }

    #[inline]
    fn draw_elements(&mut self, mode: u32, count: i32, type_: u32, offset_bytes: usize) {
        unsafe {
            glDrawElements(mode, count, type_, offset_bytes as *const c_void);
        }
    }
}

#[derive(Clone, Copy)]
pub struct LineGroupConfig {
    pub l_r: i32,
    pub l_rf: i32,
    pub l_color: i32,
    pub l_seg: i32,
    pub l_c: i32,
    pub l_e: i32,
    pub stride: i32,
    pub max_quads: i32,
    pub half_width: f32,
    pub r: f32,
    pub g: f32,
    pub b: f32,
    pub a: f32,
}

#[derive(Clone, Copy, Default, Debug, PartialEq, Eq)]
pub struct DrawStats {
    pub draws: i32,
    pub ptrs: i32,
    pub quads: i32,
}

impl LineGroupConfig {
    #[inline]
    pub fn is_valid(&self) -> bool {
        self.l_seg >= 0
            && self.l_c >= 0
            && self.l_e >= -1
            && self.stride >= 36
            && self.max_quads > 0
            && self.max_quads <= 16384
    }
}

/// Set per-group road uniforms once before dispatching run slices.
#[inline]
pub fn bind_line_group_uniforms<B: GlBackend>(gl: &mut B, cfg: &LineGroupConfig) {
    gl.uniform1f(cfg.l_r, cfg.half_width);
    gl.uniform1f(cfg.l_rf, cfg.half_width);
    gl.uniform4f(cfg.l_color, cfg.r, cfg.g, cfg.b, cfg.a);
}

/// Dispatch a slice of (r_start, r_len) quad runs against the bound road VBO/IBO,
/// matching `GlRoads.lines` page-splitting and vertex-attribute pointer caching.
pub fn dispatch_line_runs<B: GlBackend>(
    gl: &mut B,
    cfg: &LineGroupConfig,
    r_start: &[i32],
    r_len: &[i32],
    ptr_page: &mut i32,
    stats: &mut DrawStats,
) {
    let n = r_start.len().min(r_len.len());
    let max_q = cfg.max_quads;
    let stride = cfg.stride;
    let stride_u = stride as usize;

    for i in 0..n {
        let mut st = r_start[i];
        let mut left = r_len[i];
        if st < 0 || left <= 0 {
            continue;
        }
        while left > 0 {
            let page = (st / max_q) * max_q;
            let Some(page_end) = page.checked_add(max_q) else {
                break;
            };
            let room = page_end - st;
            if room <= 0 {
                break;
            }
            if page != *ptr_page {
                let Some(base) = (page as usize).checked_mul(4).and_then(|v| v.checked_mul(stride_u))
                else {
                    break;
                };
                gl.vertex_attrib_pointer(cfg.l_seg as u32, 4, GL_FLOAT, 0, stride, base);
                gl.vertex_attrib_pointer(cfg.l_c as u32, 3, GL_FLOAT, 0, stride, base + 16);
                if cfg.l_e >= 0 {
                    gl.vertex_attrib_pointer(cfg.l_e as u32, 2, GL_FLOAT, 0, stride, base + 28);
                }
                *ptr_page = page;
                stats.ptrs = stats.ptrs.saturating_add(1);
            }
            let q = left.min(room);
            let idx_off = ((st - page) as usize).saturating_mul(12);
            gl.draw_elements(GL_TRIANGLES, q * 6, GL_UNSIGNED_SHORT, idx_off);
            stats.draws = stats.draws.saturating_add(1);
            stats.quads = stats.quads.saturating_add(q);
            st = st.saturating_add(q);
            left -= q;
        }
    }
}

/// Direct C ABI entry point for native Android EGL/GLES2 testing and benchmarking.
#[cfg(target_os = "android")]
#[no_mangle]
pub unsafe extern "C" fn civic_gles2_draw_line_group(
    l_r: i32,
    l_rf: i32,
    l_color: i32,
    l_seg: i32,
    l_c: i32,
    l_e: i32,
    stride: i32,
    max_quads: i32,
    half_width: f32,
    r: f32,
    g: f32,
    b: f32,
    a: f32,
    r_start: *const i32,
    r_len: *const i32,
    run_count: i32,
    state_out4: *mut i32,
) -> i32 {
    if r_start.is_null() || r_len.is_null() || state_out4.is_null() || run_count < 0 {
        return 0;
    }
    let cfg = LineGroupConfig {
        l_r,
        l_rf,
        l_color,
        l_seg,
        l_c,
        l_e,
        stride,
        max_quads,
        half_width,
        r,
        g,
        b,
        a,
    };
    if !cfg.is_valid() {
        return 0;
    }
    let state = core::slice::from_raw_parts_mut(state_out4, 4);
    let mut ptr_page = state[0];
    let mut stats = DrawStats::default();
    if run_count > 0 {
        let mut gl = AndroidGl;
        bind_line_group_uniforms(&mut gl, &cfg);
        let starts = core::slice::from_raw_parts(r_start, run_count as usize);
        let lens = core::slice::from_raw_parts(r_len, run_count as usize);
        dispatch_line_runs(&mut gl, &cfg, starts, lens, &mut ptr_page, &mut stats);
    }
    state[0] = ptr_page;
    state[1] = stats.draws;
    state[2] = stats.ptrs;
    state[3] = stats.quads;
    1
}

#[cfg(test)]
mod tests {
    use super::*;
    use alloc::vec::Vec;

    #[derive(Debug, PartialEq)]
    enum GlCall {
        U1f(i32, u32),
        U4f(i32, [u32; 4]),
        VAttr(u32, i32, usize),
        Draw(i32, usize),
    }

    #[derive(Default)]
    struct MockGl {
        calls: Vec<GlCall>,
    }

    impl GlBackend for MockGl {
        fn uniform1f(&mut self, location: i32, x: f32) {
            self.calls.push(GlCall::U1f(location, x.to_bits()));
        }
        fn uniform4f(&mut self, location: i32, x: f32, y: f32, z: f32, w: f32) {
            self.calls.push(GlCall::U4f(
                location,
                [x.to_bits(), y.to_bits(), z.to_bits(), w.to_bits()],
            ));
        }
        fn vertex_attrib_pointer(
            &mut self,
            indx: u32,
            size: i32,
            type_: u32,
            normalized: u8,
            _stride: i32,
            offset_bytes: usize,
        ) {
            assert_eq!(type_, GL_FLOAT);
            assert_eq!(normalized, 0);
            self.calls.push(GlCall::VAttr(indx, size, offset_bytes));
        }
        fn draw_elements(&mut self, mode: u32, count: i32, type_: u32, offset_bytes: usize) {
            assert_eq!(mode, GL_TRIANGLES);
            assert_eq!(type_, GL_UNSIGNED_SHORT);
            self.calls.push(GlCall::Draw(count, offset_bytes));
        }
    }

    fn sample_cfg() -> LineGroupConfig {
        LineGroupConfig {
            l_r: 1,
            l_rf: 2,
            l_color: 3,
            l_seg: 0,
            l_c: 1,
            l_e: 2,
            stride: 36,
            max_quads: 16384,
            half_width: 4.5,
            r: 0.2,
            g: 0.4,
            b: 0.6,
            a: 1.0,
        }
    }

    #[test]
    fn single_page_caches_vertex_attrib_pointers() {
        let cfg = sample_cfg();
        let mut gl = MockGl::default();
        let mut ptr_page = -1;
        let mut stats = DrawStats::default();

        bind_line_group_uniforms(&mut gl, &cfg);
        dispatch_line_runs(&mut gl, &cfg, &[10, 50], &[5, 20], &mut ptr_page, &mut stats);

        assert_eq!(ptr_page, 0);
        assert_eq!(stats, DrawStats { draws: 2, ptrs: 1, quads: 25 });
        assert_eq!(
            gl.calls,
            alloc::vec![
                GlCall::U1f(1, 4.5f32.to_bits()),
                GlCall::U1f(2, 4.5f32.to_bits()),
                GlCall::U4f(3, [0.2f32.to_bits(), 0.4f32.to_bits(), 0.6f32.to_bits(), 1.0f32.to_bits()]),
                GlCall::VAttr(0, 4, 0),
                GlCall::VAttr(1, 3, 16),
                GlCall::VAttr(2, 2, 28),
                GlCall::Draw(30, 120),
                GlCall::Draw(120, 600),
            ]
        );
    }

    #[test]
    fn cross_page_run_splits_at_max_quads_boundary() {
        let cfg = sample_cfg();
        let mut gl = MockGl::default();
        let mut ptr_page = 0; // page 0 already bound
        let mut stats = DrawStats::default();

        // Starts 10 quads before page 1 (16384), spans 25 quads -> 10 on page 0 + 15 on page 1
        dispatch_line_runs(&mut gl, &cfg, &[16374], &[25], &mut ptr_page, &mut stats);

        assert_eq!(ptr_page, 16384);
        assert_eq!(stats, DrawStats { draws: 2, ptrs: 1, quads: 25 });
        let p1_base = 16384usize * 4 * 36;
        assert_eq!(
            gl.calls,
            alloc::vec![
                GlCall::Draw(60, 16374 * 12),
                GlCall::VAttr(0, 4, p1_base),
                GlCall::VAttr(1, 3, p1_base + 16),
                GlCall::VAttr(2, 2, p1_base + 28),
                GlCall::Draw(90, 0),
            ]
        );
    }

    #[test]
    fn invalid_and_empty_runs_are_safely_skipped() {
        let mut cfg = sample_cfg();
        assert!(cfg.is_valid());
        cfg.stride = 16;
        assert!(!cfg.is_valid());
        cfg.stride = 36;
        cfg.l_e = -1;
        assert!(cfg.is_valid());
        cfg.l_e = -2;
        assert!(!cfg.is_valid());

        let valid = sample_cfg();
        let mut gl = MockGl::default();
        let mut ptr_page = -1;
        let mut stats = DrawStats::default();
        dispatch_line_runs(&mut gl, &valid, &[-5, 0, 10, i32::MAX - 3], &[10, 0, -3, 10], &mut ptr_page, &mut stats);
        assert_eq!(ptr_page, -1);
        assert_eq!(stats, DrawStats::default());
        assert!(gl.calls.is_empty());
    }
}
