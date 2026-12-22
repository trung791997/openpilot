#include "neon_h264.h"

#include <GLES2/gl2.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include <libavcodec/avcodec.h>
#include <libavutil/frame.h>
#include <libavutil/imgutils.h>

struct NeonH264Ctx {
  AVCodecContext *avctx;
  AVPacket *pkt;
  AVFrame *decode_frame;
  AVFrame *display_frame;
  pthread_mutex_t lock;

  uint8_t *pkt_buf;
  size_t pkt_cap;

  int has_frame;
  int dirty;
  int tex_y_stride;
  int tex_uv_stride;
  int tex_h;
  int tex_y_id;
  int tex_u_id;
  int tex_v_id;

  int64_t frames_decoded;
  int64_t total_decode_us;
};

static int64_t now_us(void) {
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return (int64_t)ts.tv_sec * 1000000LL + (int64_t)(ts.tv_nsec / 1000L);
}

NeonH264Ctx *neon_h264_create(int threads) {
  if (threads < 1) threads = 1;
  if (threads > 4) threads = 4;

  const AVCodec *codec = avcodec_find_decoder(AV_CODEC_ID_H264);
  if (!codec) return NULL;

  NeonH264Ctx *ctx = (NeonH264Ctx *)calloc(1, sizeof(NeonH264Ctx));
  if (!ctx) return NULL;

  ctx->avctx = avcodec_alloc_context3(codec);
  ctx->pkt = av_packet_alloc();
  ctx->decode_frame = av_frame_alloc();
  ctx->display_frame = av_frame_alloc();
  if (!ctx->avctx || !ctx->pkt || !ctx->decode_frame || !ctx->display_frame) {
    if (ctx->avctx) avcodec_free_context(&ctx->avctx);
    if (ctx->pkt) av_packet_free(&ctx->pkt);
    if (ctx->decode_frame) av_frame_free(&ctx->decode_frame);
    if (ctx->display_frame) av_frame_free(&ctx->display_frame);
    free(ctx);
    return NULL;
  }

  ctx->avctx->thread_count = threads;
  ctx->avctx->thread_type = FF_THREAD_SLICE;
  ctx->avctx->flags |= AV_CODEC_FLAG_LOW_DELAY;
  ctx->avctx->flags2 |= AV_CODEC_FLAG2_FAST;

  if (avcodec_open2(ctx->avctx, codec, NULL) < 0) {
    avcodec_free_context(&ctx->avctx);
    av_packet_free(&ctx->pkt);
    av_frame_free(&ctx->decode_frame);
    av_frame_free(&ctx->display_frame);
    free(ctx);
    return NULL;
  }

  pthread_mutex_init(&ctx->lock, NULL);
  return ctx;
}

uint8_t *neon_h264_prepare_pkt_buf(NeonH264Ctx *ctx, int len) {
  if (!ctx || len <= 0) return NULL;
  size_t need = (size_t)len + AV_INPUT_BUFFER_PADDING_SIZE;
  if (need > ctx->pkt_cap) {
    size_t ncap = need < 65536 ? 65536 : need;
    uint8_t *nbuf = (uint8_t *)realloc(ctx->pkt_buf, ncap);
    if (!nbuf) return NULL;
    ctx->pkt_buf = nbuf;
    ctx->pkt_cap = ncap;
  }
  memset(ctx->pkt_buf + len, 0, AV_INPUT_BUFFER_PADDING_SIZE);
  return ctx->pkt_buf;
}

int neon_h264_decode_prepared(NeonH264Ctx *ctx, int len) {
  if (!ctx || !ctx->pkt_buf || len <= 0) return -1;

  ctx->pkt->data = ctx->pkt_buf;
  ctx->pkt->size = len;

  int64_t t0 = now_us();
  int sr = avcodec_send_packet(ctx->avctx, ctx->pkt);
  if (sr < 0 && sr != AVERROR(EAGAIN)) {
    return sr;
  }

  int got_any = 0;
  while (1) {
    int rr = avcodec_receive_frame(ctx->avctx, ctx->decode_frame);
    if (rr == 0) {
      int fmt = ctx->decode_frame->format;
      if (fmt == AV_PIX_FMT_YUV420P || fmt == AV_PIX_FMT_YUVJ420P) {
        pthread_mutex_lock(&ctx->lock);
        AVFrame *tmp = ctx->display_frame;
        ctx->display_frame = ctx->decode_frame;
        ctx->decode_frame = tmp;
        av_frame_unref(ctx->decode_frame);
        ctx->has_frame = 1;
        ctx->dirty = 1;
        got_any = 1;
        pthread_mutex_unlock(&ctx->lock);
      } else {
        av_frame_unref(ctx->decode_frame);
      }
    } else if (rr == AVERROR(EAGAIN) || rr == AVERROR_EOF) {
      break;
    } else {
      return rr;
    }
  }

  if (got_any) {
    int64_t dt = now_us() - t0;
    pthread_mutex_lock(&ctx->lock);
    ctx->frames_decoded++;
    ctx->total_decode_us += dt;
    pthread_mutex_unlock(&ctx->lock);
    return 1;
  }
  return 0;
}

