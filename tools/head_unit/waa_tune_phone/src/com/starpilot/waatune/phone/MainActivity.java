package com.starpilot.waatune.phone;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Phone-side companion app (S20 FE / S24 Ultra) to adjust Civic HU Android Auto DPI,
 * 30/60 fps, and vtime logging over Wi-Fi/Tailscale via WaaTune's port 5299 HTTP endpoint.
 */
public class MainActivity extends Activity {
  private static final int BG_DARK = Color.parseColor("#202124");
  private static final int CARD_BG = Color.parseColor("#282A2D");
  private static final int PILL_BG = Color.parseColor("#3C4043");
  private static final int ACCENT = Color.parseColor("#8AB4F8");
  private static final int TEXT_MAIN = Color.parseColor("#FAFAFA");
  private static final int TEXT_MUTED = Color.parseColor("#BDC1C6");
  private static final int ERR_COLOR = Color.parseColor("#F28B82");

  private static final String PREFS = "waa_tune_phone";
  private static final String DEFAULT_HOST = "192.168.77.1:5299";

  private static final int MIN_DPI = 80;
  private static final int MAX_DPI = 240;
  private static final int[] PRESET_DPIS = {110, 128, 140, 0, 180, 200};
  private static final String[] PRESET_LABELS = {"110", "128", "140", "Stock", "180", "200"};

  private int fps = 60;
  private int dpi = 0;
  private int vtime = 1;

  private EditText hostInput;
  private TextView dpiValueView;
  private SeekBar dpiSeek;
  private TextView[] presetBtns;
  private TextView fps60Btn;
  private TextView fps30Btn;
  private TextView vtimeBtn;
  private TextView previewView;
  private TextView statusView;

