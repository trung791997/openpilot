#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <time.h>

#include "neon_blur.h"

static int64_t now_us(void) {
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return (int64_t)ts.tv_sec * 1000000LL + (int64_t)(ts.tv_nsec / 1000L);
}

static void fill_split(uint8_t *buf, int w, int h) {
  for (int y = 0; y < h; y++) {
    for (int x = 0; x < w; x++) {
      uint8_t *p = buf + (y * w + x) * 4;
      if (x < w / 2) {
        p[0] = 240; p[1] = 40; p[2] = 60; p[3] = 128;
      } else {
        p[0] = 30; p[1] = 120; p[2] = 245; p[3] = 128;
      }
    }
  }
}

int main(void) {
  const int w = 96, h = 64, stride = w * 4;
  uint8_t *dark = (uint8_t *)malloc((size_t)stride * h);
  uint8_t *light = (uint8_t *)malloc((size_t)stride * h);
  assert(dark && light);

  fill_split(dark, w, h);
  fill_split(light, w, h);

  int64_t t0 = now_us();
  assert(neon_blur_rgba8888(dark, w, h, stride, 8, 1) == 0);
  int64_t dt_dark = now_us() - t0;

  assert(neon_blur_rgba8888(light, w, h, stride, 8, 0) == 0);

  /* Verify alpha forced to 255 everywhere. */
  for (int i = 0; i < w * h; i++) {
    assert(dark[i * 4 + 3] == 255);
    assert(light[i * 4 + 3] == 255);
  }

  /* Verify smooth gradient across the center seam (left redder, center blended, right bluer). */
  int y = h / 2;
  uint8_t *d_left = dark + (y * w + 4) * 4;
  uint8_t *d_mid  = dark + (y * w + w / 2) * 4;
  uint8_t *d_right = dark + (y * w + w - 5) * 4;
  assert(d_left[0] > d_mid[0] && d_mid[0] > d_right[0]);
  assert(d_right[2] > d_mid[2] && d_mid[2] > d_left[2]);

  /* Verify dark scrim luminance < light scrim luminance. */
  int lum_dark = (77 * d_mid[0] + 150 * d_mid[1] + 29 * d_mid[2]) >> 8;
  uint8_t *l_mid = light + (y * w + w / 2) * 4;
  int lum_light = (77 * l_mid[0] + 150 * l_mid[1] + 29 * l_mid[2]) >> 8;
  assert(lum_dark < 120 && lum_light > 140 && lum_light > lum_dark);

  printf("test_neon_blur: ALL PASSED (96x64 r=8 dark=%lld us, lum_dark=%d lum_light=%d, mid_dark=%d,%d,%d)\n",
         (long long)dt_dark, lum_dark, lum_light, d_mid[0], d_mid[1], d_mid[2]);

  free(dark);
  free(light);
  return 0;
}
