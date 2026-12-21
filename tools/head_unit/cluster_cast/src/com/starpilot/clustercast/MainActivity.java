package com.starpilot.clustercast;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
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

public final class MainActivity extends Activity implements SourceTab.Listener {
  private static final int REQ_PROJ = 42;
  private static final String PREFS = "clustercast";
  private static final Pattern URL_PAT = Pattern.compile("(https?://\\S+|stremio://\\S+|vnd\\.youtube:\\S+|magnet:\\?\\S+)");

  private EditText hostEt, portEt, fpsEt, qualEt, urlEt;
  private SeekBar cropSeek;
  private Spinner appSpin;
  private TextView statusTv, statusBadge, cropValueTv, modePillAa, modePillSp;
  private TextView tabCastBtn, tabTuneBtn, tabSourceBtn;
  private Button castUrlBtn, shizukuBtn;
  private UiKit.ClusterStripView clusterPreview;
  private LinearLayout castPane;
  private View tunePane, sourcePane;
  private TuneTab tuneTab;
  private SourceTab sourceTab;

  private int activeTab = 0;
  private boolean starPortMode = false;
  private boolean isLive = false;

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
    starPortMode = p.getBoolean("source_starport", false);

    ScrollView sv = new ScrollView(this);
    sv.setBackgroundColor(UiKit.BG_CANVAS);
    sv.setFitsSystemWindows(true);
    sv.setFillViewport(true);

    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    // Extra bottom padding (64dp) so 3-button nav bar never clips footer status
    root.setPadding(UiKit.dp(this, 16), UiKit.dp(this, 44), UiKit.dp(this, 16), UiKit.dp(this, 64));
    sv.addView(root);

    // Expressive Civic Cockpit Hero Header
    LinearLayout hero = UiKit.makeCard(this, 28, UiKit.CARD_BG, UiKit.HAIRLINE);
    LinearLayout topRow = new LinearLayout(this);
    topRow.setOrientation(LinearLayout.HORIZONTAL);
    topRow.setGravity(Gravity.CENTER_VERTICAL);

    LinearLayout titleCol = new LinearLayout(this);
    titleCol.setOrientation(LinearLayout.VERTICAL);
    titleCol.addView(UiKit.makeText(this, "ClusterCast", 26, UiKit.TEXT_MAIN, true));
    titleCol.addView(UiKit.makeText(this, "2019 Civic · Cockpit Control", 12, UiKit.TEXT_MUTED, false));
    topRow.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    statusBadge = UiKit.makeBadge(this, "IDLE", UiKit.FIELD_BG, UiKit.HAIRLINE, UiKit.TEXT_MUTED);
    topRow.addView(statusBadge);
    hero.addView(topRow);

    // Quick Android Auto <-> StarPort toggle inside hero card
    LinearLayout modeBar = new LinearLayout(this);
    modeBar.setOrientation(LinearLayout.HORIZONTAL);
    modeBar.setPadding(UiKit.dp(this, 3), UiKit.dp(this, 3), UiKit.dp(this, 3), UiKit.dp(this, 3));
    modeBar.setBackground(UiKit.strokedRect(UiKit.FIELD_BG, UiKit.HAIRLINE, UiKit.dp(this, 1), UiKit.dp(this, 999)));
    LinearLayout.LayoutParams mbLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    mbLp.setMargins(0, UiKit.dp(this, 12), 0, UiKit.dp(this, 8));

