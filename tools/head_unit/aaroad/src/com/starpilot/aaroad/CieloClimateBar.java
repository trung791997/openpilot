package com.starpilot.aaroad;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

// Authentic Android Auto "Cielo" (18.x Material 3 Expressive) Climate Pill Bar for MY16ADA (800x480).
// Matches real Cielo design principles:
//   - Borderless frosted translucent floating capsule (no hard strokes/outlines)
//   - Warm/cool monet pastel active pills with dark ink on light fills
//   - Continuous rounded pill fan slider (replaces boxy segments)
//   - Smooth 260ms ease-out Dark <-> Light crossfade
//   - Collapsible into a minimal floating pill to reclaim 100% of Android Auto
final class CieloClimateBar extends View {

  interface ThemeListener {
    void onThemeChanged(boolean lightMode);
  }

  interface CollapseListener {
    void onCollapseChanged(boolean collapsed);
  }

  static final class State {
    boolean connected;
    boolean powerOn = true;
    boolean celsius = false;
    int tempF = 71;
    int tempHalfC = 43;
    int passTempF = 0;
    int passTempHalfC = 0;
    int fan = 4;          // 0..7
    boolean ac = true;
    boolean auto = true;
    boolean defrost = false;
    int mode = 5;
  }

  enum Key {
    TEMP_DOWN, TEMP_UP, FAN_DOWN, FAN_UP, AC, AUTO, DEFROST, POWER, THEME, COLLAPSE
  }

  private static final class HitZone {
    final RectF rect;
    final Key key;
    HitZone(RectF r, Key k) { rect = r; key = k; }
  }

  private static final int CMD_AUTO = 1;
  private static final int CMD_POWER_TOGGLE = 2;
  private static final int CMD_FAN_1 = 15;
  private static final int CMD_CELSIUS_15 = 24;
  private static final int CMD_FAHRENHEIT_57 = 59;
  private static final int CMD_DEFROST_TOGGLE = 92;
  private static final int INPUT_AC_ON = 1;
  private static final int INPUT_AC_OFF = 2;

  private static final long POLL_MS = 850L;
  private static final long PENDING_HOLD_MS = 3500L;
  private static final long THEME_ANIM_MS = 260L;

  private final Handler ui = new Handler(Looper.getMainLooper());
  private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Typeface tfBold = Typeface.create("sans-serif", Typeface.BOLD);
  private final Typeface tfMed = Typeface.create("sans-serif-medium", Typeface.NORMAL);
  private final RectF tmpRect = new RectF();
  private final Path tmpPath = new Path();
  private final List<HitZone> zones = new ArrayList<HitZone>();

  private final State state = new State();
  private volatile boolean lightMode = false;
  private float themeBlend = 0f;
  private float themeStart = 0f;
  private long themeAnimStartMs = 0L;
  private int accentRgb = 0xFFFFD8B5; // warm Cielo peach default (overrides via album art)
  private volatile boolean collapsed = false;
  private volatile boolean bubbleMode = false;
  private volatile long bubbleUntilMs = 0L;
  private volatile String bubbleCenterText = null;
  private volatile boolean bubbleShowTemps = true;
  private volatile String headerDriverTemp = null;
  private volatile String headerPassengerTemp = null;
  private volatile boolean seenHeaderVol = false;
  private final HeaderListener headerListener;
  private int lastTempF = -1;
  private int lastFan = -1;
  private boolean lastAc = false;
  private boolean lastPower = true;
  private int lastVol = -1;
  private android.media.AudioManager audioMgr;
  private static final long BUBBLE_HOLD_MS = 3200L;
  private volatile boolean demoMode = false;
  private volatile boolean running = false;
  private long pendingUntilMs = 0L;
  private Key pressedKey = null;
  private ThemeListener themeListener;
  private CollapseListener collapseListener;
  private Thread poller;

  private final Runnable themeTick = new Runnable() {
    @Override
    public void run() {
      float target = lightMode ? 1f : 0f;
      long elapsed = System.currentTimeMillis() - themeAnimStartMs;
      float t = Math.min(1f, Math.max(0f, elapsed / (float) THEME_ANIM_MS));
      float e = 1f - (1f - t) * (1f - t) * (1f - t);
      themeBlend = themeStart + (target - themeStart) * e;
      invalidate();
      if (t < 1f) ui.postDelayed(this, 16L);
    }
  };

