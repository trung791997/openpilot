package com.starpilot.waabridge;

import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.atomic.AtomicBoolean;

// Civic Dash — 2019 Civic HU (800x480 landscape, API 17) cockpit control center.
// Designed with Civic Cockpit OLED / Cielo Precision tokens: zero-scroll 800x480 grid,
// vector Canvas icons (zero emojis), tactile press states, and live telemetry badges.
public class SwitchActivity extends Activity {
  private static final String PREFS = "waa_switch";
  private static final String PREF_PHONE = "phone_addr";
  static final String KILL_FILE = "/data/local/tmp/waa_no_switch";
  private static final String SOCKET = "waa_switch";
  private static final int GALAXY_PORT = 8082;

  // Civic Cockpit OLED / Cielo Precision Palette
  private static final int COL_BG = 0xFF070A0F;
  private static final int COL_CARD = 0xFF10151E;
  private static final int COL_WELL = 0xFF171E2B;
  private static final int COL_WELL_PRESS = 0xFF212B3D;
  private static final int COL_EDGE = 0xFF222B3A;
  private static final int COL_EDGE_HI = 0xFF334155;
  private static final int COL_TEXT = 0xFFF4F7FB;
  private static final int COL_BODY = 0xFFCBD5E1;
  private static final int COL_MUTED = 0xFF94A3B8;

  private static final int COL_AA = 0xFF5EEAD4;
  private static final int COL_AA_PRESS = 0xFF3CD4BE;
  private static final int COL_AA_INK = 0xFF041B1E;
  private static final int COL_AA_TONAL = 0xFF0B292D;
  private static final int COL_AA_STROKE = 0xFF1E5A63;

  private static final int COL_SP = 0xFFFBBF24;
  private static final int COL_SP_TONAL = 0xFF2B1F0A;
  private static final int COL_SP_STROKE = 0xFF614515;

  private static final int COL_PASS_BG = 0xFF0D2B20;
  private static final int COL_PASS_STROKE = 0xFF1D5E45;
  private static final int COL_PASS_FG = 0xFF34D399;

  private static final int COL_WARN_BG = 0xFF2B1F0A;
  private static final int COL_WARN_STROKE = 0xFF614515;
  private static final int COL_WARN_FG = 0xFFFBBF24;

  private static final int COL_OFF_FG = 0xFF94A3B8;

  private static final String[] MODE_KEYS = {"cielo", "map", "cast", "stock"};
  private static final String[] MODE_TITLES = {"Cielo HUD", "3D Map", "Phone Cast", "Stock"};
  private static final String[] MODE_SUBS = {
      "Turn cards & climate",
      "StarPilot road map",
      "576×192 H.264 feed",
      "Factory Honda dial"
  };
  private static final int[] MODE_ICON_KINDS = {
      DashIcons.CIELO, DashIcons.MAP, DashIcons.CAST, DashIcons.STOCK
  };
  private static final String[] BAR_KEYS = {"bubbles", "bar", "off"};
  private static final String[] BAR_LABELS = {"Bubbles", "Bar", "Off"};

  private TextView status;
  private TextView clusterBadge;
  private TextView clusterHint;
  private DashIcons.ClusterMiniPreview miniPreview;
  private TextView headerBridgePill;
  private TextView climateToggleBtn;
  private LinearLayout phoneBtn;
  private LinearLayout starBtn;
  private final LinearLayout[] modeBtns = new LinearLayout[4];
  private final ImageView[] modeIcons = new ImageView[4];
  private final TextView[] modeTitleViews = new TextView[4];
  private final TextView[] modeSubViews = new TextView[4];
  private final TextView[] barBtns = new TextView[3];
  private TextView themeDarkBtn;
  private TextView themeLightBtn;
  private TextView wifiDrivingBtn;
  private TextView wifiDebugBtn;
  private TextView wifiHint;
  private TextView relayBadge;
  private final ImageView[] healthIcons = new ImageView[4];
  private final TextView[] healthBadges = new TextView[4];
  private final TextView[] healthSubViews = new TextView[4];

  private String curMode = "cielo";
  private String curBar = "bubbles";
  private String curTheme = "dark";
  private boolean curDualZone = false;
  private boolean curDebugWifi = false;
  private boolean healthLoopRunning = false;
  private String lastHealthSummary;
  private final Handler ui = new Handler(Looper.getMainLooper());
  private static final AtomicBoolean busy = new AtomicBoolean();
  private final Runnable healthTick = new Runnable() {
    @Override
    public void run() {
      if (!healthLoopRunning) return;
      refreshHealthAsync();
      ui.postDelayed(this, 2000L);
    }
  };

  interface StatusSink {
    void onStatus(String msg);
  }

  static final class SwitchResult {
    final int httpCode;
    final String message;

    SwitchResult(int httpCode, String message) {
      this.httpCode = httpCode;
      this.message = message;
    }
  }

  private static final String PREF_COMMA = "comma_bt";

  static void classifyPeer(Context c, String pending, String peerIp) {
    try {
      if (pending == null || pending.length() != 17) return;
      String addr = pending.toUpperCase(java.util.Locale.US);
      String commaIp = WaaService.commaIpOnAp();
      if (commaIp == null) return;
      SharedPreferences p = c.getSharedPreferences(PREFS, MODE_PRIVATE);
      if (commaIp.equals(peerIp)) {
        p.edit().putString(PREF_COMMA, addr).commit();
        if (addr.equalsIgnoreCase(p.getString(PREF_PHONE, ""))) p.edit().remove(PREF_PHONE).commit();
        WaaService.logI("waa: switch: not remembering " + WaaService.maskMac(addr) + ": peer is the comma");
        return;
      }
      if (addr.equalsIgnoreCase(p.getString(PREF_COMMA, ""))) {
        WaaService.logI("waa: switch: not remembering " + WaaService.maskMac(addr) + ": peer is the comma");
        return;
      }
      if (!addr.equalsIgnoreCase(p.getString(PREF_PHONE, ""))) {
        p.edit().putString(PREF_PHONE, addr).commit();
        WaaService.logI("waa: switch: phone remembered " + WaaService.maskMac(addr));
      }
    } catch (Throwable t) {
      WaaService.logW("waa: switch classify failed: " + t);
    }
  }

