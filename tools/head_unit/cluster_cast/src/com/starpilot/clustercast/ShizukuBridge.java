package com.starpilot.clustercast;

import android.content.Context;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.List;
import moe.shizuku.api.BinderContainer;

// Minimal zero-dependency Shizuku binder client (API v11-v14+).
// Uses moe.shizuku.api.BinderContainer to unparcel the binder from ShizukuManagerProvider,
// attaches an IShizukuApplication stub, and calls checkSelfPermission / requestPermission / newProcess.
public final class ShizukuBridge {
  private static final String TAG = "ClusterCast";
  private static final String SHIZUKU_AUTHORITY = "moe.shizuku.privileged.api.shizuku";
  private static final String SERVICE_DESC = "moe.shizuku.server.IShizukuService";
  private static final String APP_DESC = "moe.shizuku.server.IShizukuApplication";
  private static final String REMOTE_PROC_DESC = "moe.shizuku.server.IRemoteProcess";
  private static final String DISPLAY_ID_FILE = "/data/local/tmp/clustercast_display_id";

  // Verified against Shizuku 14.0.47-next (IShizukuService$Stub$Proxy)
  private static final int TX_NEW_PROCESS = 8;
  private static final int TX_ATTACH_APP_V11 = 14;
  private static final int TX_REQUEST_PERM = 15;
  private static final int TX_CHECK_SELF_PERM = 16;
  private static final int TX_ATTACH_APP_V13 = 18;

  // IRemoteProcess
  private static final int RP_DESTROY = 5;

  private static volatile IBinder cachedSvc;
  private static volatile boolean attached;
  private static volatile IBinder activeRemoteProc;

  private static final Binder APP_STUB = new Binder() {
    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
        throws android.os.RemoteException {
      if (code == INTERFACE_TRANSACTION) {
        reply.writeString(APP_DESC);
        return true;
      }
      if (code == 2 || code == 3 || code == 4) {
        data.enforceInterface(APP_DESC);
        return true;
      }
      return super.onTransact(code, data, reply, flags);
    }
  };

  public static synchronized void onBinderReceived(Context ctx, IBinder binder) {
    if (binder != null && binder == cachedSvc && attached) return;
    cachedSvc = binder;
    attached = false;
    if (ctx != null && binder != null) {
      attach(ctx, binder);
    }
  }

  public static synchronized IBinder getBinder(Context ctx) {
    if (cachedSvc != null && cachedSvc.isBinderAlive()) {
      if (!attached) attach(ctx, cachedSvc);
      return cachedSvc;
    }
    attached = false;
    cachedSvc = null;
    try {
      Bundle reply = ctx.getContentResolver().call(
          Uri.parse("content://" + SHIZUKU_AUTHORITY), "getBinder", null, new Bundle());
      if (reply == null) {
        Log.w(TAG, "Shizuku getBinder reply is null");
        return null;
      }
      reply.setClassLoader(BinderContainer.class.getClassLoader());
      BinderContainer bc = reply.getParcelable("moe.shizuku.privileged.api.intent.extra.BINDER");
      if (bc == null || bc.binder == null) {
        Log.w(TAG, "Shizuku BinderContainer missing or null");
        return null;
      }
      cachedSvc = bc.binder;
      attach(ctx, cachedSvc);
      return cachedSvc;
    } catch (Throwable t) {
      Log.w(TAG, "Shizuku getBinder failed", t);
      return null;
    }
  }

