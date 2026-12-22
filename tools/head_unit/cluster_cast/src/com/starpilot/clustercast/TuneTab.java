package com.starpilot.clustercast;

import android.app.Activity;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.os.Handler;
import android.os.Looper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * "AA DPI" tab inside ClusterCast with a live 800x480 Cielo layout wireframe preview.
 * Talks GET/POST /tune to WaaTune (Civic HU :5289) or dhu_tune_bridge.py (10.0.2.2:5289).
 */
final class TuneTab {
  private static final String PREFS = "clustercast";
  private static final int MIN_DPI = 80;
  private static final int MAX_DPI = 240;
  private static final int[] PRESET_DPIS = {110, 128, 140, 0, 180, 200};
  private static final String[] PRESET_LABELS = {"110", "128", "140", "Stock", "180", "200"};

  private final Activity act;
  private final SourceTab.Listener ipListener;
  private final Handler ui = new Handler(Looper.getMainLooper());
  private int fps = 60;
  private int dpi = 0;
  private int vtime = 1;
  private boolean starPortAccent = false;

  private EditText endpointEt;
  private TextView dpiHeroTv;
  private TextView layoutBadge;
  private UiKit.CieloPreviewView previewCanvas;
  private SeekBar dpiSeek;
  private TextView[] presetBtns;
  private TextView fps60Btn;
  private TextView fps30Btn;
  private TextView vtimeBtn;
  private TextView previewTv;
  private TextView statusTv;
  private Button applyBtn, scanBtn;
  private HuScanner.Handle activeScan;

  TuneTab(Activity act, SourceTab.Listener ipListener) {
    this.act = act;
    this.ipListener = ipListener;
  }

  void cancelScan() {
    if (activeScan != null) {
      activeScan.cancel();
      activeScan = null;
    }
    if (scanBtn != null) scanBtn.setText("Scan IP");
  }

  private void toggleScan() {
    if (activeScan != null) {
      cancelScan();
      if (statusTv != null) statusTv.setText("HU IP scan cancelled.");
      return;
    }
    scanBtn.setText("Stop");
    if (statusTv != null) statusTv.setText("Scanning local network for Civic HU (:5289)...");
    activeScan = HuScanner.scan(endpointEt.getText().toString(), new HuScanner.Callback() {
      @Override public void onProgress(String message) {
        if (statusTv != null) statusTv.setText(message);
      }
      @Override public void onResult(String foundIp, String summary) {
        activeScan = null;
        scanBtn.setText("Scan IP");
        if (foundIp != null) {
          endpointEt.setText(foundIp + ":5289");
          if (ipListener != null) ipListener.onHuIpDiscovered(foundIp);
          if (statusTv != null) statusTv.setText("Found Civic HU at " + foundIp + ":5289 (" + summary + ").");
        } else {
          if (statusTv != null) statusTv.setText(summary);
        }
      }
    });
  }

  void setAccentMode(boolean starPort) {
    this.starPortAccent = starPort;
    if (dpiHeroTv != null) refresh();
  }

  void syncEndpointFromPrefs() {
    if (endpointEt == null) return;
    SharedPreferences sp = act.getSharedPreferences(PREFS, Activity.MODE_PRIVATE);
    String saved = sp.getString("hu_switch_endpoint", sp.getString("tune_endpoint", "192.168.77.1:5289"));
    if (saved != null && saved.trim().length() > 0 && !saved.equals(endpointEt.getText().toString().trim())) {
      endpointEt.setText(saved.trim());
    }
  }

