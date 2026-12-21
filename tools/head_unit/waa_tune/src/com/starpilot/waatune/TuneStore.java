package com.starpilot.waatune;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Properties;

/**
 * Reads and writes /data/local/tmp/aa_tune.properties using the exact keys
 * consumed by aaroad's Waa.loadTune():
 *   fps   = 30 | 60 (default 60)
 *   dpi   = 0 (stock) | 1..999
 *   vtime = 0 | 1 (default 1)
 *
 * Falls back to app-private storage if /data/local/tmp is not writable (e.g. unrooted device).
 */
public final class TuneStore {
  public static final String HU_PATH = "/data/local/tmp/aa_tune.properties";
  public static final int DEFAULT_FPS = 60;
  public static final int DEFAULT_DPI = 0;
  public static final int DEFAULT_VTIME = 1;

  public static final class Config {
    public int fps = DEFAULT_FPS;
    public int dpi = DEFAULT_DPI;
    public int vtime = DEFAULT_VTIME;
    public String activePath = HU_PATH;
    public boolean usingFallback = false;

    public String toPropertiesText() {
      return "# WAA video tuning (read by aaroad Waa.loadTune on startGAL)\n"
          + "fps=" + fps + "\n"
          + "dpi=" + dpi + "\n"
          + "vtime=" + vtime + "\n";
    }
  }

  private TuneStore() {}

  public static Config load(Context ctx) {
    Config cfg = new Config();
    File target = new File(HU_PATH);
    if (!target.isFile() || !target.canRead()) {
      File fallback = new File(ctx.getFilesDir(), "aa_tune.properties");
      if (fallback.isFile()) {
        target = fallback;
        cfg.usingFallback = true;
      }
    }
    cfg.activePath = target.getAbsolutePath();
    if (!target.isFile()) {
      return cfg;
    }
    FileInputStream in = null;
    try {
      Properties p = new Properties();
      in = new FileInputStream(target);
      p.load(in);
      try {
        int f = Integer.parseInt(p.getProperty("fps", "60").trim());
        if (f == 30 || f == 60) cfg.fps = f;
      } catch (Throwable ignored) {}
      try {
        int d = Integer.parseInt(p.getProperty("dpi", "0").trim());
        if (d >= 0 && d < 1000) cfg.dpi = d;
      } catch (Throwable ignored) {}
      try {
        cfg.vtime = Integer.parseInt(p.getProperty("vtime", "1").trim()) == 0 ? 0 : 1;
      } catch (Throwable ignored) {}
    } catch (Throwable ignored) {
    } finally {
      if (in != null) {
        try { in.close(); } catch (IOException ignored) {}
      }
    }
    return cfg;
  }

  public static String save(Context ctx, Config cfg) throws IOException {
    // Clamp to Waa.java accepted ranges
    if (cfg.fps != 30 && cfg.fps != 60) cfg.fps = DEFAULT_FPS;
    if (cfg.dpi < 0 || cfg.dpi >= 1000) cfg.dpi = DEFAULT_DPI;
    cfg.vtime = cfg.vtime == 0 ? 0 : 1;

    byte[] bytes = cfg.toPropertiesText().getBytes("UTF-8");
    File huFile = new File(HU_PATH);
    try {
      writeAtomically(huFile, bytes);
      try { huFile.setReadable(true, false); } catch (Throwable ignored) {}
      cfg.activePath = huFile.getAbsolutePath();
      cfg.usingFallback = false;
      return cfg.activePath;
    } catch (IOException e) {
      File fallback = new File(ctx.getFilesDir(), "aa_tune.properties");
      writeAtomically(fallback, bytes);
      cfg.activePath = fallback.getAbsolutePath();
      cfg.usingFallback = true;
      return cfg.activePath;
    }
  }

  private static void writeAtomically(File target, byte[] bytes) throws IOException {
    File parent = target.getParentFile();
    if (parent != null && !parent.exists()) {
      parent.mkdirs();
    }
    File tmp = new File(target.getAbsolutePath() + ".tmp");
    FileOutputStream out = null;
    try {
      out = new FileOutputStream(tmp, false);
      out.write(bytes);
      out.flush();
      out.getFD().sync();
    } finally {
      if (out != null) {
        try { out.close(); } catch (IOException ignored) {}
      }
    }
    if (!tmp.renameTo(target)) {
      // Fallback overwrite in case rename fails across modes
      FileOutputStream direct = null;
      try {
        direct = new FileOutputStream(target, false);
        direct.write(bytes);
        direct.flush();
      } finally {
        if (direct != null) {
          try { direct.close(); } catch (IOException ignored) {}
        }
        tmp.delete();
      }
    }
  }
}