int neon_h264_decode(NeonH264Ctx *ctx, const uint8_t *data, int len) {
  if (!ctx || !data || len <= 0) return -1;
  uint8_t *dst = neon_h264_prepare_pkt_buf(ctx, len);
  if (!dst) return -2;
  memcpy(dst, data, (size_t)len);
  return neon_h264_decode_prepared(ctx, len);
}

int neon_h264_upload_gl(NeonH264Ctx *ctx, int tex_y, int tex_u, int tex_v,
                        int force_realloc, int out_dims[4]) {
  if (!ctx || !out_dims) return 0;

  pthread_mutex_lock(&ctx->lock);
  if (!ctx->has_frame || !ctx->display_frame || !ctx->display_frame->data[0]) {
    pthread_mutex_unlock(&ctx->lock);
    return 0;
  }

  AVFrame *f = ctx->display_frame;
  int w = f->width;
  int h = f->height;
  int ys = f->linesize[0];
  int uvs = f->linesize[1];
  int uv_h = (h + 1) >> 1;

  out_dims[0] = w;
  out_dims[1] = h;
  out_dims[2] = ys;
  out_dims[3] = uvs;

  int ids_changed = (tex_y != ctx->tex_y_id || tex_u != ctx->tex_u_id || tex_v != ctx->tex_v_id);
  if ((ctx->dirty || force_realloc || ids_changed) && ys > 0 && uvs > 0 && f->data[1] && f->data[2]) {
    int realloc = (force_realloc || ids_changed || ys != ctx->tex_y_stride
                   || uvs != ctx->tex_uv_stride || h != ctx->tex_h);
    glPixelStorei(GL_UNPACK_ALIGNMENT, 1);

    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, (GLuint)tex_y);
    if (realloc) {
      glTexImage2D(GL_TEXTURE_2D, 0, GL_LUMINANCE, ys, h, 0,
                   GL_LUMINANCE, GL_UNSIGNED_BYTE, f->data[0]);
    } else {
      glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, ys, h,
                      GL_LUMINANCE, GL_UNSIGNED_BYTE, f->data[0]);
    }

    glActiveTexture(GL_TEXTURE1);
    glBindTexture(GL_TEXTURE_2D, (GLuint)tex_u);
    if (realloc) {
      glTexImage2D(GL_TEXTURE_2D, 0, GL_LUMINANCE, uvs, uv_h, 0,
                   GL_LUMINANCE, GL_UNSIGNED_BYTE, f->data[1]);
    } else {
      glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, uvs, uv_h,
                      GL_LUMINANCE, GL_UNSIGNED_BYTE, f->data[1]);
    }

    glActiveTexture(GL_TEXTURE2);
    glBindTexture(GL_TEXTURE_2D, (GLuint)tex_v);
    if (realloc) {
      glTexImage2D(GL_TEXTURE_2D, 0, GL_LUMINANCE, uvs, uv_h, 0,
                   GL_LUMINANCE, GL_UNSIGNED_BYTE, f->data[2]);
    } else {
      glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, uvs, uv_h,
                      GL_LUMINANCE, GL_UNSIGNED_BYTE, f->data[2]);
    }

    ctx->tex_y_stride = ys;
    ctx->tex_uv_stride = uvs;
    ctx->tex_h = h;
    ctx->tex_y_id = tex_y;
    ctx->tex_u_id = tex_u;
    ctx->tex_v_id = tex_v;
    ctx->dirty = 0;
  }

  pthread_mutex_unlock(&ctx->lock);
  return 1;
}

int neon_h264_avg_decode_us(NeonH264Ctx *ctx) {
  if (!ctx) return 0;
  pthread_mutex_lock(&ctx->lock);
  int avg = (ctx->frames_decoded > 0)
      ? (int)(ctx->total_decode_us / ctx->frames_decoded)
      : 0;
  pthread_mutex_unlock(&ctx->lock);
  return avg;
}

void neon_h264_destroy(NeonH264Ctx *ctx) {
  if (!ctx) return;
  pthread_mutex_destroy(&ctx->lock);
  if (ctx->avctx) avcodec_free_context(&ctx->avctx);
  if (ctx->pkt) av_packet_free(&ctx->pkt);
  if (ctx->decode_frame) av_frame_free(&ctx->decode_frame);
  if (ctx->display_frame) av_frame_free(&ctx->display_frame);
  free(ctx->pkt_buf);
  free(ctx);
}