  @Override
  protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
    String savedHost = sp.getString("host", DEFAULT_HOST);
    setContentView(buildUi(savedHost));
    refreshUi();
  }

  private View buildUi(String savedHost) {
    ScrollView scroll = new ScrollView(this);
    scroll.setBackgroundColor(BG_DARK);

    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setPadding(dp(20), dp(48), dp(20), dp(36));
    scroll.setFitsSystemWindows(true);
    scroll.addView(root);

    root.addView(makeText("WAA Tune · Phone Companion", 22, TEXT_MAIN, true));
    TextView sub = makeText("Pushes AAWireless-style DPI & fps settings to your Civic HU", 13, TEXT_MUTED, false);
    sub.setPadding(0, dp(4), 0, dp(16));
    root.addView(sub);

    // Host card
    LinearLayout hostCard = makeCard();
    hostCard.addView(makeText("Civic HU Endpoint", 14, TEXT_MAIN, true));
    LinearLayout hostRow = new LinearLayout(this);
    hostRow.setOrientation(LinearLayout.HORIZONTAL);
    hostRow.setGravity(Gravity.CENTER_VERTICAL);
    hostRow.setPadding(0, dp(8), 0, 0);

    hostInput = new EditText(this);
    hostInput.setText(savedHost);
    hostInput.setTextColor(TEXT_MAIN);
    hostInput.setHintTextColor(TEXT_MUTED);
    hostInput.setSingleLine(true);
    hostInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
    hostRow.addView(hostInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    Button pullBtn = makeButton("Pull", false);
    pullBtn.setOnClickListener(new View.OnClickListener() {
      @Override
      public void onClick(View v) {
        sendRequest("GET", null);
      }
    });
    hostRow.addView(pullBtn, lpMarginLeft(dp(8)));
    hostCard.addView(hostRow);

    TextView hint = makeText("Defaults to Civic HU AP (192.168.77.1:5299). Emulator host: 10.0.2.2:5299.", 11, TEXT_MUTED, false);
    hint.setPadding(0, dp(6), 0, 0);
    hostCard.addView(hint);
    root.addView(hostCard);

    // DPI card
    LinearLayout dpiCard = makeCard();
    LinearLayout dpiTop = new LinearLayout(this);
    dpiTop.setOrientation(LinearLayout.HORIZONTAL);
    dpiTop.setGravity(Gravity.CENTER_VERTICAL);
    dpiTop.addView(makeText("Android Auto DPI", 15, TEXT_MAIN, true),
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    dpiValueView = makeText("Stock (160)", 15, ACCENT, true);
    dpiTop.addView(dpiValueView);
    dpiCard.addView(dpiTop);

    dpiSeek = new SeekBar(this);
    dpiSeek.setMax(MAX_DPI - MIN_DPI);
    dpiSeek.setPadding(dp(4), dp(14), dp(4), dp(14));
    dpiSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      @Override
      public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
        if (!fromUser) return;
        int snapped = ((MIN_DPI + progress) / 5) * 5;
        dpi = snapped == 160 ? 0 : snapped;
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
      pill.setPadding(dp(4), dp(9), dp(4), dp(9));
      pill.setGravity(Gravity.CENTER);
      LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(38), 1f);
      lp.setMargins(i == 0 ? 0 : dp(5), 0, 0, 0);
      pill.setOnClickListener(new View.OnClickListener() {
        @Override
        public void onClick(View v) {
          dpi = val;
          refreshUi();
        }
      });
      presetBtns[i] = pill;
      presetsRow.addView(pill, lp);
    }
    dpiCard.addView(presetsRow);
    root.addView(dpiCard);

    // Video options card
    LinearLayout optsCard = makeCard();
    optsCard.addView(makeText("Video & Logging", 14, TEXT_MAIN, true));
    LinearLayout optsRow = new LinearLayout(this);
    optsRow.setOrientation(LinearLayout.HORIZONTAL);
    optsRow.setPadding(0, dp(10), 0, 0);

    fps60Btn = makePill("60 fps");
    fps60Btn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { fps = 60; refreshUi(); }
    });
    optsRow.addView(fps60Btn);

    fps30Btn = makePill("30 fps");
    fps30Btn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { fps = 30; refreshUi(); }
    });
    optsRow.addView(fps30Btn, lpMarginLeft(dp(8)));

    vtimeBtn = makePill("vtime log: ON");
    vtimeBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { vtime = vtime == 1 ? 0 : 1; refreshUi(); }
    });
    optsRow.addView(vtimeBtn, lpMarginLeft(dp(12)));
    optsCard.addView(optsRow);
    root.addView(optsCard);

    // Payload preview card
    LinearLayout previewCard = makeCard();
    previewCard.addView(makeText("/data/local/tmp/aa_tune.properties", 12, TEXT_MUTED, true));
    previewView = makeText("", 13, TEXT_MAIN, false);
    previewView.setTypeface(Typeface.MONOSPACE);
    previewView.setPadding(0, dp(6), 0, 0);
    previewCard.addView(previewView);
    root.addView(previewCard);

    // Actions
    LinearLayout actions = new LinearLayout(this);
    actions.setOrientation(LinearLayout.HORIZONTAL);
    Button resetBtn = makeButton("Reset Stock", false);
    resetBtn.setOnClickListener(new View.OnClickListener() {
      @Override
      public void onClick(View v) {
        fps = 60;
        dpi = 0;
        vtime = 1;
        refreshUi();
        sendRequest("POST", "dpi=0&fps=60&vtime=1");
      }
    });
    actions.addView(resetBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    Button applyBtn = makeButton("Apply to HU", true);
    applyBtn.setOnClickListener(new View.OnClickListener() {
      @Override
      public void onClick(View v) {
        String q = "dpi=" + dpi + "&fps=" + fps + "&vtime=" + vtime;
        sendRequest("POST", q);
      }
    });
    LinearLayout.LayoutParams applyLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    applyLp.setMargins(dp(10), 0, 0, 0);
    actions.addView(applyBtn, applyLp);
    root.addView(actions);

    statusView = makeText("Ready · changes apply on next AA startGAL", 12, TEXT_MUTED, false);
    statusView.setPadding(0, dp(12), 0, 0);
    root.addView(statusView);

    return scroll;
  }

  private void sendRequest(final String method, final String query) {
    final String host = hostInput.getText().toString().trim();
    if (host.length() == 0) {
      setStatus("Enter HU host:port first", true);
      return;
    }
    getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("host", host).apply();
    setStatus("Connecting to " + host + "...", false);

    new Thread(new Runnable() {
      @Override
      public void run() {
        HttpURLConnection conn = null;
        try {
          String urlStr = "http://" + host + "/tune" + (query != null ? ("?" + query) : "");
          URL url = new URL(urlStr);
          conn = (HttpURLConnection) url.openConnection();
          conn.setRequestMethod(method);
          conn.setConnectTimeout(3000);
          conn.setReadTimeout(3000);
          int code = conn.getResponseCode();
          BufferedReader br = new BufferedReader(new InputStreamReader(
              code >= 400 ? conn.getErrorStream() : conn.getInputStream(), "UTF-8"));
          StringBuilder sb = new StringBuilder();
          String line;
          while ((line = br.readLine()) != null) {
            sb.append(line).append("\n");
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
          final int finalCode = code;
          runOnUiThread(new Runnable() {
            @Override
            public void run() {
              refreshUi();
              if (finalCode == 200) {
                setStatus(("POST".equals(method) ? "Applied" : "Pulled")
                    + " HTTP 200 · active on next AA startGAL", false);
              } else {
                setStatus("HU returned HTTP " + finalCode, true);
              }
            }
          });
        } catch (final Throwable t) {
          runOnUiThread(new Runnable() {
            @Override
            public void run() {
              setStatus("Failed: " + t.getMessage(), true);
            }
          });
        } finally {
          if (conn != null) conn.disconnect();
        }
      }
    }).start();
  }

  private void setStatus(String msg, boolean isError) {
    statusView.setText(msg);
    statusView.setTextColor(isError ? ERR_COLOR : TEXT_MUTED);
  }

  private void refreshUi() {
    dpiValueView.setText(dpi == 0 ? "Stock (160)" : (dpi + " DPI"));
    int pos = (dpi == 0 ? 160 : dpi) - MIN_DPI;
    if (pos < 0) pos = 0;
    if (pos > MAX_DPI - MIN_DPI) pos = MAX_DPI - MIN_DPI;
    dpiSeek.setProgress(pos);

    for (int i = 0; i < PRESET_DPIS.length; i++) {
      stylePill(presetBtns[i], dpi == PRESET_DPIS[i]);
    }
    stylePill(fps60Btn, fps == 60);
    stylePill(fps30Btn, fps == 30);
    vtimeBtn.setText("vtime log: " + (vtime == 1 ? "ON" : "OFF"));
    stylePill(vtimeBtn, vtime == 1);

    previewView.setText("fps=" + fps + "\ndpi=" + dpi + "\nvtime=" + vtime);
  }

  private LinearLayout makeCard() {
    LinearLayout card = new LinearLayout(this);
    card.setOrientation(LinearLayout.VERTICAL);
    card.setPadding(dp(16), dp(14), dp(16), dp(14));
    GradientDrawable bg = new GradientDrawable();
    bg.setColor(CARD_BG);
    bg.setCornerRadius(dp(20));
    card.setBackground(bg);
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    lp.setMargins(0, 0, 0, dp(12));
    card.setLayoutParams(lp);
    return card;
  }

  private TextView makePill(String label) {
    TextView tv = makeText(label, 12, TEXT_MAIN, true);
    tv.setPadding(dp(12), dp(9), dp(12), dp(9));
    stylePill(tv, false);
    return tv;
  }

  private void stylePill(TextView tv, boolean active) {
    GradientDrawable bg = new GradientDrawable();
    bg.setCornerRadius(dp(18));
    bg.setColor(active ? ACCENT : PILL_BG);
    tv.setBackground(bg);
    tv.setTextColor(active ? BG_DARK : TEXT_MAIN);
  }

  private Button makeButton(String label, boolean primary) {
    Button b = new Button(this);
    b.setText(label);
    b.setAllCaps(false);
    b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
    b.setPadding(dp(16), dp(12), dp(16), dp(12));
    GradientDrawable bg = new GradientDrawable();
    bg.setCornerRadius(dp(20));
    bg.setColor(primary ? ACCENT : PILL_BG);
    b.setBackground(bg);
    b.setTextColor(primary ? BG_DARK : TEXT_MAIN);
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
