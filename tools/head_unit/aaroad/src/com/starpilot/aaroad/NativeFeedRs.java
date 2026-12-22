package com.starpilot.aaroad;

import android.content.Context;
import android.os.Build;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

// Multi-path loader for libaaroad_feed_rs.so (Rust #![no_std] zero-alloc pose JSON parser
// + miniz_oxide SPRT road-tile inflate & delta unpacking).
// Works in both standalone emulator APKs and Xposed-hooked processes.
final class NativeFeedRs {
  private static final String LIB_NAME = "aaroad_feed_rs";
  private static final String SO_FILE = "lib" + LIB_NAME + ".so";
  private static boolean attempted;
  private static volatile boolean available;
  private static volatile String probeText;

  static synchronized void ensureLoaded(Context ctx) {
    if (attempted) return;
    attempted = true;

    if (tryLoadLibrary()) return;

    String modPath = ModPath.modulePath;
    if (modPath != null && modPath.length() > 0) {
      if (tryLoadFromApkSiblings(modPath)) return;
      if (ctx != null && tryExtractAndLoad(ctx, modPath)) return;
    }

    if (ctx != null) {
      try {
        String ownApk = ctx.getPackageCodePath();
        if (ownApk != null && !ownApk.equals(modPath)) {
          if (tryLoadFromApkSiblings(ownApk)) return;
          if (tryExtractAndLoad(ctx, ownApk)) return;
        }
      } catch (Throwable ignored) {}
    }

    Xlog.log("aaroad: NativeFeedRs unavailable (falling back to Java)");
  }

  private static boolean tryLoadLibrary() {
    try {
      System.loadLibrary(LIB_NAME);
      return finishLoad();
    } catch (Throwable ignored) {
      return false;
    }
  }

  private static boolean tryLoadFromApkSiblings(String apkPath) {
    File apk = new File(apkPath);
    String name = apk.getName();
    File parent = apk.getParentFile();
    if (parent != null) {
      String[] subDirs = is64Bit() ? new String[] {"lib/arm64", "lib/arm"} : new String[] {"lib/arm"};
      for (int i = 0; i < subDirs.length; i++) {
        File cand = new File(parent, subDirs[i] + "/" + SO_FILE);
        if (cand.isFile() && cand.canRead() && trySystemLoad(cand.getAbsolutePath())) return true;
      }
    }
    if (name.endsWith(".apk")) {
      String base = name.substring(0, name.length() - 4);
      File cand = new File("/data/app-lib/" + base + "/" + SO_FILE);
      if (cand.isFile() && cand.canRead() && trySystemLoad(cand.getAbsolutePath())) return true;
    }
    return false;
  }

  private static boolean tryExtractAndLoad(Context ctx, String apkPath) {
    ZipFile zf = null;
    try {
      File apk = new File(apkPath);
      if (!apk.isFile() || !apk.canRead()) return false;
      zf = new ZipFile(apk);
      String[] abis = is64Bit()
          ? new String[] {"lib/arm64-v8a/" + SO_FILE, "lib/armeabi-v7a/" + SO_FILE}
          : new String[] {"lib/armeabi-v7a/" + SO_FILE};
      ZipEntry entry = null;
      for (int i = 0; i < abis.length; i++) {
        entry = zf.getEntry(abis[i]);
        if (entry != null) break;
      }
      if (entry == null) return false;
      File outFile = new File(ctx.getCacheDir(), SO_FILE);
      if (!outFile.isFile() || outFile.length() != entry.getSize()
          || outFile.lastModified() < apk.lastModified()) {
        InputStream in = null;
        FileOutputStream out = null;
        try {
          in = zf.getInputStream(entry);
          out = new FileOutputStream(outFile, false);
          byte[] buf = new byte[16384];
          int n;
          while ((n = in.read(buf)) >= 0) {
            if (n > 0) out.write(buf, 0, n);
          }
          out.flush();
        } finally {
          if (out != null) try { out.close(); } catch (Throwable ignored) {}
          if (in != null) try { in.close(); } catch (Throwable ignored) {}
        }
        try { outFile.setExecutable(true, false); } catch (Throwable ignored) {}
        try { outFile.setReadable(true, false); } catch (Throwable ignored) {}
      }
      return trySystemLoad(outFile.getAbsolutePath());
    } catch (Throwable ignored) {
      return false;
    } finally {
      if (zf != null) try { zf.close(); } catch (Throwable ignored) {}
    }
  }