  static void clearIfComma(Context c) {
    try {
      SharedPreferences p = c.getSharedPreferences(PREFS, MODE_PRIVATE);
      String ph = p.getString(PREF_PHONE, "");
      if (ph.length() == 17 && ph.equalsIgnoreCase(p.getString(PREF_COMMA, ""))) {
        p.edit().remove(PREF_PHONE).commit();
        WaaService.logI("waa: switch: cleared stored phone (equals comma)");
      }
    } catch (Throwable t) {
      WaaService.logW("waa: switch clear failed: " + t);
    }
  }

  private static String phoneAddr(Context c) {
    String a = c.getSharedPreferences(PREFS, MODE_PRIVATE).getString(PREF_PHONE, "");
    return a.length() == 17 ? a : null;
  }

  static String statusText(Context c) {
    String phone = phoneAddr(c);
    String commaIp = WaaService.commaIpOnAp();
    return "ok=1\n"
        + "kill=" + (new File(KILL_FILE).exists() ? "1" : "0") + "\n"
        + "phone=" + (phone != null ? WaaService.maskMac(phone) : "none") + "\n"
        + "comma_ip=" + (commaIp != null ? commaIp : "none") + "\n"
        + "busy=" + (busy.get() ? "1" : "0") + "\n";
  }

  static SwitchResult runSwitch(Context c, boolean toPhone, StatusSink sink) {
    if (new File(KILL_FILE).exists()) {
      String msg = "Switching is switched off (waa_no_switch file present).";
      emit(sink, msg);
      return new SwitchResult(503, msg);
    }
    String phone = phoneAddr(c);
    if (toPhone && phone == null) {
      String msg = "Connect your phone once from the HU menu first.";
      emit(sink, msg);
      return new SwitchResult(412, msg);
    }
    if (!busy.compareAndSet(false, true)) {
      return new SwitchResult(409, "Switch already in progress.");
    }
    try {
      return toPhone ? toPhone(phone, sink) : toStarPort(phone, sink);
    } catch (Throwable t) {
      String msg = "Failed: " + t;
      emit(sink, msg);
      return new SwitchResult(500, msg);
    } finally {
      busy.set(false);
    }
  }

  private static void emit(StatusSink sink, String s) {
    WaaService.logI("waa: switch: " + s);
    if (sink != null) sink.onStatus(s);
  }

