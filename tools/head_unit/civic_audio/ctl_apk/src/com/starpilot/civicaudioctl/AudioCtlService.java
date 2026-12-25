package com.starpilot.civicaudioctl;

import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;
import dalvik.system.PathClassLoader;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Headless helper service for inspecting and toggling MY16ADA audio DSP controls
 * via AvApService (which holds VEHICLE_RW and proxies to CpuComService):
 *   - status      : dumps AudioSetting, SurroundInfo, Loudness, SpeedVolumeControl, autoFlatEq
 *   - dts         : toggles DTS Neural Surround (Command 53) via setMultiCh(0|1)
 *   - flateq      : triggers Diag flat-EQ adjustment via startDiagAudioAdjustment(6|8)
 *   - flateq_boot : retries mode 6 with backoff after boot/ACC wake until sub-CPU ACKs OK
 *   - auto        : enables/disables auto Flat EQ on boot/ACC wake (--ei val 0|1)
 */
public class AudioCtlService extends Service {
  static final String PREFS_NAME = "civic_audio_ctl";
  static final String KEY_AUTO_FLATEQ = "auto_flateq";
  static final String ACTION_FLATEQ_RESULT = "com.starpilot.civicaudioctl.ACTION_FLATEQ_RESULT";
  private static final String CIELO_PKG = "com.starpilot.dolbycielo";

  private static final String TAG = "CivicAudioCtl";
  private static final String AV_PKG = "com.mitsubishielectric.ada.appservice.avapservice";
  private static final String AV_CLS = AV_PKG + ".AvApService";
  private static final String AV_JAR = "/vendor/framework/AvApServiceApiLib.jar";
  private static final String DIAG_CB_DESC = AV_PKG + ".IAvApServiceCallbackForDiag";

  private static final int BOOT_INITIAL_DELAY_MS = 3000;
  private static final int BOOT_RETRY_DELAY_MS = 3000;
  private static final int BOOT_MAX_ATTEMPTS = 4;

  private static String dumpObj(Object o) {
    if (o == null) return "null";
    StringBuilder sb = new StringBuilder(o.getClass().getSimpleName()).append("{");
    boolean first = true;
    for (Field f : o.getClass().getDeclaredFields()) {
      if (Modifier.isStatic(f.getModifiers())) continue;
      f.setAccessible(true);
      try {
        Object v = f.get(o);
        if (!first) sb.append(", ");
        first = false;
        sb.append(f.getName()).append("=");
        if (v != null && v.getClass().getName().startsWith("com.mitsubishielectric.")) {
          sb.append(dumpObj(v));
        } else {
          sb.append(v);
        }
      } catch (Throwable e) {
        Log.w(TAG, "dumpObj field error: " + f.getName(), e);
      }
    }
    return sb.append("}").toString();
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }

