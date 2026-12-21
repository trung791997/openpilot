package com.starpilot.clustercast;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class MainActivity extends Activity implements SourceTab.Listener {
  private static final int REQ_PROJ = 42;
  private static final String PREFS = "clustercast";
  private static final Pattern URL_PAT = Pattern.compile("(https?://\\S+|stremio://\\S+|vnd\\.youtube:\\S+|magnet:\\?\\S+)");

  private static final int MODE_NONE = 0;
  private static final int MODE_SCREEN = 1;
  private static final int MODE_URL = 2;
  private static final int MODE_SHIZUKU_APP = 3;

  private EditText hostEt, portEt, fpsEt, qualEt, urlEt;
  private SeekBar cropSeek;
  private Spinner appSpin;
  private TextView statusTv, statusBadge, cropValueTv, modePillAa, modePillSp;
  private TextView tabCastBtn, tabTuneBtn, tabSourceBtn;
  private TextView netSummaryBadge, shizukuBadge, shizukuStatusTv;
  private TextView clMapBtn, clCieloBtn, clCastBtn, clStockBtn;
  private TextView barBubBtn, barBarBtn, barOffBtn;
  private TextView clusterModeStatusTv;
  private Button projBtn, castUrlBtn, shizukuBtn;
  private UiKit.ClusterStripView clusterPreview;
  private LinearLayout castPane, netFieldsBox;
  private View tunePane, sourcePane;
  private TuneTab tuneTab;
  private SourceTab sourceTab;

  private int activeTab = 0;
  private boolean starPortMode = false;
  private boolean isLive = false;
  private boolean netExpanded = false;
  private int activeCastMode = MODE_NONE;
  private String clusterMode = "map";
  private String aaBarMode = "bar";
  private int shizukuProbeState = -1; // -1 unknown, 0 off, 1 no-perm, 2 ready
  private String shizukuNotice = null;
  private boolean shizukuNoticeErr = false;

  private final List<String> appLabels = new ArrayList<String>();
  private final List<String> appComponents = new ArrayList<String>();
  private final Handler ui = new Handler(Looper.getMainLooper());

  private final Runnable statusTick = new Runnable() {
    @Override
    public void run() {
      syncLiveState();
      ui.postDelayed(this, 1000);
    }
  };

  @Override
  protected void onCreate(Bundle b) {
    super.onCreate(b);
    if (Build.VERSION.SDK_INT >= 21) {
      getWindow().setStatusBarColor(UiKit.BG_CANVAS);
      getWindow().setNavigationBarColor(UiKit.BG_CANVAS);
    }

    SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
    starPortMode = p.getBoolean("source_starport", false);
    activeCastMode = p.getInt("active_cast_mode", MODE_NONE);
    clusterMode = p.getString("cluster_mode", "map");
    aaBarMode = p.getString("aa_bar_mode", "bar");

    ScrollView sv = new ScrollView(this);
    sv.setBackgroundColor(UiKit.BG_CANVAS);
    sv.setFitsSystemWindows(true);
    sv.setFillViewport(true);

    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setFocusableInTouchMode(true);
    root.requestFocus();
    root.setPadding(UiKit.dp(this, 16), UiKit.dp(this, 40), UiKit.dp(this, 16), UiKit.dp(this, 56));
    sv.addView(root);

    // Expressive Civic Cockpit Hero Header (AMOLED True Black)
    LinearLayout hero = UiKit.makeCard(this, 26, UiKit.CARD_BG, UiKit.HAIRLINE);
    LinearLayout topRow = new LinearLayout(this);
    topRow.setOrientation(LinearLayout.HORIZONTAL);
    topRow.setGravity(Gravity.CENTER_VERTICAL);

    LinearLayout titleCol = new LinearLayout(this);
    titleCol.setOrientation(LinearLayout.VERTICAL);
    titleCol.addView(UiKit.makeText(this, "ClusterCast", 27, UiKit.TEXT_MAIN, true));
    titleCol.addView(UiKit.makeText(this, "2019 Civic · Cockpit Control", 13.5f, UiKit.TEXT_MUTED, false));
    topRow.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    TextView guideBtn = UiKit.makeBadge(this, "Guide", UiKit.FIELD_BG, UiKit.HAIRLINE, UiKit.TEXT_MAIN);
    guideBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { HelpDialog.show(MainActivity.this, starPortMode); }
    });
    LinearLayout.LayoutParams gLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    gLp.setMargins(0, 0, UiKit.dp(this, 6), 0);
    topRow.addView(guideBtn, gLp);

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
    mbLp.setMargins(0, UiKit.dp(this, 11), 0, UiKit.dp(this, 8));

    modePillAa = UiKit.makeMediumText(this, "Android Auto", 13.5f, UiKit.AA_ON_FILL);
    modePillAa.setGravity(Gravity.CENTER);
    modePillAa.setPadding(0, UiKit.dp(this, 8), 0, UiKit.dp(this, 8));
    modePillAa.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) {
        boolean changed = starPortMode;
        onModeChanged(false);
        sourceTab.setModeExternal(false);
        if (changed) selectTab(2);
      }
    });
    modeBar.addView(modePillAa, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    modePillSp = UiKit.makeMediumText(this, "StarPort", 13.5f, UiKit.TEXT_MUTED);
    modePillSp.setGravity(Gravity.CENTER);
    modePillSp.setPadding(0, UiKit.dp(this, 8), 0, UiKit.dp(this, 8));
    modePillSp.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) {
        boolean changed = !starPortMode;
        onModeChanged(true);
        sourceTab.setModeExternal(true);
        if (changed) selectTab(2);
      }
    });
    modeBar.addView(modePillSp, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    hero.addView(modeBar, mbLp);

    statusTv = UiKit.makeText(this, "Idle · ready to cast", 13.5f, UiKit.TEXT_MUTED, false);
    statusTv.setLineSpacing(UiKit.dp(this, 3), 1f);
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

    // 3-Mode Cluster Display Switcher + AA Climate UI + HU Health Check (:5289)
    LinearLayout clCard = UiKit.makeCard(this, 26, UiKit.CARD_BG, UiKit.HAIRLINE);
    LinearLayout clHead = new LinearLayout(this);
    clHead.setOrientation(LinearLayout.HORIZONTAL);
    clHead.setGravity(Gravity.CENTER_VERTICAL);
    clHead.addView(UiKit.makeText(this, "Cluster Display", 17, UiKit.TEXT_MAIN, true),
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    TextView healthPill = UiKit.makeBadge(this, "HU Health", UiKit.FIELD_BG, UiKit.HAIRLINE, UiKit.TEXT_MAIN);
    healthPill.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { showHealthDialog(); }
    });
    clHead.addView(healthPill);
    clCard.addView(clHead);

    LinearLayout clBar = new LinearLayout(this);
    clBar.setOrientation(LinearLayout.HORIZONTAL);
    clBar.setPadding(UiKit.dp(this, 3), UiKit.dp(this, 3), UiKit.dp(this, 3), UiKit.dp(this, 3));
    clBar.setBackground(UiKit.strokedRect(UiKit.FIELD_BG, UiKit.HAIRLINE, UiKit.dp(this, 1), UiKit.dp(this, 999)));
    LinearLayout.LayoutParams clBarLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    clBarLp.setMargins(0, UiKit.dp(this, 11), 0, UiKit.dp(this, 10));

    clMapBtn = makeClusterPill("Map", "map");
    clCieloBtn = makeClusterPill("Cielo", "cielo");
    clCastBtn = makeClusterPill("Cast", "cast");
    clStockBtn = makeClusterPill("Stock", "stock");
    clBar.addView(clMapBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    clBar.addView(clCieloBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    clBar.addView(clCastBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    clBar.addView(clStockBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    clCard.addView(clBar, clBarLp);

    LinearLayout barRow = new LinearLayout(this);
    barRow.setOrientation(LinearLayout.HORIZONTAL);
    barRow.setGravity(Gravity.CENTER_VERTICAL);
    TextView barLbl = UiKit.makeText(this, "AA Climate", 13.5f, UiKit.TEXT_MUTED, false);
    barLbl.setPadding(0, 0, UiKit.dp(this, 10), 0);
    barRow.addView(barLbl);

    LinearLayout barSeg = new LinearLayout(this);
    barSeg.setOrientation(LinearLayout.HORIZONTAL);
    barSeg.setPadding(UiKit.dp(this, 3), UiKit.dp(this, 3), UiKit.dp(this, 3), UiKit.dp(this, 3));
    barSeg.setBackground(UiKit.strokedRect(UiKit.FIELD_BG, UiKit.HAIRLINE, UiKit.dp(this, 1), UiKit.dp(this, 999)));
    barBubBtn = makeBarPill("Bubbles", "bubbles");
    barBarBtn = makeBarPill("Bar", "bar");
    barOffBtn = makeBarPill("Off", "off");
    barSeg.addView(barBubBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f));
    barSeg.addView(barBarBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
    barSeg.addView(barOffBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
    barRow.addView(barSeg, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    clCard.addView(barRow);

    clusterModeStatusTv = UiKit.makeText(this, "", 13f, UiKit.TEXT_MUTED, false);
    clusterModeStatusTv.setPadding(0, UiKit.dp(this, 9), 0, 0);
    clCard.addView(clusterModeStatusTv);
    castPane.addView(clCard);

    // Live 576x192 Cluster Bezel Preview + Dynamic Screen/Single-App Cast Card
    LinearLayout mirrorCard = UiKit.makeCard(this, 26, UiKit.CARD_BG, UiKit.HAIRLINE);
    LinearLayout cropHeader = new LinearLayout(this);
    cropHeader.setOrientation(LinearLayout.HORIZONTAL);
    cropHeader.setGravity(Gravity.CENTER_VERTICAL);
    cropHeader.addView(UiKit.makeText(this, "Civic Cluster Strip", 17, UiKit.TEXT_MAIN, true),
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    int savedCrop = p.getInt("crop_y", 50);
    cropValueTv = UiKit.makeBadge(this, "Crop " + savedCrop + "%", UiKit.AA_TONAL, UiKit.AA_STROKE, UiKit.AA_FILL);
    cropHeader.addView(cropValueTv);
    mirrorCard.addView(cropHeader);

    clusterPreview = new UiKit.ClusterStripView(this);
    LinearLayout.LayoutParams cpLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(this, 72));
    cpLp.setMargins(0, UiKit.dp(this, 10), 0, UiKit.dp(this, 4));
    mirrorCard.addView(clusterPreview, cpLp);

    cropSeek = new SeekBar(this);
    cropSeek.setMax(100);
    cropSeek.setProgress(savedCrop);
    cropSeek.setPadding(UiKit.dp(this, 2), UiKit.dp(this, 6), UiKit.dp(this, 2), UiKit.dp(this, 10));
    cropSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      @Override public void onProgressChanged(SeekBar s, int pr, boolean u) {
        cropValueTv.setText("Crop " + pr + "%");
        clusterPreview.setState(pr, UiKit.accentFill(starPortMode), isLive);
      }
      @Override public void onStartTrackingTouch(SeekBar s) {}
      @Override public void onStopTrackingTouch(SeekBar s) { savePrefs(); }
    });
    mirrorCard.addView(cropSeek);

    projBtn = UiKit.makeButton(this, "Start Screen / Single-App Cast",
        UiKit.STONE_TONAL, UiKit.HAIRLINE, UiKit.STONE_INK, 24);
    projBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) {
        if (activeCastMode == MODE_SCREEN && (StreamService.running || isLive)) {
          stopAll();
        } else {
          startProjection();
        }
      }
    });
    mirrorCard.addView(projBtn);
    castPane.addView(mirrorCard);

    // Collapsible Head Unit Target (collapsed by default so Shizuku sits right above the fold)
    LinearLayout netCard = UiKit.makeCard(this, 22, UiKit.CARD_BG, UiKit.HAIRLINE);
    netCard.setPadding(UiKit.dp(this, 16), UiKit.dp(this, 13), UiKit.dp(this, 16), UiKit.dp(this, 13));
    LinearLayout netHeader = new LinearLayout(this);
    netHeader.setOrientation(LinearLayout.HORIZONTAL);
    netHeader.setGravity(Gravity.CENTER_VERTICAL);
    netHeader.addView(UiKit.makeText(this, "Head Unit Target", 16, UiKit.TEXT_MAIN, true),
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    netSummaryBadge = UiKit.makeBadge(this, "", UiKit.FIELD_BG, UiKit.HAIRLINE, UiKit.TEXT_MUTED);
    netHeader.addView(netSummaryBadge);
    netHeader.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) {
        netExpanded = !netExpanded;
        netFieldsBox.setVisibility(netExpanded ? View.VISIBLE : View.GONE);
        if (!netExpanded) savePrefs();
        updateNetSummary();
      }
    });
    netCard.addView(netHeader);

    netFieldsBox = new LinearLayout(this);
    netFieldsBox.setOrientation(LinearLayout.VERTICAL);
    netFieldsBox.setVisibility(View.GONE);

    LinearLayout r1 = new LinearLayout(this);
    r1.setOrientation(LinearLayout.HORIZONTAL);
    LinearLayout hostBox = makeColumn(r1, 2.3f, 0);
    hostEt = labeledInput(hostBox, "HU IP / Tailscale", p.getString("host", "192.168.77.1"),
        "192.168.77.1", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
    LinearLayout portBox = makeColumn(r1, 1f, UiKit.dp(this, 10));
    portEt = labeledInput(portBox, "Port", String.valueOf(p.getInt("port", 5290)),
        "5290", InputType.TYPE_CLASS_NUMBER);
    netFieldsBox.addView(r1);

    LinearLayout r2 = new LinearLayout(this);
    r2.setOrientation(LinearLayout.HORIZONTAL);
    LinearLayout fpsBox = makeColumn(r2, 1f, 0);
    fpsEt = labeledInput(fpsBox, "FPS (1–60)", String.valueOf(p.getInt("fps", 60)),
        "60", InputType.TYPE_CLASS_NUMBER);
    LinearLayout qualBox = makeColumn(r2, 1f, UiKit.dp(this, 10));
    qualEt = labeledInput(qualBox, "Quality (30–95)", String.valueOf(p.getInt("quality", 60)),
        "60", InputType.TYPE_CLASS_NUMBER);
    netFieldsBox.addView(r2);
    netCard.addView(netFieldsBox);
    castPane.addView(netCard);
    updateNetSummary();

    // Screen-Off Shizuku Cast Card (with live Shizuku VirtualDisplay status baked right in)
    LinearLayout shizukuCard = UiKit.makeCard(this, 26, UiKit.CARD_BG, UiKit.HAIRLINE);
    LinearLayout shHead = new LinearLayout(this);
    shHead.setOrientation(LinearLayout.HORIZONTAL);
    shHead.setGravity(Gravity.CENTER_VERTICAL);
    shHead.addView(UiKit.makeText(this, "Screen-Off Cast · Shizuku", 17, UiKit.TEXT_MAIN, true),
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    shizukuBadge = UiKit.makeBadge(this, "CHECKING", UiKit.FIELD_BG, UiKit.HAIRLINE, UiKit.TEXT_MUTED);
    shHead.addView(shizukuBadge);
    shizukuCard.addView(shHead);

    // Dedicated Shizuku VirtualDisplay status strip right inside the Shizuku card
    shizukuStatusTv = UiKit.makeText(this, "Checking Shizuku service...", 13.5f, UiKit.TEXT_MUTED, false);
    shizukuStatusTv.setLineSpacing(UiKit.dp(this, 3), 1f);
    shizukuStatusTv.setPadding(UiKit.dp(this, 12), UiKit.dp(this, 10), UiKit.dp(this, 12), UiKit.dp(this, 10));
    shizukuStatusTv.setBackground(UiKit.strokedRect(UiKit.CARD_ELEV, UiKit.HAIRLINE, UiKit.dp(this, 1), UiKit.dp(this, 14)));
    LinearLayout.LayoutParams shStLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    shStLp.setMargins(0, UiKit.dp(this, 10), 0, UiKit.dp(this, 2));
    shizukuCard.addView(shizukuStatusTv, shStLp);

    TextView appLbl = UiKit.makeText(this, "Virtual Display App", 13.5f, UiKit.TEXT_MUTED, false);
    appLbl.setPadding(0, UiKit.dp(this, 10), 0, UiKit.dp(this, 5));
    shizukuCard.addView(appLbl);

    loadApps();
    appSpin = new Spinner(this);
    appSpin.setBackground(UiKit.strokedRect(UiKit.FIELD_BG, UiKit.HAIRLINE, UiKit.dp(this, 1), UiKit.dp(this, 16)));
    appSpin.setPadding(UiKit.dp(this, 12), UiKit.dp(this, 4), UiKit.dp(this, 12), UiKit.dp(this, 4));
    ArrayAdapter<String> ad = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, appLabels) {
      @Override
      public View getView(int position, View convertView, ViewGroup parent) {
        TextView tv = (TextView) super.getView(position, convertView, parent);
        tv.setTextColor(UiKit.TEXT_MAIN);
        tv.setTypeface(UiKit.TF_REGULAR);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        tv.setSingleLine(true);
        return tv;
      }
      @Override
      public View getDropDownView(int position, View convertView, ViewGroup parent) {
        TextView tv = (TextView) super.getDropDownView(position, convertView, parent);
        tv.setTextColor(UiKit.TEXT_MAIN);
        tv.setBackgroundColor(UiKit.CARD_ELEV);
        tv.setTypeface(UiKit.TF_REGULAR);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        tv.setPadding(UiKit.dp(MainActivity.this, 16), UiKit.dp(MainActivity.this, 12),
            UiKit.dp(MainActivity.this, 16), UiKit.dp(MainActivity.this, 12));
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
        ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(this, 50)));

    TextView urlLbl = UiKit.makeText(this, "Video URL (or Share → Cast to Cluster)", 13.5f, UiKit.TEXT_MUTED, false);
    urlLbl.setPadding(0, UiKit.dp(this, 10), 0, UiKit.dp(this, 5));
    shizukuCard.addView(urlLbl);

    LinearLayout urlRow = new LinearLayout(this);
    urlRow.setOrientation(LinearLayout.HORIZONTAL);
    urlRow.setGravity(Gravity.CENTER_VERTICAL);
    urlEt = UiKit.makeField(this, p.getString("last_url", ""), "https://youtu.be/... or Share → Cast");
    urlEt.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
    urlRow.addView(urlEt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    TextView clearUrlBtn = UiKit.makeChip(this, "×");
    clearUrlBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
    clearUrlBtn.setPadding(UiKit.dp(this, 14), UiKit.dp(this, 9), UiKit.dp(this, 14), UiKit.dp(this, 9));
    clearUrlBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) {
        urlEt.setText("");
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().remove("last_url").apply();
      }
    });
    LinearLayout.LayoutParams clrLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    clrLp.setMargins(UiKit.dp(this, 8), 0, 0, 0);
    urlRow.addView(clearUrlBtn, clrLp);
    shizukuCard.addView(urlRow);

    castUrlBtn = UiKit.makeButton(this, "Cast URL (Screen-Off Safe)",
        UiKit.AA_FILL, UiKit.AA_STROKE, UiKit.AA_ON_FILL, 24);
    castUrlBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) {
        if (activeCastMode == MODE_URL && ShizukuBridge.isRunning()) {
          stopAll();
        } else {
          castUrl(urlEt.getText().toString().trim());
        }
      }
    });
    LinearLayout.LayoutParams cuLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    cuLp.setMargins(0, UiKit.dp(this, 12), 0, 0);
    shizukuCard.addView(castUrlBtn, cuLp);

    shizukuBtn = UiKit.makeButton(this, "Start Virtual Display App",
        UiKit.AA_TONAL, UiKit.AA_STROKE, UiKit.AA_FILL, 24);
    shizukuBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) {
        if (activeCastMode == MODE_SHIZUKU_APP && ShizukuBridge.isRunning()) {
          stopAll();
        } else {
          startShizuku();
        }
      }
    });
    LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    sbLp.setMargins(0, UiKit.dp(this, 8), 0, 0);
    shizukuCard.addView(shizukuBtn, sbLp);
    castPane.addView(shizukuCard);

    // --- TAB 1: AA DPI ---
    tuneTab = new TuneTab(this);
    tunePane = tuneTab.build(p.getString("host", "192.168.77.1"));
    root.addView(tunePane);

    // --- TAB 2: SOURCE (Android Auto <-> StarPort) ---
    sourceTab = new SourceTab(this, this);
    sourcePane = sourceTab.build();
    root.addView(sourcePane);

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
    int tonal = UiKit.accentTonal(starPortMode);
    int stroke = UiKit.accentStroke(starPortMode);

    modePillAa.setBackground(!starPortMode ? UiKit.roundRect(UiKit.AA_FILL, UiKit.dp(this, 999)) : null);
    modePillAa.setTextColor(!starPortMode ? UiKit.AA_ON_FILL : UiKit.TEXT_MUTED);
    modePillSp.setBackground(starPortMode ? UiKit.roundRect(UiKit.SP_FILL, UiKit.dp(this, 999)) : null);
    modePillSp.setTextColor(starPortMode ? UiKit.SP_ON_FILL : UiKit.TEXT_MUTED);

    statusTv.setTextColor(isLive ? fill : UiKit.TEXT_MUTED);
    cropValueTv.setBackground(UiKit.strokedRect(tonal, stroke, UiKit.dp(this, 1), UiKit.dp(this, 999)));
    cropValueTv.setTextColor(fill);
    cropSeek.setProgressTintList(ColorStateList.valueOf(fill));
    cropSeek.setThumbTintList(ColorStateList.valueOf(fill));
    clusterPreview.setState(cropSeek.getProgress(), fill, isLive);

    updateCastButtons();
    updateClusterModeStyles();
    if (tuneTab != null) tuneTab.setAccentMode(starPortMode);
    updateTabStyles();
  }

  private void updateCastButtons() {
    int fill = UiKit.accentFill(starPortMode);
    int onFill = UiKit.accentOnFill(starPortMode);
    int tonal = UiKit.accentTonal(starPortMode);
    int stroke = UiKit.accentStroke(starPortMode);
    boolean shRunning = ShizukuBridge.isRunning();
    boolean screenLive = (activeCastMode == MODE_SCREEN) && (StreamService.running || isLive);
    boolean urlLive = (activeCastMode == MODE_URL) && shRunning;
    boolean appLive = (activeCastMode == MODE_SHIZUKU_APP) && shRunning;

    if (screenLive) {
      projBtn.setText("Stop Screen / Single-App Cast");
      projBtn.setBackground(UiKit.rippleRect(UiKit.DANGER_TONAL, UiKit.DANGER_STROKE, UiKit.dp(this, 1), UiKit.dp(this, 24), 0x33FFFFFF));
      projBtn.setTextColor(UiKit.DANGER_INK);
    } else {
      projBtn.setText("Start Screen / Single-App Cast");
      projBtn.setBackground(UiKit.rippleRect(UiKit.STONE_TONAL, UiKit.HAIRLINE, UiKit.dp(this, 1), UiKit.dp(this, 24), 0x33FFFFFF));
      projBtn.setTextColor(UiKit.STONE_INK);
    }

    if (urlLive) {
      castUrlBtn.setText("Stop URL Cast");
      castUrlBtn.setBackground(UiKit.rippleRect(UiKit.DANGER_TONAL, UiKit.DANGER_STROKE, UiKit.dp(this, 1), UiKit.dp(this, 24), 0x33FFFFFF));
      castUrlBtn.setTextColor(UiKit.DANGER_INK);
    } else {
      castUrlBtn.setText("Cast URL (Screen-Off Safe)");
      castUrlBtn.setBackground(UiKit.rippleRect(fill, stroke, UiKit.dp(this, 1), UiKit.dp(this, 24), 0x33000000));
      castUrlBtn.setTextColor(onFill);
    }

    if (appLive) {
      shizukuBtn.setText("Stop Virtual Display App");
      shizukuBtn.setBackground(UiKit.rippleRect(UiKit.DANGER_TONAL, UiKit.DANGER_STROKE, UiKit.dp(this, 1), UiKit.dp(this, 24), 0x33FFFFFF));
      shizukuBtn.setTextColor(UiKit.DANGER_INK);
    } else {
      shizukuBtn.setText("Start Virtual Display App");
      shizukuBtn.setBackground(UiKit.rippleRect(tonal, stroke, UiKit.dp(this, 1), UiKit.dp(this, 24), 0x33FFFFFF));
      shizukuBtn.setTextColor(fill);
    }
  }

  private void syncLiveState() {
    int fill = UiKit.accentFill(starPortMode);
    int tonal = UiKit.accentTonal(starPortMode);
    int stroke = UiKit.accentStroke(starPortMode);

    if (ShizukuBridge.isRunning()) {
      shizukuNotice = null;
      shizukuNoticeErr = false;
      if (activeCastMode != MODE_URL && activeCastMode != MODE_SHIZUKU_APP) {
        setActiveCastMode(MODE_SHIZUKU_APP);
      }
      int id = ShizukuBridge.readActiveDisplayId();
      String dLabel = id > 0 ? ("DISPLAY #" + id + " LIVE") : "VIRTUAL DISPLAY LIVE";
      shizukuBadge.setText(dLabel);
      shizukuBadge.setBackground(UiKit.strokedRect(tonal, stroke, UiKit.dp(this, 1), UiKit.dp(this, 999)));
      shizukuBadge.setTextColor(fill);

      String dText = id > 0 ? (" #" + id) : "";
      shizukuStatusTv.setText("VirtualDisplay" + dText + " active (screen-off safe) → " + targetSummary());
      shizukuStatusTv.setTextColor(fill);
      shizukuStatusTv.setBackground(UiKit.strokedRect(tonal, stroke, UiKit.dp(this, 1), UiKit.dp(this, 14)));

      setHeroStatus("Streaming · VirtualDisplay" + dText, true);
    } else if (StreamService.running || !"Idle".equals(StreamService.statusLine)) {
      if (activeCastMode != MODE_SCREEN) setActiveCastMode(MODE_SCREEN);
      setHeroStatus(StreamService.statusLine, true);
      renderIdleShizukuCard();
    } else {
      if (activeCastMode != MODE_NONE) setActiveCastMode(MODE_NONE);
      setHeroStatus("Idle · " + targetSummary(), false);
      renderIdleShizukuCard();
    }
    updateCastButtons();
  }

  private void renderIdleShizukuCard() {
    int fill = UiKit.accentFill(starPortMode);
    int tonal = UiKit.accentTonal(starPortMode);
    int stroke = UiKit.accentStroke(starPortMode);

    if (shizukuProbeState == ShizukuBridge.STATE_READY) {
      shizukuBadge.setText("SHIZUKU READY");
      shizukuBadge.setBackground(UiKit.strokedRect(tonal, stroke, UiKit.dp(this, 1), UiKit.dp(this, 999)));
      shizukuBadge.setTextColor(fill);
    } else if (shizukuProbeState == ShizukuBridge.STATE_NO_PERM) {
      shizukuBadge.setText("NEEDS PERM");
      shizukuBadge.setBackground(UiKit.strokedRect(UiKit.SP_TONAL, UiKit.SP_STROKE, UiKit.dp(this, 1), UiKit.dp(this, 999)));
      shizukuBadge.setTextColor(UiKit.SP_FILL);
    } else if (shizukuProbeState == ShizukuBridge.STATE_OFF) {
      shizukuBadge.setText("SHIZUKU OFF");
      shizukuBadge.setBackground(UiKit.strokedRect(UiKit.DANGER_TONAL, UiKit.DANGER_STROKE, UiKit.dp(this, 1), UiKit.dp(this, 999)));
      shizukuBadge.setTextColor(UiKit.DANGER_INK);
    } else {
      shizukuBadge.setText("CHECKING");
      shizukuBadge.setBackground(UiKit.strokedRect(UiKit.FIELD_BG, UiKit.HAIRLINE, UiKit.dp(this, 1), UiKit.dp(this, 999)));
      shizukuBadge.setTextColor(UiKit.TEXT_MUTED);
    }

    if (shizukuNotice != null) {
      shizukuStatusTv.setText(shizukuNotice);
      shizukuStatusTv.setTextColor(shizukuNoticeErr ? UiKit.DANGER_INK : fill);
      shizukuStatusTv.setBackground(UiKit.strokedRect(
          shizukuNoticeErr ? UiKit.DANGER_TONAL : UiKit.CARD_ELEV,
          shizukuNoticeErr ? UiKit.DANGER_STROKE : UiKit.HAIRLINE,
          UiKit.dp(this, 1), UiKit.dp(this, 14)));
      return;
    }

    shizukuStatusTv.setBackground(UiKit.strokedRect(UiKit.CARD_ELEV, UiKit.HAIRLINE, UiKit.dp(this, 1), UiKit.dp(this, 14)));
    if (shizukuProbeState == ShizukuBridge.STATE_READY) {
      shizukuStatusTv.setText("Shizuku ready · cast a URL or app with phone screen off");
      shizukuStatusTv.setTextColor(UiKit.TEXT_MUTED);
    } else if (shizukuProbeState == ShizukuBridge.STATE_NO_PERM) {
      shizukuStatusTv.setText("Shizuku running · tap Cast below to approve permission");
      shizukuStatusTv.setTextColor(UiKit.SP_FILL);
    } else if (shizukuProbeState == ShizukuBridge.STATE_OFF) {
      shizukuStatusTv.setText("Shizuku not running · start Shizuku for screen-off casting");
      shizukuStatusTv.setTextColor(UiKit.TEXT_MUTED);
    } else {
      shizukuStatusTv.setText("Checking Shizuku service...");
      shizukuStatusTv.setTextColor(UiKit.TEXT_MUTED);
    }
  }

  private void probeShizukuAsync() {
    new Thread(new Runnable() {
      @Override public void run() {
        final int st = ShizukuBridge.probeState(MainActivity.this);
        ui.post(new Runnable() {
          @Override public void run() {
            shizukuProbeState = st;
            syncLiveState();
          }
        });
      }
    }, "cc-shizuku-probe").start();
  }

  private void setActiveCastMode(int mode) {
    this.activeCastMode = mode;
    getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt("active_cast_mode", mode).apply();
  }

  private String targetSummary() {
    String host = hostEt.getText().toString().trim();
    if (host.isEmpty()) host = "192.168.77.1";
    return host + ":" + parseInt(portEt, 5290);
  }

  private void updateNetSummary() {
    String arrow = netExpanded ? " ▲" : " ▾";
    netSummaryBadge.setText(targetSummary() + " · " + parseInt(fpsEt, 60) + "fps · Q" + parseInt(qualEt, 60) + arrow);
  }

  private TextView makeTabButton(String label, final int idx) {
    TextView tv = UiKit.makeMediumText(this, label, 14f, UiKit.TEXT_MUTED);
    tv.setGravity(Gravity.CENTER);
    tv.setPadding(0, UiKit.dp(this, 11), 0, UiKit.dp(this, 11));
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
    if (idx == 1 && tuneTab != null) tuneTab.syncEndpointFromPrefs();
    if (idx == 2 && sourceTab != null) sourceTab.onTabSelected();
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

  private void setHeroStatus(String msg, boolean active) {
    this.isLive = active;
    int fill = UiKit.accentFill(starPortMode);
    int tonal = UiKit.accentTonal(starPortMode);
    int stroke = UiKit.accentStroke(starPortMode);
    statusTv.setText(msg);
    statusTv.setTextColor(active ? fill : UiKit.TEXT_MUTED);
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
          shizukuNotice = "No URL found in shared text";
          shizukuNoticeErr = true;
          syncLiveState();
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
      shizukuNotice = "Enter or share a video URL first";
      shizukuNoticeErr = true;
      syncLiveState();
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
    shizukuNotice = "Starting URL cast → " + (pkg != null ? pkg : "default") + "...";
    shizukuNoticeErr = false;
    setActiveCastMode(MODE_URL);
    syncLiveState();
    new Thread(new Runnable() {
      @Override public void run() {
        final String res = ShizukuBridge.castUrl(MainActivity.this, host, port, fps, qual, url, pkg);
        ui.post(new Runnable() {
          @Override public void run() {
            if ("ok".equals(res)) {
              shizukuNotice = null;
              shizukuNoticeErr = false;
              setActiveCastMode(MODE_URL);
            } else {
              shizukuNotice = res;
              shizukuNoticeErr = true;
              setActiveCastMode(MODE_NONE);
            }
            probeShizukuAsync();
          }
        });
      }
    }, "cc-shizuku-url").start();
  }

  @Override
  protected void onResume() {
    super.onResume();
    probeShizukuAsync();
    syncClusterModeFromHuAsync();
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
    Map<String, Integer> counts = new HashMap<String, Integer>();
    for (ResolveInfo ri : list) {
      String lbl = ri.loadLabel(pm).toString();
      Integer c = counts.get(lbl);
      counts.put(lbl, c == null ? 1 : c + 1);
    }
    for (ResolveInfo ri : list) {
      String lbl = ri.loadLabel(pm).toString();
      Integer c = counts.get(lbl);
      appLabels.add(c != null && c > 1 ? (lbl + " (" + ri.activityInfo.packageName + ")") : lbl);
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
    updateNetSummary();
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
    shizukuNotice = "Starting Shizuku VirtualDisplay...";
    shizukuNoticeErr = false;
    setActiveCastMode(MODE_SHIZUKU_APP);
    syncLiveState();
    new Thread(new Runnable() {
      @Override public void run() {
        final String res = ShizukuBridge.startVirtualDisplay(MainActivity.this, host, port, fps, qual, comp);
        ui.post(new Runnable() {
          @Override public void run() {
            if ("ok".equals(res)) {
              shizukuNotice = null;
              shizukuNoticeErr = false;
              setActiveCastMode(MODE_SHIZUKU_APP);
            } else {
              shizukuNotice = res;
              shizukuNoticeErr = true;
              setActiveCastMode(MODE_NONE);
            }
            probeShizukuAsync();
          }
        });
      }
    }, "cc-shizuku-start").start();
  }

  private void startProjection() {
    savePrefs();
    ShizukuBridge.stopVirtualDisplay();
    setActiveCastMode(MODE_NONE);
    MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
    startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJ);
  }

  private void stopAll() {
    ShizukuBridge.stopVirtualDisplay();
    Intent stop = new Intent(this, StreamService.class);
    stop.setAction(StreamService.ACTION_STOP);
    startService(stop);
    shizukuNotice = null;
    shizukuNoticeErr = false;
    setActiveCastMode(MODE_NONE);
    setHeroStatus("Stopped · " + targetSummary(), false);
    renderIdleShizukuCard();
    updateCastButtons();
  }

  @Override
  protected void onActivityResult(int req, int res, Intent data) {
    super.onActivityResult(req, res, data);
    if (req == REQ_PROJ && res == RESULT_OK && data != null) {
      setActiveCastMode(MODE_SCREEN);
      Intent svc = new Intent(this, StreamService.class);
      svc.putExtra(StreamService.EXTRA_CODE, res);
      svc.putExtra(StreamService.EXTRA_DATA, data);
      svc.putExtra(StreamService.EXTRA_HOST, hostEt.getText().toString().trim());
      svc.putExtra(StreamService.EXTRA_PORT, parseInt(portEt, 5290));
      svc.putExtra(StreamService.EXTRA_FPS, parseInt(fpsEt, 60));
      svc.putExtra(StreamService.EXTRA_QUALITY, parseInt(qualEt, 60));
      svc.putExtra(StreamService.EXTRA_CROP_Y, cropSeek.getProgress());
      startForegroundService(svc);
      syncLiveState();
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

  private EditText labeledInput(LinearLayout parent, String label, String def, String hint, int inputType) {
    TextView tv = UiKit.makeText(this, label, 13.5f, UiKit.TEXT_MUTED, false);
    tv.setPadding(0, UiKit.dp(this, 10), 0, UiKit.dp(this, 5));
    parent.addView(tv);
    EditText et = UiKit.makeField(this, def, hint);
    et.setInputType(inputType);
    parent.addView(et);
    return et;
  }

  private static int parseInt(EditText et, int def) {
    try { return Integer.parseInt(et.getText().toString().trim()); }
    catch (Throwable t) { return def; }
  }

  private TextView makeClusterPill(String label, final String modeVal) {
    TextView tv = UiKit.makeMediumText(this, label, 13.5f, UiKit.TEXT_MUTED);
    tv.setGravity(Gravity.CENTER);
    tv.setSingleLine(true);
    tv.setPadding(0, UiKit.dp(this, 8), 0, UiKit.dp(this, 8));
    tv.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { applyClusterDisplay(modeVal, null); }
    });
    return tv;
  }

  private TextView makeBarPill(String label, final String barVal) {
    TextView tv = UiKit.makeMediumText(this, label, 13f, UiKit.TEXT_MUTED);
    tv.setGravity(Gravity.CENTER);
    tv.setSingleLine(true);
    tv.setPadding(0, UiKit.dp(this, 7), 0, UiKit.dp(this, 7));
    tv.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { applyClusterDisplay(null, barVal); }
    });
    return tv;
  }

  private void updateClusterModeStyles() {
    if (clMapBtn == null) return;
    int fill = UiKit.accentFill(starPortMode);
    int onFill = UiKit.accentOnFill(starPortMode);
    styleTab(clMapBtn, "map".equals(clusterMode), fill, onFill);
    styleTab(clCieloBtn, "cielo".equals(clusterMode), fill, onFill);
    styleTab(clCastBtn, "cast".equals(clusterMode), fill, onFill);
    styleTab(clStockBtn, "stock".equals(clusterMode), fill, onFill);
    styleTab(barBubBtn, "bubbles".equals(aaBarMode), fill, onFill);
    styleTab(barBarBtn, "bar".equals(aaBarMode), fill, onFill);
    styleTab(barOffBtn, "off".equals(aaBarMode), fill, onFill);
    if (clusterModeStatusTv != null && clusterModeStatusTv.getText().length() == 0) {
      clusterModeStatusTv.setText("Active: " + prettyCluster(clusterMode) + " · AA Climate: " + prettyBar(aaBarMode));
    }
  }

  private static String prettyCluster(String m) {
    if ("cielo".equals(m)) return "Cielo HUD";
    if ("cast".equals(m)) return "Cast Stream";
    if ("stock".equals(m)) return "Stock Honda";
    return "Cluster Map";
  }

  private static String prettyBar(String b) {
    if ("bubbles".equals(b)) return "Bubbles";
    if ("off".equals(b)) return "Off";
    return "Persistent Bar";
  }

  private String bridgeBaseUrl() {
    String ep = getSharedPreferences(PREFS, MODE_PRIVATE).getString("hu_switch_endpoint", "192.168.77.1:5289").trim();
    if (ep.isEmpty()) ep = "192.168.77.1:5289";
    if (!ep.startsWith("http://") && !ep.startsWith("https://")) ep = "http://" + ep;
    return ep;
  }

  private void applyClusterDisplay(final String newMode, final String newBar) {
    if (newMode != null) clusterMode = newMode;
    if (newBar != null) aaBarMode = newBar;
    getSharedPreferences(PREFS, MODE_PRIVATE).edit()
        .putString("cluster_mode", clusterMode)
        .putString("aa_bar_mode", aaBarMode)
        .apply();
    updateClusterModeStyles();
    StringBuilder q = new StringBuilder("/cluster?");
    if (newMode != null) q.append("mode=").append(newMode);
    if (newBar != null) {
      if (newMode != null) q.append("&");
      q.append("bar=").append(newBar);
    }
    final String url = bridgeBaseUrl() + q.toString();
    clusterModeStatusTv.setText("Applying to Civic HU...");
    clusterModeStatusTv.setTextColor(UiKit.TEXT_MUTED);
    new Thread(new Runnable() {
      @Override public void run() {
        final String[] r = httpReq("POST", url, 3500);
        ui.post(new Runnable() {
          @Override public void run() {
            if (isFinishing() || isDestroyed()) return;
            if ("200".equals(r[0])) {
              parseClusterBody(r[1]);
              updateClusterModeStyles();
              clusterModeStatusTv.setText("Applied · " + prettyCluster(clusterMode) + " · AA Climate: " + prettyBar(aaBarMode));
              clusterModeStatusTv.setTextColor(UiKit.accentFill(starPortMode));
            } else {
              clusterModeStatusTv.setText("Saved locally (HU :5289 offline: " + r[1] + ")");
              clusterModeStatusTv.setTextColor(UiKit.TEXT_MUTED);
            }
          }
        });
      }
    }, "cc-cluster-set").start();
  }

  private void syncClusterModeFromHuAsync() {
    final String url = bridgeBaseUrl() + "/cluster";
    new Thread(new Runnable() {
      @Override public void run() {
        final String[] r = httpReq("GET", url, 2200);
        if ("200".equals(r[0])) {
          ui.post(new Runnable() {
            @Override public void run() {
              if (isFinishing() || isDestroyed()) return;
              parseClusterBody(r[1]);
              updateClusterModeStyles();
              clusterModeStatusTv.setText("Synced · " + prettyCluster(clusterMode) + " · AA Climate: " + prettyBar(aaBarMode));
              clusterModeStatusTv.setTextColor(UiKit.TEXT_MUTED);
            }
          });
        }
      }
    }, "cc-cluster-get").start();
  }

  private void parseClusterBody(String body) {
    if (body == null) return;
    String[] lines = body.split("\n");
    for (int i = 0; i < lines.length; i++) {
      String ln = lines[i].trim();
      if (ln.startsWith("mode=")) {
        String v = ln.substring(5).trim();
        if ("map".equals(v) || "cielo".equals(v) || "cast".equals(v) || "stock".equals(v)) clusterMode = v;
      } else if (ln.startsWith("cluster=")) {
        String v = ln.substring(8).trim();
        if ("map".equals(v) || "cielo".equals(v) || "cast".equals(v) || "stock".equals(v)) clusterMode = v;
      } else if (ln.startsWith("bar=")) {
        String v = ln.substring(4).trim();
        if ("bubbles".equals(v) || "bar".equals(v) || "off".equals(v)) aaBarMode = v;
      }
    }
    getSharedPreferences(PREFS, MODE_PRIVATE).edit()
        .putString("cluster_mode", clusterMode)
        .putString("aa_bar_mode", aaBarMode)
        .apply();
  }

  private void showHealthDialog() {
    final Dialog dlg = new Dialog(this, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen);
    dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);

    final int accent = UiKit.accentFill(starPortMode);
    final int onAccent = UiKit.accentOnFill(starPortMode);
    final int stroke = UiKit.accentStroke(starPortMode);

    LinearLayout shell = new LinearLayout(this);
    shell.setOrientation(LinearLayout.VERTICAL);
    shell.setBackgroundColor(UiKit.BG_CANVAS);
    shell.setFitsSystemWindows(true);
    shell.setPadding(UiKit.dp(this, 18), UiKit.dp(this, 24), UiKit.dp(this, 18), UiKit.dp(this, 28));

    LinearLayout top = new LinearLayout(this);
    top.setOrientation(LinearLayout.HORIZONTAL);
    top.setGravity(Gravity.CENTER_VERTICAL);
    LinearLayout tCol = new LinearLayout(this);
    tCol.setOrientation(LinearLayout.VERTICAL);
    tCol.addView(UiKit.makeText(this, "Civic HU Setup Check", 22, UiKit.TEXT_MAIN, true));
    tCol.addView(UiKit.makeText(this, bridgeBaseUrl() + "/health", 12.5f, UiKit.TEXT_MUTED, false));
    top.addView(tCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    TextView closePill = UiKit.makeBadge(this, "Close", UiKit.FIELD_BG, UiKit.HAIRLINE, UiKit.TEXT_MAIN);
    closePill.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { dlg.dismiss(); }
    });
    top.addView(closePill);
    shell.addView(top);

    final TextView summaryTv = UiKit.makeText(this, "Checking Civic HU bridge...", 13.5f, UiKit.TEXT_MUTED, false);
    summaryTv.setPadding(UiKit.dp(this, 2), UiKit.dp(this, 10), 0, UiKit.dp(this, 8));
    shell.addView(summaryTv);

    ScrollView sv = new ScrollView(this);
    LinearLayout.LayoutParams svLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
    svLp.setMargins(0, 0, 0, UiKit.dp(this, 10));

    final LinearLayout listBox = new LinearLayout(this);
    listBox.setOrientation(LinearLayout.VERTICAL);
    sv.addView(listBox);
    shell.addView(sv, svLp);

    final boolean[] showRaw = new boolean[] {false};
    final String[] lastRaw = new String[] {""};
    final TextView rawTv = UiKit.makeText(this, "", 12f, UiKit.TEXT_MUTED, false);
    rawTv.setTypeface(Typeface.MONOSPACE);
    rawTv.setLineSpacing(UiKit.dp(this, 4), 1f);
    rawTv.setPadding(UiKit.dp(this, 12), UiKit.dp(this, 10), UiKit.dp(this, 12), UiKit.dp(this, 10));
    rawTv.setBackground(UiKit.strokedRect(UiKit.CARD_BG, UiKit.HAIRLINE, UiKit.dp(this, 1), UiKit.dp(this, 16)));
    rawTv.setVisibility(View.GONE);

    final Button rawBtn = UiKit.makeButton(this, "Show Raw", UiKit.STONE_TONAL, UiKit.HAIRLINE, UiKit.STONE_INK, 22);
    rawBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) {
        showRaw[0] = !showRaw[0];
        rawBtn.setText(showRaw[0] ? "Hide Raw" : "Show Raw");
        rawTv.setVisibility(showRaw[0] && lastRaw[0].length() > 0 ? View.VISIBLE : View.GONE);
      }
    });

    final Runnable loadHealth = new Runnable() {
      @Override public void run() {
        summaryTv.setText("Querying " + bridgeBaseUrl() + "/health ...");
        summaryTv.setTextColor(UiKit.TEXT_MUTED);
        listBox.removeAllViews();
        final String url = bridgeBaseUrl() + "/health";
        new Thread(new Runnable() {
          @Override public void run() {
            final String[] r = httpReq("GET", url, 4000);
            ui.post(new Runnable() {
              @Override public void run() {
                if (isFinishing() || isDestroyed() || !dlg.isShowing()) return;
                listBox.removeAllViews();
                if ("200".equals(r[0])) {
                  lastRaw[0] = r[1].trim();
                  rawTv.setText(lastRaw[0]);
                  Map<String, String> kv = parseKvMap(lastRaw[0]);
                  int[] counts = populateHealthRows(listBox, kv);
                  listBox.addView(rawTv);
                  rawTv.setVisibility(showRaw[0] ? View.VISIBLE : View.GONE);
                  if (counts[2] > 0) {
                    summaryTv.setText(counts[0] + " pass · " + counts[1] + " warn · " + counts[2] + " fail");
                    summaryTv.setTextColor(UiKit.DANGER_INK);
                  } else if (counts[1] > 0) {
                    summaryTv.setText(counts[0] + " pass · " + counts[1] + " warn");
                    summaryTv.setTextColor(UiKit.SP_FILL);
                  } else {
                    summaryTv.setText("All " + counts[0] + " checks passed");
                    summaryTv.setTextColor(UiKit.AA_FILL);
                  }
                } else {
                  lastRaw[0] = "";
                  summaryTv.setText("Civic HU unreachable");
                  summaryTv.setTextColor(UiKit.DANGER_INK);
                  addHealthRow(listBox, "Control Bridge (:5289)", "FAIL",
                      "Cannot reach " + bridgeBaseUrl() + " (" + r[1] + ")",
                      "Connect phone to the Civic HU hotspot (192.168.77.1) or set Mac DHU (10.0.2.2:5289) in Source / AA DPI.");
                }
              }
            });
          }
        }, "cc-hu-health").start();
      }
    };

    LinearLayout btnRow = new LinearLayout(this);
    btnRow.setOrientation(LinearLayout.HORIZONTAL);
    LinearLayout.LayoutParams rawLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.85f);
    rawLp.setMargins(0, 0, UiKit.dp(this, 10), 0);
    btnRow.addView(rawBtn, rawLp);
    Button refBtn = UiKit.makeButton(this, "Refresh", accent, stroke, onAccent, 22);
    refBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { loadHealth.run(); }
    });
    btnRow.addView(refBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f));
    shell.addView(btnRow);

    dlg.setContentView(shell);
    Window w = dlg.getWindow();
    if (w != null) {
      w.setBackgroundDrawable(new ColorDrawable(UiKit.BG_CANVAS));
      w.setStatusBarColor(UiKit.BG_CANVAS);
      w.setNavigationBarColor(UiKit.BG_CANVAS);
    }
    dlg.show();
    loadHealth.run();
  }

  private static Map<String, String> parseKvMap(String body) {
    Map<String, String> m = new HashMap<String, String>();
    if (body == null) return m;
    String[] lines = body.split("\n");
    for (int i = 0; i < lines.length; i++) {
      String ln = lines[i].trim();
      int eq = ln.indexOf('=');
      if (eq > 0) m.put(ln.substring(0, eq).trim(), ln.substring(eq + 1).trim());
    }
    return m;
  }

  private int[] populateHealthRows(LinearLayout box, Map<String, String> kv) {
    int pass = 0, warn = 0, fail = 0;

    // 1. Hotspot & Control Bridge
    boolean apUp = "1".equals(kv.get("ap_up"));
    String apIp = kv.containsKey("ap_ip") ? kv.get("ap_ip") : "unknown";
    addHealthRow(box, "HU Hotspot & Bridge (:5289)", apUp ? "PASS" : "FAIL",
        apUp ? ("AP active at " + apIp) : ("AP IP " + apIp + " missing"),
        apUp ? null : "Check hostapd / waa_bridge startup script on the HU.");
    if (apUp) pass++; else fail++;

    // 2. Bluetooth & WPP RFCOMM
    String bt = kv.containsKey("bt_adapter") ? kv.get("bt_adapter") : "unknown";
    boolean rf = "1".equals(kv.get("rfcomm_registered"));
    String btPid = kv.containsKey("bluetoothd_pid") ? kv.get("bluetoothd_pid") : "?";
    String bonded = kv.containsKey("bonded_count") ? kv.get("bonded_count") : "?";
    String btState = ("ON".equals(bt) && rf) ? "PASS" : ("ON".equals(bt) ? "WARN" : "FAIL");
    addHealthRow(box, "Bluetooth & WPP RFCOMM", btState,
        "Adapter " + bt + " · bluetoothd pid " + btPid + " · RFCOMM " + (rf ? "registered" : "off") + " · bonded " + bonded,
        "PASS".equals(btState) ? null : "Turn HU Bluetooth ON and re-pair phone once if RFCOMM isn't discovered.");
    if ("PASS".equals(btState)) pass++; else if ("WARN".equals(btState)) warn++; else fail++;

    // 3. Wireless AA Transport
    boolean tcpListen = "1".equals(kv.get("aa_tcp_listening"));
    boolean tcpClient = "1".equals(kv.get("aa_tcp_client"));
    boolean galSock = "1".equals(kv.get("waa_gal_sock"));
    boolean stSock = "1".equals(kv.get("waa_state_sock"));
    String aaState = (tcpListen && galSock) ? "PASS" : (tcpListen ? "WARN" : "FAIL");
    addHealthRow(box, "Wireless AA Transport", aaState,
        "TCP :5288 " + (tcpListen ? "listening" : "down")
            + " · client " + (tcpClient ? "connected" : "idle")
            + " · @waa_gal " + (galSock ? "up" : "down")
            + " · @waa_state " + (stSock ? "up" : "down"),
        "PASS".equals(aaState) ? null : "Ensure aaroad Xposed module is enabled in AndroidAutoService.");
    if ("PASS".equals(aaState)) pass++; else if ("WARN".equals(aaState)) warn++; else fail++;

    // 4. Climate Bridge
    boolean climSock = "1".equals(kv.get("climate_sock"));
    boolean climConn = "1".equals(kv.get("climate_conn"));
    String climState = (climSock && climConn) ? "PASS" : (climSock ? "WARN" : "FAIL");
    addHealthRow(box, "Climate Bridge (@aaroad.climate)", climState,
        climSock ? (climConn ? "Socket up · HVAC ECU connected" : "Socket up · HVAC ECU offline/unpaired")
                 : "Socket not listening",
        "PASS".equals(climState) ? null : "Turn ignition ON (ACC/RUN) and confirm aaroad hooked VehicleCoordinationService.");
    if ("PASS".equals(climState)) pass++; else if ("WARN".equals(climState)) warn++; else fail++;

    // 5. Cluster Stream (non-destructive /proc/net/unix check)
    boolean csSock = "1".equals(kv.get("cstream_sock"));
    addHealthRow(box, "Cluster Stream (@aaroad.cstream)", csSock ? "PASS" : "WARN",
        csSock ? "Relay socket active (probed safely via /proc/net/unix)" : "Relay socket not listening",
        csSock ? null : "Verify Honda Hack process is running and /data/local/tmp/waa_no_cstream is absent.");
    if (csSock) pass++; else warn++;

    // 6. Active Modes & Tuning
    String cm = kv.containsKey("cluster_mode") ? kv.get("cluster_mode") : "?";
    String bm = kv.containsKey("bar_mode") ? kv.get("bar_mode") : "?";
    String fps = kv.containsKey("fps") ? kv.get("fps") : "?";
    String dpi = kv.containsKey("dpi") ? kv.get("dpi") : "?";
    String commaIp = kv.containsKey("comma_ip") ? kv.get("comma_ip") : "none";
    boolean swKill = "1".equals(kv.get("switch_kill"));
    String cfgState = swKill ? "WARN" : "PASS";
    addHealthRow(box, "Active Modes & Tuning", cfgState,
        "Cluster: " + cm + " · AA Climate: " + bm + " · " + fps + "fps / "
            + ("0".equals(dpi) ? "Stock" : dpi) + " DPI · comma: " + commaIp
            + (swKill ? " · switch disabled" : ""),
        swKill ? "Remove /data/local/tmp/waa_no_switch to enable Phone/StarPort switching." : null);
    if ("PASS".equals(cfgState)) pass++; else warn++;

    return new int[] {pass, warn, fail};
  }

  private void addHealthRow(LinearLayout box, String title, String status, String summary, String fixHint) {
    LinearLayout card = UiKit.makeCard(this, 20, UiKit.CARD_BG, UiKit.HAIRLINE);
    card.setPadding(UiKit.dp(this, 14), UiKit.dp(this, 12), UiKit.dp(this, 14), UiKit.dp(this, 12));
    LinearLayout head = new LinearLayout(this);
    head.setOrientation(LinearLayout.HORIZONTAL);
    head.setGravity(Gravity.CENTER_VERTICAL);
    head.addView(UiKit.makeText(this, title, 15f, UiKit.TEXT_MAIN, true),
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    int bg = "PASS".equals(status) ? UiKit.AA_TONAL
        : ("WARN".equals(status) ? UiKit.SP_TONAL : UiKit.DANGER_TONAL);
    int st = "PASS".equals(status) ? UiKit.AA_STROKE
        : ("WARN".equals(status) ? UiKit.SP_STROKE : UiKit.DANGER_STROKE);
    int fg = "PASS".equals(status) ? UiKit.AA_FILL
        : ("WARN".equals(status) ? UiKit.SP_FILL : UiKit.DANGER_INK);
    head.addView(UiKit.makeBadge(this, status, bg, st, fg));
    card.addView(head);

    TextView sum = UiKit.makeText(this, summary, 13f, UiKit.TEXT_BODY, false);
    sum.setPadding(0, UiKit.dp(this, 6), 0, 0);
    sum.setLineSpacing(UiKit.dp(this, 3), 1f);
    card.addView(sum);

    if (fixHint != null && fixHint.length() > 0) {
      TextView hint = UiKit.makeText(this, "Fix: " + fixHint, 12.5f, UiKit.TEXT_MUTED, false);
      hint.setPadding(0, UiKit.dp(this, 5), 0, 0);
      hint.setLineSpacing(UiKit.dp(this, 2), 1f);
      card.addView(hint);
    }
    box.addView(card);
  }

  private static String[] httpReq(String method, String urlStr, int timeoutMs) {
    HttpURLConnection c = null;
    InputStream in = null;
    try {
      c = (HttpURLConnection) new URL(urlStr).openConnection();
      c.setRequestMethod(method);
      c.setConnectTimeout(timeoutMs);
      c.setReadTimeout(timeoutMs);
      if ("POST".equals(method)) {
        c.setDoOutput(true);
        c.getOutputStream().close();
      }
      int code = c.getResponseCode();
      in = (code >= 200 && code < 400) ? c.getInputStream() : c.getErrorStream();
      String body = "";
      if (in != null) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        body = new String(bos.toByteArray(), "UTF-8");
      }
      return new String[] { String.valueOf(code), body };
    } catch (Throwable t) {
      String m = t.getMessage();
      return new String[] { "ERR", (m != null && !m.isEmpty()) ? m : t.getClass().getSimpleName() };
    } finally {
      if (in != null) try { in.close(); } catch (Throwable ignored) {}
      if (c != null) c.disconnect();
    }
  }
}
