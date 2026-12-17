package com.starpilot.waatablet;

import android.os.Handler;
import android.os.Looper;
import java.util.ArrayList;
import java.util.List;

// Logs to logcat (tag WaaTablet) and to a static listener (the Activity's TextView).
final class Log {
  static final String TAG = "WaaTablet";

  interface Listener { void onLine(String line); }

  private static final List<String> BUF = new ArrayList<String>();
  private static final Handler MAIN = new Handler(Looper.getMainLooper());
  private static volatile Listener listener;

  static void i(String msg) {
    android.util.Log.i(TAG, msg);
    emit(msg);
  }

  static void e(String msg, Throwable t) {
    android.util.Log.e(TAG, msg, t);
    emit("ERROR " + msg + (t == null ? "" : ": " + t));
  }

  private static void emit(final String msg) {
    final String line = new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
        .format(new java.util.Date()) + " " + msg;
    synchronized (BUF) {
      BUF.add(line);
      if (BUF.size() > 500) BUF.remove(0);
    }
    final Listener l = listener;
    if (l != null) MAIN.post(new Runnable() { public void run() { l.onLine(line); } });
  }

  static void setListener(Listener l) {
    listener = l;
    if (l != null) {
      List<String> copy;
      synchronized (BUF) { copy = new ArrayList<String>(BUF); }
      for (String s : copy) l.onLine(s);
    }
  }

  private Log() {}
}
