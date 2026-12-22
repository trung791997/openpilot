#include "neon_cull.h"

#include <math.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#if defined(__ARM_NEON) || defined(__ARM_NEON__) || defined(__aarch64__)
#include <arm_neon.h>
#define USE_NEON 1
#else
#define USE_NEON 0
#endif

#define CULL_MARGIN 60.0f
#define CULL_SLACK  1.3f
#define CULL_PAD    1.0f
#define CULL_FLOATS 9

struct NeonCullCtx {
  int groups;
  int count;
  void *raw_mem;

  int32_t *g_from;
  float *bx0, *by0, *bx1, *by1;
  float *cx, *cy, *cr;
  int32_t *c_start, *c_count;

  /* Contiguous SoA candidate buffers (packed in buffer order on rebuild). */
  float *cbx0, *cby0, *cbx1, *cby1;
  float *ccx, *ccy, *ccr;
  int32_t *cc_start, *cc_count;
  int32_t *cand_from;

  int cand_ok;
  float cand_e, cand_n, cand_r;
  int rebuilds;
};

static uint8_t *align16(uint8_t *p) {
  uintptr_t addr = (uintptr_t)p;
  return (uint8_t *)((addr + 15u) & ~(uintptr_t)15u);
}

static size_t pad16(size_t n) {
  return (n + 15u) & ~(size_t)15u;
}

NeonCullCtx *neon_cull_create(int groups, int count, const int32_t *g_from,
                              const float *bx0, const float *by0,
                              const float *bx1, const float *by1,
                              const float *cx, const float *cy, const float *cr,
                              const int32_t *c_start, const int32_t *c_count) {
  if (groups <= 0 || count < 0 || !g_from) return NULL;
  if (count > 0 && (!bx0 || !by0 || !bx1 || !by1 || !cx || !cy || !cr || !c_start || !c_count)) {
    return NULL;
  }

  NeonCullCtx *ctx = (NeonCullCtx *)calloc(1, sizeof(NeonCullCtx));
  if (!ctx) return NULL;
  ctx->groups = groups;
  ctx->count = count;

  /* Allocate one 16-byte aligned block for all scene + candidate SoA arrays. */
  size_t nf = pad16((size_t)(count + 4) * sizeof(float));
  size_t ni = pad16((size_t)(count + 4) * sizeof(int32_t));
  size_t ng = pad16((size_t)(groups + 1) * sizeof(int32_t));
  size_t total = 14u * nf + 4u * ni + 2u * ng + 32u;

  ctx->raw_mem = malloc(total);
  if (!ctx->raw_mem) {
    free(ctx);
    return NULL;
  }

  uint8_t *p = align16((uint8_t *)ctx->raw_mem);
  ctx->g_from    = (int32_t *)p; p += ng;
  ctx->cand_from = (int32_t *)p; p += ng;
  ctx->bx0       = (float *)p;   p += nf;
  ctx->by0       = (float *)p;   p += nf;
  ctx->bx1       = (float *)p;   p += nf;
  ctx->by1       = (float *)p;   p += nf;
  ctx->cx        = (float *)p;   p += nf;
  ctx->cy        = (float *)p;   p += nf;
  ctx->cr        = (float *)p;   p += nf;
  ctx->c_start   = (int32_t *)p; p += ni;
  ctx->c_count   = (int32_t *)p; p += ni;
  ctx->cbx0      = (float *)p;   p += nf;
  ctx->cby0      = (float *)p;   p += nf;
  ctx->cbx1      = (float *)p;   p += nf;
  ctx->cby1      = (float *)p;   p += nf;
  ctx->ccx       = (float *)p;   p += nf;
  ctx->ccy       = (float *)p;   p += nf;
  ctx->ccr       = (float *)p;   p += nf;
  ctx->cc_start  = (int32_t *)p; p += ni;
  ctx->cc_count  = (int32_t *)p; p += ni;

  memcpy(ctx->g_from, g_from, (size_t)(groups + 1) * sizeof(int32_t));
  memset(ctx->cand_from, 0, (size_t)(groups + 1) * sizeof(int32_t));
  if (count > 0) {
    size_t fb = (size_t)count * sizeof(float);
    size_t ib = (size_t)count * sizeof(int32_t);
    memcpy(ctx->bx0, bx0, fb);
    memcpy(ctx->by0, by0, fb);
    memcpy(ctx->bx1, bx1, fb);
    memcpy(ctx->by1, by1, fb);
    memcpy(ctx->cx, cx, fb);
    memcpy(ctx->cy, cy, fb);
    memcpy(ctx->cr, cr, fb);
    memcpy(ctx->c_start, c_start, ib);
    memcpy(ctx->c_count, c_count, ib);
  }
  return ctx;
}

