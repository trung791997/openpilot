#include "neon_blur.h"

#include <stdlib.h>
#include <string.h>

#if defined(__ARM_NEON) || defined(__ARM_NEON__) || defined(__aarch64__)
#include <arm_neon.h>
#define USE_NEON 1
#else
#define USE_NEON 0
#endif

/* Single horizontal box blur pass (RGBA_8888 bytes, edge-clamped, fixed-point reciprocal). */
static void box_blur_h(const uint8_t *src, uint8_t *dst, int w, int h,
                       int src_stride, int dst_stride, int r, uint32_t recip) {
  for (int y = 0; y < h; y++) {
    const uint8_t *row_s = src + (size_t)y * (size_t)src_stride;
    uint8_t *row_d = dst + (size_t)y * (size_t)dst_stride;

#if USE_NEON
    uint32x4_t fv = {row_s[0], row_s[1], row_s[2], 255u};
    uint32x4_t lv = {row_s[(w - 1) * 4 + 0], row_s[(w - 1) * 4 + 1],
                     row_s[(w - 1) * 4 + 2], 255u};
    uint32x4_t acc = vmulq_n_u32(fv, (uint32_t)(r + 1));
    for (int j = 0; j < r; j++) {
      int cx = (j < w) ? j : (w - 1);
      uint32x4_t px = {row_s[cx * 4 + 0], row_s[cx * 4 + 1], row_s[cx * 4 + 2], 255u};
      acc = vaddq_u32(acc, px);
    }
    for (int x = 0; x < w; x++) {
      int rx = x + r;
      int lx = x - r - 1;
      uint32x4_t pr = (rx < w)
          ? (uint32x4_t){row_s[rx * 4 + 0], row_s[rx * 4 + 1], row_s[rx * 4 + 2], 255u}
          : lv;
      uint32x4_t pl = (lx >= 0)
          ? (uint32x4_t){row_s[lx * 4 + 0], row_s[lx * 4 + 1], row_s[lx * 4 + 2], 255u}
          : fv;
      if (x > 0) acc = vsubq_u32(vaddq_u32(acc, pr), pl);
      uint32x4_t out = vshrq_n_u32(vmulq_n_u32(acc, recip), 16);
      row_d[x * 4 + 0] = (uint8_t)vgetq_lane_u32(out, 0);
      row_d[x * 4 + 1] = (uint8_t)vgetq_lane_u32(out, 1);
      row_d[x * 4 + 2] = (uint8_t)vgetq_lane_u32(out, 2);
      row_d[x * 4 + 3] = 255u;
    }
#else
    uint32_t fr = row_s[0], fg = row_s[1], fb = row_s[2];
    uint32_t lr = row_s[(w - 1) * 4 + 0], lg = row_s[(w - 1) * 4 + 1], lb = row_s[(w - 1) * 4 + 2];
    uint32_t ar = fr * (uint32_t)(r + 1), ag = fg * (uint32_t)(r + 1), ab = fb * (uint32_t)(r + 1);
    for (int j = 0; j < r; j++) {
      int cx = (j < w) ? j : (w - 1);
      ar += row_s[cx * 4 + 0]; ag += row_s[cx * 4 + 1]; ab += row_s[cx * 4 + 2];
    }
    for (int x = 0; x < w; x++) {
      if (x > 0) {
        int rx = x + r;
        int lx = x - r - 1;
        ar += (rx < w) ? row_s[rx * 4 + 0] : lr;
        ag += (rx < w) ? row_s[rx * 4 + 1] : lg;
        ab += (rx < w) ? row_s[rx * 4 + 2] : lb;
        ar -= (lx >= 0) ? row_s[lx * 4 + 0] : fr;
        ag -= (lx >= 0) ? row_s[lx * 4 + 1] : fg;
        ab -= (lx >= 0) ? row_s[lx * 4 + 2] : fb;
      }
      row_d[x * 4 + 0] = (uint8_t)((ar * recip) >> 16);
      row_d[x * 4 + 1] = (uint8_t)((ag * recip) >> 16);
      row_d[x * 4 + 2] = (uint8_t)((ab * recip) >> 16);
      row_d[x * 4 + 3] = 255u;
    }
#endif
  }
}

/* Vectorized vertical box blur pass processing 8 bytes (2 RGBA pixels) or 16 bytes (4 RGBA pixels)
 * at a time using NEON 16-bit lane accumulators. */
