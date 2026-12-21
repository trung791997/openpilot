package com.starpilot.clustercast;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Built-in AMOLED true-black feature guide explaining how each ClusterCast capability works.
 */
final class HelpDialog {
  static void show(Activity act, boolean starPortMode) {
    final Dialog dlg = new Dialog(act, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen);
    dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);

    int accent = UiKit.accentFill(starPortMode);
    int onAccent = UiKit.accentOnFill(starPortMode);
    int tonal = UiKit.accentTonal(starPortMode);
    int stroke = UiKit.accentStroke(starPortMode);

    LinearLayout shell = new LinearLayout(act);
    shell.setOrientation(LinearLayout.VERTICAL);
    shell.setBackgroundColor(UiKit.BG_CANVAS);
    shell.setFitsSystemWindows(true);

    // Top bar
    LinearLayout topBar = new LinearLayout(act);
    topBar.setOrientation(LinearLayout.HORIZONTAL);
    topBar.setGravity(Gravity.CENTER_VERTICAL);
    topBar.setPadding(UiKit.dp(act, 18), UiKit.dp(act, 18), UiKit.dp(act, 18), UiKit.dp(act, 12));

    LinearLayout titleCol = new LinearLayout(act);
    titleCol.setOrientation(LinearLayout.VERTICAL);
    titleCol.addView(UiKit.makeText(act, "How ClusterCast Works", 24, UiKit.TEXT_MAIN, true));
    titleCol.addView(UiKit.makeText(act, "2019 Civic · Feature Guide", 13.5f, UiKit.TEXT_MUTED, false));
    topBar.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    TextView closePill = UiKit.makeBadge(act, "Close", UiKit.FIELD_BG, UiKit.HAIRLINE, UiKit.TEXT_MAIN);
    closePill.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { dlg.dismiss(); }
    });
    topBar.addView(closePill);
    shell.addView(topBar);

    ScrollView sv = new ScrollView(act);
    sv.setFillViewport(true);
    LinearLayout body = new LinearLayout(act);
    body.setOrientation(LinearLayout.VERTICAL);
    body.setPadding(UiKit.dp(act, 16), UiKit.dp(act, 4), UiKit.dp(act, 16), UiKit.dp(act, 28));

    addSection(act, body, "Cluster Display & AA Climate UI", "Port 5289 /cluster", accent, tonal, stroke,
        "Switches what renders on your 2019 Civic instrument cluster strip and how the climate overlay behaves over Android Auto, live from your phone.",
        "• Map: aaroad's full turn-by-turn navigation & road map on the cluster.\n"
            + "• Cielo: 3rd cluster display — split Turn-by-Turn + Now Playing card with directional skip slide, live climate badge, and a 2.5s steering-wheel volume bar.\n"
            + "• Cast: live H.264 stream from ClusterCast (Screen Cast or Shizuku VirtualDisplay).\n"
            + "• Stock: hides all custom cluster overlays to show Honda's factory cluster.\n"
            + "• AA Climate (Bubbles / Bar / Off): Bubbles stays transparent & click-through until temp, fan, A/C, or volume changes, then pops compact pills for ~3.2s; Bar keeps the 42px Cielo strip pinned; Off hides it.\n"
            + "• HU Health: pings :5289/health to check AP, AA TCP, cluster/bar modes, DPI tune, and climate/stream sockets.");

    addSection(act, body, "Civic Cluster Strip · Screen Cast", "Port 5290", accent, tonal, stroke,
        "Mirrors your phone screen (or a single chosen app via Android's screen-capture picker) directly to the 576×192 Civic instrument cluster strip.",
        "• Crop Y% slides the horizontal 3:1 capture window up or down so you can frame a map banner, video, or widget.\n"
            + "• Hardware-encodes zero-copy H.264 and streams TCP frames to aaroad's ClusterStreamRelay on the head unit.\n"
            + "• Needs your phone screen awake while mirroring. Tap the red Stop button anytime to end the stream.");

    addSection(act, body, "Screen-Off Cast · Shizuku", "VirtualDisplay", accent, tonal, stroke,
        "Runs an app or video on a hidden off-screen VirtualDisplay so you can lock your phone (or use other apps) while the Civic cluster keeps playing.",
        "• Pick any installed app and tap Start Virtual Display App, or paste a link (or Share → Cast to Cluster from YouTube / Stremio) and tap Cast URL.\n"
            + "• If a VirtualDisplay is already live, casting a new URL reuses it seamlessly without dropping the H.264 feed.\n"
            + "• Live badge inside the card shows Shizuku state: DISPLAY #<id> LIVE (active), SHIZUKU READY, NEEDS PERM, or SHIZUKU OFF.");

    addSection(act, body, "Head Unit Target", "Collapsed Bar", accent, tonal, stroke,
        "Controls where H.264 cluster frames go and how aggressively they are encoded. Tap the summary bar to expand or collapse.",
        "• HU IP / Port: defaults to 192.168.77.1:5290 on the Civic HU hotspot (or enter a Tailscale IP).\n"
            + "• FPS (1–60): target frame rate for the hardware H.264 encoder.\n"
            + "• Quality (30–95): scales encoder bitrate (~0.8 Mbps at 30 up to ~3.4 Mbps at 95).");

    addSection(act, body, "AA DPI · Cielo Layout Scale", "Port 5289 /tune", accent, tonal, stroke,
        "Overrides the DPI reported to Android Auto on the 800×480 Civic screen (above the 42px OEM Cielo climate bar) via waa_bridge.",
        "• ≤ 120 DPI (e.g. 110): unlocks Android Auto's vertical Left Rail + extra turn-by-turn card space.\n"
            + "• 121–145 DPI: switches to a tighter Compact bottom dock.\n"
            + "• 160 DPI (Stock): standard Honda bottom dock layout.\n"
            + "• Pull reads the current HU config; Apply to HU saves it on the HU and takes effect on the next Android Auto session (startGAL).");

    addSection(act, body, "Source Switch · AA ↔ StarPort", "Port 5289 /switch", accent, tonal, stroke,
        "One-tap atomic handoff between wireless Android Auto (your phone) and StarPort (comma projection) handled on the Civic HU by waa_bridge.",
        "• Android Auto: releases comma Bluetooth and reconnects your phone's HFP/A2DP to the Civic HU.\n"
            + "• StarPort: drops phone Bluetooth on the HU and starts comma StarPort via the comma Galaxy API (:8082).\n"
            + "• The top hero pill switches the app accent (Teal for AA, Amber for StarPort) and jumps to Source so you can trigger the handoff.");

    Button doneBtn = UiKit.makeButton(act, "Got it", accent, stroke, onAccent, 24);
    doneBtn.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { dlg.dismiss(); }
    });
    LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    dLp.setMargins(0, UiKit.dp(act, 6), 0, 0);
    body.addView(doneBtn, dLp);

    sv.addView(body);
    shell.addView(sv, new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

    dlg.setContentView(shell);
    Window w = dlg.getWindow();
    if (w != null) {
      w.setBackgroundDrawable(new ColorDrawable(UiKit.BG_CANVAS));
      w.setStatusBarColor(UiKit.BG_CANVAS);
      w.setNavigationBarColor(UiKit.BG_CANVAS);
    }
    dlg.show();
  }

  private static void addSection(Activity act, LinearLayout parent, String title, String tag,
      int accent, int tonal, int stroke, String lead, String bullets) {
    LinearLayout card = UiKit.makeCard(act, 22, UiKit.CARD_BG, UiKit.HAIRLINE);

    LinearLayout head = new LinearLayout(act);
    head.setOrientation(LinearLayout.HORIZONTAL);
    head.setGravity(Gravity.CENTER_VERTICAL);
    head.addView(UiKit.makeText(act, title, 16.5f, UiKit.TEXT_MAIN, true),
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    head.addView(UiKit.makeBadge(act, tag, tonal, stroke, accent));
    card.addView(head);

    TextView leadTv = UiKit.makeText(act, lead, 14.5f, UiKit.TEXT_MAIN, false);
    leadTv.setPadding(0, UiKit.dp(act, 10), 0, UiKit.dp(act, 8));
    leadTv.setLineSpacing(UiKit.dp(act, 3), 1f);
    card.addView(leadTv);

    TextView bTv = UiKit.makeText(act, bullets, 13.5f, UiKit.TEXT_BODY, false);
    bTv.setLineSpacing(UiKit.dp(act, 5), 1f);
    card.addView(bTv);

    parent.addView(card);
  }

  private HelpDialog() {}
}
