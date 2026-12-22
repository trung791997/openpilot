package com.starpilot.aaroad;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Build;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

// Multi-path loader for libaaroad_neon.so (NEON album-art Gaussian blur + multi-threaded
// FFmpeg ARM NEON H.264 decoder with direct GLES2 texture upload).
// Works both in standalone emulator APKs (System.loadLibrary) and inside Xposed-hooked
// processes like externaldisplay where the system linker searches the host app's lib dir.
final class NativeNeon {
  private static final String LIB_NAME = "aaroad_neon";
  private static final String SO_FILE = "lib" + LIB_NAME + ".so";
  private static boolean attempted;
  private static volatile boolean available;
  private static volatile String probeText;

  static synchronized void ensureLoaded(Context ctx) {
    if (attempted) return;
    attempted = true;

    // 1. Standard Android loader (works in standalone emu APK).
    if (tryLoadLibrary()) return;

    // 2. Xposed host process lookup via ModPath.modulePath.
    String modPath = ModPath.modulePath;
    if (modPath != null && modPath.length() > 0) {
      if (tryLoadFromApkSiblings(modPath)) return;
      if (ctx != null && tryExtractAndLoad(ctx, modPath)) return;
    }

    // 3. Last resort: check current app's APK if ctx is present.
    if (ctx != null) {
      try {
        String ownApk = ctx.getPackageCodePath();
        if (ownApk != null && !ownApk.equals(modPath)) {
          if (tryLoadFromApkSiblings(ownApk)) return;
          if (tryExtractAndLoad(ctx, ownApk)) return;
        }
      } catch (Throwable ignored) {}
    }

    Xlog.log("aaroad: NativeNeon unavailable (falling back to Java/MediaCodec)");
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
      // Android 5+ layout: <apkDir>/lib/{arm64,arm}/libaaroad_neon.so
      String[] subDirs = is64Bit() ? new String[] {"lib/arm64", "lib/arm"} : new String[] {"lib/arm"};
      for (int i = 0; i < subDirs.length; i++) {
        File cand = new File(parent, subDirs[i] + "/" + SO_FILE);
        if (cand.isFile() && cand.canRead() && trySystemLoad(cand.getAbsolutePath())) return true;
      }
    }
    // Android 4.2.2 (MY16ADA) layout: /data/app/<pkg-N>.apk -> /data/app-lib/<pkg-N>/libaaroad_neon.so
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
      Xlog.log("aaroad: NativeNeon loaded (" + p + ")");
      return true;
    } catch (Throwable t) {
      Xlog.log("aaroad: NativeNeon probe failed: " + t);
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

  static long blurAlbumBackdrop(Bitmap bmp, int radius, boolean darkMode) {
    if (!available || bmp == null || bmp.isRecycled()) return -1L;
    try {
      return nativeBlurBitmap(bmp, radius, darkMode ? 1 : 0);
    } catch (Throwable ignored) {
      return -1L;
    }
  }

  static long h264Create(int threads) {
    if (!available) return 0L;
    try {
      return nativeH264Create(threads);
    } catch (Throwable ignored) {
      return 0L;
    }
  }

  static int h264Decode(long handle, byte[] data, int len) {
    if (!available || handle == 0L || data == null || len <= 0) return -1;
    try {
      return nativeH264Decode(handle, data, len);
    } catch (Throwable ignored) {
      return -1;
    }
  }

  static int h264UploadGl(long handle, int texY, int texU, int texV, boolean forceRealloc, int[] outDims4) {
    if (!available || handle == 0L || outDims4 == null || outDims4.length < 4) return 0;
    try {
      return nativeH264UploadGl(handle, texY, texU, texV, forceRealloc, outDims4);
    } catch (Throwable ignored) {
      return 0;
    }
  }

  static int h264AvgDecodeUs(long handle) {
    if (!available || handle == 0L) return 0;
    try {
      return nativeH264AvgDecodeUs(handle);
    } catch (Throwable ignored) {
      return 0;
    }
  }

  static void h264Destroy(long handle) {
    if (!available || handle == 0L) return;
    try {
      nativeH264Destroy(handle);
    } catch (Throwable ignored) {
    }
  }

  private static final GlCull.NativeOps GL_CULL_OPS = new GlCull.NativeOps() {
    @Override
    public long create(int groups, int count, int[] gFrom,
                       float[] bx0, float[] by0, float[] bx1, float[] by1,
                       float[] cx, float[] cy, float[] cr,
                       int[] cStart, int[] cCount) {
      if (!available) return 0L;
      try {
        return nativeCullCreate(groups, count, gFrom, bx0, by0, bx1, by1, cx, cy, cr, cStart, cCount);
      } catch (Throwable ignored) {
        return 0L;
      }
    }

    @Override
    public int cull(long handle, float ce, float cn, float ch, float sh, float ik,
                    float x0, float x1, float z0, float z1, int gap,
                    int[] rStart, int[] rLen, int[] rFrom, int[] meta3) {
      if (!available || handle == 0L) return 0;
      try {
        return nativeCullRun(handle, ce, cn, ch, sh, ik, x0, x1, z0, z1, gap, rStart, rLen, rFrom, meta3);
      } catch (Throwable ignored) {
        return 0;
      }
    }

    @Override
    public boolean pack(java.nio.ByteBuffer directBuf, float[][] pts, float[] at, float[] len, int count) {
      if (!available || directBuf == null || !directBuf.isDirect()) return false;
      try {
        return nativeCullPack(directBuf, pts, at, len, count);
      } catch (Throwable ignored) {
        return false;
      }
    }

    @Override
    public void destroy(long handle) {
      if (!available || handle == 0L) return;
      try {
        nativeCullDestroy(handle);
      } catch (Throwable ignored) {
      }
    }
  };

  static GlCull.NativeOps glCullOps() {
    return available ? GL_CULL_OPS : null;
  }

  private static native String nativeProbe();
  private static native long nativeBlurBitmap(Bitmap bmp, int radius, int darkMode);
  private static native long nativeH264Create(int threads);
  private static native int nativeH264Decode(long handle, byte[] data, int len);
  private static native int nativeH264UploadGl(long handle, int texY, int texU, int texV, boolean forceRealloc, int[] outDims4);
  private static native int nativeH264AvgDecodeUs(long handle);
  private static native void nativeH264Destroy(long handle);
  private static native long nativeCullCreate(int groups, int count, int[] gFrom,
      float[] bx0, float[] by0, float[] bx1, float[] by1,
      float[] cx, float[] cy, float[] cr, int[] cStart, int[] cCount);
  private static native int nativeCullRun(long handle, float ce, float cn, float ch, float sh, float ik,
      float x0, float x1, float z0, float z1, int gap,
      int[] rStart, int[] rLen, int[] rFrom, int[] meta3);
  private static native boolean nativeCullPack(java.nio.ByteBuffer directBuf, float[][] pts, float[] at, float[] len, int count);
  private static native void nativeCullDestroy(long handle);

  private NativeNeon() {}
}