static void box_blur_v(const uint8_t *src, uint8_t *dst, int w, int h,
                       int src_stride, int dst_stride, int r, uint32_t recip) {
  int row_bytes = w * 4;
#if USE_NEON
  int x = 0;
  for (; x + 8 <= row_bytes; x += 8) {
    uint8x8_t fv8 = vld1_u8(src + x);
    uint8x8_t lv8 = vld1_u8(src + (size_t)(h - 1) * (size_t)src_stride + x);
    uint16x8_t acc = vmulq_n_u16(vmovl_u8(fv8), (uint16_t)(r + 1));
    for (int j = 0; j < r; j++) {
      int cy = (j < h) ? j : (h - 1);
      uint8x8_t pv8 = vld1_u8(src + (size_t)cy * (size_t)src_stride + x);
      acc = vaddq_u16(acc, vmovl_u8(pv8));
    }
    uint32x4_t acc_lo = vmovl_u16(vget_low_u16(acc));
    uint32x4_t acc_hi = vmovl_u16(vget_high_u16(acc));
    uint16x8_t fv16 = vmovl_u8(fv8);
    uint16x8_t lv16 = vmovl_u8(lv8);

    for (int y = 0; y < h; y++) {
      if (y > 0) {
        int ry = y + r;
        int ly = y - r - 1;
        uint16x8_t pr = (ry < h)
            ? vmovl_u8(vld1_u8(src + (size_t)ry * (size_t)src_stride + x))
            : lv16;
        uint16x8_t pl = (ly >= 0)
            ? vmovl_u8(vld1_u8(src + (size_t)ly * (size_t)src_stride + x))
            : fv16;
        uint32x4_t pr_lo = vmovl_u16(vget_low_u16(pr));
        uint32x4_t pr_hi = vmovl_u16(vget_high_u16(pr));
        uint32x4_t pl_lo = vmovl_u16(vget_low_u16(pl));
        uint32x4_t pl_hi = vmovl_u16(vget_high_u16(pl));
        acc_lo = vsubq_u32(vaddq_u32(acc_lo, pr_lo), pl_lo);
        acc_hi = vsubq_u32(vaddq_u32(acc_hi, pr_hi), pl_hi);
      }
      uint16x4_t o_lo = vshrn_n_u32(vmulq_n_u32(acc_lo, recip), 16);
      uint16x4_t o_hi = vshrn_n_u32(vmulq_n_u32(acc_hi, recip), 16);
      uint8x8_t o8 = vqmovn_u16(vcombine_u16(o_lo, o_hi));
      vst1_u8(dst + (size_t)y * (size_t)dst_stride + x, o8);
    }
  }
  for (; x < row_bytes; x += 4) {
    for (int ch = 0; ch < 3; ch++) {
      uint32_t fv = src[x + ch];
      uint32_t lv = src[(size_t)(h - 1) * (size_t)src_stride + x + ch];
      uint32_t acc = fv * (uint32_t)(r + 1);
      for (int j = 0; j < r; j++) {
        int cy = (j < h) ? j : (h - 1);
        acc += src[(size_t)cy * (size_t)src_stride + x + ch];
      }
      for (int y = 0; y < h; y++) {
        if (y > 0) {
          int ry = y + r;
          int ly = y - r - 1;
          acc += (ry < h) ? src[(size_t)ry * (size_t)src_stride + x + ch] : lv;
          acc -= (ly >= 0) ? src[(size_t)ly * (size_t)src_stride + x + ch] : fv;
        }
        dst[(size_t)y * (size_t)dst_stride + x + ch] = (uint8_t)((acc * recip) >> 16);
      }
    }
    for (int y = 0; y < h; y++) dst[(size_t)y * (size_t)dst_stride + x + 3] = 255u;
  }
#else
  for (int x = 0; x < row_bytes; x += 4) {
    for (int ch = 0; ch < 3; ch++) {
      uint32_t fv = src[x + ch];
      uint32_t lv = src[(size_t)(h - 1) * (size_t)src_stride + x + ch];
      uint32_t acc = fv * (uint32_t)(r + 1);
      for (int j = 0; j < r; j++) {
        int cy = (j < h) ? j : (h - 1);
        acc += src[(size_t)cy * (size_t)src_stride + x + ch];
      }
      for (int y = 0; y < h; y++) {
        if (y > 0) {
          int ry = y + r;
          int ly = y - r - 1;
          acc += (ry < h) ? src[(size_t)ry * (size_t)src_stride + x + ch] : lv;
          acc -= (ly >= 0) ? src[(size_t)ly * (size_t)src_stride + x + ch] : fv;
        }
        dst[(size_t)y * (size_t)dst_stride + x + ch] = (uint8_t)((acc * recip) >> 16);
      }
    }
    for (int y = 0; y < h; y++) dst[(size_t)y * (size_t)dst_stride + x + 3] = 255u;
  }
#endif
}

