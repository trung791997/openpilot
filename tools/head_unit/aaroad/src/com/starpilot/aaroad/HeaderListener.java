package com.starpilot.aaroad;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.lang.reflect.Method;

// Listens for MY16ADA header.UPDATE broadcasts and reports deduplicated temp/fan/volume changes.
// Adapted from chriswang2024/crv-custom-dash HeaderListener for API 17+ (including API 33+ export flag).
final class HeaderListener {
  interface Listener {
    void onTemps(String passenger, String driver, boolean passengerChanged, boolean driverChanged);
    void onFan(int level);
    void onVolume(int level);
  }

  private static final long DUPLICATE_MS = 600L;
  private static final long ADOPT_MS = 800L;
  private static final int RECEIVER_EXPORTED = 2;

  private final Context context;
  private final Listener listener;
  private final Handler main = new Handler(Looper.getMainLooper());
  private boolean listening;
  private String knownPassenger;
  private String knownDriver;
  private String latestPassenger;
  private String latestDriver;
  private int lastFan = -1;
  private int lastVolume = -1;
  private long lastTempsAt;
  private long lastFanAt;
  private long lastVolumeAt;

  private final Runnable adopt = new Runnable() {
    @Override
    public void run() {
      knownPassenger = latestPassenger;
      knownDriver = latestDriver;
    }
  };

  private final BroadcastReceiver receiver = new BroadcastReceiver() {
    @Override
    public void onReceive(Context unused, Intent intent) {
      if (intent == null || !HeaderEvent.ACTION.equals(intent.getAction())) return;
      final HeaderEvent event = HeaderEvent.parse(
          intent.getIntArrayExtra(HeaderEvent.EXTRA_FUNCTION),
          intent.getStringArrayExtra(HeaderEvent.EXTRA_PARTS));
      if (event == null) return;
      if (Looper.myLooper() == Looper.getMainLooper()) {
        handle(event);
      } else {
        main.post(new Runnable() {
          @Override
          public void run() {
            handle(event);
          }
        });
      }
    }
  };

  HeaderListener(Context context, Listener listener) {
    this.context = context.getApplicationContext();
    this.listener = listener;
  }

  String passenger() { return latestPassenger; }
  String driver() { return latestDriver; }

  void start() {
    if (listening) return;
    IntentFilter filter = new IntentFilter(HeaderEvent.ACTION);
    try {
      if (Build.VERSION.SDK_INT >= 33) {
        try {
          Method m = Context.class.getMethod("registerReceiver",
              BroadcastReceiver.class, IntentFilter.class, int.class);
          m.invoke(context, receiver, filter, RECEIVER_EXPORTED);
        } catch (Throwable ignored) {
          context.registerReceiver(receiver, filter);
        }
      } else {
        context.registerReceiver(receiver, filter);
      }
      listening = true;
    } catch (Throwable t) {
      Xlog.log("aaroad: header listener register failed: " + t);
    }
  }

  void stop() {
    if (!listening) return;
    listening = false;
    main.removeCallbacks(adopt);
    try {
      context.unregisterReceiver(receiver);
    } catch (IllegalArgumentException ignored) {
    }
  }

  private void handle(HeaderEvent event) {
    long now = SystemClock.uptimeMillis();
    if (event.kind == HeaderEvent.FAN) {
      if (event.level == lastFan && now - lastFanAt < DUPLICATE_MS) return;
      lastFan = event.level;
      lastFanAt = now;
      if (listener != null) listener.onFan(event.level);
      return;
    }
    if (event.kind == HeaderEvent.VOLUME) {
      if (event.level == lastVolume && now - lastVolumeAt < DUPLICATE_MS) return;
      lastVolume = event.level;
      lastVolumeAt = now;
      if (listener != null) listener.onVolume(event.level);
      return;
    }
    if (event.kind == HeaderEvent.TEMPS) {
      latestPassenger = event.passenger;
      latestDriver = event.driver;
      if (!event.interrupt) {
        if (knownPassenger == null || knownDriver == null) {
          knownPassenger = event.passenger;
          knownDriver = event.driver;
        } else {
          main.removeCallbacks(adopt);
          main.postDelayed(adopt, ADOPT_MS);
        }
        return;
      }
      main.removeCallbacks(adopt);
      boolean pChanged = !event.passenger.equals(knownPassenger);
      boolean dChanged = !event.driver.equals(knownDriver);
      boolean sameAsLast = event.passenger.equals(knownPassenger) && event.driver.equals(knownDriver);
      knownPassenger = event.passenger;
      knownDriver = event.driver;
      if (!pChanged && !dChanged) {
        // Still report an interrupt when baseline wasn't established yet, avoiding rapid burst dupes.
        if (sameAsLast && now - lastTempsAt < DUPLICATE_MS) return;
        pChanged = true;
        dChanged = true;
      } else if (now - lastTempsAt < DUPLICATE_MS && sameAsLast) {
        return;
      }
      lastTempsAt = now;
      if (listener != null) listener.onTemps(event.passenger, event.driver, pChanged, dChanged);
    }
  }
}
