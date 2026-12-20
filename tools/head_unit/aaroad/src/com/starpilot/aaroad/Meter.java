package com.starpilot.aaroad;

import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.TextView;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import java.util.WeakHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Honda Hack's Civic meter (meter_civic.xml) puts the nav distance and street in a 180 px column at
// the top left, where the street's first letter ran under the speedometer ring (2026-10-28 photo).
// The 2026-10-28 rearrangement never ran: seg_dist and next_road sit in a LinearLayout (turn_layout),
// not the RelativeLayout it waited for. Replaced by the continuous map (MapView, Layout B of the
// 2026-10-29 mockup), which draws the distance, bar and street itself from Honda Hack's text views.
//
// The map is added behind navi_layout once per meter view, on the first text Honda Hack sets inside it (the
// speed and compass update with no route). It used to wait for a nav text, so the map only came up once a route
// started (Peter 2026-10-30), although navi_layout shows with nav off too. Honda Hack re-creates the meter when
// its settings change. Any failure leaves its layout untouched.
final class Meter {
  private static final double FEET_PER_METER = 3.28084;
  private static final Pattern DIST = Pattern.compile("^\\s*([0-9]+(?:\\.[0-9]+)?)\\s*(ft|mi|m|km)\\b");

  private static boolean installed;
  private static final WeakHashMap<View, String> names = new WeakHashMap<View, String>();
  private static final WeakHashMap<View, Boolean> mapped = new WeakHashMap<View, Boolean>();

  static synchronized void install(String process) {
    if (installed || process == null || !process.contains("externaldisplay")) return;
    installed = true;
    XposedHelpers.findAndHookMethod(TextView.class, "setText", CharSequence.class, TextView.BufferType.class,
        new XC_MethodHook() {
      @Override
      protected void afterHookedMethod(MethodHookParam param) {
        TextView v = (TextView) param.thisObject;
        try {
          ViewGroup navi = navi(v);
          if (navi == null || mapped.containsKey(navi)) return;
          if (!(navi.getParent() instanceof ViewGroup)) return;  // not attached yet: retry on a later text
          ViewGroup root = (ViewGroup) navi.getParent();
          String pkg = v.getResources().getResourcePackageName(v.getId());
          MapView map = new MapView(root.getContext(), navi, pkg);
          root.addView(map, 0,
              new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
          mapped.put(navi, Boolean.TRUE);  // only once the map is in: a throw before this retries on the next text
          // The roads on the GPU, under the map (Peter 2026-10-30); without it the map draws them itself as before.
          if (MapView.GPU) {
            try {
              GlRoads gl = new GlRoads(root.getContext(), map);
              root.addView(gl, 0,
                  new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
              map.gpu = gl;
              gl.setShown(map.getVisibility() == View.VISIBLE);  // the map may have gone live already
            } catch (Throwable t) {
              MapView.say("aaroad: gpu roads off: " + t);
            }
          }
          try {
            ClusterStreamView cstream = new ClusterStreamView(root.getContext());
            root.addView(cstream,
                new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
          } catch (Throwable ct) {
            MapView.say("aaroad: cstream view failed: " + ct);
          }
          Feed.start();
          MapView.say("aaroad: meter map added");
        } catch (Throwable t) {
          MapView.say("aaroad: meter map failed: " + t);
        }
      }
    });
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
