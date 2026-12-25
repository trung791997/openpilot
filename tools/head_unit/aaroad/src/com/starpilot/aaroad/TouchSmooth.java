package com.starpilot.aaroad;

import android.app.Activity;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.InputDevice;
import android.view.MotionEvent;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import java.io.File;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

// Adaptive MY16ADA touch input smoother ported from JamesL787's rg.wcp.TouchSmoother
// (honda_headunit/clarity/wcp/headunitwireless-clarity.patch).
//
// The MY16ADA LVDS touchscreen (uinput4lvds) reports ~20-30 samples/sec in bursts. Android's
// default dispatch batches those points inside ACTION_MOVE history and drops intermediate
// positions on many views / ProjectionRenderer. Here every sample (including historical points)
// is queued with its own eventTime and replayed smoothly interpolated on each 60 Hz Choreographer
// VSYNC tick at (now - medianGapDelay), clamped to 20..60 ms. Presses, lifts, cancels, and
// multi-touch pointer-count changes are always delivered verbatim, never interpolated across.
//
// Kill switches: /data/local/tmp/waa_no_touchsmooth or /data/local/tmp/waa_no_uiboost
final class TouchSmooth {
  private static final String KILL_FILE = "/data/local/tmp/waa_no_touchsmooth";
  private static final String UI_KILL_FILE = "/data/local/tmp/waa_no_uiboost";

  private static final Set<String> TARGET_PKGS = new HashSet<String>(Arrays.asList(
      "com.mitsubishielectric.ada.app.dalauncher",
      "com.mitsubishielectric.ada.app.dasettings",
      "com.android.settings",
      "com.mitsubishielectric.ada.app.avplayer",
      "com.mitsubishielectric.ada.app.androidauto",
      "com.starpilot.waabridge",
      "com.starpilot.dolbycielo"
  ));

  // Pure Java MotionEvent action constants (keeps Smoother testable on host JVM without Android).
  static final int ACTION_MASK = 0xff;
  static final int ACTION_DOWN = 0;
  static final int ACTION_UP = 1;
  static final int ACTION_MOVE = 2;
  static final int ACTION_CANCEL = 3;
  static final int ACTION_POINTER_DOWN = 5;
  static final int ACTION_POINTER_UP = 6;

  static final class Sample {
    final long t;
    final int action;
    final int pointerCount;
    final int[] ids;
    final float[] xs;
    final float[] ys;
    final int metaState;
    final int source;

    Sample(long t, int action, int pointerCount, int[] ids, float[] xs, float[] ys,
        int metaState, int source) {
      this.t = t;
      this.action = action;
      this.pointerCount = pointerCount;
      this.ids = ids;
      this.xs = xs;
      this.ys = ys;
      this.metaState = metaState;
      this.source = source;
    }

    int actionMasked() {
      return action & ACTION_MASK;
    }

    boolean isDiscrete() {
      return actionMasked() != ACTION_MOVE;
    }

    boolean hasActivePointer() {
      int m = actionMasked();
      return m != ACTION_UP && m != ACTION_CANCEL;
    }
  }

  interface Sink {
    void emit(Sample s, long emitTimeMs);
  }

  static final class Smoother {
    static final long DEFAULT_DELAY = 35L;
    static final long MIN_DELAY = 20L;
    static final long MAX_DELAY = 60L;
    static final long GAP_LIMIT = 200L;
    static final int GAP_WINDOW = 8;
    static final int QUEUE_LIMIT = 40;

    private final Sink sink;
    private final ArrayDeque<Sample> queue = new ArrayDeque<Sample>();
    private final ArrayDeque<Long> gaps = new ArrayDeque<Long>();
    private long lastIn = Long.MIN_VALUE;
    private Sample base;
    private Sample lastEmitted;

    Smoother(Sink sink) {
      this.sink = sink;
    }

    long delayMs() {
      if (gaps.isEmpty()) return DEFAULT_DELAY;
      long[] arr = new long[gaps.size()];
      int i = 0;
      for (Long g : gaps) arr[i++] = g.longValue();
      Arrays.sort(arr);
      long med = arr[arr.length / 2];
      if (med < MIN_DELAY) return MIN_DELAY;
      if (med > MAX_DELAY) return MAX_DELAY;
      return med;
    }

    void add(Sample s) {
      if (s == null) return;
      if (s.actionMasked() != ACTION_DOWN && lastIn != Long.MIN_VALUE && s.t < lastIn) return;
      if (s.actionMasked() != ACTION_DOWN && lastIn != Long.MIN_VALUE) {
        long g = s.t - lastIn;
        if (g >= 1L && g <= GAP_LIMIT) {
          gaps.addLast(g);
          while (gaps.size() > GAP_WINDOW) gaps.removeFirst();
        }
      }
      lastIn = s.t;
      queue.addLast(s);
      while (queue.size() > QUEUE_LIMIT) {
        Sample old = queue.removeFirst();
        if (old.isDiscrete()) {
          emitIfChanged(old, old.t, true);
        }
        base = old;
      }
    }

