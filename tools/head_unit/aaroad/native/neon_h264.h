#ifndef AAROAD_NEON_H264_H
#define AAROAD_NEON_H264_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct NeonH264Ctx NeonH264Ctx;

/* Creates a multi-threaded FFmpeg ARM NEON H.264 decoder (threads clamped 1..4). */
NeonH264Ctx *neon_h264_create(int threads);

/* Ensures internal padded packet buffer has capacity for len + AV_INPUT_BUFFER_PADDING_SIZE
 * and zeroes trailing padding bytes. Returns pointer to write len bytes into, or NULL on OOM. */
uint8_t *neon_h264_prepare_pkt_buf(NeonH264Ctx *ctx, int len);

/* Decodes len bytes already written into the pointer returned by neon_h264_prepare_pkt_buf(). */
int neon_h264_decode_prepared(NeonH264Ctx *ctx, int len);

/* Decodes one Annex-B packet. Returns 1 if a new frame is ready for GL upload,
 * 0 if more data is needed (e.g. SPS/PPS only), or negative on error. */
int neon_h264_decode(NeonH264Ctx *ctx, const uint8_t *data, int len);

/* Uploads the latest decoded YUV420P planes directly from FFmpeg's aligned native
 * buffers into GLES2 textures texY/texU/texV (zero Java byte[] copy).
 * Writes {width, height, y_stride, uv_stride} into out_dims[0..3].
 * Pass force_realloc != 0 after GL surface recreation to guarantee glTexImage2D.
 * Returns 1 if uploaded, 0 if no frame ready yet. */
int neon_h264_upload_gl(NeonH264Ctx *ctx, int tex_y, int tex_u, int tex_v,
                        int force_realloc, int out_dims[4]);

/* Returns average decode time in microseconds per decoded frame. */
int neon_h264_avg_decode_us(NeonH264Ctx *ctx);

/* Frees decoder and all associated FFmpeg buffers. */
void neon_h264_destroy(NeonH264Ctx *ctx);

#ifdef __cplusplus
}
#endif

#endif