  CieloClimateBar(Context ctx) {
    super(ctx);
    strokePaint.setStyle(Paint.Style.STROKE);
    setClickable(true);
    try { audioMgr = (android.media.AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE); }
    catch (Throwable ignored) {}
    headerListener = new HeaderListener(ctx, new HeaderListener.Listener() {
      @Override
      public void onTemps(String passenger, String driver, boolean passengerChanged, boolean driverChanged) {
        headerPassengerTemp = passenger;
        headerDriverTemp = driver;
        synchronized (state) {
          state.connected = true;
          state.powerOn = true;
          float df = HeaderEvent.degrees(driver);
          if (!Float.isNaN(df)) {
            if (df <= 40f) { state.celsius = true; state.tempHalfC = Math.round(df * 2f); }
            else { state.celsius = false; state.tempF = Math.round(df); }
          }
          float pf = HeaderEvent.degrees(passenger);
          if (!Float.isNaN(pf)) {
            if (pf <= 40f) state.passTempHalfC = Math.round(pf * 2f);
            else state.passTempF = Math.round(pf);
          }
        }
        triggerBubble(null, true);
      }

      @Override
      public void onFan(int level) {
        synchronized (state) {
          state.connected = true;
          state.fan = Math.max(0, Math.min(7, level));
          state.powerOn = (state.fan > 0 || state.ac || state.auto);
        }
        triggerBubble("Fan " + level, false);
      }

      @Override
      public void onVolume(int level) {
        seenHeaderVol = true;
        triggerBubble("Vol " + level + " / " + HeaderEvent.VOLUME_MAX, false);
      }
    });
  }

  void setBubbleMode(boolean enabled) {
    if (this.bubbleMode != enabled) {
      this.bubbleMode = enabled;
      if (enabled) {
        bubbleUntilMs = 0L;
        lastVol = -1;
      }
      postInvalidate();
    }
  }

  private final Runnable bubbleHideTick = new Runnable() {
    @Override public void run() { invalidate(); }
  };

  private void triggerBubble(String centerText, boolean includeTemps) {
    if (!bubbleMode) return;
    bubbleCenterText = centerText;
    bubbleShowTemps = includeTemps;
    bubbleUntilMs = System.currentTimeMillis() + BUBBLE_HOLD_MS;
    ui.removeCallbacks(bubbleHideTick);
    ui.postDelayed(bubbleHideTick, BUBBLE_HOLD_MS + 40L);
    postInvalidate();
  }

  void setDemoMode(boolean demo) {
    this.demoMode = demo;
    if (demo) {
      synchronized (state) {
        state.connected = true;
        state.powerOn = true;
        state.tempF = 71;
        state.fan = 4;
        state.ac = true;
        state.auto = true;
        state.defrost = false;
      }
      postInvalidate();
    }
  }

  void setLightMode(boolean light) { setLightMode(light, true); }

  void setLightMode(boolean light, boolean animate) {
    if (this.lightMode != light) {
      this.lightMode = light;
      if (animate) {
        themeStart = themeBlend;
        themeAnimStartMs = System.currentTimeMillis();
        ui.removeCallbacks(themeTick);
        ui.post(themeTick);
      } else {
        themeBlend = light ? 1f : 0f;
        postInvalidate();
      }
      if (themeListener != null) themeListener.onThemeChanged(light);
    }
  }

  void setAccentColor(int argb) {
    this.accentRgb = argb | 0xFF000000;
    postInvalidate();
  }

  boolean isLightMode() { return lightMode; }
  boolean isCollapsed() { return collapsed; }
  void setThemeListener(ThemeListener l) { this.themeListener = l; }
  void setCollapseListener(CollapseListener l) { this.collapseListener = l; }

  static int blendColor(int a, int b, float t) {
    if (t <= 0f) return a;
    if (t >= 1f) return b;
    int aa = (a >>> 24) & 0xFF, ar = (a >>> 16) & 0xFF, ag = (a >>> 8) & 0xFF, ab = a & 0xFF;
    int ba = (b >>> 24) & 0xFF, br = (b >>> 16) & 0xFF, bg = (b >>> 8) & 0xFF, bb = b & 0xFF;
    return ((aa + Math.round((ba - aa) * t)) << 24)
        | ((ar + Math.round((br - ar) * t)) << 16)
        | ((ag + Math.round((bg - ag) * t)) << 8)
        | (ab + Math.round((bb - ab) * t));
  }

  State snapshotState() {
    State s = new State();
    synchronized (state) {
      s.connected = state.connected;
      s.powerOn = state.powerOn;
      s.celsius = state.celsius;
      s.tempF = state.tempF;
      s.tempHalfC = state.tempHalfC;
      s.passTempF = state.passTempF;
      s.passTempHalfC = state.passTempHalfC;
      s.fan = state.fan;
      s.ac = state.ac;
      s.auto = state.auto;
      s.defrost = state.defrost;
      s.mode = state.mode;
    }
    return s;
  }

  void startPolling() {
    if (running || demoMode) return;
    running = true;
    poller = new Thread(new Runnable() {
      @Override
      public void run() {
        while (running) {
          pollOnce();
          try { Thread.sleep(POLL_MS); } catch (InterruptedException e) { break; }
        }
      }
    }, "cielo-climate-poll");
    poller.setDaemon(true);
    poller.start();
  }

  void stopPolling() {
    running = false;
    if (poller != null) poller.interrupt();
  }

  @Override
  protected void onAttachedToWindow() {
    super.onAttachedToWindow();
    headerListener.start();
    if (!demoMode) startPolling();
  }

