package com.starpilot.clustercast;

import android.Manifest;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;

// Auto-starts WifiBoostService when the Civic head unit (HandsFreeLink) connects over Bluetooth,
// and stops it immediately when HandsFreeLink disconnects (paired with NetworkCallback.onLost).
public final class CarBluetoothReceiver extends BroadcastReceiver {
  private static final String PREFS = "clustercast";
  private static final String KEY_AUTO_BOOST = "wifi_boost_auto";

  @Override
  public void onReceive(Context ctx, Intent intent) {
    if (ctx == null || intent == null) return;
    String action = intent.getAction();
    if (!BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)
        && !BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
      return;
    }
    BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
    if (dev == null) return;

    String name = safeDeviceName(ctx, dev);
    if (!isCarHeadUnitName(name)) return;

    if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
      SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
      if (!sp.getBoolean(KEY_AUTO_BOOST, true)) return;
      try {
        WifiBoostService.startAuto(ctx.getApplicationContext());
      } catch (Throwable ignored) {
      }
    } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
      if (WifiBoostService.running) {
        try {
          WifiBoostService.setEnabled(ctx.getApplicationContext(), false);
        } catch (Throwable ignored) {
        }
      }
    }
  }

  private static String safeDeviceName(Context ctx, BluetoothDevice dev) {
    if (Build.VERSION.SDK_INT >= 31
        && ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED) {
      return null;
    }
    try {
      return dev.getName();
    } catch (SecurityException ignored) {
      return null;
    }
  }

  static boolean isCarHeadUnitName(String name) {
    if (name == null) return false;
    String n = name.trim().toLowerCase();
    return n.contains("handsfreelink") || n.contains("honda") || n.contains("civic");
  }
}