    boolean hasPending() {
      return !queue.isEmpty();
    }

    boolean busy() {
      return !queue.isEmpty() || (base != null && base.hasActivePointer());
    }

    void tick(long now) {
      long target = now - delayMs();
      while (!queue.isEmpty() && queue.peekFirst().t <= target) {
        Sample s = queue.removeFirst();
        if (s.isDiscrete()) {
          emitIfChanged(s, now, true);
        }
        base = s;
      }
      if (base == null || !base.hasActivePointer()) return;
      Sample next = queue.peekFirst();
      if (next != null && next.actionMasked() == ACTION_MOVE
          && samePointers(base, next) && next.t > base.t) {
        double f = (double) (target - base.t) / (double) (next.t - base.t);
        if (f < 0.0) f = 0.0;
        if (f > 1.0) f = 1.0;
        int n = base.pointerCount;
        int[] ids = new int[n];
        float[] xs = new float[n];
        float[] ys = new float[n];
        for (int i = 0; i < n; i++) {
          ids[i] = base.ids[i];
          xs[i] = (float) (base.xs[i] + (next.xs[i] - base.xs[i]) * f);
          ys[i] = (float) (base.ys[i] + (next.ys[i] - base.ys[i]) * f);
        }
        Sample interp = new Sample(target, ACTION_MOVE, n, ids, xs, ys,
            base.metaState, base.source);
        emitIfChanged(interp, now, false);
      } else if (base.actionMasked() == ACTION_MOVE) {
        emitIfChanged(base, now, false);
      }
    }

    void clear() {
      queue.clear();
      base = null;
      lastEmitted = null;
      lastIn = Long.MIN_VALUE;
    }

    private void emitIfChanged(Sample s, long now, boolean force) {
      if (!force && lastEmitted != null && sameMoveCoords(lastEmitted, s)) return;
      if (s.hasActivePointer()) {
        lastEmitted = s;
      } else {
        lastEmitted = null;
        base = null;
      }
      sink.emit(s, now);
    }

    private static boolean samePointers(Sample a, Sample b) {
      if (a.pointerCount != b.pointerCount) return false;
      for (int i = 0; i < a.pointerCount; i++) {
        if (a.ids[i] != b.ids[i]) return false;
      }
      return true;
    }

    private static boolean sameMoveCoords(Sample a, Sample b) {
      if (a.actionMasked() != ACTION_MOVE || b.actionMasked() != ACTION_MOVE) return false;
      if (!samePointers(a, b)) return false;
      for (int i = 0; i < a.pointerCount; i++) {
        if (Math.abs(a.xs[i] - b.xs[i]) > 1e-4f || Math.abs(a.ys[i] - b.ys[i]) > 1e-4f) {
          return false;
        }
      }
      return true;
    }
  }

  // Android UI-thread driver state (one per hooked process; accessed solely on main Looper).
  private static boolean installed;
  private static boolean dispatching;
  private static boolean scheduled;
  private static Activity activeActivity;
  private static long gestureDownTime;
  private static Smoother smoother;
  private static Choreographer.FrameCallback frameCb;

  private static final MotionEvent.PointerProperties[] PROPS_2 = new MotionEvent.PointerProperties[] {
      new MotionEvent.PointerProperties(), new MotionEvent.PointerProperties()
  };
  private static final MotionEvent.PointerCoords[] COORDS_2 = new MotionEvent.PointerCoords[] {
      new MotionEvent.PointerCoords(), new MotionEvent.PointerCoords()
  };
  private static final MotionEvent.PointerProperties[] PROPS_1 = new MotionEvent.PointerProperties[] {
      PROPS_2[0]
  };
  private static final MotionEvent.PointerCoords[] COORDS_1 = new MotionEvent.PointerCoords[] {
      COORDS_2[0]
  };

  private static boolean isSupportedAction(int masked) {
    return masked == ACTION_DOWN || masked == ACTION_MOVE || masked == ACTION_UP
        || masked == ACTION_CANCEL || masked == ACTION_POINTER_DOWN || masked == ACTION_POINTER_UP;
  }

  private static Sample sampleFromCurrent(MotionEvent ev) {
    int n = ev.getPointerCount();
    int[] ids = new int[n];
    float[] xs = new float[n];
    float[] ys = new float[n];
    for (int i = 0; i < n; i++) {
      ids[i] = ev.getPointerId(i);
      xs[i] = ev.getX(i);
      ys[i] = ev.getY(i);
    }
    return new Sample(ev.getEventTime(), ev.getAction(), n, ids, xs, ys,
        ev.getMetaState(), ev.getSource());
  }

