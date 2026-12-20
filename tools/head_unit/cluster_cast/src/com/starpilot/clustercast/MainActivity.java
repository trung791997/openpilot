package com.starpilot.clustercast;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

public final class MainActivity extends Activity {
  private static final int REQ_PROJ = 42;
  private static final String PREFS = "clustercast";

  private EditText hostEt, portEt, fpsEt, qualEt;
  private SeekBar cropSeek;
  private Spinner appSpin;
  private TextView statusTv, cropLabel;
  private final List<String> appLabels = new ArrayList<String>();
  private final List<String> appComponents = new ArrayList<String>();
  private final Handler ui = new Handler(Looper.getMainLooper());

  private final Runnable statusTick = new Runnable() {
    @Override
    public void run() {
      if (ShizukuBridge.isRunning()) {
        statusTv.setText("Shizuku VirtualDisplay active -> " + hostEt.getText() + ":" + portEt.getText());
      } else if (!"Idle".equals(StreamService.statusLine)) {
        statusTv.setText(StreamService.statusLine);
      }
      ui.postDelayed(this, 1000);
    }
  };

  @Override
  protected void onCreate(Bundle b) {
    super.onCreate(b);
    SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);

    ScrollView sv = new ScrollView(this);
    sv.setBackgroundColor(0xFF111318);
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setPadding(36, 48, 36, 48);
    sv.addView(root);

    TextView title = new TextView(this);
    title.setText("ClusterCast H.264 (576x192)");
    title.setTextSize(24);
    title.setTextColor(Color.WHITE);
    root.addView(title);

    statusTv = new TextView(this);
    statusTv.setText("Idle");
    statusTv.setTextSize(15);
    statusTv.setTextColor(0xFF66D9EF);
    statusTv.setPadding(0, 12, 0, 24);
    root.addView(statusTv);

    hostEt = labeledInput(root, "HU IP (auto-failover HUTEST5 / Tailscale)", p.getString("host", "192.168.77.1"));
    portEt = labeledInput(root, "Port", String.valueOf(p.getInt("port", 5290)));
    fpsEt = labeledInput(root, "FPS (1-60)", String.valueOf(p.getInt("fps", 60)));
    qualEt = labeledInput(root, "H.264 Quality (30-95, 60=2Mbps)", String.valueOf(p.getInt("quality", 60)));

    TextView appLbl = new TextView(this);
    appLbl.setText("App for Shizuku Virtual Display");
    appLbl.setTextColor(0xFFAAAAAA);
    appLbl.setPadding(0, 16, 0, 6);
    root.addView(appLbl);

