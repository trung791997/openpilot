package com.starpilot.waabridge;

import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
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

  private TextView status;
  private Button phoneBtn;
  private Button starBtn;
  private final Handler ui = new Handler(Looper.getMainLooper());
  private static final AtomicBoolean busy = new AtomicBoolean();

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
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackgroundColor(Color.BLACK);
    root.setPadding(24, 24, 24, 24);
    status = new TextView(this);
    status.setTextSize(24);
    status.setTextColor(Color.WHITE);
    status.setGravity(Gravity.CENTER);
    phoneBtn = bigButton("Phone");
    starBtn = bigButton("StarPort");
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
    lp.setMargins(0, 0, 0, 24);
    root.addView(phoneBtn, lp);
    root.addView(starBtn, lp);
    root.addView(status, new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    setContentView(root);
    phoneBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { start(true); }
    });
    starBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { start(false); }
    });
  }

  @Override
  protected void onResume() {
    super.onResume();
    boolean off = new File(KILL_FILE).exists();
    phoneBtn.setEnabled(!off);
    starBtn.setEnabled(!off);
    if (off) status.setText("Switching is switched off (waa_no_switch file present).");
    else if (phoneAddr(this) == null) status.setText("Connect your phone once from the HU menu first.");
    else status.setText("Pick a source.");
  }

  private Button bigButton(String t) {
    Button x = new Button(this);
    x.setText(t);
    x.setTextSize(40);
    return x;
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
