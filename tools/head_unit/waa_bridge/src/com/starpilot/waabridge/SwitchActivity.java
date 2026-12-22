package com.starpilot.waabridge;

import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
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

// "AA Source": two buttons that hand the head unit's Bluetooth audio/phone link between the driver's phone
// (wireless Android Auto) and the comma (StarPort). The Bluetooth calls run inside the AA app (aaroad's
// Switch.java, abstract socket "waa_switch"); the comma side is its Galaxy HTTP API on port 8082.
public class SwitchActivity extends Activity {
  private static final String PREFS = "waa_switch";
  private static final String PREF_PHONE = "phone_addr";
  static final String KILL_FILE = "/data/local/tmp/waa_no_switch";
  private static final String SOCKET = "waa_switch";
  private static final int GALAXY_PORT = 8082;

  // Cielo Material 3 Expressive Dark Palette (800x480 Civic HU)
  private static final int COL_BG = 0xFF0D1016;
  private static final int COL_CARD = 0xFF181C24;
  private static final int COL_EDGE = 0x1AFFFFFF;
  private static final int COL_TONAL = 0xFF252A34;
  private static final int COL_TEXT = 0xFFF6F8FB;
  private static final int COL_MUTED = 0xFF9AA3B2;
  private static final int COL_ACCENT = 0xFF9CE4F5;
  private static final int COL_ACCENT_INK = 0xFF091E26;
  private static final int COL_PEACH = 0xFFFFD8B5;
  private static final int COL_PEACH_INK = 0xFF2B180A;
  private static final int COL_PASS_BG = 0xFF143022;
  private static final int COL_PASS_FG = 0xFF8CE0B0;
  private static final int COL_WARN_BG = 0xFF332612;
  private static final int COL_WARN_FG = 0xFFFFD599;

  private static final String[] MODE_KEYS = {"cielo", "map", "cast", "stock"};
  private static final String[] MODE_TITLES = {"Cielo HUD", "3D Map", "Phone Cast", "Stock"};
  private static final String[] MODE_SUBS = {
      "Turn-by-turn, album art & climate",
      "Live openpilot / StarPilot map",
      "576×192 H.264 stream from phone",
      "Factory Honda cluster view"
  };
  private static final String[] BAR_KEYS = {"bubbles", "bar", "off"};
  private static final String[] BAR_LABELS = {"Bubbles", "Bar", "Off"};

  private TextView status;
  private TextView clusterBadge;
  private TextView clusterHint;
  private TextView headerBridgePill;
  private TextView climateToggleBtn;
  private TextView phoneBtn;
  private TextView starBtn;
  private final LinearLayout[] modeBtns = new LinearLayout[4];
  private final TextView[] modeTitleViews = new TextView[4];
  private final TextView[] modeSubViews = new TextView[4];
  private final TextView[] barBtns = new TextView[3];
  private TextView themeDarkBtn;
  private TextView themeLightBtn;
  private TextView wifiDrivingBtn;
  private TextView wifiDebugBtn;
  private TextView wifiHint;
  private TextView[] healthBadges = new TextView[4];
  private TextView[] healthSubViews = new TextView[4];

  private String curMode = "cielo";
  private String curBar = "bubbles";
  private String curTheme = "dark";
  private boolean curDualZone = false;
  private boolean curDebugWifi = false;
  private boolean healthLoopRunning = false;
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

  // Called when an AA TCP session is accepted. pending = RFCOMM peer address seen just before it.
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

    LinearLayout page = new LinearLayout(this);
    page.setOrientation(LinearLayout.VERTICAL);
    page.setBackgroundColor(COL_BG);
    page.setPadding(dp(18), dp(14), dp(18), dp(16));
    scroll.addView(page, new ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

    page.addView(buildHeader(), spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(12)));