  @Override
  protected void onCreate(Bundle b) {
    super.onCreate(b);
    String[] cc = WaaService.loadClusterConfig(this);
    curMode = cc[0];
    curBar = cc[1];
    String[] cu = WaaService.loadCieloUiConfig(this);
    curTheme = cu[0];
    curDualZone = "true".equals(cu[1]);

    DisplayMetrics dm = getResources().getDisplayMetrics();
    boolean wide = dm.widthPixels > dm.heightPixels || (dm.widthPixels / Math.max(1f, dm.density)) >= 600f;

    ScrollView scroll = new ScrollView(this);
    scroll.setBackgroundColor(COL_BG);
    scroll.setFillViewport(true);
    scroll.setVerticalScrollBarEnabled(false);

    LinearLayout page = new LinearLayout(this);
    page.setOrientation(LinearLayout.VERTICAL);
    page.setBackgroundColor(COL_BG);
    page.setPadding(dp(12), dp(6), dp(12), dp(6));
    scroll.addView(page, new ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

    page.addView(buildHeader(), spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(6)));

    LinearLayout leftCol = new LinearLayout(this);
    leftCol.setOrientation(LinearLayout.VERTICAL);
    leftCol.addView(buildClusterCard(), spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(6)));
    leftCol.addView(buildDisplayCard(), spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, wide ? 0 : dp(6)));

    LinearLayout rightCol = new LinearLayout(this);
    rightCol.setOrientation(LinearLayout.VERTICAL);
    rightCol.addView(buildSourceCard(), spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(6)));
    rightCol.addView(buildHealthCard(), new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

    if (wide) {
      LinearLayout cols = new LinearLayout(this);
      cols.setOrientation(LinearLayout.HORIZONTAL);
      LinearLayout.LayoutParams lpL = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.18f);
      lpL.rightMargin = dp(10);
      LinearLayout.LayoutParams lpR = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
      cols.addView(leftCol, lpL);
      cols.addView(rightCol, lpR);
      page.addView(cols, new LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    } else {
      page.addView(leftCol);
      page.addView(rightCol);
    }

    setContentView(scroll);
    syncControlsUi();
  }

  private View buildHeader() {
    LinearLayout row = new LinearLayout(this);
    row.setOrientation(LinearLayout.HORIZONTAL);
    row.setGravity(Gravity.CENTER_VERTICAL);
    row.setMinimumHeight(dp(38));

    // Custom Civic Dash mini tach emblem
    ImageView emblem = new ImageView(this);
    emblem.setImageDrawable(DashIcons.icon(this, DashIcons.EMBLEM, COL_AA, 24));
    LinearLayout.LayoutParams emLp = new LinearLayout.LayoutParams(dp(32), dp(32));
    emLp.rightMargin = dp(8);
    LinearLayout emWrap = new LinearLayout(this);
    emWrap.setGravity(Gravity.CENTER);
    emWrap.setBackgroundDrawable(DashIcons.roundRect(COL_CARD, COL_EDGE, 1, dp(9)));
    emWrap.addView(emblem, new LinearLayout.LayoutParams(dp(24), dp(24)));
    row.addView(emWrap, emLp);

    LinearLayout titles = new LinearLayout(this);
    titles.setOrientation(LinearLayout.VERTICAL);
    titles.addView(makeText("Civic Dash", 17, COL_TEXT, true));
    titles.addView(makeText("2019 Civic · Cockpit Control", 10, COL_MUTED, false));
    row.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    TextView climBtn = makePillButton("Climate", COL_WELL, COL_WELL_PRESS, COL_EDGE, COL_TEXT, 11, dp(10), dp(6));
    climBtn.setMinimumHeight(dp(34));
    setLeadingIcon(climBtn, DashIcons.CLIMATE, COL_AA, 15, dp(6));
    climBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { openClimateApp(); }
    });
    LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    cbLp.rightMargin = dp(8);
    row.addView(climBtn, cbLp);

    headerBridgePill = makeStatusPill("LOCAL", COL_WELL, COL_EDGE, COL_OFF_FG, COL_OFF_FG);
    row.addView(headerBridgePill, new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    return row;
  }

  private View buildClusterCard() {
    LinearLayout card = makeCard();

    LinearLayout top = new LinearLayout(this);
    top.setOrientation(LinearLayout.HORIZONTAL);
    top.setGravity(Gravity.CENTER_VERTICAL);
    TextView lbl = makeText("INSTRUMENT CLUSTER", 10, COL_MUTED, true);
    top.addView(lbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    clusterBadge = makeStatusPill("Cielo HUD", COL_AA_TONAL, COL_AA_STROKE, COL_AA, COL_AA);
    top.addView(clusterBadge);
    card.addView(top, spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(5)));

    miniPreview = new DashIcons.ClusterMiniPreview(this);
    card.addView(miniPreview, spaced(ViewGroup.LayoutParams.MATCH_PARENT, dp(26), 0, 0, 0, dp(6)));

    for (int r = 0; r < 2; r++) {
      LinearLayout gridRow = new LinearLayout(this);
      gridRow.setOrientation(LinearLayout.HORIZONTAL);
      for (int c = 0; c < 2; c++) {
        final int idx = r * 2 + c;
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER_VERTICAL);
        tile.setPadding(dp(9), dp(5), dp(9), dp(5));
        tile.setClickable(true);
        tile.setFocusable(true);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        ImageView iv = new ImageView(this);
        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(dp(18), dp(18));
        ivLp.rightMargin = dp(7);
        head.addView(iv, ivLp);
        TextView tvTitle = makeText(MODE_TITLES[idx], 14, COL_TEXT, true);
        tvTitle.setSingleLine(true);
        head.addView(tvTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tile.addView(head);

        TextView tvSub = makeText(MODE_SUBS[idx], 10, COL_MUTED, false);
        tvSub.setSingleLine(true);
        tvSub.setEllipsize(TextUtils.TruncateAt.END);
        tile.addView(tvSub, spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, dp(25), dp(1), 0, 0));

        tile.setOnClickListener(new View.OnClickListener() {
          @Override public void onClick(View v) { selectClusterMode(MODE_KEYS[idx]); }
        });
        modeBtns[idx] = tile;
        modeIcons[idx] = iv;
        modeTitleViews[idx] = tvTitle;
        modeSubViews[idx] = tvSub;
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        if (c == 0) tLp.rightMargin = dp(7);
        gridRow.addView(tile, tLp);
      }
      card.addView(gridRow, spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, r == 0 ? dp(6) : dp(5)));
    }

    clusterHint = makeText("Synced to cluster · applies within 1 s", 10, COL_MUTED, false);
    clusterHint.setSingleLine(true);
    card.addView(clusterHint);
    return card;
  }

  private View buildDisplayCard() {
    LinearLayout card = makeCard();
    card.addView(makeText("MAIN SCREEN & CLIMATE", 10, COL_MUTED, true),
        spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(5)));

    // Row 1: AA Climate Overlay (Bubbles | Bar | Off)
    LinearLayout barRow = new LinearLayout(this);
    barRow.setOrientation(LinearLayout.HORIZONTAL);
    barRow.setGravity(Gravity.CENTER_VERTICAL);
    barRow.addView(makeText("AA Overlay", 12, COL_TEXT, true),
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.72f));
    LinearLayout barSeg = new LinearLayout(this);
    barSeg.setOrientation(LinearLayout.HORIZONTAL);
    barSeg.setBackgroundDrawable(DashIcons.roundRect(COL_WELL, COL_EDGE, 1, dp(10)));
    barSeg.setPadding(dp(2), dp(2), dp(2), dp(2));
    for (int i = 0; i < BAR_KEYS.length; i++) {
      final int idx = i;
      TextView b = makeText(BAR_LABELS[i], 11, COL_MUTED, true);
      b.setGravity(Gravity.CENTER);
      b.setPadding(dp(4), dp(5), dp(4), dp(5));
      b.setMinimumHeight(dp(28));
      b.setClickable(true);
      b.setFocusable(true);
      b.setOnClickListener(new View.OnClickListener() {
        @Override public void onClick(View v) { selectBarMode(BAR_KEYS[idx]); }
      });
      barBtns[i] = b;
      barSeg.addView(b, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    }
    barRow.addView(barSeg, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.55f));
    card.addView(barRow, spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(5)));

    // Row 2: Climate Theme (Dark | Light) + Full-Screen Cielo / Stock toggle
    LinearLayout themeRow = new LinearLayout(this);
    themeRow.setOrientation(LinearLayout.HORIZONTAL);
    themeRow.setGravity(Gravity.CENTER_VERTICAL);
    themeRow.addView(makeText("Climate UI", 12, COL_TEXT, true),
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.72f));

    LinearLayout rightControls = new LinearLayout(this);
    rightControls.setOrientation(LinearLayout.HORIZONTAL);
    rightControls.setGravity(Gravity.CENTER_VERTICAL);

    LinearLayout themeSeg = new LinearLayout(this);
    themeSeg.setOrientation(LinearLayout.HORIZONTAL);
    themeSeg.setBackgroundDrawable(DashIcons.roundRect(COL_WELL, COL_EDGE, 1, dp(10)));
    themeSeg.setPadding(dp(2), dp(2), dp(2), dp(2));
    themeDarkBtn = makeText("Dark", 11, COL_MUTED, true);
    themeDarkBtn.setGravity(Gravity.CENTER);
    themeDarkBtn.setPadding(dp(6), dp(5), dp(6), dp(5));
    themeDarkBtn.setMinimumHeight(dp(28));
    themeDarkBtn.setClickable(true);
    themeDarkBtn.setFocusable(true);
    themeDarkBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { selectClimateTheme("dark"); }
    });
    themeLightBtn = makeText("Light", 11, COL_MUTED, true);
    themeLightBtn.setGravity(Gravity.CENTER);
    themeLightBtn.setPadding(dp(6), dp(5), dp(6), dp(5));
    themeLightBtn.setMinimumHeight(dp(28));
    themeLightBtn.setClickable(true);
    themeLightBtn.setFocusable(true);
    themeLightBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { selectClimateTheme("light"); }
    });
    themeSeg.addView(themeDarkBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    themeSeg.addView(themeLightBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    LinearLayout.LayoutParams tSegLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f);
    tSegLp.rightMargin = dp(7);
    rightControls.addView(themeSeg, tSegLp);

    climateToggleBtn = makeStatusPill("Cielo", COL_PASS_BG, COL_PASS_STROKE, COL_PASS_FG, COL_PASS_FG);
    climateToggleBtn.setMinimumHeight(dp(32));
    climateToggleBtn.setGravity(Gravity.CENTER);
    climateToggleBtn.setClickable(true);
    climateToggleBtn.setFocusable(true);
    climateToggleBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { toggleCieloClimate(); }
    });
    rightControls.addView(climateToggleBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.85f));

    themeRow.addView(rightControls, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.55f));
    card.addView(themeRow);
    return card;
  }

  private View buildSourceCard() {
    LinearLayout card = makeCard();
    card.addView(makeText("PROJECTION SOURCE", 10, COL_MUTED, true),
        spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(5)));

    LinearLayout btnRow = new LinearLayout(this);
    btnRow.setOrientation(LinearLayout.HORIZONTAL);
    phoneBtn = new LinearLayout(this);
    phoneBtn.setOrientation(LinearLayout.HORIZONTAL);
    phoneBtn.setGravity(Gravity.CENTER);
    phoneBtn.setClickable(true);
    phoneBtn.setFocusable(true);
    phoneBtn.setBackgroundDrawable(DashIcons.pressable(COL_AA, COL_AA_PRESS, COL_AA_STROKE, COL_AA_STROKE, 1, dp(11)));
    ImageView phoneBtnIcon = new ImageView(this);
    phoneBtnIcon.setImageDrawable(DashIcons.icon(this, DashIcons.PHONE, COL_AA_INK, 15));
    LinearLayout.LayoutParams piLp = new LinearLayout.LayoutParams(dp(15), dp(15));
    piLp.rightMargin = dp(6);
    phoneBtn.addView(phoneBtnIcon, piLp);
    TextView phoneBtnText = makeText("Phone · AA", 13, COL_AA_INK, true);
    phoneBtn.addView(phoneBtnText);
    phoneBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { start(true); }
    });

    starBtn = new LinearLayout(this);
    starBtn.setOrientation(LinearLayout.HORIZONTAL);
    starBtn.setGravity(Gravity.CENTER);
    starBtn.setClickable(true);
    starBtn.setFocusable(true);
    starBtn.setBackgroundDrawable(DashIcons.pressable(COL_WELL, COL_WELL_PRESS, COL_SP_STROKE, COL_SP_STROKE, 1, dp(11)));
    ImageView starBtnIcon = new ImageView(this);
    starBtnIcon.setImageDrawable(DashIcons.icon(this, DashIcons.STARPORT, COL_SP, 15));
    LinearLayout.LayoutParams siLp = new LinearLayout.LayoutParams(dp(15), dp(15));
    siLp.rightMargin = dp(6);
    starBtn.addView(starBtnIcon, siLp);
    TextView starBtnText = makeText("StarPort", 13, COL_SP, true);
    starBtn.addView(starBtnText);
    starBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { start(false); }
    });

    LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(0, dp(40), 1f);
    pLp.rightMargin = dp(7);
    btnRow.addView(phoneBtn, pLp);
    btnRow.addView(starBtn, new LinearLayout.LayoutParams(0, dp(40), 1f));
    card.addView(btnRow, spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(5)));

    status = makeText("Pick a source.", 10, COL_MUTED, false);
    status.setSingleLine(true);
    status.setEllipsize(TextUtils.TruncateAt.END);
    card.addView(status);

    View div = new View(this);
    div.setBackgroundColor(COL_EDGE);
    card.addView(div, spaced(ViewGroup.LayoutParams.MATCH_PARENT, 1, 0, dp(6), 0, dp(6)));

    LinearLayout wifiRow = new LinearLayout(this);
    wifiRow.setOrientation(LinearLayout.HORIZONTAL);
    wifiRow.setGravity(Gravity.CENTER_VERTICAL);
    ImageView wifiIv = new ImageView(this);
    wifiIv.setImageDrawable(DashIcons.icon(this, DashIcons.WIFI, COL_MUTED, 14));
    LinearLayout.LayoutParams wiLp = new LinearLayout.LayoutParams(dp(14), dp(14));
    wiLp.rightMargin = dp(5);
    wifiRow.addView(wifiIv, wiLp);
    wifiRow.addView(makeText("Wi-Fi", 12, COL_TEXT, true),
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.72f));

    LinearLayout wifiSeg = new LinearLayout(this);
    wifiSeg.setOrientation(LinearLayout.HORIZONTAL);
    wifiSeg.setBackgroundDrawable(DashIcons.roundRect(COL_WELL, COL_EDGE, 1, dp(10)));
    wifiSeg.setPadding(dp(2), dp(2), dp(2), dp(2));
    wifiDrivingBtn = makeText("Driving", 11, COL_MUTED, true);
    wifiDrivingBtn.setGravity(Gravity.CENTER);
    wifiDrivingBtn.setPadding(dp(6), dp(5), dp(6), dp(5));
    wifiDrivingBtn.setMinimumHeight(dp(28));
    wifiDrivingBtn.setClickable(true);
    wifiDrivingBtn.setFocusable(true);
    wifiDrivingBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { selectWifiMode(false); }
    });
    wifiDebugBtn = makeText("Debug", 11, COL_MUTED, true);
    wifiDebugBtn.setGravity(Gravity.CENTER);
    wifiDebugBtn.setPadding(dp(6), dp(5), dp(6), dp(5));
    wifiDebugBtn.setMinimumHeight(dp(28));
    wifiDebugBtn.setClickable(true);
    wifiDebugBtn.setFocusable(true);
    wifiDebugBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { selectWifiMode(true); }
    });
    wifiSeg.addView(wifiDrivingBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    wifiSeg.addView(wifiDebugBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    wifiRow.addView(wifiSeg, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.45f));
    card.addView(wifiRow, spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(4)));

    wifiHint = makeText("Driving · AP dedicated to Wireless AA", 10, COL_MUTED, false);
    wifiHint.setSingleLine(true);
    wifiHint.setEllipsize(TextUtils.TruncateAt.END);
    card.addView(wifiHint);
    return card;
  }

  private View buildHealthCard() {
    LinearLayout card = makeCard();
    LinearLayout top = new LinearLayout(this);
    top.setOrientation(LinearLayout.HORIZONTAL);
    top.setGravity(Gravity.CENTER_VERTICAL);
    top.addView(makeText("SYSTEM TELEMETRY", 10, COL_MUTED, true),
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    relayBadge = makeText("relay: " + WaaNativeRelay.backend(), 10, COL_AA, true);
    relayBadge.setTypeface(Typeface.MONOSPACE);
    top.addView(relayBadge);
    card.addView(top, spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(5)));

    String[] names = {"Hotspot", "Bluetooth", "HVAC ECU", "Stream"};
    String[] initSubs = {"Checking AP…", "Checking BT…", "Checking ECU…", "Checking socket…"};
    int[] kinds = {DashIcons.BRIDGE, DashIcons.BT, DashIcons.ECU, DashIcons.STREAM};

    for (int r = 0; r < 2; r++) {
      LinearLayout row = new LinearLayout(this);
      row.setOrientation(LinearLayout.HORIZONTAL);
      for (int c = 0; c < 2; c++) {
        int i = r * 2 + c;
        LinearLayout well = new LinearLayout(this);
        well.setOrientation(LinearLayout.VERTICAL);
        well.setGravity(Gravity.CENTER_VERTICAL);
        well.setPadding(dp(8), dp(6), dp(8), dp(6));
        well.setBackgroundDrawable(DashIcons.roundRect(COL_WELL, COL_EDGE, 1, dp(10)));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        ImageView iv = new ImageView(this);
        iv.setImageDrawable(DashIcons.icon(this, kinds[i], COL_MUTED, 14));
        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(dp(14), dp(14));
        ivLp.rightMargin = dp(5);
        head.addView(iv, ivLp);
        TextView nameTv = makeText(names[i], 11, COL_TEXT, true);
        nameTv.setSingleLine(true);
        nameTv.setEllipsize(TextUtils.TruncateAt.END);
        head.addView(nameTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView badge = makeCompactBadge("WAIT", COL_CARD, COL_EDGE, COL_MUTED);
        head.addView(badge);
        well.addView(head);

        TextView sub = makeText(initSubs[i], 10, COL_MUTED, false);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        well.addView(sub, spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, dp(2), 0, 0));

        healthIcons[i] = iv;
        healthBadges[i] = badge;
        healthSubViews[i] = sub;

        LinearLayout.LayoutParams wLp = new LinearLayout.LayoutParams(0, dp(45), 1f);
        if (c == 0) wLp.rightMargin = dp(7);
        row.addView(well, wLp);
      }
      card.addView(row, spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, r == 0 ? dp(6) : 0));
    }
    return card;
  }

  @Override
  protected void onResume() {
    super.onResume();
    String[] cc = WaaService.loadClusterConfig(this);
    curMode = cc[0];
    curBar = cc[1];
    String[] cu = WaaService.loadCieloUiConfig(this);
    curTheme = cu[0];
    curDualZone = "true".equals(cu[1]);
    curDebugWifi = HotspotGuard.isDebugWifiMode();
    syncControlsUi();

    boolean off = new File(KILL_FILE).exists();
    setSourceButtonsEnabled(!off && !busy.get());
    if (off) status.setText("Switching disabled (waa_no_switch present).");
    else if (phoneAddr(this) == null) status.setText("Pair phone once from HU menu first.");
    else status.setText("Ready · pick projection source.");

    lastHealthSummary = null;
    healthLoopRunning = true;
    ui.removeCallbacks(healthTick);
    ui.post(healthTick);
  }

  @Override
  protected void onPause() {
    healthLoopRunning = false;
    ui.removeCallbacks(healthTick);
    super.onPause();
  }

  private void selectClusterMode(String mode) {
    curMode = mode;
    try {
      WaaService.saveClusterConfig(this, new String[] {curMode, curBar});
      clusterHint.setText("Saved mode=" + curMode + " · cluster updates within 1 s");
    } catch (Throwable t) {
      clusterHint.setText("Save failed: " + t.getMessage());
    }
    syncControlsUi();
  }

  private void selectBarMode(String bar) {
    curBar = bar;
    try {
      WaaService.saveClusterConfig(this, new String[] {curMode, curBar});
      clusterHint.setText("Saved bar=" + curBar + " · AA updates within 1 s");
    } catch (Throwable t) {
      clusterHint.setText("Save failed: " + t.getMessage());
    }
    syncControlsUi();
  }

  private void selectClimateTheme(String theme) {
    curTheme = theme;
    try {
      WaaService.saveCieloUiConfig(this, curTheme, curDualZone);
      clusterHint.setText("Saved climate theme=" + curTheme + " (single-zone)");
    } catch (Throwable t) {
      clusterHint.setText("Save failed: " + t.getMessage());
    }
    syncControlsUi();
  }

  private void toggleCieloClimate() {
    File kf = new File(WaaService.CIELO_CLIMATE_KILL);
    try {
      if (kf.exists()) {
        if (!kf.delete() && new File("/system/xbin/su").exists()) {
          Process p = Runtime.getRuntime().exec(new String[] {
              "/system/xbin/su", "-c", "rm -f " + WaaService.CIELO_CLIMATE_KILL
          });
          p.waitFor();
        }
        clusterHint.setText(kf.exists()
            ? "Cannot remove kill switch (needs HU shell)."
            : "Cielo Climate Screen enabled.");
      } else {
        boolean created = false;
        try { created = kf.createNewFile(); } catch (Throwable ignored) {}
        if (!created && new File("/system/xbin/su").exists()) {
          Process p = Runtime.getRuntime().exec(new String[] {
              "/system/xbin/su", "-c",
              "touch " + WaaService.CIELO_CLIMATE_KILL + " && chmod 666 " + WaaService.CIELO_CLIMATE_KILL
          });
          p.waitFor();
        }
        clusterHint.setText(!kf.exists()
            ? "Cannot write kill switch (needs HU shell)."
            : "Stock Honda Climate restored.");
      }
    } catch (Throwable t) {
      clusterHint.setText("Toggle needs /data/local/tmp write access.");
    }
    syncControlsUi();
  }

  private void openClimateApp() {
    try {
      Intent i = new Intent();
      i.setComponent(new ComponentName(
          "com.mitsubishielectric.ada.app.aircon",
          "com.mitsubishielectric.ada.app.aircon.AirconClimateActivity"));
      i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
      startActivity(i);
    } catch (Throwable t) {
      clusterHint.setText("Factory Climate app not installed on this device.");
    }
  }

  private void selectWifiMode(final boolean debug) {
    curDebugWifi = debug;
    syncControlsUi();
    Thread t = new Thread(new Runnable() {
      @Override
      public void run() {
        HotspotGuard.setDebugWifiMode(debug);
      }
    }, "waa-ui-wifi");
    t.setDaemon(true);
    t.start();
  }

  private void syncControlsUi() {
    String activeLabel = "Cielo HUD";
    for (int i = 0; i < MODE_KEYS.length; i++) {
      boolean sel = MODE_KEYS[i].equals(curMode);
      if (sel) activeLabel = MODE_TITLES[i];
      modeBtns[i].setBackgroundDrawable(DashIcons.pressable(
          sel ? COL_AA_TONAL : COL_WELL,
          sel ? 0xFF10383E : COL_WELL_PRESS,
          sel ? COL_AA : COL_EDGE,
          sel ? COL_AA : COL_EDGE_HI,
          sel ? Math.max(2, dp(1)) : 1,
          dp(12)));
      modeIcons[i].setImageDrawable(DashIcons.icon(this, MODE_ICON_KINDS[i], sel ? COL_AA : COL_MUTED, 18));
      modeTitleViews[i].setTextColor(sel ? COL_AA : COL_TEXT);
      modeSubViews[i].setTextColor(sel ? COL_BODY : COL_MUTED);
    }
    clusterBadge.setText(activeLabel);
    if (miniPreview != null) miniPreview.setMode(curMode);

    for (int i = 0; i < BAR_KEYS.length; i++) {
      boolean sel = BAR_KEYS[i].equals(curBar);
      barBtns[i].setBackgroundDrawable(sel
          ? DashIcons.roundRect(COL_SP_TONAL, COL_SP_STROKE, 1, dp(9))
          : DashIcons.pressable(Color.TRANSPARENT, COL_WELL_PRESS, 0, 0, 0, dp(9)));
      barBtns[i].setTextColor(sel ? COL_SP : COL_MUTED);
    }

    boolean isLight = "light".equals(curTheme);
    themeDarkBtn.setBackgroundDrawable(!isLight
        ? DashIcons.roundRect(COL_AA_TONAL, COL_AA_STROKE, 1, dp(9))
        : DashIcons.pressable(Color.TRANSPARENT, COL_WELL_PRESS, 0, 0, 0, dp(9)));
    themeDarkBtn.setTextColor(!isLight ? COL_AA : COL_MUTED);
    themeLightBtn.setBackgroundDrawable(isLight
        ? DashIcons.roundRect(COL_AA_TONAL, COL_AA_STROKE, 1, dp(9))
        : DashIcons.pressable(Color.TRANSPARENT, COL_WELL_PRESS, 0, 0, 0, dp(9)));
    themeLightBtn.setTextColor(isLight ? COL_AA : COL_MUTED);

    boolean climDisabled = new File(WaaService.CIELO_CLIMATE_KILL).exists();
    styleStatusPill(climateToggleBtn,
        climDisabled ? "Stock" : "Cielo",
        climDisabled ? COL_WARN_BG : COL_PASS_BG,
        climDisabled ? COL_WARN_STROKE : COL_PASS_STROKE,
        climDisabled ? COL_WARN_FG : COL_PASS_FG,
        climDisabled ? COL_WARN_FG : COL_PASS_FG);

    if (wifiDrivingBtn != null && wifiDebugBtn != null) {
      wifiDrivingBtn.setBackgroundDrawable(!curDebugWifi
          ? DashIcons.roundRect(COL_PASS_BG, COL_PASS_STROKE, 1, dp(9))
          : DashIcons.pressable(Color.TRANSPARENT, COL_WELL_PRESS, 0, 0, 0, dp(9)));
      wifiDrivingBtn.setTextColor(!curDebugWifi ? COL_PASS_FG : COL_MUTED);
      wifiDebugBtn.setBackgroundDrawable(curDebugWifi
          ? DashIcons.roundRect(COL_WARN_BG, COL_WARN_STROKE, 1, dp(9))
          : DashIcons.pressable(Color.TRANSPARENT, COL_WELL_PRESS, 0, 0, 0, dp(9)));
      wifiDebugBtn.setTextColor(curDebugWifi ? COL_WARN_FG : COL_MUTED);
      if (wifiHint != null) {
        wifiHint.setText(curDebugWifi
            ? "Debug · Wi-Fi client + SSH/Tailscale on"
            : "Driving · AP dedicated to Wireless AA");
      }
    }
  }

  private void refreshHealthAsync() {
    Thread t = new Thread(new Runnable() {
      @Override
      public void run() {
        final String sum = WaaService.quickHealthSummary(SwitchActivity.this);
        ui.post(new Runnable() {
          @Override
          public void run() { applyHealthSummary(sum); }
        });
      }
    }, "waa-ui-health");
    t.setDaemon(true);
    t.start();
  }

  private void setSourceButtonsEnabled(boolean enabled) {
    phoneBtn.setEnabled(enabled);
    starBtn.setEnabled(enabled);
    float alpha = enabled ? 1f : 0.45f;
    phoneBtn.setAlpha(alpha);
    starBtn.setAlpha(alpha);
  }

  private void applyHealthSummary(String sum) {
    if (sum != null && sum.equals(lastHealthSummary)) return;
    lastHealthSummary = sum;
    boolean apUp = sum.contains("ap_up=1");
    boolean waaGal = sum.contains("waa_gal=1");
    boolean btOn = sum.contains("bt=ON");
    boolean climSock = sum.contains("climate_sock=1");
    boolean climConn = sum.contains("climate_conn=1");
    boolean cstream = sum.contains("cstream_sock=1");
    boolean bridge = sum.contains("bridge=1");

    styleStatusPill(headerBridgePill,
        bridge ? "HU LIVE" : "LOCAL",
        bridge ? COL_PASS_BG : COL_WELL,
        bridge ? COL_PASS_STROKE : COL_EDGE,
        bridge ? COL_PASS_FG : COL_OFF_FG,
        bridge ? COL_PASS_FG : COL_OFF_FG);

    if (relayBadge != null) {
      relayBadge.setText("relay: " + WaaNativeRelay.backend());
    }

    setHealthRow(0, DashIcons.BRIDGE, (apUp && waaGal) ? "OK" : (apUp || waaGal ? "WAIT" : "OFF"),
        (apUp && waaGal), (apUp || waaGal),
        "AP " + (apUp ? "up" : "down") + " · @waa_gal " + (waaGal ? "up" : "wait"));
    setHealthRow(1, DashIcons.BT, btOn ? "OK" : "OFF", btOn, false,
        btOn ? "Adapter ON" : "Unavailable");
    setHealthRow(2, DashIcons.ECU, (climSock && climConn) ? "OK" : (climSock ? "WAIT" : "OFF"),
        (climSock && climConn), climSock,
        climConn ? "HVAC ECU live" : (climSock ? "ECU idle" : "Not hooked"));
    setHealthRow(3, DashIcons.STREAM, cstream ? "OK" : "OFF", cstream, false,
        cstream ? "cstream ready" : "Idle / standby");
  }

  private void setHealthRow(int idx, int iconKind, String pill, boolean ok, boolean warn, String sub) {
    healthSubViews[idx].setText(sub);
    int bg = ok ? COL_PASS_BG : (warn ? COL_WARN_BG : COL_CARD);
    int stroke = ok ? COL_PASS_STROKE : (warn ? COL_WARN_STROKE : COL_EDGE);
    int fg = ok ? COL_PASS_FG : (warn ? COL_WARN_FG : COL_MUTED);
    healthBadges[idx].setText(pill);
    healthBadges[idx].setBackgroundDrawable(DashIcons.roundRect(bg, stroke, 1, dp(7)));
    healthBadges[idx].setTextColor(fg);
    healthIcons[idx].setImageDrawable(DashIcons.icon(this, iconKind, ok ? COL_PASS_FG : (warn ? COL_WARN_FG : COL_MUTED), 14));
  }

  private LinearLayout makeCard() {
    LinearLayout card = new LinearLayout(this);
    card.setOrientation(LinearLayout.VERTICAL);
    card.setPadding(dp(10), dp(8), dp(10), dp(8));
    card.setBackgroundDrawable(DashIcons.roundRect(COL_CARD, COL_EDGE, 1, dp(14)));
    return card;
  }

  private TextView makeText(String s, int sp, int color, boolean bold) {
    TextView tv = new TextView(this);
    tv.setText(s);
    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
    tv.setTextColor(color);
    tv.setTypeface(Typeface.create("sans-serif", bold ? Typeface.BOLD : Typeface.NORMAL));
    return tv;
  }

  private TextView makePillButton(String s, int bg, int pressedBg, int stroke, int fg, int sp, int padH, int padV) {
    TextView tv = makeText(s, sp, fg, true);
    tv.setBackgroundDrawable(DashIcons.pressable(bg, pressedBg, stroke, stroke, stroke != 0 ? 1 : 0, dp(12)));
    tv.setPadding(padH, padV, padH, padV);
    tv.setGravity(Gravity.CENTER);
    tv.setClickable(true);
    tv.setFocusable(true);
    return tv;
  }

  private TextView makeStatusPill(String s, int bg, int stroke, int fg, int dotColor) {
    TextView tv = makeText(s, 11, fg, true);
    tv.setPadding(dp(9), dp(4), dp(9), dp(4));
    tv.setGravity(Gravity.CENTER);
    styleStatusPill(tv, s, bg, stroke, fg, dotColor);
    return tv;
  }

  private void styleStatusPill(TextView tv, String s, int bg, int stroke, int fg, int dotColor) {
    tv.setText(s);
    tv.setTextColor(fg);
    tv.setBackgroundDrawable(DashIcons.roundRect(bg, stroke, 1, dp(999)));
    Drawable d = DashIcons.dot(dotColor, dp(6));
    d.setBounds(0, 0, dp(6), dp(6));
    tv.setCompoundDrawables(d, null, null, null);
    tv.setCompoundDrawablePadding(dp(5));
  }

  private TextView makeCompactBadge(String s, int bg, int stroke, int fg) {
    TextView tv = makeText(s, 9, fg, true);
    tv.setPadding(dp(6), dp(2), dp(6), dp(2));
    tv.setBackgroundDrawable(DashIcons.roundRect(bg, stroke, 1, dp(7)));
    return tv;
  }

  private void setLeadingIcon(TextView tv, int kind, int color, int sizeDp, int padDp) {
    Drawable d = DashIcons.icon(this, kind, color, sizeDp);
    int px = dp(sizeDp);
    d.setBounds(0, 0, px, px);
    tv.setCompoundDrawables(d, null, null, null);
    tv.setCompoundDrawablePadding(padDp);
  }

  private int dp(int v) {
    return Math.round(v * getResources().getDisplayMetrics().density);
  }

  private LinearLayout.LayoutParams spaced(int w, int h, int l, int t, int r, int b) {
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
    lp.setMargins(l, t, r, b);
    return lp;
  }

  private void start(final boolean toPhone) {
    if (busy.get()) return;
    setSourceButtonsEnabled(false);
    final StatusSink sink = new StatusSink() {
      @Override public void onStatus(final String s) {
        ui.post(new Runnable() {
          @Override public void run() { status.setText(s); }
        });
      }
    };
    new Thread(new Runnable() {
      @Override public void run() {
        try {
          runSwitch(SwitchActivity.this, toPhone, sink);
        } finally {
          ui.post(new Runnable() {
            @Override public void run() {
              boolean off = new File(KILL_FILE).exists();
              setSourceButtonsEnabled(!off);
            }
          });
        }
      }
    }, "waa-switch").start();
  }

  private static SwitchResult toPhone(String phone, StatusSink sink) throws Exception {
    String hu = BluetoothAdapter.getDefaultAdapter() != null
        ? BluetoothAdapter.getDefaultAdapter().getAddress() : null;
    if (hu == null) {
      String msg = "Phone: this unit's Bluetooth address is unavailable.";
      emit(sink, msg);
      return new SwitchResult(500, msg);
    }
    String ip = WaaService.commaIpOnAp();
    if (ip == null) {
      emit(sink, "Phone: comma not found on the hotspot; skipping its disconnect.");
    } else {
      emit(sink, "Phone: asking the comma to let go of Bluetooth...");
      String cookie = session(ip);
      if (cookie == null) {
        String msg = "Phone: comma session failed.";
        emit(sink, msg);
        return new SwitchResult(502, msg);
      }
      String[] r = post(ip, "/api/bluetooth/action", cookie,
          "{\"operation\":\"disconnect\",\"address\":\"" + hu.toUpperCase(java.util.Locale.US) + "\"}");
      if (!"200".equals(r[0])) {
        String msg = "Phone: comma refused (" + r[0] + "): " + r[1];
        emit(sink, msg);
        return new SwitchResult(502, msg);
      }
      emit(sink, "Phone: comma disconnected. Waiting 3 s...");
      Thread.sleep(3000);
    }
    emit(sink, "Phone: connecting your phone...");
    String res = switchCmd("CONNECT " + phone);
    String msg = "Phone: " + res;
    emit(sink, msg);
    return new SwitchResult(res.startsWith("ok") ? 200 : 502, msg);
  }

  private static SwitchResult toStarPort(String phone, StatusSink sink) throws Exception {
    if (phone == null) {
      emit(sink, "StarPort: no phone remembered, skipping the phone drop.");
    } else {
      emit(sink, "StarPort: dropping the phone's Bluetooth...");
      emit(sink, "StarPort: " + switchCmd("DROP " + phone));
      Thread.sleep(2000);
    }
    String ip = WaaService.commaIpOnAp();
    if (ip == null) {
      String msg = "StarPort: comma not found on the hotspot.";
      emit(sink, msg);
      return new SwitchResult(502, msg);
    }
    String cookie = session(ip);
    if (cookie == null) {
      String msg = "StarPort: comma session failed.";
      emit(sink, msg);
      return new SwitchResult(502, msg);
    }
    String[] r = post(ip, "/api/starport/control", cookie, "{\"action\":\"start\"}");
    if ("200".equals(r[0])) {
      String msg = "StarPort: started.";
      emit(sink, msg);
      return new SwitchResult(200, msg);
    }
    String msg = "StarPort: comma refused (" + r[0] + "): " + r[1];
    emit(sink, msg);
    return new SwitchResult(502, msg);
  }

  private static String switchCmd(String cmd) {
    LocalSocket s = new LocalSocket();
    try {
      s.connect(new LocalSocketAddress(SOCKET, LocalSocketAddress.Namespace.ABSTRACT));
      s.setSoTimeout(30000);
      OutputStream o = s.getOutputStream();
      o.write((cmd + "\n").getBytes("UTF-8"));
      o.flush();
      String line = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8")).readLine();
      return line == null ? "no answer from the AA app" : line;
    } catch (Throwable t) {
      return "AA app not reachable (" + t + ")";
    } finally {
      try { s.close(); } catch (Throwable ignored) { }
    }
  }

  private static String session(String ip) {
    HttpURLConnection c = null;
    try {
      c = open(ip, "/api/auth/session");
      c.setRequestMethod("GET");
      if (c.getResponseCode() != 200) return null;
      for (int i = 0; ; i++) {
        String k = c.getHeaderFieldKey(i);
        String v = c.getHeaderField(i);
        if (k == null && v == null) return null;
        if (k != null && k.equalsIgnoreCase("Set-Cookie") && v.startsWith("galaxy_session=")) {
          int e = v.indexOf(';');
          return e < 0 ? v : v.substring(0, e);
        }
      }
    } catch (Throwable t) {
      return null;
    } finally {
      if (c != null) c.disconnect();
    }
  }

  private static String[] post(String ip, String path, String cookie, String json) {
    HttpURLConnection c = null;
    try {
      c = open(ip, path);
      c.setRequestMethod("POST");
      c.setRequestProperty("Cookie", cookie);
      c.setRequestProperty("Content-Type", "application/json");
      c.setDoOutput(true);
      byte[] body = json.getBytes("UTF-8");
      c.setFixedLengthStreamingMode(body.length);
      OutputStream o = c.getOutputStream();
      o.write(body);
      o.close();
      int code = c.getResponseCode();
      InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
      return new String[] {String.valueOf(code), readAll(in)};
    } catch (Throwable t) {
      return new String[] {"error", String.valueOf(t)};
    } finally {
      if (c != null) c.disconnect();
    }
  }

  private static HttpURLConnection open(String ip, String path) throws Exception {
    HttpURLConnection c = (HttpURLConnection) new URL("http://" + ip + ":" + GALAXY_PORT + path).openConnection();
    c.setConnectTimeout(4000);
    c.setReadTimeout(15000);
    return c;
  }

  private static String readAll(InputStream in) throws Exception {
    if (in == null) return "";
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    byte[] b = new byte[1024];
    int n;
    while ((n = in.read(b)) > 0 && o.size() < 2000) o.write(b, 0, n);
    in.close();
    return o.toString("UTF-8").trim();
  }
}