  @Override
  public int onStartCommand(Intent intent, int flags, final int startId) {
    final String cmd = (intent != null && intent.getStringExtra("cmd") != null)
        ? intent.getStringExtra("cmd") : "status";
    final int src = intent != null ? intent.getIntExtra("src", 3) : 3;
    final int val = intent != null ? intent.getIntExtra("val", 1) : 1;
    final int mode = intent != null ? intent.getIntExtra("mode", 6) : 6;
    final String trigger = intent != null ? intent.getStringExtra("trigger") : null;

    if ("auto".equals(cmd)) {
      if (val != 0 && val != 1) {
        Log.e(TAG, "Invalid auto val=" + val + " (expected 0 or 1)");
      } else {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit().putBoolean(KEY_AUTO_FLATEQ, val == 1).commit();
        Log.i(TAG, "auto_flateq set to " + (val == 1));
      }
      stopSelf(startId);
      return START_NOT_STICKY;
    }

    if ("dts".equals(cmd) && val != 0 && val != 1) {
      Log.e(TAG, "Invalid dts val=" + val + " (expected 0 or 1)");
      stopSelf(startId);
      return START_NOT_STICKY;
    }
    if ("flateq".equals(cmd) && mode != 6 && mode != 8) {
      Log.e(TAG, "Invalid flateq mode=" + mode + " (allowed: 6=FLAT_EQ, 8=LOUDNESS_CORRECTION)");
      stopSelf(startId);
      return START_NOT_STICKY;
    }

    Intent bi = new Intent();
    bi.setClassName(AV_PKG, AV_CLS);

    boolean ok = bindService(bi, new ServiceConnection() {
      @Override
      public void onServiceConnected(ComponentName name, final IBinder service) {
        final ServiceConnection self = this;
        new Thread(new Runnable() {
          @Override
          public void run() {
            boolean ackSent = false;
            try {
              PathClassLoader cl = new PathClassLoader(AV_JAR, getClassLoader());
              Class<?> stubCls = cl.loadClass(AV_PKG + ".IAvApService$Stub");
              Object av = stubCls.getMethod("asInterface", IBinder.class).invoke(null, service);

              if ("status".equals(cmd)) {
                logStatus(av, src, "STATUS");
              } else if ("dts".equals(cmd)) {
                logStatus(av, src, "BEFORE");
                Object setting = av.getClass().getMethod("getAudioSetting", int.class).invoke(av, src);
                if (setting == null) {
                  Log.e(TAG, "getAudioSetting(" + src + ") returned null");
                } else {
                  Object sound = setting.getClass().getMethod("getSound").invoke(setting);
                  sound.getClass().getMethod("setMultiCh", int.class).invoke(sound, val);
                  Object ret = av.getClass()
                      .getMethod("setAudioSetting", int.class, setting.getClass())
                      .invoke(av, src, setting);
                  Log.i(TAG, "setAudioSetting(src=" + src + ", multiCh=" + val + ") -> " + ret);
                  Thread.sleep(500);
                  logStatus(av, src, "AFTER");
                }
              } else if ("flateq".equals(cmd)) {
                logStatus(av, src, "BEFORE");
                int st = runDiagAdjustOnce(av, cl, mode);
                broadcastFlatEqResult(mode, st);
                ackSent = true;
                logStatus(av, src, "AFTER");
              } else if ("flateq_boot".equals(cmd)) {
                Log.i(TAG, "flateq_boot starting (trigger=" + trigger + ")");
                Thread.sleep(BOOT_INITIAL_DELAY_MS);
                int lastStatus = -1;
                for (int attempt = 1; attempt <= BOOT_MAX_ATTEMPTS; attempt++) {
                  Log.i(TAG, "flateq_boot attempt " + attempt + "/" + BOOT_MAX_ATTEMPTS);
                  lastStatus = runDiagAdjustOnce(av, cl, 6);
                  if (lastStatus == 0) {
                    break;
                  }
                  if (attempt < BOOT_MAX_ATTEMPTS) {
                    Thread.sleep(BOOT_RETRY_DELAY_MS);
                  }
                }
                broadcastFlatEqResult(6, lastStatus);
                ackSent = true;
                if (lastStatus != 0) {
                  Log.e(TAG, "flateq_boot failed after " + BOOT_MAX_ATTEMPTS + " attempts");
                }
              } else {
                Log.e(TAG, "Unknown cmd=" + cmd + " (expected status|dts|flateq|flateq_boot|auto)");
              }
            } catch (Throwable t) {
              Log.e(TAG, "ERR in cmd=" + cmd, t);
              if (!ackSent && ("flateq".equals(cmd) || "flateq_boot".equals(cmd))) {
                broadcastFlatEqResult("flateq_boot".equals(cmd) ? 6 : mode, -1);
              }
            } finally {
              try {
                unbindService(self);
              } catch (Throwable e) {
                Log.w(TAG, "unbindService failed", e);
              }
              stopSelf(startId);
            }
          }
        }).start();
      }

      @Override
      public void onServiceDisconnected(ComponentName name) {
        Log.w(TAG, "AvApService disconnected");
      }
    }, Context.BIND_AUTO_CREATE);

    if (!ok) {
      Log.e(TAG, "bindService(AvApService) returned false");
      if ("flateq".equals(cmd) || "flateq_boot".equals(cmd)) {
        broadcastFlatEqResult("flateq_boot".equals(cmd) ? 6 : mode, -1);
      }
      stopSelf(startId);
    }
    return START_NOT_STICKY;
  }

