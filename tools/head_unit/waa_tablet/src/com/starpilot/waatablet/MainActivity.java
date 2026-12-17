package com.starpilot.waatablet;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity implements Log.Listener {
  private static final int REQ_PERMS = 1;
  private TextView logView;
  private ScrollView scroll;

  @Override
  protected void onCreate(Bundle b) {
    super.onCreate(b);
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setPadding(24, 24, 24, 24);
    LinearLayout row = new LinearLayout(this);
    row.setOrientation(LinearLayout.HORIZONTAL);
    Button start = new Button(this); start.setText("Start");
    Button stop = new Button(this); stop.setText("Stop");
    Button disc = new Button(this); disc.setText("Make discoverable");
    row.addView(start); row.addView(stop); row.addView(disc);
    root.addView(row);
    scroll = new ScrollView(this);
    logView = new TextView(this);
    logView.setTypeface(Typeface.MONOSPACE);
    logView.setTextSize(12);
    logView.setTextIsSelectable(true);
    scroll.addView(logView);
    root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));
    setContentView(root);

    start.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) {
        if (!hasAllPerms()) { requestPerms(); return; }
        startService();
      }
    });
    stop.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) { stopService(new Intent(MainActivity.this, WaaTabletService.class)); }
    });
    disc.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) {
        Intent i = new Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE);
        i.putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300);
        startActivity(i);
      }
    });
  }

  @Override protected void onResume() { super.onResume(); Log.setListener(this); }
  @Override protected void onPause() { super.onPause(); Log.setListener(null); }

  @Override
  public void onLine(String line) {
    logView.append(line + "\n");
    scroll.post(new Runnable() { public void run() { scroll.fullScroll(View.FOCUS_DOWN); } });
  }

  private List<String> perms() {
    List<String> p = new ArrayList<String>();
    p.add(Manifest.permission.BLUETOOTH_CONNECT);
    p.add(Manifest.permission.BLUETOOTH_ADVERTISE);
    p.add(Manifest.permission.BLUETOOTH_SCAN);
    p.add(Manifest.permission.ACCESS_FINE_LOCATION);
    if (Build.VERSION.SDK_INT >= 33) {
      p.add(Manifest.permission.NEARBY_WIFI_DEVICES);
      p.add(Manifest.permission.POST_NOTIFICATIONS);
    }
    return p;
  }

  private boolean hasAllPerms() {
    for (String p : perms()) {
      if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
    }
    return true;
  }

  private void requestPerms() {
    List<String> p = perms();
    requestPermissions(p.toArray(new String[0]), REQ_PERMS);
  }

  @Override
  public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
    if (code != REQ_PERMS) return;
    boolean ok = true;
    for (int i = 0; i < perms.length; i++) {
      if (results[i] != PackageManager.PERMISSION_GRANTED) {
        ok = false;
        Log.i("permission denied: " + perms[i]);
      }
    }
    if (ok) { Log.i("all permissions granted; tap Start"); }
  }

  private void startService() {
    startForegroundService(new Intent(this, WaaTabletService.class));
  }
}
