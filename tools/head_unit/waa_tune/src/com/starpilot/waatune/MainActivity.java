package com.starpilot.waatune;

import android.app.Activity;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Civic HU (API 17, 800x480) DPI & video tuning UI redesigned with
 * Android Auto Cielo (18.3) Material 3 Expressive tonal styling.
 */
public class MainActivity extends Activity implements TuneServer.Listener {
  private static final int BG_CANVAS = 0xFF161719;
  private static final int CARD_BG = 0xFF1F2124;
  private static final int PILL_BG = 0xFF2A2D31;
  private static final int TEAL_FILL = 0xFF8CE0D0;
  private static final int TEAL_ON_FILL = 0xFF0D2421;
  private static final int TEAL_TONAL = 0xFF1E3A37;
  private static final int STONE_TONAL = 0xFF3E3B34;
  private static final int STONE_INK = 0xFFF5EFE6;
  private static final int TEXT_MAIN = 0xFFF5F3EF;
  private static final int TEXT_MUTED = 0xFFA8A59E;

  private static final int MIN_DPI = 80;
  private static final int MAX_DPI = 240;
  private static final int[] PRESET_DPIS = {110, 128, 140, 0, 180, 200};
  private static final String[] PRESET_LABELS = {"110", "128", "140", "Stock", "180", "200"};

  private TuneStore.Config cfg;
  private TuneServer server;

  private TextView dpiValueView;
  private TextView layoutBadge;
  private SeekBar dpiSeek;
  private TextView fps60Btn;
  private TextView fps30Btn;
  private TextView vtimeBtn;
  private TextView serverBtn;
  private TextView previewView;
  private TextView statusView;
  private TextView[] presetBtns;

