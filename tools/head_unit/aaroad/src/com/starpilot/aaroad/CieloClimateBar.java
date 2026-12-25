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

  private static final long POLL_MS = 150L;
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
  private volatile boolean singleZone = true;
  private volatile long bubbleStartMs = 0L;
  private volatile long bubbleUntilMs = 0L;
  private volatile int bubbleKind = 0; // 0=none, 1=temp, 2=fan, 3=volume
  private volatile int bubbleLevel = 0;
  private volatile int bubbleMax = 40;
  private volatile String bubbleCenterText = null;
  private volatile boolean bubbleShowTemps = true;
  private final Path speakerPath = new Path();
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
    speakerPath.moveTo(-7f, -3.5f);
    speakerPath.lineTo(-3f, -3.5f);
    speakerPath.lineTo(2f, -8f);
    speakerPath.lineTo(2f, 8f);
    speakerPath.lineTo(-3f, 3.5f);
    speakerPath.lineTo(-7f, 3.5f);
    speakerPath.close();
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
          if ("LO".equalsIgnoreCase(driver)) {
            state.tempF = 57;
            state.tempHalfC = 30;
          } else if ("HI".equalsIgnoreCase(driver)) {
            state.tempF = 87;
            state.tempHalfC = 64;
          } else {
            float df = HeaderEvent.degrees(driver);
            if (!Float.isNaN(df)) {
              if (df <= 40f) { state.celsius = true; state.tempHalfC = Math.round(df * 2f); }
              else { state.celsius = false; state.tempF = Math.round(df); }
            }
          }
          if ("LO".equalsIgnoreCase(passenger)) {
            state.passTempF = 57;
            state.passTempHalfC = 30;
          } else if ("HI".equalsIgnoreCase(passenger)) {
            state.passTempF = 87;
            state.passTempHalfC = 64;
          } else {
            float pf = HeaderEvent.degrees(passenger);
            if (!Float.isNaN(pf)) {
              if (pf <= 40f) state.passTempHalfC = Math.round(pf * 2f);
              else state.passTempF = Math.round(pf);
            }
          }
          lastTempF = state.celsius ? state.tempHalfC : state.tempF;
        }
        triggerTempBubble();
      }

      @Override
      public void onFan(int level) {
        int lv = Math.max(0, Math.min(7, level));
        synchronized (state) {
          state.connected = true;
          state.fan = lv;
          state.powerOn = (state.fan > 0 || state.ac || state.auto);
          lastFan = lv;
        }
        triggerFanBubble(lv);
      }

      @Override
      public void onVolume(int level) {
        seenHeaderVol = true;
        triggerVolBubble(Math.max(0, Math.min(HeaderEvent.VOLUME_MAX, level)), HeaderEvent.VOLUME_MAX);
      }
    });
  }

  void setSingleZone(boolean single) {
    this.singleZone = single;
    postInvalidate();
  }

  void setBubbleMode(boolean enabled) {
    if (this.bubbleMode != enabled) {
      this.bubbleMode = enabled;
      if (enabled) {
        bubbleUntilMs = 0L;
        bubbleKind = 0;
        lastVol = -1;
      }
      postInvalidate();
    }
  }

  private final Runnable bubbleHideTick = new Runnable() {
    @Override public void run() { invalidate(); }
  };

  private void triggerTempBubble() {
    if (!bubbleMode) return;
    long now = System.currentTimeMillis();
    bubbleKind = 1;
    bubbleCenterText = null;
    bubbleShowTemps = true;
    if (now > bubbleUntilMs) bubbleStartMs = now;
    bubbleUntilMs = now + BUBBLE_HOLD_MS;
    ui.removeCallbacks(bubbleHideTick);
    ui.postDelayed(bubbleHideTick, BUBBLE_HOLD_MS + 40L);
    postInvalidate();
  }

  private void triggerFanBubble(int level) {
    if (!bubbleMode) return;
    long now = System.currentTimeMillis();
    bubbleKind = 2;
    bubbleLevel = Math.max(0, Math.min(7, level));
    bubbleMax = 7;
    bubbleCenterText = "Fan " + bubbleLevel;
    bubbleShowTemps = false;
    if (now > bubbleUntilMs) bubbleStartMs = now;
    bubbleUntilMs = now + BUBBLE_HOLD_MS;
    ui.removeCallbacks(bubbleHideTick);
    ui.postDelayed(bubbleHideTick, BUBBLE_HOLD_MS + 40L);
    postInvalidate();
  }

  private void triggerVolBubble(int level, int max) {
    if (!bubbleMode) return;
    long now = System.currentTimeMillis();
    bubbleKind = 3;
    bubbleLevel = Math.max(0, level);
    bubbleMax = Math.max(1, max);
    bubbleCenterText = "Vol " + bubbleLevel;
    bubbleShowTemps = false;
    if (now > bubbleUntilMs) bubbleStartMs = now;
    bubbleUntilMs = now + BUBBLE_HOLD_MS;
    ui.removeCallbacks(bubbleHideTick);
    ui.postDelayed(bubbleHideTick, BUBBLE_HOLD_MS + 40L);
    postInvalidate();
  }

  private void triggerBubble(String centerText, boolean includeTemps) {
    if (!bubbleMode) return;
    if (includeTemps) triggerTempBubble();
    else if (centerText != null && centerText.startsWith("Fan ")) {
      try { triggerFanBubble(Integer.parseInt(centerText.substring(4).trim())); }
      catch (Throwable ignored) {}
    } else if (centerText != null && centerText.startsWith("Vol ")) {
      try {
        String rest = centerText.substring(4).trim();
        int sp = rest.indexOf(' ');
        triggerVolBubble(Integer.parseInt(sp >= 0 ? rest.substring(0, sp) : rest), HeaderEvent.VOLUME_MAX);
      } catch (Throwable ignored) {}
    }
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
          triggerVolBubble(vol, max);
        }
        lastVol = vol;
      } catch (Throwable ignored) {}
    }
    String resp = rpc("state");
    if (resp == null || !resp.startsWith("ok ")) {
      boolean wasConnected;
      synchronized (state) {
        wasConnected = state.connected;
        state.connected = false;
      }
      if (wasConnected && (!bubbleMode || System.currentTimeMillis() < bubbleUntilMs)) {
        postInvalidate();
      }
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
    boolean tempChanged = false;
    boolean fanChanged = false;
    boolean otherChanged = false;
    boolean stateChanged = false;
    int newFan = 0;
    synchronized (state) {
      boolean newConn = (conn != 0);
      if (state.connected != newConn) stateChanged = true;
      state.connected = newConn;
      if (!hold && state.connected) {
        boolean newPower = (fan > 0 || temp > 0 || ac > 0 || auto > 0);
        boolean newCelsius = (step == 1);
        int oldTemp = state.celsius ? state.tempHalfC : state.tempF;
        int oldPass = state.celsius ? state.passTempHalfC : state.passTempF;
        int oldFan = state.fan;
        boolean oldAc = state.ac;
        boolean oldAuto = state.auto;
        boolean oldDefrost = state.defrost;
        boolean oldPower = state.powerOn;
        boolean oldCelsius = state.celsius;
        state.powerOn = newPower;
        state.celsius = newCelsius;
        if (state.celsius) {
          if (temp == 1) state.tempHalfC = 64;
          else if (temp == 2) state.tempHalfC = 30;
          else if (temp >= 30 && temp <= 64) state.tempHalfC = temp;
          if (pass == 1) state.passTempHalfC = 64;
          else if (pass == 2) state.passTempHalfC = 30;
          else if (pass >= 30 && pass <= 64) state.passTempHalfC = pass;
        } else {
          if (temp == 1) state.tempF = 87;
          else if (temp == 2) state.tempF = 57;
          else if (temp > 2) state.tempF = temp + 26;
          if (pass == 1) state.passTempF = 87;
          else if (pass == 2) state.passTempF = 57;
          else if (pass > 2) state.passTempF = pass + 26;
        }
        state.fan = Math.max(0, Math.min(7, fan));
        state.ac = (ac == 2);
        state.auto = (auto == 1);
        state.defrost = (defrost == 1);
        int curTemp = state.celsius ? state.tempHalfC : state.tempF;
        int curPass = state.celsius ? state.passTempHalfC : state.passTempF;
        tempChanged = (lastTempF >= 0 && curTemp != lastTempF);
        fanChanged = (lastFan >= 0 && state.fan != lastFan);
        otherChanged = (lastTempF >= 0 && (state.ac != lastAc || state.powerOn != lastPower));
        stateChanged |= (curTemp != oldTemp || curPass != oldPass || state.fan != oldFan
            || state.ac != oldAc || state.auto != oldAuto || state.defrost != oldDefrost
            || state.powerOn != oldPower || state.celsius != oldCelsius);
        newFan = state.fan;
        lastTempF = curTemp;
        lastFan = state.fan;
        lastAc = state.ac;
        lastPower = state.powerOn;
      }
    }
    if (tempChanged) {
      headerDriverTemp = null;
      headerPassengerTemp = null;
    }
    if (fanChanged && !tempChanged) triggerFanBubble(newFan);
    else if (tempChanged || otherChanged) triggerTempBubble();
    else if (stateChanged && (!bubbleMode || System.currentTimeMillis() < bubbleUntilMs)) {
      postInvalidate();
    }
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
      long nowMs = System.currentTimeMillis();
      if (nowMs > bubbleUntilMs) return;
      long age = Math.max(0L, nowMs - bubbleStartMs);
      long rem = Math.max(0L, bubbleUntilMs - nowMs);
      float enterT = age < 320L ? (age / 320f) : 1f;
      // Ease-out-back spring entrance
      float c1 = 1.70158f;
      float c3 = c1 + 1f;
      float em1 = enterT - 1f;
      float spring = enterT >= 1f ? 1f : (1f + c3 * em1 * em1 * em1 + c1 * em1 * em1);
      float exitT = rem < 220L ? (rem / 220f) : 1f;
      float alpha = Math.min(1f, Math.min(enterT * 1.4f, exitT));
      float shiftY = (1f - spring) * 18f + (1f - exitT) * 14f;
      boolean animating = (age < 320L || rem < 220L);

      float bH = Math.min(54f, Math.max(40f, h - 10f));
      float bR = bH * 0.5f;
      float bTop = (h - bH) * 0.5f + shiftY;
      float bBot = bTop + bH;
      int glassBg = applyAlpha(blendColor(0xEE181C24, 0xF5FFFFFF, tb), alpha);
      int glassEdge = applyAlpha(blendColor(0x28FFFFFF, 0x1A000000, tb), alpha);
      int textCol = applyAlpha(blendColor(0xFFF6F8FB, 0xFF1A1D24, tb), alpha);
      int mutedCol = applyAlpha(blendColor(0xFF9AA3B2, 0xFF5A6270, tb), alpha);
      int coolCol = applyAlpha(blendColor(0xFF9CE4F5, 0xFF007B9E, tb), alpha);
      int peachCol = applyAlpha(blendColor(0xFFFFD8B5, 0xFFC26A1B, tb), alpha);
      int warmCol = applyAlpha(blendColor(0xFFFFB478, 0xFFC94B1A, tb), alpha);
      int trackCol = applyAlpha(blendColor(0x33FFFFFF, 0x22000000, tb), alpha);

      String drvLabel = headerDriverTemp != null ? formatHeaderTemp(headerDriverTemp) : formatTemp(s);
      String passLabel = headerPassengerTemp != null ? formatHeaderTemp(headerPassengerTemp) : formatPassTemp(s);

      if (bubbleKind == 2) {
        // Cielo Fan capsule: rotating 4-blade fan icon + "Fan N" + 7-step pill bar
        float cw = Math.min(w * 0.56f, 252f);
        RectF pill = new RectF((w - cw) * 0.5f, bTop, (w + cw) * 0.5f, bBot);
        fillPill(c, pill, bR, glassBg);
        strokePill(c, pill, bR, 1f, glassEdge);
        float icX = pill.left + bH * 0.52f;
        float icY = pill.centerY();
        c.save();
        c.rotate(bubbleLevel * 45f + age * 0.12f, icX, icY);
        drawFanIcon(c, icX, icY, bH * 0.24f, bubbleLevel > 0 ? coolCol : mutedCol);
        c.restore();
        float trL = pill.left + bH * 0.96f;
        float trR = pill.right - 74f;
        float trH = 7f;
        tmpRect.set(trL, icY - trH * 0.5f, trR, icY + trH * 0.5f);
        fillPill(c, tmpRect, trH * 0.5f, trackCol);
        if (bubbleLevel > 0) {
          float frac = Math.max(0.14f, Math.min(1f, bubbleLevel / 7f));
          tmpRect.right = trL + (trR - trL) * frac;
          fillPill(c, tmpRect, trH * 0.5f, coolCol);
        }
        drawCenteredText(c, bubbleLevel == 0 ? "Off" : ("Fan " + bubbleLevel),
            pill.right - 39f, icY, Math.min(16f, bH * 0.34f), textCol, tfBold);
        if (bubbleLevel > 0 && age < 900L) animating = true;
      } else if (bubbleKind == 3) {
        // Cielo Volume capsule: vector speaker + smooth 0..40 bar + readout
        float cw = Math.min(w * 0.58f, 268f);
        RectF pill = new RectF((w - cw) * 0.5f, bTop, (w + cw) * 0.5f, bBot);
        fillPill(c, pill, bR, glassBg);
        strokePill(c, pill, bR, 1f, glassEdge);
        float icX = pill.left + bH * 0.52f;
        float icY = pill.centerY();
        c.save();
        c.translate(icX, icY);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(coolCol);
        c.drawPath(speakerPath, paint);
        strokePaint.setColor(coolCol);
        strokePaint.setStrokeWidth(2f);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        if (bubbleLevel > 0) {
          tmpRect.set(-2f, -5f, 8f, 5f);
          c.drawArc(tmpRect, -45f, 90f, false, strokePaint);
        }
        if (bubbleLevel >= bubbleMax / 2) {
          tmpRect.set(-4f, -8f, 12f, 8f);
          c.drawArc(tmpRect, -45f, 90f, false, strokePaint);
        }
        c.restore();
        float trL = pill.left + bH * 0.96f;
        float trR = pill.right - 68f;
        float trH = 7f;
        tmpRect.set(trL, icY - trH * 0.5f, trR, icY + trH * 0.5f);
        fillPill(c, tmpRect, trH * 0.5f, trackCol);
        float frac = Math.max(0f, Math.min(1f, bubbleLevel / (float) Math.max(1, bubbleMax)));
        if (frac > 0.01f) {
          tmpRect.right = trL + (trR - trL) * frac;
          fillPill(c, tmpRect, trH * 0.5f, coolCol);
        }
        drawCenteredText(c, "Vol " + bubbleLevel, pill.right - 36f, icY, Math.min(15.5f, bH * 0.33f), textCol, tfBold);
      } else if (singleZone) {
        // Single-zone Civic Cabin Temp capsule: mini thermal circular arc + readout + status caption
        int raw = s.celsius ? s.tempHalfC : s.tempF;
        int eqF = tempEqF(s, raw, headerDriverTemp);
        int rawTempCol = tempColor(eqF, tb);
        float intensity = !s.powerOn ? 0f : Math.min(1f, Math.abs((eqF - 72f) / 15f));
        int arcCol = !s.powerOn ? mutedCol : applyAlpha(rawTempCol, alpha);
        int baseBg = blendColor(0xEE181C24, 0xF5FFFFFF, tb);
        int baseEdge = blendColor(0x28FFFFFF, 0x1A000000, tb);
        int baseText = blendColor(0xFFF6F8FB, 0xFF1A1D24, tb);
        int bubBg = s.powerOn ? applyAlpha(blendColor(baseBg, rawTempCol, 0.36f * intensity), alpha) : glassBg;
        int bubEdge = s.powerOn ? applyAlpha(blendColor(baseEdge, rawTempCol, 0.90f * intensity), alpha) : glassEdge;
        int tempTextCol = s.powerOn ? applyAlpha(blendColor(baseText, rawTempCol, 0.45f * intensity), alpha) : mutedCol;
        String status = !s.powerOn ? "Off" : (s.auto ? "Auto" : ("F" + s.fan));
        if (s.powerOn && s.ac) status = status + " · A/C";
        if (s.powerOn && s.defrost) status = status + " · Defrost";

        float cw = Math.min(w * 0.62f, 260f + Math.max(0, status.length() - 8) * 7f);
        RectF pill = new RectF((w - cw) * 0.5f, bTop, (w + cw) * 0.5f, bBot);
        fillPill(c, pill, bR, bubBg);
        strokePill(c, pill, bR, intensity > 0.2f ? 1.8f : 1f, bubEdge);

        float dialR = bH * 0.33f;
        float dialX = pill.left + bH * 0.56f;
        float dialY = pill.centerY();
        tmpRect.set(dialX - dialR, dialY - dialR, dialX + dialR, dialY + dialR);
        strokePaint.setStrokeWidth(3.5f);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        strokePaint.setColor(trackCol);
        c.drawArc(tmpRect, 135f, 270f, false, strokePaint);
        if (s.powerOn) {
          float frac = Math.max(0.14f, Math.min(1f, (eqF - 57f) / 30f));
          strokePaint.setColor(arcCol);
          c.drawArc(tmpRect, 135f, 270f * frac, false, strokePaint);
        }
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(arcCol);
        c.drawCircle(dialX, dialY, 3.5f, paint);

        paint.setStyle(Paint.Style.FILL);
        paint.setTypeface(tfBold);
        paint.setTextSize(Math.min(22f, bH * 0.44f));
        paint.setTextAlign(Paint.Align.LEFT);
        paint.setColor(tempTextCol);
        Paint.FontMetrics fm = paint.getFontMetrics();
        float tx = dialX + dialR + 12f;
        c.drawText(drvLabel, tx, dialY - (fm.ascent + fm.descent) * 0.5f, paint);

        float tw = paint.measureText(drvLabel);
        paint.setTypeface(tfMed);
        paint.setTextSize(Math.min(13.5f, bH * 0.28f));
        paint.setColor(mutedCol);
        Paint.FontMetrics fm2 = paint.getFontMetrics();
        c.drawText("Cabin · " + status, tx + tw + 12f, dialY - (fm2.ascent + fm2.descent) * 0.5f, paint);
      } else {
        // Optional dual-zone fallback when dual_zone=true
        int drvEq = tempEqF(s, s.celsius ? s.tempHalfC : s.tempF, headerDriverTemp);
        int drvBg = !s.powerOn ? softSurface : tempPillBgColor(drvEq, tb, activePeachBg);
        int drvFg = !s.powerOn ? fgMuted : tempPillFgColor(drvEq, tb, activePeachFg);
        RectF leftBub = new RectF(padX, bTop, padX + 98f, bBot);
        fillPill(c, leftBub, bR, applyAlpha(drvBg, alpha));
        drawCenteredText(c, drvLabel, leftBub.centerX(), leftBub.centerY(), bH * 0.44f, applyAlpha(drvFg, alpha), tfBold);
        if (passLabel != null) {
          int passEq = tempEqF(s, s.celsius ? s.passTempHalfC : s.passTempF, headerPassengerTemp);
          int pBg = !s.powerOn ? softSurface : tempPillBgColor(passEq, tb, activePeachBg);
          int pFg = !s.powerOn ? fgMuted : tempPillFgColor(passEq, tb, activePeachFg);
          RectF rightBub = new RectF(w - padX - 98f, bTop, w - padX, bBot);
          fillPill(c, rightBub, bR, applyAlpha(pBg, alpha));
          drawCenteredText(c, passLabel, rightBub.centerX(), rightBub.centerY(), bH * 0.44f, applyAlpha(pFg, alpha), tfBold);
        }
      }
      if (animating) postInvalidateOnAnimation();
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

    // 1. Expressive Temp Control Pill (22%): [-] 71° [+] (full blue -> neutral -> full red thermal scale)
    float tempW = availW * 0.22f;
    RectF tempPill = new RectF(x, chipTop, x + tempW, chipBot);
    int tempBg = activePeachBg;
    int tempFg = activePeachFg;
    if (!s.powerOn) { tempBg = softSurface; tempFg = fgMuted; }
    else if (s.connected || demoMode) {
      int eqF = s.celsius ? Math.round(s.tempHalfC * 0.9f + 32f) : s.tempF;
      tempBg = tempPillBgColor(eqF, tb, activePeachBg);
      tempFg = tempPillFgColor(eqF, tb, activePeachFg);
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
      if (s.tempHalfC <= 30) return "LO";
      if (s.tempHalfC >= 64) return "HI";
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
      if (s.passTempHalfC <= 30) return "LO";
      if (s.passTempHalfC >= 64) return "HI";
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

  static int tempEqF(State s, int rawVal, String headerText) {
    if (headerText != null) {
      if ("LO".equalsIgnoreCase(headerText)) return 57;
      if ("HI".equalsIgnoreCase(headerText)) return 87;
      float f = HeaderEvent.degrees(headerText);
      if (!Float.isNaN(f)) return f <= 40f ? Math.round(f * 1.8f + 32f) : Math.round(f);
    }
    return s.celsius ? Math.round(rawVal * 0.9f + 32f) : rawVal;
  }

  /** Full blue (57F / LO) -> neutral (72F) -> full red (87F / HI) thermal accent color. */
  static int tempColor(int eqF, float tb) {
    float t = Math.max(0f, Math.min(1f, (eqF - 57f) / 30f));
    int fullBlue = blendColor(0xFF0A84FF, 0xFF005CE6, tb);
    int midBlue = blendColor(0xFF47A8FF, 0xFF1A73E8, tb);
    int neutral = blendColor(0xFFE6ECF5, 0xFF5A6475, tb);
    int midRed = blendColor(0xFFFF5C33, 0xFFE64A19, tb);
    int fullRed = blendColor(0xFFFF2424, 0xFFD91616, tb);
    if (t <= 0.30f) return blendColor(fullBlue, midBlue, t / 0.30f);
    if (t <= 0.50f) return blendColor(midBlue, neutral, (t - 0.30f) / 0.20f);
    if (t <= 0.70f) return blendColor(neutral, midRed, (t - 0.50f) / 0.20f);
    return blendColor(midRed, fullRed, (t - 0.70f) / 0.30f);
  }

  static int tempPillBgColor(int eqF, float tb, int neutralBg) {
    float t = Math.max(0f, Math.min(1f, (eqF - 57f) / 30f));
    int fullBlueBg = blendColor(0xFF0066FF, 0xFF005CE6, tb);
    int fullRedBg = blendColor(0xFFE51C1C, 0xFFD91616, tb);
    if (t < 0.45f) return blendColor(neutralBg, fullBlueBg, (0.45f - t) / 0.45f);
    if (t > 0.55f) return blendColor(neutralBg, fullRedBg, (t - 0.55f) / 0.45f);
    return neutralBg;
  }

  static int tempPillFgColor(int eqF, float tb, int neutralFg) {
    if (eqF <= 67 || eqF >= 77) return 0xFFFFFFFF;
    return neutralFg;
  }

  private static int applyAlpha(int argb, float factor) {
    int a = Math.round(((argb >>> 24) & 0xFF) * Math.max(0f, Math.min(1f, factor)));
    return (a << 24) | (argb & 0x00FFFFFF);
  }

  private void fillPill(Canvas c, RectF r, float radius, int fillColor) {
    paint.setStyle(Paint.Style.FILL);
    paint.setColor(fillColor);
    c.drawRoundRect(r, radius, radius, paint);
  }

  private void strokePill(Canvas c, RectF r, float radius, float width, int strokeColor) {
    strokePaint.setStrokeWidth(width);
    strokePaint.setColor(strokeColor);
    c.drawRoundRect(r, radius, radius, strokePaint);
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
