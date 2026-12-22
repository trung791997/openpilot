#include <assert.h>
#include <math.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "neon_cull.h"

#define GROUPS 6
#define ROUTE_GRP 5
#define BOX_X0 (-380.0f)
#define BOX_X1 (240.0f)
#define BOX_Z0 (-45.0f)
#define BOX_Z1 (185.0f)
#define R0 70.03

static int64_t now_us(void) {
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return (int64_t)ts.tv_sec * 1000000LL + (int64_t)(ts.tv_nsec / 1000L);
}

static uint32_t rng_state = 123456789u;
static float randf(void) {
  rng_state = rng_state * 1664525u + 1013904223u;
  return (float)(rng_state >> 8) / (float)(1u << 24);
}

static int scalar_cull(int groups, const int32_t *g_from,
                       const float *bx0, const float *by0, const float *bx1, const float *by1,
                       const float *cx, const float *cy, const float *cr,
                       const int32_t *c_start, const int32_t *c_count,
                       float ce, float cn, float ch, float sh, float ik,
                       float x0, float x1, float z0, float z1, int gap,
                       int32_t *r_start, int32_t *r_len, int32_t *r_from) {
  int r = 0;
  for (int g = 0; g < groups; g++) {
    int g_base = r;
    r_from[g] = r;
    for (int i = g_from[g]; i < g_from[g + 1]; i++) {
      float de = cx[i] - ce, dn = cy[i] - cn, rr = cr[i] * ik + 1.0f;
      float x = (de * ch - dn * sh) * ik;
      if (x + rr < x0 || x - rr > x1) continue;
      float z = (de * sh + dn * ch) * ik;
      if (z + rr < z0 || z - rr > z1) continue;
      float e0 = bx0[i] - ce, e1 = bx1[i] - ce, n0 = by0[i] - cn, n1 = by1[i] - cn;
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
      if (r > g_base && r_start[r - 1] + r_len[r - 1] == c_start[i]) {
        r_len[r - 1] += c_count[i];
      } else {
        r_start[r] = c_start[i];
        r_len[r++] = c_count[i];
      }
    }
    if (gap > 0) {
      int w = g_base;
      for (int q = g_base; q < r; q++) {
        if (w > g_base && r_start[q] - (r_start[w - 1] + r_len[w - 1]) <= gap) {
          r_len[w - 1] = r_start[q] + r_len[q] - r_start[w - 1];
        } else {
          r_start[w] = r_start[q];
          r_len[w++] = r_len[q];
        }
      }
      r = w;
    }
  }
  r_from[groups] = r;
  return r;
}

