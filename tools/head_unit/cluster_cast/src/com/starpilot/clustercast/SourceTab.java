package com.starpilot.clustercast;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;

/**
 * Projection Source switcher between Phone (Android Auto) and comma (StarPort).
 * Uses the exact same comma Galaxy HTTP API (:8082) contract as waa_bridge SwitchActivity:
 *   GET  /api/auth/session      -> galaxy_session cookie
 *   POST /api/starport/control  -> {"action":"start"}
 *   POST /api/bluetooth/action  -> {"operation":"disconnect","address":"<HU_BT_MAC>"}
 */
final class SourceTab {
  interface Listener {
    void onModeChanged(boolean starPort);
  }

  private static final String PREFS = "clustercast";
  private static final int GALAXY_PORT = 8082;
  private static final String DEFAULT_TAILSCALE = "100.112.167.48";
  private static final String DEFAULT_HOTSPOT = "192.168.77.2";

  private final Activity act;
  private final Listener listener;
  private final Handler ui = new Handler(Looper.getMainLooper());

  private boolean starPortMode;
  private LinearLayout aaCard, spCard;
  private TextView aaStateTv, spStateTv, aaTitleTv, spTitleTv;
  private EditText commaIpEt, huBtEt;
  private TextView statusTv, pingBadge;
  private Button switchBtn;

  SourceTab(Activity act, Listener listener) {
    this.act = act;
    this.listener = listener;
  }

