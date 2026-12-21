package com.starpilot.aaroad;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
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

// Android Auto "Cielo" (Material 3 Expressive) Climate Control Bar for MY16ADA (800x480 main screen).
// Adapts CarPlay Ultra's persistent climate bar concept into Android Auto's 2026 Cielo design language:
//   - Floating pill tray with subtle tonal elevation and expressive rounded chips
//   - Systemwide Dark & Light mode toggle right on the bar (signature Cielo feature)
//   - Dynamic thermal color tinting on temperature pill (cool sky-blue -> neutral -> warm coral)
//   - Expressive 7-segment graduated pill fan meter
//   - Collapsible into a compact floating Cielo pill ("72° · A/C") to reclaim 100% of Android Auto
// Talks to Honda's VehicleCoordinationService via @"aaroad.climate" (or @"rg_climate" fallback),
// with an interactive demo mode for off-car emulator testing.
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
    int tempF = 71;       // 57..87, 1=HI, 2=LO
    int tempHalfC = 43;   // 30..64 (15.0..32.0C in 0.5C steps)
    int fan = 3;          // 0..7
    boolean ac = true;
    boolean auto = true;
    boolean defrost = false;
    int mode = 5;         // airflow mode
  }

  enum Key {
    TEMP_DOWN, TEMP_UP, FAN_DOWN, FAN_UP, AC, AUTO, DEFROST, POWER, THEME, COLLAPSE
  }

  private static final class HitZone {
    final RectF rect;
    final Key key;
    HitZone(RectF r, Key k) { rect = r; key = k; }
  }

  // MY16ADA VehicleCoordination command IDs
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
  private float themeBlend = 0f; // 0 = dark, 1 = light (smooth crossfade, Tarmac-inspired)
  private float themeStart = 0f;
  private long themeAnimStartMs = 0L;
  private static final long THEME_ANIM_MS = 260L;
  private int accentRgb = 0xFF4C8DF6; // album-art ambient accent tint
  private volatile boolean collapsed = false;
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
      // Smooth ease-out cubic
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

  void setLightMode(boolean light) {
    setLightMode(light, true);
  }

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

  // Softly tints active fan bars and floating tray hairline using album art / media palette.
  void setAccentColor(int argb) {
    this.accentRgb = argb | 0xFF000000;
    postInvalidate();
  }

  static int blendColor(int a, int b, float t) {
    if (t <= 0f) return a;
    if (t >= 1f) return b;
    int aa = (a >>> 24) & 0xFF, ar = (a >>> 16) & 0xFF, ag = (a >>> 8) & 0xFF, ab = a & 0xFF;
    int ba = (b >>> 24) & 0xFF, br = (b >>> 16) & 0xFF, bg = (b >>> 8) & 0xFF, bb = b & 0xFF;
    int oa = aa + Math.round((ba - aa) * t);
    int or = ar + Math.round((br - ar) * t);
    int og = ag + Math.round((bg - ag) * t);
    int ob = ab + Math.round((bb - ab) * t);
    return (oa << 24) | (or << 16) | (og << 8) | ob;
  }

  boolean isLightMode() { return lightMode; }

  boolean isCollapsed() { return collapsed; }

  void setThemeListener(ThemeListener l) { this.themeListener = l; }

  void setCollapseListener(CollapseListener l) { this.collapseListener = l; }

  State snapshotState() {
    State s = new State();
    synchronized (state) {
      s.connected = state.connected;
      s.powerOn = state.powerOn;
      s.celsius = state.celsius;
      s.tempF = state.tempF;
      s.tempHalfC = state.tempHalfC;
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
    if (!demoMode) startPolling();
  }

  @Override
  protected void onDetachedFromWindow() {
    stopPolling();
    super.onDetachedFromWindow();
  }

  private void pollOnce() {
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
    int ac = parseInt(resp, "ac", 0);
    int defrost = parseInt(resp, "defrost", 0);
    int auto = parseInt(resp, "auto", 0);
    int step = parseInt(resp, "step", 0);
    synchronized (state) {
      state.connected = (conn != 0);
      if (!hold && state.connected) {
        state.powerOn = (fan > 0 || temp > 0 || ac > 0 || auto > 0);
        state.celsius = (step == 1);
        if (state.celsius) {
          if (temp >= 30 && temp <= 64) state.tempHalfC = temp;
        } else {
          if (temp > 2) state.tempF = temp + 26;
        }
        state.fan = Math.max(0, Math.min(7, fan));
        state.ac = (ac == 2);
        state.auto = (auto == 1);
        state.defrost = (defrost == 1);
      }
    }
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

  void handleKey(final Key k) {
    if (k == Key.THEME) {
      setLightMode(!lightMode);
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
          if (state.celsius) {
            state.tempHalfC = Math.max(30, state.tempHalfC - 1);
            wireCmd = "cmd " + (CMD_CELSIUS_15 + state.tempHalfC - 30);
          } else {
            state.tempF = Math.max(57, state.tempF - 1);
            wireCmd = "cmd " + (CMD_FAHRENHEIT_57 + state.tempF - 57);
          }
          break;
        case TEMP_UP:
          state.powerOn = true;
          if (state.celsius) {
            state.tempHalfC = Math.min(64, state.tempHalfC + 1);
            wireCmd = "cmd " + (CMD_CELSIUS_15 + state.tempHalfC - 30);
          } else {
            state.tempF = Math.min(87, state.tempF + 1);
            wireCmd = "cmd " + (CMD_FAHRENHEIT_57 + state.tempF - 57);
          }
          break;
        case FAN_DOWN:
          state.powerOn = true;
          state.auto = false;
          state.fan = Math.max(1, state.fan - 1);
          wireCmd = "cmd " + (CMD_FAN_1 + state.fan - 1);
          break;
        case FAN_UP:
          state.powerOn = true;
          state.auto = false;
          state.fan = Math.min(7, state.fan + 1);
          wireCmd = "cmd " + (CMD_FAN_1 + state.fan - 1);
          break;
        case AC:
          state.powerOn = true;
          state.ac = !state.ac;
          wireCmd = "input " + (state.ac ? INPUT_AC_ON : INPUT_AC_OFF);
          break;
        case AUTO:
          state.powerOn = true;
          state.auto = !state.auto;
          if (state.auto && state.fan == 0) state.fan = 3;
          wireCmd = "cmd " + CMD_AUTO;
          break;
        case DEFROST:
          state.powerOn = true;
          state.defrost = !state.defrost;
          wireCmd = "cmd " + CMD_DEFROST_TOGGLE;
          break;
        case POWER:
          state.powerOn = !state.powerOn;
          if (!state.powerOn) {
            state.fan = 0;
            state.ac = false;
            state.auto = false;
            state.defrost = false;
          } else if (state.fan == 0) {
            state.fan = 3;
          }
          wireCmd = "cmd " + CMD_POWER_TOGGLE;
          break;
        default:
          break;
      }
    }
    invalidate();
    if (!demoMode && wireCmd != null) {
      final String sendStr = wireCmd;
      Thread t = new Thread(new Runnable() {
        @Override
        public void run() { rpc(sendStr); }
      }, "cielo-climate-cmd");
      t.setDaemon(true);
      t.start();
    }
  }

  @Override
  public boolean onTouchEvent(MotionEvent e) {
    Key hit = null;
    for (int i = 0; i < zones.size(); i++) {
      HitZone z = zones.get(i);
      if (z.rect.contains(e.getX(), e.getY())) {
        hit = z.key;
        break;
      }
    }
    if (collapsed && hit == null) return false; // pass touches outside collapsed pill to Android Auto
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

    // Tarmac-inspired asphalt-dark / pale-concrete Cielo Material 3 Expressive palette
    // Smoothly crossfaded via themeBlend (0.0 = dark, 1.0 = light) + subtle album-art accent tint
    int trayBg = blendColor(0xF0141821, 0xF7F5F7FC, tb);
    int baseStroke = blendColor(0xFF2B3242, 0xFFD2DAE8, tb);
    int trayStroke = blendColor(baseStroke, accentRgb, 0.24f);
    int chipBg = blendColor(0xFF212735, 0xFFE6ECF7, tb);
    int chipPressed = blendColor(0xFF333D52, 0xFFD0DCF0, tb);
    int fgPrimary = blendColor(0xFFF1F4FA, 0xFF131823, tb);
    int fgMuted = blendColor(0xFF9AA5BA, 0xFF5D687D, tb);

    // Expressive active containers
    int coolBg = blendColor(0xFF1A3A63, 0xFFD3E3FD, tb);
    int coolFg = blendColor(blendColor(0xFFA8C7FA, accentRgb, 0.35f), 0xFF0842A0, tb);
    int autoBg = blendColor(0xFF2B3263, 0xFFE0E0FF, tb);
    int autoFg = blendColor(0xFFC5CCFF, 0xFF343D99, tb);
    int warmBg = blendColor(0xFF5B251F, 0xFFFFDAD4, tb);
    int warmFg = blendColor(0xFFFFB4A9, 0xFFB3261E, tb);
    int powerOffBg = blendColor(0xFF1D222D, 0xFFECEFF4, tb);

    float padX = Math.max(6f, h * 0.12f);
    float padY = Math.max(4f, h * 0.09f);
    float innerH = h - padY * 2f;
    float pillR = innerH * 0.5f;

    if (collapsed) {
      // Compact floating Cielo pill in bottom-right corner
      float pillW = Math.min(w * 0.28f, 188f);
      RectF pr = new RectF(w - pillW - padX, padY, w - padX, h - padY);
      drawPill(c, pr, pillR, trayBg, trayStroke, 1.5f);
      zones.add(new HitZone(new RectF(pr), Key.COLLAPSE));
      String label = s.powerOn ? (formatTemp(s) + (s.ac ? "  A/C" : "") + "  F" + s.fan) : "CLIMATE OFF";
      drawCenteredText(c, label, pr.centerX(), pr.centerY(), Math.min(16f, innerH * 0.38f), fgPrimary, tfBold);
      return;
    }

    // Outer floating Cielo dock container
    RectF tray = new RectF(padX, padY, w - padX, h - padY);
    drawPill(c, tray, pillR, trayBg, trayStroke, 1.4f);

    float x = tray.left + 8f;
    float rightEdge = tray.right - 8f;
    float availW = rightEdge - x;
    float gap = Math.max(5f, availW * 0.009f);
    float chipTop = tray.top + 5f;
    float chipBot = tray.bottom - 5f;
    float chipH = chipBot - chipTop;
    float chipR = chipH * 0.5f;

    // 1. Driver Temp Pill (22% width): [-] 71° [+]
    float tempW = availW * 0.22f;
    RectF tempPill = new RectF(x, chipTop, x + tempW, chipBot);
    int tempContainerBg = chipBg;
    int tempFg = fgPrimary;
    if (s.powerOn && s.connected) {
      int eqF = s.celsius ? Math.round(s.tempHalfC * 0.9f + 32f) : s.tempF;
      if (eqF <= 68) { tempContainerBg = coolBg; tempFg = coolFg; }
      else if (eqF >= 74) { tempContainerBg = warmBg; tempFg = warmFg; }
    }
    drawPill(c, tempPill, chipR, tempContainerBg, 0, 0);
    float btnW = tempW * 0.29f;
    RectF tMinus = new RectF(tempPill.left, chipTop, tempPill.left + btnW, chipBot);
    RectF tPlus = new RectF(tempPill.right - btnW, chipTop, tempPill.right, chipBot);
    zones.add(new HitZone(tMinus, Key.TEMP_DOWN));
    zones.add(new HitZone(tPlus, Key.TEMP_UP));
    if (pressedKey == Key.TEMP_DOWN) drawPill(c, tMinus, chipR, chipPressed, 0, 0);
    if (pressedKey == Key.TEMP_UP) drawPill(c, tPlus, chipR, chipPressed, 0, 0);
    drawCenteredText(c, "−", tMinus.centerX(), tMinus.centerY(), chipH * 0.56f, tempFg, tfBold);
    drawCenteredText(c, formatTemp(s), tempPill.centerX(), tempPill.centerY(), chipH * 0.48f, tempFg, tfBold);
    drawCenteredText(c, "+", tPlus.centerX(), tPlus.centerY(), chipH * 0.52f, tempFg, tfBold);
    x += tempW + gap;

    // 2. Expressive Fan Speed Pill (25% width): [-] ||||||| [+]
    float fanW = availW * 0.25f;
    RectF fanPill = new RectF(x, chipTop, x + fanW, chipBot);
    drawPill(c, fanPill, chipR, chipBg, 0, 0);
    float fBtnW = fanW * 0.24f;
    RectF fMinus = new RectF(fanPill.left, chipTop, fanPill.left + fBtnW, chipBot);
    RectF fPlus = new RectF(fanPill.right - fBtnW, chipTop, fanPill.right, chipBot);
    zones.add(new HitZone(fMinus, Key.FAN_DOWN));
    zones.add(new HitZone(fPlus, Key.FAN_UP));
    if (pressedKey == Key.FAN_DOWN) drawPill(c, fMinus, chipR, chipPressed, 0, 0);
    if (pressedKey == Key.FAN_UP) drawPill(c, fPlus, chipR, chipPressed, 0, 0);
    drawCenteredText(c, "−", fMinus.centerX(), fMinus.centerY(), chipH * 0.52f, fgPrimary, tfBold);
    drawCenteredText(c, "+", fPlus.centerX(), fPlus.centerY(), chipH * 0.50f, fgPrimary, tfBold);
    // 7 graduated expressive pill bars
    float barsL = fMinus.right + 4f;
    float barsR = fPlus.left - 4f;
    float barsW = barsR - barsL;
    float barGap = 3f;
    float segW = (barsW - barGap * 6f) / 7f;
    float baseLine = chipBot - chipH * 0.22f;
    float maxBarH = chipH * 0.56f;
    for (int i = 0; i < 7; i++) {
      float frac = 0.38f + (0.62f * i / 6f);
      float bh = maxBarH * frac;
      float bx = barsL + i * (segW + barGap);
      tmpRect.set(bx, baseLine - bh, bx + segW, baseLine);
      boolean lit = s.powerOn && (i < s.fan);
      paint.setStyle(Paint.Style.FILL);
      paint.setColor(lit ? coolFg : (light ? 0xFFC8D2E3 : 0xFF394256));
      c.drawRoundRect(tmpRect, segW * 0.5f, segW * 0.5f, paint);
    }
    x += fanW + gap;

    // 3. Mode Tonal Chips: A/C, AUTO, DEFROST, POWER, THEME, COLLAPSE
    float remW = rightEdge - x;
    float wAc = remW * 0.18f;
    float wAuto = remW * 0.21f;
    float wDef = remW * 0.19f;
    float wPwr = remW * 0.14f;
    float wTheme = remW * 0.14f;
    float wCol = remW - (wAc + wAuto + wDef + wPwr + wTheme + gap * 5f);

    // A/C chip
    RectF rAc = new RectF(x, chipTop, x + wAc, chipBot);
    zones.add(new HitZone(rAc, Key.AC));
    boolean acActive = s.powerOn && s.ac;
    drawPill(c, rAc, chipR, pressedKey == Key.AC ? chipPressed : (acActive ? coolBg : chipBg), 0, 0);
    drawCenteredText(c, "A/C", rAc.centerX(), rAc.centerY(), chipH * 0.38f, acActive ? coolFg : fgMuted, tfBold);
    x += wAc + gap;

    // AUTO chip
    RectF rAuto = new RectF(x, chipTop, x + wAuto, chipBot);
    zones.add(new HitZone(rAuto, Key.AUTO));
    boolean autoActive = s.powerOn && s.auto;
    drawPill(c, rAuto, chipR, pressedKey == Key.AUTO ? chipPressed : (autoActive ? autoBg : chipBg), 0, 0);
    drawCenteredText(c, "AUTO", rAuto.centerX(), rAuto.centerY(), chipH * 0.36f, autoActive ? autoFg : fgMuted, tfBold);
    x += wAuto + gap;

    // DEFROST chip (crisp vector windshield + wavy lines)
    RectF rDef = new RectF(x, chipTop, x + wDef, chipBot);
    zones.add(new HitZone(rDef, Key.DEFROST));
    boolean defActive = s.powerOn && s.defrost;
    drawPill(c, rDef, chipR, pressedKey == Key.DEFROST ? chipPressed : (defActive ? warmBg : chipBg), 0, 0);
    drawDefrostIcon(c, rDef.centerX(), rDef.centerY(), chipH * 0.32f, defActive ? warmFg : fgMuted);
    x += wDef + gap;

    // POWER chip
    RectF rPwr = new RectF(x, chipTop, x + wPwr, chipBot);
    zones.add(new HitZone(rPwr, Key.POWER));
    drawPill(c, rPwr, chipR, pressedKey == Key.POWER ? chipPressed : (s.powerOn ? chipBg : powerOffBg), 0, 0);
    drawPowerIcon(c, rPwr.centerX(), rPwr.centerY(), chipH * 0.25f, s.powerOn ? fgPrimary : warmFg);
    x += wPwr + gap;

    // THEME toggle chip (Cielo Dark / Light)
    RectF rTheme = new RectF(x, chipTop, x + wTheme, chipBot);
    zones.add(new HitZone(rTheme, Key.THEME));
    drawPill(c, rTheme, chipR, pressedKey == Key.THEME ? chipPressed : chipBg, 0, 0);
    drawThemeIcon(c, rTheme.centerX(), rTheme.centerY(), chipH * 0.24f, light, light ? 0xFFE37400 : 0xFFFDD663);
    x += wTheme + gap;

    // COLLAPSE chip (chevron down)
    RectF rCol = new RectF(x, chipTop, x + Math.max(24f, wCol), chipBot);
    zones.add(new HitZone(rCol, Key.COLLAPSE));
    drawPill(c, rCol, chipR, pressedKey == Key.COLLAPSE ? chipPressed : chipBg, 0, 0);
    drawChevronDown(c, rCol.centerX(), rCol.centerY(), chipH * 0.18f, fgMuted);
  }

  private String formatTemp(State s) {
    if (!s.connected && !demoMode) return "--";
    if (!s.powerOn) return "OFF";
    if (s.celsius) {
      int whole = s.tempHalfC / 2;
      return (s.tempHalfC % 2 == 0) ? (whole + "°") : (whole + ".5°");
    }
    if (s.tempF <= 57) return "LO";
    if (s.tempF >= 87) return "HI";
    return s.tempF + "°";
  }

  private void drawPill(Canvas c, RectF r, float radius, int fillColor, int strokeColor, float strokeW) {
    paint.setStyle(Paint.Style.FILL);
    paint.setColor(fillColor);
    c.drawRoundRect(r, radius, radius, paint);
    if (strokeColor != 0 && strokeW > 0f) {
      strokePaint.setColor(strokeColor);
      strokePaint.setStrokeWidth(strokeW);
      c.drawRoundRect(r, radius, radius, strokePaint);
    }
  }

  private void drawCenteredText(Canvas c, String text, float cx, float cy, float sizePx, int color, Typeface tf) {
    paint.setStyle(Paint.Style.FILL);
    paint.setTypeface(tf);
    paint.setTextSize(sizePx);
    paint.setTextAlign(Paint.Align.CENTER);
    paint.setColor(color);
    Paint.FontMetrics fm = paint.getFontMetrics();
    float baseline = cy - (fm.ascent + fm.descent) * 0.5f;
    c.drawText(text, cx, baseline, paint);
  }

  private void drawPowerIcon(Canvas c, float cx, float cy, float r, int color) {
    strokePaint.setColor(color);
    strokePaint.setStrokeWidth(Math.max(2.2f, r * 0.24f));
    strokePaint.setStrokeCap(Paint.Cap.ROUND);
    tmpRect.set(cx - r, cy - r, cx + r, cy + r);
    c.drawArc(tmpRect, -55f, 290f, false, strokePaint);
    c.drawLine(cx, cy - r * 1.15f, cx, cy - r * 0.1f, strokePaint);
  }

  private void drawDefrostIcon(Canvas c, float cx, float cy, float r, int color) {
    strokePaint.setColor(color);
    strokePaint.setStrokeWidth(Math.max(2f, r * 0.16f));
    strokePaint.setStrokeCap(Paint.Cap.ROUND);
    strokePaint.setStrokeJoin(Paint.Join.ROUND);
    // Windshield trapezoid
    tmpPath.reset();
    tmpPath.moveTo(cx - r * 0.75f, cy + r * 0.45f);
    tmpPath.lineTo(cx - r * 1.05f, cy - r * 0.35f);
    tmpPath.quadTo(cx, cy - r * 0.65f, cx + r * 1.05f, cy - r * 0.35f);
    tmpPath.lineTo(cx + r * 0.75f, cy + r * 0.45f);
    tmpPath.quadTo(cx, cy + r * 0.22f, cx - r * 0.75f, cy + r * 0.45f);
    c.drawPath(tmpPath, strokePaint);
    // 3 heat waves
    for (int i = -1; i <= 1; i++) {
      float wx = cx + i * r * 0.42f;
      c.drawLine(wx, cy + r * 0.65f, wx + r * 0.10f, cy - r * 0.05f, strokePaint);
    }
  }

  private void drawThemeIcon(Canvas c, float cx, float cy, float r, boolean isLight, int color) {
    if (isLight) {
      // Sun icon
      paint.setStyle(Paint.Style.FILL);
      paint.setColor(color);
      c.drawCircle(cx, cy, r * 0.58f, paint);
      strokePaint.setColor(color);
      strokePaint.setStrokeWidth(Math.max(1.8f, r * 0.2f));
      strokePaint.setStrokeCap(Paint.Cap.ROUND);
      for (int i = 0; i < 8; i++) {
        double a = i * Math.PI / 4.0;
        float x1 = cx + (float) (Math.cos(a) * r * 0.85f);
        float y1 = cy + (float) (Math.sin(a) * r * 0.85f);
        float x2 = cx + (float) (Math.cos(a) * r * 1.18f);
        float y2 = cy + (float) (Math.sin(a) * r * 1.18f);
        c.drawLine(x1, y1, x2, y2, strokePaint);
      }
    } else {
      // Crescent moon
      paint.setStyle(Paint.Style.FILL);
      paint.setColor(color);
      c.drawCircle(cx, cy, r * 0.85f, paint);
      paint.setColor(0xFF222836);
      c.drawCircle(cx + r * 0.38f, cy - r * 0.24f, r * 0.72f, paint);
    }
  }

  private void drawChevronDown(Canvas c, float cx, float cy, float r, int color) {
    strokePaint.setColor(color);
    strokePaint.setStrokeWidth(Math.max(2f, r * 0.3f));
    strokePaint.setStrokeCap(Paint.Cap.ROUND);
    strokePaint.setStrokeJoin(Paint.Join.ROUND);
    tmpPath.reset();
    tmpPath.moveTo(cx - r, cy - r * 0.35f);
    tmpPath.lineTo(cx, cy + r * 0.45f);
    tmpPath.lineTo(cx + r, cy - r * 0.35f);
    c.drawPath(tmpPath, strokePaint);
  }
}
