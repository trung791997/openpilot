package com.starpilot.aaroad;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;

// The stock Android Auto app stores the next-turn road in mRoad but hardcodes the
// cluster's guidance point name to "" and its road-name code/length to 0, so the
// meter shows the arrow and distance only. Fill them from mRoad. Any failure leaves
// the stock values in place.
//
// mRoad is often Google's instruction text ("Turn right", "Your destination is on the
// right"), which stock also sends as the present-location name. Only a street name is
// sent: "onto X" / "on X" is cut out, other instruction text becomes no name.
// The cluster answers every send with reply 2 (not stored). A replay of the turn on reply 2
// (2026-10-28) never got it stored, and since Android Auto repeats the turn every second it
// replayed every second; each replay carries no distance, so the stock distance bar flickered
// to 0 (Peter, 2026-10-29). Removed.
public class Hook implements IXposedHookLoadPackage, IXposedHookZygoteInit {

  private static volatile String lastStreetLine;  // the last "street from" line logged

  private static final String PKG = "com.mitsubishielectric.ada.app.androidauto";
  private static final String NFM = PKG + ".navigation.NavigationFocusManager";
  private static final int MAX_CHARS = 31;  // 5-bit length field, same cap as present location
  private static final int MAX_BYTES = 36;  // CanFormatAnalyze.replyBcanNavGuide4 truncates here

  @Override
  public void initZygote(StartupParam startupParam) {
    ModPath.modulePath = startupParam.modulePath;  // the map's car icon is read from the module apk
  }

