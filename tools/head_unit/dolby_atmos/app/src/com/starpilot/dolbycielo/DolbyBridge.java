package com.starpilot.dolbycielo;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.dolby.DsClientSettings;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.List;

/**
 * Direct API 17 Binder client for HTC/Dolby DAX1 com.atmos.DsService ("android.dolby.IDs").
 * Transaction codes verified directly from Atmos.apk IDs$Stub$Proxy DEX.
 * Gracefully falls back to SharedPreferences-backed Preview mode when DsService is absent.
 */
public final class DolbyBridge {
    private static final String IDS_DESCRIPTOR = "android.dolby.IDs";
    private static final String CB_DESCRIPTOR = "android.dolby.IDsServiceCallbacks";
    private static final String PREFS = "dolby_cielo_state";

    // Exact IDs$Stub$Proxy transaction codes
    private static final int TX_SET_DS_ON = 1;
    private static final int TX_GET_DS_ON = 2;
    private static final int TX_GET_PROFILE_NAMES = 5;
    private static final int TX_GET_BAND_COUNT = 6;
    private static final int TX_GET_BAND_FREQS = 7;
    private static final int TX_SET_SELECTED_PROFILE = 8;
    private static final int TX_GET_SELECTED_PROFILE = 9;
    private static final int TX_SET_PROFILE_SETTINGS = 10;
    private static final int TX_GET_PROFILE_SETTINGS = 11;
    private static final int TX_RESET_PROFILE = 12;
    private static final int TX_SET_IEQ_PRESET = 17;
    private static final int TX_GET_IEQ_PRESET = 18;
    private static final int TX_SET_GEQ = 20;
    private static final int TX_GET_GEQ = 21;
    private static final int TX_REGISTER_CB = 27;
    private static final int TX_UNREGISTER_CB = 28;
    private static final int TX_REGISTER_VIS = 29;
    private static final int TX_UNREGISTER_VIS = 30;

    // Exact IDsServiceCallbacks transaction codes
    private static final int CB_ON_DS_ON = 1;
    private static final int CB_ON_PROFILE_SELECTED = 2;
    private static final int CB_ON_PROFILE_SETTINGS_CHANGED = 3;
    private static final int CB_ON_PROFILE_NAME_CHANGED = 4;
    private static final int CB_ON_VISUALIZER_UPDATED = 5;
    private static final int CB_ON_VISUALIZER_SUSPENDED = 6;
    private static final int CB_ON_EQ_SETTINGS_CHANGED = 7;
    private static final int CB_ON_DS_AP_PARAM_CHANGE = 8;

    public interface Listener {
        void onStateChanged();
        void onVisualizerFrame(float[] gainsDb, float[] excitationsDb);
    }

    public static final class ChainStatus {
        public boolean dolbyInConf;
        public boolean v4aInConf;
        public boolean civicDspInConf;
    }

    private final Context ctx;
    private final Listener listener;
    private final SharedPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final int clientHandle;

    public final DolbyState state = new DolbyState();
    public final String[] profileNames = DolbyState.PROFILE_NAMES.clone();
    public final int[] bandFreqs = DolbyState.DEFAULT_BAND_FREQS.clone();

    private IBinder remote;
    private boolean bound;
    private boolean visualizerRegistered;
    private DirectDolbyEffect directFx;

