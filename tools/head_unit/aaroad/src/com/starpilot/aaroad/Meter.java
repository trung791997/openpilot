package com.starpilot.aaroad;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.ImageView;
import android.widget.TextView;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import java.io.File;
import java.io.FileInputStream;
import java.util.Properties;
import java.util.WeakHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Attaches the 3 Civic cluster displays inside externaldisplay (MapView + GlRoads, ClusterStreamView,
// and CieloClusterCard) and watches /data/local/tmp/cluster_mode.properties (written by waa_bridge :5289
// /cluster?mode=map|cielo|cast|stock) so the user can switch cluster displays live from their phone.
final class Meter {
  static final String CLUSTER_MODE_PATH = "/data/local/tmp/cluster_mode.properties";
  private static final double FEET_PER_METER = 3.28084;
  private static final Pattern DIST = Pattern.compile("^\\s*([0-9]+(?:\\.[0-9]+)?)\\s*(ft|mi|m|km)\\b");

  private static boolean installed;
  private static final WeakHashMap<View, String> names = new WeakHashMap<View, String>();
  private static final WeakHashMap<View, Boolean> mapped = new WeakHashMap<View, Boolean>();
  private static volatile CieloClusterCard activeCielo;
  private static volatile String lastMode = "map";
  private static ClusterPageReader pageReader;
  private static final Handler modeUi = new Handler(Looper.getMainLooper());
  private static Runnable activeWatcher;
  private static volatile Runnable reviveWatcher;

  static synchronized void install(String process) {
    if (installed || process == null || !process.contains("externaldisplay")) return;
    installed = true;
    XposedHelpers.findAndHookMethod(ImageView.class, "setImageBitmap", Bitmap.class, new XC_MethodHook() {
      @Override
      protected void afterHookedMethod(MethodHookParam param) {
        try {
          CieloClusterCard cc = activeCielo;
          if (cc == null || cc.getVisibility() != View.VISIBLE) return;
          ImageView iv = (ImageView) param.thisObject;
          if ("turn_icon".equals(name(iv))) {
            cc.setExternalNavIcon((Bitmap) param.args[0]);
          }
        } catch (Throwable ignored) {}
      }
    });
    XposedHelpers.findAndHookMethod(ImageView.class, "setImageDrawable", Drawable.class, new XC_MethodHook() {
      @Override
      protected void afterHookedMethod(MethodHookParam param) {
        try {
          CieloClusterCard cc = activeCielo;
          if (cc == null || cc.getVisibility() != View.VISIBLE) return;
          ImageView iv = (ImageView) param.thisObject;
          if (!"turn_icon".equals(name(iv))) return;
          Drawable d = (Drawable) param.args[0];
          if (d == null) {
            cc.setExternalNavIcon(null);
          } else if (d instanceof BitmapDrawable) {
            cc.setExternalNavIcon(((BitmapDrawable) d).getBitmap());
          } else {
            int dw = d.getIntrinsicWidth() > 0 ? Math.min(96, d.getIntrinsicWidth()) : 48;
            int dh = d.getIntrinsicHeight() > 0 ? Math.min(96, d.getIntrinsicHeight()) : 48;
            Bitmap b = Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888);
            Canvas bc = new Canvas(b);
            d.setBounds(0, 0, dw, dh);
            d.draw(bc);
            cc.setExternalNavIcon(b);
          }
        } catch (Throwable ignored) {}
      }
    });
    XposedHelpers.findAndHookMethod(TextView.class, "setText", CharSequence.class, TextView.BufferType.class,
        new XC_MethodHook() {
      @Override
      protected void afterHookedMethod(MethodHookParam param) {
        TextView v = (TextView) param.thisObject;
        try {
          // Mirror live distance / street text into CieloClusterCard as fallback when Feed nav is absent
          CieloClusterCard cc = activeCielo;
          if (cc != null && cc.getVisibility() == View.VISIBLE && param.args[0] != null) {
            String nm = name(v);
            if ("seg_dist".equals(nm)) cc.setExternalNav(param.args[0].toString().trim(), null);
            else if ("next_road".equals(nm)) cc.setExternalNav(null, param.args[0].toString().trim());
          }

          ViewGroup navi = navi(v);
          if (navi == null) return;
          if (mapped.containsKey(navi)) {
            if (activeWatcher == null && reviveWatcher != null) {
              modeUi.post(reviveWatcher);
            }
            return;
          }
          if (!(navi.getParent() instanceof ViewGroup)) return;  // not attached yet: retry on a later text
          ViewGroup root = (ViewGroup) navi.getParent();
          String pkg = v.getResources().getResourcePackageName(v.getId());
          final MapView map = new MapView(root.getContext(), navi, pkg);
          root.addView(map, 0,
              new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
          mapped.put(navi, Boolean.TRUE);

          GlRoads glTmp = null;
          if (MapView.GPU) {
            try {
              glTmp = new GlRoads(root.getContext(), map);
              root.addView(glTmp, 0,
                  new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
              map.gpu = glTmp;
              glTmp.setShown(map.getVisibility() == View.VISIBLE);
            } catch (Throwable t) {
              MapView.say("aaroad: gpu roads off: " + t);
            }
          }
          final GlRoads gl = glTmp;

          CieloClusterCard cieloTmp = null;
          try {
            cieloTmp = new CieloClusterCard(root.getContext());
            cieloTmp.setVisibility(View.GONE);
            root.addView(cieloTmp,
                new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            activeCielo = cieloTmp;
          } catch (Throwable ct) {
            MapView.say("aaroad: cielo cluster card failed: " + ct);
          }
          final CieloClusterCard cielo = cieloTmp;

          ClusterStreamView csTmp = null;
          try {
            csTmp = new ClusterStreamView(root.getContext());
            root.addView(csTmp,
                new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
          } catch (Throwable ct) {
            MapView.say("aaroad: cstream view failed: " + ct);
          }
          final ClusterStreamView cstream = csTmp;

          startModeWatcher(map, gl, cielo, cstream);
          Feed.start();
          MapView.say("aaroad: meter 3-mode cluster stack attached (map/cielo/cast/stock)");
        } catch (Throwable t) {
          MapView.say("aaroad: meter map failed: " + t);
        }
      }
    });
  }

  private static void startModeWatcher(final MapView map, final GlRoads gl,
      final CieloClusterCard cielo, final ClusterStreamView cstream) {
    if (activeWatcher != null) modeUi.removeCallbacks(activeWatcher);
    final long[] lastMtime = new long[] {-1L};
    final boolean[] lastSuppressed = new boolean[] {false};
    final ClusterPageReader reader = new ClusterPageReader(map.getContext(), new Runnable() {
      @Override public void run() {
        boolean sup = pageReader != null && pageReader.shouldSuppressOverlay();
        if (sup != lastSuppressed[0]) {
          lastSuppressed[0] = sup;
          applyMode(lastMode, map, gl, cielo, cstream, sup);
        }
      }
    });
    pageReader = reader;
    reader.start();

    final Runnable tick = new Runnable() {
      @Override public void run() {
        if (activeWatcher != this) return;
        File f = new File(CLUSTER_MODE_PATH);
        long mt = f.isFile() ? f.lastModified() : 0L;
        boolean sup = reader.shouldSuppressOverlay();
        boolean changed = false;
        if (mt != lastMtime[0]) {
          lastMtime[0] = mt;
          String mode = readMode(f);
          if (!mode.equals(lastMode) || mt == 0L) {
            lastMode = mode;
            changed = true;
          }
        }
        if (sup != lastSuppressed[0]) {
          lastSuppressed[0] = sup;
          changed = true;
        }
        if (changed) {
          applyMode(lastMode, map, gl, cielo, cstream, sup);
        }
        modeUi.postDelayed(this, 1000L);
      }
    };
    activeWatcher = tick;
    final Runnable revive = new Runnable() {
      @Override public void run() {
        if (activeWatcher != null) return;
        activeWatcher = tick;
        lastMtime[0] = -1L;
        pageReader = reader;
        reader.start();
        applyMode(lastMode, map, gl, cielo, cstream, reader.shouldSuppressOverlay());
        modeUi.post(tick);
      }
    };
    reviveWatcher = revive;
    map.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
      @Override public void onViewAttachedToWindow(View v) {
        if (activeWatcher == null) revive.run();
      }
      @Override public void onViewDetachedFromWindow(View v) {
        if (activeWatcher == tick) {
          modeUi.removeCallbacks(tick);
          activeWatcher = null;
          reader.stop();
          if (pageReader == reader) pageReader = null;
        }
      }
    });
    modeUi.post(tick);
  }

  private static String readMode(File f) {
    if (!f.isFile() || !f.canRead()) return "map";
    FileInputStream in = null;
    try {
      Properties p = new Properties();
      in = new FileInputStream(f);
      p.load(in);
      String m = p.getProperty("mode", "map").trim().toLowerCase();
      if ("map".equals(m) || "cielo".equals(m) || "cast".equals(m) || "stock".equals(m)) return m;
    } catch (Throwable ignored) {
    } finally {
      if (in != null) try { in.close(); } catch (Throwable ignored) {}
    }
    return "map";
  }

  private static void applyMode(String mode, MapView map, GlRoads gl,
      CieloClusterCard cielo, ClusterStreamView cstream, boolean pageSuppressed) {
    boolean showMap = !pageSuppressed && "map".equals(mode);
    boolean showCielo = !pageSuppressed && "cielo".equals(mode);
    boolean allowCast = !pageSuppressed && ("cast".equals(mode) || "map".equals(mode));

    map.setModeSuppressed(!showMap);
    if (!showMap && gl != null) gl.setShown(false);

    if (cielo != null) {
      cielo.setVisibility(showCielo ? View.VISIBLE : View.GONE);
      if (showCielo) cielo.startLive();
      else cielo.stopLive();
    }
    if (cstream != null) {
      cstream.setModeAllowed(allowCast);
    }
    MapView.say("aaroad: cluster mode -> " + mode + (pageSuppressed ? " (yielded to HU interrupt/page)" : ""));
  }

  private static ViewGroup navi(View v) {
    for (ViewParent p = v.getParent(); p instanceof View; p = p.getParent()) {
      if ("navi_layout".equals(name((View) p))) return (ViewGroup) p;
    }
    return null;
  }

  // Feet in Honda Hack's distance text ("350 ft", "0.3 mi"), or -1.
  static double feet(CharSequence text) {
    if (text == null) return -1;
    Matcher m = DIST.matcher(text.toString());
    if (!m.find()) return -1;
    double n = Double.parseDouble(m.group(1));
    String u = m.group(2);
    return u.equals("ft") ? n : u.equals("mi") ? n * 5280 : u.equals("km") ? n * 1000 * FEET_PER_METER : n * FEET_PER_METER;
  }

  private static String name(View v) {
    if (names.containsKey(v)) return names.get(v);
    String n = null;
    if (v.getId() != View.NO_ID) {
      try {
        n = v.getResources().getResourceEntryName(v.getId());
      } catch (Throwable ignored) {
      }
    }
    names.put(v, n);
    return n;
  }

  private Meter() {}
}
