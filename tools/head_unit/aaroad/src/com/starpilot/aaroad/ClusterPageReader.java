package com.starpilot.aaroad;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import java.io.File;

// Observes the MY16ADA instrument cluster page and factory warning/interrupt status via
// StrgSwApService (status notifications only; never intercepts steering wheel buttons).
// Adapted from chriswang2024/crv-custom-dash ClusterPageReader for API 17+.
// Kill switch: /data/local/tmp/waa_no_pagecheck.
final class ClusterPageReader {
  private static final String KILL_FILE = "/data/local/tmp/waa_no_pagecheck";
  private static final String PACKAGE = "com.mitsubishielectric.ada.appservice.strgsw";
  private static final String SERVICE = PACKAGE + ".IStrgSwApService";
  private static final String CALLBACK = PACKAGE + ".IStrgSwStatusApServiceListener";
  private static final int REGISTER = 3;
  private static final int UNREGISTER = 4;
  private static final int NOTIFY = 1;
  private static final int NAVIGATION = 67;
  private static final int NONE = 63;

  private final Context context;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final Runnable onChange;
  private Connection connection;
  private volatile Status status;

  ClusterPageReader(Context context, Runnable onChange) {
    this.context = context.getApplicationContext();
    this.onChange = onChange;
  }

  void start() {
    if (connection != null) return;
    Connection next = new Connection();
    Intent intent = new Intent(SERVICE).setClassName(PACKAGE, PACKAGE + ".StrgSwApService");
    try {
      if (context.bindService(intent, next, Context.BIND_AUTO_CREATE)) {
        connection = next;
      }
    } catch (Throwable t) {
      Xlog.log("aaroad: cluster page service unavailable: " + t);
    }
  }

  void stop() {
    Connection previous = connection;
    connection = null;
    status = null;
    if (previous == null) return;
    if (previous.listener != null) previous.listener.subscribe(UNREGISTER);
    try {
      context.unbindService(previous);
    } catch (Throwable ignored) {
    }
  }

  boolean isPageKnown() {
    Status s = status;
    return s != null && s.page > 0 && s.page != NONE && s.service.isBinderAlive();
  }

  boolean isNavigation() {
    Status s = status;
    return s != null && s.isNavigation();
  }

  // Returns true only when the HU actively reports a non-Navigation page or a factory interrupt
  // (e.g. Brake Hold, Door Open, Auto Stop). On emulators or when unknown, returns false so overlays work.
  boolean shouldSuppressOverlay() {
    if (new File(KILL_FILE).exists()) return false;
    if (!isPageKnown()) return false;
    return !isNavigation();
  }

  private static final class Status {
    final IBinder service;
    final int page;
    final int interrupt;
    final int info;

    Status(IBinder service, Parcel data) {
      this.service = service;
      data.readInt(); // source feedback
      page = data.readInt();
      interrupt = data.readInt();
      data.readInt(); // default content request
      data.readInt(); // icon request
      info = data.readInt();
    }

    boolean isNavigation() {
      return page == NAVIGATION && interrupt == 0 && service.isBinderAlive();
    }
  }

  private void update(Status next) {
    Status last = status;
    if (next == null && last == null) return;
    if (last != null && next != null
        && last.service == next.service
        && last.page == next.page
        && last.interrupt == next.interrupt
        && last.info == next.info) {
      return;
    }
    status = next;
    Xlog.log(next == null
        ? "aaroad: cluster page unknown"
        : ("aaroad: cluster page=" + next.page + " interrupt=" + next.interrupt + " info=" + next.info));
    if (onChange != null) {
      main.post(onChange);
    }
  }

  private final class Connection implements ServiceConnection {
    Listener listener;

    @Override
    public void onServiceConnected(ComponentName name, IBinder binder) {
      if (this != connection) return;
      listener = new Listener(binder);
      if (!listener.subscribe(REGISTER)) listener = null;
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
      if (this != connection) return;
      listener = null;
      update(null);
    }
  }

  private final class Listener extends Binder {
    private final IBinder service;

    Listener(IBinder service) {
      this.service = service;
      attachInterface(null, CALLBACK);
    }

    boolean subscribe(int code) {
      Parcel data = Parcel.obtain();
      Parcel reply = Parcel.obtain();
      try {
        data.writeInterfaceToken(SERVICE);
        data.writeStrongBinder(this);
        if (!service.transact(code, data, reply, 0)) return false;
        reply.readException();
        return true;
      } catch (RemoteException e) {
        return false;
      } catch (RuntimeException e) {
        return false;
      } finally {
        reply.recycle();
        data.recycle();
      }
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
      if (code == INTERFACE_TRANSACTION) {
        reply.writeString(CALLBACK);
        return true;
      }
      if (code != NOTIFY) return super.onTransact(code, data, reply, flags);
      data.enforceInterface(CALLBACK);
      if (data.readInt() != 0) {
        update(new Status(service, data));
      }
      reply.writeNoException();
      return true;
    }
  }
}