    loadApps();
    appSpin = new Spinner(this);
    ArrayAdapter<String> ad = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, appLabels);
    appSpin.setAdapter(ad);
    String savedComp = p.getString("comp", "");
    int defIdx = 0;
    for (int i = 0; i < appComponents.size(); i++) {
      if (appComponents.get(i).equals(savedComp)) { defIdx = i; break; }
      if (savedComp.isEmpty() && (appComponents.get(i).contains("apps.maps") || appComponents.get(i).contains("waze"))) {
        defIdx = i;
      }
    }
    if (!appComponents.isEmpty()) appSpin.setSelection(defIdx);
    root.addView(appSpin);

    int savedCrop = p.getInt("crop_y", 50);
    cropLabel = new TextView(this);
    cropLabel.setText("MediaProjection vertical crop: " + savedCrop + "%");
    cropLabel.setTextColor(0xFFAAAAAA);
    cropLabel.setPadding(0, 20, 0, 4);
    root.addView(cropLabel);

    cropSeek = new SeekBar(this);
    cropSeek.setMax(100);
    cropSeek.setProgress(savedCrop);
    cropSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      @Override public void onProgressChanged(SeekBar s, int pr, boolean u) {
        cropLabel.setText("MediaProjection vertical crop: " + pr + "%");
      }
      @Override public void onStartTrackingTouch(SeekBar s) {}
      @Override public void onStopTrackingTouch(SeekBar s) {}
    });
    root.addView(cropSeek);

    Button shizukuBtn = actionButton(root, "Start Shizuku Virtual Display", 0xFF1E88E5);
    shizukuBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { startShizuku(); }
    });

    Button projBtn = actionButton(root, "Start Screen / Single-App Cast", 0xFF2E7D32);
    projBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { startProjection(); }
    });

    Button stopBtn = actionButton(root, "Stop Streaming", 0xFFC62828);
    stopBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { stopAll(); }
    });

    setContentView(sv);
  }

  @Override
  protected void onResume() {
    super.onResume();
    ui.post(statusTick);
  }

  @Override
  protected void onPause() {
    ui.removeCallbacks(statusTick);
    super.onPause();
  }

  private void loadApps() {
    PackageManager pm = getPackageManager();
    Intent q = new Intent(Intent.ACTION_MAIN);
    q.addCategory(Intent.CATEGORY_LAUNCHER);
    List<ResolveInfo> list = pm.queryIntentActivities(q, 0);
    Collections.sort(list, new Comparator<ResolveInfo>() {
      @Override public int compare(ResolveInfo a, ResolveInfo b) {
        return a.loadLabel(pm).toString().compareToIgnoreCase(b.loadLabel(pm).toString());
      }
    });
    for (ResolveInfo ri : list) {
      String label = ri.loadLabel(pm).toString();
      String comp = ri.activityInfo.packageName + "/" + ri.activityInfo.name;
      appLabels.add(label + " (" + ri.activityInfo.packageName + ")");
      appComponents.add(comp);
    }
  }

  private void savePrefs() {
    SharedPreferences.Editor e = getSharedPreferences(PREFS, MODE_PRIVATE).edit();
    e.putString("host", hostEt.getText().toString().trim());
    e.putInt("port", parseInt(portEt, 5290));
    e.putInt("fps", parseInt(fpsEt, 60));
    e.putInt("quality", parseInt(qualEt, 60));
    e.putInt("crop_y", cropSeek.getProgress());
    int idx = appSpin.getSelectedItemPosition();
    if (idx >= 0 && idx < appComponents.size()) e.putString("comp", appComponents.get(idx));
    e.apply();
  }

  private void startShizuku() {
    savePrefs();
    stopService(new Intent(this, StreamService.class));
    int idx = appSpin.getSelectedItemPosition();
    final String comp = (idx >= 0 && idx < appComponents.size()) ? appComponents.get(idx) : "-";
    final String host = hostEt.getText().toString().trim();
    final int port = parseInt(portEt, 5290);
    final int fps = parseInt(fpsEt, 60);
    final int qual = parseInt(qualEt, 60);
    statusTv.setText("Starting Shizuku VirtualDisplay...");
    new Thread(new Runnable() {
      @Override public void run() {
        final String res = ShizukuBridge.startVirtualDisplay(MainActivity.this, host, port, fps, qual, comp);
        ui.post(new Runnable() {
          @Override public void run() {
            statusTv.setText("ok".equals(res) ? "Started Shizuku VirtualDisplay (" + comp + ")" : res);
          }
        });
      }
    }, "cc-shizuku-start").start();
  }

  private void startProjection() {
    savePrefs();
    ShizukuBridge.stopVirtualDisplay();
    MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
    startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJ);
  }

  private void stopAll() {
    ShizukuBridge.stopVirtualDisplay();
    Intent stop = new Intent(this, StreamService.class);
    stop.setAction(StreamService.ACTION_STOP);
    startService(stop);
    statusTv.setText("Stopped");
  }

  @Override
  protected void onActivityResult(int req, int res, Intent data) {
    super.onActivityResult(req, res, data);
    if (req == REQ_PROJ && res == RESULT_OK && data != null) {
      Intent svc = new Intent(this, StreamService.class);
      svc.putExtra(StreamService.EXTRA_CODE, res);
      svc.putExtra(StreamService.EXTRA_DATA, data);
      svc.putExtra(StreamService.EXTRA_HOST, hostEt.getText().toString().trim());
      svc.putExtra(StreamService.EXTRA_PORT, parseInt(portEt, 5290));
      svc.putExtra(StreamService.EXTRA_FPS, parseInt(fpsEt, 60));
      svc.putExtra(StreamService.EXTRA_QUALITY, parseInt(qualEt, 60));
      svc.putExtra(StreamService.EXTRA_CROP_Y, cropSeek.getProgress());
      startForegroundService(svc);
    }
  }

  private EditText labeledInput(LinearLayout parent, String label, String def) {
    TextView tv = new TextView(this);
    tv.setText(label);
    tv.setTextColor(0xFFAAAAAA);
    tv.setPadding(0, 12, 0, 4);
    parent.addView(tv);
    EditText et = new EditText(this);
    et.setText(def);
    et.setTextColor(Color.WHITE);
    et.setBackgroundColor(0xFF1E222B);
    et.setPadding(20, 16, 20, 16);
    parent.addView(et);
    return et;
  }

  private Button actionButton(LinearLayout parent, String text, int color) {
    Button b = new Button(this);
    b.setText(text);
    b.setTextColor(Color.WHITE);
    b.setBackgroundColor(color);
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    lp.setMargins(0, 20, 0, 0);
    parent.addView(b, lp);
    return b;
  }

  private static int parseInt(EditText et, int def) {
    try { return Integer.parseInt(et.getText().toString().trim()); }
    catch (Throwable t) { return def; }
  }
}