  View build(String defaultHost) {
    SharedPreferences sp = act.getSharedPreferences(PREFS, Activity.MODE_PRIVATE);
    String savedEndpoint = sp.getString("tune_endpoint", defaultHost + ":5289");
    if (savedEndpoint.endsWith(":5299")) savedEndpoint = savedEndpoint.substring(0, savedEndpoint.length() - 5) + ":5289";
    dpi = sp.getInt("tune_dpi", 0);
    fps = sp.getInt("tune_fps", 60);
    vtime = sp.getInt("tune_vtime", 1);

    LinearLayout root = new LinearLayout(act);
    root.setOrientation(LinearLayout.VERTICAL);

    // DPI Hero + Live 800x480 Cielo Wireframe card
    LinearLayout dpiCard = UiKit.makeCard(act, 24, UiKit.CARD_BG, UiKit.HAIRLINE);
    LinearLayout dpiTop = new LinearLayout(act);
    dpiTop.setOrientation(LinearLayout.HORIZONTAL);
    dpiTop.setGravity(Gravity.CENTER_VERTICAL);

    LinearLayout dpiCol = new LinearLayout(act);
    dpiCol.setOrientation(LinearLayout.VERTICAL);
    dpiCol.addView(UiKit.makeText(act, "800×480 Cielo Scale", 13f, UiKit.TEXT_MUTED, false));
    dpiHeroTv = UiKit.makeText(act, "Stock (160)", 28, UiKit.AA_FILL, true);
    dpiCol.addView(dpiHeroTv);
    dpiTop.addView(dpiCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    layoutBadge = UiKit.makeBadge(act, "Bottom Dock", UiKit.STONE_TONAL, UiKit.HAIRLINE, UiKit.STONE_INK);
    dpiTop.addView(layoutBadge);
    dpiCard.addView(dpiTop);

    previewCanvas = new UiKit.CieloPreviewView(act);
    LinearLayout.LayoutParams pcLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(act, 140));
    pcLp.setMargins(0, UiKit.dp(act, 12), 0, UiKit.dp(act, 8));
    dpiCard.addView(previewCanvas, pcLp);

    dpiSeek = new SeekBar(act);
    dpiSeek.setMax(MAX_DPI - MIN_DPI);
    dpiSeek.setPadding(UiKit.dp(act, 4), UiKit.dp(act, 10), UiKit.dp(act, 4), UiKit.dp(act, 12));
    dpiSeek.setProgressTintList(ColorStateList.valueOf(UiKit.AA_FILL));
    dpiSeek.setThumbTintList(ColorStateList.valueOf(UiKit.AA_FILL));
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
      TextView pill = UiKit.makeChip(act, PRESET_LABELS[i]);
      pill.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f);
      pill.setPadding(UiKit.dp(act, 2), UiKit.dp(act, 10), UiKit.dp(act, 2), UiKit.dp(act, 10));
      LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, UiKit.dp(act, 48), 1f);
      lp.setMargins(i == 0 ? 0 : UiKit.dp(act, 6), 0, 0, 0);
      pill.setOnClickListener(new View.OnClickListener() {
        @Override public void onClick(View v) { dpi = val; refresh(); }
      });
      presetBtns[i] = pill;
      presetsRow.addView(pill, lp);
    }
    dpiCard.addView(presetsRow);
    root.addView(dpiCard);

    // Endpoint card with quick-fill chips
    LinearLayout hostCard = UiKit.makeCard(act, 24, UiKit.CARD_BG, UiKit.HAIRLINE);
    hostCard.addView(UiKit.makeText(act, "Tune Endpoint", 16f, UiKit.TEXT_MAIN, true));
    LinearLayout hostRow = new LinearLayout(act);
    hostRow.setOrientation(LinearLayout.HORIZONTAL);
    hostRow.setGravity(Gravity.CENTER_VERTICAL);
    hostRow.setPadding(0, UiKit.dp(act, 10), 0, 0);

    endpointEt = UiKit.makeField(act, savedEndpoint, "192.168.77.1:5289");
    endpointEt.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
    hostRow.addView(endpointEt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    Button pullBtn = UiKit.makeButton(act, "Pull", UiKit.STONE_TONAL, UiKit.HAIRLINE, UiKit.STONE_INK, 16);
    pullBtn.setMinHeight(UiKit.dp(act, 48));
    pullBtn.setPadding(UiKit.dp(act, 14), UiKit.dp(act, 12), UiKit.dp(act, 14), UiKit.dp(act, 12));
    pullBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { sendRequest("GET", null); }
    });
    LinearLayout.LayoutParams pullLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    pullLp.setMargins(UiKit.dp(act, 8), 0, 0, 0);
    hostRow.addView(pullBtn, pullLp);

    scanBtn = UiKit.makeButton(act, "Scan IP", UiKit.AA_TONAL, UiKit.AA_STROKE, UiKit.AA_FILL, 16);
    scanBtn.setMinHeight(UiKit.dp(act, 48));
    scanBtn.setPadding(UiKit.dp(act, 14), UiKit.dp(act, 12), UiKit.dp(act, 14), UiKit.dp(act, 12));
    scanBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { toggleScan(); }
    });
    LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    scLp.setMargins(UiKit.dp(act, 8), 0, 0, 0);
    hostRow.addView(scanBtn, scLp);
    hostCard.addView(hostRow);

    LinearLayout qRow = new LinearLayout(act);
    qRow.setOrientation(LinearLayout.HORIZONTAL);
    qRow.setPadding(0, UiKit.dp(act, 10), 0, 0);
    TextView qHu = UiKit.makeChip(act, "Civic HU · 192.168.77.1");
    qHu.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f);
    qHu.setMinHeight(UiKit.dp(act, 48));
    qHu.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { endpointEt.setText("192.168.77.1:5289"); }
    });
    qRow.addView(qHu, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f));

    TextView qEmu = UiKit.makeChip(act, "Mac DHU · 10.0.2.2");
    qEmu.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f);
    qEmu.setMinHeight(UiKit.dp(act, 48));
    qEmu.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { endpointEt.setText("10.0.2.2:5289"); }
    });
    LinearLayout.LayoutParams qeLp = new LinearLayout.LayoutParams(
        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    qeLp.setMargins(UiKit.dp(act, 8), 0, 0, 0);
    qRow.addView(qEmu, qeLp);
    hostCard.addView(qRow);
    root.addView(hostCard);

    // Video & logging + compact payload card
    LinearLayout optsCard = UiKit.makeCard(act, 24, UiKit.CARD_BG, UiKit.HAIRLINE);
    optsCard.addView(UiKit.makeText(act, "Video & Logging", 16f, UiKit.TEXT_MAIN, true));
    LinearLayout optsRow = new LinearLayout(act);
    optsRow.setOrientation(LinearLayout.HORIZONTAL);
    optsRow.setPadding(0, UiKit.dp(act, 10), 0, UiKit.dp(act, 10));

    fps60Btn = UiKit.makeChip(act, "60 fps");
    fps60Btn.setMinHeight(UiKit.dp(act, 48));
    fps60Btn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { fps = 60; refresh(); }
    });
    optsRow.addView(fps60Btn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    fps30Btn = UiKit.makeChip(act, "30 fps");
    fps30Btn.setMinHeight(UiKit.dp(act, 48));
    fps30Btn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { fps = 30; refresh(); }
    });
    LinearLayout.LayoutParams m8 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    m8.setMargins(UiKit.dp(act, 8), 0, 0, 0);
    optsRow.addView(fps30Btn, m8);

    vtimeBtn = UiKit.makeChip(act, "vtime: ON");
    vtimeBtn.setMinHeight(UiKit.dp(act, 48));
    vtimeBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { vtime = vtime == 1 ? 0 : 1; refresh(); }
    });
    LinearLayout.LayoutParams m12 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.35f);
    m12.setMargins(UiKit.dp(act, 8), 0, 0, 0);
    optsRow.addView(vtimeBtn, m12);
    optsCard.addView(optsRow);

    previewTv = UiKit.makeText(act, "", 12, UiKit.TEXT_MUTED, false);
    previewTv.setTypeface(Typeface.MONOSPACE);
    previewTv.setPadding(UiKit.dp(act, 12), UiKit.dp(act, 10), UiKit.dp(act, 12), UiKit.dp(act, 10));
    previewTv.setBackground(UiKit.strokedRect(UiKit.FIELD_BG, UiKit.HAIRLINE, UiKit.dp(act, 1), UiKit.dp(act, 12)));
    optsCard.addView(previewTv);
    root.addView(optsCard);

    // Actions (52dp height)
    LinearLayout actions = new LinearLayout(act);
    actions.setOrientation(LinearLayout.HORIZONTAL);
    Button resetBtn = UiKit.makeButton(act, "Reset Stock", UiKit.STONE_TONAL, UiKit.HAIRLINE, UiKit.STONE_INK, 24);
    resetBtn.setMinHeight(UiKit.dp(act, 52));
    resetBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) {
        fps = 60; dpi = 0; vtime = 1;
        refresh();
        sendRequest("POST", "dpi=0&fps=60&vtime=1");
      }
    });
    actions.addView(resetBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    applyBtn = UiKit.makeButton(act, "Apply to HU", UiKit.AA_FILL, UiKit.AA_STROKE, UiKit.AA_ON_FILL, 24);
    applyBtn.setMinHeight(UiKit.dp(act, 52));
    applyBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) {
        sendRequest("POST", "dpi=" + dpi + "&fps=" + fps + "&vtime=" + vtime);
      }
    });
    LinearLayout.LayoutParams applyLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    applyLp.setMargins(UiKit.dp(act, 10), 0, 0, 0);
    actions.addView(applyBtn, applyLp);
    root.addView(actions);

    statusTv = UiKit.makeText(act, "Ready · applies on next AA startGAL", 13f, UiKit.TEXT_MUTED, false);
    statusTv.setLineSpacing(UiKit.dp(act, 3), 1f);
    statusTv.setPadding(UiKit.dp(act, 4), UiKit.dp(act, 12), 0, 0);
    root.addView(statusTv);

    refresh();
    return root;
  }

  private void sendRequest(final String method, final String query) {
    final String rawEp = endpointEt.getText().toString().trim();
    if (rawEp.isEmpty()) {
      setStatus("Enter endpoint host:port first", true);
      return;
    }
    final String base = (rawEp.startsWith("http://") || rawEp.startsWith("https://"))
        ? rawEp : ("http://" + rawEp);
    final String cleanEp = rawEp.replaceFirst("^https?://", "");
    act.getSharedPreferences(PREFS, Activity.MODE_PRIVATE).edit()
        .putString("tune_endpoint", cleanEp)
        .putString("hu_switch_endpoint", cleanEp)
        .putInt("tune_dpi", dpi)
        .putInt("tune_fps", fps)
        .putInt("tune_vtime", vtime)
        .apply();
    setStatus("Connecting to " + cleanEp + "...", false);

    new Thread(new Runnable() {
      @Override public void run() {
        HttpURLConnection conn = null;
        try {
          URL url = new URL(base + "/tune" + (query != null ? ("?" + query) : ""));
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
    statusTv.setTextColor(err ? UiKit.DANGER_INK : UiKit.accentFill(starPortAccent));
  }

  private void refresh() {
    int fill = UiKit.accentFill(starPortAccent);
    int onFill = UiKit.accentOnFill(starPortAccent);
    int tonal = UiKit.accentTonal(starPortAccent);
    int stroke = UiKit.accentStroke(starPortAccent);

    int eff = dpi == 0 ? 160 : dpi;
    dpiHeroTv.setText(dpi == 0 ? "Stock (160)" : (dpi + " DPI"));
    dpiHeroTv.setTextColor(fill);

    String modeLabel = eff <= 120 ? "Left Rail" : (eff <= 145 ? "Compact" : "Bottom Dock");
    layoutBadge.setText(modeLabel);
    layoutBadge.setBackground(UiKit.strokedRect(eff <= 120 ? tonal : UiKit.STONE_TONAL,
        eff <= 120 ? stroke : UiKit.HAIRLINE, UiKit.dp(act, 1), UiKit.dp(act, 999)));
    layoutBadge.setTextColor(eff <= 120 ? fill : UiKit.STONE_INK);

    previewCanvas.setDpi(eff, fill);
    dpiSeek.setProgressTintList(ColorStateList.valueOf(fill));
    dpiSeek.setThumbTintList(ColorStateList.valueOf(fill));

    int pos = eff - MIN_DPI;
    if (pos < 0) pos = 0;
    if (pos > MAX_DPI - MIN_DPI) pos = MAX_DPI - MIN_DPI;
    dpiSeek.setProgress(pos);

    for (int i = 0; i < PRESET_DPIS.length; i++) {
      UiKit.styleChip(act, presetBtns[i], dpi == PRESET_DPIS[i], fill, stroke, onFill);
    }
    UiKit.styleChip(act, fps60Btn, fps == 60, tonal, stroke, fill);
    UiKit.styleChip(act, fps30Btn, fps == 30, tonal, stroke, fill);
    vtimeBtn.setText("vtime: " + (vtime == 1 ? "ON" : "OFF"));
    UiKit.styleChip(act, vtimeBtn, vtime == 1, tonal, stroke, fill);

    if (applyBtn != null) {
      applyBtn.setBackground(UiKit.rippleRect(fill, stroke, UiKit.dp(act, 1), UiKit.dp(act, 24), 0x33000000));
      applyBtn.setTextColor(onFill);
      UiKit.setCenteredIconLabel(applyBtn, UiKit.ICON_CHECK, onFill, 16, "Apply to HU");
    }
    previewTv.setText("fps=" + fps + "   dpi=" + dpi + "   vtime=" + vtime);
  }
}
