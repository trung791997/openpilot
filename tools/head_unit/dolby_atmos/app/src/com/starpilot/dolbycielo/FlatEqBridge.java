package com.starpilot.dolbycielo;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Safe bridge to CivicAudioCtl (com.starpilot.civicaudioctl.AudioCtlService) for applying
 * Honda MY16ADA Flat EQ (startDiagAudioAdjustment(6)) as the acoustic base layer,
 * and persisting/notifying real sub-CPU ACK callbacks (ACTION_FLATEQ_RESULT).
 * Strictly sends only mode=6 (FLAT_EQ) and auto=0|1 — never speaker test or EEPROM writes.
 */
public final class FlatEqBridge {
    public static final String ACTION_FLATEQ_RESULT = "com.starpilot.civicaudioctl.ACTION_FLATEQ_RESULT";
    private static final String CTL_PKG = "com.starpilot.civicaudioctl";
    private static final String CTL_CLS = CTL_PKG + ".AudioCtlService";

    private static final String PREFS = "cielo_flateq_ack_v1";
    private static final String KEY_ACK_OK = "ack_ok";
    private static final String KEY_ACK_STATUS = "ack_status";
    private static final String KEY_ACK_MODE = "ack_mode";
    private static final String KEY_ACK_TS = "ack_ts";

    public static final int ACK_NONE = 0;
    public static final int ACK_OK = 1;
    public static final int ACK_FAILED = 2;

    public static final class AckInfo {
        public final int state;
        public final int status;
        public final int mode;
        public final long timestampMs;

        public AckInfo(int state, int status, int mode, long timestampMs) {
            this.state = state;
            this.status = status;
            this.mode = mode;
            this.timestampMs = timestampMs;
        }

        public String formatTime() {
            if (timestampMs <= 0L) return "";
            return new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date(timestampMs));
        }
    }

    public interface AckListener {
        void onFlatEqAck(AckInfo info);
    }

    private static volatile AckListener liveListener;
    private final Context ctx;

    public FlatEqBridge(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    public static void setAckListener(AckListener listener) {
        liveListener = listener;
    }

    public boolean isInstalled() {
        try {
            ctx.getPackageManager().getPackageInfo(CTL_PKG, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    public AckInfo getLastAck() {
        return readLastAck(ctx);
    }

    public static AckInfo readLastAck(Context context) {
        SharedPreferences sp = context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long ts = sp.getLong(KEY_ACK_TS, 0L);
        if (ts <= 0L) {
            return new AckInfo(ACK_NONE, -1, 6, 0L);
        }
        boolean ok = sp.getBoolean(KEY_ACK_OK, false);
        int status = sp.getInt(KEY_ACK_STATUS, -1);
        int mode = sp.getInt(KEY_ACK_MODE, 6);
        return new AckInfo(ok ? ACK_OK : ACK_FAILED, status, mode, ts);
    }

    static void recordAck(Context context, boolean ok, int status, int mode, long ts) {
        long safeTs = ts > 0L ? ts : System.currentTimeMillis();
        SharedPreferences sp = context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        sp.edit()
                .putBoolean(KEY_ACK_OK, ok)
                .putInt(KEY_ACK_STATUS, status)
                .putInt(KEY_ACK_MODE, mode)
                .putLong(KEY_ACK_TS, safeTs)
                .apply();
        AckListener l = liveListener;
        if (l != null) {
            l.onFlatEqAck(new AckInfo(ok ? ACK_OK : ACK_FAILED, status, mode, safeTs));
        }
    }

    /** Triggers MY16ADA Flat EQ (mode 6) via CivicAudioCtl. Returns true if service intent started. */
    public boolean applyFlatEqNow() {
        if (!isInstalled()) return false;
        try {
            Intent i = new Intent();
            i.setComponent(new ComponentName(CTL_PKG, CTL_CLS));
            i.putExtra("cmd", "flateq");
            i.putExtra("mode", 6);
            return ctx.startService(i) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Enables or disables CivicAudioCtl auto Flat EQ on boot / ACC wake. */
    public boolean setAutoOnBoot(boolean enabled) {
        if (!isInstalled()) return false;
        try {
            Intent i = new Intent();
            i.setComponent(new ComponentName(CTL_PKG, CTL_CLS));
            i.putExtra("cmd", "auto");
            i.putExtra("val", enabled ? 1 : 0);
            return ctx.startService(i) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Manifest receiver that persists MY16ADA sub-CPU ACK even when MainActivity is closed. */
    public static final class AckReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !ACTION_FLATEQ_RESULT.equals(intent.getAction())) return;
            int mode = intent.getIntExtra("mode", 6);
            if (mode != 6 && mode != 8) return;
            boolean ok = intent.getBooleanExtra("ok", false);
            int status = intent.getIntExtra("status", -1);
            long ts = intent.getLongExtra("timestamp_ms", System.currentTimeMillis());
            recordAck(context, ok, status, mode, ts);
        }
    }
}