  @Override
  protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    cfg = TuneStore.load(this);
    server = new TuneServer(this, this);
    setContentView(buildUi());
    refreshUi();
  }

  @Override
  protected void onResume() {
    super.onResume();
    server.start();
    refreshUi();
  }

  @Override
  protected void onPause() {
    super.onPause();
    server.stop();
  }

  private View buildUi() {
    ScrollView scroll = new ScrollView(this);
    scroll.setBackgroundColor(BG_CANVAS);

    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setPadding(dp(20), dp(14), dp(20), dp(14));
    scroll.addView(root);

    // Header
    LinearLayout header = new LinearLayout(this);
    header.setOrientation(LinearLayout.HORIZONTAL);
    header.setGravity(Gravity.CENTER_VERTICAL);

    LinearLayout titleCol = new LinearLayout(this);
    titleCol.setOrientation(LinearLayout.VERTICAL);
    titleCol.addView(makeText("WAA Tune", 20, TEXT_MAIN, true));
    statusView = makeText("", 11, TEXT_MUTED, false);
    titleCol.addView(statusView);
    header.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    serverBtn = makePill("Phone Sync :" + TuneServer.PORT);
    serverBtn.setOnClickListener(new View.OnClickListener() {
      @Override
      public void onClick(View v) {
        if (server.isRunning()) server.stop();
        else server.start();
        refreshUi();
      }
    });
    header.addView(serverBtn);
    root.addView(header);

    View spacer = new View(this);
    root.addView(spacer, new LinearLayout.LayoutParams(1, dp(10)));

    // DPI Hero Card
    LinearLayout dpiCard = makeCard();
    LinearLayout dpiTop = new LinearLayout(this);
    dpiTop.setOrientation(LinearLayout.HORIZONTAL);
    dpiTop.setGravity(Gravity.CENTER_VERTICAL);
    dpiTop.addView(makeText("Android Auto DPI", 14, TEXT_MAIN, true),
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    layoutBadge = makeText("Bottom Dock", 11, STONE_INK, true);
    layoutBadge.setPadding(dp(10), dp(4), dp(10), dp(4));
    layoutBadge.setBackground(roundRect(STONE_TONAL, dp(14)));
    dpiTop.addView(layoutBadge);

    dpiValueView = makeText("Stock (160)", 16, TEAL_FILL, true);
    dpiValueView.setPadding(dp(10), 0, 0, 0);
    dpiTop.addView(dpiValueView);
    dpiCard.addView(dpiTop);

    dpiSeek = new SeekBar(this);
    dpiSeek.setMax(MAX_DPI - MIN_DPI);
    dpiSeek.setPadding(dp(4), dp(10), dp(4), dp(10));
    try {
      if (dpiSeek.getProgressDrawable() != null) {
        dpiSeek.getProgressDrawable().setColorFilter(TEAL_FILL, PorterDuff.Mode.SRC_IN);
      }
      if (dpiSeek.getThumb() != null) {
        dpiSeek.getThumb().setColorFilter(TEAL_FILL, PorterDuff.Mode.SRC_IN);
      }
    } catch (Throwable ignored) {}
    dpiSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      @Override
      public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
        if (!fromUser) return;
        int snapped = ((MIN_DPI + progress) / 5) * 5;
        cfg.dpi = snapped == 160 ? 0 : snapped;
        refreshUi();
      }
      @Override public void onStartTrackingTouch(SeekBar seekBar) {}
      @Override public void onStopTrackingTouch(SeekBar seekBar) {}
    });
    dpiCard.addView(dpiSeek);

    LinearLayout presetsRow = new LinearLayout(this);
    presetsRow.setOrientation(LinearLayout.HORIZONTAL);
    presetBtns = new TextView[PRESET_DPIS.length];
    for (int i = 0; i < PRESET_DPIS.length; i++) {
      final int val = PRESET_DPIS[i];
      TextView pill = makePill(PRESET_LABELS[i]);
      pill.setSingleLine(true);
      pill.setPadding(dp(6), dp(8), dp(6), dp(8));
      pill.setGravity(Gravity.CENTER);
      LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(36), 1f);
      lp.setMargins(i == 0 ? 0 : dp(6), 0, 0, 0);
      pill.setOnClickListener(new View.OnClickListener() {
        @Override
        public void onClick(View v) {
          cfg.dpi = val;
          refreshUi();
        }
      });
      presetBtns[i] = pill;
      presetsRow.addView(pill, lp);
    }
    dpiCard.addView(presetsRow);
    root.addView(dpiCard);

    // Video Options Row
    LinearLayout optsCard = makeCard();
    LinearLayout optsRow = new LinearLayout(this);
    optsRow.setOrientation(LinearLayout.HORIZONTAL);
    optsRow.setGravity(Gravity.CENTER_VERTICAL);

    optsRow.addView(makeText("Video & Logging", 13, TEXT_MAIN, true),
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    fps60Btn = makePill("60 fps");
    fps60Btn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { cfg.fps = 60; refreshUi(); }
    });
    optsRow.addView(fps60Btn, lpMarginLeft(dp(8)));

    fps30Btn = makePill("30 fps");
    fps30Btn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { cfg.fps = 30; refreshUi(); }
    });
    optsRow.addView(fps30Btn, lpMarginLeft(dp(8)));

    vtimeBtn = makePill("vtime: ON");
    vtimeBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { cfg.vtime = cfg.vtime == 1 ? 0 : 1; refreshUi(); }
    });
    optsRow.addView(vtimeBtn, lpMarginLeft(dp(10)));
    optsCard.addView(optsRow);
    root.addView(optsCard);

    // Preview + Action Buttons
    LinearLayout bottomRow = new LinearLayout(this);
    bottomRow.setOrientation(LinearLayout.HORIZONTAL);
    bottomRow.setGravity(Gravity.CENTER_VERTICAL);

    previewView = makeText("", 11, TEXT_MUTED, false);
    previewView.setTypeface(Typeface.MONOSPACE);
    bottomRow.addView(previewView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    Button resetBtn = makeButton("Reset Stock", false);
    resetBtn.setOnClickListener(new View.OnClickListener() {
      @Override
      public void onClick(View v) {
        cfg.dpi = TuneStore.DEFAULT_DPI;
        cfg.fps = TuneStore.DEFAULT_FPS;
        cfg.vtime = TuneStore.DEFAULT_VTIME;
        saveNow();
      }
    });
    bottomRow.addView(resetBtn, lpMarginLeft(dp(8)));

    Button saveBtn = makeButton("Save for Next AA", true);
    saveBtn.setOnClickListener(new View.OnClickListener() {
      @Override
      public void onClick(View v) {
        saveNow();
      }
    });
    bottomRow.addView(saveBtn, lpMarginLeft(dp(8)));
    root.addView(bottomRow);

    return scroll;
  }

  private void saveNow() {
    try {
      String path = TuneStore.save(this, cfg);
      Toast.makeText(this, "Saved to " + path + " (applies on next startGAL)", Toast.LENGTH_SHORT).show();
      refreshUi();
    } catch (Throwable t) {
      Toast.makeText(this, "Save failed: " + t.getMessage(), Toast.LENGTH_LONG).show();
    }
  }

  private void refreshUi() {
    int eff = cfg.dpi == 0 ? 160 : cfg.dpi;
    dpiValueView.setText(cfg.dpi == 0 ? "Stock (160)" : (cfg.dpi + " DPI"));
    layoutBadge.setText(eff <= 120 ? "Left Rail" : (eff <= 145 ? "Compact" : "Bottom Dock"));
    layoutBadge.setBackground(roundRect(eff <= 120 ? TEAL_TONAL : STONE_TONAL, dp(14)));
    layoutBadge.setTextColor(eff <= 120 ? TEAL_FILL : STONE_INK);

    int seekTarget = eff - MIN_DPI;
    if (seekTarget < 0) seekTarget = 0;
    if (seekTarget > MAX_DPI - MIN_DPI) seekTarget = MAX_DPI - MIN_DPI;
    dpiSeek.setProgress(seekTarget);

    for (int i = 0; i < PRESET_DPIS.length; i++) {
      stylePill(presetBtns[i], cfg.dpi == PRESET_DPIS[i], false);
    }
    stylePill(fps60Btn, cfg.fps == 60, true);
    stylePill(fps30Btn, cfg.fps == 30, true);
    vtimeBtn.setText("vtime: " + (cfg.vtime == 1 ? "ON" : "OFF"));
    stylePill(vtimeBtn, cfg.vtime == 1, true);

    boolean on = server.isRunning();
    serverBtn.setText(on ? "Phone Sync :" + TuneServer.PORT : "Phone Sync OFF");
    stylePill(serverBtn, on, true);

    String pathNote = cfg.usingFallback ? "fallback: " + cfg.activePath : cfg.activePath;
    statusView.setText("Target: " + pathNote + " · next AA startGAL");
    previewView.setText("fps=" + cfg.fps + "   dpi=" + cfg.dpi + "   vtime=" + cfg.vtime);
  }

  @Override
  public void onConfigUpdated(final TuneStore.Config updated) {
    runOnUiThread(new Runnable() {
      @Override
      public void run() {
        cfg = updated;
        refreshUi();
        Toast.makeText(MainActivity.this, "Updated from phone", Toast.LENGTH_SHORT).show();
      }
    });
  }

  @Override
  public void onServerError(final String message) {
    runOnUiThread(new Runnable() {
      @Override
      public void run() {
        refreshUi();
        statusView.setText("Phone Sync error: " + message);
      }
    });
  }

  private LinearLayout makeCard() {
    LinearLayout card = new LinearLayout(this);
    card.setOrientation(LinearLayout.VERTICAL);
    card.setPadding(dp(14), dp(12), dp(14), dp(12));
    card.setBackground(roundRect(CARD_BG, dp(22)));
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    lp.setMargins(0, 0, 0, dp(10));
    card.setLayoutParams(lp);
    return card;
  }

  private TextView makePill(String label) {
    TextView tv = makeText(label, 12, TEXT_MAIN, true);
    tv.setPadding(dp(12), dp(8), dp(12), dp(8));
    stylePill(tv, false, false);
    return tv;
  }

  private void stylePill(TextView tv, boolean active, boolean tonal) {
    int bg = active ? (tonal ? TEAL_TONAL : TEAL_FILL) : PILL_BG;
    int fg = active ? (tonal ? TEAL_FILL : TEAL_ON_FILL) : TEXT_MAIN;
    tv.setBackground(roundRect(bg, dp(18)));
    tv.setTextColor(fg);
  }

  private Button makeButton(String label, boolean primary) {
    Button b = new Button(this);
    b.setText(label);
    b.setAllCaps(false);
    b.setTypeface(Typeface.DEFAULT_BOLD);
    b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
    b.setPadding(dp(16), dp(9), dp(16), dp(9));
    b.setBackground(roundRect(primary ? TEAL_FILL : STONE_TONAL, dp(22)));
    b.setTextColor(primary ? TEAL_ON_FILL : STONE_INK);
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
    GradientDrawable bg = new GradientDrawable();
    bg.setColor(color);
    bg.setCornerRadius(radiusPx);
    return bg;
  }

  private LinearLayout.LayoutParams lpMarginLeft(int px) {
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    lp.setMargins(px, 0, 0, 0);
    return lp;
  }

  private int dp(int v) {
    return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
  }
}
