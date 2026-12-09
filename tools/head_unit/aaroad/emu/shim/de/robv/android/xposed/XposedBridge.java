package de.robv.android.xposed;

// Emulator shim: the only XposedBridge calls the app makes outside its hook classes are log(String)/log(Throwable)
// (Xlog). The real jar's class needs the Xposed runtime; this one writes to logcat under the tag "Xposed".
public final class XposedBridge {
  public static void log(String text) {
    android.util.Log.i("Xposed", text);
  }

  public static void log(Throwable t) {
    android.util.Log.i("Xposed", android.util.Log.getStackTraceString(t));
  }

  private XposedBridge() {}
}
