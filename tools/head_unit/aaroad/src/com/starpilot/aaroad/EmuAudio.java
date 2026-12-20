package com.starpilot.aaroad;

import android.media.AudioTrack;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

// EMULATOR ONLY. The 4.2.2 emulator image (hu17) has no audio driver, so AudioTrack.getMinBufferSize() returns an error
// code, the stock AA app passes it to new AudioTrack() and dies with "Invalid audio buffer size" (AckReceptionThread,
// AudioPlayer.createAudioTrack). Installs nothing unless ro.kernel.qemu=1, which the real head unit never sets.
// On the emulator: a non-positive min buffer becomes 4096, and calls on an uninitialized track (no output device)
// become no-ops; write() pretends the samples were played (sleeps ~10 ms so the feeder does not spin).
final class EmuAudio {
  private static final String PKG = "com.mitsubishielectric.ada.app.androidauto";
  private static boolean installed;

  static synchronized void install(String pkg) {
    if (installed || !PKG.equals(pkg) || !isEmulator()) return;
    installed = true;
    XposedHelpers.findAndHookMethod(AudioTrack.class, "getMinBufferSize", int.class, int.class, int.class,
        new XC_MethodHook() {
          @Override protected void afterHookedMethod(MethodHookParam p) {
            Object r = p.getResult();
            if (r instanceof Integer && (Integer) r <= 0) p.setResult(4096);
          }
        });
    XC_MethodHook noop = new XC_MethodHook() {
      @Override protected void beforeHookedMethod(MethodHookParam p) {
        if (!(p.thisObject instanceof AudioTrack)) return;
        if (((AudioTrack) p.thisObject).getState() == AudioTrack.STATE_INITIALIZED) return;
        String n = p.method.getName();
        if ("write".equals(n)) {
          try { Thread.sleep(10); } catch (InterruptedException ignored) { }
          p.setResult(p.args[2]);
        } else {
          p.setResult(null);
        }
      }
    };
    int n = 0;
    java.util.List<String> names = java.util.Arrays.asList("play", "stop", "pause", "flush", "write");
    for (java.lang.reflect.Method m : AudioTrack.class.getDeclaredMethods()) {
      if (!names.contains(m.getName()) || java.lang.reflect.Modifier.isAbstract(m.getModifiers())) continue;
      XposedBridge.hookMethod(m, noop);
      n++;
    }
    Xlog.log("waa: emuaudio installed (qemu) hooks=" + (n + 1));
  }

  private static boolean isEmulator() {
    try {
      Class<?> sp = Class.forName("android.os.SystemProperties");
      return "1".equals(sp.getMethod("get", String.class).invoke(null, "ro.kernel.qemu"));
    } catch (Throwable t) {
      return false;
    }
  }
}
