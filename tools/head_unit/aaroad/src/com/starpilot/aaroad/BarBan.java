package com.starpilot.aaroad;

import android.content.Context;
import android.content.Intent;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

// Holds back Honda's SystemUI top climate/volume interrupt banner while Android Auto is in foreground
// and Cielo Bubbles or Cielo Bar is active. Adapted from chriswang2024/crv-custom-dash BarBan.
// Crash safety: refreshes a lease file every 2 s and runs a tiny root guard script (when su + busybox
// are present) that restores the factory bar (dataFunc=[7]) if the lease goes >8 s stale.
// Kill switch: /data/local/tmp/waa_no_barban.
final class BarBan {
  private static final String KILL_FILE = "/data/local/tmp/waa_no_barban";
  private static final String SU = "/system/xbin/su";
  private static final String BB = "/system/xbin/busybox";
  private static final String TOKEN = "aaroad";
  private static final int FUNCTION_SET = 6;
  private static final int FUNCTION_CANCEL = 7;
  private static final long REFRESH_MS = 2000L;

  private static final String GUARD_SCRIPT =
      "#!/system/bin/sh\n"
      + "LEASE=$1\n"
      + "BB=/system/xbin/busybox\n"
      + "PIDFILE=$LEASE.guard\n"
      + "STALE=8\n"
      + "[ -n \"$LEASE\" ] || exit 1\n"
      + "OLD=$($BB cat \"$PIDFILE\" 2>/dev/null)\n"
      + "if [ -n \"$OLD\" ] && [ \"$OLD\" != \"$$\" ] && $BB cat \"/proc/$OLD/cmdline\" 2>/dev/null | $BB grep -q aaroad_bar_guard; then\n"
      + "  exit 0\n"
      + "fi\n"
      + "echo $$ > \"$PIDFILE\"\n"
      + "restore() {\n"
      + "  am broadcast -a com.mitsubishielectric.ada.header.UPDATE --eia dataFunc 7 --es key.token aaroad >/dev/null 2>&1\n"
      + "}\n"
      + "while :; do\n"
      + "  [ -f \"$LEASE\" ] || break\n"
      + "  NOW=$($BB date +%s)\n"
      + "  THEN=$($BB stat -c %Y \"$LEASE\" 2>/dev/null)\n"
      + "  [ -n \"$THEN\" ] || THEN=0\n"
      + "  if [ $((NOW - THEN)) -gt $STALE ]; then\n"
      + "    restore\n"
      + "    $BB rm -f \"$LEASE\"\n"
      + "    break\n"
      + "  fi\n"
      + "  $BB sleep 2\n"
      + "done\n"
      + "$BB rm -f \"$PIDFILE\"\n";

  private final Context context;
  private final File lease;
  private final File script;
  private boolean active;
  private long nextRefresh;

  BarBan(Context context) {
    this.context = context.getApplicationContext();
    lease = new File(this.context.getFilesDir(), "aaroad_bar.lease");
    script = new File(this.context.getFilesDir(), "aaroad_bar_guard.sh");
  }

  boolean isActive() { return active; }

  void hold(long nowMs) {
    if (new File(KILL_FILE).exists()) {
      release();
      return;
    }
    if (!active) {
      send(FUNCTION_CANCEL);
      touch();
      send(FUNCTION_SET);
      active = true;
      nextRefresh = nowMs + REFRESH_MS;
      startGuardIfRooted();
      Xlog.log("aaroad: factory header bar held back");
    } else if (nowMs >= nextRefresh) {
      nextRefresh = nowMs + REFRESH_MS;
      touch();
    }
  }

  void release() {
    if (!active) return;
    active = false;
    lease.delete();
    send(FUNCTION_CANCEL);
    Xlog.log("aaroad: factory header bar restored");
  }

  void recover() {
    if (!lease.exists()) return;
    lease.delete();
    send(FUNCTION_CANCEL);
    Xlog.log("aaroad: factory header bar restored after unclean stop");
  }

  private void send(int function) {
    try {
      context.sendBroadcast(new Intent(HeaderEvent.ACTION)
          .putExtra(HeaderEvent.EXTRA_FUNCTION, new int[] {function})
          .putExtra("key.token", TOKEN));
    } catch (Throwable t) {
      Xlog.log("aaroad: bar ban broadcast failed: " + t);
    }
  }

  private void touch() {
    try {
      if (!lease.createNewFile()) {
        lease.setLastModified(System.currentTimeMillis());
      }
    } catch (IOException e) {
      Xlog.log("aaroad: bar ban lease touch failed: " + e);
    }
  }

  private void startGuardIfRooted() {
    if (!new File(SU).exists() || !new File(BB).exists()) return;
    try {
      writeScript();
      final Process process = new ProcessBuilder(
          SU, "-c", BB + " setsid /system/bin/sh " + script.getAbsolutePath()
              + " " + lease.getAbsolutePath() + " </dev/null >/dev/null 2>&1 &")
          .start();
      Thread t = new Thread(new Runnable() {
        @Override
        public void run() {
          try {
            process.waitFor();
          } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
          } finally {
            process.destroy();
          }
        }
      }, "aaroad-bar-guard");
      t.setDaemon(true);
      t.start();
    } catch (IOException e) {
      Xlog.log("aaroad: bar ban guard start failed: " + e);
    }
  }

  private void writeScript() throws IOException {
    FileOutputStream out = new FileOutputStream(script, false);
    try {
      out.write(GUARD_SCRIPT.getBytes("UTF-8"));
      out.flush();
    } finally {
      out.close();
    }
    script.setReadable(true, false);
  }
}
