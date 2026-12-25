package com.starpilot.aaroad;

import java.util.ArrayList;
import java.util.List;

// Standalone host JVM assert tests for TouchSmooth.Smoother
// (ported from JamesL787's rg.wcp.TouchSmootherTest + cancel/overflow edge cases).
public class TouchSmoothTest {
  private static void check(boolean cond, String msg) {
    if (!cond) throw new AssertionError("FAIL: " + msg);
  }

  private static TouchSmooth.Sample s1(long t, int action, float x, float y) {
    return new TouchSmooth.Sample(t, action, 1, new int[] {0}, new float[] {x}, new float[] {y}, 0, 0);
  }

  private static void dragIsReplayedEvenlyAndEndsWithTheLift() {
    final List<TouchSmooth.Sample> out = new ArrayList<TouchSmooth.Sample>();
    TouchSmooth.Smoother s = new TouchSmooth.Smoother(new TouchSmooth.Sink() {
      @Override
      public void emit(TouchSmooth.Sample sample, long emitTimeMs) {
        out.add(sample);
      }
    });
    // Bursty 40 ms samples delivered all at once (matches MY16ADA uinput4lvds).
    s.add(s1(0, TouchSmooth.ACTION_DOWN, 0f, 100f));
    s.add(s1(40, TouchSmooth.ACTION_MOVE, 40f, 100f));
    s.add(s1(80, TouchSmooth.ACTION_MOVE, 80f, 100f));
    s.add(s1(120, TouchSmooth.ACTION_UP, 100f, 100f));
    check(s.delayMs() == 40L, "median gap delay should be 40ms, got " + s.delayMs());
    for (long now = 0L; now <= 220L; now += 16L) {
      s.tick(now);
    }
    check(!out.isEmpty(), "must emit samples");
    check(out.get(0).actionMasked() == TouchSmooth.ACTION_DOWN, "first must be DOWN");
    check(Math.abs(out.get(0).xs[0] - 0f) < 1e-4f, "DOWN x preserved");

    List<Float> moveXs = new ArrayList<Float>();
    for (TouchSmooth.Sample sm : out) {
      if (sm.actionMasked() == TouchSmooth.ACTION_MOVE) moveXs.add(sm.xs[0]);
    }
    check(moveXs.size() >= 4, "intermediate points interpolated: " + moveXs);
    for (int i = 1; i < moveXs.size(); i++) {
      check(moveXs.get(i) > moveXs.get(i - 1), "positions strictly increase: " + moveXs);
    }
    TouchSmooth.Sample last = out.get(out.size() - 1);
    check(last.actionMasked() == TouchSmooth.ACTION_UP, "last must be UP");
    check(Math.abs(last.xs[0] - 100f) < 1e-4f, "UP x preserved");
    check(!s.busy(), "not busy after UP");
  }

  private static void quickTapKeepsPressAndLift() {
    final List<Integer> actions = new ArrayList<Integer>();
    TouchSmooth.Smoother s = new TouchSmooth.Smoother(new TouchSmooth.Sink() {
      @Override
      public void emit(TouchSmooth.Sample sample, long emitTimeMs) {
        actions.add(sample.actionMasked());
      }
    });
    s.add(s1(1000, TouchSmooth.ACTION_DOWN, 300f, 200f));
    s.add(s1(1060, TouchSmooth.ACTION_UP, 300f, 200f));
    for (long now = 1000L; now <= 1200L; now += 16L) {
      s.tick(now);
    }
    check(actions.size() == 2
        && actions.get(0) == TouchSmooth.ACTION_DOWN
        && actions.get(1) == TouchSmooth.ACTION_UP,
        "quick tap emits exact DOWN, UP: " + actions);
    check(!s.busy(), "not busy after tap");
  }

  private static void secondFingerIsNotInterpolatedAcross() {
    final List<Integer> counts = new ArrayList<Integer>();
    TouchSmooth.Smoother s = new TouchSmooth.Smoother(new TouchSmooth.Sink() {
      @Override
      public void emit(TouchSmooth.Sample sample, long emitTimeMs) {
        counts.add(sample.pointerCount);
      }
    });
    s.add(s1(0, TouchSmooth.ACTION_DOWN, 20f, 50f));
    s.add(new TouchSmooth.Sample(
        30, TouchSmooth.ACTION_POINTER_DOWN | (1 << 8), 2,
        new int[] {0, 1}, new float[] {20f, 60f}, new float[] {50f, 50f}, 0, 0));
    for (long now = 0L; now <= 120L; now += 16L) {
      s.tick(now);
    }
    check(counts.size() == 2 && counts.get(0) == 1 && counts.get(1) == 2,
        "pointer count change not interpolated across: " + counts);
  }

  private static void cancelClearsAndStopsBusy() {
    final List<Integer> actions = new ArrayList<Integer>();
    TouchSmooth.Smoother s = new TouchSmooth.Smoother(new TouchSmooth.Sink() {
      @Override
      public void emit(TouchSmooth.Sample sample, long emitTimeMs) {
        actions.add(sample.actionMasked());
      }
    });
    s.add(s1(0, TouchSmooth.ACTION_DOWN, 10f, 10f));
    s.add(s1(30, TouchSmooth.ACTION_MOVE, 20f, 10f));
    s.add(s1(60, TouchSmooth.ACTION_CANCEL, 20f, 10f));
    for (long now = 0L; now <= 160L; now += 16L) {
      s.tick(now);
    }
    check(!actions.isEmpty() && actions.get(0) == TouchSmooth.ACTION_DOWN, "DOWN first");
    check(actions.get(actions.size() - 1) == TouchSmooth.ACTION_CANCEL, "CANCEL last: " + actions);
    check(!s.busy(), "not busy after CANCEL");
  }

  private static void queueOverflowPreservesLift() {
    final List<Integer> actions = new ArrayList<Integer>();
    TouchSmooth.Smoother s = new TouchSmooth.Smoother(new TouchSmooth.Sink() {
      @Override
      public void emit(TouchSmooth.Sample sample, long emitTimeMs) {
        actions.add(sample.actionMasked());
      }
    });
    s.add(s1(0, TouchSmooth.ACTION_DOWN, 0f, 0f));
    for (int i = 1; i <= 50; i++) {
      s.add(s1(i * 10L, TouchSmooth.ACTION_MOVE, i * 2f, 0f));
    }
    s.add(s1(510L, TouchSmooth.ACTION_UP, 100f, 0f));
    for (long now = 510L; now <= 650L; now += 16L) {
      s.tick(now);
    }
    check(actions.contains(TouchSmooth.ACTION_DOWN), "DOWN preserved on overflow");
    check(actions.get(actions.size() - 1) == TouchSmooth.ACTION_UP, "UP preserved on overflow: " + actions);
    check(!s.busy(), "not busy after overflow UP");
  }

  public static void main(String[] args) {
    dragIsReplayedEvenlyAndEndsWithTheLift();
    quickTapKeepsPressAndLift();
    secondFingerIsNotInterpolatedAcross();
    cancelClearsAndStopsBusy();
    queueOverflowPreservesLift();
    System.out.println("TouchSmoothTest: ALL PASSED");
  }
}