  @Override
  protected void onDetachedFromWindow() {
    headerListener.stop();
    stopPolling();
    ui.removeCallbacks(themeTick);
    ui.removeCallbacks(bubbleHideTick);
    super.onDetachedFromWindow();
  }

  private void pollOnce() {
    if (bubbleMode && !seenHeaderVol && audioMgr != null) {
      try {
        int vol = audioMgr.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
        int max = Math.max(1, audioMgr.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC));
        if (lastVol >= 0 && vol != lastVol) {
          triggerBubble("Vol " + vol + " / " + max, false);
        }
        lastVol = vol;
      } catch (Throwable ignored) {}
    }
    String resp = rpc("state");
    if (resp == null || !resp.startsWith("ok ")) {
      synchronized (state) { state.connected = false; }
      postInvalidate();
      return;
    }
    boolean hold = System.currentTimeMillis() < pendingUntilMs;
    int conn = parseInt(resp, "conn", 0);
    int fan = parseInt(resp, "fan", 0);
    int temp = parseInt(resp, "temp", 0);
    int pass = parseInt(resp, "pass", 0);
    int ac = parseInt(resp, "ac", 0);
    int defrost = parseInt(resp, "defrost", 0);
    int auto = parseInt(resp, "auto", 0);
    int step = parseInt(resp, "step", 0);
    boolean climateChanged = false;
    synchronized (state) {
      state.connected = (conn != 0);
      if (!hold && state.connected) {
        state.powerOn = (fan > 0 || temp > 0 || ac > 0 || auto > 0);
        state.celsius = (step == 1);
        if (state.celsius) {
          if (temp >= 30 && temp <= 64) state.tempHalfC = temp;
          if (pass >= 30 && pass <= 64) state.passTempHalfC = pass;
        } else {
          if (temp > 2) state.tempF = temp + 26;
          if (pass > 2) state.passTempF = pass + 26;
        }
        state.fan = Math.max(0, Math.min(7, fan));
        state.ac = (ac == 2);
        state.auto = (auto == 1);
        state.defrost = (defrost == 1);
        int curTemp = state.celsius ? state.tempHalfC : state.tempF;
        if (lastTempF >= 0 && (curTemp != lastTempF || state.fan != lastFan
            || state.ac != lastAc || state.powerOn != lastPower)) {
          climateChanged = true;
        }
        lastTempF = curTemp;
        lastFan = state.fan;
        lastAc = state.ac;
        lastPower = state.powerOn;
      }
    }
    if (climateChanged) triggerBubble(null, true);
    postInvalidate();
  }

  private static int parseInt(String s, String key, int def) {
    String tok = key + "=";
    int i = s.indexOf(tok);
    if (i < 0) return def;
    int start = i + tok.length();
    int end = s.indexOf(' ', start);
    if (end < 0) end = s.length();
    try { return Integer.parseInt(s.substring(start, end)); } catch (Throwable t) { return def; }
  }

  private String rpc(String cmd) {
    String r = rpcSocket(ClimateBridge.SOCKET, cmd);
    if (r != null) return r;
    return rpcSocket("rg_climate", cmd);
  }

  private static String rpcSocket(String name, String cmd) {
    LocalSocket s = null;
    try {
      s = new LocalSocket();
      s.connect(new LocalSocketAddress(name, LocalSocketAddress.Namespace.ABSTRACT));
      s.setSoTimeout(1200);
      OutputStream out = s.getOutputStream();
      out.write((cmd + "\n").getBytes("UTF-8"));
      out.flush();
      BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8"));
      return in.readLine();
    } catch (Throwable ignored) {
      return null;
    } finally {
      if (s != null) try { s.close(); } catch (Throwable ignored) {}
    }
  }

  void handleKey(Key k) {
    if (k == Key.THEME) {
      setLightMode(!lightMode, true);
      return;
    }
    if (k == Key.COLLAPSE) {
      collapsed = !collapsed;
      invalidate();
      if (collapseListener != null) collapseListener.onCollapseChanged(collapsed);
      return;
    }
    String wireCmd = null;
    synchronized (state) {
      if (!state.connected && !demoMode) return;
      pendingUntilMs = System.currentTimeMillis() + PENDING_HOLD_MS;
      switch (k) {
        case TEMP_DOWN:
          state.powerOn = true;
          if (state.celsius) { state.tempHalfC = Math.max(30, state.tempHalfC - 1); wireCmd = "cmd " + (CMD_CELSIUS_15 + state.tempHalfC - 30); }
          else { state.tempF = Math.max(57, state.tempF - 1); wireCmd = "cmd " + (CMD_FAHRENHEIT_57 + state.tempF - 57); }
          break;
        case TEMP_UP:
          state.powerOn = true;
          if (state.celsius) { state.tempHalfC = Math.min(64, state.tempHalfC + 1); wireCmd = "cmd " + (CMD_CELSIUS_15 + state.tempHalfC - 30); }
          else { state.tempF = Math.min(87, state.tempF + 1); wireCmd = "cmd " + (CMD_FAHRENHEIT_57 + state.tempF - 57); }
          break;
        case FAN_DOWN:
          state.powerOn = true; state.auto = false; state.fan = Math.max(1, state.fan - 1);
          wireCmd = "cmd " + (CMD_FAN_1 + state.fan - 1);
          break;
        case FAN_UP:
          state.powerOn = true; state.auto = false; state.fan = Math.min(7, state.fan + 1);
          wireCmd = "cmd " + (CMD_FAN_1 + state.fan - 1);
          break;
        case AC:
          state.powerOn = true; state.ac = !state.ac;
          wireCmd = "input " + (state.ac ? INPUT_AC_ON : INPUT_AC_OFF);
          break;
        case AUTO:
          state.powerOn = true; state.auto = !state.auto;
          if (state.auto && state.fan == 0) state.fan = 4;
          wireCmd = "cmd " + CMD_AUTO;
          break;
        case DEFROST:
          state.powerOn = true; state.defrost = !state.defrost;
          wireCmd = "cmd " + CMD_DEFROST_TOGGLE;
          break;
        case POWER:
          state.powerOn = !state.powerOn;
          if (!state.powerOn) { state.fan = 0; state.ac = false; state.auto = false; state.defrost = false; }
          else if (state.fan == 0) state.fan = 4;
          wireCmd = "cmd " + CMD_POWER_TOGGLE;
          break;
        default: break;
      }
    }
    invalidate();
    if (!demoMode && wireCmd != null) {
      final String sendStr = wireCmd;
      Thread t = new Thread(new Runnable() {
        @Override public void run() { rpc(sendStr); }
      }, "cielo-climate-cmd");
      t.setDaemon(true);
      t.start();
    }
  }

  @Override
  public boolean onTouchEvent(MotionEvent e) {
    if (bubbleMode) return false;
    Key hit = null;
    for (int i = 0; i < zones.size(); i++) {
      HitZone z = zones.get(i);
      if (z.rect.contains(e.getX(), e.getY())) { hit = z.key; break; }
    }
    if (collapsed && hit == null) return false;
    switch (e.getActionMasked()) {
      case MotionEvent.ACTION_DOWN:
        pressedKey = hit;
        invalidate();
        return hit != null || !collapsed;
      case MotionEvent.ACTION_UP:
        Key prev = pressedKey;
        pressedKey = null;
        invalidate();
        if (prev != null && prev == hit) handleKey(prev);
        return true;
      case MotionEvent.ACTION_CANCEL:
        pressedKey = null;
        invalidate();
        return true;
      default:
        return !collapsed;
    }
  }

  @Override
  protected void onDraw(Canvas c) {
    zones.clear();
    int w = getWidth();
    int h = getHeight();
    if (w <= 0 || h <= 0) return;

    State s = snapshotState();
    float tb = themeBlend;
    boolean light = (tb >= 0.5f);

    // Android Auto Cielo (18.3.665024-release) Material 3 Expressive tonal palette
    // Soft neutral surfaces matching the Cielo left rail & ETA card (no harsh saturated blocks)
    int frostedBg = blendColor(0xFF1B1C1E, 0xFFECEAE4, tb);   // warm stone light / boardwalk dark
    int softSurface = blendColor(0xFF282A2D, 0xFFE0DDD5, tb); // boardwalk_gray_868 / warm alabaster
    int softPressed = blendColor(0x3DFFFFFF, 0x1F202124, tb); // boardwalk_gradient_white_24
    int fgPrimary = blendColor(0xFFFAFAFA, 0xFF1F1F1F, tb);   // gearhead_sdk_tint_light / M3 on-surface
    int fgMuted = blendColor(0xFFBDC1C6, 0xFF5C5B57, tb);     // boardwalk_gray_400 / warm muted ink

    // Cielo tonal active pills (no stark neon blue):
    //   - Neutral/Auto: warm stone tonal container matching Cielo's media card
    //   - A/C / Cool:   soft M3 cyan-teal tonal container echoing Cielo's turn banner (#00695C)
    //   - Defrost/Warm: soft M3 coral/terracotta tonal container
    int activePeachBg = blendColor(0xFF3E3B34, 0xFFD6D0C4, tb);
    int activePeachFg = blendColor(0xFFF5EFE6, 0xFF1F1F1F, tb);
    int activeCoolBg = blendColor(0xFF1E3A37, 0xFFC5E5DE, tb);
    int activeCoolFg = blendColor(0xFF8CE0D0, 0xFF004D43, tb);
    int activeWarmBg = blendColor(0xFF472A27, 0xFFFADAD5, tb);
    int activeWarmFg = blendColor(0xFFFFB4AB, 0xFF8C1D18, tb);
    int sliderTrack = blendColor(0x27F0F1F4, 0x1F1F1F1F, tb);   // dashboard_coolwalk_legacy_progress_surface
    int sliderFill = blendColor(0xFF8CE0D0, 0xFF00695C, tb);    // Cielo teal progress accent
    int hairline = blendColor(0x14FFFFFF, 0x12000000, tb);

    float padX = Math.max(10f, h * 0.18f);
    float padY = Math.max(6f, h * 0.12f);
    float innerH = h - padY * 2f;
    float pillR = innerH * 0.5f;

    if (bubbleMode) {
      if (System.currentTimeMillis() > bubbleUntilMs) return;
      // Compact auto-fading dual-zone Cielo bubbles over Android Auto (no full-width bar)
      float bPadY = Math.max(4f, h * 0.10f);
      float bH = h - bPadY * 2f;
      float bR = bH * 0.5f;
      String drvLabel = headerDriverTemp != null ? formatHeaderTemp(headerDriverTemp) : formatTemp(s);
      String passLabel = headerPassengerTemp != null ? formatHeaderTemp(headerPassengerTemp) : formatPassTemp(s);

      if (bubbleShowTemps) {
        int drvBg = tempPillBg(s, s.celsius ? s.tempHalfC : s.tempF, headerDriverTemp,
            activePeachBg, activeCoolBg, activeWarmBg, softSurface);
        int drvFg = tempPillFg(s, s.celsius ? s.tempHalfC : s.tempF, headerDriverTemp,
            activePeachFg, activeCoolFg, activeWarmFg, fgMuted);
        RectF leftBub = new RectF(padX, bPadY, padX + 98f, h - bPadY);
        fillPill(c, leftBub, bR, drvBg);
        drawCenteredText(c, drvLabel, leftBub.centerX(), leftBub.centerY(), bH * 0.44f, drvFg, tfBold);

        if (passLabel != null) {
          int pBg = tempPillBg(s, s.celsius ? s.passTempHalfC : s.passTempF, headerPassengerTemp,
              activePeachBg, activeCoolBg, activeWarmBg, softSurface);
          int pFg = tempPillFg(s, s.celsius ? s.passTempHalfC : s.passTempF, headerPassengerTemp,
              activePeachFg, activeCoolFg, activeWarmFg, fgMuted);
          RectF rightBub = new RectF(w - padX - 98f, bPadY, w - padX, h - bPadY);
          fillPill(c, rightBub, bR, pBg);
          drawCenteredText(c, passLabel, rightBub.centerX(), rightBub.centerY(), bH * 0.44f, pFg, tfBold);
        }
      }

      String centerLbl = bubbleCenterText;
      boolean isVol = (centerLbl != null && centerLbl.startsWith("Vol "));
      if (centerLbl == null) {
        if (!s.powerOn) centerLbl = "Climate Off";
        else {
          StringBuilder sb = new StringBuilder();
          sb.append(s.auto ? "Auto" : ("Fan " + s.fan));
          if (s.ac) sb.append(" · A/C");
          if (s.defrost) sb.append(" · Defrost");
          centerLbl = sb.toString();
        }
      }
      float cW = Math.min(w * 0.42f, Math.max(150f, centerLbl.length() * 11.5f + 36f));
      RectF midBub = new RectF((w - cW) * 0.5f, bPadY, (w + cW) * 0.5f, h - bPadY);
      fillPill(c, midBub, bR, isVol ? activeCoolBg : frostedBg);
      drawCenteredText(c, centerLbl, midBub.centerX(), midBub.centerY(), bH * 0.42f, isVol ? activeCoolFg : fgPrimary, tfMed);
      return;
    }

    if (collapsed) {
      // Minimal borderless floating pill
      float pillW = Math.min(w * 0.22f, 164f);
      RectF pr = new RectF(w - pillW - padX, padY, w - padX, h - padY);
      fillPill(c, pr, pillR, softSurface);
      zones.add(new HitZone(new RectF(pr), Key.COLLAPSE));
      String label = s.powerOn ? (formatTemp(s) + (s.ac ? "  ·  A/C" : "")) : "Climate off";
      drawCenteredText(c, label, pr.centerX(), pr.centerY(), Math.min(17f, innerH * 0.36f), fgPrimary, tfMed);
      return;
    }

    // Flat matte edge-to-edge OEM bar with whisper-thin top hairline (zero floating overlap clutter)
    paint.setStyle(Paint.Style.FILL);
    paint.setColor(frostedBg);
    c.drawRect(0f, 0f, w, h, paint);
    paint.setColor(hairline);
    c.drawRect(0f, 0f, w, 1f, paint);

    RectF tray = new RectF(padX, padY, w - padX, h - padY);

    float x = tray.left + 2f;
    float rightEdge = tray.right - 2f;
    float availW = rightEdge - x;
    float gap = Math.max(8f, availW * 0.011f);
    float chipTop = tray.top + 2f;
    float chipBot = tray.bottom - 2f;
    float chipH = chipBot - chipTop;
    float chipR = chipH * 0.5f;

    // 1. Expressive Temp Control Pill (22%): [-] 71° [+] (monet peach/cool/warm fill)
    float tempW = availW * 0.22f;
    RectF tempPill = new RectF(x, chipTop, x + tempW, chipBot);
    int tempBg = activePeachBg;
    int tempFg = activePeachFg;
    if (!s.powerOn) { tempBg = softSurface; tempFg = fgMuted; }
    else if (s.connected) {
      int eqF = s.celsius ? Math.round(s.tempHalfC * 0.9f + 32f) : s.tempF;
      if (eqF <= 68) { tempBg = activeCoolBg; tempFg = activeCoolFg; }
      else if (eqF >= 75) { tempBg = activeWarmBg; tempFg = activeWarmFg; }
    }
    fillPill(c, tempPill, chipR, tempBg);
    float btnW = tempW * 0.30f;
    RectF tMinus = new RectF(tempPill.left, chipTop, tempPill.left + btnW, chipBot);
    RectF tPlus = new RectF(tempPill.right - btnW, chipTop, tempPill.right, chipBot);
    zones.add(new HitZone(tMinus, Key.TEMP_DOWN));
    zones.add(new HitZone(tPlus, Key.TEMP_UP));
    if (pressedKey == Key.TEMP_DOWN) fillPill(c, tMinus, chipR, softPressed);
    if (pressedKey == Key.TEMP_UP) fillPill(c, tPlus, chipR, softPressed);
    drawCenteredText(c, "−", tMinus.centerX(), tMinus.centerY(), chipH * 0.50f, tempFg, tfMed);
    drawCenteredText(c, formatTemp(s), tempPill.centerX(), tempPill.centerY(), chipH * 0.44f, tempFg, tfBold);
    drawCenteredText(c, "+", tPlus.centerX(), tPlus.centerY(), chipH * 0.46f, tempFg, tfMed);
    x += tempW + gap;

    // 2. Smooth Continuous Fan Pill Slider (26%): [-] (====------) [+]
    float fanW = availW * 0.26f;
    RectF fanPill = new RectF(x, chipTop, x + fanW, chipBot);
    fillPill(c, fanPill, chipR, softSurface);
    float fBtnW = fanW * 0.22f;
    RectF fMinus = new RectF(fanPill.left, chipTop, fanPill.left + fBtnW, chipBot);
    RectF fPlus = new RectF(fanPill.right - fBtnW, chipTop, fanPill.right, chipBot);
    zones.add(new HitZone(fMinus, Key.FAN_DOWN));
    zones.add(new HitZone(fPlus, Key.FAN_UP));
    if (pressedKey == Key.FAN_DOWN) fillPill(c, fMinus, chipR, softPressed);
    if (pressedKey == Key.FAN_UP) fillPill(c, fPlus, chipR, softPressed);
    drawFanIcon(c, fMinus.centerX(), fMinus.centerY(), chipH * 0.20f, fgMuted);
    drawFanIcon(c, fPlus.centerX(), fPlus.centerY(), chipH * 0.26f, fgPrimary);

    // Smooth capsule track + tonal Cielo teal fill + circular M3 thumb
    float trL = fMinus.right + 4f;
    float trR = fPlus.left - 4f;
    float trH = Math.max(7f, chipH * 0.20f);
    float cy = fanPill.centerY();
    tmpRect.set(trL, cy - trH * 0.5f, trR, cy + trH * 0.5f);
    fillPill(c, tmpRect, trH * 0.5f, sliderTrack);
    if (s.powerOn && s.fan > 0) {
      float frac = Math.max(0.14f, Math.min(1f, s.fan / 7f));
      float endX = trL + (trR - trL) * frac;
      tmpRect.right = endX;
      fillPill(c, tmpRect, trH * 0.5f, sliderFill);
      paint.setStyle(Paint.Style.FILL);
      paint.setColor(sliderFill);
      c.drawCircle(endX, cy, Math.max(5.5f, chipH * 0.16f), paint);
    }
    x += fanW + gap;

    // 3. Minimal borderless Cielo chips: A/C, Auto, Defrost, Power, Theme, Collapse
    float remW = rightEdge - x;
    float wAc = remW * 0.175f;
    float wAuto = remW * 0.205f;
    float wDef = remW * 0.165f;
    float wPwr = remW * 0.14f;
    float wTheme = remW * 0.14f;
    float wCol = remW - (wAc + wAuto + wDef + wPwr + wTheme + gap * 5f);

    RectF rAc = new RectF(x, chipTop, x + wAc, chipBot);
    zones.add(new HitZone(rAc, Key.AC));
    boolean acOn = s.powerOn && s.ac;
    fillPill(c, rAc, chipR, pressedKey == Key.AC ? softPressed : (acOn ? activeCoolBg : softSurface));
    drawCenteredText(c, "A/C", rAc.centerX(), rAc.centerY(), chipH * 0.36f, acOn ? activeCoolFg : fgMuted, tfMed);
    x += wAc + gap;

    RectF rAuto = new RectF(x, chipTop, x + wAuto, chipBot);
    zones.add(new HitZone(rAuto, Key.AUTO));
    boolean autoOn = s.powerOn && s.auto;
    fillPill(c, rAuto, chipR, pressedKey == Key.AUTO ? softPressed : (autoOn ? activePeachBg : softSurface));
    drawCenteredText(c, "Auto", rAuto.centerX(), rAuto.centerY(), chipH * 0.36f, autoOn ? activePeachFg : fgMuted, tfMed);
    x += wAuto + gap;

    RectF rDef = new RectF(x, chipTop, x + wDef, chipBot);
    zones.add(new HitZone(rDef, Key.DEFROST));
    boolean defOn = s.powerOn && s.defrost;
    fillPill(c, rDef, chipR, pressedKey == Key.DEFROST ? softPressed : (defOn ? activeWarmBg : softSurface));
    drawDefrostIcon(c, rDef.centerX(), rDef.centerY(), chipH * 0.28f, defOn ? activeWarmFg : fgMuted);
    x += wDef + gap;

    RectF rPwr = new RectF(x, chipTop, x + wPwr, chipBot);
    zones.add(new HitZone(rPwr, Key.POWER));
    fillPill(c, rPwr, chipR, pressedKey == Key.POWER ? softPressed : softSurface);
    drawPowerIcon(c, rPwr.centerX(), rPwr.centerY(), chipH * 0.22f, s.powerOn ? fgPrimary : fgMuted);
    x += wPwr + gap;

    RectF rTheme = new RectF(x, chipTop, x + wTheme, chipBot);
    zones.add(new HitZone(rTheme, Key.THEME));
    fillPill(c, rTheme, chipR, pressedKey == Key.THEME ? softPressed : softSurface);
    drawThemeIcon(c, rTheme.centerX(), rTheme.centerY(), chipH * 0.22f, light, fgPrimary, blendColor(0xFF282C33, 0xFFD9DCE2, tb));
    x += wTheme + gap;

    RectF rCol = new RectF(x, chipTop, x + Math.max(24f, wCol), chipBot);
    zones.add(new HitZone(rCol, Key.COLLAPSE));
    fillPill(c, rCol, chipR, pressedKey == Key.COLLAPSE ? softPressed : softSurface);
    drawChevronDown(c, rCol.centerX(), rCol.centerY(), chipH * 0.16f, fgMuted);
  }

  private String formatTemp(State s) {
    if (!s.connected && !demoMode) return "--";
    if (!s.powerOn) return "Off";
    if (s.celsius) {
      int whole = s.tempHalfC / 2;
      return (s.tempHalfC % 2 == 0) ? (whole + "°") : (whole + ".5°");
    }
    if (s.tempF <= 57) return "LO";
    if (s.tempF >= 87) return "HI";
    return s.tempF + "°";
  }

  private String formatPassTemp(State s) {
    if (!s.connected || !s.powerOn) return null;
    if (s.celsius) {
      if (s.passTempHalfC < 30 || s.passTempHalfC > 64) return null;
      int whole = s.passTempHalfC / 2;
      return (s.passTempHalfC % 2 == 0) ? (whole + "°") : (whole + ".5°");
    }
    if (s.passTempF < 57 || s.passTempF > 87) return null;
    if (s.passTempF <= 57) return "LO";
    if (s.passTempF >= 87) return "HI";
    return s.passTempF + "°";
  }

  private static String formatHeaderTemp(String t) {
    if (t == null) return "--";
    String s = t.trim();
    if ("LO".equalsIgnoreCase(s) || "HI".equalsIgnoreCase(s)) return s.toUpperCase();
    return s.endsWith("°") ? s : (s + "°");
  }

  private static int tempEqF(State s, int rawVal, String headerText) {
    if (headerText != null) {
      if ("LO".equalsIgnoreCase(headerText)) return 57;
      if ("HI".equalsIgnoreCase(headerText)) return 87;
      float f = HeaderEvent.degrees(headerText);
      if (!Float.isNaN(f)) return f <= 40f ? Math.round(f * 1.8f + 32f) : Math.round(f);
    }
    return s.celsius ? Math.round(rawVal * 0.9f + 32f) : rawVal;
  }

  private static int tempPillBg(State s, int rawVal, String headerText,
      int peach, int cool, int warm, int off) {
    if (!s.powerOn) return off;
    int eqF = tempEqF(s, rawVal, headerText);
    if (eqF <= 68) return cool;
    if (eqF >= 75) return warm;
    return peach;
  }

  private static int tempPillFg(State s, int rawVal, String headerText,
      int peach, int cool, int warm, int off) {
    if (!s.powerOn) return off;
    int eqF = tempEqF(s, rawVal, headerText);
    if (eqF <= 68) return cool;
    if (eqF >= 75) return warm;
    return peach;
  }

  private void fillPill(Canvas c, RectF r, float radius, int fillColor) {
    paint.setStyle(Paint.Style.FILL);
    paint.setColor(fillColor);
    c.drawRoundRect(r, radius, radius, paint);
  }

  private void drawCenteredText(Canvas c, String text, float cx, float cy, float sizePx, int color, Typeface tf) {
    paint.setStyle(Paint.Style.FILL);
    paint.setTypeface(tf);
    paint.setTextSize(sizePx);
    paint.setTextAlign(Paint.Align.CENTER);
    paint.setColor(color);
    Paint.FontMetrics fm = paint.getFontMetrics();
    c.drawText(text, cx, cy - (fm.ascent + fm.descent) * 0.5f, paint);
  }

  private void drawFanIcon(Canvas c, float cx, float cy, float r, int color) {
    paint.setStyle(Paint.Style.FILL);
    paint.setColor(color);
    for (int i = 0; i < 4; i++) {
      c.save();
      c.rotate(i * 90f + 22f, cx, cy);
      tmpRect.set(cx - r * 0.28f, cy - r, cx + r * 0.28f, cy - r * 0.12f);
      c.drawRoundRect(tmpRect, r * 0.28f, r * 0.28f, paint);
      c.restore();
    }
    c.drawCircle(cx, cy, r * 0.22f, paint);
  }

  private void drawPowerIcon(Canvas c, float cx, float cy, float r, int color) {
    strokePaint.setColor(color);
    strokePaint.setStrokeWidth(Math.max(2.2f, r * 0.22f));
    strokePaint.setStrokeCap(Paint.Cap.ROUND);
    tmpRect.set(cx - r, cy - r, cx + r, cy + r);
    c.drawArc(tmpRect, -55f, 290f, false, strokePaint);
    c.drawLine(cx, cy - r * 1.12f, cx, cy - r * 0.12f, strokePaint);
  }

  private void drawDefrostIcon(Canvas c, float cx, float cy, float r, int color) {
    strokePaint.setColor(color);
    strokePaint.setStrokeWidth(Math.max(2f, r * 0.15f));
    strokePaint.setStrokeCap(Paint.Cap.ROUND);
    strokePaint.setStrokeJoin(Paint.Join.ROUND);
    tmpPath.reset();
    tmpPath.moveTo(cx - r * 0.72f, cy + r * 0.42f);
    tmpPath.lineTo(cx - r * 1.00f, cy - r * 0.34f);
    tmpPath.quadTo(cx, cy - r * 0.62f, cx + r * 1.00f, cy - r * 0.34f);
    tmpPath.lineTo(cx + r * 0.72f, cy + r * 0.42f);
    tmpPath.quadTo(cx, cy + r * 0.20f, cx - r * 0.72f, cy + r * 0.42f);
    c.drawPath(tmpPath, strokePaint);
    for (int i = -1; i <= 1; i++) {
      float wx = cx + i * r * 0.40f;
      c.drawLine(wx, cy + r * 0.62f, wx + r * 0.08f, cy - r * 0.04f, strokePaint);
    }
  }

  private void drawThemeIcon(Canvas c, float cx, float cy, float r, boolean isLight, int color, int cutoutColor) {
    if (isLight) {
      paint.setStyle(Paint.Style.FILL);
      paint.setColor(color);
      c.drawCircle(cx, cy, r * 0.56f, paint);
      strokePaint.setColor(color);
      strokePaint.setStrokeWidth(Math.max(1.8f, r * 0.19f));
      strokePaint.setStrokeCap(Paint.Cap.ROUND);
      for (int i = 0; i < 8; i++) {
        double a = i * Math.PI / 4.0;
        c.drawLine(cx + (float) (Math.cos(a) * r * 0.84f), cy + (float) (Math.sin(a) * r * 0.84f),
                   cx + (float) (Math.cos(a) * r * 1.15f), cy + (float) (Math.sin(a) * r * 1.15f), strokePaint);
      }
    } else {
      paint.setStyle(Paint.Style.FILL);
      paint.setColor(color);
      c.drawCircle(cx, cy, r * 0.84f, paint);
      paint.setColor(cutoutColor);
      c.drawCircle(cx + r * 0.36f, cy - r * 0.22f, r * 0.70f, paint);
    }
  }

  private void drawChevronDown(Canvas c, float cx, float cy, float r, int color) {
    strokePaint.setColor(color);
    strokePaint.setStrokeWidth(Math.max(2.2f, r * 0.28f));
    strokePaint.setStrokeCap(Paint.Cap.ROUND);
    strokePaint.setStrokeJoin(Paint.Join.ROUND);
    tmpPath.reset();
    tmpPath.moveTo(cx - r, cy - r * 0.32f);
    tmpPath.lineTo(cx, cy + r * 0.42f);
    tmpPath.lineTo(cx + r, cy - r * 0.32f);
    c.drawPath(tmpPath, strokePaint);
  }
}
