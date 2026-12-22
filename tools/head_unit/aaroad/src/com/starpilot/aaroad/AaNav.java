package com.starpilot.aaroad;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import java.io.ByteArrayOutputStream;
import java.io.File;
import org.json.JSONObject;

// Wireless Android Auto turn cards on the cluster map (TURN_CARDS_DESIGN.md option a). Runs in the AA app: after-hooks
// on NavigationFocusManager.onNextTurn / onNextTurnDistance / onStatus build the same Feed.Nav fields the comma sends
// ("nav": type, modifier, text, road, exit, degrees, left, distance) and send them to the map as one JSON datagram,
// {"v":1,"t":"aanav","on":0|1,"nav":{...}}, over the socket VendorTunnel already serves to the map. Feed.handle keeps it
// in Feed.aaNav; MapView.turnNav shows it only when the comma's own nav is not fresh. Nothing is sent to Honda Hack.
// Kill switch: /data/local/tmp/waa_no_aanav. Logs: tag "waa: aanav", on change only, road names cut to 3 characters.
final class AaNav {
  private static final String KILL_FILE = "/data/local/tmp/waa_no_aanav";
  private static final long MIN_GAP_MS = 300;

  private static boolean installed, active, sentOn;
  private static String event = "", side = "", text = "", road = "", iconB64 = "";
  private static int exit, degrees, meters = -1;
  private static long lastSend;
  private static String lastTurnLog = "", lastStatusLog = "";

  static synchronized void install(Class<?> nfm) {
    if (installed) return;
    installed = true;
    XposedHelpers.findAndHookMethod(nfm, "onNextTurn", String.class, int.class, int.class, byte[].class,
        int.class, int.class, new XC_MethodHook() {
      @Override
      protected void afterHookedMethod(MethodHookParam param) {
        try {
          turn(param.thisObject, (String) param.args[0], (byte[]) param.args[3],
              (Integer) param.args[4], (Integer) param.args[5]);
        } catch (Throwable t) {
          Xlog.log("waa: aanav turn failed: " + t);
        }
      }
    });
    XposedHelpers.findAndHookMethod(nfm, "onNextTurnDistance", int.class, int.class, float.class, int.class,
        new XC_MethodHook() {
      @Override
      protected void afterHookedMethod(MethodHookParam param) {
        try {
          distance((Integer) param.args[0]);
        } catch (Throwable t) {
          Xlog.log("waa: aanav distance failed: " + t);
        }
      }
    });
    XposedHelpers.findAndHookMethod(nfm, "onStatus", int.class, new XC_MethodHook() {
      @Override
      protected void afterHookedMethod(MethodHookParam param) {
        try {
          status("ACTIVE".equals(String.valueOf(XposedHelpers.getObjectField(param.thisObject, "mStatus"))));
        } catch (Throwable t) {
          Xlog.log("waa: aanav status failed: " + t);
        }
      }
    });
    Xlog.log("waa: aanav installed");
  }

  private static synchronized void status(boolean now) {
    String s = now ? "active" : "inactive";
    if (!s.equals(lastStatusLog)) {
      lastStatusLog = s;
      Xlog.log("waa: aanav status " + s);
    }
    active = now;
    if (!now) {
      event = side = text = road = iconB64 = "";
      exit = degrees = 0;
      meters = -1;
      clear();
    }
  }

  private static synchronized void turn(Object nfm, String raw, byte[] turnImage, int turnNumber, int turnAngle) {
    event = String.valueOf(XposedHelpers.getObjectField(nfm, "mEvent"));
    side = String.valueOf(XposedHelpers.getObjectField(nfm, "mTurnSide"));
    text = raw == null ? "" : raw;
    String s = Hook.street(raw);
    road = s == null ? "" : s;
    exit = turnNumber;
    degrees = turnAngle;
    if (!active && isRealEvent(event)) {
      active = true;
      lastStatusLog = "active";
      Xlog.log("waa: aanav status active (inferred from onNextTurn)");
    }
    // mDistanceMeters would still hold the previous turn until onNextTurnDistance
    String key = event + "/" + side + "/" + exit + "/" + road;
    if (!key.equals(lastTurnLog)) {
      lastTurnLog = key;
      meters = -1;
      iconB64 = encodeTurnIcon(turnImage);
      Xlog.log("waa: aanav turn ev=" + event + " side=" + side + " exit=" + exit + " deg=" + degrees
               + " icon=" + iconB64.length()
               + " road=" + (road.length() > 3 ? road.substring(0, 3) + "…" : road));
      send(true);
    } else {
      if (iconB64.isEmpty() && turnImage != null && turnImage.length > 0) {
        iconB64 = encodeTurnIcon(turnImage);
      }
      send(false);
    }
  }