/* Final saturation boost (~1.28x) + Cielo dark/light scrim grade (alpha always 0xFF). */
static void apply_cielo_grade(uint8_t *pixels, int w, int h, int stride_bytes, int dark_mode) {
  const int sat_q8 = 328; /* 1.28 * 256 */
  const int gain = dark_mode ? 138 : 102;  /* 0.54x dark / 0.40x light */
  const int fl_r = dark_mode ? 12 : 143;   /* #12151A * 0.46 / #EEF2F5 * 0.60 */
  const int fl_g = dark_mode ? 14 : 145;
  const int fl_b = dark_mode ? 17 : 147;
#if USE_NEON
  const int16x4_t v_zero4 = vdup_n_s16(0);
  const int16x4_t v_255_4 = vdup_n_s16(255);
  const int16x8_t v_gain = vdupq_n_s16((int16_t)gain);
  const int16x8_t v_fl_r = vdupq_n_s16((int16_t)fl_r);
  const int16x8_t v_fl_g = vdupq_n_s16((int16_t)fl_g);
  const int16x8_t v_fl_b = vdupq_n_s16((int16_t)fl_b);

  for (int y = 0; y < h; y++) {
    uint8_t *row = pixels + (size_t)y * (size_t)stride_bytes;
    int x = 0;
    for (; x + 8 <= w; x += 8) {
      uint8x8x4_t px = vld4_u8(row + x * 4);
      uint16x8_t ru = vmovl_u8(px.val[0]);
      uint16x8_t gu = vmovl_u8(px.val[1]);
      uint16x8_t bu = vmovl_u8(px.val[2]);

      /* BT.601 unsigned luma: max 255*(77+150+29) = 65280 <= 65535 (zero overflow). */
      uint16x8_t luma_u = vshrq_n_u16(
          vaddq_u16(vaddq_u16(vmulq_n_u16(ru, 77), vmulq_n_u16(gu, 150)),
                    vmulq_n_u16(bu, 29)),
          8);

      int16x8_t r = vreinterpretq_s16_u16(ru);
      int16x8_t g = vreinterpretq_s16_u16(gu);
      int16x8_t b = vreinterpretq_s16_u16(bu);
      int16x8_t luma = vreinterpretq_s16_u16(luma_u);

      /* 32-bit widening saturation boost around luma (prevents int16 overflow). */
      int16x4_t r_lo = vadd_s16(vget_low_s16(luma),
          vshrn_n_s32(vmull_n_s16(vsub_s16(vget_low_s16(r), vget_low_s16(luma)), sat_q8), 8));
      int16x4_t r_hi = vadd_s16(vget_high_s16(luma),
          vshrn_n_s32(vmull_n_s16(vsub_s16(vget_high_s16(r), vget_high_s16(luma)), sat_q8), 8));
      int16x4_t g_lo = vadd_s16(vget_low_s16(luma),
          vshrn_n_s32(vmull_n_s16(vsub_s16(vget_low_s16(g), vget_low_s16(luma)), sat_q8), 8));
      int16x4_t g_hi = vadd_s16(vget_high_s16(luma),
          vshrn_n_s32(vmull_n_s16(vsub_s16(vget_high_s16(g), vget_high_s16(luma)), sat_q8), 8));
      int16x4_t b_lo = vadd_s16(vget_low_s16(luma),
          vshrn_n_s32(vmull_n_s16(vsub_s16(vget_low_s16(b), vget_low_s16(luma)), sat_q8), 8));
      int16x4_t b_hi = vadd_s16(vget_high_s16(luma),
          vshrn_n_s32(vmull_n_s16(vsub_s16(vget_high_s16(b), vget_high_s16(luma)), sat_q8), 8));

      r_lo = vmax_s16(v_zero4, vmin_s16(v_255_4, r_lo));
      r_hi = vmax_s16(v_zero4, vmin_s16(v_255_4, r_hi));
      g_lo = vmax_s16(v_zero4, vmin_s16(v_255_4, g_lo));
      g_hi = vmax_s16(v_zero4, vmin_s16(v_255_4, g_hi));
      b_lo = vmax_s16(v_zero4, vmin_s16(v_255_4, b_lo));
      b_hi = vmax_s16(v_zero4, vmin_s16(v_255_4, b_hi));

      r = vcombine_s16(r_lo, r_hi);
      g = vcombine_s16(g_lo, g_hi);
      b = vcombine_s16(b_lo, b_hi);

      /* Scrim blend (255 * 138 = 35190 -> use 32-bit widening multiply). */
      r = vaddq_s16(vcombine_s16(
          vshrn_n_s32(vmull_s16(vget_low_s16(r), vget_low_s16(v_gain)), 8),
          vshrn_n_s32(vmull_s16(vget_high_s16(r), vget_high_s16(v_gain)), 8)), v_fl_r);
      g = vaddq_s16(vcombine_s16(
          vshrn_n_s32(vmull_s16(vget_low_s16(g), vget_low_s16(v_gain)), 8),
          vshrn_n_s32(vmull_s16(vget_high_s16(g), vget_high_s16(v_gain)), 8)), v_fl_g);
      b = vaddq_s16(vcombine_s16(
          vshrn_n_s32(vmull_s16(vget_low_s16(b), vget_low_s16(v_gain)), 8),
          vshrn_n_s32(vmull_s16(vget_high_s16(b), vget_high_s16(v_gain)), 8)), v_fl_b);

      px.val[0] = vqmovun_s16(r);
      px.val[1] = vqmovun_s16(g);
      px.val[2] = vqmovun_s16(b);
      px.val[3] = vdup_n_u8(255u);
      vst4_u8(row + x * 4, px);
    }
    for (; x < w; x++) {
      int r = row[x * 4 + 0];
      int g = row[x * 4 + 1];
      int b = row[x * 4 + 2];
      int luma = (77 * r + 150 * g + 29 * b) >> 8;
      r = luma + (((r - luma) * sat_q8) >> 8);
      g = luma + (((g - luma) * sat_q8) >> 8);
      b = luma + (((b - luma) * sat_q8) >> 8);
      if (r < 0) r = 0; else if (r > 255) r = 255;
      if (g < 0) g = 0; else if (g > 255) g = 255;
      if (b < 0) b = 0; else if (b > 255) b = 255;
      r = ((r * gain) >> 8) + fl_r;
      g = ((g * gain) >> 8) + fl_g;
      b = ((b * gain) >> 8) + fl_b;
      row[x * 4 + 0] = (uint8_t)(r > 255 ? 255 : r);
      row[x * 4 + 1] = (uint8_t)(g > 255 ? 255 : g);
      row[x * 4 + 2] = (uint8_t)(b > 255 ? 255 : b);
      row[x * 4 + 3] = 255u;
    }
  }
#else
  for (int y = 0; y < h; y++) {
    uint8_t *row = pixels + (size_t)y * (size_t)stride_bytes;
    for (int x = 0; x < w; x++) {
      int r = row[x * 4 + 0];
      int g = row[x * 4 + 1];
      int b = row[x * 4 + 2];
      int luma = (77 * r + 150 * g + 29 * b) >> 8;
      r = luma + (((r - luma) * sat_q8) >> 8);
      g = luma + (((g - luma) * sat_q8) >> 8);
      b = luma + (((b - luma) * sat_q8) >> 8);
      if (r < 0) r = 0; else if (r > 255) r = 255;
      if (g < 0) g = 0; else if (g > 255) g = 255;
      if (b < 0) b = 0; else if (b > 255) b = 255;
      r = ((r * gain) >> 8) + fl_r;
      g = ((g * gain) >> 8) + fl_g;
      b = ((b * gain) >> 8) + fl_b;
      row[x * 4 + 0] = (uint8_t)(r > 255 ? 255 : r);
      row[x * 4 + 1] = (uint8_t)(g > 255 ? 255 : g);
      row[x * 4 + 2] = (uint8_t)(b > 255 ? 255 : b);
      row[x * 4 + 3] = 255u;
    }
  }
#endif
}

int neon_blur_rgba8888(uint8_t *pixels, int w, int h, int stride_bytes,
                       int radius, int dark_mode) {
  if (!pixels || w < 2 || h < 2 || stride_bytes < w * 4) return -1;
  int r = radius;
  if (r < 1) r = 1;
  if (r > 24) r = 24;
  int max_r = (w < h ? w : h) - 1;
  if (r > max_r) r = max_r;
  if (r < 1) return -1;

  int tmp_stride = w * 4;
  uint8_t *tmp = (uint8_t *)malloc((size_t)tmp_stride * (size_t)h);
  if (!tmp) return -1;

  uint32_t div = (uint32_t)(2 * r + 1);
  uint32_t recip = (65536u + (div >> 1)) / div;

  /* 3-pass separable box blur approximates a true Gaussian kernel. */
  for (int pass = 0; pass < 3; pass++) {
    box_blur_h(pixels, tmp, w, h, stride_bytes, tmp_stride, r, recip);
    box_blur_v(tmp, pixels, w, h, tmp_stride, stride_bytes, r, recip);
  }
  free(tmp);

  apply_cielo_grade(pixels, w, h, stride_bytes, dark_mode ? 1 : 0);
  return 0;
}
