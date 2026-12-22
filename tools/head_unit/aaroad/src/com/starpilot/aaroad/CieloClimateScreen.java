package com.starpilot.aaroad;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

// Full-screen 800x480 Android Auto "Cielo" (Material 3 Expressive) Climate Control Screen for 2019 Honda Civic.
// Single-zone cabin temperature dial with thermal arc, A/C segmented pill, 4 vector airflow mode buttons,
// chunky horizontal fan pill slider with defrost toggle, and transient header volume pill.
// Talks directly to @aaroad.climate (fallback @rg_climate) and listens to HeaderListener knob broadcasts.
// Drawn in normalized 800x480 virtual space so it renders identically on both HU and high-DPI emulator.
final class CieloClimateScreen extends View {
  private static final float VW = 800f;
  private static final float VH = 480f;

  private static final int CMD_AUTO = 1;
  private static final int CMD_POWER_TOGGLE = 2;
  private static final int CMD_MODE_BASE = 9;        // 9=Face, 10=Face&Feet, 11=Feet, 12=Feet&Defrost
  private static final int CMD_FAN_1 = 15;           // 15..21 = fan 1..7
  private static final int CMD_CELSIUS_15 = 24;      // 24..58 = 15.0..32.0 C (half-degree)
  private static final int CMD_FAHRENHEIT_57 = 59;   // 59..89 = 57..87 F
  private static final int CMD_DEFROST_TOGGLE = 92;
  private static final int INPUT_AC_ON = 1;
  private static final int INPUT_AC_OFF = 2;

  private static final long POLL_MS = 150L;
  private static final long PENDING_HOLD_MS = 3500L;
  private static final long THEME_ANIM_MS = 260L;
  private static final long VOL_HOLD_MS = 2500L;
  private static final long TEMP_PULSE_MS = 1600L;

  // Header layout (800x480 virtual coordinates)
  private static final RectF HDR_AUTO = new RectF(592f, 16f, 664f, 52f);
  private static final RectF HDR_POWER = new RectF(674f, 16f, 722f, 52f);
  private static final RectF HDR_THEME = new RectF(732f, 16f, 780f, 52f);
  private static final RectF HDR_VOL = new RectF(296f, 14f, 576f, 56f);

  // Left card: single-zone Civic cabin
  private static final RectF CARD_CABIN = new RectF(20f, 72f, 226f, 460f);
  private static final float CABIN_CX = 123f;
  private static final float DIAL_CY = 250f;
  private static final float DIAL_R = 52f;
  private static final float TEMP_BTN_R = 23f;
  private static final float TEMP_UP_CY = 150f;
  private static final float TEMP_DN_CY = 352f;

  // Right top card: A/C segmented pill + 4 airflow mode buttons
  private static final RectF CARD_TOP = new RectF(242f, 72f, 780f, 282f);
  private static final RectF AC_TRACK = new RectF(264f, 92f, 758f, 148f);
  private static final float MODE_CY = 206f;
  private static final float MODE_R = 34f;
  private static final String[] MODE_LABELS = {"Face", "Face & feet", "Feet", "Feet & defrost"};
  private static final int[] MODE_STATE_CODES = {5, 4, 3, 2};

  // Right bottom card: Fan slider + Defrost pill
  private static final RectF CARD_FAN = new RectF(242f, 296f, 780f, 460f);
  private static final RectF DEFROST_PILL = new RectF(584f, 310f, 694f, 346f);
  private static final RectF FAN_TRACK = new RectF(264f, 362f, 758f, 428f);

  private static final int HIT_NONE = 0;
  private static final int HIT_TEMP_UP = 1;
  private static final int HIT_TEMP_DOWN = 2;
  private static final int HIT_AC_ON = 3;
  private static final int HIT_AC_OFF = 4;
  private static final int HIT_MODE_0 = 5;
  private static final int HIT_MODE_1 = 6;
  private static final int HIT_MODE_2 = 7;
  private static final int HIT_MODE_3 = 8;
  private static final int HIT_FAN = 9;
  private static final int HIT_DEFROST = 10;
  private static final int HIT_AUTO = 11;
  private static final int HIT_POWER = 12;
  private static final int HIT_THEME = 13;

  private final Handler ui = new Handler(Looper.getMainLooper());
  private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
  private final Typeface tfBold;
  private final Typeface tfMed;
  private final Typeface tfReg;
  private final RectF tmpRect = new RectF();
  private final Path tmpPath = new Path();
  private final Path speakerPath = new Path();
  private final SimpleDateFormat clockFmt = new SimpleDateFormat("h:mm", Locale.US);

  private final CieloClimateBar.State state = new CieloClimateBar.State();
  private final HeaderListener headerListener;

  private volatile boolean demoMode = false;
  private volatile boolean lightMode = false;
  private volatile boolean running = false;
  private volatile long pendingUntilMs = 0L;
  private Thread poller;

  private float themeBlend = 0f;
  private float themeStart = 0f;
  private long themeAnimStartMs = 0L;

  // Smooth animated states
  private float acAt = 0f;           // 0 = A/C On, 1 = A/C Off
  private float fanAt = 4f;          // 0..7
  private final float[] modeLit = {1f, 0f, 0f, 0f};
  private long lastAnimMs = 0L;

  // Transient feedback
  private int volLevel = 0;
  private int volMax = HeaderEvent.VOLUME_MAX;
  private long volUntilMs = 0L;
  private float volAlpha = 0f;
  private long tempPulseUntilMs = 0L;
  private float tempPulse = 0f;
  private int pressedHit = HIT_NONE;
  private boolean draggingFan = false;

  private final Runnable clockTick = new Runnable() {
    @Override
    public void run() {
      invalidate();
      ui.postDelayed(this, 15000L);
    }
  };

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