  // Compacts Google Maps / Waze AA turn icon PNG to <= 2600 base64 chars so the aanav datagram stays < 4096 B.
  private static String encodeTurnIcon(byte[] raw) {
    if (raw == null || raw.length == 0 || raw.length > 65536) return "";
    try {
      if (raw.length <= 1900) {
        return Base64.encodeToString(raw, Base64.NO_WRAP);
      }
      Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length);
      if (bmp == null) return "";
      try {
        int max = Math.max(bmp.getWidth(), bmp.getHeight());
        Bitmap scaled = bmp;
        if (max > 48) {
          float sc = 48f / max;
          scaled = Bitmap.createScaledBitmap(bmp,
              Math.max(1, Math.round(bmp.getWidth() * sc)),
              Math.max(1, Math.round(bmp.getHeight() * sc)), true);
        }
        try {
          ByteArrayOutputStream bos = new ByteArrayOutputStream();
          scaled.compress(Bitmap.CompressFormat.PNG, 100, bos);
          byte[] png = bos.toByteArray();
          if (png.length <= 1950) {
            return Base64.encodeToString(png, Base64.NO_WRAP);
          }
          return "";
        } finally {
          if (scaled != bmp && !scaled.isRecycled()) scaled.recycle();
        }
      } finally {
        if (!bmp.isRecycled()) bmp.recycle();
      }
    } catch (Throwable ignored) {
      return "";
    }
  }

  private static boolean isRealEvent(String ev) {
    return ev != null && !ev.isEmpty() && !"null".equals(ev) && !"UNKNOWN".equals(ev) && !"NONE".equals(ev);
  }

  private static synchronized void distance(int m) {
    meters = m;
    if (!active && m >= 0 && isRealEvent(event)) {
      active = true;
      lastStatusLog = "active";
      Xlog.log("waa: aanav status active (inferred from onNextTurnDistance)");
    }
    if (isRealEvent(event)) send(false);
  }

  // Mapbox maneuver type and modifier for a GAL event and side (TURN_CARDS_DESIGN.md section 2).
  static String[] map(String ev, String sd) {
    String lr = "LEFT".equals(sd) ? "Left" : "RIGHT".equals(sd) ? "Right" : null;
    String plain = lr == null ? "straight" : lr.toLowerCase(java.util.Locale.US);
    if (ev.equals("DEPART")) return new String[] {"depart", plain};
    if (ev.equals("NAME_CHANGE")) return new String[] {"new name", "straight"};
    if (ev.equals("SLIGHT_TURN")) return new String[] {"turn", lr == null ? "straight" : "slight" + lr};
    if (ev.equals("TURN")) return new String[] {"turn", plain};
    if (ev.equals("SHARP_TURN")) return new String[] {"turn", lr == null ? "straight" : "sharp" + lr};
    if (ev.equals("U_TURN")) return new String[] {"turn", "uturn"};
    if (ev.equals("ON_RAMP")) return new String[] {"on ramp", plain};
    if (ev.equals("OFF_RAMP")) return new String[] {"off ramp", plain};
    if (ev.equals("FORK")) return new String[] {"fork", plain};
    if (ev.equals("MERGE")) return new String[] {"merge", plain};
    if (ev.startsWith("ROUNDABOUT")) return new String[] {"roundabout", plain};
    if (ev.equals("DESTINATION")) return new String[] {"arrive", plain};
    return new String[] {"continue", "straight"};  // STRAIGHT, ferries, unknown
  }

  private static void send(boolean force) {
    if (!active || event.isEmpty()) return;
    if (new File(KILL_FILE).exists()) {
      clear();
      return;
    }
    long now = android.os.SystemClock.uptimeMillis();
    if (!force && now - lastSend < MIN_GAP_MS) return;
    lastSend = now;
    try {
      String[] tm = map(event, side);
      JSONObject nav = new JSONObject().put("type", tm[0]).put("modifier", tm[1]).put("text", text).put("road", road)
          .put("exit", exit).put("degrees", degrees).put("left", false).put("distance", meters);
      if (!iconB64.isEmpty()) nav.put("icon", iconB64);
      emit("{\"v\":1,\"t\":\"aanav\",\"on\":1,\"nav\":" + nav + "}");
      sentOn = true;
    } catch (Throwable t) {
      Xlog.log("waa: aanav send failed: " + t);
    }
  }

  // Tells the map the card is over (status inactive, or the kill file appeared); once.
  private static void clear() {
    if (!sentOn) return;
    sentOn = false;
    try {
      emit("{\"v\":1,\"t\":\"aanav\",\"on\":0}");
      Xlog.log("waa: aanav cleared");
    } catch (Throwable ignored) {
    }
  }

  // Written by hand so "t":"aanav" always leads: API 17 org.json is HashMap-backed and put it at byte 76 of 88
  // (stock 4.2.2 dalvikvm, 2026-12-17), past Feed's old 32-byte check, so every frame refreshed aaSeenAt.
  private static void emit(String json) throws Exception {
    byte[] b = json.getBytes("UTF-8");
    VendorTunnel.forwardToMeter(b, 0, b.length);
  }

  private AaNav() {}
}