  private void broadcastFlatEqResult(int mode, int status) {
    try {
      Intent res = new Intent(ACTION_FLATEQ_RESULT);
      res.setPackage(CIELO_PKG);
      res.putExtra("ok", status == 0);
      res.putExtra("status", status);
      res.putExtra("mode", mode);
      res.putExtra("timestamp_ms", System.currentTimeMillis());
      sendBroadcast(res);
    } catch (Throwable t) {
      Log.w(TAG, "broadcastFlatEqResult failed", t);
    }
  }

  private int runDiagAdjustOnce(Object av, PathClassLoader cl, int mode) throws Exception {
    Class<?> diagCbIface = cl.loadClass(DIAG_CB_DESC);
    Class<?> diagStubCls = cl.loadClass(DIAG_CB_DESC + "$Stub");
    Field txField = diagStubCls.getDeclaredField("TRANSACTION_onDiagAudioAdjustmentResult");
    txField.setAccessible(true);
    final int txAudioAdj = txField.getInt(null);

    final CountDownLatch latch = new CountDownLatch(1);
    final AtomicInteger cbStatus = new AtomicInteger(-1);

    Binder diagBinder = new Binder() {
      @Override
      public IInterface queryLocalInterface(String descriptor) {
        return null;
      }

      @Override
      protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
          throws RemoteException {
        if (code == txAudioAdj) {
          data.enforceInterface(DIAG_CB_DESC);
          int status = data.readInt();
          cbStatus.set(status);
          Log.i(TAG, "CB onDiagAudioAdjustmentResult: status=" + status
              + (status == 0 ? " (OK)" : " (NG)"));
          if (reply != null) reply.writeNoException();
          latch.countDown();
          return true;
        }
        return super.onTransact(code, data, reply, flags);
      }
    };

    Object diagCbProxy = diagStubCls.getMethod("asInterface", IBinder.class).invoke(null, diagBinder);
    boolean registered = false;
    try {
      Object regRet = av.getClass()
          .getMethod("registerDiagCallback", diagCbIface)
          .invoke(av, diagCbProxy);
      registered = Boolean.TRUE.equals(regRet);
      Log.i(TAG, "registerDiagCallback -> " + regRet);
      if (!registered) return -1;

      Object startRet = av.getClass()
          .getMethod("startDiagAudioAdjustment", int.class)
          .invoke(av, mode);
      Log.i(TAG, "startDiagAudioAdjustment(mode=" + mode + ") -> " + startRet);
      if (!Boolean.TRUE.equals(startRet)) return -1;

      if (!latch.await(5, TimeUnit.SECONDS)) {
        Log.w(TAG, "Timed out waiting for onDiagAudioAdjustmentResult (5s)");
        return -1;
      }
      return cbStatus.get();
    } finally {
      if (registered) {
        try {
          av.getClass().getMethod("unregisterDiagCallback", diagCbIface).invoke(av, diagCbProxy);
        } catch (Throwable e) {
          Log.w(TAG, "unregisterDiagCallback failed", e);
        }
      }
    }
  }

  private void logStatus(Object av, int src, String label) throws Exception {
    SharedPreferences prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    boolean autoFlat = prefs.getBoolean(KEY_AUTO_FLATEQ, true);
    Object setting = av.getClass().getMethod("getAudioSetting", int.class).invoke(av, src);
    Object surround = av.getClass().getMethod("getSurroundInfo").invoke(av);
    Object loudness = av.getClass().getMethod("getLoudness", int.class).invoke(av, src);
    Object svc = av.getClass().getMethod("getSpeedVolumeControl", int.class).invoke(av, src);
    Log.i(TAG, label + " src=" + src
        + " autoFlatEq=" + autoFlat
        + " surroundInfo=" + surround
        + " loudness=" + loudness
        + " svc=" + svc
        + " audioSetting=" + dumpObj(setting));
  }
}