static inline void emit_candidate(NeonCullCtx *ctx, int m, int i) {
  ctx->cbx0[m]     = ctx->bx0[i];
  ctx->cby0[m]     = ctx->by0[i];
  ctx->cbx1[m]     = ctx->bx1[i];
  ctx->cby1[m]     = ctx->by1[i];
  ctx->ccx[m]      = ctx->cx[i];
  ctx->ccy[m]      = ctx->cy[i];
  ctx->ccr[m]      = ctx->cr[i];
  ctx->cc_start[m] = ctx->c_start[i];
  ctx->cc_count[m] = ctx->c_count[i];
}

static void rebuild_candidates(NeonCullCtx *ctx, float ve, float vn, float rad) {
  int m = 0;
#if USE_NEON
  const float32x4_t v_ve = vdupq_n_f32(ve);
  const float32x4_t v_vn = vdupq_n_f32(vn);
  const float32x4_t v_rad = vdupq_n_f32(rad);
#endif
  for (int g = 0; g < ctx->groups; g++) {
    ctx->cand_from[g] = m;
    int i = ctx->g_from[g];
    int end = ctx->g_from[g + 1];
#if USE_NEON
    for (; i + 4 <= end; i += 4) {
      float32x4_t de = vsubq_f32(vld1q_f32(ctx->cx + i), v_ve);
      float32x4_t dn = vsubq_f32(vld1q_f32(ctx->cy + i), v_vn);
      float32x4_t lim = vaddq_f32(v_rad, vld1q_f32(ctx->cr + i));
      float32x4_t d2 = vaddq_f32(vmulq_f32(de, de), vmulq_f32(dn, dn));
      float32x4_t l2 = vmulq_f32(lim, lim);
      uint32x4_t mask = vcleq_f32(d2, l2);
      if (vgetq_lane_u32(mask, 0)) emit_candidate(ctx, m++, i + 0);
      if (vgetq_lane_u32(mask, 1)) emit_candidate(ctx, m++, i + 1);
      if (vgetq_lane_u32(mask, 2)) emit_candidate(ctx, m++, i + 2);
      if (vgetq_lane_u32(mask, 3)) emit_candidate(ctx, m++, i + 3);
    }
#endif
    for (; i < end; i++) {
      float de = ctx->cx[i] - ve;
      float dn = ctx->cy[i] - vn;
      float lim = rad + ctx->cr[i];
      if (de * de + dn * dn <= lim * lim) emit_candidate(ctx, m++, i);
    }
  }
  ctx->cand_from[ctx->groups] = m;
  ctx->cand_e = ve;
  ctx->cand_n = vn;
  ctx->cand_r = rad;
  ctx->cand_ok = 1;
  ctx->rebuilds++;
}

static inline void emit_run(int32_t *r_start, int32_t *r_len, int g_base, int *r,
                            int32_t cs, int32_t cc) {
  int idx = *r;
  if (idx > g_base && r_start[idx - 1] + r_len[idx - 1] == cs) {
    r_len[idx - 1] += cc;
  } else {
    r_start[idx] = cs;
    r_len[idx] = cc;
    *r = idx + 1;
  }
}

