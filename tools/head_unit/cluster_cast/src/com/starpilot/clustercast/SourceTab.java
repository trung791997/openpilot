package com.starpilot.clustercast;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.os.Handler;
import android.os.Looper;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Projection Source switcher between Phone (Android Auto) and comma (StarPort).
 * Talks to waa_bridge's HU HTTP switch endpoint (default 192.168.77.1:5289).
 */
final class SourceTab {
  interface Listener {
    void onModeChanged(boolean starPort);
    void onHuIpDiscovered(String ip);
  }

  private static final String PREFS = "clustercast";
  private static final String DEFAULT_HU_SWITCH = "192.168.77.1:5289";
  private static final String DHU_SWITCH = "10.0.2.2:5289";

  private final Activity act;
  private final Listener listener;
  private final Handler ui = new Handler(Looper.getMainLooper());

  private boolean starPortMode;
  private boolean checkedOnce = false;
  private LinearLayout aaCard, spCard;
  private ImageView aaIconIv, spIconIv;
  private TextView aaStateTv, spStateTv, aaTitleTv, spTitleTv;
  private EditText huSwitchEt;
  private TextView statusTv, pingBadge;
  private Button switchBtn, scanBtn;
  private HuScanner.Handle activeScan;

  SourceTab(Activity act, Listener listener) {
    this.act = act;
    this.listener = listener;
  }

