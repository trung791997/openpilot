#include <jni.h>
#include <stdint.h>
#include <stdlib.h>

#include "waa_relay_core.h"

#define F(n) Java_com_starpilot_waabridge_WaaNativeRelay_##n

typedef struct {
  JNIEnv *env;
  jobject listener;
  jmethodID on_accept;
} AcceptCtx;

static void jni_on_accept(const char *peer_ip, void *user) {
  AcceptCtx *ctx = (AcceptCtx *)user;
  if (!ctx || !ctx->env || !ctx->listener || !ctx->on_accept) return;
  jstring jip = (*ctx->env)->NewStringUTF(ctx->env, peer_ip ? peer_ip : "");
  if (jip) {
    (*ctx->env)->CallVoidMethod(ctx->env, ctx->listener, ctx->on_accept, jip);
    if ((*ctx->env)->ExceptionCheck(ctx->env)) {
      (*ctx->env)->ExceptionClear(ctx->env);
    }
    (*ctx->env)->DeleteLocalRef(ctx->env, jip);
  }
}

JNIEXPORT jstring JNICALL F(nativeBackend)(JNIEnv *env, jclass cls) {
  (void)cls;
  return (*env)->NewStringUTF(env, "c");
}

JNIEXPORT jlong JNICALL F(nativeStart)(JNIEnv *env, jclass cls, jstring jbind, jint port, jstring jname) {
  (void)cls;
  if (!jname) return 0;
  const char *bind_ip = jbind ? (*env)->GetStringUTFChars(env, jbind, NULL) : NULL;
  const char *name = (*env)->GetStringUTFChars(env, jname, NULL);
  WaaRelayServer *srv = name ? waa_relay_start(bind_ip, (int)port, name) : NULL;
  if (name) (*env)->ReleaseStringUTFChars(env, jname, name);
  if (bind_ip) (*env)->ReleaseStringUTFChars(env, jbind, bind_ip);
  return (jlong)(intptr_t)srv;
}

JNIEXPORT jint JNICALL F(nativeRunOnce)(JNIEnv *env, jclass cls, jlong handle, jobject listener) {
  (void)cls;
  WaaRelayServer *srv = (WaaRelayServer *)(intptr_t)handle;
  if (!srv) return 0;
  AcceptCtx ctx;
  ctx.env = env;
  ctx.listener = listener;
  ctx.on_accept = NULL;
  if (listener) {
    jclass lcls = (*env)->GetObjectClass(env, listener);
    if (lcls) {
      ctx.on_accept = (*env)->GetMethodID(env, lcls, "onPeerAccepted", "(Ljava/lang/String;)V");
      if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        ctx.on_accept = NULL;
      }
      (*env)->DeleteLocalRef(env, lcls);
    }
  }
  return (jint)waa_relay_accept_and_pump(srv, listener ? jni_on_accept : NULL, &ctx);
}

JNIEXPORT void JNICALL F(nativeGetStats)(JNIEnv *env, jclass cls, jlong handle, jlongArray out5) {
  (void)cls;
  if (!out5 || (*env)->GetArrayLength(env, out5) < 5) return;
  int64_t stats[5] = {0, 0, 0, 0, 0};
  waa_relay_get_stats((WaaRelayServer *)(intptr_t)handle, stats);
  jlong jstats[5];
  for (int i = 0; i < 5; i++) jstats[i] = (jlong)stats[i];
  (*env)->SetLongArrayRegion(env, out5, 0, 5, jstats);
}

JNIEXPORT jboolean JNICALL F(nativeIsListening)(JNIEnv *env, jclass cls, jlong handle) {
  (void)env; (void)cls;
  return waa_relay_is_listening((WaaRelayServer *)(intptr_t)handle) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL F(nativeStop)(JNIEnv *env, jclass cls, jlong handle) {
  (void)env; (void)cls;
  waa_relay_stop((WaaRelayServer *)(intptr_t)handle);
}

JNIEXPORT void JNICALL F(nativeDestroy)(JNIEnv *env, jclass cls, jlong handle) {
  (void)env; (void)cls;
  waa_relay_destroy((WaaRelayServer *)(intptr_t)handle);
}
