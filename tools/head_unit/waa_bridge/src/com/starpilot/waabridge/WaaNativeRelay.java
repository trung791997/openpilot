package com.starpilot.waabridge;

// Optional native Rust no_std TCP <-> localabstract relay (with non-blocking poll(),
// 64 KB buffer path on ARMv7/API 17, and splice() on ARM64).
// Falls back silently to the Java ServerSocket + pump() path if libwaarelay.so is unavailable.
final class WaaNativeRelay {
  interface AcceptListener {
    void onPeerAccepted(String peerIp);
  }

  private static final boolean AVAILABLE;

  static {
    boolean ok = false;
    try {
      System.loadLibrary("waarelay");
      ok = true;
    } catch (Throwable ignored) {
    }
    AVAILABLE = ok;
  }

  static boolean isAvailable() {
    return AVAILABLE;
  }

  static String backend() {
    if (!AVAILABLE) return "java";
    try {
      String b = nativeBackend();
      return (b != null && b.length() > 0) ? b : "native";
    } catch (Throwable ignored) {
      return "native";
    }
  }

  static long start(String bindIp, int port, String abstractName) {
    if (!AVAILABLE) return 0L;
    try {
      return nativeStart(bindIp, port, abstractName);
    } catch (Throwable ignored) {
      return 0L;
    }
  }

  static int runOnce(long handle, AcceptListener listener) {
    if (!AVAILABLE || handle == 0L) return 0;
    try {
      return nativeRunOnce(handle, listener);
    } catch (Throwable ignored) {
      return -1;
    }
  }

  static void getStats(long handle, long[] out5) {
    if (!AVAILABLE || handle == 0L || out5 == null || out5.length < 5) return;
    try {
      nativeGetStats(handle, out5);
    } catch (Throwable ignored) {
    }
  }

  static boolean isListening(long handle) {
    if (!AVAILABLE || handle == 0L) return false;
    try {
      return nativeIsListening(handle);
    } catch (Throwable ignored) {
      return false;
    }
  }

  static void stop(long handle) {
    if (!AVAILABLE || handle == 0L) return;
    try {
      nativeStop(handle);
    } catch (Throwable ignored) {
    }
  }

  static void destroy(long handle) {
    if (!AVAILABLE || handle == 0L) return;
    try {
      nativeDestroy(handle);
    } catch (Throwable ignored) {
    }
  }

  private static native String nativeBackend();
  private static native long nativeStart(String bindIp, int port, String abstractName);
  private static native int nativeRunOnce(long handle, Object listener);
  private static native void nativeGetStats(long handle, long[] out5);
  private static native boolean nativeIsListening(long handle);
  private static native void nativeStop(long handle);
  private static native void nativeDestroy(long handle);

  private WaaNativeRelay() {}
}
