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
    private static final String ACTION_BOOT_APPLY = "com.starpilot.dolbycielo.ACTION_BOOT_APPLY";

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
        CivicDspBridge r = getRustDsp(app);
        boolean flatApplied = false;
        if (intent != null && ACTION_BOOT_APPLY.equals(intent.getAction()) && r.state.autoFlatEqOnBoot) {
            flatApplied = new FlatEqBridge(app).applyFlatEqNow();
        }
        DolbyBridge loader = new DolbyBridge(app, null);
        // Keep Dolby Atmos strictly synchronized with the chosen Surround System mode
        loader.state.powerOn = r.state.powerOn
                && (r.state.surroundMode == AudioEnginesState.SURROUND_DOLBY);
        DirectDolbyEffect d = getDolby(app, loader.state);
        if (d.isLive()) {
            d.applyState(loader.state);
        }
        Log.i(TAG, "Engines ready: dolbyLive=" + d.isLive()
                + " rustDspLive=" + r.isLive()
                + " flatBootSent=" + flatApplied
                + " surround=" + r.state.getActiveSurroundSummary()
                + " hf=" + r.state.getActiveHfSummary());
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    public static final class BootReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            try {
                Intent svc = new Intent(context.getApplicationContext(), DolbyEngineService.class);
                svc.setAction(ACTION_BOOT_APPLY);
                context.getApplicationContext().startService(svc);
            } catch (Throwable ignored) {
            }
        }
    }
}