  private static void attach(Context ctx, IBinder svc) {
    Parcel data = Parcel.obtain();
    Parcel reply = Parcel.obtain();
    try {
      data.writeInterfaceToken(SERVICE_DESC);
      data.writeStrongBinder(APP_STUB);
      Bundle args = new Bundle();
      args.putInt("shizuku:attach-api-version", 13);
      args.putString("shizuku:attach-package-name", ctx.getPackageName());
      data.writeInt(1);
      args.writeToParcel(data, 0);
      svc.transact(TX_ATTACH_APP_V13, data, reply, 0);
      reply.readException();
      attached = true;
      Log.i(TAG, "Shizuku attachApplication(v13) ok");
      return;
    } catch (Throwable t) {
      Log.w(TAG, "Shizuku attachApplication(v13) failed, trying v11: " + t.getMessage());
    } finally {
      data.recycle();
      reply.recycle();
    }
    data = Parcel.obtain();
    reply = Parcel.obtain();
    try {
      data.writeInterfaceToken(SERVICE_DESC);
      data.writeStrongBinder(APP_STUB);
      data.writeString(ctx.getPackageName());
      svc.transact(TX_ATTACH_APP_V11, data, reply, 0);
      reply.readException();
      attached = true;
      Log.i(TAG, "Shizuku attachApplication(v11) ok");
    } catch (Throwable t) {
      Log.w(TAG, "Shizuku attachApplication(v11) failed: " + t.getMessage());
    } finally {
      data.recycle();
      reply.recycle();
    }
  }

  public static boolean hasPermission(IBinder svc) {
    Parcel data = Parcel.obtain();
    Parcel reply = Parcel.obtain();
    try {
      data.writeInterfaceToken(SERVICE_DESC);
      svc.transact(TX_CHECK_SELF_PERM, data, reply, 0);
      reply.readException();
      boolean granted = reply.readInt() != 0;
      Log.i(TAG, "Shizuku checkSelfPermission=" + granted);
      return granted;
    } catch (Throwable t) {
      Log.w(TAG, "Shizuku checkSelfPermission failed", t);
      return false;
    } finally {
      data.recycle();
      reply.recycle();
    }
  }

  public static String requestPermission(IBinder svc, int reqCode) {
    Parcel data = Parcel.obtain();
    Parcel reply = Parcel.obtain();
    try {
      data.writeInterfaceToken(SERVICE_DESC);
      data.writeInt(reqCode);
      svc.transact(TX_REQUEST_PERM, data, reply, 0);
      reply.readException();
      Log.i(TAG, "Shizuku requestPermission sent");
      return null;
    } catch (Throwable t) {
      Log.w(TAG, "Shizuku requestPermission failed", t);
      return t.getMessage();
    } finally {
      data.recycle();
      reply.recycle();
    }
  }

  public static final int STATE_OFF = 0;
  public static final int STATE_NO_PERM = 1;
  public static final int STATE_READY = 2;

  public static int probeState(Context ctx) {
    IBinder svc = getBinder(ctx);
    if (svc == null) return STATE_OFF;
    return hasPermission(svc) ? STATE_READY : STATE_NO_PERM;
  }

  public static int readActiveDisplayId() {
    File f = new File(DISPLAY_ID_FILE);
    if (!f.exists()) return -1;
    try {
      BufferedReader br = new BufferedReader(new FileReader(f));
      String line = br.readLine();
      br.close();
      return line != null ? Integer.parseInt(line.trim()) : -1;
    } catch (Throwable t) {
      return -1;
    }
  }

  public static String startVirtualDisplay(Context ctx, String host, int port, int fps, int quality, String target) {
    return startVirtualDisplay(ctx, host, port, fps, quality, target, null);
  }

  public static String startVirtualDisplay(Context ctx, String host, int port, int fps, int quality, String target, String optPkg) {
    stopVirtualDisplay();
    try { Thread.sleep(150); } catch (InterruptedException ignored) {}
    IBinder svc = getBinder(ctx);
    if (svc == null) return "Shizuku not running";
    if (!hasPermission(svc)) {
      String err = requestPermission(svc, 1001);
      if (err != null) return "Shizuku perm request error: " + err;
      return "Approve Shizuku permission popup, then tap again";
    }
    String apk = ctx.getApplicationInfo().sourceDir;
    String[] cmd = new String[] {
        "/system/bin/env", "CLASSPATH=" + apk,
        "/system/bin/app_process", "/", "com.starpilot.clustercast.ClusterCastRunner",
        host, String.valueOf(port), String.valueOf(fps), String.valueOf(quality),
        target != null ? target : "-",
        (optPkg != null && !optPkg.isEmpty()) ? optPkg : "-"
    };
    Parcel data = Parcel.obtain();
    Parcel reply = Parcel.obtain();
    try {
      data.writeInterfaceToken(SERVICE_DESC);
      data.writeStringArray(cmd);
      data.writeStringArray(null);
      data.writeString(null);
      svc.transact(TX_NEW_PROCESS, data, reply, 0);
      reply.readException();
      IBinder proc = reply.readStrongBinder();
      if (proc == null) return "Shizuku newProcess returned null";
      activeRemoteProc = proc;
      return "ok";
    } catch (Throwable t) {
      Log.w(TAG, "Shizuku newProcess failed", t);
      return "Shizuku launch failed: " + t.getMessage();
    } finally {
      data.recycle();
      reply.recycle();
    }
  }