  View build() {
    SharedPreferences sp = act.getSharedPreferences(PREFS, Activity.MODE_PRIVATE);
    starPortMode = sp.getBoolean("source_starport", false);
    String savedIp = sp.getString("comma_ip", DEFAULT_TAILSCALE);
    String savedHuBt = sp.getString("hu_bt_mac", "");

    LinearLayout root = new LinearLayout(act);
    root.setOrientation(LinearLayout.VERTICAL);

    // Side-by-side expressive source picker cards
    LinearLayout pair = new LinearLayout(act);
    pair.setOrientation(LinearLayout.HORIZONTAL);
    LinearLayout.LayoutParams pairLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    pairLp.setMargins(0, 0, 0, UiKit.dp(act, 12));

    aaCard = makeModeCard("Android Auto", "Wireless Phone · Cielo", false);
    aaTitleTv = (TextView) aaCard.getChildAt(0);
    aaStateTv = (TextView) aaCard.getChildAt(2);
    aaCard.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { selectMode(false, true); }
    });
    pair.addView(aaCard, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    spCard = makeModeCard("StarPort", "comma Projection · HUD", true);
    spTitleTv = (TextView) spCard.getChildAt(0);
    spStateTv = (TextView) spCard.getChildAt(2);
    spCard.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { selectMode(true, true); }
    });
    LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    spLp.setMargins(UiKit.dp(act, 10), 0, 0, 0);
    pair.addView(spCard, spLp);
    root.addView(pair, pairLp);

    // Primary switch action CTA
    switchBtn = UiKit.makeButton(act, "", UiKit.AA_FILL, UiKit.AA_STROKE, UiKit.AA_ON_FILL, 24);
    switchBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { executeSwitch(starPortMode); }
    });
    LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    sbLp.setMargins(0, 0, 0, UiKit.dp(act, 12));
    root.addView(switchBtn, sbLp);

    // Comma endpoint card
    LinearLayout cfg = UiKit.makeCard(act, 24, UiKit.CARD_BG, UiKit.HAIRLINE);
    LinearLayout cfgHead = new LinearLayout(act);
    cfgHead.setOrientation(LinearLayout.HORIZONTAL);
    cfgHead.setGravity(Gravity.CENTER_VERTICAL);
    cfgHead.addView(UiKit.makeText(act, "comma Galaxy API (:8082)", 15, UiKit.TEXT_MAIN, true),
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    pingBadge = UiKit.makeBadge(act, "Unchecked", UiKit.FIELD_BG, UiKit.HAIRLINE, UiKit.TEXT_MUTED);
    cfgHead.addView(pingBadge);
    cfg.addView(cfgHead);

    TextView ipLbl = UiKit.makeText(act, "comma IP Address", 12, UiKit.TEXT_MUTED, false);
    ipLbl.setPadding(0, UiKit.dp(act, 10), 0, UiKit.dp(act, 5));
    cfg.addView(ipLbl);

    LinearLayout ipRow = new LinearLayout(act);
    ipRow.setOrientation(LinearLayout.HORIZONTAL);
    ipRow.setGravity(Gravity.CENTER_VERTICAL);
    commaIpEt = UiKit.makeField(act, savedIp, DEFAULT_TAILSCALE);
    ipRow.addView(commaIpEt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    Button pingBtn = UiKit.makeButton(act, "Check", UiKit.STONE_TONAL, UiKit.HAIRLINE, UiKit.STONE_INK, 18);
    pingBtn.setPadding(UiKit.dp(act, 16), UiKit.dp(act, 11), UiKit.dp(act, 16), UiKit.dp(act, 11));
    pingBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { checkComma(); }
    });
    LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    pbLp.setMargins(UiKit.dp(act, 8), 0, 0, 0);
    ipRow.addView(pingBtn, pbLp);
    cfg.addView(ipRow);

    LinearLayout quickRow = new LinearLayout(act);
    quickRow.setOrientation(LinearLayout.HORIZONTAL);
    quickRow.setPadding(0, UiKit.dp(act, 8), 0, 0);
    TextView qTail = UiKit.makeChip(act, "Tailscale · " + DEFAULT_TAILSCALE);
    qTail.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { commaIpEt.setText(DEFAULT_TAILSCALE); savePrefs(); }
    });
    quickRow.addView(qTail);

    TextView qHot = UiKit.makeChip(act, "Hotspot · " + DEFAULT_HOTSPOT);
    qHot.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { commaIpEt.setText(DEFAULT_HOTSPOT); savePrefs(); }
    });
    LinearLayout.LayoutParams qhLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    qhLp.setMargins(UiKit.dp(act, 8), 0, 0, 0);
    quickRow.addView(qHot, qhLp);
    cfg.addView(quickRow);

    TextView btLbl = UiKit.makeText(act, "Civic HU Bluetooth MAC (optional, for AA handoff)", 12, UiKit.TEXT_MUTED, false);
    btLbl.setPadding(0, UiKit.dp(act, 12), 0, UiKit.dp(act, 5));
    cfg.addView(btLbl);
    huBtEt = UiKit.makeField(act, savedHuBt, "AA:BB:CC:DD:EE:FF");
    cfg.addView(huBtEt);

    root.addView(cfg);

    // Status card
    LinearLayout stCard = UiKit.makeCard(act, 20, UiKit.CARD_ELEV, UiKit.HAIRLINE);
    statusTv = UiKit.makeText(act,
        "Pick Android Auto or StarPort, then tap the switch button above. HFP reconnect runs locally on the Civic HU via AA Source.",
        12, UiKit.TEXT_MUTED, false);
    stCard.addView(statusTv);
    root.addView(stCard);

    selectMode(starPortMode, false);
    return root;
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

    // Update AA card
    boolean aaOn = !starPort;
    aaCard.setBackground(UiKit.rippleRect(
        aaOn ? UiKit.AA_TONAL : UiKit.CARD_BG,
        aaOn ? UiKit.AA_FILL : UiKit.HAIRLINE,
        UiKit.dp(act, aaOn ? 2 : 1), UiKit.dp(act, 24), 0x22FFFFFF));
    aaTitleTv.setTextColor(aaOn ? UiKit.AA_FILL : UiKit.TEXT_MAIN);
    aaStateTv.setText(aaOn ? "SELECTED" : "TAP TO PICK");
    aaStateTv.setTextColor(aaOn ? UiKit.AA_FILL : UiKit.TEXT_MUTED);

    // Update StarPort card
    spCard.setBackground(UiKit.rippleRect(
        starPort ? UiKit.SP_TONAL : UiKit.CARD_BG,
        starPort ? UiKit.SP_FILL : UiKit.HAIRLINE,
        UiKit.dp(act, starPort ? 2 : 1), UiKit.dp(act, 24), 0x22FFFFFF));
    spTitleTv.setTextColor(starPort ? UiKit.SP_FILL : UiKit.TEXT_MAIN);
    spStateTv.setText(starPort ? "SELECTED" : "TAP TO PICK");
    spStateTv.setTextColor(starPort ? UiKit.SP_FILL : UiKit.TEXT_MUTED);

    // Update CTA button
    int fill = UiKit.accentFill(starPort);
    int onFill = UiKit.accentOnFill(starPort);
    int stroke = UiKit.accentStroke(starPort);
    switchBtn.setBackground(UiKit.rippleRect(fill, stroke, UiKit.dp(act, 1), UiKit.dp(act, 26), 0x33000000));
    switchBtn.setTextColor(onFill);
    switchBtn.setText(starPort ? "Switch Head Unit to StarPort" : "Switch Head Unit to Android Auto");

    if (notify && listener != null) listener.onModeChanged(starPort);
  }

  private LinearLayout makeModeCard(String title, String sub, boolean isSp) {
    LinearLayout c = new LinearLayout(act);
    c.setOrientation(LinearLayout.VERTICAL);
    c.setPadding(UiKit.dp(act, 14), UiKit.dp(act, 16), UiKit.dp(act, 14), UiKit.dp(act, 14));
    TextView t = UiKit.makeText(act, title, 16, UiKit.TEXT_MAIN, true);
    TextView s = UiKit.makeText(act, sub, 11, UiKit.TEXT_MUTED, false);
    s.setPadding(0, UiKit.dp(act, 3), 0, UiKit.dp(act, 10));
    TextView st = UiKit.makeText(act, "", 10, UiKit.TEXT_MUTED, true);
    st.setTypeface(Typeface.MONOSPACE);
    c.addView(t);
    c.addView(s);
    c.addView(st);
    return c;
  }

  private void savePrefs() {
    act.getSharedPreferences(PREFS, Activity.MODE_PRIVATE).edit()
        .putString("comma_ip", commaIpEt.getText().toString().trim())
        .putString("hu_bt_mac", huBtEt.getText().toString().trim())
        .apply();
  }

  private void checkComma() {
    savePrefs();
    final String ip = commaIpEt.getText().toString().trim();
    if (ip.isEmpty()) { setStatus("Enter comma IP first.", true); return; }
    setStatus("Checking comma at " + ip + ":" + GALAXY_PORT + "...", false);
    new Thread(new Runnable() {
      @Override public void run() {
        final String cookie = session(ip);
        ui.post(new Runnable() {
          @Override public void run() {
            if (cookie != null) {
              pingBadge.setText("ONLINE");
              pingBadge.setBackground(UiKit.strokedRect(UiKit.AA_TONAL, UiKit.AA_STROKE, UiKit.dp(act, 1), UiKit.dp(act, 999)));
              pingBadge.setTextColor(UiKit.AA_FILL);
              setStatus("comma reachable on port " + GALAXY_PORT + " (session ok).", false);
            } else {
              pingBadge.setText("OFFLINE");
              pingBadge.setBackground(UiKit.strokedRect(UiKit.DANGER_TONAL, 0, 0, UiKit.dp(act, 999)));
              pingBadge.setTextColor(UiKit.DANGER_INK);
              setStatus("comma not reachable at " + ip + ":" + GALAXY_PORT + ".", true);
            }
          }
        });
      }
    }, "cc-comma-ping").start();
  }

  private void executeSwitch(final boolean toStarPort) {
    savePrefs();
    final String ip = commaIpEt.getText().toString().trim();
    final String huMac = huBtEt.getText().toString().trim().toUpperCase(Locale.US);
    if (ip.isEmpty()) { setStatus("Enter comma IP first.", true); return; }
    switchBtn.setEnabled(false);
    setStatus(toStarPort
        ? "Asking comma to start StarPort..."
        : "Asking comma to release Bluetooth for Android Auto...", false);

    new Thread(new Runnable() {
      @Override public void run() {
        try {
          String cookie = session(ip);
          if (cookie == null) {
            postStatus("comma session failed (" + ip + ":" + GALAXY_PORT + ").", true);
            return;
          }
          if (toStarPort) {
            String[] r = post(ip, "/api/starport/control", cookie, "{\"action\":\"start\"}");
            if ("200".equals(r[0])) {
              postStatus("StarPort started on comma. If your phone still holds BT, drop it from AA Source on the HU.", false);
            } else {
              postStatus("comma refused StarPort (" + r[0] + "): " + r[1], true);
            }
          } else {
            if (!huMac.matches("[0-9A-F]{2}(:[0-9A-F]{2}){5}")) {
              postStatus("Enter Civic HU BT MAC (AA:BB:CC:DD:EE:FF) so comma can release BT, or switch from AA Source on the HU.", true);
              return;
            }
            String[] r = post(ip, "/api/bluetooth/action", cookie,
                "{\"operation\":\"disconnect\",\"address\":\"" + huMac + "\"}");
            if ("200".equals(r[0])) {
              postStatus("comma disconnected BT from HU. Phone Android Auto can connect now.", false);
            } else {
              postStatus("comma refused disconnect (" + r[0] + "): " + r[1], true);
            }
          }
        } catch (Throwable t) {
          postStatus("Switch failed: " + t.getMessage(), true);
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
    c.setReadTimeout(12000);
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