  CieloClimateScreen(Context ctx) {
    super(ctx);
    tfBold = loadFont("/data/local/tmp/Inter-Bold.ttf", Typeface.create("sans-serif", Typeface.BOLD));
    tfMed = loadFont("/data/local/tmp/Inter-Medium.ttf", Typeface.create("sans-serif-medium", Typeface.NORMAL));
    tfReg = loadFont("/data/local/tmp/Inter-Regular.ttf", Typeface.create("sans-serif", Typeface.NORMAL));
    strokePaint.setStyle(Paint.Style.STROKE);
    strokePaint.setStrokeCap(Paint.Cap.ROUND);
    strokePaint.setStrokeJoin(Paint.Join.ROUND);

    speakerPath.moveTo(-7f, -3.5f);
    speakerPath.lineTo(-3f, -3.5f);
    speakerPath.lineTo(2f, -8f);
    speakerPath.lineTo(2f, 8f);
    speakerPath.lineTo(-3f, 3.5f);
    speakerPath.lineTo(-7f, 3.5f);
    speakerPath.close();

    setClickable(true);
    synchronized (state) {
      state.connected = false;
      state.powerOn = true;
      state.tempF = 71;
      state.fan = 4;
      state.ac = true;
      state.auto = true;
      state.defrost = false;
      state.mode = 5;
    }

    headerListener = new HeaderListener(ctx, new HeaderListener.Listener() {
      @Override
      public void onTemps(String passenger, String driver, boolean passengerChanged, boolean driverChanged) {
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
        }
        tempPulseUntilMs = SystemClock.uptimeMillis() + TEMP_PULSE_MS;
        postInvalidate();
      }

      @Override
      public void onFan(int level) {
        synchronized (state) {
          state.connected = true;
          state.fan = Math.max(0, Math.min(7, level));
          state.powerOn = (state.fan > 0 || state.ac || state.auto);
        }
        postInvalidate();
      }

      @Override
      public void onVolume(int level) {
        showVolume(level, HeaderEvent.VOLUME_MAX);
      }
    });
  }

  private static Typeface loadFont(String path, Typeface fallback) {
    try {
      File f = new File(path);
      if (f.isFile() && f.canRead()) return Typeface.createFromFile(f);
    } catch (Throwable ignored) {}
    return fallback;
  }

  void setDemoMode(boolean demo) {
    this.demoMode = demo;
    if (demo) {
      synchronized (state) {
        state.connected = true;
        state.powerOn = true;
        state.celsius = false;
        state.tempF = 71;
        state.fan = 4;
        state.ac = true;
        state.auto = false;
        state.defrost = false;
        state.mode = 5;
      }
      acAt = 0f;
      fanAt = 4f;
      modeLit[0] = 1f;
      modeLit[1] = modeLit[2] = modeLit[3] = 0f;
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
    }
  }

  void showVolume(int level, int max) {
    this.volLevel = Math.max(0, level);
    this.volMax = Math.max(1, max);
    this.volUntilMs = SystemClock.uptimeMillis() + VOL_HOLD_MS;
    postInvalidate();
  }

  @Override
  protected void onAttachedToWindow() {
    super.onAttachedToWindow();
    headerListener.start();
    ui.removeCallbacks(clockTick);
    ui.post(clockTick);
    if (!demoMode) startPolling();
  }

  @Override
  protected void onDetachedFromWindow() {
    headerListener.stop();
    stopPolling();
    ui.removeCallbacks(clockTick);
    ui.removeCallbacks(themeTick);
    super.onDetachedFromWindow();
  }

  private void startPolling() {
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
    }, "cielo-climate-screen");
    poller.setDaemon(true);
    poller.start();
  }

  private void stopPolling() {
    running = false;
    if (poller != null) poller.interrupt();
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
    int mode = parseInt(resp, "mode", 5);
    int defrost = parseInt(resp, "defrost", 0);
    int auto = parseInt(resp, "auto", 0);
    int step = parseInt(resp, "step", 0);
    synchronized (state) {
      state.connected = (conn != 0);
      if (!hold && state.connected) {
        state.powerOn = (fan > 0 || temp > 0 || ac > 0 || auto > 0);
        state.celsius = (step == 1);
        if (state.celsius) {
          if (temp == 1) state.tempHalfC = 30;
          else if (temp == 2) state.tempHalfC = 64;
          else if (temp >= 30 && temp <= 64) state.tempHalfC = temp;
        } else {
          if (temp == 1) state.tempF = 57;
          else if (temp == 2) state.tempF = 87;
          else if (temp > 2) state.tempF = temp + 26;
        }
        state.fan = Math.max(0, Math.min(7, fan));
        state.ac = (ac == 2);
        state.auto = (auto == 1);
        state.defrost = (defrost != 0);
        if (mode >= 2 && mode <= 5) state.mode = mode;
      }
    }
    postInvalidate();
  }

  private static String rpc(String cmd) {
    String res = rpcSocket(ClimateBridge.SOCKET, cmd);
    if (res != null) return res;
    return rpcSocket("rg_climate", cmd);
  }

  private static String rpcSocket(String name, String cmd) {
    LocalSocket sock = new LocalSocket();
    try {
      sock.connect(new LocalSocketAddress(name, LocalSocketAddress.Namespace.ABSTRACT));
      sock.setSoTimeout(900);
      OutputStream out = sock.getOutputStream();
      out.write((cmd + "\n").getBytes("UTF-8"));
      out.flush();
      BufferedReader br = new BufferedReader(new InputStreamReader(sock.getInputStream(), "UTF-8"));
      return br.readLine();
    } catch (Throwable ignored) {
      return null;
    } finally {
      try { sock.close(); } catch (Throwable ignored) {}
    }
  }

  private void sendCmdAsync(final String cmd) {
    if (demoMode) return;
    Thread t = new Thread(new Runnable() {
      @Override
      public void run() {
        rpc(cmd);
      }
    }, "cielo-climate-cmd");
    t.setDaemon(true);
    t.start();
  }

  private static int parseInt(String line, String key, int def) {
    String tok = key + "=";
    int i = line.indexOf(tok);
    if (i < 0) return def;
    int s = i + tok.length();
    int e = line.indexOf(' ', s);
    if (e < 0) e = line.length();
    try { return Integer.parseInt(line.substring(s, e).trim()); }
    catch (Throwable ignored) { return def; }
  }

  private CieloClimateBar.State snap() {
    CieloClimateBar.State s = new CieloClimateBar.State();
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

  private static float modeCenterX(int idx) {
    float span = AC_TRACK.width();
    return AC_TRACK.left + span * (idx + 0.5f) / 4f;
  }

  private int modeIndex(int stateCode) {
    for (int i = 0; i < MODE_STATE_CODES.length; i++) {
      if (MODE_STATE_CODES[i] == stateCode) return i;
    }
    return 0;
  }

  private int fanLevelFromX(float vx) {
    float frac = (vx - FAN_TRACK.left) / Math.max(1f, FAN_TRACK.width());
    int lv = Math.round(clamp(frac, 0f, 1f) * 6f) + 1;
    return Math.max(1, Math.min(7, lv));
  }

  private int hitTest(float vx, float vy) {
    if (dist(vx, vy, CABIN_CX, TEMP_UP_CY) <= TEMP_BTN_R + 10f) return HIT_TEMP_UP;
    if (dist(vx, vy, CABIN_CX, TEMP_DN_CY) <= TEMP_BTN_R + 10f) return HIT_TEMP_DOWN;
    if (AC_TRACK.contains(vx, vy)) {
      return vx < AC_TRACK.centerX() ? HIT_AC_ON : HIT_AC_OFF;
    }
    for (int i = 0; i < 4; i++) {
      if (dist(vx, vy, modeCenterX(i), MODE_CY) <= MODE_R + 14f) return HIT_MODE_0 + i;
    }
    if (FAN_TRACK.contains(vx, vy)) return HIT_FAN;
    if (DEFROST_PILL.contains(vx, vy)) return HIT_DEFROST;
    if (HDR_AUTO.contains(vx, vy)) return HIT_AUTO;
    if (HDR_POWER.contains(vx, vy)) return HIT_POWER;
    if (HDR_THEME.contains(vx, vy)) return HIT_THEME;
    return HIT_NONE;
  }

  private static float dist(float x1, float y1, float x2, float y2) {
    float dx = x1 - x2;
    float dy = y1 - y2;
    return (float) Math.sqrt(dx * dx + dy * dy);
  }

  private static float clamp(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
  }

  private void applyFan(int level) {
    int lv = Math.max(1, Math.min(7, level));
    boolean changed;
    synchronized (state) {
      changed = (!state.powerOn || state.fan != lv || state.auto);
      state.powerOn = true;
      state.auto = false;
      state.fan = lv;
    }
    if (changed) {
      pendingUntilMs = System.currentTimeMillis() + PENDING_HOLD_MS;
      sendCmdAsync("cmd " + (CMD_FAN_1 + (lv - 1)));
      invalidate();
    }
  }

  private void handleHit(int hit, float vx) {
    if (hit == HIT_THEME) {
      setLightMode(!lightMode, true);
      return;
    }
    if (hit == HIT_FAN) {
      applyFan(fanLevelFromX(vx));
      return;
    }
    String cmd = null;
    synchronized (state) {
      switch (hit) {
        case HIT_TEMP_UP:
          state.powerOn = true;
          tempPulseUntilMs = SystemClock.uptimeMillis() + TEMP_PULSE_MS;
          if (state.celsius) {
            state.tempHalfC = Math.min(64, state.tempHalfC + 1);
            cmd = "cmd " + (CMD_CELSIUS_15 + (state.tempHalfC - 30));
          } else {
            state.tempF = Math.min(87, state.tempF + 1);
            cmd = "cmd " + (CMD_FAHRENHEIT_57 + (state.tempF - 57));
          }
          break;
        case HIT_TEMP_DOWN:
          state.powerOn = true;
          tempPulseUntilMs = SystemClock.uptimeMillis() + TEMP_PULSE_MS;
          if (state.celsius) {
            state.tempHalfC = Math.max(30, state.tempHalfC - 1);
            cmd = "cmd " + (CMD_CELSIUS_15 + (state.tempHalfC - 30));
          } else {
            state.tempF = Math.max(57, state.tempF - 1);
            cmd = "cmd " + (CMD_FAHRENHEIT_57 + (state.tempF - 57));
          }
          break;
        case HIT_AC_ON:
          state.powerOn = true;
          state.ac = true;
          cmd = "input " + INPUT_AC_ON;
          break;
        case HIT_AC_OFF:
          state.ac = false;
          cmd = "input " + INPUT_AC_OFF;
          break;
        case HIT_MODE_0:
        case HIT_MODE_1:
        case HIT_MODE_2:
        case HIT_MODE_3: {
          int idx = hit - HIT_MODE_0;
          state.powerOn = true;
          state.auto = false;
          state.mode = MODE_STATE_CODES[idx];
          cmd = "cmd " + (CMD_MODE_BASE + idx);
          break;
        }
        case HIT_DEFROST:
          state.powerOn = true;
          state.defrost = !state.defrost;
          cmd = "cmd " + CMD_DEFROST_TOGGLE;
          break;
        case HIT_AUTO:
          state.powerOn = true;
          state.auto = !state.auto;
          cmd = "cmd " + CMD_AUTO;
          break;
        case HIT_POWER:
          state.powerOn = !state.powerOn;
          cmd = "cmd " + CMD_POWER_TOGGLE;
          break;
        default:
          break;
      }
    }
    if (cmd != null) {
      pendingUntilMs = System.currentTimeMillis() + PENDING_HOLD_MS;
      sendCmdAsync(cmd);
      invalidate();
    }
  }

  @Override
  public boolean onTouchEvent(MotionEvent e) {
    int w = getWidth();
    int h = getHeight();
    if (w <= 0 || h <= 0) return false;
    float vx = e.getX() * VW / w;
    float vy = e.getY() * VH / h;
    int action = e.getActionMasked();
    if (action == MotionEvent.ACTION_DOWN) {
      pressedHit = hitTest(vx, vy);
      if (pressedHit == HIT_FAN) {
        draggingFan = true;
        applyFan(fanLevelFromX(vx));
      }
      invalidate();
      return true;
    }
    if (action == MotionEvent.ACTION_MOVE) {
      if (draggingFan) {
        applyFan(fanLevelFromX(vx));
      }
      return true;
    }
    if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
      int hit = pressedHit;
      boolean wasFan = draggingFan;
      pressedHit = HIT_NONE;
      draggingFan = false;
      if (action == MotionEvent.ACTION_UP && !wasFan && hit != HIT_NONE && hit == hitTest(vx, vy)) {
        handleHit(hit, vx);
      }
      invalidate();
      return true;
    }
    return super.onTouchEvent(e);
  }

  private static int blend(int a, int b, float t) {
    return CieloClimateBar.blendColor(a, b, t);
  }

  private static float approach(float cur, float goal, float k) {
    float next = cur + (goal - cur) * k;
    return Math.abs(goal - next) < 0.005f ? goal : next;
  }

  private int tempEqF(CieloClimateBar.State s) {
    return s.celsius ? Math.round(s.tempHalfC * 0.9f + 32f) : s.tempF;
  }

  private String formatTemp(CieloClimateBar.State s) {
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

  @Override
  protected void onDraw(Canvas c) {
    int w = getWidth();
    int h = getHeight();
    if (w <= 0 || h <= 0) return;

    CieloClimateBar.State s = snap();
    long now = SystemClock.uptimeMillis();
    float dt = lastAnimMs == 0L ? 0.016f : Math.min(0.08f, (now - lastAnimMs) / 1000f);
    lastAnimMs = now;
    float k = 1f - (float) Math.pow(0.0008, dt);

    float acGoal = (s.powerOn && s.ac) ? 0f : 1f;
    float fanGoal = s.powerOn ? s.fan : 0f;
    float volGoal = now < volUntilMs ? 1f : 0f;
    float pulseGoal = now < tempPulseUntilMs ? 1f : 0f;
    int activeMode = s.powerOn ? modeIndex(s.mode) : -1;

    acAt = approach(acAt, acGoal, k);
    fanAt = approach(fanAt, fanGoal, k);
    volAlpha = approach(volAlpha, volGoal, k);
    tempPulse = approach(tempPulse, pulseGoal, k);
    boolean anim = (acAt != acGoal) || (fanAt != fanGoal) || (volAlpha != volGoal) || (tempPulse != pulseGoal);
    for (int i = 0; i < 4; i++) {
      float mg = (i == activeMode) ? 1f : 0f;
      modeLit[i] = approach(modeLit[i], mg, k);
      anim |= (modeLit[i] != mg);
    }

    float tb = themeBlend;
    int bg = blend(0xFF0D1016, 0xFFECEFF5, tb);
    int cardBg = blend(0xFF181C24, 0xFFFFFFFF, tb);
    int tonal = blend(0xFF252A34, 0xFFE2E7F0, tb);
    int pressed = blend(0xFF353C4A, 0xFFD2D9E6, tb);
    int hairline = blend(0x1AFFFFFF, 0x14000000, tb);
    int fgPrimary = blend(0xFFF6F8FB, 0xFF1A1D24, tb);
    int fgMuted = blend(0xFF9AA3B2, 0xFF5A6270, tb);

    int coolBg = blend(0xFF9CE4F5, 0xFFBFE9FF, tb);
    int coolInk = blend(0xFF091E26, 0xFF082433, tb);
    int peachBg = blend(0xFFFFD8B5, 0xFFFFE0C2, tb);
    int peachInk = blend(0xFF2B180A, 0xFF331B08, tb);
    int warmBg = blend(0xFFFFB478, 0xFFFFD0A6, tb);
    int warmInk = blend(0xFF2D1405, 0xFF361704, tb);

    int eqF = tempEqF(s);
    int tempAccent = !s.powerOn ? tonal : (eqF <= 68 ? coolBg : (eqF >= 75 ? warmBg : peachBg));
    int tempInk = !s.powerOn ? fgMuted : (eqF <= 68 ? coolInk : (eqF >= 75 ? warmInk : peachInk));
    int activeBg = (s.powerOn && s.ac) ? coolBg : peachBg;
    int activeInk = (s.powerOn && s.ac) ? coolInk : peachInk;

    c.save();
    c.scale(w / VW, h / VH);

    // 1. Background
    paint.setStyle(Paint.Style.FILL);
    paint.setColor(bg);
    c.drawRect(0f, 0f, VW, VH, paint);

    // 2. Top Header
    drawHeader(c, s, tb, tonal, pressed, hairline, fgPrimary, fgMuted, peachBg, peachInk, coolBg, coolInk);

    // 3. Left Card: Single-Zone Civic Cabin + centered thermal dial
    drawCard(c, CARD_CABIN, 30f, cardBg, hairline);
    drawCabinCard(c, s, tb, cardBg, tonal, pressed, fgPrimary, fgMuted, tempAccent, tempInk);

    // 4. Right Top Card: A/C Segmented Pill + 4 Vent Mode Circles
    drawCard(c, CARD_TOP, 30f, cardBg, hairline);
    drawAcAndModes(c, s, tonal, pressed, fgPrimary, fgMuted, coolBg, coolInk, activeBg, activeInk, tb);

    // 5. Right Bottom Card: Fan Slider + Defrost Pill
    drawCard(c, CARD_FAN, 30f, cardBg, hairline);
    drawFanCard(c, s, tonal, pressed, fgPrimary, fgMuted, warmBg, warmInk, activeBg, activeInk);

    c.restore();

    if (anim) {
      postInvalidateOnAnimation();
    } else {
      lastAnimMs = 0L;
      long next = Long.MAX_VALUE;
      if (volUntilMs > now) next = Math.min(next, volUntilMs - now + 16L);
      if (tempPulseUntilMs > now) next = Math.min(next, tempPulseUntilMs - now + 16L);
      if (next != Long.MAX_VALUE) postInvalidateDelayed(next);
    }
  }

  private void drawHeader(Canvas c, CieloClimateBar.State s, float tb, int tonal, int pressed,
      int hairline, int fgPrimary, int fgMuted, int peachBg, int peachInk, int coolBg, int coolInk) {
    // Live clock above cabin card
    drawText(c, clockFmt.format(new Date()), CABIN_CX, 36f, 23f, fgPrimary, tfBold, Paint.Align.CENTER);

    // "Climate" title crossfading into floating Cielo Volume Pill
    float titleAlpha = 1f - volAlpha;
    if (titleAlpha > 0.02f) {
      drawText(c, "Climate", HDR_VOL.centerX(), 36f, 23f, fade(fgPrimary, titleAlpha), tfBold, Paint.Align.CENTER);
    }
    if (volAlpha > 0.02f) {
      int volAccent = blend(0xFF9CE4F5, 0xFF007B9E, tb);
      fillPill(c, HDR_VOL, 21f, fade(tonal, volAlpha));
      strokePill(c, HDR_VOL, 21f, 1f, fade(hairline, volAlpha));
      c.save();
      c.translate(HDR_VOL.left + 26f, HDR_VOL.centerY());
      paint.setStyle(Paint.Style.FILL);
      paint.setColor(fade(volAccent, volAlpha));
      c.drawPath(speakerPath, paint);
      strokePaint.setColor(fade(volAccent, volAlpha));
      strokePaint.setStrokeWidth(2f);
      tmpRect.set(-2f, -5f, 8f, 5f);
      c.drawArc(tmpRect, -45f, 90f, false, strokePaint);
      c.restore();

      float trL = HDR_VOL.left + 50f;
      float trR = HDR_VOL.right - 52f;
      float trY = HDR_VOL.centerY();
      tmpRect.set(trL, trY - 4f, trR, trY + 4f);
      fillPill(c, tmpRect, 4f, fade(blend(0x38FFFFFF, 0x26000000, tb), volAlpha));
      float frac = clamp(volLevel / (float) Math.max(1, volMax), 0f, 1f);
      if (frac > 0.01f) {
        tmpRect.right = trL + (trR - trL) * frac;
        fillPill(c, tmpRect, 4f, fade(volAccent, volAlpha));
      }
      drawText(c, String.valueOf(volLevel), HDR_VOL.right - 26f, HDR_VOL.centerY(), 17f,
          fade(fgPrimary, volAlpha), tfBold, Paint.Align.CENTER);
    }

    // Header right pills: Auto, Power, Theme
    boolean autoOn = s.powerOn && s.auto;
    fillPill(c, HDR_AUTO, 18f, pressedHit == HIT_AUTO ? pressed : (autoOn ? peachBg : tonal));
    drawText(c, "Auto", HDR_AUTO.centerX(), HDR_AUTO.centerY(), 15f, autoOn ? peachInk : fgMuted, tfMed, Paint.Align.CENTER);

    fillPill(c, HDR_POWER, 18f, pressedHit == HIT_POWER ? pressed : (s.powerOn ? coolBg : tonal));
    drawPowerIcon(c, HDR_POWER.centerX(), HDR_POWER.centerY(), 8.5f, s.powerOn ? coolInk : fgMuted);

    fillPill(c, HDR_THEME, 18f, pressedHit == HIT_THEME ? pressed : tonal);
    drawThemeIcon(c, HDR_THEME.centerX(), HDR_THEME.centerY(), 8.5f, lightMode, fgPrimary, tonal);
  }

  private void drawCabinCard(Canvas c, CieloClimateBar.State s, float tb, int cardBg, int tonal,
      int pressed, int fgPrimary, int fgMuted, int tempAccent, int tempInk) {
    // Soft thermal radial glow behind the Civic cabin
    int glowCol = s.powerOn ? fade(tempAccent, (0.20f + 0.14f * tb) + tempPulse * 0.14f) : 0x00000000;
    paint.setStyle(Paint.Style.FILL);
    paint.setShader(new RadialGradient(CABIN_CX, DIAL_CY, 128f,
        new int[] {glowCol, fade(tempAccent, 0.04f), 0x00000000},
        new float[] {0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
    c.drawRoundRect(CARD_CABIN, 30f, 30f, paint);
    paint.setShader(null);

    // Top-down minimalist 2019 Civic cabin
    int seatTop = blend(0xFF333946, 0xFFD9DFE9, tb);
    int seatBot = blend(0xFF212630, 0xFFC8D0DE, tb);
    int dashTop = blend(0xFF2C323E, 0xFFD0D7E3, tb);
    int dashBot = blend(0xFF1E222B, 0xFFBEC6D4, tb);
    int edgeCol = blend(0x18FFFFFF, 0x18000000, tb);

    // Dashboard
    drawGradRect(c, 48f, 96f, 198f, 118f, 11f, dashTop, dashBot, edgeCol);
    // Steering wheel (LHD driver side)
    strokePaint.setColor(blend(0xFF5A6272, 0xFF8C96A8, tb));
    strokePaint.setStrokeWidth(3.5f);
    tmpRect.set(65f, 120f, 103f, 142f);
    c.drawOval(tmpRect, strokePaint);
    // Center console spine
    drawGradRect(c, 118f, 124f, 128f, 314f, 5f, dashTop, dashBot, edgeCol);
    // Driver & passenger seats
    float[] xs = {84f, 162f};
    for (int i = 0; i < xs.length; i++) {
      float sx = xs[i];
      drawGradRect(c, sx - 28f, 178f, sx + 28f, 250f, 14f, seatTop, seatBot, edgeCol);
      drawGradRect(c, sx - 31f, 236f, sx + 31f, 302f, 16f, seatTop, seatBot, edgeCol);
      drawGradRect(c, sx - 14f, 294f, sx + 14f, 314f, 8f, seatTop, seatBot, edgeCol);
    }
    // Rear bench
    drawGradRect(c, 50f, 336f, 196f, 388f, 16f, seatTop, seatBot, edgeCol);
    drawGradRect(c, 46f, 376f, 200f, 428f, 18f, dashTop, dashBot, edgeCol);
    // Subtle fade at bottom of cabin
    paint.setStyle(Paint.Style.FILL);
    paint.setShader(new LinearGradient(0f, 365f, 0f, 456f, 0x00000000 | (cardBg & 0x00FFFFFF), cardBg, Shader.TileMode.CLAMP));
    c.drawRect(30f, 365f, 216f, 456f, paint);
    paint.setShader(null);

    // Tactile + button above single-zone dial
    paint.setStyle(Paint.Style.FILL);
    paint.setColor(pressedHit == HIT_TEMP_UP ? pressed : blend(0xE8252A34, 0xE8E2E7F0, tb));
    c.drawCircle(CABIN_CX, TEMP_UP_CY, TEMP_BTN_R, paint);
    strokePaint.setColor(edgeCol);
    strokePaint.setStrokeWidth(1.2f);
    c.drawCircle(CABIN_CX, TEMP_UP_CY, TEMP_BTN_R, strokePaint);
    drawText(c, "+", CABIN_CX, TEMP_UP_CY, 25f, fgPrimary, tfMed, Paint.Align.CENTER);

    // Tactile - button below single-zone dial
    paint.setStyle(Paint.Style.FILL);
    paint.setColor(pressedHit == HIT_TEMP_DOWN ? pressed : blend(0xE8252A34, 0xE8E2E7F0, tb));
    c.drawCircle(CABIN_CX, TEMP_DN_CY, TEMP_BTN_R, paint);
    strokePaint.setColor(edgeCol);
    strokePaint.setStrokeWidth(1.2f);
    c.drawCircle(CABIN_CX, TEMP_DN_CY, TEMP_BTN_R, strokePaint);
    drawText(c, "−", CABIN_CX, TEMP_DN_CY, 26f, fgPrimary, tfMed, Paint.Align.CENTER);

    // ONE centered single-zone Temperature Dial
    float dialR = DIAL_R + tempPulse * 3f;
    paint.setStyle(Paint.Style.FILL);
    paint.setColor(blend(0xF212161E, 0xF5FFFFFF, tb));
    c.drawCircle(CABIN_CX, DIAL_CY, dialR, paint);

    // 270° thermal arc track + active progress
    float arcR = dialR - 5f;
    tmpRect.set(CABIN_CX - arcR, DIAL_CY - arcR, CABIN_CX + arcR, DIAL_CY + arcR);
    strokePaint.setStrokeWidth(5.5f);
    strokePaint.setStrokeCap(Paint.Cap.ROUND);
    strokePaint.setColor(blend(0x30FFFFFF, 0x22000000, tb));
    c.drawArc(tmpRect, 135f, 270f, false, strokePaint);

    if (s.powerOn) {
      float frac = clamp((tempEqF(s) - 57f) / 30f, 0.08f, 1f);
      strokePaint.setColor(tempAccent);
      c.drawArc(tmpRect, 135f, 270f * frac, false, strokePaint);
    }

    drawText(c, formatTemp(s), CABIN_CX, DIAL_CY - 3f, 30f, s.powerOn ? fgPrimary : fgMuted, tfBold, Paint.Align.CENTER);
    drawText(c, "CABIN", CABIN_CX, DIAL_CY + 22f, 9.5f, fgMuted, tfBold, Paint.Align.CENTER);
  }

  private void drawAcAndModes(Canvas c, CieloClimateBar.State s, int tonal, int pressed,
      int fgPrimary, int fgMuted, int coolBg, int coolInk, int activeBg, int activeInk, float tb) {
    // Segmented A/C pill with smoothly gliding thumb
    fillPill(c, AC_TRACK, 28f, tonal);
    float halfW = AC_TRACK.width() * 0.5f;
    float thumbL = AC_TRACK.left + 4f + halfW * acAt;
    tmpRect.set(thumbL, AC_TRACK.top + 4f, thumbL + halfW - 8f, AC_TRACK.bottom - 4f);
    int offThumb = blend(0xFF3A4150, 0xFFFFFFFF, tb);
    int thumbCol = s.powerOn ? blend(coolBg, offThumb, acAt) : offThumb;
    fillPill(c, tmpRect, 24f, thumbCol);

    int onTxt = (s.powerOn && acAt < 0.5f) ? blend(coolInk, fgMuted, acAt * 2f) : fgMuted;
    int offTxt = (!s.powerOn || acAt >= 0.5f) ? fgPrimary : fgMuted;
    drawText(c, "A/C On", AC_TRACK.left + halfW * 0.5f, AC_TRACK.centerY(), 19f, onTxt, tfBold, Paint.Align.CENTER);
    drawText(c, "A/C Off", AC_TRACK.left + halfW * 1.5f, AC_TRACK.centerY(), 19f, offTxt, tfBold, Paint.Align.CENTER);

    // 4 circular airflow mode buttons
    for (int i = 0; i < 4; i++) {
      float cx = modeCenterX(i);
      float lit = modeLit[i];
      int circleCol = pressedHit == (HIT_MODE_0 + i) ? pressed : blend(tonal, activeBg, lit);
      paint.setStyle(Paint.Style.FILL);
      paint.setColor(circleCol);
      c.drawCircle(cx, MODE_CY, MODE_R, paint);

      int iconCol = blend(fgMuted, activeInk, lit);
      drawAirflowIcon(c, i, cx, MODE_CY, iconCol);
      drawText(c, MODE_LABELS[i], cx, 258f, 13.5f, blend(fgMuted, fgPrimary, lit), tfMed, Paint.Align.CENTER);
    }
  }

  private void drawFanCard(Canvas c, CieloClimateBar.State s, int tonal, int pressed,
      int fgPrimary, int fgMuted, int warmBg, int warmInk, int activeBg, int activeInk) {
    // Row header: Fan label, Defrost pill, level readout
    drawText(c, "Fan", 266f, 329f, 21f, fgPrimary, tfBold, Paint.Align.LEFT);

    boolean defOn = s.powerOn && s.defrost;
    fillPill(c, DEFROST_PILL, 18f, pressedHit == HIT_DEFROST ? pressed : (defOn ? warmBg : tonal));
    drawDefrostIcon(c, DEFROST_PILL.left + 22f, DEFROST_PILL.centerY(), 9.5f, defOn ? warmInk : fgMuted);
    drawText(c, "Defrost", DEFROST_PILL.left + 64f, DEFROST_PILL.centerY(), 13.5f, defOn ? warmInk : fgMuted, tfMed, Paint.Align.CENTER);

    String lvTxt = (!s.powerOn || s.fan <= 0) ? "Off" : String.valueOf(s.fan);
    drawText(c, lvTxt, 754f, 329f, 21f, s.powerOn ? fgPrimary : fgMuted, tfBold, Paint.Align.RIGHT);

    // Chunky M3 Expressive capsule slider track
    fillPill(c, FAN_TRACK, 33f, tonal);

    // Active filled capsule portion from left
    float minW = 68f;
    float maxW = FAN_TRACK.width();
    float fillW = fanAt <= 0.02f ? 0f : (minW + (maxW - minW) * clamp((fanAt - 1f) / 6f, 0f, 1f));
    if (fanAt > 0.02f && fanAt < 1f) fillW = minW * fanAt;
    if (fillW > 4f) {
      float right = Math.min(FAN_TRACK.right, FAN_TRACK.left + fillW);
      float startR = Math.min(33f, fillW * 0.5f);
      float endR = Math.max(12f, Math.min(33f, 33f - (FAN_TRACK.right - right)));
      tmpRect.set(FAN_TRACK.left, FAN_TRACK.top, right, FAN_TRACK.bottom);
      tmpPath.reset();
      tmpPath.addRoundRect(tmpRect,
          new float[] {startR, startR, endR, endR, endR, endR, startR, startR},
          Path.Direction.CW);
      paint.setStyle(Paint.Style.FILL);
      paint.setColor(activeBg);
      c.drawPath(tmpPath, paint);
    }

    // Rotating 4-blade fan icon nested in left cap
    float fanIconCx = FAN_TRACK.left + 35f;
    float fanIconCy = FAN_TRACK.centerY();
    int bladeCol = fillW >= 36f ? activeInk : fgMuted;
    c.save();
    c.rotate(fanAt * 90f, fanIconCx, fanIconCy);
    drawFanIcon(c, fanIconCx, fanIconCy, 15f, bladeCol);
    c.restore();

    // 7 subtle step dots below the track
    int curFan = s.powerOn ? s.fan : 0;
    for (int i = 1; i <= 7; i++) {
      float frac = (i - 1f) / 6f;
      float dx = FAN_TRACK.left + 34f + (FAN_TRACK.width() - 68f) * frac;
      paint.setStyle(Paint.Style.FILL);
      paint.setColor(i <= curFan ? activeBg : tonal);
      c.drawCircle(dx, 444f, i == curFan ? 4f : 2.8f, paint);
    }
  }

  private void drawAirflowIcon(Canvas c, int modeIdx, float cx, float cy, int color) {
    // Seated occupant (clean vector silhouette)
    float px = cx + 8f;
    paint.setStyle(Paint.Style.FILL);
    paint.setColor(color);
    c.drawCircle(px + 2f, cy - 11f, 4.2f, paint);

    strokePaint.setColor(color);
    strokePaint.setStrokeWidth(3.2f);
    strokePaint.setStrokeCap(Paint.Cap.ROUND);
    strokePaint.setStrokeJoin(Paint.Join.ROUND);
    tmpPath.reset();
    tmpPath.moveTo(px + 5f, cy - 3f);
    tmpPath.lineTo(px + 2f, cy + 7f);
    tmpPath.lineTo(px - 6f, cy + 7f);
    tmpPath.lineTo(px - 8f, cy + 16f);
    c.drawPath(tmpPath, strokePaint);

    // Airflow arrows depending on mode (0=Face, 1=Face&Feet, 2=Feet, 3=Feet&Defrost)
    strokePaint.setStrokeWidth(2.4f);
    if (modeIdx == 0 || modeIdx == 1) {
      drawArrowRight(c, cx - 18f, cy - 6f, cx - 4f, cy - 6f, color);
    }
    if (modeIdx == 1 || modeIdx == 2 || modeIdx == 3) {
      drawArrowRight(c, cx - 18f, cy + 11f, cx - 6f, cy + 16f, color);
    }
    if (modeIdx == 3) {
      // Windshield defrost icon + upward wavy arrow
      strokePaint.setStrokeWidth(2f);
      tmpPath.reset();
      tmpPath.moveTo(cx - 19f, cy - 6f);
      tmpPath.lineTo(cx - 15f, cy - 16f);
      tmpPath.lineTo(cx - 5f, cy - 16f);
      tmpPath.lineTo(cx - 3f, cy - 6f);
      c.drawPath(tmpPath, strokePaint);
      drawArrowUp(c, cx - 11f, cy - 2f, cx - 11f, cy - 12f, color);
    }
  }

  private void drawArrowRight(Canvas c, float x1, float y1, float x2, float y2, int color) {
    strokePaint.setColor(color);
    strokePaint.setStrokeWidth(2.3f);
    c.drawLine(x1, y1, x2, y2, strokePaint);
    double ang = Math.atan2(y2 - y1, x2 - x1);
    float hs = 5f;
    c.drawLine(x2, y2, x2 - (float) Math.cos(ang - 0.65) * hs, y2 - (float) Math.sin(ang - 0.65) * hs, strokePaint);
    c.drawLine(x2, y2, x2 - (float) Math.cos(ang + 0.65) * hs, y2 - (float) Math.sin(ang + 0.65) * hs, strokePaint);
  }

  private void drawArrowUp(Canvas c, float x1, float y1, float x2, float y2, int color) {
    strokePaint.setColor(color);
    strokePaint.setStrokeWidth(2f);
    c.drawLine(x1, y1, x2, y2, strokePaint);
    c.drawLine(x2, y2, x2 - 3.5f, y2 + 3.5f, strokePaint);
    c.drawLine(x2, y2, x2 + 3.5f, y2 + 3.5f, strokePaint);
  }

  private void drawFanIcon(Canvas c, float cx, float cy, float r, int color) {
    paint.setStyle(Paint.Style.FILL);
    paint.setColor(color);
    for (int i = 0; i < 4; i++) {
      c.save();
      c.rotate(i * 90f + 20f, cx, cy);
      tmpRect.set(cx - r * 0.28f, cy - r, cx + r * 0.28f, cy - r * 0.14f);
      c.drawRoundRect(tmpRect, r * 0.28f, r * 0.28f, paint);
      c.restore();
    }
    c.drawCircle(cx, cy, r * 0.22f, paint);
  }

  private void drawDefrostIcon(Canvas c, float cx, float cy, float r, int color) {
    strokePaint.setColor(color);
    strokePaint.setStrokeWidth(1.9f);
    tmpPath.reset();
    tmpPath.moveTo(cx - r * 0.72f, cy + r * 0.42f);
    tmpPath.lineTo(cx - r * 0.96f, cy - r * 0.34f);
    tmpPath.quadTo(cx, cy - r * 0.62f, cx + r * 0.96f, cy - r * 0.34f);
    tmpPath.lineTo(cx + r * 0.72f, cy + r * 0.42f);
    tmpPath.quadTo(cx, cy + r * 0.20f, cx - r * 0.72f, cy + r * 0.42f);
    c.drawPath(tmpPath, strokePaint);
    for (int i = -1; i <= 1; i++) {
      float wx = cx + i * r * 0.38f;
      c.drawLine(wx, cy + r * 0.62f, wx + r * 0.08f, cy - r * 0.06f, strokePaint);
    }
  }

  private void drawPowerIcon(Canvas c, float cx, float cy, float r, int color) {
    strokePaint.setColor(color);
    strokePaint.setStrokeWidth(2.1f);
    tmpRect.set(cx - r, cy - r, cx + r, cy + r);
    c.drawArc(tmpRect, -55f, 290f, false, strokePaint);
    c.drawLine(cx, cy - r * 1.12f, cx, cy - r * 0.12f, strokePaint);
  }

  private void drawThemeIcon(Canvas c, float cx, float cy, float r, boolean isLight, int color, int cutoutColor) {
    paint.setStyle(Paint.Style.FILL);
    if (isLight) {
      paint.setColor(color);
      c.drawCircle(cx, cy, r * 0.54f, paint);
      strokePaint.setColor(color);
      strokePaint.setStrokeWidth(1.7f);
      for (int i = 0; i < 8; i++) {
        double a = i * Math.PI / 4.0;
        c.drawLine(cx + (float) (Math.cos(a) * r * 0.82f), cy + (float) (Math.sin(a) * r * 0.82f),
                   cx + (float) (Math.cos(a) * r * 1.14f), cy + (float) (Math.sin(a) * r * 1.14f), strokePaint);
      }
    } else {
      paint.setColor(color);
      c.drawCircle(cx, cy, r * 0.82f, paint);
      paint.setColor(cutoutColor);
      c.drawCircle(cx + r * 0.36f, cy - r * 0.22f, r * 0.68f, paint);
    }
  }

  private void drawCard(Canvas c, RectF r, float rad, int fillCol, int edgeCol) {
    fillPill(c, r, rad, fillCol);
    strokePill(c, r, rad, 1f, edgeCol);
  }

  private void drawGradRect(Canvas c, float l, float t, float r, float b, float rad, int from, int to, int edge) {
    tmpRect.set(l, t, r, b);
    paint.setStyle(Paint.Style.FILL);
    paint.setShader(new LinearGradient(0f, t, 0f, b, from, to, Shader.TileMode.CLAMP));
    c.drawRoundRect(tmpRect, rad, rad, paint);
    paint.setShader(null);
    strokePill(c, tmpRect, rad, 1f, edge);
  }

  private void fillPill(Canvas c, RectF r, float rad, int col) {
    paint.setStyle(Paint.Style.FILL);
    paint.setColor(col);
    c.drawRoundRect(r, rad, rad, paint);
  }

  private void strokePill(Canvas c, RectF r, float rad, float width, int col) {
    tmpRect.set(r.left + width * 0.5f, r.top + width * 0.5f, r.right - width * 0.5f, r.bottom - width * 0.5f);
    strokePaint.setStrokeWidth(width);
    strokePaint.setColor(col);
    c.drawRoundRect(tmpRect, Math.max(0f, rad - width * 0.5f), Math.max(0f, rad - width * 0.5f), strokePaint);
  }

  private void drawText(Canvas c, String s, float x, float cy, float size, int color, Typeface tf, Paint.Align align) {
    textPaint.setTypeface(tf);
    textPaint.setTextSize(size);
    textPaint.setTextAlign(align);
    textPaint.setColor(color);
    Paint.FontMetrics fm = textPaint.getFontMetrics();
    c.drawText(s, x, cy - (fm.ascent + fm.descent) * 0.5f, textPaint);
  }

  private static int fade(int argb, float alpha) {
    int a = Math.round(((argb >>> 24) & 0xFF) * clamp(alpha, 0f, 1f));
    return (a << 24) | (argb & 0x00FFFFFF);
  }
}