    private final Binder callbackBinder = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == INTERFACE_TRANSACTION) {
                if (reply != null) reply.writeString(CB_DESCRIPTOR);
                return true;
            }
            switch (code) {
                case CB_ON_DS_ON: {
                    data.enforceInterface(CB_DESCRIPTOR);
                    final boolean on = data.readInt() != 0;
                    if (reply != null) reply.writeNoException();
                    mainHandler.post(new Runnable() {
                        @Override public void run() {
                            state.powerOn = on;
                            listener.onStateChanged();
                        }
                    });
                    return true;
                }
                case CB_ON_PROFILE_SELECTED: {
                    data.enforceInterface(CB_DESCRIPTOR);
                    final int prof = data.readInt();
                    if (reply != null) reply.writeNoException();
                    mainHandler.post(new Runnable() {
                        @Override public void run() {
                            state.selectedProfile = DolbyState.clampProfile(prof);
                            syncProfileFromService(state.selectedProfile);
                            listener.onStateChanged();
                        }
                    });
                    return true;
                }
                case CB_ON_PROFILE_SETTINGS_CHANGED:
                case CB_ON_EQ_SETTINGS_CHANGED: {
                    data.enforceInterface(CB_DESCRIPTOR);
                    final int prof = data.readInt();
                    if (code == CB_ON_EQ_SETTINGS_CHANGED) data.readInt();
                    if (reply != null) reply.writeNoException();
                    mainHandler.post(new Runnable() {
                        @Override public void run() {
                            if (prof == state.selectedProfile) {
                                syncProfileFromService(prof);
                                listener.onStateChanged();
                            }
                        }
                    });
                    return true;
                }
                case CB_ON_PROFILE_NAME_CHANGED: {
                    data.enforceInterface(CB_DESCRIPTOR);
                    final int prof = data.readInt();
                    final String nm = data.readString();
                    if (reply != null) reply.writeNoException();
                    if (prof >= 0 && prof < profileNames.length && nm != null && nm.length() > 0) {
                        mainHandler.post(new Runnable() {
                            @Override public void run() {
                                profileNames[prof] = nm;
                                listener.onStateChanged();
                            }
                        });
                    }
                    return true;
                }
                case CB_ON_VISUALIZER_UPDATED: {
                    data.enforceInterface(CB_DESCRIPTOR);
                    final float[] gains = data.createFloatArray();
                    final float[] exc = data.createFloatArray();
                    if (reply != null) reply.writeNoException();
                    if (gains != null) {
                        mainHandler.post(new Runnable() {
                            @Override public void run() {
                                listener.onVisualizerFrame(gains, exc);
                            }
                        });
                    }
                    return true;
                }
                case CB_ON_VISUALIZER_SUSPENDED: {
                    data.enforceInterface(CB_DESCRIPTOR);
                    final boolean suspended = data.readInt() != 0;
                    if (reply != null) reply.writeNoException();
                    if (suspended) {
                        mainHandler.post(new Runnable() {
                            @Override public void run() {
                                listener.onVisualizerFrame(null, null);
                            }
                        });
                    }
                    return true;
                }
                case CB_ON_DS_AP_PARAM_CHANGE: {
                    data.enforceInterface(CB_DESCRIPTOR);
                    data.readInt();
                    data.readString();
                    if (reply != null) reply.writeNoException();
                    return true;
                }
                default:
                    return super.onTransact(code, data, reply, flags);
            }
        }
    };

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            remote = service;
            registerCallback();
            syncAllFromService();
            listener.onStateChanged();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            remote = null;
            visualizerRegistered = false;
            listener.onStateChanged();
        }
    };

    public DolbyBridge(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
        this.prefs = this.ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.clientHandle = System.identityHashCode(this);
        loadLocalPrefs();
    }

    public boolean isLiveEngine() {
        return (directFx != null && directFx.isLive()) || (remote != null && remote.isBinderAlive());
    }

    public boolean isDirectNativeEngine() {
        return directFx != null && directFx.isLive();
    }

    public void bind() {
        // Primary path on Android 4.2.2 (API 17): direct Session 0 AudioEffect driver
        // via Rust libdlbatmos_v2.so — zero dependency on Android 5.0+ Atmos.apk.
        DolbyEngineService.ensureStarted(ctx);
        directFx = DolbyEngineService.getDolby(ctx, state);
        if (directFx != null && directFx.isLive()) {
            directFx.applyState(state);
            if (listener != null) listener.onStateChanged();
            return;
        }
        if (bound) return;
        Intent intent = resolveServiceIntent();
        if (intent == null) {
            if (listener != null) listener.onStateChanged();
            return;
        }
        try {
            bound = ctx.bindService(intent, conn, Context.BIND_AUTO_CREATE);
        } catch (Throwable ignored) {
            bound = false;
        }
        if (!bound && listener != null) {
            listener.onStateChanged();
        }
    }

    public void unbind() {
        setVisualizerEnabled(false);
        unregisterCallback();
        if (bound) {
            try {
                ctx.unbindService(conn);
            } catch (Throwable ignored) {
            }
            bound = false;
        }
        remote = null;
        // Intentionally do NOT release directFx here — DolbyEngineService keeps
        // Session 0 Dolby Atmos active in the background after the UI closes.
        directFx = null;
    }

    private Intent resolveServiceIntent() {
        Intent q = new Intent(IDS_DESCRIPTOR);
        try {
            PackageManager pm = ctx.getPackageManager();
            List<ResolveInfo> list = pm.queryIntentServices(q, 0);
            if (list != null && list.size() > 0 && list.get(0).serviceInfo != null) {
                ResolveInfo ri = list.get(0);
                q.setComponent(new ComponentName(ri.serviceInfo.packageName, ri.serviceInfo.name));
                return q;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public void setVisualizerEnabled(boolean enable) {
        if (remote == null || !remote.isBinderAlive()) {
            visualizerRegistered = false;
            return;
        }
        if (enable == visualizerRegistered) return;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IDS_DESCRIPTOR);
            data.writeInt(clientHandle);
            remote.transact(enable ? TX_REGISTER_VIS : TX_UNREGISTER_VIS, data, reply, 0);
            reply.readException();
            visualizerRegistered = enable;
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void registerCallback() {
        if (remote == null || !remote.isBinderAlive()) return;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IDS_DESCRIPTOR);
            data.writeStrongBinder(callbackBinder);
            data.writeInt(clientHandle);
            remote.transact(TX_REGISTER_CB, data, reply, 0);
            reply.readException();
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void unregisterCallback() {
        if (remote == null || !remote.isBinderAlive()) return;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IDS_DESCRIPTOR);
            data.writeStrongBinder(callbackBinder);
            remote.transact(TX_UNREGISTER_CB, data, reply, 0);
            reply.readException();
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    public void syncAllFromService() {
        if (remote == null || !remote.isBinderAlive()) return;
        boolean[] on = new boolean[1];
        if (txGetBool(TX_GET_DS_ON, on) == 0) {
            state.powerOn = on[0];
        }
        int[] sel = new int[1];
        if (txGetInt(TX_GET_SELECTED_PROFILE, sel) == 0) {
            state.selectedProfile = DolbyState.clampProfile(sel[0]);
        }
        int[] cnt = new int[1];
        if (txGetInt(TX_GET_BAND_COUNT, cnt) == 0 && cnt[0] == DolbyState.BAND_COUNT) {
            int[] freqs = new int[DolbyState.BAND_COUNT];
            if (txGetInt(TX_GET_BAND_FREQS, freqs) == 0 && freqs[0] > 0) {
                System.arraycopy(freqs, 0, bandFreqs, 0, DolbyState.BAND_COUNT);
            }
        }
        String[] names = new String[DolbyState.PROFILE_COUNT];
        if (txGetStringArray(TX_GET_PROFILE_NAMES, names) == 0) {
            for (int i = 0; i < DolbyState.PROFILE_COUNT; i++) {
                if (names[i] != null && names[i].length() > 0) {
                    profileNames[i] = names[i];
                }
            }
        }
        for (int i = 0; i < DolbyState.PROFILE_COUNT; i++) {
            syncProfileFromService(i);
        }
        saveLocalPrefs();
    }

    private void syncProfileFromService(int profile) {
        if (!isLiveEngine()) return;
        int p = DolbyState.clampProfile(profile);
        DolbyState.ProfileData pd = state.profiles[p];
        DsClientSettings[] arr = new DsClientSettings[1];
        if (txGetProfileSettings(p, arr) == 0 && arr[0] != null) {
            pd.geqOn = arr[0].getGeqOn();
            pd.dialogueOn = arr[0].getDialogEnhancerOn();
            pd.levelerOn = arr[0].getVolumeLevellerOn();
            pd.surroundOn = arr[0].getSpeakerVirtualizerOn() || arr[0].getHeadphoneVirtualizerOn();
        }
        int[] ieq = new int[1];
        if (txGetIeqPreset(p, ieq) == 0) {
            pd.ieqPreset = DolbyState.clampIeq(ieq[0]);
        }
        float[] gains = new float[DolbyState.BAND_COUNT];
        if (txGetGeq(p, pd.ieqPreset, gains) == 0) {
            for (int i = 0; i < DolbyState.BAND_COUNT; i++) {
                pd.geq[i] = DolbyState.clampDb(gains[i]);
            }
        }
    }

    public void setPower(boolean on) {
        state.powerOn = on;
        saveLocalPrefs();
        if (isDirectNativeEngine()) {
            directFx.setPower(on);
            return;
        }
        if (remote == null || !remote.isBinderAlive()) return;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IDS_DESCRIPTOR);
            data.writeInt(clientHandle);
            data.writeInt(on ? 1 : 0);
            remote.transact(TX_SET_DS_ON, data, reply, 0);
            reply.readException();
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    public void selectProfile(int profile) {
        int p = DolbyState.clampProfile(profile);
        state.selectedProfile = p;
        saveLocalPrefs();
        if (isDirectNativeEngine()) {
            directFx.applyState(state);
            return;
        }
        if (remote == null || !remote.isBinderAlive()) return;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IDS_DESCRIPTOR);
            data.writeInt(clientHandle);
            data.writeInt(p);
            remote.transact(TX_SET_SELECTED_PROFILE, data, reply, 0);
            reply.readException();
            syncProfileFromService(p);
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    public void setIeqPreset(int preset) {
        int p = state.selectedProfile;
        int pr = DolbyState.clampIeq(preset);
        state.profiles[p].ieqPreset = pr;
        saveLocalPrefs();
        if (isDirectNativeEngine()) {
            directFx.applyState(state);
            return;
        }
        if (remote == null || !remote.isBinderAlive()) return;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IDS_DESCRIPTOR);
            data.writeInt(clientHandle);
            data.writeInt(p);
            data.writeInt(pr);
            remote.transact(TX_SET_IEQ_PRESET, data, reply, 0);
            reply.readException();
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    public void pushCurrentSettings() {
        int p = state.selectedProfile;
        DolbyState.ProfileData pd = state.profiles[p];
        saveLocalPrefs();
        if (isDirectNativeEngine()) {
            directFx.applyState(state);
            return;
        }
        if (remote == null || !remote.isBinderAlive()) return;
        DsClientSettings s = new DsClientSettings();
        s.setGeqOn(pd.geqOn);
        s.setDialogEnhancerOn(pd.dialogueOn);
        s.setVolumeLevellerOn(pd.levelerOn);
        s.setSpeakerVirtualizerOn(pd.surroundOn);
        s.setHeadphoneVirtualizerOn(pd.surroundOn);
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IDS_DESCRIPTOR);
            data.writeInt(clientHandle);
            data.writeInt(p);
            data.writeInt(1);
            s.writeToParcel(data, 0);
            remote.transact(TX_SET_PROFILE_SETTINGS, data, reply, 0);
            reply.readException();
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    public void pushGeq(boolean persist) {
        int p = state.selectedProfile;
        DolbyState.ProfileData pd = state.profiles[p];
        if (persist) saveProfilePrefs(p);
        if (isDirectNativeEngine()) {
            directFx.applyState(state);
            return;
        }
        if (remote == null || !remote.isBinderAlive()) return;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IDS_DESCRIPTOR);
            data.writeInt(clientHandle);
            data.writeInt(p);
            data.writeInt(pd.ieqPreset);
            data.writeFloatArray(pd.geq);
            remote.transact(TX_SET_GEQ, data, reply, 0);
            reply.readException();
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    public void resetCurrentProfile() {
        int p = state.selectedProfile;
        state.resetCurrentProfile();
        saveLocalPrefs();
        if (isDirectNativeEngine()) {
            directFx.applyState(state);
            return;
        }
        if (remote == null || !remote.isBinderAlive()) return;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IDS_DESCRIPTOR);
            data.writeInt(clientHandle);
            data.writeInt(p);
            remote.transact(TX_RESET_PROFILE, data, reply, 0);
            reply.readException();
            syncProfileFromService(p);
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private int txGetBool(int code, boolean[] out) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IDS_DESCRIPTOR);
            data.writeInt(out.length);
            remote.transact(code, data, reply, 0);
            reply.readException();
            int rc = reply.readInt();
            reply.readBooleanArray(out);
            return rc;
        } catch (Throwable t) {
            return -1;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private int txGetInt(int code, int[] out) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IDS_DESCRIPTOR);
            data.writeInt(out.length);
            remote.transact(code, data, reply, 0);
            reply.readException();
            int rc = reply.readInt();
            reply.readIntArray(out);
            return rc;
        } catch (Throwable t) {
            return -1;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private int txGetStringArray(int code, String[] out) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IDS_DESCRIPTOR);
            data.writeInt(out.length);
            remote.transact(code, data, reply, 0);
            reply.readException();
            int rc = reply.readInt();
            reply.readStringArray(out);
            return rc;
        } catch (Throwable t) {
            return -1;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private int txGetProfileSettings(int profile, DsClientSettings[] out) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IDS_DESCRIPTOR);
            data.writeInt(profile);
            data.writeInt(out.length);
            remote.transact(TX_GET_PROFILE_SETTINGS, data, reply, 0);
            reply.readException();
            int rc = reply.readInt();
            reply.readTypedArray(out, DsClientSettings.CREATOR);
            return rc;
        } catch (Throwable t) {
            return -1;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private int txGetIeqPreset(int profile, int[] out) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IDS_DESCRIPTOR);
            data.writeInt(profile);
            data.writeInt(out.length);
            remote.transact(TX_GET_IEQ_PRESET, data, reply, 0);
            reply.readException();
            int rc = reply.readInt();
            reply.readIntArray(out);
            return rc;
        } catch (Throwable t) {
            return -1;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private int txGetGeq(int profile, int preset, float[] out) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IDS_DESCRIPTOR);
            data.writeInt(profile);
            data.writeInt(preset);
            data.writeInt(out.length);
            remote.transact(TX_GET_GEQ, data, reply, 0);
            reply.readException();
            int rc = reply.readInt();
            reply.readFloatArray(out);
            return rc;
        } catch (Throwable t) {
            return -1;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    public static ChainStatus readChainStatus() {
        ChainStatus cs = new ChainStatus();
        String[] paths = {"/system/etc/audio_effects.conf", "/vendor/etc/audio_effects.conf"};
        for (int i = 0; i < paths.length; i++) {
            File f = new File(paths[i]);
            if (!f.exists() || !f.canRead()) continue;
            BufferedReader br = null;
            try {
                br = new BufferedReader(new FileReader(f));
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.indexOf("9d4921da-8225-4f29-aefa-39537a041337") >= 0) cs.dolbyInConf = true;
                    if (line.indexOf("41d3c987-e6cf-11e3-a88a-11aba5d5c51b") >= 0) cs.v4aInConf = true;
                    if (line.indexOf("9c4d10c0-4800-4a17-b100-00c171cd5001") >= 0) cs.civicDspInConf = true;
                }
            } catch (Throwable ignored) {
            } finally {
                if (br != null) {
                    try { br.close(); } catch (Throwable ignored) {}
                }
            }
        }
        return cs;
    }

    private void loadLocalPrefs() {
        state.powerOn = prefs.getBoolean("power", true);
        state.selectedProfile = DolbyState.clampProfile(prefs.getInt("profile", 1));
        for (int i = 0; i < DolbyState.PROFILE_COUNT; i++) {
            DolbyState.ProfileData def = DolbyState.defaultProfile(i);
            DolbyState.ProfileData pd = state.profiles[i];
            String pfx = "p" + i + "_";
            pd.geqOn = prefs.getBoolean(pfx + "geq_on", def.geqOn);
            pd.dialogueOn = prefs.getBoolean(pfx + "dlg", def.dialogueOn);
            pd.levelerOn = prefs.getBoolean(pfx + "lvl", def.levelerOn);
            pd.surroundOn = prefs.getBoolean(pfx + "sur", def.surroundOn);
            pd.ieqPreset = DolbyState.clampIeq(prefs.getInt(pfx + "ieq", def.ieqPreset));
            DolbyState.decodeGeq(prefs.getString(pfx + "geq", null), pd.geq);
        }
    }

    private void saveProfilePrefs(int i) {
        DolbyState.ProfileData pd = state.profiles[DolbyState.clampProfile(i)];
        String pfx = "p" + i + "_";
        prefs.edit()
                .putBoolean("power", state.powerOn)
                .putInt("profile", state.selectedProfile)
                .putBoolean(pfx + "geq_on", pd.geqOn)
                .putBoolean(pfx + "dlg", pd.dialogueOn)
                .putBoolean(pfx + "lvl", pd.levelerOn)
                .putBoolean(pfx + "sur", pd.surroundOn)
                .putInt(pfx + "ieq", pd.ieqPreset)
                .putString(pfx + "geq", DolbyState.encodeGeq(pd.geq))
                .apply();
    }

    private void saveLocalPrefs() {
        SharedPreferences.Editor ed = prefs.edit();
        ed.putBoolean("power", state.powerOn);
        ed.putInt("profile", state.selectedProfile);
        for (int i = 0; i < DolbyState.PROFILE_COUNT; i++) {
            DolbyState.ProfileData pd = state.profiles[i];
            String pfx = "p" + i + "_";
            ed.putBoolean(pfx + "geq_on", pd.geqOn);
            ed.putBoolean(pfx + "dlg", pd.dialogueOn);
            ed.putBoolean(pfx + "lvl", pd.levelerOn);
            ed.putBoolean(pfx + "sur", pd.surroundOn);
            ed.putInt(pfx + "ieq", pd.ieqPreset);
            ed.putString(pfx + "geq", DolbyState.encodeGeq(pd.geq));
        }
        ed.apply();
    }
}
