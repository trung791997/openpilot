#include <android/bitmap.h>
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <time.h>

#include "neon_blur.h"
#include "neon_cull.h"
#include "neon_h264.h"

#define F(n) Java_com_starpilot_aaroad_NativeNeon_##n

static jlong mono_us(void) {
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return (jlong)ts.tv_sec * 1000000LL + (jlong)(ts.tv_nsec / 1000L);
}

JNIEXPORT jstring JNICALL F(nativeProbe)(JNIEnv *env, jclass cls) {
  (void)cls;
#if defined(__aarch64__)
  return (*env)->NewStringUTF(env, "arm64-neon+ffmpeg-h264");
#elif defined(__ARM_NEON) || defined(__ARM_NEON__)
  return (*env)->NewStringUTF(env, "armv7-neon+ffmpeg-h264");
#else
  return (*env)->NewStringUTF(env, "scalar+ffmpeg-h264");
#endif
}

JNIEXPORT jlong JNICALL F(nativeBlurBitmap)(JNIEnv *env, jclass cls, jobject bmp,
                                            jint radius, jint darkMode) {
  (void)cls;
  if (!bmp) return -1;
  AndroidBitmapInfo info;
  if (AndroidBitmap_getInfo(env, bmp, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return -1;
  if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return -2;

  void *pixels = NULL;
  if (AndroidBitmap_lockPixels(env, bmp, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
    return -3;
  }

  jlong t0 = mono_us();
  int rc = neon_blur_rgba8888((uint8_t *)pixels, (int)info.width, (int)info.height,
                              (int)info.stride, (int)radius, (int)darkMode);
  jlong elapsed = mono_us() - t0;

  AndroidBitmap_unlockPixels(env, bmp);
  return rc == 0 ? elapsed : -4;
}

JNIEXPORT jlong JNICALL F(nativeH264Create)(JNIEnv *env, jclass cls, jint threads) {
  (void)env; (void)cls;
  return (jlong)(intptr_t)neon_h264_create((int)threads);
}

JNIEXPORT jint JNICALL F(nativeH264Decode)(JNIEnv *env, jclass cls, jlong handle,
                                           jbyteArray data, jint len) {
  (void)cls;
  NeonH264Ctx *ctx = (NeonH264Ctx *)(intptr_t)handle;
  if (!ctx || !data || len <= 0) return -1;
  jint alen = (*env)->GetArrayLength(env, data);
  if (len > alen) len = alen;
  uint8_t *dst = neon_h264_prepare_pkt_buf(ctx, (int)len);
  if (!dst) return -2;
  (*env)->GetByteArrayRegion(env, data, 0, len, (jbyte *)dst);
  if ((*env)->ExceptionCheck(env)) {
    (*env)->ExceptionClear(env);
    return -3;
  }
  return (jint)neon_h264_decode_prepared(ctx, (int)len);
}

JNIEXPORT jint JNICALL F(nativeH264UploadGl)(JNIEnv *env, jclass cls, jlong handle,
                                             jint texY, jint texU, jint texV,
                                             jboolean forceRealloc, jintArray outDims4) {
  (void)cls;
  NeonH264Ctx *ctx = (NeonH264Ctx *)(intptr_t)handle;
  if (!ctx || !outDims4 || (*env)->GetArrayLength(env, outDims4) < 4) return 0;
  int dims[4] = {0, 0, 0, 0};
  int rc = neon_h264_upload_gl(ctx, (int)texY, (int)texU, (int)texV,
                               forceRealloc ? 1 : 0, dims);
  if (rc > 0) {
    jint jdims[4] = {dims[0], dims[1], dims[2], dims[3]};
    (*env)->SetIntArrayRegion(env, outDims4, 0, 4, jdims);
  }
  return (jint)rc;
}

JNIEXPORT jint JNICALL F(nativeH264AvgDecodeUs)(JNIEnv *env, jclass cls, jlong handle) {
  (void)env; (void)cls;
  return (jint)neon_h264_avg_decode_us((NeonH264Ctx *)(intptr_t)handle);
}

JNIEXPORT void JNICALL F(nativeH264Destroy)(JNIEnv *env, jclass cls, jlong handle) {
  (void)env; (void)cls;
  neon_h264_destroy((NeonH264Ctx *)(intptr_t)handle);
}

JNIEXPORT jlong JNICALL F(nativeCullCreate)(JNIEnv *env, jclass cls, jint groups, jint count,
                                            jintArray jgFrom, jfloatArray jbx0, jfloatArray jby0,
                                            jfloatArray jbx1, jfloatArray jby1, jfloatArray jcx,
                                            jfloatArray jcy, jfloatArray jcr,
                                            jintArray jcStart, jintArray jcCount) {
  (void)cls;
  if (groups <= 0 || count < 0 || !jgFrom) return 0;
  if ((*env)->GetArrayLength(env, jgFrom) < groups + 1) return 0;

  int32_t *g_from = (int32_t *)malloc((size_t)(groups + 1) * sizeof(int32_t));
  if (!g_from) return 0;
  (*env)->GetIntArrayRegion(env, jgFrom, 0, groups + 1, g_from);

  NeonCullCtx *ctx = NULL;
  if (count == 0) {
    ctx = neon_cull_create(groups, 0, g_from, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL);
    free(g_from);
    return (jlong)(intptr_t)ctx;
  }

  size_t fb = (size_t)count * sizeof(float);
  size_t ib = (size_t)count * sizeof(int32_t);
  float *blk = (float *)malloc(7u * fb);
  int32_t *iblk = (int32_t *)malloc(2u * ib);
  if (blk && iblk) {
    float *bx0 = blk;
    float *by0 = bx0 + count;
    float *bx1 = by0 + count;
    float *by1 = bx1 + count;
    float *cx  = by1 + count;
    float *cy  = cx  + count;
    float *cr  = cy  + count;
    int32_t *c_start = iblk;
    int32_t *c_count = c_start + count;

    (*env)->GetFloatArrayRegion(env, jbx0, 0, count, bx0);
    (*env)->GetFloatArrayRegion(env, jby0, 0, count, by0);
    (*env)->GetFloatArrayRegion(env, jbx1, 0, count, bx1);
    (*env)->GetFloatArrayRegion(env, jby1, 0, count, by1);
    (*env)->GetFloatArrayRegion(env, jcx, 0, count, cx);
    (*env)->GetFloatArrayRegion(env, jcy, 0, count, cy);
    (*env)->GetFloatArrayRegion(env, jcr, 0, count, cr);
    (*env)->GetIntArrayRegion(env, jcStart, 0, count, c_start);
    (*env)->GetIntArrayRegion(env, jcCount, 0, count, c_count);

    ctx = neon_cull_create(groups, count, g_from, bx0, by0, bx1, by1, cx, cy, cr, c_start, c_count);
  }
  free(iblk);
  free(blk);
  free(g_from);
  return (jlong)(intptr_t)ctx;
}

JNIEXPORT jint JNICALL F(nativeCullRun)(JNIEnv *env, jclass cls, jlong handle,
                                        jfloat ce, jfloat cn, jfloat ch, jfloat sh, jfloat ik,
                                        jfloat x0, jfloat x1, jfloat z0, jfloat z1, jint gap,
                                        jintArray jrStart, jintArray jrLen, jintArray jrFrom,
                                        jintArray jmeta3) {
  (void)cls;
  NeonCullCtx *ctx = (NeonCullCtx *)(intptr_t)handle;
  if (!ctx || !jrStart || !jrLen || !jrFrom || !jmeta3) return 0;

  jint rcap = (*env)->GetArrayLength(env, jrStart);
  jint lcap = (*env)->GetArrayLength(env, jrLen);
  jint fcap = (*env)->GetArrayLength(env, jrFrom);
  if (rcap <= 0 && lcap <= 0) {
    /* empty scene */
    jint zero = 0;
    for (jint i = 0; i < fcap; i++) (*env)->SetIntArrayRegion(env, jrFrom, i, 1, &zero);
    return 0;
  }
  jint max_r = rcap < lcap ? rcap : lcap;
  int32_t *rs = (int32_t *)malloc((size_t)max_r * sizeof(int32_t));
  int32_t *rl = (int32_t *)malloc((size_t)max_r * sizeof(int32_t));
  int32_t *rf = (int32_t *)malloc((size_t)fcap * sizeof(int32_t));
  int32_t meta[3] = {0, 0, 0};
  int total = 0;
  if (rs && rl && rf) {
    total = neon_cull_run(ctx, ce, cn, ch, sh, ik, x0, x1, z0, z1, (int)gap, rs, rl, rf, meta);
    if (total > max_r) total = max_r;
    if (total > 0) {
      (*env)->SetIntArrayRegion(env, jrStart, 0, total, rs);
      (*env)->SetIntArrayRegion(env, jrLen, 0, total, rl);
    }
    (*env)->SetIntArrayRegion(env, jrFrom, 0, fcap, rf);
    (*env)->SetIntArrayRegion(env, jmeta3, 0, 3, meta);
  }
  free(rf);
  free(rl);
  free(rs);
  return (jint)total;
}

JNIEXPORT jboolean JNICALL F(nativeCullPack)(JNIEnv *env, jclass cls, jobject jdirectBuf,
                                             jobjectArray jpts, jfloatArray jat,
                                             jfloatArray jlen, jint count) {
  (void)cls;
  if (!jdirectBuf || !jpts || !jat || !jlen || count < 0) return JNI_FALSE;
  float *dst = (float *)(*env)->GetDirectBufferAddress(env, jdirectBuf);
  jlong cap_bytes = (*env)->GetDirectBufferCapacity(env, jdirectBuf);
  if (!dst || cap_bytes < 0) return JNI_FALSE;
  jlong cap_floats = cap_bytes / (jlong)sizeof(float);
  if (count == 0) return JNI_TRUE;

  float *at_arr = (float *)malloc((size_t)count * sizeof(float));
  float *len_arr = (float *)malloc((size_t)count * sizeof(float));
  if (!at_arr || !len_arr) {
    free(at_arr);
    free(len_arr);
    return JNI_FALSE;
  }
  (*env)->GetFloatArrayRegion(env, jat, 0, count, at_arr);
  (*env)->GetFloatArrayRegion(env, jlen, 0, count, len_arr);

  jboolean ok = JNI_TRUE;
  jlong out_off = 0;
  float stack_q[512];
  float *heap_q = NULL;
  jint heap_cap = 0;

  for (jint i = 0; i < count; i++) {
    jfloatArray jq = (jfloatArray)(*env)->GetObjectArrayElement(env, jpts, i);
    if (!jq) continue;
    jint qlen = (*env)->GetArrayLength(env, jq);
    jint segs = qlen / 2 - 1;
    if (segs <= 0) {
      (*env)->DeleteLocalRef(env, jq);
      continue;
    }
    jlong need_floats = (jlong)segs * 4L * 9L;
    if (out_off + need_floats > cap_floats) {
      (*env)->DeleteLocalRef(env, jq);
      ok = JNI_FALSE;
      break;
    }
    float *qbuf = stack_q;
    if (qlen > 512) {
      if (qlen > heap_cap) {
        float *nb = (float *)realloc(heap_q, (size_t)qlen * sizeof(float));
        if (!nb) {
          (*env)->DeleteLocalRef(env, jq);
          ok = JNI_FALSE;
          break;
        }
        heap_q = nb;
        heap_cap = qlen;
      }
      qbuf = heap_q;
    }
    (*env)->GetFloatArrayRegion(env, jq, 0, qlen, qbuf);
    (*env)->DeleteLocalRef(env, jq);
    out_off += (jlong)neon_cull_pack_piece(dst + out_off, qbuf, (int)qlen, at_arr[i], len_arr[i]);
  }

  free(heap_q);
  free(at_arr);
  free(len_arr);
  return ok;
}

JNIEXPORT void JNICALL F(nativeCullDestroy)(JNIEnv *env, jclass cls, jlong handle) {
  (void)env; (void)cls;
  neon_cull_destroy((NeonCullCtx *)(intptr_t)handle);
}