  private static boolean trySystemLoad(String path) {
    try {
      System.load(path);
      return finishLoad();
    } catch (Throwable ignored) {
      return false;
    }
  }

  private static boolean finishLoad() {
    try {
      String p = nativeProbe();
      probeText = p;
      available = true;
      Xlog.log("aaroad: NativeFeedRs loaded (" + p + ")");
      return true;
    } catch (Throwable t) {
      Xlog.log("aaroad: NativeFeedRs probe failed: " + t);
      return false;
    }
  }

  private static boolean is64Bit() {
    try {
      String abi = Build.CPU_ABI;
      return abi != null && abi.contains("64");
    } catch (Throwable ignored) {
      return false;
    }
  }

  static boolean isAvailable() {
    return available;
  }

  static String getProbe() {
    return probeText;
  }

  static boolean parsePose(byte[] data, int len, double[] out5, int[] outFlags) {
    if (!available || data == null || len <= 0 || len > 1024 || out5 == null || out5.length < 5
        || outFlags == null || outFlags.length < 1) {
      return false;
    }
    try {
      return nativeParsePose(data, len, out5, outFlags);
    } catch (Throwable ignored) {
      return false;
    }
  }

  static byte[] inflateSprt(byte[] raw, int rawLen) {
    if (!available || raw == null || rawLen < 6) return null;
    try {
      return nativeInflateSprt(raw, rawLen);
    } catch (Throwable ignored) {
      return null;
    }
  }

  static boolean unpackDeltas(byte[] body, int offset, int count, float[] outPts) {
    if (!available || body == null || outPts == null || count < 0 || offset < 0) return false;
    try {
      return nativeUnpackDeltas(body, offset, count, outPts);
    } catch (Throwable ignored) {
      return false;
    }
  }

  static boolean drawLineGroup(
      int lR, int lRF, int lColor, int lSeg, int lC, int lE,
      int stride, int maxQuads,
      float halfWidth, float r, float g, float b, float a,
      int[] rStart, int[] rLen, int runFrom, int runTo,
      int[] stateOut4) {
    if (!available || rStart == null || rLen == null || stateOut4 == null || stateOut4.length < 4
        || runFrom < 0 || runTo < runFrom) {
      return false;
    }
    try {
      return nativeDrawLineGroup(
          lR, lRF, lColor, lSeg, lC, lE, stride, maxQuads,
          halfWidth, r, g, b, a, rStart, rLen, runFrom, runTo, stateOut4);
    } catch (Throwable ignored) {
      return false;
    }
  }

  static FreeView.SimplifyOps simplifyOps() {
    return new FreeView.SimplifyOps() {
      @Override
      public float[] simplify(float[] p, int n, double tol) {
        return simplifyPolyline(p, n, tol);
      }
    };
  }

  static float[] simplifyPolyline(float[] p, int n, double tol) {
    if (!available || p == null || n < 0 || n * 2 > p.length) return null;
    try {
      return nativeSimplifyPolyline(p, n, tol);
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static native String nativeProbe();
  private static native boolean nativeParsePose(byte[] data, int len, double[] out5, int[] outFlags);
  private static native byte[] nativeInflateSprt(byte[] raw, int rawLen);
  private static native boolean nativeUnpackDeltas(byte[] body, int offset, int count, float[] outPts);
  private static native boolean nativeDrawLineGroup(
      int lR, int lRF, int lColor, int lSeg, int lC, int lE,
      int stride, int maxQuads,
      float halfWidth, float r, float g, float b, float a,
      int[] rStart, int[] rLen, int runFrom, int runTo,
      int[] stateOut4);
  private static native float[] nativeSimplifyPolyline(float[] p, int n, double tol);

  private NativeFeedRs() {}
}