int main(void) {
  const int max_n = 16000;
  float *bx0 = (float *)malloc(max_n * sizeof(float));
  float *by0 = (float *)malloc(max_n * sizeof(float));
  float *bx1 = (float *)malloc(max_n * sizeof(float));
  float *by1 = (float *)malloc(max_n * sizeof(float));
  float *cx = (float *)malloc(max_n * sizeof(float));
  float *cy = (float *)malloc(max_n * sizeof(float));
  float *cr = (float *)malloc(max_n * sizeof(float));
  int32_t *c_start = (int32_t *)malloc(max_n * sizeof(int32_t));
  int32_t *c_count = (int32_t *)malloc(max_n * sizeof(int32_t));
  int32_t g_from[GROUPS + 1] = {0};

  const float root2 = (float)sqrt(2.0);
  int n = 0, sg = 0;
  for (int g = 0; g < GROUPS; g++) {
    g_from[g] = n;
    int per_g = (g == ROUTE_GRP) ? 53 : 2800;
    for (int i = 0; i < per_g && n < max_n; i++) {
      float e = (randf() - 0.5f) * 8000.0f;
      float no = (randf() - 0.5f) * 8000.0f;
      float w = 10.0f + randf() * 140.0f;
      float h = 10.0f + randf() * 140.0f;
      bx0[n] = e; by0[n] = no; bx1[n] = e + w; by1[n] = no + h;
      cx[n] = e + w * 0.5f; cy[n] = no + h * 0.5f;
      cr[n] = (float)hypot((double)w, (double)h) * 0.5f * root2;
      c_start[n] = sg; c_count[n] = 5;
      sg += 5; n++;
    }
  }
  g_from[GROUPS] = n;

  NeonCullCtx *ctx = neon_cull_create(GROUPS, n, g_from, bx0, by0, bx1, by1, cx, cy, cr, c_start, c_count);
  assert(ctx != NULL);

  int32_t *sr_s = (int32_t *)malloc(n * sizeof(int32_t));
  int32_t *sr_l = (int32_t *)malloc(n * sizeof(int32_t));
  int32_t *nr_s = (int32_t *)malloc(n * sizeof(int32_t));
  int32_t *nr_l = (int32_t *)malloc(n * sizeof(int32_t));
  int32_t s_from[GROUPS + 1], n_from[GROUPS + 1], meta[3];

  int64_t t_scalar = 0, t_neon = 0;
  int checked = 0;
  for (int gap_i = 0; gap_i < 2; gap_i++) {
    int gap = gap_i == 0 ? 0 : 16;
    double along = 0.0;
    for (int f = 0; f < 1000; f++) {
      float ce, cn, ch, sh, ik;
      if (f < 500) {
        double spd = 10.0 + 25.0 * (0.5 + 0.5 * sin(f / 60.0));
        along += spd / 30.0;
        double t = along;
        double h = atan2(1.0, (800.0 / 1500.0) * cos(t / 1500.0));
        ce = (float)(-4000.0 + t);
        cn = (float)(800.0 * sin(t / 1500.0));
        ch = (float)cos(h);
        sh = (float)sin(h);
        ik = (float)(R0 / (spd * 20.0 < 200.0 ? 200.0 : (spd * 20.0 > 600.0 ? 600.0 : spd * 20.0)));
      } else {
        ce = (randf() - 0.5f) * 6000.0f;
        cn = (randf() - 0.5f) * 6000.0f;
        double h = randf() * 6.283185307179586;
        ch = (float)cos(h);
        sh = (float)sin(h);
        ik = (float)(R0 / (120.0 + randf() * 480.0));
      }

      int64_t a0 = now_us();
      int sn = scalar_cull(GROUPS, g_from, bx0, by0, bx1, by1, cx, cy, cr, c_start, c_count,
                           ce, cn, ch, sh, ik, BOX_X0, BOX_X1, BOX_Z0, BOX_Z1, gap,
                           sr_s, sr_l, s_from);
      int64_t a1 = now_us();
      int nn = neon_cull_run(ctx, ce, cn, ch, sh, ik, BOX_X0, BOX_X1, BOX_Z0, BOX_Z1, gap,
                             nr_s, nr_l, n_from, meta);
      int64_t a2 = now_us();

      if (gap == 0 && f < 500) {
        t_scalar += (a1 - a0);
        t_neon += (a2 - a1);
      }

      assert(sn == nn);
      assert(memcmp(s_from, n_from, sizeof(s_from)) == 0);
      assert(memcmp(sr_s, nr_s, (size_t)sn * sizeof(int32_t)) == 0);
      assert(memcmp(sr_l, nr_l, (size_t)sn * sizeof(int32_t)) == 0);
      checked++;
    }
  }

  /* Verify pack parity on one 6-point polyline. */
  float poly[12] = {0.f, 0.f, 30.f, 1.5f, 60.f, -2.f, 90.f, 3.f, 120.f, 0.5f, 150.f, -1.f};
  float out_n[5 * 4 * 9];
  int wrote = neon_cull_pack_piece(out_n, poly, 12, 100.0f, 150.5f);
  assert(wrote == 5 * 4 * 9);
  assert(out_n[0] == 0.f && out_n[2] == 30.f && out_n[4] == -1.f && out_n[6] == 100.0f);
  assert(out_n[9 + 4] == 1.0f && out_n[18 + 5] == 1.0f);

  printf("test_neon_cull: ALL PASSED (%d frames x %d pieces, 0 diffs; driving avg scalar=%.1f us neon=%.1f us, rebuilds=%d)\n",
         checked, n, t_scalar / 500.0, t_neon / 500.0, meta[1]);

  neon_cull_destroy(ctx);
  free(bx0); free(by0); free(bx1); free(by1);
  free(cx); free(cy); free(cr);
  free(c_start); free(c_count);
  free(sr_s); free(sr_l); free(nr_s); free(nr_l);
  return 0;
}