int neon_cull_run(NeonCullCtx *ctx, float ce, float cn, float ch, float sh, float ik,
                  float x0, float x1, float z0, float z1, int gap,
                  int32_t *out_r_start, int32_t *out_r_len, int32_t *out_r_from,
                  int32_t out_meta3[3]) {
  if (!ctx || !out_r_start || !out_r_len || !out_r_from || !out_meta3) return 0;

  float k = 1.0f / ik;
  float mx = (x0 + x1) / 2.0f;
  float mz = (z0 + z1) / 2.0f;
  float rv = (float)hypot((double)(x1 - x0), (double)(z1 - z0)) / 2.0f + CULL_MARGIN;
  float ve = ce + (mx * ch + mz * sh) * k;
  float vn = cn + (mz * ch - mx * sh) * k;
  float vr = rv * k;
  float me = ve - ctx->cand_e;
  float mn = vn - ctx->cand_n;
  if (!ctx->cand_ok || (float)sqrt((double)(me * me + mn * mn)) + vr > ctx->cand_r) {
    rebuild_candidates(ctx, ve, vn, vr * CULL_SLACK);
  }

  int r = 0;
#if USE_NEON
  const float32x4_t v_ce  = vdupq_n_f32(ce);
  const float32x4_t v_cn  = vdupq_n_f32(cn);
  const float32x4_t v_ch  = vdupq_n_f32(ch);
  const float32x4_t v_sh  = vdupq_n_f32(sh);
  const float32x4_t v_ik  = vdupq_n_f32(ik);
  const float32x4_t v_pad = vdupq_n_f32(CULL_PAD);
  const float32x4_t v_x0  = vdupq_n_f32(x0);
  const float32x4_t v_x1  = vdupq_n_f32(x1);
  const float32x4_t v_z0  = vdupq_n_f32(z0);
  const float32x4_t v_z1  = vdupq_n_f32(z1);
#endif

  for (int g = 0; g < ctx->groups; g++) {
    int g_base = r;
    out_r_from[g] = r;
    int c = ctx->cand_from[g];
    int c_end = ctx->cand_from[g + 1];

#if USE_NEON
    for (; c + 4 <= c_end; c += 4) {
      /* 1. Circle quick-reject (4 pieces in parallel). */
      float32x4_t de = vsubq_f32(vld1q_f32(ctx->ccx + c), v_ce);
      float32x4_t dn = vsubq_f32(vld1q_f32(ctx->ccy + c), v_cn);
      float32x4_t rr = vaddq_f32(vmulq_f32(vld1q_f32(ctx->ccr + c), v_ik), v_pad);
      float32x4_t x  = vmulq_f32(vsubq_f32(vmulq_f32(de, v_ch), vmulq_f32(dn, v_sh)), v_ik);
      float32x4_t z  = vmulq_f32(vaddq_f32(vmulq_f32(de, v_sh), vmulq_f32(dn, v_ch)), v_ik);
      uint32x4_t keep = vandq_u32(
          vandq_u32(vcgeq_f32(vaddq_f32(x, rr), v_x0), vcleq_f32(vsubq_f32(x, rr), v_x1)),
          vandq_u32(vcgeq_f32(vaddq_f32(z, rr), v_z0), vcleq_f32(vsubq_f32(z, rr), v_z1)));

      uint32_t any = vgetq_lane_u32(keep, 0) | vgetq_lane_u32(keep, 1)
                   | vgetq_lane_u32(keep, 2) | vgetq_lane_u32(keep, 3);
      if (!any) continue;

      /* 2. Exact 4-corner AABB test in car frame (4 pieces in parallel). */
      float32x4_t e0 = vsubq_f32(vld1q_f32(ctx->cbx0 + c), v_ce);
      float32x4_t e1 = vsubq_f32(vld1q_f32(ctx->cbx1 + c), v_ce);
      float32x4_t n0 = vsubq_f32(vld1q_f32(ctx->cby0 + c), v_cn);
      float32x4_t n1 = vsubq_f32(vld1q_f32(ctx->cby1 + c), v_cn);

      float32x4_t xa = vmulq_f32(vsubq_f32(vmulq_f32(e0, v_ch), vmulq_f32(n0, v_sh)), v_ik);
      float32x4_t xb = vmulq_f32(vsubq_f32(vmulq_f32(e1, v_ch), vmulq_f32(n0, v_sh)), v_ik);
      float32x4_t xc = vmulq_f32(vsubq_f32(vmulq_f32(e1, v_ch), vmulq_f32(n1, v_sh)), v_ik);
      float32x4_t xd = vmulq_f32(vsubq_f32(vmulq_f32(e0, v_ch), vmulq_f32(n1, v_sh)), v_ik);
      float32x4_t lo_x = vminq_f32(vminq_f32(xa, xb), vminq_f32(xc, xd));
      float32x4_t hi_x = vmaxq_f32(vmaxq_f32(xa, xb), vmaxq_f32(xc, xd));
      keep = vandq_u32(keep, vandq_u32(vcgeq_f32(hi_x, v_x0), vcleq_f32(lo_x, v_x1)));

      float32x4_t za = vmulq_f32(vaddq_f32(vmulq_f32(e0, v_sh), vmulq_f32(n0, v_ch)), v_ik);
      float32x4_t zb = vmulq_f32(vaddq_f32(vmulq_f32(e1, v_sh), vmulq_f32(n0, v_ch)), v_ik);
      float32x4_t zc = vmulq_f32(vaddq_f32(vmulq_f32(e1, v_sh), vmulq_f32(n1, v_ch)), v_ik);
      float32x4_t zd = vmulq_f32(vaddq_f32(vmulq_f32(e0, v_sh), vmulq_f32(n1, v_ch)), v_ik);
      float32x4_t lo_z = vminq_f32(vminq_f32(za, zb), vminq_f32(zc, zd));
      float32x4_t hi_z = vmaxq_f32(vmaxq_f32(za, zb), vmaxq_f32(zc, zd));
      keep = vandq_u32(keep, vandq_u32(vcgeq_f32(hi_z, v_z0), vcleq_f32(lo_z, v_z1)));

      if (vgetq_lane_u32(keep, 0)) emit_run(out_r_start, out_r_len, g_base, &r, ctx->cc_start[c + 0], ctx->cc_count[c + 0]);
      if (vgetq_lane_u32(keep, 1)) emit_run(out_r_start, out_r_len, g_base, &r, ctx->cc_start[c + 1], ctx->cc_count[c + 1]);
      if (vgetq_lane_u32(keep, 2)) emit_run(out_r_start, out_r_len, g_base, &r, ctx->cc_start[c + 2], ctx->cc_count[c + 2]);
      if (vgetq_lane_u32(keep, 3)) emit_run(out_r_start, out_r_len, g_base, &r, ctx->cc_start[c + 3], ctx->cc_count[c + 3]);
    }
#endif

    for (; c < c_end; c++) {
      float de = ctx->ccx[c] - ce;
      float dn = ctx->ccy[c] - cn;
      float rr = ctx->ccr[c] * ik + CULL_PAD;
      float x = (de * ch - dn * sh) * ik;
      if (x + rr < x0 || x - rr > x1) continue;
      float z = (de * sh + dn * ch) * ik;
      if (z + rr < z0 || z - rr > z1) continue;

      float e0 = ctx->cbx0[c] - ce, e1 = ctx->cbx1[c] - ce;
      float n0 = ctx->cby0[c] - cn, n1 = ctx->cby1[c] - cn;
      float xa = (e0 * ch - n0 * sh) * ik, xb = (e1 * ch - n0 * sh) * ik;
      float xc = (e1 * ch - n1 * sh) * ik, xd = (e0 * ch - n1 * sh) * ik;
      float lo = xa, hi = xa;
      if (xb < lo) lo = xb; else if (xb > hi) hi = xb;
      if (xc < lo) lo = xc; else if (xc > hi) hi = xc;
      if (xd < lo) lo = xd; else if (xd > hi) hi = xd;
      if (hi < x0 || lo > x1) continue;

      float za = (e0 * sh + n0 * ch) * ik, zb = (e1 * sh + n0 * ch) * ik;
      float zc = (e1 * sh + n1 * ch) * ik, zd = (e0 * sh + n1 * ch) * ik;
      lo = za; hi = za;
      if (zb < lo) lo = zb; else if (zb > hi) hi = zb;
      if (zc < lo) lo = zc; else if (zc > hi) hi = zc;
      if (zd < lo) lo = zd; else if (zd > hi) hi = zd;
      if (hi < z0 || lo > z1) continue;

      emit_run(out_r_start, out_r_len, g_base, &r, ctx->cc_start[c], ctx->cc_count[c]);
    }

    if (gap > 0) {
      int w = g_base;
      for (int q = g_base; q < r; q++) {
        if (w > g_base && out_r_start[q] - (out_r_start[w - 1] + out_r_len[w - 1]) <= gap) {
          out_r_len[w - 1] = out_r_start[q] + out_r_len[q] - out_r_start[w - 1];
        } else {
          out_r_start[w] = out_r_start[q];
          out_r_len[w++] = out_r_len[q];
        }
      }
      r = w;
    }
  }

  out_r_from[ctx->groups] = r;
  out_meta3[0] = r;
  out_meta3[1] = ctx->rebuilds;
  out_meta3[2] = ctx->cand_from[ctx->groups];
  return r;
}

int neon_cull_pack_piece(float *out, const float *q, int q_len, float at_i, float len_i) {
  double along = (double)at_i;
  double tot = (double)len_i;
  int o = 0;
  for (int j = 0; j + 3 < q_len; j += 2) {
    float ae = q[j], an = q[j + 1], be = q[j + 2], bn = q[j + 3];
    float al = (float)along;
    float d_start = (float)(along - (double)at_i);
    float d_end = (float)(tot - (along - (double)at_i));
    for (int corner = 0; corner < 4; corner++) {
      out[o + 0] = ae;
      out[o + 1] = an;
      out[o + 2] = be;
      out[o + 3] = bn;
      out[o + 4] = (corner & 1) == 0 ? -1.0f : 1.0f;
      out[o + 5] = (float)(corner >> 1);
      out[o + 6] = al;
      out[o + 7] = d_start;
      out[o + 8] = d_end;
      o += CULL_FLOATS;
    }
    double de = (double)be - (double)ae;
    double dn = (double)bn - (double)an;
    along += sqrt(de * de + dn * dn);
  }
  return o;
}

void neon_cull_destroy(NeonCullCtx *ctx) {
  if (!ctx) return;
  free(ctx->raw_mem);
  free(ctx);
}
