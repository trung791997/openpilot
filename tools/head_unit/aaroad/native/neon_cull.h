#ifndef AAROAD_NEON_CULL_H
#define AAROAD_NEON_CULL_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct NeonCullCtx NeonCullCtx;

/* Allocates a 16-byte aligned native copy of a GlCull scene's flat arrays. */
NeonCullCtx *neon_cull_create(int groups, int count, const int32_t *g_from,
                              const float *bx0, const float *by0,
                              const float *bx1, const float *by1,
                              const float *cx, const float *cy, const float *cr,
                              const int32_t *c_start, const int32_t *c_count);

/* Runs ARM NEON candidate rebuild (when camera leaves cached circle) + 4-wide
 * frustum culling + contiguous run coalescing + optional gap merge.
 * Matches GlCull.cull() IEEE-754 float math identically when compiled with -ffp-contract=off.
 * Writes out_meta3 = {totalRuns, rebuilds, candCount} and returns totalRuns. */
int neon_cull_run(NeonCullCtx *ctx, float ce, float cn, float ch, float sh, float ik,
                  float x0, float x1, float z0, float z1, int gap,
                  int32_t *out_r_start, int32_t *out_r_len, int32_t *out_r_from,
                  int32_t out_meta3[3]);

/* Packs one polyline piece into 4-corner x 9-float quad records directly inside out.
 * Returns number of floats written. Matches GlCull.pack() bit-for-bit. */
int neon_cull_pack_piece(float *out, const float *q, int q_len, float at_i, float len_i);

void neon_cull_destroy(NeonCullCtx *ctx);

#ifdef __cplusplus
}
#endif

#endif
