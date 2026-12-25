package com.starpilot.civicaudioctl;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

/**
 * Re-applies Flat EQ (mode 6) automatically on cold boot, ACC wake
 * (ACTION_HMI_SERVICE_START/RESTART), and sub-CPU reset (ACTION_SYSCOM_RESET).
 */
public class BootReceiver extends BroadcastReceiver {
  private static final String TAG = "CivicAudioCtl";

  @Override
  public void onReceive(Context context, Intent intent) {
    String action = intent != null ? intent.getAction() : null;
    if (action == null) return;

    SharedPreferences prefs = context.getSharedPreferences(
        AudioCtlService.PREFS_NAME, Context.MODE_PRIVATE);
    if (!prefs.getBoolean(AudioCtlService.KEY_AUTO_FLATEQ, true)) {
      Log.i(TAG, "Auto Flat EQ disabled; ignoring " + action);
      return;
    }

    Log.i(TAG, "Auto-triggering Flat EQ on " + action);
    Intent svc = new Intent(context, AudioCtlService.class);
    svc.putExtra("cmd", "flateq_boot");
    svc.putExtra("trigger", action);
    context.startService(svc);
  }
}
