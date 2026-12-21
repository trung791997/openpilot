package com.starpilot.clustercast;

import android.app.Activity;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Self-contained "AA DPI" tab inside ClusterCast matching Android Auto Cielo (18.3)
 * Material 3 Expressive styling. Talks GET/POST /tune to WaaTune (Civic HU :5299)
 * or dhu_tune_bridge.py (Mac DHU :5299, emulator 10.0.2.2:5299).
 */
final class TuneTab {
  private static final int CARD_BG = 0xFF1F2124;
  private static final int FIELD_BG = 0xFF2A2D31;
  private static final int TEAL_FILL = 0xFF8CE0D0;
  private static final int TEAL_ON_FILL = 0xFF0D2421;
  private static final int TEAL_TONAL = 0xFF1E3A37;
  private static final int STONE_TONAL = 0xFF3E3B34;
  private static final int STONE_INK = 0xFFF5EFE6;
  private static final int TEXT_MAIN = 0xFFF5F3EF;
  private static final int TEXT_MUTED = 0xFFA8A59E;
  private static final int ERR_COLOR = 0xFFFFB4AB;

  private static final String PREFS = "clustercast";
  private static final int MIN_DPI = 80;
  private static final int MAX_DPI = 240;
  private static final int[] PRESET_DPIS = {110, 128, 140, 0, 180, 200};
  private static final String[] PRESET_LABELS = {"110", "128", "140", "Stock", "180", "200"};

  private final Activity act;
  private final Handler ui = new Handler(Looper.getMainLooper());
  private int fps = 60;
  private int dpi = 0;
  private int vtime = 1;

  private EditText endpointEt;
  private TextView dpiHeroTv;
  private TextView layoutBadge;
  private SeekBar dpiSeek;
  private TextView[] presetBtns;
  private TextView fps60Btn;
  private TextView fps30Btn;
  private TextView vtimeBtn;
  private TextView previewTv;
  private TextView statusTv;

  TuneTab(Activity act) {
    this.act = act;
  }

  View build(String defaultHost) {
    SharedPreferences sp = act.getSharedPreferences(PREFS, Activity.MODE_PRIVATE);
    String savedEndpoint = sp.getString("tune_endpoint", defaultHost + ":5299");
    dpi = sp.getInt("tune_dpi", 0);
    fps = sp.getInt("tune_fps", 60);
    vtime = sp.getInt("tune_vtime", 1);

    LinearLayout root = new LinearLayout(act);
    root.setOrientation(LinearLayout.VERTICAL);

    // Endpoint card
    LinearLayout hostCard = makeCard();
    hostCard.addView(makeText("Tune Endpoint", 14, TEXT_MAIN, true));
    LinearLayout hostRow = new LinearLayout(act);
    hostRow.setOrientation(LinearLayout.HORIZONTAL);
    hostRow.setGravity(Gravity.CENTER_VERTICAL);
    hostRow.setPadding(0, dp(10), 0, 0);

    endpointEt = new EditText(act);
    endpointEt.setText(savedEndpoint);
    endpointEt.setTextColor(TEXT_MAIN);
    endpointEt.setHintTextColor(TEXT_MUTED);
    endpointEt.setSingleLine(true);
    endpointEt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
    endpointEt.setBackground(roundRect(FIELD_BG, dp(16)));
    endpointEt.setPadding(dp(14), dp(11), dp(14), dp(11));
    hostRow.addView(endpointEt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    Button pullBtn = makeButton("Pull", false);
    pullBtn.setPadding(dp(20), dp(11), dp(20), dp(11));
    pullBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { sendRequest("GET", null); }
    });
    LinearLayout.LayoutParams pullLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    pullLp.setMargins(dp(8), 0, 0, 0);
    hostRow.addView(pullBtn, pullLp);
    hostCard.addView(hostRow);

    TextView hint = makeText("Civic HU: 192.168.77.1:5299 · Mac DHU (emu): 10.0.2.2:5299", 11, TEXT_MUTED, false);
    hint.setPadding(0, dp(8), 0, 0);
    hostCard.addView(hint);
    root.addView(hostCard);

    // DPI hero card
    LinearLayout dpiCard = makeCard();
    LinearLayout dpiTop = new LinearLayout(act);
    dpiTop.setOrientation(LinearLayout.HORIZONTAL);
    dpiTop.setGravity(Gravity.CENTER_VERTICAL);

