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
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Projection Source switcher between Phone (Android Auto) and comma (StarPort).
 * Talks to waa_bridge's HU HTTP switch endpoint (default 192.168.77.1:5289) so
 * both the Civic HU Bluetooth HFP/A2DP handoff and the comma Galaxy API (:8082)
 * run in one atomic sequence on the head unit:
 *   GET  /switch              -> status (kill, phone, comma_ip, busy)
 *   POST /switch?to=phone     -> comma BT disconnect + HU HFP connect
 *   POST /switch?to=starport  -> HU BT drop + comma StarPort start
 */
final class SourceTab {
  interface Listener {
    void onModeChanged(boolean starPort);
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
  private TextView aaStateTv, spStateTv, aaTitleTv, spTitleTv;
  private EditText huSwitchEt;
  private TextView statusTv, pingBadge;
  private Button switchBtn;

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

    // Side-by-side expressive source picker cards
    LinearLayout pair = new LinearLayout(act);
    pair.setOrientation(LinearLayout.HORIZONTAL);
    LinearLayout.LayoutParams pairLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    pairLp.setMargins(0, 0, 0, UiKit.dp(act, 12));

    aaCard = makeModeCard("Android Auto", "Wireless Phone · Cielo");
    aaTitleTv = (TextView) aaCard.getChildAt(0);
    aaStateTv = (TextView) aaCard.getChildAt(2);
    aaCard.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { selectMode(false, true); }
    });
    pair.addView(aaCard, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    spCard = makeModeCard("StarPort", "comma Projection · HUD");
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

    // Civic HU waa_bridge endpoint card
    LinearLayout cfg = UiKit.makeCard(act, 24, UiKit.CARD_BG, UiKit.HAIRLINE);
    LinearLayout cfgHead = new LinearLayout(act);
    cfgHead.setOrientation(LinearLayout.HORIZONTAL);
    cfgHead.setGravity(Gravity.CENTER_VERTICAL);
    cfgHead.addView(UiKit.makeText(act, "Civic HU Switch Bridge (:5289)", 16.5f, UiKit.TEXT_MAIN, true),
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    pingBadge = UiKit.makeBadge(act, "Unchecked", UiKit.FIELD_BG, UiKit.HAIRLINE, UiKit.TEXT_MUTED);
    cfgHead.addView(pingBadge);
    cfg.addView(cfgHead);

    TextView epLbl = UiKit.makeText(act, "Head Unit Switch Endpoint (host:port)", 13.5f, UiKit.TEXT_MUTED, false);
    epLbl.setPadding(0, UiKit.dp(act, 10), 0, UiKit.dp(act, 5));
    cfg.addView(epLbl);

    LinearLayout ipRow = new LinearLayout(act);
    ipRow.setOrientation(LinearLayout.HORIZONTAL);
    ipRow.setGravity(Gravity.CENTER_VERTICAL);
    huSwitchEt = UiKit.makeField(act, savedEndpoint, DEFAULT_HU_SWITCH);
    huSwitchEt.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
    ipRow.addView(huSwitchEt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    Button pingBtn = UiKit.makeButton(act, "Check", UiKit.STONE_TONAL, UiKit.HAIRLINE, UiKit.STONE_INK, 18);
    pingBtn.setPadding(UiKit.dp(act, 16), UiKit.dp(act, 11), UiKit.dp(act, 16), UiKit.dp(act, 11));
    pingBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { checkBridge(); }
    });
    LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    pbLp.setMargins(UiKit.dp(act, 8), 0, 0, 0);
    ipRow.addView(pingBtn, pbLp);
    cfg.addView(ipRow);

    LinearLayout quickRow = new LinearLayout(act);
    quickRow.setOrientation(LinearLayout.HORIZONTAL);
    quickRow.setPadding(0, UiKit.dp(act, 8), 0, 0);
    TextView qHu = UiKit.makeChip(act, "Civic HU · 192.168.77.1");
    qHu.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f);
    qHu.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { huSwitchEt.setText(DEFAULT_HU_SWITCH); savePrefs(); }
    });
    quickRow.addView(qHu, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f));

    TextView qDhu = UiKit.makeChip(act, "Mac DHU · 10.0.2.2");
    qDhu.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f);
    qDhu.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { huSwitchEt.setText(DHU_SWITCH); savePrefs(); }
    });
    LinearLayout.LayoutParams qhLp = new LinearLayout.LayoutParams(
        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    qhLp.setMargins(UiKit.dp(act, 8), 0, 0, 0);
    quickRow.addView(qDhu, qhLp);
    cfg.addView(quickRow);

    root.addView(cfg);

    // Status card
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
    if (huSwitchEt != null) {
      SharedPreferences sp = act.getSharedPreferences(PREFS, Activity.MODE_PRIVATE);
      String saved = sp.getString("hu_switch_endpoint", DEFAULT_HU_SWITCH);
      if (saved != null && saved.trim().length() > 0 && !saved.equals(huSwitchEt.getText().toString().trim())) {
        huSwitchEt.setText(saved.trim());
      }
    }
    if (!checkedOnce) {
      checkedOnce = true;
      checkBridge();
    }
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
        UiKit.dp(act, aaOn ? 2 : 1), UiKit.dp(act, 24), 0x22FFFFFF));
    aaTitleTv.setTextColor(aaOn ? UiKit.AA_FILL : UiKit.TEXT_MAIN);
    aaStateTv.setText(aaOn ? "SELECTED" : "TAP TO PICK");
    aaStateTv.setTextColor(aaOn ? UiKit.AA_FILL : UiKit.TEXT_MUTED);

    spCard.setBackground(UiKit.rippleRect(
        starPort ? UiKit.SP_TONAL : UiKit.CARD_BG,
        starPort ? UiKit.SP_FILL : UiKit.HAIRLINE,
        UiKit.dp(act, starPort ? 2 : 1), UiKit.dp(act, 24), 0x22FFFFFF));
    spTitleTv.setTextColor(starPort ? UiKit.SP_FILL : UiKit.TEXT_MAIN);
    spStateTv.setText(starPort ? "SELECTED" : "TAP TO PICK");
    spStateTv.setTextColor(starPort ? UiKit.SP_FILL : UiKit.TEXT_MUTED);

    int fill = UiKit.accentFill(starPort);
    int onFill = UiKit.accentOnFill(starPort);
    int stroke = UiKit.accentStroke(starPort);
    switchBtn.setBackground(UiKit.rippleRect(fill, stroke, UiKit.dp(act, 1), UiKit.dp(act, 26), 0x33000000));
    switchBtn.setTextColor(onFill);
    switchBtn.setText(starPort ? "Switch Head Unit to StarPort" : "Switch Head Unit to Android Auto");

    if (notify && listener != null) listener.onModeChanged(starPort);
  }

  private LinearLayout makeModeCard(String title, String sub) {
    LinearLayout c = new LinearLayout(act);
    c.setOrientation(LinearLayout.VERTICAL);
    c.setPadding(UiKit.dp(act, 14), UiKit.dp(act, 16), UiKit.dp(act, 14), UiKit.dp(act, 14));
    TextView t = UiKit.makeText(act, title, 17.5f, UiKit.TEXT_MAIN, true);
    TextView s = UiKit.makeText(act, sub, 13f, UiKit.TEXT_MUTED, false);
    s.setPadding(0, UiKit.dp(act, 4), 0, UiKit.dp(act, 10));
    TextView st = UiKit.makeText(act, "", 11.5f, UiKit.TEXT_MUTED, true);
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
              pingBadge.setText("ONLINE");
              pingBadge.setBackground(UiKit.strokedRect(UiKit.AA_TONAL, UiKit.AA_STROKE, UiKit.dp(act, 1), UiKit.dp(act, 999)));
              pingBadge.setTextColor(UiKit.AA_FILL);
              String summary = r[1].replace('\n', ' ').trim();
              setStatus("HU bridge online (" + summary + ").", false);
            } else {
              pingBadge.setText("OFFLINE");
              pingBadge.setBackground(UiKit.strokedRect(UiKit.DANGER_TONAL, 0, 0, UiKit.dp(act, 999)));
              pingBadge.setTextColor(UiKit.DANGER_INK);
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