  private static Sample sampleFromHistory(MotionEvent ev, int hi) {
    int n = ev.getPointerCount();
    int[] ids = new int[n];
    float[] xs = new float[n];
    float[] ys = new float[n];
    for (int i = 0; i < n; i++) {
      ids[i] = ev.getPointerId(i);
      xs[i] = ev.getHistoricalX(i, hi);
      ys[i] = ev.getHistoricalY(i, hi);
    }
    return new Sample(ev.getHistoricalEventTime(hi), ACTION_MOVE, n, ids, xs, ys,
        ev.getMetaState(), ev.getSource());
  }

  private static void dispatchSample(Sample s, long emitTimeMs) {
    Activity act = activeActivity;
    if (act == null || act.isFinishing()) return;
    if (s.actionMasked() == ACTION_DOWN) {
      gestureDownTime = emitTimeMs;
    } else if (emitTimeMs < gestureDownTime) {
      emitTimeMs = gestureDownTime;
    }
    MotionEvent.PointerProperties[] props = s.pointerCount == 1 ? PROPS_1 : PROPS_2;
    MotionEvent.PointerCoords[] coords = s.pointerCount == 1 ? COORDS_1 : COORDS_2;
    for (int i = 0; i < s.pointerCount; i++) {
      props[i].clear();
      props[i].id = s.ids[i];
      props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
      coords[i].clear();
      coords[i].x = s.xs[i];
      coords[i].y = s.ys[i];
      coords[i].pressure = 1.0f;
      coords[i].size = 1.0f;
    }
    MotionEvent synth = MotionEvent.obtain(
        gestureDownTime, emitTimeMs, s.action, s.pointerCount, props, coords,
        s.metaState, 0, 1.0f, 1.0f, 0, 0, s.source, 0);
    dispatching = true;
    try {
      act.dispatchTouchEvent(synth);
    } finally {
      dispatching = false;
      synth.recycle();
    }
  }

  private static void ensureScheduled() {
    if (scheduled || frameCb == null) return;
    scheduled = true;
    Choreographer.getInstance().postFrameCallback(frameCb);
  }

  private static void cancelSchedule() {
    if (!scheduled || frameCb == null) return;
    scheduled = false;
    Choreographer.getInstance().removeFrameCallback(frameCb);
  }

  static synchronized void install(String pkg, ClassLoader cl) {
    if (installed || !TARGET_PKGS.contains(pkg)) return;
    if (new File(KILL_FILE).exists() || new File(UI_KILL_FILE).exists()) return;
    installed = true;

    smoother = new Smoother(new Sink() {
      @Override
      public void emit(Sample s, long emitTimeMs) {
        dispatchSample(s, emitTimeMs);
      }
    });
    frameCb = new Choreographer.FrameCallback() {
      @Override
      public void doFrame(long frameTimeNanos) {
        scheduled = false;
        Activity act = activeActivity;
        if (act == null || act.isFinishing()) {
          smoother.clear();
          return;
        }
        smoother.tick(SystemClock.uptimeMillis());
        if (smoother.hasPending()) {
          ensureScheduled();
        }
      }
    };

    try {
      XposedHelpers.findAndHookMethod(Activity.class, "dispatchTouchEvent", MotionEvent.class,
          new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
              if (dispatching) return;
              MotionEvent ev = (MotionEvent) param.args[0];
              if (ev == null) return;
              if ((ev.getSource() & InputDevice.SOURCE_CLASS_POINTER) == 0) return;
              int n = ev.getPointerCount();
              int masked = ev.getActionMasked();
              if (n < 1 || n > 2 || !isSupportedAction(masked)) {
                cancelSchedule();
                smoother.clear();
                return;
              }
              Activity act = (Activity) param.thisObject;
              if (activeActivity != act) {
                cancelSchedule();
                smoother.clear();
                activeActivity = act;
              }
              if (masked == ACTION_MOVE) {
                int h = ev.getHistorySize();
                for (int hi = 0; hi < h; hi++) {
                  smoother.add(sampleFromHistory(ev, hi));
                }
              }
              smoother.add(sampleFromCurrent(ev));
              param.setResult(Boolean.TRUE);
              // Drain immediately on ACTION_DOWN / ACTION_UP / ACTION_CANCEL if delay already passed,
              // and ensure VSYNC drives any remaining interpolated samples.
              smoother.tick(SystemClock.uptimeMillis());
              if (smoother.hasPending()) {
                ensureScheduled();
              }
            }
          });

      XposedHelpers.findAndHookMethod(Activity.class, "onPause", new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
          if (param.thisObject == activeActivity) {
            cancelSchedule();
            smoother.clear();
            activeActivity = null;
          }
        }
      });

      Xlog.log("aaroad: touchsmooth hooked " + pkg
          + " (MY16ADA burst smoother, 60Hz vsync, 20-60ms adaptive delay)");
    } catch (Throwable t) {
      Xlog.log("aaroad: touchsmooth hook failed (" + pkg + "): " + t);
    }
  }

  private TouchSmooth() {}
}