  @Override
  public void handleLoadPackage(LoadPackageParam lpparam) throws Throwable {
    try {
      Relay.install(lpparam.packageName, lpparam.processName);
    } catch (Throwable t) {
      Xlog.log("aaroad: map relay failed: " + t);
    }
    try {
      ClusterStreamRelay.install(lpparam.packageName, lpparam.processName);
    } catch (Throwable t) {
      Xlog.log("aaroad: cstream relay failed: " + t);
    }
    try {
      Cast.install(lpparam.packageName);
    } catch (Throwable t) {
      Xlog.log("aaroad: cast hook failed: " + t);
    }
    try {
      Meter.install(lpparam.processName);
    } catch (Throwable t) {
      Xlog.log("aaroad: meter hook failed: " + t);
    }
    if (NavFake.PKG.equals(lpparam.packageName)) {
      try {
        NavFake.install(lpparam.classLoader);
      } catch (Throwable t) {
        Xlog.log("aaroad: guidance device hook failed: " + t);
      }
      return;
    }
    try {
      KeyFix.install(lpparam.packageName, lpparam.processName, lpparam.classLoader);
    } catch (Throwable t) {
      Xlog.log("waa: keyfix hook failed: " + t);
    }
    try {
      ClusterAa.install(lpparam.packageName, lpparam.classLoader);
    } catch (Throwable t) {
      Xlog.log("waa: cluster hook failed: " + t);
    }
    try {
      Tile.install(lpparam.packageName, lpparam.classLoader);
    } catch (Throwable t) {
      Xlog.log("aaroad: smartphone tile hook failed: " + t);
    }
    try {
      UiBoost.install(lpparam.packageName, lpparam.classLoader);
    } catch (Throwable t) {
      Xlog.log("aaroad: uiboost hook failed: " + t);
    }
    try {
      TouchSmooth.install(lpparam.packageName, lpparam.classLoader);
    } catch (Throwable t) {
      Xlog.log("aaroad: touchsmooth hook failed: " + t);
    }
    try {
      PcQuiet.install(lpparam.packageName, lpparam.classLoader);
    } catch (Throwable t) {
      Xlog.log("waa: pcquiet install failed: " + t);
    }
    try {
      EmuAudio.install(lpparam.packageName);
    } catch (Throwable t) {
      Xlog.log("waa: emuaudio install failed: " + t);
    }
    try {
      AlQuiet.install(lpparam.packageName, lpparam.classLoader);
    } catch (Throwable t) {
      Xlog.log("waa: alquiet install failed: " + t);
    }
    try {
      ClimateBridge.install(lpparam.packageName, lpparam.classLoader);
    } catch (Throwable t) {
      Xlog.log("aaroad: climate bridge failed: " + t);
    }
    try {
      CieloAirconHost.install(lpparam.packageName, lpparam.classLoader);
    } catch (Throwable t) {
      Xlog.log("aaroad: cielo aircon host failed: " + t);
    }
    if (!PKG.equals(lpparam.packageName)) return;
    try {
      CieloUltraHost.install(lpparam.packageName, lpparam.classLoader);
    } catch (Throwable t) {
      Xlog.log("aaroad: cielo ultra host failed: " + t);
    }
    try {
      VendorTunnel.install(lpparam.packageName, lpparam.processName, lpparam.classLoader);
    } catch (Throwable t) {
      Xlog.log("aaroad: aa vendor tunnel hook failed: " + t);
    }
    try {
      Waa.install(lpparam.packageName, lpparam.processName, lpparam.classLoader);
    } catch (Throwable t) {
      Xlog.log("aaroad: waa hook failed: " + t);
    }
    try {
      Switch.install(lpparam.packageName, lpparam.processName, lpparam.classLoader);
    } catch (Throwable t) {
      Xlog.log("waa: switch hook failed: " + t);
    }
    try {
      VidProbe.install(lpparam.packageName, lpparam.classLoader);
    } catch (Throwable t) {
      Xlog.log("waa: vidprobe hook failed: " + t);
    }
    final Class<?> nfm;
    try {
      nfm = XposedHelpers.findClass(NFM, lpparam.classLoader);
    } catch (Throwable t) {
      Xlog.log("aaroad: " + NFM + " not found: " + t);
      return;
    }

    try {
      XposedHelpers.findAndHookMethod(nfm, "setGuidancePointName", new XC_MethodHook() {
        @Override
        protected void afterHookedMethod(MethodHookParam param) {
          try {
            String road = road(param.thisObject);
            if (road != null) param.setResult(encode(road, charset(param.thisObject)));
          } catch (Throwable t) {
            Xlog.log(t);
          }
        }
      });
    } catch (Throwable t) {
      Xlog.log("aaroad: hook setGuidancePointName failed: " + t);
    }

    try {
      XposedHelpers.findAndHookMethod(nfm, "setNavGuide",
          "com.mitsubishielectric.ada.appservice.navigation.NavGuide", new XC_MethodHook() {
        @Override
        protected void afterHookedMethod(MethodHookParam param) {
          try {
            String road = road(param.thisObject);
            if (road == null) return;
            String cs = charset(param.thisObject);
            int code = "UTF-16BE".equals(cs) ? 1 : "GB18030".equals(cs) ? 2 : 0;
            Object guide = param.args[0];
            XposedHelpers.callMethod(guide, "setGuidanceRoadNameCode", code);
            XposedHelpers.callMethod(guide, "setGuidanceRoadNameNum", fit(road, cs).length());
          } catch (Throwable t) {
            Xlog.log(t);
          }
        }
      });
    } catch (Throwable t) {
      Xlog.log("aaroad: hook setNavGuide failed: " + t);
    }
    XC_MethodHook streetOnly = new XC_MethodHook() {
      @Override
      protected void beforeHookedMethod(MethodHookParam param) {
        try {
          String raw = (String) XposedHelpers.getObjectField(param.thisObject, "mRoad");
          param.setObjectExtra("raw", raw);
          XposedHelpers.setObjectField(param.thisObject, "mRoad", road(param.thisObject));
          param.setObjectExtra("swapped", Boolean.TRUE);
        } catch (Throwable t) {
          Xlog.log(t);
        }
      }

      @Override
      protected void afterHookedMethod(MethodHookParam param) {
        if (param.getObjectExtra("swapped") == null) return;
        try {
          XposedHelpers.setObjectField(param.thisObject, "mRoad", param.getObjectExtra("raw"));
        } catch (Throwable t) {
          Xlog.log(t);
        }
      }
    };
    for (String m : new String[] {"setPresentLocationName", "setPresentLocationNameCharacterNum",
                                  "setPresentLocationNameState"}) {
      try {
        XposedHelpers.findAndHookMethod(nfm, m, streetOnly);
      } catch (Throwable t) {
        Xlog.log("aaroad: hook " + m + " failed: " + t);
      }
    }

    try {
      XposedHelpers.findAndHookMethod(nfm, "onNextTurn", String.class, int.class, int.class, byte[].class,
          int.class, int.class, new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
          // the raw text too: a turn with no street (2026-10-30, parking lot) left no way to tell what the phone sent
          // once a change: the phone repeats the same turn text every second or so (the I-35 drive logged 5,677 of them)
          String raw = (String) param.args[0], line = street(raw) + "\u0000" + raw;
          if (line.equals(lastStreetLine)) return;
          lastStreetLine = line;
          Xlog.log("aaroad: street \"" + street(raw) + "\" from \"" + raw + "\"");
        }
      });
    } catch (Throwable t) {
      Xlog.log("aaroad: hook onNextTurn failed: " + t);
    }

    // Panel off (Peter 2026-11-07 drive): each turn it sends makes Honda Hack's receiver in the cluster process
    // re-read its settings three times on the cluster's main thread, each read starting a thread. At 17:54 one of
    // those thread starts hung that main thread for good: the map froze, and Android Auto's own turn arrow (its route,
    // not the comma's) sat over it. The dash turn card comes from the comma, so nothing is lost while the map shows.
    if (Panel.ENABLED) {
      try {
        Panel.install(nfm);
      } catch (Throwable t) {
        Xlog.log("aaroad: panel hook failed: " + t);
      }
    }
    try {
      AaNav.install(nfm);
    } catch (Throwable t) {
      Xlog.log("waa: aanav hook failed: " + t);
    }
    Xlog.log("aaroad: hooked " + NFM);
  }

  private static final String[] INSTRUCTION = {
    "turn ", "continue", "keep ", "take ", "merge", "head ", "make ", "slight ", "sharp ", "exit",
    "enter ", "use ", "your destination", "destination", "at the ", "arrive", "go ", "stay ",
    "follow ", "u-turn", "drive ", "proceed", "bear ", "then ", "in ", "you have arrived"};

  private static String road(Object nfm) {
    return street((String) XposedHelpers.getObjectField(nfm, "mRoad"));
  }

  // Street name in an Android Auto road/instruction string, or null if it has none.
  static String street(String road) {
    if (road == null) return null;
    String s = road.trim();
    while (s.endsWith(".")) s = s.substring(0, s.length() - 1).trim();
    String lower = s.toLowerCase(java.util.Locale.US);
    int i = lower.lastIndexOf(" onto ");
    if (i >= 0) {
      s = s.substring(i + 6);
    } else {
      boolean instruction = false;
      for (String p : INSTRUCTION) instruction |= lower.startsWith(p);
      // "Exit 19A Walnut Hill Lane" is the sign, not an instruction ("Exit right", "Exit the roundabout"): it was nulled
      if (lower.length() > 5 && lower.startsWith("exit ") && Character.isDigit(lower.charAt(5))) instruction = false;
      if (instruction) {
        i = lower.indexOf(" on ");
        if (i < 0 || lower.contains("destination")) return null;
        s = s.substring(i + 4);
      }
    }
    String l = s.toLowerCase(java.util.Locale.US);
    if (l.startsWith("toward ")) {
      s = s.substring(7);
      l = l.substring(7);
    }
    i = l.indexOf(" toward ");
    if (i >= 0) s = s.substring(0, i);
    l = s.toLowerCase(java.util.Locale.US).trim();
    if (l.startsWith("the left") || l.startsWith("the right") || l.equals("left") || l.equals("right")) return null;
    s = s.trim();
    return s.length() == 0 ? null : s;
  }

  private static String charset(Object nfm) {
    String cs = (String) XposedHelpers.getObjectField(nfm, "mCharsetCode");
    return cs == null ? "UTF-8" : cs;
  }

  // Longest prefix within both caps, never splitting a surrogate pair.
  private static String fit(String road, String cs) {
    int end = Math.min(road.length(), MAX_CHARS);
    while (end > 0) {
      if (Character.isHighSurrogate(road.charAt(end - 1))) { end--; continue; }
      try {
        if (road.substring(0, end).getBytes(cs).length <= MAX_BYTES) break;
      } catch (java.io.UnsupportedEncodingException e) {
        return "";
      }
      end--;
    }
    return road.substring(0, end);
  }

  private static byte[] encode(String road, String cs) throws java.io.UnsupportedEncodingException {
    return fit(road, cs).getBytes(cs);
  }
}
