package com.starpilot.dolbycielo;

import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

/**
 * Lightweight zero-CPU sticky background holder for Session 0 AudioEffects
 * (DirectDolbyEffect + CivicDspBridge) so Dolby Atmos and Civic10 Rust NEON DSP
 * stay active on the head unit after MainActivity closes and auto-start on boot.
 */
public final class DolbyEngineService extends Service {
    private static final String TAG = "DolbyEngineService";

    private static final Object LOCK = new Object();
    private static DirectDolbyEffect sharedDolby;
    private static CivicDspBridge sharedRustDsp;

    public static DirectDolbyEffect getDolby(Context ctx, DolbyState initialState) {
        synchronized (LOCK) {
            if (sharedDolby == null) {
                sharedDolby = new DirectDolbyEffect();
            }
            if (!sharedDolby.isLive()) {
                sharedDolby.attach(initialState);
            }
            return sharedDolby;
        }
    }

    public static CivicDspBridge getRustDsp(Context ctx) {
        synchronized (LOCK) {
            if (sharedRustDsp == null) {
                sharedRustDsp = new CivicDspBridge(ctx.getApplicationContext());
            }
            if (!sharedRustDsp.isLive()) {
                sharedRustDsp.attach();
            }
            return sharedRustDsp;
        }
    }

    public static void ensureStarted(Context ctx) {
        try {
            ctx.getApplicationContext().startService(new Intent(ctx.getApplicationContext(), DolbyEngineService.class));
        } catch (Throwable ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Context app = getApplicationContext();
        DolbyBridge loader = new DolbyBridge(app, null);
        DirectDolbyEffect d = getDolby(app, loader.state);
        CivicDspBridge r = getRustDsp(app);
        Log.i(TAG, "Engines ready: dolbyLive=" + d.isLive() + " rustDspLive=" + r.isLive());
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    public static final class BootReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            ensureStarted(context);
        }
    }
}