  // Cast a URL (e.g. from Share -> Cast to Cluster). Reuses an active VirtualDisplay if one is
  // already running so playback switches seamlessly without dropping the H.264 stream.
  public static String castUrl(Context ctx, String host, int port, int fps, int quality, String url, String optPkg) {
    IBinder svc = getBinder(ctx);
    if (svc == null) return "Shizuku not running";
    if (!hasPermission(svc)) {
      String err = requestPermission(svc, 1001);
      if (err != null) return "Shizuku perm request error: " + err;
      return "Approve Shizuku permission popup, then share again";
    }
    int activeId = isRunning() ? readActiveDisplayId() : -1;
    if (activeId > 0) {
      List<String> cmd = new ArrayList<String>();
      cmd.add("/system/bin/am");
      cmd.add("start");
      cmd.add("--display");
      cmd.add(String.valueOf(activeId));
      cmd.add("--windowingMode");
      cmd.add("1");
      cmd.add("-f");
      cmd.add("0x10000000");
      cmd.add("-a");
      cmd.add("android.intent.action.VIEW");
      cmd.add("-d");
      cmd.add(url);
      if (optPkg != null && !optPkg.isEmpty()) {
        cmd.add("-p");
        cmd.add(optPkg);
      }
      Parcel data = Parcel.obtain();
      Parcel reply = Parcel.obtain();
      try {
        data.writeInterfaceToken(SERVICE_DESC);
        data.writeStringArray(cmd.toArray(new String[0]));
        data.writeStringArray(null);
        data.writeString(null);
        svc.transact(TX_NEW_PROCESS, data, reply, 0);
        reply.readException();
        return "ok";
      } catch (Throwable t) {
        Log.w(TAG, "castUrl reuse failed, restarting display", t);
      } finally {
        data.recycle();
        reply.recycle();
      }
    }
    return startVirtualDisplay(ctx, host, port, fps, quality, url, optPkg);
  }

  public static void stopVirtualDisplay() {
    IBinder proc = activeRemoteProc;
    activeRemoteProc = null;
    if (proc != null) {
      Parcel data = Parcel.obtain();
      Parcel reply = Parcel.obtain();
      try {
        data.writeInterfaceToken(REMOTE_PROC_DESC);
        proc.transact(RP_DESTROY, data, reply, 0);
      } catch (Throwable ignored) {
      } finally {
        data.recycle();
        reply.recycle();
      }
    }
    IBinder svc = cachedSvc;
    if (svc != null && svc.isBinderAlive()) {
      Parcel data = Parcel.obtain();
      Parcel reply = Parcel.obtain();
      try {
        data.writeInterfaceToken(SERVICE_DESC);
        data.writeStringArray(new String[] {"sh", "-c", "pkill -f '[C]lusterCastRunner' 2>/dev/null; rm -f " + DISPLAY_ID_FILE + " 2>/dev/null || true"});
        data.writeStringArray(null);
        data.writeString(null);
        svc.transact(TX_NEW_PROCESS, data, reply, 0);
      } catch (Throwable ignored) {
      } finally {
        data.recycle();
        reply.recycle();
      }
    }
  }

  public static boolean isRunning() {
    IBinder proc = activeRemoteProc;
    return proc != null && proc.isBinderAlive();
  }
}
