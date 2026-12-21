package com.starpilot.clustercast;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class MainActivity extends Activity {
  private static final int REQ_PROJ = 42;
  private static final String PREFS = "clustercast";
  private static final Pattern URL_PAT = Pattern.compile("(https?://\\S+|stremio://\\S+|vnd\\.youtube:\\S+|magnet:\\?\\S+)");

  // Android Auto Cielo (18.3) Material 3 Expressive palette
  private static final int BG_CANVAS = 0xFF161719;
  private static final int CARD_BG = 0xFF1F2124;
  private static final int FIELD_BG = 0xFF2A2D31;
  private static final int TEAL_FILL = 0xFF8CE0D0;
  private static final int TEAL_ON_FILL = 0xFF0D2421;
  private static final int TEAL_TONAL = 0xFF1E3A37;
  private static final int STONE_TONAL = 0xFF3E3B34;
  private static final int STONE_INK = 0xFFF5EFE6;
  private static final int DANGER_TONAL = 0xFF472A27;
  private static final int DANGER_INK = 0xFFFFB4AB;
  private static final int TEXT_MAIN = 0xFFF5F3EF;
  private static final int TEXT_MUTED = 0xFFA8A59E;

  private EditText hostEt, portEt, fpsEt, qualEt, urlEt;
  private SeekBar cropSeek;
  private Spinner appSpin;
  private TextView statusTv, statusBadge, cropValueTv;
  private TextView tabCastBtn, tabTuneBtn;
  private LinearLayout castPane;
  private View tunePane;
  private final List<String> appLabels = new ArrayList<String>();
  private final List<String> appComponents = new ArrayList<String>();
  private final Handler ui = new Handler(Looper.getMainLooper());

  private final Runnable statusTick = new Runnable() {
    @Override
    public void run() {
      if (ShizukuBridge.isRunning()) {
        int id = ShizukuBridge.readActiveDisplayId();
        String dStr = id > 0 ? " (display #" + id + ", screen-off safe)" : "";
        setStatus("Shizuku VirtualDisplay active" + dStr + " -> " + hostEt.getText() + ":" + portEt.getText(), true);
      } else if (!"Idle".equals(StreamService.statusLine)) {
        setStatus(StreamService.statusLine, true);
      }
      ui.postDelayed(this, 1000);
    }
  };

  @Override
  protected void onCreate(Bundle b) {
    super.onCreate(b);
    SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);

    ScrollView sv = new ScrollView(this);
    sv.setBackgroundColor(BG_CANVAS);
    sv.setFitsSystemWindows(true);

    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setPadding(dp(18), dp(46), dp(18), dp(36));
    sv.addView(root);

    // Expressive Header
    LinearLayout header = new LinearLayout(this);
    header.setOrientation(LinearLayout.HORIZONTAL);
    header.setGravity(Gravity.CENTER_VERTICAL);

    LinearLayout titleCol = new LinearLayout(this);
    titleCol.setOrientation(LinearLayout.VERTICAL);
    titleCol.addView(makeText("ClusterCast", 28, TEXT_MAIN, true));
    titleCol.addView(makeText("576×192 H.264 · Civic Cluster", 13, TEXT_MUTED, false));
    header.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    statusBadge = makeBadge("Idle", false);
    header.addView(statusBadge);
    root.addView(header);

    statusTv = makeText("Ready to stream to your 2019 Civic cluster", 12, TEAL_FILL, false);
    statusTv.setPadding(0, dp(8), 0, dp(12));
    root.addView(statusTv);

    // M3 Expressive Segmented Tab Bar: Cluster Cast | AA DPI
    LinearLayout tabBar = new LinearLayout(this);
    tabBar.setOrientation(LinearLayout.HORIZONTAL);
    tabBar.setPadding(dp(4), dp(4), dp(4), dp(4));
    tabBar.setBackground(roundRect(CARD_BG, dp(24)));
    LinearLayout.LayoutParams tbLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    tbLp.setMargins(0, 0, 0, dp(14));

    tabCastBtn = makeText("Cluster Cast", 13, TEAL_ON_FILL, true);
    tabCastBtn.setGravity(Gravity.CENTER);
    tabCastBtn.setPadding(0, dp(10), 0, dp(10));
    tabCastBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { selectTab(0); }
    });
    tabBar.addView(tabCastBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    tabTuneBtn = makeText("AA DPI", 13, TEXT_MUTED, true);
    tabTuneBtn.setGravity(Gravity.CENTER);
    tabTuneBtn.setPadding(0, dp(10), 0, dp(10));
    tabTuneBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { selectTab(1); }
    });
    tabBar.addView(tabTuneBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    root.addView(tabBar, tbLp);

    castPane = new LinearLayout(this);
    castPane.setOrientation(LinearLayout.VERTICAL);
    root.addView(castPane);

    // Card 1: Head Unit Endpoint & Encoder (compact 2-column rows)
    LinearLayout netCard = makeCard();
    netCard.addView(makeSectionTitle("Head Unit Target"));

    LinearLayout r1 = new LinearLayout(this);
    r1.setOrientation(LinearLayout.HORIZONTAL);
    LinearLayout hostBox = makeColumn(r1, 2.3f, 0);
    hostEt = labeledInput(hostBox, "HU IP / Tailscale", p.getString("host", "192.168.77.1"));
    LinearLayout portBox = makeColumn(r1, 1f, dp(10));
    portEt = labeledInput(portBox, "Port", String.valueOf(p.getInt("port", 5290)));
    netCard.addView(r1);

    LinearLayout r2 = new LinearLayout(this);
    r2.setOrientation(LinearLayout.HORIZONTAL);
    LinearLayout fpsBox = makeColumn(r2, 1f, 0);
    fpsEt = labeledInput(fpsBox, "FPS (1–60)", String.valueOf(p.getInt("fps", 60)));
    LinearLayout qualBox = makeColumn(r2, 1f, dp(10));
    qualEt = labeledInput(qualBox, "Quality (30–95)", String.valueOf(p.getInt("quality", 60)));
    netCard.addView(r2);
    castPane.addView(netCard);

    // Card 2: Screen-Off Shizuku Cast
    LinearLayout shizukuCard = makeCard();
    shizukuCard.addView(makeSectionTitle("Screen-Off Cast · Shizuku"));

    TextView appLbl = makeText("Virtual Display App", 12, TEXT_MUTED, false);
    appLbl.setPadding(0, dp(8), 0, dp(6));
    shizukuCard.addView(appLbl);

    loadApps();
    appSpin = new Spinner(this);
    appSpin.setBackground(roundRect(FIELD_BG, dp(16)));
    appSpin.setPadding(dp(10), dp(4), dp(10), dp(4));
    ArrayAdapter<String> ad = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, appLabels) {
      @Override
      public View getView(int position, View convertView, ViewGroup parent) {
        TextView tv = (TextView) super.getView(position, convertView, parent);
        tv.setTextColor(TEXT_MAIN);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setSingleLine(true);
        return tv;
      }
    };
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
    shizukuCard.addView(appSpin, new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, dp(46)));

    urlEt = labeledInput(shizukuCard, "Video URL (or Share → Cast to Cluster)", p.getString("last_url", ""));

    Button castUrlBtn = pillButton(shizukuCard, "Cast URL (Screen-Off Safe)", TEAL_FILL, TEAL_ON_FILL, dp(14));
    castUrlBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { castUrl(urlEt.getText().toString().trim()); }
    });

    Button shizukuBtn = pillButton(shizukuCard, "Start Virtual Display App", TEAL_TONAL, TEAL_FILL, dp(10));
    shizukuBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { startShizuku(); }
    });
    castPane.addView(shizukuCard);

    // Card 3: MediaProjection Mirror
    LinearLayout mirrorCard = makeCard();
    LinearLayout cropHeader = new LinearLayout(this);
    cropHeader.setOrientation(LinearLayout.HORIZONTAL);
    cropHeader.setGravity(Gravity.CENTER_VERTICAL);
    cropHeader.addView(makeSectionTitle("Mirror / Single-App Cast"),
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    int savedCrop = p.getInt("crop_y", 50);
    cropValueTv = makeText("Crop " + savedCrop + "%", 12, TEAL_FILL, true);
    cropHeader.addView(cropValueTv);
    mirrorCard.addView(cropHeader);

    cropSeek = new SeekBar(this);
    cropSeek.setMax(100);
    cropSeek.setProgress(savedCrop);
    cropSeek.setPadding(dp(2), dp(14), dp(2), dp(10));
    cropSeek.setProgressTintList(ColorStateList.valueOf(TEAL_FILL));
    cropSeek.setThumbTintList(ColorStateList.valueOf(TEAL_FILL));
    cropSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      @Override public void onProgressChanged(SeekBar s, int pr, boolean u) {
        cropValueTv.setText("Crop " + pr + "%");
      }
      @Override public void onStartTrackingTouch(SeekBar s) {}
      @Override public void onStopTrackingTouch(SeekBar s) {}
    });
    mirrorCard.addView(cropSeek);

    Button projBtn = pillButton(mirrorCard, "Start Screen / Single-App Cast", STONE_TONAL, STONE_INK, dp(8));
    projBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { startProjection(); }
    });
    castPane.addView(mirrorCard);

    // Stop button
    Button stopBtn = pillButton(castPane, "Stop Streaming", DANGER_TONAL, DANGER_INK, dp(4));
    stopBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { stopAll(); }
    });

    // AA DPI tab pane (merged from WAA Tune Phone)
    tunePane = new TuneTab(this).build(p.getString("host", "192.168.77.1"));
    root.addView(tunePane);

    selectTab(getIntent() != null && "dpi".equals(getIntent().getStringExtra("tab")) ? 1 : 0);

    setContentView(sv);
    handleIncomingIntent(getIntent());
  }

  private void selectTab(int idx) {
    boolean cast = (idx == 0);
    castPane.setVisibility(cast ? View.VISIBLE : View.GONE);
    tunePane.setVisibility(cast ? View.GONE : View.VISIBLE);
    tabCastBtn.setBackground(roundRect(cast ? TEAL_FILL : 0x00000000, dp(20)));
    tabCastBtn.setTextColor(cast ? TEAL_ON_FILL : TEXT_MUTED);
    tabTuneBtn.setBackground(roundRect(!cast ? TEAL_FILL : 0x00000000, dp(20)));
    tabTuneBtn.setTextColor(!cast ? TEAL_ON_FILL : TEXT_MUTED);
  }

  private void setStatus(String msg, boolean active) {
    statusTv.setText(msg);
    statusBadge.setText(active ? "LIVE" : "Idle");
    statusBadge.setBackground(roundRect(active ? TEAL_TONAL : FIELD_BG, dp(16)));
    statusBadge.setTextColor(active ? TEAL_FILL : TEXT_MUTED);
  }

  @Override
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    setIntent(intent);
    handleIncomingIntent(intent);
  }

  private void handleIncomingIntent(Intent intent) {
    if (intent == null) return;
    if (Intent.ACTION_SEND.equals(intent.getAction())) {
      String text = intent.getStringExtra(Intent.EXTRA_TEXT);
      if (text != null) {
        String url = extractUrl(text);
        if (url != null) {
          urlEt.setText(url);
          castUrl(url);
        } else {
          setStatus("No URL found in shared text", false);
        }
      }
    }
  }

  private static String extractUrl(String text) {
    Matcher m = URL_PAT.matcher(text);
    return m.find() ? m.group(1) : null;
  }

  private String pickPackageForUrl(String url) {
    String lower = url.toLowerCase();
    if (lower.contains("youtube.com") || lower.contains("youtu.be") || lower.startsWith("vnd.youtube:")) {
      String[] ytPkgs = new String[] {
          "app.rvx.android.youtube",
          "app.morphe.android.youtube",
          "app.revanced.android.youtube",
          "com.google.android.youtube"
      };
      PackageManager pm = getPackageManager();
      for (String pkg : ytPkgs) {
        try {
          pm.getPackageInfo(pkg, 0);
          return pkg;
        } catch (Throwable ignored) {}
      }
    } else if (lower.startsWith("stremio://") || lower.contains("strem.io") || lower.startsWith("magnet:")) {
      try {
        getPackageManager().getPackageInfo("com.stremio.one", 0);
        return "com.stremio.one";
      } catch (Throwable ignored) {}
    }
    return null;
  }

  private void castUrl(final String url) {
    if (url == null || url.isEmpty()) {
      setStatus("Enter or share a video URL first", false);
      return;
    }
    savePrefs();
    getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("last_url", url).apply();
    stopService(new Intent(this, StreamService.class));
    final String host = hostEt.getText().toString().trim();
    final int port = parseInt(portEt, 5290);
    final int fps = parseInt(fpsEt, 60);
    final int qual = parseInt(qualEt, 60);
    final String pkg = pickPackageForUrl(url);
    setStatus("Casting URL -> " + (pkg != null ? pkg : "default") + "...", true);
    new Thread(new Runnable() {
      @Override public void run() {
        final String res = ShizukuBridge.castUrl(MainActivity.this, host, port, fps, qual, url, pkg);
        ui.post(new Runnable() {
          @Override public void run() {
            setStatus("ok".equals(res) ? "Casting URL (screen-off safe): " + url : res, "ok".equals(res));
          }
        });
      }
    }, "cc-shizuku-url").start();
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
    setStatus("Starting Shizuku VirtualDisplay...", true);
    new Thread(new Runnable() {
      @Override public void run() {
        final String res = ShizukuBridge.startVirtualDisplay(MainActivity.this, host, port, fps, qual, comp);
        ui.post(new Runnable() {
          @Override public void run() {
            setStatus("ok".equals(res) ? "Started Shizuku VirtualDisplay (" + comp + ")" : res, "ok".equals(res));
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
    setStatus("Stopped", false);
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

  private LinearLayout makeCard() {
    LinearLayout card = new LinearLayout(this);
    card.setOrientation(LinearLayout.VERTICAL);
    card.setPadding(dp(16), dp(14), dp(16), dp(16));
    card.setBackground(roundRect(CARD_BG, dp(24)));
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    lp.setMargins(0, 0, 0, dp(12));
    card.setLayoutParams(lp);
    return card;
  }

  private LinearLayout makeColumn(LinearLayout row, float weight, int leftMarginPx) {
    LinearLayout col = new LinearLayout(this);
    col.setOrientation(LinearLayout.VERTICAL);
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
    lp.setMargins(leftMarginPx, 0, 0, 0);
    row.addView(col, lp);
    return col;
  }

  private TextView makeSectionTitle(String text) {
    return makeText(text, 15, TEXT_MAIN, true);
  }

  private TextView makeBadge(String text, boolean active) {
    TextView tv = makeText(text, 11, active ? TEAL_FILL : TEXT_MUTED, true);
    tv.setPadding(dp(12), dp(6), dp(12), dp(6));
    tv.setBackground(roundRect(active ? TEAL_TONAL : FIELD_BG, dp(16)));
    return tv;
  }

  private EditText labeledInput(LinearLayout parent, String label, String def) {
    TextView tv = makeText(label, 12, TEXT_MUTED, false);
    tv.setPadding(0, dp(10), 0, dp(5));
    parent.addView(tv);
    EditText et = new EditText(this);
    et.setText(def);
    et.setSingleLine(true);
    et.setTextColor(TEXT_MAIN);
    et.setHintTextColor(TEXT_MUTED);
    et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
    et.setBackground(roundRect(FIELD_BG, dp(16)));
    et.setPadding(dp(14), dp(11), dp(14), dp(11));
    parent.addView(et);
    return et;
  }

  private Button pillButton(LinearLayout parent, String text, int bg, int fg, int topMarginPx) {
    Button b = new Button(this);
    b.setText(text);
    b.setAllCaps(false);
    b.setTextColor(fg);
    b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
    b.setTypeface(Typeface.DEFAULT_BOLD);
    b.setBackground(roundRect(bg, dp(24)));
    b.setPadding(dp(16), dp(13), dp(16), dp(13));
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    lp.setMargins(0, topMarginPx, 0, 0);
    parent.addView(b, lp);
    return b;
  }

  private TextView makeText(String s, float sp, int color, boolean bold) {
    TextView tv = new TextView(this);
    tv.setText(s);
    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
    tv.setTextColor(color);
    if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
    return tv;
  }

  private GradientDrawable roundRect(int color, float radiusPx) {
    GradientDrawable gd = new GradientDrawable();
    gd.setColor(color);
    gd.setCornerRadius(radiusPx);
    return gd;
  }

  private int dp(int v) {
    return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
  }

  private static int parseInt(EditText et, int def) {
    try { return Integer.parseInt(et.getText().toString().trim()); }
    catch (Throwable t) { return def; }
  }
}