    LinearLayout dpiCol = new LinearLayout(act);
    dpiCol.setOrientation(LinearLayout.VERTICAL);
    dpiCol.addView(makeText("Android Auto Scale", 13, TEXT_MUTED, false));
    dpiHeroTv = makeText("Stock (160)", 26, TEAL_FILL, true);
    dpiCol.addView(dpiHeroTv);
    dpiTop.addView(dpiCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    layoutBadge = makeText("Bottom Dock", 12, STONE_INK, true);
    layoutBadge.setPadding(dp(12), dp(6), dp(12), dp(6));
    layoutBadge.setBackground(roundRect(STONE_TONAL, dp(16)));
    dpiTop.addView(layoutBadge);
    dpiCard.addView(dpiTop);

    dpiSeek = new SeekBar(act);
    dpiSeek.setMax(MAX_DPI - MIN_DPI);
    dpiSeek.setPadding(dp(2), dp(18), dp(2), dp(14));
    dpiSeek.setProgressTintList(ColorStateList.valueOf(TEAL_FILL));
    dpiSeek.setThumbTintList(ColorStateList.valueOf(TEAL_FILL));
    dpiSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      @Override
      public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
        if (!fromUser) return;
        int snapped = ((MIN_DPI + progress) / 5) * 5;
        dpi = snapped == 160 ? 0 : snapped;
        refresh();
      }
      @Override public void onStartTrackingTouch(SeekBar seekBar) {}
      @Override public void onStopTrackingTouch(SeekBar seekBar) {}
    });
    dpiCard.addView(dpiSeek);

    LinearLayout presetsRow = new LinearLayout(act);
    presetsRow.setOrientation(LinearLayout.HORIZONTAL);
    presetBtns = new TextView[PRESET_DPIS.length];
    for (int i = 0; i < PRESET_DPIS.length; i++) {
      final int val = PRESET_DPIS[i];
      TextView pill = makePill(PRESET_LABELS[i]);
      pill.setSingleLine(true);
      pill.setPadding(dp(4), dp(10), dp(4), dp(10));
      pill.setGravity(Gravity.CENTER);
      LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(40), 1f);
      lp.setMargins(i == 0 ? 0 : dp(5), 0, 0, 0);
      pill.setOnClickListener(new View.OnClickListener() {
        @Override public void onClick(View v) { dpi = val; refresh(); }
      });
      presetBtns[i] = pill;
      presetsRow.addView(pill, lp);
    }
    dpiCard.addView(presetsRow);
    root.addView(dpiCard);

    // Video & logging card
    LinearLayout optsCard = makeCard();
    optsCard.addView(makeText("Video & Logging", 14, TEXT_MAIN, true));
    LinearLayout optsRow = new LinearLayout(act);
    optsRow.setOrientation(LinearLayout.HORIZONTAL);
    optsRow.setPadding(0, dp(10), 0, 0);

    fps60Btn = makePill("60 fps");
    fps60Btn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { fps = 60; refresh(); }
    });
    optsRow.addView(fps60Btn);

    fps30Btn = makePill("30 fps");
    fps30Btn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { fps = 30; refresh(); }
    });
    LinearLayout.LayoutParams m8 = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    m8.setMargins(dp(8), 0, 0, 0);
    optsRow.addView(fps30Btn, m8);

    vtimeBtn = makePill("vtime log: ON");
    vtimeBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { vtime = vtime == 1 ? 0 : 1; refresh(); }
    });
    LinearLayout.LayoutParams m12 = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    m12.setMargins(dp(12), 0, 0, 0);
    optsRow.addView(vtimeBtn, m12);
    optsCard.addView(optsRow);
    root.addView(optsCard);

    // Payload preview
    LinearLayout previewCard = makeCard();
    previewCard.addView(makeText("aa_tune.properties payload", 12, TEXT_MUTED, true));
    previewTv = makeText("", 13, TEXT_MAIN, false);
    previewTv.setTypeface(Typeface.MONOSPACE);
    previewTv.setPadding(0, dp(6), 0, 0);
    previewCard.addView(previewTv);
    root.addView(previewCard);

    // Actions
    LinearLayout actions = new LinearLayout(act);
    actions.setOrientation(LinearLayout.HORIZONTAL);
    Button resetBtn = makeButton("Reset Stock", false);
    resetBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) {
        fps = 60; dpi = 0; vtime = 1;
        refresh();
        sendRequest("POST", "dpi=0&fps=60&vtime=1");
      }
    });
    actions.addView(resetBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    Button applyBtn = makeButton("Apply to HU", true);
    applyBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) {
        sendRequest("POST", "dpi=" + dpi + "&fps=" + fps + "&vtime=" + vtime);
      }
    });
    LinearLayout.LayoutParams applyLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    applyLp.setMargins(dp(10), 0, 0, 0);
    actions.addView(applyBtn, applyLp);
    root.addView(actions);

    statusTv = makeText("Ready · applies on next AA startGAL", 12, TEXT_MUTED, false);
    statusTv.setPadding(0, dp(12), 0, 0);
    root.addView(statusTv);

    refresh();
    return root;
  }

  private void sendRequest(final String method, final String query) {
    final String endpoint = endpointEt.getText().toString().trim();
    if (endpoint.isEmpty()) {
      setStatus("Enter endpoint host:port first", true);
      return;
    }
    act.getSharedPreferences(PREFS, Activity.MODE_PRIVATE).edit()
        .putString("tune_endpoint", endpoint)
        .putInt("tune_dpi", dpi)
        .putInt("tune_fps", fps)
        .putInt("tune_vtime", vtime)
        .apply();
    setStatus("Connecting to " + endpoint + "...", false);

    new Thread(new Runnable() {
      @Override public void run() {
        HttpURLConnection conn = null;
        try {
          URL url = new URL("http://" + endpoint + "/tune" + (query != null ? ("?" + query) : ""));
          conn = (HttpURLConnection) url.openConnection();
          conn.setRequestMethod(method);
          conn.setConnectTimeout(3000);
          conn.setReadTimeout(3000);
          final int code = conn.getResponseCode();
          BufferedReader br = new BufferedReader(new InputStreamReader(
              code >= 400 ? conn.getErrorStream() : conn.getInputStream(), "UTF-8"));
          String line;
          while ((line = br.readLine()) != null) {
            String t = line.trim();
            if (t.startsWith("dpi=")) {
              try { dpi = Integer.parseInt(t.substring(4).trim()); } catch (Throwable ignored) {}
            } else if (t.startsWith("fps=")) {
              try { fps = Integer.parseInt(t.substring(4).trim()); } catch (Throwable ignored) {}
            } else if (t.startsWith("vtime=")) {
              try { vtime = Integer.parseInt(t.substring(6).trim()) == 0 ? 0 : 1; } catch (Throwable ignored) {}
            }
          }
          br.close();
          ui.post(new Runnable() {
            @Override public void run() {
              refresh();
              if (code == 200) {
                act.getSharedPreferences(PREFS, Activity.MODE_PRIVATE).edit()
                    .putInt("tune_dpi", dpi).putInt("tune_fps", fps).putInt("tune_vtime", vtime).apply();
                setStatus(("POST".equals(method) ? "Applied" : "Pulled")
                    + " HTTP 200 · active on next AA startGAL", false);
              } else {
                setStatus("HU returned HTTP " + code, true);
              }
            }
          });
        } catch (final Throwable t) {
          ui.post(new Runnable() {
            @Override public void run() { setStatus("Failed: " + t.getMessage(), true); }
          });
        } finally {
          if (conn != null) conn.disconnect();
        }
      }
    }, "cc-aa-tune").start();
  }

  private void setStatus(String msg, boolean err) {
    statusTv.setText(msg);
    statusTv.setTextColor(err ? ERR_COLOR : TEAL_FILL);
  }

  private void refresh() {
    int eff = dpi == 0 ? 160 : dpi;
    dpiHeroTv.setText(dpi == 0 ? "Stock (160)" : (dpi + " DPI"));
    layoutBadge.setText(eff <= 120 ? "Left Rail" : (eff <= 145 ? "Compact" : "Bottom Dock"));
    layoutBadge.setBackground(roundRect(eff <= 120 ? TEAL_TONAL : STONE_TONAL, dp(16)));
    layoutBadge.setTextColor(eff <= 120 ? TEAL_FILL : STONE_INK);

    int pos = eff - MIN_DPI;
    if (pos < 0) pos = 0;
    if (pos > MAX_DPI - MIN_DPI) pos = MAX_DPI - MIN_DPI;
    dpiSeek.setProgress(pos);

    for (int i = 0; i < PRESET_DPIS.length; i++) {
      stylePill(presetBtns[i], dpi == PRESET_DPIS[i], false);
    }
    stylePill(fps60Btn, fps == 60, true);
    stylePill(fps30Btn, fps == 30, true);
    vtimeBtn.setText("vtime log: " + (vtime == 1 ? "ON" : "OFF"));
    stylePill(vtimeBtn, vtime == 1, true);
    previewTv.setText("fps=" + fps + "\ndpi=" + dpi + "\nvtime=" + vtime);
  }

  private LinearLayout makeCard() {
    LinearLayout card = new LinearLayout(act);
    card.setOrientation(LinearLayout.VERTICAL);
    card.setPadding(dp(16), dp(14), dp(16), dp(16));
    card.setBackground(roundRect(CARD_BG, dp(24)));
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    lp.setMargins(0, 0, 0, dp(12));
    card.setLayoutParams(lp);
    return card;
  }

  private TextView makePill(String label) {
    TextView tv = makeText(label, 12, TEXT_MAIN, true);
    tv.setPadding(dp(12), dp(9), dp(12), dp(9));
    stylePill(tv, false, false);
    return tv;
  }

  private void stylePill(TextView tv, boolean active, boolean tonal) {
    tv.setBackground(roundRect(active ? (tonal ? TEAL_TONAL : TEAL_FILL) : FIELD_BG, dp(18)));
    tv.setTextColor(active ? (tonal ? TEAL_FILL : TEAL_ON_FILL) : TEXT_MAIN);
  }

  private Button makeButton(String label, boolean primary) {
    Button b = new Button(act);
    b.setText(label);
    b.setAllCaps(false);
    b.setTypeface(Typeface.DEFAULT_BOLD);
    b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
    b.setPadding(dp(16), dp(13), dp(16), dp(13));
    b.setBackground(roundRect(primary ? TEAL_FILL : STONE_TONAL, dp(24)));
    b.setTextColor(primary ? TEAL_ON_FILL : STONE_INK);
    return b;
  }

  private TextView makeText(String s, float sp, int color, boolean bold) {
    TextView tv = new TextView(act);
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
    return (int) (v * act.getResources().getDisplayMetrics().density + 0.5f);
  }
}