    LinearLayout leftCol = new LinearLayout(this);
    leftCol.setOrientation(LinearLayout.VERTICAL);
    leftCol.addView(buildClusterCard(), spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(12)));
    leftCol.addView(buildDisplayCard(), spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, wide ? 0 : dp(12)));

    LinearLayout rightCol = new LinearLayout(this);
    rightCol.setOrientation(LinearLayout.VERTICAL);
    rightCol.addView(buildSourceCard(), spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(12)));
    rightCol.addView(buildHealthCard(), new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

    if (wide) {
      LinearLayout cols = new LinearLayout(this);
      cols.setOrientation(LinearLayout.HORIZONTAL);
      LinearLayout.LayoutParams lpL = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.18f);
      lpL.rightMargin = dp(12);
      LinearLayout.LayoutParams lpR = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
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

    LinearLayout titles = new LinearLayout(this);
    titles.setOrientation(LinearLayout.VERTICAL);
    TextView t = makeText("Civic Dash", 22, COL_TEXT, true);
    TextView sub = makeText("2019 Civic · Cluster & Display Control", 12, COL_MUTED, false);
    titles.addView(t);
    titles.addView(sub);
    row.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    TextView climBtn = makePillButton("Climate", COL_TONAL, COL_TEXT, 13, dp(14), dp(8));
    climBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { openClimateApp(); }
    });
    LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    cbLp.rightMargin = dp(8);
    row.addView(climBtn, cbLp);

    headerBridgePill = makePillButton("LOCAL", COL_WARN_BG, COL_WARN_FG, 11, dp(12), dp(8));
    row.addView(headerBridgePill, new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    return row;
  }

  private View buildClusterCard() {
    LinearLayout card = makeCard();

    LinearLayout top = new LinearLayout(this);
    top.setOrientation(LinearLayout.HORIZONTAL);
    top.setGravity(Gravity.CENTER_VERTICAL);
    top.addView(makeText("INSTRUMENT CLUSTER", 11, COL_MUTED, true),
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    clusterBadge = makePillButton("Cielo HUD", COL_ACCENT, COL_ACCENT_INK, 11, dp(10), dp(4));
    top.addView(clusterBadge);
    card.addView(top, spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(10)));

    for (int r = 0; r < 2; r++) {
      LinearLayout gridRow = new LinearLayout(this);
      gridRow.setOrientation(LinearLayout.HORIZONTAL);
      for (int c = 0; c < 2; c++) {
        final int idx = r * 2 + c;
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER_VERTICAL);
        tile.setPadding(dp(12), dp(12), dp(12), dp(12));
        tile.setClickable(true);
        tile.setFocusable(true);
        TextView tvTitle = makeText(MODE_TITLES[idx], 15, COL_TEXT, true);
        tvTitle.setSingleLine(true);
        TextView tvSub = makeText(MODE_SUBS[idx], 11, COL_MUTED, false);
        tvSub.setMaxLines(2);
        tile.addView(tvTitle);
        tile.addView(tvSub, spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, dp(2), 0, 0));
        tile.setOnClickListener(new View.OnClickListener() {
          @Override public void onClick(View v) { selectClusterMode(MODE_KEYS[idx]); }
        });
        modeBtns[idx] = tile;
        modeTitleViews[idx] = tvTitle;
        modeSubViews[idx] = tvSub;
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(0, dp(72), 1f);
        if (c == 0) tLp.rightMargin = dp(8);
        gridRow.addView(tile, tLp);
      }
      card.addView(gridRow, spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, r == 0 ? dp(8) : dp(8)));
    }

    clusterHint = makeText("Synced to cluster · applies within 1 s", 11, COL_MUTED, false);
    card.addView(clusterHint);
    return card;
  }

  private View buildDisplayCard() {
    LinearLayout card = makeCard();
    card.addView(makeText("MAIN SCREEN & CLIMATE", 11, COL_MUTED, true),
        spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(10)));

    // Row 1: AA Climate Overlay (Bubbles | Bar | Off)
    LinearLayout barRow = new LinearLayout(this);
    barRow.setOrientation(LinearLayout.HORIZONTAL);
    barRow.setGravity(Gravity.CENTER_VERTICAL);
    barRow.addView(makeText("AA Overlay", 13, COL_TEXT, true),
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
    LinearLayout barSeg = new LinearLayout(this);
    barSeg.setOrientation(LinearLayout.HORIZONTAL);
    barSeg.setBackgroundDrawable(roundRect(COL_TONAL, 0, dp(18)));
    barSeg.setPadding(dp(3), dp(3), dp(3), dp(3));
    for (int i = 0; i < BAR_KEYS.length; i++) {
      final int idx = i;
      TextView b = makePillButton(BAR_LABELS[i], Color.TRANSPARENT, COL_MUTED, 12, dp(10), dp(7));
      b.setGravity(Gravity.CENTER);
      b.setOnClickListener(new View.OnClickListener() {
        @Override public void onClick(View v) { selectBarMode(BAR_KEYS[idx]); }
      });
      barBtns[i] = b;
      barSeg.addView(b, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    }
    barRow.addView(barSeg, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.5f));
    card.addView(barRow, spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(10)));

    // Row 2: Climate Theme (Dark | Light)
    LinearLayout themeRow = new LinearLayout(this);
    themeRow.setOrientation(LinearLayout.HORIZONTAL);
    themeRow.setGravity(Gravity.CENTER_VERTICAL);
    themeRow.addView(makeText("Climate Theme", 13, COL_TEXT, true),
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
    LinearLayout themeSeg = new LinearLayout(this);
    themeSeg.setOrientation(LinearLayout.HORIZONTAL);
    themeSeg.setBackgroundDrawable(roundRect(COL_TONAL, 0, dp(18)));
    themeSeg.setPadding(dp(3), dp(3), dp(3), dp(3));
    themeDarkBtn = makePillButton("Dark", Color.TRANSPARENT, COL_MUTED, 12, dp(12), dp(7));
    themeDarkBtn.setGravity(Gravity.CENTER);
    themeDarkBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { selectClimateTheme("dark"); }
    });
    themeLightBtn = makePillButton("Light", Color.TRANSPARENT, COL_MUTED, 12, dp(12), dp(7));
    themeLightBtn.setGravity(Gravity.CENTER);
    themeLightBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { selectClimateTheme("light"); }
    });
    themeSeg.addView(themeDarkBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    themeSeg.addView(themeLightBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    themeRow.addView(themeSeg, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.5f));
    card.addView(themeRow, spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(10)));

    // Row 3: Full-Screen Cielo Climate toggle
    LinearLayout climRow = new LinearLayout(this);
    climRow.setOrientation(LinearLayout.HORIZONTAL);
    climRow.setGravity(Gravity.CENTER_VERTICAL);
    climRow.addView(makeText("Cielo Climate Screen", 13, COL_TEXT, true),
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    climateToggleBtn = makePillButton("Active", COL_PASS_BG, COL_PASS_FG, 12, dp(14), dp(7));
    climateToggleBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { toggleCieloClimate(); }
    });
    climRow.addView(climateToggleBtn);
    card.addView(climRow);
    return card;
  }

  private View buildSourceCard() {
    LinearLayout card = makeCard();
    card.addView(makeText("PROJECTION SOURCE", 11, COL_MUTED, true),
        spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(10)));

    LinearLayout btnRow = new LinearLayout(this);
    btnRow.setOrientation(LinearLayout.HORIZONTAL);
    phoneBtn = makePillButton("Phone (AA)", COL_ACCENT, COL_ACCENT_INK, 15, dp(12), dp(14));
    phoneBtn.setGravity(Gravity.CENTER);
    phoneBtn.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
    phoneBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { start(true); }
    });
    starBtn = makePillButton("StarPort", COL_TONAL, COL_TEXT, 15, dp(12), dp(14));
    starBtn.setGravity(Gravity.CENTER);
    starBtn.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
    starBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { start(false); }
    });
    LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    pLp.rightMargin = dp(8);
    btnRow.addView(phoneBtn, pLp);
    btnRow.addView(starBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    card.addView(btnRow, spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(8)));

    status = makeText("Pick a source.", 12, COL_MUTED, false);
    status.setMaxLines(2);
    card.addView(status);

    View div = new View(this);
    div.setBackgroundColor(0x14FFFFFF);
    card.addView(div, spaced(ViewGroup.LayoutParams.MATCH_PARENT, 1, 0, dp(8), 0, dp(8)));

    LinearLayout wifiRow = new LinearLayout(this);
    wifiRow.setOrientation(LinearLayout.HORIZONTAL);
    wifiRow.setGravity(Gravity.CENTER_VERTICAL);
    wifiRow.addView(makeText("Wi-Fi Mode", 13, COL_TEXT, true),
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
    LinearLayout wifiSeg = new LinearLayout(this);
    wifiSeg.setOrientation(LinearLayout.HORIZONTAL);
    wifiSeg.setBackgroundDrawable(roundRect(COL_TONAL, 0, dp(18)));
    wifiSeg.setPadding(dp(3), dp(3), dp(3), dp(3));
    wifiDrivingBtn = makePillButton("Driving", Color.TRANSPARENT, COL_MUTED, 12, dp(10), dp(6));
    wifiDrivingBtn.setGravity(Gravity.CENTER);
    wifiDrivingBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { selectWifiMode(false); }
    });
    wifiDebugBtn = makePillButton("Debug", Color.TRANSPARENT, COL_MUTED, 12, dp(10), dp(6));
    wifiDebugBtn.setGravity(Gravity.CENTER);
    wifiDebugBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { selectWifiMode(true); }
    });
    wifiSeg.addView(wifiDrivingBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    wifiSeg.addView(wifiDebugBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    wifiRow.addView(wifiSeg, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.5f));
    card.addView(wifiRow, spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(4)));

    wifiHint = makeText("Driving · Wi-Fi client off (AP dedicated to Wireless AA)", 11, COL_MUTED, false);
    wifiHint.setMaxLines(2);
    card.addView(wifiHint);
    return card;
  }

  private View buildHealthCard() {
    LinearLayout card = makeCard();
    card.addView(makeText("HEAD UNIT STATUS", 11, COL_MUTED, true),
        spaced(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(8)));

    String[] names = {"Hotspot & WAA", "Bluetooth", "Climate ECU", "Cluster Stream"};
    String[] initSubs = {"Checking AP & @waa_gal…", "Checking adapter…", "Checking @aaroad.climate…", "Checking @aaroad.cstream…"};
    for (int i = 0; i < 4; i++) {
      LinearLayout row = new LinearLayout(this);
      row.setOrientation(LinearLayout.HORIZONTAL);
      row.setGravity(Gravity.CENTER_VERTICAL);
      row.setPadding(0, dp(6), 0, dp(6));

      LinearLayout left = new LinearLayout(this);
      left.setOrientation(LinearLayout.VERTICAL);
      left.addView(makeText(names[i], 13, COL_TEXT, true));
      TextView sub = makeText(initSubs[i], 11, COL_MUTED, false);
      sub.setSingleLine(true);
      left.addView(sub);
      row.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

      TextView badge = makePillButton("WAIT", COL_TONAL, COL_MUTED, 11, dp(10), dp(4));
      row.addView(badge);
      healthSubViews[i] = sub;
      healthBadges[i] = badge;
      card.addView(row);
      if (i < 3) {
        View div = new View(this);
        div.setBackgroundColor(0x14FFFFFF);
        card.addView(div, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
      }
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
    phoneBtn.setEnabled(!off);
    starBtn.setEnabled(!off);
    phoneBtn.setAlpha(off ? 0.45f : 1f);
    starBtn.setAlpha(off ? 0.45f : 1f);
    if (off) status.setText("Switching is switched off (waa_no_switch file present).");
    else if (phoneAddr(this) == null) status.setText("Connect your phone once from the HU menu first.");
    else status.setText("Pick a source.");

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
        if (kf.exists()) {
          clusterHint.setText("Cannot remove kill switch (needs HU shell).");
        } else {
          clusterHint.setText("Cielo Climate Screen enabled.");
        }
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
        if (!kf.exists()) {
          clusterHint.setText("Cannot write kill switch (needs HU shell).");
        } else {
          clusterHint.setText("Stock Honda Climate restored.");
        }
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
      modeBtns[i].setBackgroundDrawable(roundRect(sel ? COL_ACCENT : COL_TONAL, sel ? 0 : 0x10FFFFFF, dp(16)));
      modeTitleViews[i].setTextColor(sel ? COL_ACCENT_INK : COL_TEXT);
      modeSubViews[i].setTextColor(sel ? 0xCC091E26 : COL_MUTED);
    }
    clusterBadge.setText(activeLabel);

    for (int i = 0; i < BAR_KEYS.length; i++) {
      boolean sel = BAR_KEYS[i].equals(curBar);
      barBtns[i].setBackgroundDrawable(roundRect(sel ? COL_PEACH : Color.TRANSPARENT, 0, dp(14)));
      barBtns[i].setTextColor(sel ? COL_PEACH_INK : COL_MUTED);
      barBtns[i].setTypeface(Typeface.create("sans-serif", sel ? Typeface.BOLD : Typeface.NORMAL));
    }

    boolean isLight = "light".equals(curTheme);
    themeDarkBtn.setBackgroundDrawable(roundRect(!isLight ? COL_ACCENT : Color.TRANSPARENT, 0, dp(14)));
    themeDarkBtn.setTextColor(!isLight ? COL_ACCENT_INK : COL_MUTED);
    themeDarkBtn.setTypeface(Typeface.create("sans-serif", !isLight ? Typeface.BOLD : Typeface.NORMAL));
    themeLightBtn.setBackgroundDrawable(roundRect(isLight ? COL_ACCENT : Color.TRANSPARENT, 0, dp(14)));
    themeLightBtn.setTextColor(isLight ? COL_ACCENT_INK : COL_MUTED);
    themeLightBtn.setTypeface(Typeface.create("sans-serif", isLight ? Typeface.BOLD : Typeface.NORMAL));

    boolean climDisabled = new File(WaaService.CIELO_CLIMATE_KILL).exists();
    climateToggleBtn.setText(climDisabled ? "Stock" : "Active");
    climateToggleBtn.setBackgroundDrawable(roundRect(climDisabled ? COL_WARN_BG : COL_PASS_BG, 0, dp(14)));
    climateToggleBtn.setTextColor(climDisabled ? COL_WARN_FG : COL_PASS_FG);

    if (wifiDrivingBtn != null && wifiDebugBtn != null) {
      wifiDrivingBtn.setBackgroundDrawable(roundRect(!curDebugWifi ? COL_PASS_BG : Color.TRANSPARENT, 0, dp(14)));
      wifiDrivingBtn.setTextColor(!curDebugWifi ? COL_PASS_FG : COL_MUTED);
      wifiDrivingBtn.setTypeface(Typeface.create("sans-serif", !curDebugWifi ? Typeface.BOLD : Typeface.NORMAL));
      wifiDebugBtn.setBackgroundDrawable(roundRect(curDebugWifi ? COL_WARN_BG : Color.TRANSPARENT, 0, dp(14)));
      wifiDebugBtn.setTextColor(curDebugWifi ? COL_WARN_FG : COL_MUTED);
      wifiDebugBtn.setTypeface(Typeface.create("sans-serif", curDebugWifi ? Typeface.BOLD : Typeface.NORMAL));
      if (wifiHint != null) {
        wifiHint.setText(curDebugWifi
            ? "Debug · Wi-Fi client + SSH/Tailscale on"
            : "Driving · Wi-Fi client off (AP dedicated to Wireless AA)");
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

  private void applyHealthSummary(String sum) {
    boolean apUp = sum.contains("ap_up=1");
    boolean waaGal = sum.contains("waa_gal=1");
    boolean btOn = sum.contains("bt=ON");
    boolean climSock = sum.contains("climate_sock=1");
    boolean climConn = sum.contains("climate_conn=1");
    boolean cstream = sum.contains("cstream_sock=1");
    boolean bridge = sum.contains("bridge=1");

    headerBridgePill.setText(bridge ? "HU LIVE" : "LOCAL");
    headerBridgePill.setBackgroundDrawable(roundRect(bridge ? COL_PASS_BG : COL_TONAL, 0, dp(14)));
    headerBridgePill.setTextColor(bridge ? COL_PASS_FG : COL_MUTED);

    setHealthRow(0, (apUp && waaGal) ? "OK" : (apUp || waaGal ? "WAIT" : "OFF"),
        (apUp && waaGal), (apUp || waaGal),
        "AP " + (apUp ? "up" : "down") + " · @waa_gal " + (waaGal ? "ready" : "waiting"));
    setHealthRow(1, btOn ? "OK" : "OFF", btOn, false,
        btOn ? "Adapter ON" : "Adapter unavailable");
    setHealthRow(2, (climSock && climConn) ? "OK" : (climSock ? "WAIT" : "OFF"),
        (climSock && climConn), climSock,
        climConn ? "HVAC ECU connected" : (climSock ? "Socket up · ECU idle" : "Not hooked yet"));
    setHealthRow(3, cstream ? "OK" : "OFF", cstream, false,
        cstream ? "@aaroad.cstream listening" : "Idle (checked safely)");
  }

  private void setHealthRow(int idx, String pill, boolean ok, boolean warn, String sub) {
    healthSubViews[idx].setText(sub);
    healthBadges[idx].setText(pill);
    int bg = ok ? COL_PASS_BG : (warn ? COL_WARN_BG : COL_TONAL);
    int fg = ok ? COL_PASS_FG : (warn ? COL_WARN_FG : COL_MUTED);
    healthBadges[idx].setBackgroundDrawable(roundRect(bg, 0, dp(12)));
    healthBadges[idx].setTextColor(fg);
  }

  private LinearLayout makeCard() {
    LinearLayout card = new LinearLayout(this);
    card.setOrientation(LinearLayout.VERTICAL);
    card.setPadding(dp(14), dp(14), dp(14), dp(14));
    card.setBackgroundDrawable(roundRect(COL_CARD, COL_EDGE, dp(20)));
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

  private TextView makePillButton(String s, int bg, int fg, int sp, int padH, int padV) {
    TextView tv = makeText(s, sp, fg, true);
    tv.setBackgroundDrawable(roundRect(bg, 0, dp(16)));
    tv.setPadding(padH, padV, padH, padV);
    tv.setClickable(true);
    tv.setFocusable(true);
    return tv;
  }

  private GradientDrawable roundRect(int fill, int stroke, float rad) {
    GradientDrawable d = new GradientDrawable();
    d.setShape(GradientDrawable.RECTANGLE);
    d.setColor(fill);
    d.setCornerRadius(rad);
    if (stroke != 0) d.setStroke(1, stroke);
    return d;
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
    phoneBtn.setEnabled(false);
    starBtn.setEnabled(false);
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
              phoneBtn.setEnabled(!off);
              starBtn.setEnabled(!off);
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

  // One command to aaroad inside the AA app; the reply is a single line.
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

  // GET /api/auth/session -> galaxy_session cookie value, or null.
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
