#ifndef AAROAD_NEON_BLUR_H
#define AAROAD_NEON_BLUR_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Performs a 3-pass separable box blur + saturation boost + Cielo dark/light scrim
 * in-place on an RGBA_8888 (Android Bitmap byte order: R, G, B, A) buffer.
 * Uses ARM NEON SIMD on ARMv7-A (-mfpu=neon) and AArch64.
 * Returns 0 on success, -1 on invalid arguments or OOM. */
int neon_blur_rgba8888(uint8_t *pixels, int w, int h, int stride_bytes,
                       int radius, int dark_mode);

#ifdef __cplusplus
}
#endif

#endif