  View build() {
    SharedPreferences sp = act.getSharedPreferences(PREFS, Activity.MODE_PRIVATE);
    starPortMode = sp.getBoolean("source_starport", false);
    String savedEndpoint = sp.getString("hu_switch_endpoint", DEFAULT_HU_SWITCH);

    LinearLayout root = new LinearLayout(act);
    root.setOrientation(LinearLayout.VERTICAL);

    // Side-by-side vector-icon source picker cards
    LinearLayout pair = new LinearLayout(act);
    pair.setOrientation(LinearLayout.HORIZONTAL);
    LinearLayout.LayoutParams pairLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    pairLp.setMargins(0, 0, 0, UiKit.dp(act, 12));

    aaCard = makeModeCard(UiKit.ICON_PHONE, "Android Auto", "Wireless Phone · Cielo");
    aaIconIv = (ImageView) ((LinearLayout) aaCard.getChildAt(0)).getChildAt(0);
    aaTitleTv = (TextView) aaCard.getChildAt(1);
    aaStateTv = (TextView) aaCard.getChildAt(3);
    aaCard.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { selectMode(false, true); }
    });
    pair.addView(aaCard, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    spCard = makeModeCard(UiKit.ICON_STARPORT, "StarPort", "comma Projection · HUD");
    spIconIv = (ImageView) ((LinearLayout) spCard.getChildAt(0)).getChildAt(0);
    spTitleTv = (TextView) spCard.getChildAt(1);
    spStateTv = (TextView) spCard.getChildAt(3);
    spCard.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { selectMode(true, true); }
    });
    LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    spLp.setMargins(UiKit.dp(act, 10), 0, 0, 0);
    pair.addView(spCard, spLp);
    root.addView(pair, pairLp);

    // Bold 54dp primary switch action CTA
    switchBtn = UiKit.makeButton(act, "", UiKit.AA_FILL, UiKit.AA_STROKE, UiKit.AA_ON_FILL, 24);
    switchBtn.setMinHeight(UiKit.dp(act, 54));
    switchBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { executeSwitch(starPortMode); }
    });
    LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    sbLp.setMargins(0, 0, 0, UiKit.dp(act, 12));
    root.addView(switchBtn, sbLp);

    // Civic HU waa_bridge endpoint card
    LinearLayout cfg = UiKit.makeCard(act, 24, UiKit.CARD_BG, UiKit.HAIRLINE);
    LinearLayout cfgHead = new LinearLayout(act);
    cfgHead.setOrientation(LinearLayout.HORIZONTAL);
    cfgHead.setGravity(Gravity.CENTER_VERTICAL);
    cfgHead.addView(UiKit.makeText(act, "HU Switch Bridge (:5289)", 16f, UiKit.TEXT_MAIN, true),
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    pingBadge = UiKit.makeStatusPill(act, "UNCHECKED", UiKit.FIELD_BG, UiKit.HAIRLINE, UiKit.TEXT_MUTED, UiKit.TEXT_MUTED);
    cfgHead.addView(pingBadge);
    cfg.addView(cfgHead);

    TextView epLbl = UiKit.makeText(act, "Head Unit Endpoint (host:port)", 13f, UiKit.TEXT_MUTED, false);
    epLbl.setPadding(0, UiKit.dp(act, 10), 0, UiKit.dp(act, 6));
    cfg.addView(epLbl);

    LinearLayout ipRow = new LinearLayout(act);
    ipRow.setOrientation(LinearLayout.HORIZONTAL);
    ipRow.setGravity(Gravity.CENTER_VERTICAL);
    huSwitchEt = UiKit.makeField(act, savedEndpoint, DEFAULT_HU_SWITCH);
    huSwitchEt.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
    ipRow.addView(huSwitchEt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    Button pingBtn = UiKit.makeButton(act, "Check", UiKit.STONE_TONAL, UiKit.HAIRLINE, UiKit.STONE_INK, 16);
    pingBtn.setMinHeight(UiKit.dp(act, 48));
    pingBtn.setPadding(UiKit.dp(act, 14), UiKit.dp(act, 12), UiKit.dp(act, 14), UiKit.dp(act, 12));
    pingBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { checkBridge(); }
    });
    LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    pbLp.setMargins(UiKit.dp(act, 8), 0, 0, 0);
    ipRow.addView(pingBtn, pbLp);

    scanBtn = UiKit.makeButton(act, "Scan IP", UiKit.AA_TONAL, UiKit.AA_STROKE, UiKit.AA_FILL, 16);
    scanBtn.setMinHeight(UiKit.dp(act, 48));
    scanBtn.setPadding(UiKit.dp(act, 14), UiKit.dp(act, 12), UiKit.dp(act, 14), UiKit.dp(act, 12));
    scanBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { toggleScan(); }
    });
    LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    scLp.setMargins(UiKit.dp(act, 8), 0, 0, 0);
    ipRow.addView(scanBtn, scLp);
    cfg.addView(ipRow);

    LinearLayout quickRow = new LinearLayout(act);
    quickRow.setOrientation(LinearLayout.HORIZONTAL);
    quickRow.setPadding(0, UiKit.dp(act, 10), 0, 0);
    TextView qHu = UiKit.makeChip(act, "Civic HU · 192.168.77.1");
    qHu.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f);
    qHu.setMinHeight(UiKit.dp(act, 48));
    qHu.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { huSwitchEt.setText(DEFAULT_HU_SWITCH); savePrefs(); }
    });
    quickRow.addView(qHu, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f));

    TextView qDhu = UiKit.makeChip(act, "Mac DHU · 10.0.2.2");
    qDhu.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f);
    qDhu.setMinHeight(UiKit.dp(act, 48));
    qDhu.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { huSwitchEt.setText(DHU_SWITCH); savePrefs(); }
    });
    LinearLayout.LayoutParams qhLp = new LinearLayout.LayoutParams(
        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    qhLp.setMargins(UiKit.dp(act, 8), 0, 0, 0);
    quickRow.addView(qDhu, qhLp);
    cfg.addView(quickRow);

    root.addView(cfg);

    // Status card with subtle well styling
    LinearLayout stCard = UiKit.makeCard(act, 20, UiKit.CARD_ELEV, UiKit.HAIRLINE);
    statusTv = UiKit.makeText(act,
        "One-tap full handoff: waa_bridge runs both the Civic HU Bluetooth HFP/A2DP switch and the comma StarPort API.",
        13.5f, UiKit.TEXT_BODY, false);
    statusTv.setLineSpacing(UiKit.dp(act, 3), 1f);
    stCard.addView(statusTv);
    root.addView(stCard);

    selectMode(starPortMode, false);
    return root;
  }

  void onTabSelected() {
    syncEndpointFromPrefs();
    if (!checkedOnce) {
      checkedOnce = true;
      checkBridge();
    }
  }

  void syncEndpointFromPrefs() {
    if (huSwitchEt == null) return;
    SharedPreferences sp = act.getSharedPreferences(PREFS, Activity.MODE_PRIVATE);
    String saved = sp.getString("hu_switch_endpoint", DEFAULT_HU_SWITCH);
    if (saved != null && saved.trim().length() > 0 && !saved.equals(huSwitchEt.getText().toString().trim())) {
      huSwitchEt.setText(saved.trim());
    }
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
      setStatus("HU IP scan cancelled.", false);
      return;
    }
    scanBtn.setText("Stop");
    setStatus("Scanning local network for Civic HU (:5289)...", false);
    activeScan = HuScanner.scan(huSwitchEt.getText().toString(), new HuScanner.Callback() {
      @Override public void onProgress(String message) {
        setStatus(message, false);
      }
      @Override public void onResult(String foundIp, String summary) {
        activeScan = null;
        scanBtn.setText("Scan IP");
        if (foundIp != null) {
          huSwitchEt.setText(foundIp + ":5289");
          savePrefs();
          if (listener != null) listener.onHuIpDiscovered(foundIp);
          UiKit.styleStatusPill(pingBadge, "ONLINE", UiKit.PASS_BG, UiKit.PASS_STROKE, UiKit.PASS_INK, UiKit.PASS_INK);
          setStatus("Found Civic HU at " + foundIp + ":5289 (" + summary + ").", false);
        } else {
          UiKit.styleStatusPill(pingBadge, "OFFLINE", UiKit.DANGER_TONAL, UiKit.DANGER_STROKE, UiKit.DANGER_INK, UiKit.DANGER_RED);
          setStatus(summary, true);
        }
      }
    });
  }

  void setModeExternal(boolean starPort) {
    selectMode(starPort, false);
  }

  boolean isStarPortMode() {
    return starPortMode;
  }

  private void selectMode(boolean starPort, boolean notify) {
    this.starPortMode = starPort;
    act.getSharedPreferences(PREFS, Activity.MODE_PRIVATE).edit()
        .putBoolean("source_starport", starPort).apply();

    boolean aaOn = !starPort;
    aaCard.setBackground(UiKit.rippleRect(
        aaOn ? UiKit.AA_TONAL : UiKit.CARD_BG,
        aaOn ? UiKit.AA_FILL : UiKit.HAIRLINE,
        UiKit.dp(act, aaOn ? 2 : 1), UiKit.dp(act, 22), 0x22FFFFFF));
    aaIconIv.setImageDrawable(UiKit.icon(act, UiKit.ICON_PHONE, aaOn ? UiKit.AA_FILL : UiKit.TEXT_MUTED, 22));
    aaTitleTv.setTextColor(aaOn ? UiKit.AA_FILL : UiKit.TEXT_MAIN);
    if (aaOn) {
      aaStateTv.setText("SELECTED");
      aaStateTv.setTextColor(UiKit.AA_FILL);
      UiKit.setLeadingIcon(aaStateTv, UiKit.ICON_CHECK, UiKit.AA_FILL, 13, 5);
    } else {
      aaStateTv.setText("TAP TO PICK");
      aaStateTv.setTextColor(UiKit.TEXT_MUTED);
      aaStateTv.setCompoundDrawables(null, null, null, null);
    }

    spCard.setBackground(UiKit.rippleRect(
        starPort ? UiKit.SP_TONAL : UiKit.CARD_BG,
        starPort ? UiKit.SP_FILL : UiKit.HAIRLINE,
        UiKit.dp(act, starPort ? 2 : 1), UiKit.dp(act, 22), 0x22FFFFFF));
    spIconIv.setImageDrawable(UiKit.icon(act, UiKit.ICON_STARPORT, starPort ? UiKit.SP_FILL : UiKit.TEXT_MUTED, 22));
    spTitleTv.setTextColor(starPort ? UiKit.SP_FILL : UiKit.TEXT_MAIN);
    if (starPort) {
      spStateTv.setText("SELECTED");
      spStateTv.setTextColor(UiKit.SP_FILL);
      UiKit.setLeadingIcon(spStateTv, UiKit.ICON_CHECK, UiKit.SP_FILL, 13, 5);
    } else {
      spStateTv.setText("TAP TO PICK");
      spStateTv.setTextColor(UiKit.TEXT_MUTED);
      spStateTv.setCompoundDrawables(null, null, null, null);
    }

    int fill = UiKit.accentFill(starPort);
    int onFill = UiKit.accentOnFill(starPort);
    int stroke = UiKit.accentStroke(starPort);
    switchBtn.setBackground(UiKit.rippleRect(fill, stroke, UiKit.dp(act, 1), UiKit.dp(act, 24), 0x33000000));
    switchBtn.setTextColor(onFill);
    UiKit.setCenteredIconLabel(switchBtn,
        starPort ? UiKit.ICON_STARPORT : UiKit.ICON_PHONE,
        onFill, 17,
        starPort ? "Switch Head Unit to StarPort" : "Switch Head Unit to Android Auto");

    if (notify && listener != null) listener.onModeChanged(starPort);
  }

  private LinearLayout makeModeCard(int iconKind, String title, String sub) {
    LinearLayout c = new LinearLayout(act);
    c.setOrientation(LinearLayout.VERTICAL);
    c.setPadding(UiKit.dp(act, 14), UiKit.dp(act, 15), UiKit.dp(act, 14), UiKit.dp(act, 14));

    LinearLayout iconRow = new LinearLayout(act);
    iconRow.setOrientation(LinearLayout.HORIZONTAL);
    iconRow.setPadding(0, 0, 0, UiKit.dp(act, 10));
    ImageView iv = new ImageView(act);
    iv.setImageDrawable(UiKit.icon(act, iconKind, UiKit.TEXT_MUTED, 22));
    iconRow.addView(iv, new LinearLayout.LayoutParams(UiKit.dp(act, 22), UiKit.dp(act, 22)));
    c.addView(iconRow);

    TextView t = UiKit.makeText(act, title, 16.5f, UiKit.TEXT_MAIN, true);
    TextView s = UiKit.makeText(act, sub, 12.5f, UiKit.TEXT_MUTED, false);
    s.setPadding(0, UiKit.dp(act, 3), 0, UiKit.dp(act, 10));
    TextView st = UiKit.makeText(act, "", 11f, UiKit.TEXT_MUTED, true);
    st.setTypeface(Typeface.MONOSPACE);
    c.addView(t);
    c.addView(s);
    c.addView(st);
    return c;
  }

  private void savePrefs() {
    String ep = huSwitchEt.getText().toString().trim();
    act.getSharedPreferences(PREFS, Activity.MODE_PRIVATE).edit()
        .putString("hu_switch_endpoint", ep)
        .putString("tune_endpoint", ep)
        .apply();
  }

  private String endpointUrl(String path) {
    String ep = huSwitchEt.getText().toString().trim();
    if (ep.isEmpty()) ep = DEFAULT_HU_SWITCH;
    if (!ep.startsWith("http://") && !ep.startsWith("https://")) ep = "http://" + ep;
    return ep + path;
  }

  private void checkBridge() {
    savePrefs();
    final String url = endpointUrl("/switch");
    setStatus("Checking Civic HU bridge at " + url + "...", false);
    new Thread(new Runnable() {
      @Override public void run() {
        final String[] r = request("GET", url, 4000);
        ui.post(new Runnable() {
          @Override public void run() {
            if ("200".equals(r[0])) {
              UiKit.styleStatusPill(pingBadge, "ONLINE", UiKit.PASS_BG, UiKit.PASS_STROKE, UiKit.PASS_INK, UiKit.PASS_INK);
              String summary = r[1].replace('\n', ' ').trim();
              setStatus("HU bridge online (" + summary + ").", false);
            } else {
              UiKit.styleStatusPill(pingBadge, "OFFLINE", UiKit.DANGER_TONAL, UiKit.DANGER_STROKE, UiKit.DANGER_INK, UiKit.DANGER_RED);
              setStatus("HU bridge unreachable (" + r[0] + "): " + r[1], true);
            }
          }
        });
      }
    }, "cc-switch-ping").start();
  }

  private void executeSwitch(final boolean toStarPort) {
    savePrefs();
    final String target = toStarPort ? "starport" : "phone";
    final String url = endpointUrl("/switch?to=" + target);
    switchBtn.setEnabled(false);
    setStatus(toStarPort
        ? "Switching HU to StarPort (dropping phone BT + starting comma)..."
        : "Switching HU to Android Auto (releasing comma BT + connecting phone)...", false);

    new Thread(new Runnable() {
      @Override public void run() {
        try {
          String[] r = request("POST", url, 45000);
          boolean ok = "200".equals(r[0]);
          postStatus(ok ? r[1] : ("Switch failed (" + r[0] + "): " + r[1]), !ok);
        } finally {
          ui.post(new Runnable() {
            @Override public void run() { switchBtn.setEnabled(true); }
          });
        }
      }
    }, "cc-source-switch").start();
  }

  private void postStatus(final String msg, final boolean err) {
    ui.post(new Runnable() {
      @Override public void run() { setStatus(msg, err); }
    });
  }

  private void setStatus(String msg, boolean err) {
    statusTv.setText(msg);
    statusTv.setTextColor(err ? UiKit.DANGER_INK : UiKit.accentFill(starPortMode));
  }

  private static String[] request(String method, String urlStr, int readTimeoutMs) {
    HttpURLConnection c = null;
    try {
      c = (HttpURLConnection) new URL(urlStr).openConnection();
      c.setRequestMethod(method);
      c.setConnectTimeout(4000);
      c.setReadTimeout(readTimeoutMs);
      if ("POST".equals(method)) {
        c.setDoOutput(true);
        c.setFixedLengthStreamingMode(0);
        c.getOutputStream().close();
      }
      int code = c.getResponseCode();
      InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
      return new String[] {String.valueOf(code), readAll(in)};
    } catch (Throwable t) {
      return new String[] {"error", String.valueOf(t.getMessage() != null ? t.getMessage() : t)};
    } finally {
      if (c != null) c.disconnect();
    }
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
