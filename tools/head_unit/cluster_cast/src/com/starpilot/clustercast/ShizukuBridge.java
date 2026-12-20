package com.starpilot.clustercast;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;

// Minimal zero-dependency Shizuku binder client (API v11+).
// Connects to moe.shizuku.privileged.api.shizuku provider, checks/requests permission,
// and launches ClusterCastRunner via IShizukuService.newProcess (transaction 8).
public final class ShizukuBridge {
  private static final String SHIZUKU_AUTHORITY = "moe.shizuku.privileged.api.shizuku";
  private static final String SERVICE_DESC = "moe.shizuku.server.IShizukuService";
  private static final String REMOTE_PROC_DESC = "moe.shizuku.server.IRemoteProcess";

  // IShizukuService transaction codes (Shizuku API v11-13)
  private static final int TX_NEW_PROCESS = IBinder.FIRST_CALL_TRANSACTION + 7;         // 8
  private static final int TX_CHECK_SELF_PERM = IBinder.FIRST_CALL_TRANSACTION + 16;    // 17
  private static final int TX_REQUEST_PERM = IBinder.FIRST_CALL_TRANSACTION + 17;       // 18

  // IRemoteProcess transaction codes
  private static final int RP_DESTROY = IBinder.FIRST_CALL_TRANSACTION + 4;             // 5

  private static volatile IBinder activeRemoteProc;

  public static IBinder getBinder(Context ctx) {
    try {
      Bundle reply = ctx.getContentResolver().call(
          Uri.parse("content://" + SHIZUKU_AUTHORITY), "getBinder", null, new Bundle());
      if (reply == null) return null;
      reply.setClassLoader(android.os.Binder.class.getClassLoader());
      android.os.Parcelable p = reply.getParcelable("moe.shizuku.privileged.api.intent.extra.BINDER");
      if (p == null) return null;
      return (IBinder) p.getClass().getField("binder").get(p);
    } catch (Throwable t) {
      return null;
    }
  }

  public static boolean hasPermission(IBinder svc) {
    Parcel data = Parcel.obtain();
    Parcel reply = Parcel.obtain();
    try {
      data.writeInterfaceToken(SERVICE_DESC);
      svc.transact(TX_CHECK_SELF_PERM, data, reply, 0);
      reply.readException();
      return reply.readInt() == 0; // PERMISSION_GRANTED
    } catch (Throwable t) {
      return false;
    } finally {
      data.recycle();
      reply.recycle();
    }
  }

  public static void requestPermission(IBinder svc, int reqCode) {
    Parcel data = Parcel.obtain();
    Parcel reply = Parcel.obtain();
    try {
      data.writeInterfaceToken(SERVICE_DESC);
      data.writeInt(reqCode);
      svc.transact(TX_REQUEST_PERM, data, reply, 0);
      reply.readException();
    } catch (Throwable ignored) {
    } finally {
      data.recycle();
      reply.recycle();
    }
  }

  public static String startVirtualDisplay(Context ctx, String host, int port, int fps, int quality, String component) {
    stopVirtualDisplay();
    IBinder svc = getBinder(ctx);
    if (svc == null) return "Shizuku not running";
    if (!hasPermission(svc)) {
      requestPermission(svc, 1001);
      return "Approve Shizuku permission popup, then tap again";
    }
    String apk = ctx.getApplicationInfo().sourceDir;
    String shellCmd = "CLASSPATH=" + apk + " app_process / com.starpilot.clustercast.ClusterCastRunner "
        + host + " " + port + " " + fps + " " + quality + " " + component;
    Parcel data = Parcel.obtain();
    Parcel reply = Parcel.obtain();
    try {
      data.writeInterfaceToken(SERVICE_DESC);
      data.writeStringArray(new String[] {"sh", "-c", shellCmd});
      data.writeStringArray(null);
      data.writeString(null);
      svc.transact(TX_NEW_PROCESS, data, reply, 0);
      reply.readException();
      IBinder proc = reply.readStrongBinder();
      if (proc == null) return "Shizuku newProcess returned null";
      activeRemoteProc = proc;
      return "ok";
    } catch (Throwable t) {
      return "Shizuku launch failed: " + t.getMessage();
    } finally {
      data.recycle();
      reply.recycle();
    }
  }

  public static void stopVirtualDisplay() {
    IBinder proc = activeRemoteProc;
    activeRemoteProc = null;
    if (proc == null) return;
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

  public static boolean isRunning() {
    IBinder proc = activeRemoteProc;
    return proc != null && proc.isBinderAlive();
  }
}