    modePillAa = UiKit.makeText(this, "Android Auto", 12, UiKit.AA_ON_FILL, true);
    modePillAa.setGravity(Gravity.CENTER);
    modePillAa.setPadding(0, UiKit.dp(this, 7), 0, UiKit.dp(this, 7));
    modePillAa.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { onModeChanged(false); sourceTab.setModeExternal(false); selectTab(2); }
    });
    modeBar.addView(modePillAa, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    modePillSp = UiKit.makeText(this, "StarPort", 12, UiKit.TEXT_MUTED, true);
    modePillSp.setGravity(Gravity.CENTER);
    modePillSp.setPadding(0, UiKit.dp(this, 7), 0, UiKit.dp(this, 7));
    modePillSp.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { onModeChanged(true); sourceTab.setModeExternal(true); selectTab(2); }
    });
    modeBar.addView(modePillSp, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    hero.addView(modeBar, mbLp);

    statusTv = UiKit.makeText(this, "Ready · tap Source to switch AA / StarPort", 12, UiKit.AA_FILL, false);
    hero.addView(statusTv);
    root.addView(hero);

    // M3 Expressive 3-Tab Segmented Bar: Cast | AA DPI | Source
    LinearLayout tabBar = new LinearLayout(this);
    tabBar.setOrientation(LinearLayout.HORIZONTAL);
    tabBar.setPadding(UiKit.dp(this, 4), UiKit.dp(this, 4), UiKit.dp(this, 4), UiKit.dp(this, 4));
    tabBar.setBackground(UiKit.strokedRect(UiKit.CARD_BG, UiKit.HAIRLINE, UiKit.dp(this, 1), UiKit.dp(this, 999)));
    LinearLayout.LayoutParams tbLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    tbLp.setMargins(0, 0, 0, UiKit.dp(this, 12));

    tabCastBtn = makeTabButton("Cast", 0);
    tabTuneBtn = makeTabButton("AA DPI", 1);
    tabSourceBtn = makeTabButton("Source", 2);
    tabBar.addView(tabCastBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    tabBar.addView(tabTuneBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    tabBar.addView(tabSourceBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    root.addView(tabBar, tbLp);

    // --- TAB 0: CAST ---
    castPane = new LinearLayout(this);
    castPane.setOrientation(LinearLayout.VERTICAL);
    root.addView(castPane);

    // Live 576x192 Cluster Bezel Preview + Mirror Card
    LinearLayout mirrorCard = UiKit.makeCard(this, 28, UiKit.CARD_BG, UiKit.HAIRLINE);
    LinearLayout cropHeader = new LinearLayout(this);
    cropHeader.setOrientation(LinearLayout.HORIZONTAL);
    cropHeader.setGravity(Gravity.CENTER_VERTICAL);
    cropHeader.addView(UiKit.makeText(this, "Civic Cluster Strip", 15, UiKit.TEXT_MAIN, true),
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    int savedCrop = p.getInt("crop_y", 50);
    cropValueTv = UiKit.makeBadge(this, "Crop " + savedCrop + "%", UiKit.AA_TONAL, UiKit.AA_STROKE, UiKit.AA_FILL);
    cropHeader.addView(cropValueTv);
    mirrorCard.addView(cropHeader);

    clusterPreview = new UiKit.ClusterStripView(this);
    LinearLayout.LayoutParams cpLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(this, 76));
    cpLp.setMargins(0, UiKit.dp(this, 10), 0, UiKit.dp(this, 6));
    mirrorCard.addView(clusterPreview, cpLp);

    cropSeek = new SeekBar(this);
    cropSeek.setMax(100);
    cropSeek.setProgress(savedCrop);
    cropSeek.setPadding(UiKit.dp(this, 2), UiKit.dp(this, 8), UiKit.dp(this, 2), UiKit.dp(this, 10));
    cropSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      @Override public void onProgressChanged(SeekBar s, int pr, boolean u) {
        cropValueTv.setText("Crop " + pr + "%");
        clusterPreview.setState(pr, UiKit.accentFill(starPortMode), isLive);
      }
      @Override public void onStartTrackingTouch(SeekBar s) {}
      @Override public void onStopTrackingTouch(SeekBar s) {}
    });
    mirrorCard.addView(cropSeek);

    Button projBtn = UiKit.makeButton(this, "Start Screen / Single-App Cast",
        UiKit.STONE_TONAL, UiKit.HAIRLINE, UiKit.STONE_INK, 24);
    projBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { startProjection(); }
    });
    mirrorCard.addView(projBtn);
    castPane.addView(mirrorCard);

    // Head Unit Target (compact 2-column card)
    LinearLayout netCard = UiKit.makeCard(this, 24, UiKit.CARD_BG, UiKit.HAIRLINE);
    netCard.addView(UiKit.makeText(this, "Head Unit Target", 15, UiKit.TEXT_MAIN, true));

    LinearLayout r1 = new LinearLayout(this);
    r1.setOrientation(LinearLayout.HORIZONTAL);
    LinearLayout hostBox = makeColumn(r1, 2.3f, 0);
    hostEt = labeledInput(hostBox, "HU IP / Tailscale", p.getString("host", "192.168.77.1"));
    LinearLayout portBox = makeColumn(r1, 1f, UiKit.dp(this, 10));
    portEt = labeledInput(portBox, "Port", String.valueOf(p.getInt("port", 5290)));
    netCard.addView(r1);

    LinearLayout r2 = new LinearLayout(this);
    r2.setOrientation(LinearLayout.HORIZONTAL);
    LinearLayout fpsBox = makeColumn(r2, 1f, 0);
    fpsEt = labeledInput(fpsBox, "FPS (1–60)", String.valueOf(p.getInt("fps", 60)));
    LinearLayout qualBox = makeColumn(r2, 1f, UiKit.dp(this, 10));
    qualEt = labeledInput(qualBox, "Quality (30–95)", String.valueOf(p.getInt("quality", 60)));
    netCard.addView(r2);
    castPane.addView(netCard);

    // Screen-Off Shizuku Cast (explicitly tagged Optional)
    LinearLayout shizukuCard = UiKit.makeCard(this, 24, UiKit.CARD_BG, UiKit.HAIRLINE);
    LinearLayout shHead = new LinearLayout(this);
    shHead.setOrientation(LinearLayout.HORIZONTAL);
    shHead.setGravity(Gravity.CENTER_VERTICAL);
    shHead.addView(UiKit.makeText(this, "Screen-Off Cast · Shizuku", 15, UiKit.TEXT_MAIN, true),
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    shHead.addView(UiKit.makeBadge(this, "Optional", UiKit.FIELD_BG, UiKit.HAIRLINE, UiKit.TEXT_MUTED));
    shizukuCard.addView(shHead);

    TextView appLbl = UiKit.makeText(this, "Virtual Display App", 12, UiKit.TEXT_MUTED, false);
    appLbl.setPadding(0, UiKit.dp(this, 10), 0, UiKit.dp(this, 5));
    shizukuCard.addView(appLbl);

    loadApps();
    appSpin = new Spinner(this);
    appSpin.setBackground(UiKit.strokedRect(UiKit.FIELD_BG, UiKit.HAIRLINE, UiKit.dp(this, 1), UiKit.dp(this, 16)));
    appSpin.setPadding(UiKit.dp(this, 10), UiKit.dp(this, 4), UiKit.dp(this, 10), UiKit.dp(this, 4));
    ArrayAdapter<String> ad = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, appLabels) {
      @Override
      public View getView(int position, View convertView, ViewGroup parent) {
        TextView tv = (TextView) super.getView(position, convertView, parent);
        tv.setTextColor(UiKit.TEXT_MAIN);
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
        ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(this, 46)));

    urlEt = labeledInput(shizukuCard, "Video URL (or Share → Cast to Cluster)", p.getString("last_url", ""));

    castUrlBtn = UiKit.makeButton(this, "Cast URL (Screen-Off Safe)",
        UiKit.AA_FILL, UiKit.AA_STROKE, UiKit.AA_ON_FILL, 24);
    castUrlBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { castUrl(urlEt.getText().toString().trim()); }
    });
    LinearLayout.LayoutParams cuLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    cuLp.setMargins(0, UiKit.dp(this, 12), 0, 0);
    shizukuCard.addView(castUrlBtn, cuLp);

    shizukuBtn = UiKit.makeButton(this, "Start Virtual Display App",
        UiKit.AA_TONAL, UiKit.AA_STROKE, UiKit.AA_FILL, 24);
    shizukuBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { startShizuku(); }
    });
    LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    sbLp.setMargins(0, UiKit.dp(this, 8), 0, 0);
    shizukuCard.addView(shizukuBtn, sbLp);
    castPane.addView(shizukuCard);

    Button stopBtn = UiKit.makeButton(this, "Stop Streaming",
        UiKit.DANGER_TONAL, 0, UiKit.DANGER_INK, 24);
    stopBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { stopAll(); }
    });
    LinearLayout.LayoutParams stpLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    stpLp.setMargins(0, UiKit.dp(this, 2), 0, 0);
    castPane.addView(stopBtn, stpLp);

    // --- TAB 1: AA DPI ---
    tuneTab = new TuneTab(this);
    tunePane = tuneTab.build(p.getString("host", "192.168.77.1"));
    root.addView(tunePane);

    // --- TAB 2: SOURCE (Android Auto <-> StarPort) ---
    sourceTab = new SourceTab(this, this);
    sourcePane = sourceTab.build();
    root.addView(sourcePane);

    // Honor intent tab shortcut
    String extraTab = getIntent() != null ? getIntent().getStringExtra("tab") : null;
    int startTab = "dpi".equals(extraTab) ? 1 : ("source".equals(extraTab) ? 2 : 0);
    applyAccentTheme();
    selectTab(startTab);

    setContentView(sv);
    handleIncomingIntent(getIntent());
  }

  @Override
  public void onModeChanged(boolean starPort) {
    this.starPortMode = starPort;
    applyAccentTheme();
  }

  private void applyAccentTheme() {
    int fill = UiKit.accentFill(starPortMode);
    int onFill = UiKit.accentOnFill(starPortMode);
    int tonal = UiKit.accentTonal(starPortMode);
    int stroke = UiKit.accentStroke(starPortMode);

    // Hero mode switcher pills
    modePillAa.setBackground(!starPortMode ? UiKit.roundRect(UiKit.AA_FILL, UiKit.dp(this, 999)) : null);
    modePillAa.setTextColor(!starPortMode ? UiKit.AA_ON_FILL : UiKit.TEXT_MUTED);
    modePillSp.setBackground(starPortMode ? UiKit.roundRect(UiKit.SP_FILL, UiKit.dp(this, 999)) : null);
    modePillSp.setTextColor(starPortMode ? UiKit.SP_ON_FILL : UiKit.TEXT_MUTED);

    statusTv.setTextColor(fill);
    cropValueTv.setBackground(UiKit.strokedRect(tonal, stroke, UiKit.dp(this, 1), UiKit.dp(this, 999)));
    cropValueTv.setTextColor(fill);
    cropSeek.setProgressTintList(ColorStateList.valueOf(fill));
    cropSeek.setThumbTintList(ColorStateList.valueOf(fill));
    clusterPreview.setState(cropSeek.getProgress(), fill, isLive);

    castUrlBtn.setBackground(UiKit.rippleRect(fill, stroke, UiKit.dp(this, 1), UiKit.dp(this, 24), 0x33000000));
    castUrlBtn.setTextColor(onFill);
    shizukuBtn.setBackground(UiKit.rippleRect(tonal, stroke, UiKit.dp(this, 1), UiKit.dp(this, 24), 0x33FFFFFF));
    shizukuBtn.setTextColor(fill);

    if (tuneTab != null) tuneTab.setAccentMode(starPortMode);
    updateTabStyles();
  }

  private TextView makeTabButton(String label, final int idx) {
    TextView tv = UiKit.makeText(this, label, 13, UiKit.TEXT_MUTED, true);
    tv.setGravity(Gravity.CENTER);
    tv.setPadding(0, UiKit.dp(this, 10), 0, UiKit.dp(this, 10));
    tv.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { selectTab(idx); }
    });
    return tv;
  }

  private void selectTab(int idx) {
    this.activeTab = idx;
    castPane.setVisibility(idx == 0 ? View.VISIBLE : View.GONE);
    tunePane.setVisibility(idx == 1 ? View.VISIBLE : View.GONE);
    sourcePane.setVisibility(idx == 2 ? View.VISIBLE : View.GONE);
    updateTabStyles();
  }

  private void updateTabStyles() {
    int fill = UiKit.accentFill(starPortMode);
    int onFill = UiKit.accentOnFill(starPortMode);
    styleTab(tabCastBtn, activeTab == 0, fill, onFill);
    styleTab(tabTuneBtn, activeTab == 1, fill, onFill);
    styleTab(tabSourceBtn, activeTab == 2, fill, onFill);
  }

  private void styleTab(TextView tv, boolean active, int fill, int onFill) {
    tv.setBackground(active ? UiKit.roundRect(fill, UiKit.dp(this, 999)) : null);
    tv.setTextColor(active ? onFill : UiKit.TEXT_MUTED);
  }

  private void setStatus(String msg, boolean active) {
    this.isLive = active;
    int fill = UiKit.accentFill(starPortMode);
    int tonal = UiKit.accentTonal(starPortMode);
    int stroke = UiKit.accentStroke(starPortMode);
    statusTv.setText(msg);
    statusBadge.setText(active ? "LIVE" : "IDLE");
    statusBadge.setBackground(UiKit.strokedRect(active ? tonal : UiKit.FIELD_BG,
        active ? stroke : UiKit.HAIRLINE, UiKit.dp(this, 1), UiKit.dp(this, 999)));
    statusBadge.setTextColor(active ? fill : UiKit.TEXT_MUTED);
    clusterPreview.setState(cropSeek.getProgress(), fill, active);
  }

  @Override
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    setIntent(intent);
    if (intent != null && intent.getStringExtra("tab") != null) {
      String t = intent.getStringExtra("tab");
      selectTab("dpi".equals(t) ? 1 : ("source".equals(t) ? 2 : 0));
    }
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
          selectTab(0);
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
        try { pm.getPackageInfo(pkg, 0); return pkg; } catch (Throwable ignored) {}
      }
    } else if (lower.startsWith("stremio://") || lower.contains("strem.io") || lower.startsWith("magnet:")) {
      try { getPackageManager().getPackageInfo("com.stremio.one", 0); return "com.stremio.one"; }
      catch (Throwable ignored) {}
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

  @Override protected void onResume() { super.onResume(); ui.post(statusTick); }
  @Override protected void onPause() { ui.removeCallbacks(statusTick); super.onPause(); }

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
      appLabels.add(ri.loadLabel(pm).toString() + " (" + ri.activityInfo.packageName + ")");
      appComponents.add(ri.activityInfo.packageName + "/" + ri.activityInfo.name);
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

  private LinearLayout makeColumn(LinearLayout row, float weight, int leftMarginPx) {
    LinearLayout col = new LinearLayout(this);
    col.setOrientation(LinearLayout.VERTICAL);
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
    lp.setMargins(leftMarginPx, 0, 0, 0);
    row.addView(col, lp);
    return col;
  }

  private EditText labeledInput(LinearLayout parent, String label, String def) {
    TextView tv = UiKit.makeText(this, label, 12, UiKit.TEXT_MUTED, false);
    tv.setPadding(0, UiKit.dp(this, 10), 0, UiKit.dp(this, 5));
    parent.addView(tv);
    EditText et = UiKit.makeField(this, def, null);
    parent.addView(et);
    return et;
  }

  private static int parseInt(EditText et, int def) {
    try { return Integer.parseInt(et.getText().toString().trim()); }
    catch (Throwable t) { return def; }
  }
}
