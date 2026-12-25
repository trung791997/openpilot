package com.starpilot.dolbycielo;

import android.app.Activity;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Dolby Cielo v3.0 — Civic Cockpit OLED Audio Studio (UI/UX Pro Max Redesign):
 *   0 = AI Studio  (Tiny AI Audio Director 4.4 KB MLP + Live 3-Ch Telemetry + Quick Genre Profiles
 *                   + Spacious Dynamic Punch & Psychoacoustic Virtual Sub-Bass + 4-Stage Chain)
 *   1 = Flat EQ    (MY16ADA Flat EQ base + sub-CPU ACK + Seat/Headroom + Full-Height 10-Band EQ)
 *   2 = Surround   (Off / Dolby Atmos DAX1 / DTS Neural Surround layered cleanly over Flat EQ)
 *   3 = HF Restore (Unified Off / Sony DSEE HX 1x / Clean-Room Rust HF with AI Auto + manual tiers)
 * Tuned for 800x480 automotive cockpit touch ergonomics (API 17+) with portrait fallback.
 */
public final class MainActivity extends Activity
        implements DolbyBridge.Listener, FlatEqBridge.AckListener {
    private static final int TAB_AI_STUDIO = 0;
    private static final int TAB_FLAT_EQ = 1;
    private static final int TAB_SURROUND = 2;
    private static final int TAB_HF_RESTORE = 3;
    private static final int TAB_COUNT = 4;

    private static final String STATE_ACTIVE_TAB = "active_tab";

    private static final int TAG_ICON = 0x7F010001;
    private static final int TAG_PRIMARY = 0x7F010002;
    private static final int TAG_SECONDARY = 0x7F010003;
    private static final int TAG_BADGE = 0x7F010004;

    // Semantic Civic Cockpit OLED Tokens (UI/UX Pro Max Dark Mode OLED + Warm Amber AI Accent)
    private static final int COL_BG = 0xFF070A0F;
    private static final int COL_CARD = 0xFF10151E;
    private static final int COL_WELL = 0xFF171E2B;
    private static final int COL_WELL_PRESS = 0xFF232E42;
    private static final int COL_EDGE = 0xFF243044;
    private static final int COL_EDGE_HI = 0xFF3A4B66;
    private static final int COL_TEXT = 0xFFF4F7FB;       // >15:1 on COL_CARD
    private static final int COL_BODY = 0xFFD5DFEB;       // >12:1 on COL_CARD
    private static final int COL_MUTED = 0xFF9FB0C4;      // >7.5:1 on COL_CARD
    private static final int COL_DISABLED = 0xFF64748B;

    private static final int COL_AA = 0xFF5EEAD4;
    private static final int COL_AA_PRESS = 0xFF3CD4BE;
    private static final int COL_AA_INK = 0xFF041B1E;
    private static final int COL_AA_TONAL = 0xFF0C2E33;
    private static final int COL_AA_STROKE = 0xFF226973;

    // Warm Amber/Orange Accent for Tiny AI Audio Director (WCAG AA+ on #070A0F / #10151E)
    private static final int COL_AI = 0xFFF97316;
    private static final int COL_AI_PRESS = 0xFFEA580C;
    private static final int COL_AI_FG = 0xFFFDBA74;
    private static final int COL_AI_INK = 0xFF0F172A;
    private static final int COL_AI_TONAL = 0xFF2A180A;
    private static final int COL_AI_STROKE = 0xFF9A3412;

    private static final int COL_PASS_BG = 0xFF0D2E22;
    private static final int COL_PASS_STROKE = 0xFF1F6A4D;
    private static final int COL_PASS_FG = 0xFF34D399;

    private static final int COL_WARN_BG = 0xFF2D210B;
    private static final int COL_WARN_STROKE = 0xFF704F18;
    private static final int COL_WARN_FG = 0xFFFBBF24;

    private static final int[] PROFILE_ICONS = {
            CieloIcons.MOVIE, CieloIcons.MUSIC, CieloIcons.GAME,
            CieloIcons.VOICE, CieloIcons.CUSTOM, CieloIcons.CUSTOM
    };
    private static final int[] TAB_ICONS = {
            CieloIcons.AI_DIRECTOR, CieloIcons.FLAT_EQ, CieloIcons.SURROUND, CieloIcons.DSEE
    };
    private static final String[] TAB_NAMES = {"AI Studio", "Flat EQ", "Surround", "HF Restore"};
    private static final String[] RUST_HR_LABELS = {"0 dB", "-2 dB", "-3 dB"};

    private DolbyBridge dolby;
    private CivicDspBridge rustDsp;
    private FlatEqBridge flatEq;
    private DolbyBridge.ChainStatus chainStatus;

    private float density;
    private boolean isLandscape;
    private boolean resumed;
    private boolean flatEqCtlInstalled;
    private String flatEqFeedback = "MY16ADA Mode 6 · Neutral Reference";
    private FlatEqBridge.AckInfo flatEqAck;
    private boolean waitingForFlatEqAck;
    private int lastStreamTelemetry;
    private boolean telemetryRunning;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private int activeTab = TAB_AI_STUDIO;
    private String lastUiKey = "";

    private final Runnable flatEqTimeoutRunnable = new Runnable() {
        @Override public void run() {
            if (!waitingForFlatEqAck) return;
            waitingForFlatEqAck = false;
            flatEqFeedback = "No ACK from MY16ADA sub-CPU (timeout) · Tap Apply to retry";
            lastUiKey = "";
            refreshUi();
        }
    };

    private final Runnable telemetryPoller = new Runnable() {
        @Override public void run() {
            if (!telemetryRunning) return;
            if (!resumed || rustDsp == null || !rustDsp.isLive()
                    || (!rustDsp.state.isAnyHfAutoActive() && !rustDsp.state.aiDirectorAuto)
                    || (activeTab != TAB_AI_STUDIO && activeTab != TAB_HF_RESTORE)) {
                telemetryRunning = false;
                return;
            }
            int tel = rustDsp.getStreamTelemetry();
            if (tel != lastStreamTelemetry) {
                lastStreamTelemetry = tel;
                updateStreamBadges(rustDsp.state);
            }
            uiHandler.postDelayed(this, 500);
        }
    };

    // Header
    private final LinearLayout[] tabBtns = new LinearLayout[TAB_COUNT];
    private final ImageView[] tabIcons = new ImageView[TAB_COUNT];
    private final TextView[] tabLabels = new TextView[TAB_COUNT];
    private TextView engineBadge;
    private LinearLayout powerBtn;
    private ImageView powerIcon;
    private TextView powerLabel;
    private final View[] tabBodies = new View[TAB_COUNT];

    // Tab 0: AI Studio (Tiny AI Audio Director + Quick Genre Profiles + Punch + Virtual Sub-Bass + 4-Stage Chain)
    private TextView aiModePill, aiStreamBanner, aiAutoToggleBtn;
    private AiMeterView aiMeterView;
    private final LinearLayout[] quickProfileTiles = new LinearLayout[4];
    private final TextView[] quickProfileTitles = new TextView[4];
    private final TextView[] quickProfileSubs = new TextView[4];
    private final TextView[] quickProfileBadges = new TextView[4];
    private TextView punchValBadge, subBassValBadge;
    private final TextView[] punchBtns = new TextView[4];
    private final TextView[] virtualBassBtns = new TextView[4];
    private final TextView[] chainPills = new TextView[4];

    // Tab 1: Flat EQ Base
    private TextView flatEqStatusPill, flatEqApplyBtn, flatEqAutoBtn, flatEqSubText;
    private final TextView[] seatBtns = new TextView[3];
    private TextView seatDelayLabel;
    private final TextView[] hrBtns = new TextView[3];
    private TextView flatEqToggleBtn, flatEqMinusBtn, flatEqPlusBtn, flatEqZeroBtn, flatEqResetBtn;
    private CieloEqView flatEqView;

    // Tab 2: Surround System (Off / Dolby Atmos / DTS Neural Surround)
    private final TextView[] surroundModeBtns = new TextView[3];
    private View surroundOffPane, surroundDolbyPane, surroundDtsPane;
    // Dolby Atmos controls
    private final LinearLayout[] profileTiles = new LinearLayout[DolbyState.PROFILE_COUNT];
    private final ImageView[] profileIcons = new ImageView[DolbyState.PROFILE_COUNT];
    private final TextView[] profileLabels = new TextView[DolbyState.PROFILE_COUNT];
    private final TextView[] ieqBtns = new TextView[4];
    private TextView dolbyGeqBtn, dolbyMinusBtn, dolbyPlusBtn, dolbyFlatBtn, dolbyResetBtn;
    private CieloEqView dolbyEqView;
    private LinearLayout dSurCard, dDlgCard, dLvlCard;
    private ImageView dSurIcon, dDlgIcon, dLvlIcon;
    private TextView dSurState, dDlgState, dLvlState;
    // DTS Neural controls
    private final LinearLayout[] dtsLevelTiles = new LinearLayout[4];
    private final TextView[] dtsLevelTitles = new TextView[4];
    private final TextView[] dtsLevelSubs = new TextView[4];
    private final TextView[] dtsLevelBadges = new TextView[4];
    private TextView dtsActiveValue;

    // Tab 3: Unified HF Restore (Off / Sony DSEE HX / Clean-Room Rust HF)
    private final TextView[] hfModeBtns = new TextView[3];
    private View hfOffPane, hfDseePane, hfRustPane;
    private TextView dseeAutoBtn, dseeStreamBadge;
    private final LinearLayout[] dseeLevelTiles = new LinearLayout[4];
    private final TextView[] dseeLevelTitles = new TextView[4];
    private final TextView[] dseeLevelSubs = new TextView[4];
    private final TextView[] dseeLevelBadges = new TextView[4];
    private TextView rustHfAutoBtn, rustHfStreamBadge;
    private final LinearLayout[] rustHfLevelTiles = new LinearLayout[4];
    private final TextView[] rustHfLevelTitles = new TextView[4];
    private final TextView[] rustHfLevelSubs = new TextView[4];
    private final TextView[] rustHfLevelBadges = new TextView[4];

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            int savedTab = savedInstanceState.getInt(STATE_ACTIVE_TAB, TAB_AI_STUDIO);
            activeTab = Math.max(0, Math.min(TAB_COUNT - 1, savedTab));
        }
        density = getResources().getDisplayMetrics().density;
        dolby = new DolbyBridge(this, this);
        rustDsp = DolbyEngineService.getRustDsp(this);
        flatEq = new FlatEqBridge(this);
        flatEqCtlInstalled = flatEq.isInstalled();
        flatEqAck = flatEq.getLastAck();
        chainStatus = DolbyBridge.readChainStatus();
        // Align Dolby power with Surround mode BEFORE bind() so DirectDolbyEffect never flashes ON when DTS/Off is selected.
        dolby.state.powerOn = rustDsp.state.powerOn
                && (rustDsp.state.surroundMode == AudioEnginesState.SURROUND_DOLBY);
        buildUi();
        dolby.bind();
        syncSurroundEngines(false);
        refreshUi();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt(STATE_ACTIVE_TAB, activeTab);
    }

    /**
     * Enforces single Surround System on top of Flat EQ so Dolby Atmos and DTS Neural
     * Surround never double-virtualize simultaneously.
     */
    private void syncSurroundEngines(boolean persist) {
        if (rustDsp == null || dolby == null) return;
        boolean wantDolby = rustDsp.state.powerOn
                && (rustDsp.state.surroundMode == AudioEnginesState.SURROUND_DOLBY);
        if (dolby.state.powerOn != wantDolby || persist) {
            dolby.setPower(wantDolby);
        }
        rustDsp.pushAll(persist);
        updateDolbyVisualizer();
        updateTelemetryPolling();
    }

    private void updateDolbyVisualizer() {
        if (dolby == null) return;
        boolean active = resumed
                && activeTab == TAB_SURROUND
                && rustDsp != null
                && rustDsp.state.powerOn
                && rustDsp.state.surroundMode == AudioEnginesState.SURROUND_DOLBY
                && dolby.isLiveEngine()
                && dolby.state.powerOn;
        dolby.setVisualizerEnabled(active);
    }

    private void updateTelemetryPolling() {
        boolean want = resumed
                && rustDsp != null
                && rustDsp.isLive()
                && (rustDsp.state.isAnyHfAutoActive() || rustDsp.state.aiDirectorAuto)
                && (activeTab == TAB_AI_STUDIO || activeTab == TAB_HF_RESTORE);
        if (want && !telemetryRunning) {
            telemetryRunning = true;
            uiHandler.removeCallbacks(telemetryPoller);
            uiHandler.post(telemetryPoller);
        } else if (!want && telemetryRunning) {
            stopTelemetryPolling();
        }
    }

    private void stopTelemetryPolling() {
        telemetryRunning = false;
        uiHandler.removeCallbacks(telemetryPoller);
    }

    @Override
    public void onFlatEqAck(final FlatEqBridge.AckInfo info) {
        uiHandler.post(new Runnable() {
            @Override public void run() {
                if (isFinishing()) return;
                waitingForFlatEqAck = false;
                uiHandler.removeCallbacks(flatEqTimeoutRunnable);
                flatEqAck = info;
                lastUiKey = "";
                refreshUi();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        FlatEqBridge.setAckListener(this);
        if (flatEq != null) {
            boolean nowInstalled = flatEq.isInstalled();
            if (nowInstalled != flatEqCtlInstalled) {
                flatEqCtlInstalled = nowInstalled;
                lastUiKey = "";
            }
            FlatEqBridge.AckInfo latest = flatEq.getLastAck();
            if (flatEqAck == null || latest.timestampMs != flatEqAck.timestampMs || latest.state != flatEqAck.state) {
                flatEqAck = latest;
                lastUiKey = "";
            }
        }
        updateDolbyVisualizer();
        updateTelemetryPolling();
        refreshUi();
    }

    @Override
    protected void onPause() {
        resumed = false;
        FlatEqBridge.setAckListener(null);
        stopTelemetryPolling();
        uiHandler.removeCallbacks(flatEqTimeoutRunnable);
        if (dolby != null) dolby.setVisualizerEnabled(false);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        FlatEqBridge.setAckListener(null);
        stopTelemetryPolling();
        uiHandler.removeCallbacks(flatEqTimeoutRunnable);
        if (dolby != null) dolby.unbind();
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        lastUiKey = "";
        buildUi();
        updateTelemetryPolling();
        refreshUi();
    }

    @Override
    public void onStateChanged() {
        if (rustDsp != null && dolby != null) {
            boolean wantDolby = rustDsp.state.powerOn
                    && (rustDsp.state.surroundMode == AudioEnginesState.SURROUND_DOLBY);
            if (dolby.state.powerOn != wantDolby) {
                dolby.setPower(wantDolby);
            }
        }
        updateDolbyVisualizer();
        refreshUi();
    }

    @Override
    public void onVisualizerFrame(float[] gainsDb, float[] excitationsDb) {
        if (dolbyEqView != null && activeTab == TAB_SURROUND
                && rustDsp != null && rustDsp.state.surroundMode == AudioEnginesState.SURROUND_DOLBY) {
            dolbyEqView.setVisualizerData(gainsDb, excitationsDb);
        }
    }

    private int dp(float v) {
        return Math.round(v * density);
    }

    private void markDecorative(View v) {
        v.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    private void switchTab(int tab) {
        if (activeTab == tab) return;
        activeTab = tab;
        updateDolbyVisualizer();
        updateTelemetryPolling();
        for (int i = 0; i < TAB_COUNT; i++) {
            if (tabBodies[i] != null) tabBodies[i].setVisibility(i == tab ? View.VISIBLE : View.GONE);
        }
        lastUiKey = "";
        refreshUi();
    }

    private void buildUi() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        isLandscape = dm.widthPixels >= dm.heightPixels;

        FrameLayout contentHost = new FrameLayout(this);
        tabBodies[TAB_AI_STUDIO] = buildAiStudioTab(isLandscape);
        tabBodies[TAB_FLAT_EQ] = buildFlatEqTab(isLandscape);
        tabBodies[TAB_SURROUND] = buildSurroundTab(isLandscape);
        tabBodies[TAB_HF_RESTORE] = buildHfRestoreTab(isLandscape);
        for (int i = 0; i < TAB_COUNT; i++) {
            tabBodies[i].setVisibility(i == activeTab ? View.VISIBLE : View.GONE);
            contentHost.addView(tabBodies[i], new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    isLandscape ? ViewGroup.LayoutParams.MATCH_PARENT : ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        if (isLandscape) {
            LinearLayout root = new LinearLayout(this);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackgroundColor(COL_BG);
            root.setPadding(dp(8), dp(6), dp(8), dp(8));
            root.addView(buildHeader(), new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            root.addView(vspace(8));
            root.addView(contentHost, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));
            setContentView(root);
        } else {
            ScrollView sv = new ScrollView(this);
            sv.setBackgroundColor(COL_BG);
            sv.setFillViewport(true);
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setPadding(dp(12), dp(12), dp(12), dp(16));
            col.addView(buildHeader(), new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            col.addView(vspace(10));
            col.addView(contentHost, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            sv.addView(col);
            setContentView(sv);
        }
    }

    private View buildHeader() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(isLandscape ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundDrawable(CieloIcons.roundRect(COL_CARD, COL_EDGE, dp(1), dp(12)));
        bar.setPadding(dp(8), dp(5), dp(8), dp(5));

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        ImageView logo = new ImageView(this);
        logo.setImageDrawable(new CieloIcons.VectorIcon(CieloIcons.LOGO, COL_AA, dp(2.0f)));
        markDecorative(logo);
        LinearLayout.LayoutParams lpLogo = new LinearLayout.LayoutParams(dp(22), dp(22));
        lpLogo.rightMargin = dp(6);
        topRow.addView(logo, lpLogo);

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("Dolby Cielo");
        title.setTextColor(COL_TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        titles.addView(title);

        TextView sub = new TextView(this);
        sub.setText("AI Studio · 48 kHz");
        sub.setTextColor(COL_MUTED);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        sub.setSingleLine(true);
        titles.addView(sub);
        topRow.addView(titles, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 4 cockpit navigation tabs with icon + label (36dp touch height)
        LinearLayout seg = makeSegContainer();
        for (int i = 0; i < TAB_COUNT; i++) {
            final int t = i;
            LinearLayout tab = new LinearLayout(this);
            tab.setOrientation(LinearLayout.HORIZONTAL);
            tab.setGravity(Gravity.CENTER);
            tab.setPadding(dp(isLandscape ? 8 : 4), dp(4), dp(isLandscape ? 8 : 4), dp(4));
            tab.setMinimumHeight(dp(36));
            tab.setClickable(true);
            tab.setFocusable(true);
            tab.setContentDescription(TAB_NAMES[i] + " tab");

            ImageView iv = new ImageView(this);
            markDecorative(iv);
            LinearLayout.LayoutParams lpIv = new LinearLayout.LayoutParams(dp(13), dp(13));
            lpIv.rightMargin = dp(4);
            tab.addView(iv, lpIv);

            TextView tv = new TextView(this);
            tv.setText(TAB_NAMES[i]);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, isLandscape ? 10.8f : 10.2f);
            tv.setTypeface(Typeface.DEFAULT_BOLD);
            tv.setIncludeFontPadding(false);
            tv.setSingleLine(true);
            tab.addView(tv);

            tab.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { switchTab(t); }
            });
            tabBtns[i] = tab;
            tabIcons[i] = iv;
            tabLabels[i] = tv;
            LinearLayout.LayoutParams lpB = isLandscape
                    ? new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36))
                    : new LinearLayout.LayoutParams(0, dp(36), 1f);
            if (i < TAB_COUNT - 1) lpB.rightMargin = dp(2);
            seg.addView(tab, lpB);
        }

        engineBadge = new TextView(this);
        engineBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        engineBadge.setTypeface(Typeface.DEFAULT_BOLD);
        engineBadge.setPadding(dp(7), dp(5), dp(7), dp(5));
        engineBadge.setSingleLine(true);
        LinearLayout.LayoutParams lpBadge = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpBadge.rightMargin = dp(6);

        powerBtn = new LinearLayout(this);
        powerBtn.setOrientation(LinearLayout.HORIZONTAL);
        powerBtn.setGravity(Gravity.CENTER);
        powerBtn.setMinimumWidth(dp(70));
        powerBtn.setMinimumHeight(dp(36));
        powerBtn.setPadding(dp(9), dp(4), dp(10), dp(4));
        powerBtn.setClickable(true);
        powerBtn.setFocusable(true);
        powerBtn.setContentDescription("Master Audio Studio Power");

        powerIcon = new ImageView(this);
        markDecorative(powerIcon);
        LinearLayout.LayoutParams lpPi = new LinearLayout.LayoutParams(dp(14), dp(14));
        lpPi.rightMargin = dp(4);
        powerBtn.addView(powerIcon, lpPi);

        powerLabel = new TextView(this);
        powerLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f);
        powerLabel.setTypeface(Typeface.DEFAULT_BOLD);
        powerLabel.setSingleLine(true);
        powerBtn.addView(powerLabel);

        powerBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                rustDsp.state.powerOn = !rustDsp.state.powerOn;
                if (!rustDsp.state.powerOn) lastStreamTelemetry = 0;
                syncSurroundEngines(true);
                refreshUi();
            }
        });

        if (isLandscape) {
            bar.addView(topRow);
            bar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
            bar.addView(seg);
            bar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
            bar.addView(engineBadge, lpBadge);
            bar.addView(powerBtn);
        } else {
            topRow.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
            topRow.addView(engineBadge, lpBadge);
            topRow.addView(powerBtn);
            bar.addView(topRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            bar.addView(seg, topGap(6));
        }
        return bar;
    }

    // --- Tab 0: AI Studio (Tiny AI Audio Director + Quick Genre Profiles + Punch + Sub-Bass + 4-Stage Chain) ---
    private View buildAiStudioTab(boolean land) {
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);

        // Tiny AI Audio Director Hero Card
        LinearLayout aiCard = makeCard();
        LinearLayout aiHdr = new LinearLayout(this);
        aiHdr.setOrientation(LinearLayout.HORIZONTAL);
        aiHdr.setGravity(Gravity.CENTER_VERTICAL);
        ImageView aiIcon = new ImageView(this);
        aiIcon.setImageDrawable(new CieloIcons.VectorIcon(CieloIcons.AI_DIRECTOR, COL_AI, dp(1.8f)));
        markDecorative(aiIcon);
        LinearLayout.LayoutParams lpAi = new LinearLayout.LayoutParams(dp(18), dp(18));
        lpAi.rightMargin = dp(6);
        aiHdr.addView(aiIcon, lpAi);
        aiHdr.addView(makeSectionLabel("TINY AI DIRECTOR · 4.4 KB MLP"),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        aiModePill = new TextView(this);
        aiModePill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        aiModePill.setTypeface(Typeface.DEFAULT_BOLD);
        aiModePill.setPadding(dp(7), dp(3), dp(7), dp(3));
        aiModePill.setSingleLine(true);
        aiHdr.addView(aiModePill);
        aiCard.addView(aiHdr);

        aiStreamBanner = makeStreamBadge();
        aiCard.addView(aiStreamBanner, topGap(6));

        aiMeterView = new AiMeterView(this);
        LinearLayout.LayoutParams lpMeter = land
                ? new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(76));
        lpMeter.topMargin = dp(6);
        lpMeter.bottomMargin = dp(6);
        aiCard.addView(aiMeterView, lpMeter);

        aiAutoToggleBtn = makeMiniBtn("Enable AI Auto Director", 140, 38);
        aiAutoToggleBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        aiAutoToggleBtn.setContentDescription("Toggle Tiny AI Audio Director automatic mode");
        aiAutoToggleBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!rustDsp.state.powerOn) return;
                rustDsp.state.setAiDirectorAuto(!rustDsp.state.aiDirectorAuto);
                rustDsp.pushAll(true);
                updateTelemetryPolling();
                refreshUi();
            }
        });
        aiCard.addView(aiAutoToggleBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38)));
        left.addView(aiCard, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                land ? 0 : ViewGroup.LayoutParams.WRAP_CONTENT, land ? 1.15f : 0f));

        left.addView(vspace(8));

        // 2x2 Quick Genre Profiles Card (EDM/Techno, R&B/Pop, Voice/Pod, Auto AI)
        LinearLayout profCard = makeCard();
        profCard.addView(makeSectionLabel("QUICK GENRE PROFILES"));
        for (int row = 0; row < 2; row++) {
            LinearLayout r = new LinearLayout(this);
            r.setOrientation(LinearLayout.HORIZONTAL);
            for (int c = 0; c < 2; c++) {
                final int idx = row * 2 + c;
                LinearLayout tile = makeOptionTile(
                        AudioEnginesState.QUICK_PROFILE_NAMES[idx],
                        AudioEnginesState.QUICK_PROFILE_DESCS[idx]);
                tile.setPadding(dp(9), dp(6), dp(9), dp(6));
                tile.setMinimumHeight(dp(44));
                tile.setContentDescription("Apply " + AudioEnginesState.QUICK_PROFILE_NAMES[idx] + " profile");
                quickProfileTiles[idx] = tile;
                quickProfileTitles[idx] = (TextView) tile.getTag(TAG_PRIMARY);
                quickProfileTitles[idx].setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.6f);
                quickProfileSubs[idx] = (TextView) tile.getTag(TAG_SECONDARY);
                quickProfileSubs[idx].setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.6f);
                quickProfileBadges[idx] = (TextView) tile.getTag(TAG_BADGE);
                tile.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (!rustDsp.state.powerOn) return;
                        rustDsp.state.applyQuickProfile(idx);
                        rustDsp.pushAll(true);
                        updateTelemetryPolling();
                        refreshUi();
                    }
                });
                LinearLayout.LayoutParams lpTile = new LinearLayout.LayoutParams(
                        0, land ? ViewGroup.LayoutParams.MATCH_PARENT : dp(54), 1f);
                if (c == 0) lpTile.rightMargin = dp(6);
                r.addView(tile, lpTile);
            }
            LinearLayout.LayoutParams lpRow = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    land ? 0 : ViewGroup.LayoutParams.WRAP_CONTENT, land ? 1f : 0f);
            lpRow.topMargin = dp(6);
            profCard.addView(r, lpRow);
        }
        left.addView(profCard, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                land ? 0 : ViewGroup.LayoutParams.WRAP_CONTENT, land ? 1.0f : 0f));

        // Right pane: Spacious Dynamic Punch + Virtual Sub-Bass + 4-Stage Signal Chain
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);

        // Dynamic Punch Card
        LinearLayout punchCard = makeCard();
        LinearLayout punchHdr = new LinearLayout(this);
        punchHdr.setOrientation(LinearLayout.HORIZONTAL);
        punchHdr.setGravity(Gravity.CENTER_VERTICAL);
        ImageView pIcon = new ImageView(this);
        pIcon.setImageDrawable(new CieloIcons.VectorIcon(CieloIcons.PUNCH, COL_AI, dp(1.8f)));
        markDecorative(pIcon);
        LinearLayout.LayoutParams lpPi = new LinearLayout.LayoutParams(dp(16), dp(16));
        lpPi.rightMargin = dp(6);
        punchHdr.addView(pIcon, lpPi);
        punchHdr.addView(makeSectionLabel("DYNAMIC PUNCH · TRANSIENT SHAPER"),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        punchValBadge = new TextView(this);
        punchValBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.8f);
        punchValBadge.setTypeface(Typeface.DEFAULT_BOLD);
        punchValBadge.setPadding(dp(7), dp(3), dp(7), dp(3));
        punchValBadge.setSingleLine(true);
        punchHdr.addView(punchValBadge);
        punchCard.addView(punchHdr);

        TextView punchSub = makeBodyText(
                "Crisp kick & snare attack without clipping or muddying vocals.", 10.6f);
        punchSub.setSingleLine(true);
        punchSub.setEllipsize(TextUtils.TruncateAt.END);
        punchCard.addView(punchSub, topGap(4));

        if (land) punchCard.addView(new View(this), new LinearLayout.LayoutParams(1, 0, 1f));
        LinearLayout punchSeg = makeSegContainer();
        for (int i = 0; i < 4; i++) {
            final int pct = AudioEnginesState.LIVELINESS_PCTS[i];
            TextView b = makeSegBtn(AudioEnginesState.LIVELINESS_LABELS[i], 40);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f);
            b.setContentDescription("Dynamic Punch " + AudioEnginesState.LIVELINESS_LABELS[i]);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (!rustDsp.state.powerOn) return;
                    rustDsp.state.aiDirectorAuto = false;
                    rustDsp.state.setPunchPct(pct);
                    rustDsp.pushAll(true);
                    updateTelemetryPolling();
                    refreshUi();
                }
            });
            punchBtns[i] = b;
            LinearLayout.LayoutParams lpB = new LinearLayout.LayoutParams(0, dp(40), 1f);
            if (i < 3) lpB.rightMargin = dp(3);
            punchSeg.addView(b, lpB);
        }
        punchCard.addView(punchSeg, topGap(6));
        right.addView(punchCard, fillParams(land));

        right.addView(vspace(8));

        // Psychoacoustic Virtual Sub-Bass Card
        LinearLayout vbCard = makeCard();
        LinearLayout vbHdr = new LinearLayout(this);
        vbHdr.setOrientation(LinearLayout.HORIZONTAL);
        vbHdr.setGravity(Gravity.CENTER_VERTICAL);
        ImageView vbIcon = new ImageView(this);
        vbIcon.setImageDrawable(new CieloIcons.VectorIcon(CieloIcons.SUB_BASS, 0xFF818CF8, dp(1.8f)));
        markDecorative(vbIcon);
        LinearLayout.LayoutParams lpVbi = new LinearLayout.LayoutParams(dp(16), dp(16));
        lpVbi.rightMargin = dp(6);
        vbHdr.addView(vbIcon, lpVbi);
        vbHdr.addView(makeSectionLabel("VIRTUAL SUB-BASS · MISSING FUNDAMENTAL"),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        subBassValBadge = new TextView(this);
        subBassValBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.8f);
        subBassValBadge.setTypeface(Typeface.DEFAULT_BOLD);
        subBassValBadge.setPadding(dp(7), dp(3), dp(7), dp(3));
        subBassValBadge.setSingleLine(true);
        vbHdr.addView(subBassValBadge);
        vbCard.addView(vbHdr);

        TextView vbSub = makeBodyText(
                "Synthesizes 2nd & 3rd bass harmonics for deeper door-woofer punch.", 10.6f);
        vbSub.setSingleLine(true);
        vbSub.setEllipsize(TextUtils.TruncateAt.END);
        vbCard.addView(vbSub, topGap(4));

        if (land) vbCard.addView(new View(this), new LinearLayout.LayoutParams(1, 0, 1f));
        LinearLayout vbSeg = makeSegContainer();
        for (int i = 0; i < 4; i++) {
            final int pct = AudioEnginesState.LIVELINESS_PCTS[i];
            TextView b = makeSegBtn(AudioEnginesState.LIVELINESS_LABELS[i], 40);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f);
            b.setContentDescription("Virtual Sub-Bass " + AudioEnginesState.LIVELINESS_LABELS[i]);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (!rustDsp.state.powerOn) return;
                    rustDsp.state.aiDirectorAuto = false;
                    rustDsp.state.setVirtualBassPct(pct);
                    rustDsp.pushAll(true);
                    updateTelemetryPolling();
                    refreshUi();
                }
            });
            virtualBassBtns[i] = b;
            LinearLayout.LayoutParams lpB = new LinearLayout.LayoutParams(0, dp(40), 1f);
            if (i < 3) lpB.rightMargin = dp(3);
            vbSeg.addView(b, lpB);
        }
        vbCard.addView(vbSeg, topGap(6));
        right.addView(vbCard, fillParams(land));

        right.addView(vspace(8));

        // 4-Stage Interactive Signal Chain Card
        LinearLayout chainCard = makeCard();
        chainCard.addView(makeSectionLabel("ACTIVE SIGNAL CHAIN · TAP STAGE TO JUMP"));
        LinearLayout chainRow = new LinearLayout(this);
        chainRow.setOrientation(LinearLayout.HORIZONTAL);
        chainRow.setGravity(Gravity.CENTER_VERTICAL);
        final int[] chainTargets = {TAB_FLAT_EQ, TAB_SURROUND, TAB_AI_STUDIO, TAB_HF_RESTORE};
        final String[] chainDescs = {
                "Open Flat EQ tab", "Open Surround tab",
                "AI Liveliness stage active", "Open HF Restore tab"
        };
        for (int i = 0; i < 4; i++) {
            final int targetTab = chainTargets[i];
            TextView pill = new TextView(this);
            pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.6f);
            pill.setTypeface(Typeface.DEFAULT_BOLD);
            pill.setGravity(Gravity.CENTER);
            pill.setSingleLine(true);
            pill.setEllipsize(TextUtils.TruncateAt.END);
            pill.setMinimumHeight(dp(36));
            pill.setPadding(dp(4), dp(4), dp(4), dp(4));
            pill.setContentDescription(chainDescs[i]);
            if (targetTab != TAB_AI_STUDIO) {
                pill.setClickable(true);
                pill.setFocusable(true);
                pill.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { switchTab(targetTab); }
                });
            }
            chainPills[i] = pill;
            float weight = (i == 0) ? 0.78f : 1.08f;
            chainRow.addView(pill, new LinearLayout.LayoutParams(0, dp(36), weight));
            if (i < 3) {
                TextView arrow = new TextView(this);
                arrow.setText("›");
                arrow.setTextColor(COL_MUTED);
                arrow.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
                arrow.setTypeface(Typeface.DEFAULT_BOLD);
                arrow.setGravity(Gravity.CENTER);
                markDecorative(arrow);
                chainRow.addView(arrow, new LinearLayout.LayoutParams(dp(10), ViewGroup.LayoutParams.WRAP_CONTENT));
            }
        }
        chainCard.addView(chainRow, topGap(6));
        right.addView(chainCard);

        return combinePanes(left, right, land, 0.46f);
    }

    // --- Tab 1: Flat EQ Base (Spacious Flat EQ + Seat/Headroom + Full-Height 10-Band EQ) ---
    private View buildFlatEqTab(boolean land) {
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);

        // Flat EQ Base Hero Card
        LinearLayout baseCard = makeCard();
        LinearLayout baseHdr = new LinearLayout(this);
        baseHdr.setOrientation(LinearLayout.HORIZONTAL);
        baseHdr.setGravity(Gravity.CENTER_VERTICAL);
        ImageView flatIcon = new ImageView(this);
        flatIcon.setImageDrawable(new CieloIcons.VectorIcon(CieloIcons.FLAT_EQ, COL_AA, dp(1.8f)));
        markDecorative(flatIcon);
        LinearLayout.LayoutParams lpFi = new LinearLayout.LayoutParams(dp(16), dp(16));
        lpFi.rightMargin = dp(6);
        baseHdr.addView(flatIcon, lpFi);
        baseHdr.addView(makeSectionLabel("FLAT EQ BASE"), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        flatEqStatusPill = new TextView(this);
        flatEqStatusPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.8f);
        flatEqStatusPill.setTypeface(Typeface.DEFAULT_BOLD);
        flatEqStatusPill.setPadding(dp(7), dp(3), dp(7), dp(3));
        flatEqStatusPill.setSingleLine(true);
        baseHdr.addView(flatEqStatusPill);
        baseCard.addView(baseHdr);

        TextView baseDesc = makeBodyText(
                "Bypasses factory cabin EQ (MY16ADA mode 6) as a neutral reference under AI Studio, Surround & HF Restore.",
                11.0f);
        baseDesc.setLineSpacing(dp(2), 1.0f);
        baseCard.addView(baseDesc, topGap(6));

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        flatEqApplyBtn = makeMiniBtn("Apply Flat EQ", 104, 38);
        flatEqApplyBtn.setContentDescription("Apply Honda MY16ADA Flat EQ mode 6");
        flatEqApplyBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean sent = flatEq.applyFlatEqNow();
                if (sent) {
                    waitingForFlatEqAck = true;
                    flatEqFeedback = "Waiting for MY16ADA sub-CPU ACK...";
                    uiHandler.removeCallbacks(flatEqTimeoutRunnable);
                    uiHandler.postDelayed(flatEqTimeoutRunnable, 6500);
                } else {
                    waitingForFlatEqAck = false;
                    flatEqFeedback = "Preview mode (CivicAudioCtl not on device)";
                }
                lastUiKey = "";
                refreshUi();
            }
        });
        LinearLayout.LayoutParams lpApply = new LinearLayout.LayoutParams(0, dp(38), 1.15f);
        lpApply.rightMargin = dp(6);
        btnRow.addView(flatEqApplyBtn, lpApply);

        flatEqAutoBtn = makeMiniBtn("Boot: ON", 80, 38);
        flatEqAutoBtn.setContentDescription("Toggle automatic Flat EQ on head-unit boot");
        flatEqAutoBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                rustDsp.state.autoFlatEqOnBoot = !rustDsp.state.autoFlatEqOnBoot;
                flatEq.setAutoOnBoot(rustDsp.state.autoFlatEqOnBoot);
                rustDsp.pushAll(true);
                refreshUi();
            }
        });
        btnRow.addView(flatEqAutoBtn, new LinearLayout.LayoutParams(0, dp(38), 0.85f));
        baseCard.addView(btnRow, topGap(8));

        flatEqSubText = new TextView(this);
        flatEqSubText.setTextColor(COL_MUTED);
        flatEqSubText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.0f);
        flatEqSubText.setSingleLine(true);
        flatEqSubText.setEllipsize(TextUtils.TruncateAt.END);
        baseCard.addView(flatEqSubText, topGap(6));
        left.addView(baseCard, fillParams(land));

        left.addView(vspace(8));

        // Seat Focus & Headroom Card
        LinearLayout tuneCard = makeCard();
        tuneCard.addView(makeSectionLabel("SEAT FOCUS & HEADROOM"));
        LinearLayout seatSeg = makeSegContainer();
        for (int i = 0; i < 3; i++) {
            final int mode = AudioEnginesState.RustDspState.SEAT_MODES[i];
            TextView b = makeSegBtn(AudioEnginesState.RustDspState.SEAT_NAMES[i], 36);
            b.setContentDescription("Seat focus " + AudioEnginesState.RustDspState.SEAT_NAMES[i]);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (!rustDsp.state.powerOn) return;
                    rustDsp.state.seatMode = mode;
                    rustDsp.pushAll(true);
                    refreshUi();
                }
            });
            seatBtns[i] = b;
            LinearLayout.LayoutParams lpB = new LinearLayout.LayoutParams(0, dp(36), 1f);
            if (i < 2) lpB.rightMargin = dp(3);
            seatSeg.addView(b, lpB);
        }
        tuneCard.addView(seatSeg, topGap(8));

        LinearLayout hrSeg = makeSegContainer();
        for (int i = 0; i < 3; i++) {
            final int hIdx = i;
            TextView b = makeSegBtn(RUST_HR_LABELS[i], 36);
            b.setContentDescription("Headroom " + RUST_HR_LABELS[i]);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (!rustDsp.state.powerOn) return;
                    rustDsp.state.headroomIdx = hIdx;
                    rustDsp.pushAll(true);
                    refreshUi();
                }
            });
            hrBtns[i] = b;
            LinearLayout.LayoutParams lpB = new LinearLayout.LayoutParams(0, dp(36), 1f);
            if (i < 2) lpB.rightMargin = dp(3);
            hrSeg.addView(b, lpB);
        }
        tuneCard.addView(hrSeg, topGap(8));

        seatDelayLabel = new TextView(this);
        seatDelayLabel.setTextColor(COL_MUTED);
        seatDelayLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.0f);
        seatDelayLabel.setSingleLine(true);
        seatDelayLabel.setEllipsize(TextUtils.TruncateAt.END);
        tuneCard.addView(seatDelayLabel, topGap(6));
        left.addView(tuneCard, fillParams(land));

        // Right pane: Full-Height 10-Band Trim EQ (no longer cramped by Punch/Sub-Bass)
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);

        LinearLayout eqCard = makeCard();
        flatEqView = new CieloEqView(this, AudioEnginesState.EQ10_COUNT, AudioEnginesState.EQ10_FREQS,
                new CieloEqView.OnEqChangeListener() {
                    @Override public void onBandChanged(int bandIndex, float db, boolean commit) {
                        rustDsp.pushEqBand(bandIndex, db, commit);
                    }
                });
        TextView[] ctrls = buildEqHeader(eqCard, "10-BAND TRIM EQ", flatEqView,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (!rustDsp.state.powerOn) return;
                        rustDsp.state.geqOn = !rustDsp.state.geqOn;
                        rustDsp.pushAll(true);
                        refreshUi();
                    }
                },
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (!rustDsp.state.powerOn) return;
                        for (int i = 0; i < AudioEnginesState.EQ10_COUNT; i++) rustDsp.state.geq[i] = 0f;
                        rustDsp.pushAll(true);
                        refreshUi();
                    }
                },
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (!rustDsp.state.powerOn) return;
                        rustDsp.state.resetToFlatBase();
                        rustDsp.pushAll(true);
                        updateTelemetryPolling();
                        refreshUi();
                    }
                });
        flatEqToggleBtn = ctrls[0];
        flatEqMinusBtn = ctrls[1];
        flatEqPlusBtn = ctrls[2];
        flatEqZeroBtn = ctrls[3];
        flatEqResetBtn = ctrls[4];
        eqCard.addView(flatEqView, eqParams(land));
        right.addView(eqCard, fillParams(land));

        return combinePanes(left, right, land, 0.44f);
    }

    // --- Tab 1: Surround System (Off / Dolby Atmos / DTS Neural Surround) ---
    private View buildSurroundTab(boolean land) {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        // Top Surround System Selector Bar (34dp touch buttons)
        LinearLayout modeBar = new LinearLayout(this);
        modeBar.setOrientation(LinearLayout.HORIZONTAL);
        modeBar.setGravity(Gravity.CENTER_VERTICAL);
        modeBar.setBackgroundDrawable(CieloIcons.roundRect(COL_CARD, COL_EDGE, dp(1), dp(12)));
        modeBar.setPadding(dp(10), dp(5), dp(8), dp(5));

        ImageView surIcon = new ImageView(this);
        surIcon.setImageDrawable(new CieloIcons.VectorIcon(CieloIcons.SURROUND, COL_AA, dp(1.8f)));
        markDecorative(surIcon);
        LinearLayout.LayoutParams lpSi = new LinearLayout.LayoutParams(dp(16), dp(16));
        lpSi.rightMargin = dp(7);
        modeBar.addView(surIcon, lpSi);

        TextView surLbl = makeSectionLabel("SURROUND SYSTEM (LAYERED ON FLAT EQ)");
        modeBar.addView(surLbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout seg = makeSegContainer();
        for (int i = 0; i < 3; i++) {
            final int mode = i;
            TextView b = makeSegBtn(AudioEnginesState.SURROUND_NAMES[i], 34);
            b.setPadding(dp(12), dp(4), dp(12), dp(4));
            b.setContentDescription("Surround system " + AudioEnginesState.SURROUND_NAMES[i]);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (!rustDsp.state.powerOn) return;
                    rustDsp.state.setSurroundMode(mode);
                    syncSurroundEngines(true);
                    refreshUi();
                }
            });
            surroundModeBtns[i] = b;
            LinearLayout.LayoutParams lpB = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
            if (i < 2) lpB.rightMargin = dp(3);
            seg.addView(b, lpB);
        }
        modeBar.addView(seg);
        root.addView(modeBar);
        root.addView(vspace(8));

        FrameLayout host = new FrameLayout(this);
        surroundOffPane = buildSurroundOffPane();
        surroundDolbyPane = buildDolbySurroundPane(land);
        surroundDtsPane = buildDtsNeuralPane(land);
        FrameLayout.LayoutParams lpFull = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                land ? ViewGroup.LayoutParams.MATCH_PARENT : ViewGroup.LayoutParams.WRAP_CONTENT);
        host.addView(surroundOffPane, lpFull);
        host.addView(surroundDolbyPane, lpFull);
        host.addView(surroundDtsPane, lpFull);
        root.addView(host, fillParams(land));
        return root;
    }

    private View buildSurroundOffPane() {
        LinearLayout card = makeCard();
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(20), dp(20), dp(20), dp(20));
        card.addView(makeSectionLabel("SURROUND BYPASSED"));
        TextView h = new TextView(this);
        h.setText("Pure Flat EQ Stereo Reference");
        h.setTextColor(COL_TEXT);
        h.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        h.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(h, topGap(6));
        card.addView(makeBodyText(
                "Both Dolby Atmos and DTS Neural Surround are bypassed. Stereo audio plays directly over the MY16ADA Flat EQ base with zero spatial virtualization. Choose Dolby Atmos or DTS Neural above to layer surround staging on top.",
                12f), topGap(8));
        return card;
    }

    private View buildDolbySurroundPane(boolean land) {
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);

        // Combined compact Dolby Atmos header + spacious 3x2 Sound Profiles grid (fixes vertical squeeze)
        LinearLayout profCard = makeCard();
        profCard.addView(makeSectionLabel("DOLBY ATMOS (DAX1) · SOUND PROFILES"));
        TextView sub = new TextView(this);
        sub.setText("Speaker Virtualizer & Dialogue clarity layered over Flat EQ.");
        sub.setTextColor(COL_MUTED);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        profCard.addView(sub, topGap(2));

        for (int row = 0; row < 3; row++) {
            LinearLayout r = new LinearLayout(this);
            r.setOrientation(LinearLayout.HORIZONTAL);
            for (int c = 0; c < 2; c++) {
                final int idx = row * 2 + c;
                LinearLayout tile = makeIconTile(dolby.profileNames[idx]);
                profileTiles[idx] = tile;
                profileIcons[idx] = (ImageView) tile.getTag(TAG_ICON);
                profileLabels[idx] = (TextView) tile.getTag(TAG_PRIMARY);
                tile.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (!rustDsp.state.powerOn) return;
                        dolby.selectProfile(idx);
                        refreshUi();
                    }
                });
                LinearLayout.LayoutParams lpTile = new LinearLayout.LayoutParams(
                        0, land ? ViewGroup.LayoutParams.MATCH_PARENT : dp(44), 1f);
                if (c == 0) lpTile.rightMargin = dp(6);
                r.addView(tile, lpTile);
            }
            LinearLayout.LayoutParams lpRow = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    land ? 0 : ViewGroup.LayoutParams.WRAP_CONTENT, land ? 1f : 0f);
            lpRow.topMargin = dp(6);
            profCard.addView(r, lpRow);
        }
        left.addView(profCard, fillParams(land));
        left.addView(vspace(8));

        LinearLayout ieqCard = makeCard();
        ieqCard.addView(makeSectionLabel("INTELLIGENT EQ (OPTIONAL)"));
        LinearLayout seg = makeSegContainer();
        for (int i = 0; i < 4; i++) {
            final int preset = i;
            TextView b = makeSegBtn(DolbyState.IEQ_NAMES[i], 34);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (!rustDsp.state.powerOn) return;
                    dolby.setIeqPreset(preset);
                    refreshUi();
                }
            });
            ieqBtns[i] = b;
            LinearLayout.LayoutParams lpB = new LinearLayout.LayoutParams(0, dp(34), 1f);
            if (i < 3) lpB.rightMargin = dp(3);
            seg.addView(b, lpB);
        }
        ieqCard.addView(seg, topGap(6));
        left.addView(ieqCard);

        // Right pane
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);

        LinearLayout eqCard = makeCard();
        dolbyEqView = new CieloEqView(this, DolbyState.BAND_COUNT, dolby.bandFreqs,
                new CieloEqView.OnEqChangeListener() {
                    @Override public void onBandChanged(int bandIndex, float db, boolean commit) {
                        dolby.state.current().geq[bandIndex] = db;
                        dolby.pushGeq(commit);
                    }
                });
        TextView[] ctrls = buildEqHeader(eqCard, "20-BAND DOLBY EQ", dolbyEqView,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (!rustDsp.state.powerOn) return;
                        DolbyState.ProfileData pd = dolby.state.current();
                        pd.geqOn = !pd.geqOn;
                        dolby.pushCurrentSettings();
                        refreshUi();
                    }
                },
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (!rustDsp.state.powerOn) return;
                        float[] g = dolby.state.current().geq;
                        for (int i = 0; i < g.length; i++) g[i] = 0f;
                        dolby.pushGeq(true);
                        refreshUi();
                    }
                },
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (!rustDsp.state.powerOn) return;
                        dolby.resetCurrentProfile();
                        refreshUi();
                    }
                });
        dolbyGeqBtn = ctrls[0]; dolbyMinusBtn = ctrls[1]; dolbyPlusBtn = ctrls[2];
        dolbyFlatBtn = ctrls[3]; dolbyResetBtn = ctrls[4];
        eqCard.addView(dolbyEqView, eqParams(land));
        right.addView(eqCard, fillParams(land));

        right.addView(vspace(8));
        dSurCard = buildProcCard(CieloIcons.SURROUND, "Surround", "Speaker virt.", false);
        dSurIcon = (ImageView) dSurCard.getTag(TAG_ICON); dSurState = (TextView) dSurCard.getTag(TAG_PRIMARY);
        dSurCard.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!rustDsp.state.powerOn) return;
                dolby.state.current().surroundOn = !dolby.state.current().surroundOn;
                dolby.pushCurrentSettings(); refreshUi();
            }
        });
        dDlgCard = buildProcCard(CieloIcons.DIALOGUE, "Dialogue", "Vocal clarity", false);
        dDlgIcon = (ImageView) dDlgCard.getTag(TAG_ICON); dDlgState = (TextView) dDlgCard.getTag(TAG_PRIMARY);
        dDlgCard.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!rustDsp.state.powerOn) return;
                dolby.state.current().dialogueOn = !dolby.state.current().dialogueOn;
                dolby.pushCurrentSettings(); refreshUi();
            }
        });
        dLvlCard = buildProcCard(CieloIcons.LEVELER, "Leveler", "Volume norm", false);
        dLvlIcon = (ImageView) dLvlCard.getTag(TAG_ICON); dLvlState = (TextView) dLvlCard.getTag(TAG_PRIMARY);
        dLvlCard.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!rustDsp.state.powerOn) return;
                dolby.state.current().levelerOn = !dolby.state.current().levelerOn;
                dolby.pushCurrentSettings(); refreshUi();
            }
        });
        right.addView(makeProcRow(dSurCard, dDlgCard, dLvlCard));
        return combinePanes(left, right, land, 0.39f);
    }

    private View buildDtsNeuralPane(boolean land) {
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);

        LinearLayout heroCard = makeCard();
        heroCard.setPadding(dp(12), dp(11), dp(12), dp(11));
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        hdr.addView(makeSectionLabel("DTS NEURAL SURROUND"), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        dtsActiveValue = new TextView(this);
        dtsActiveValue.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.2f);
        dtsActiveValue.setTypeface(Typeface.DEFAULT_BOLD);
        dtsActiveValue.setTextColor(COL_AA);
        dtsActiveValue.setPadding(dp(8), dp(3), dp(8), dp(3));
        dtsActiveValue.setBackgroundDrawable(CieloIcons.roundRect(COL_AA_TONAL, COL_AA_STROKE, dp(1), dp(99)));
        hdr.addView(dtsActiveValue);
        heroCard.addView(hdr);

        TextView headline = new TextView(this);
        headline.setText("Adaptive Spatial Soundstage");
        headline.setTextColor(COL_TEXT);
        headline.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        headline.setTypeface(Typeface.DEFAULT_BOLD);
        heroCard.addView(headline, topGap(6));

        heroCard.addView(makeBodyText(
                "Expands stereo ambience into an enveloping cabin soundstage using adaptive Mid/Side steering and a 2-stage Schroeder all-pass diffuser. Sub-bass below 120 Hz remains mono-locked, and centered vocals stay strictly at 0.0 dB unity with zero pumping.",
                11.8f), topGap(8));

        // Callout footer anchored cleanly inside left hero card
        TextView dtsNote = makeCalloutBanner("Runs on top of Flat EQ. Automatically disables Dolby Atmos to prevent double virtualization.");
        LinearLayout.LayoutParams lpSpacer = new LinearLayout.LayoutParams(1, 0, 1f);
        if (land) heroCard.addView(new View(this), lpSpacer);
        heroCard.addView(dtsNote, topGap(8));
        left.addView(heroCard, fillParams(land));

        // Right pane: 4-step Intensity Selector + Acoustic Specs
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);

        LinearLayout lvlCard = makeCard();
        lvlCard.addView(makeSectionLabel("SURROUND INTENSITY"));
        String[] dtsDescs = {
                "Light cabin openness",
                "Natural stage width",
                "Recommended · Studio wrap",
                "Maximum ambient spread"
        };
        for (int row = 0; row < 2; row++) {
            LinearLayout r = new LinearLayout(this);
            r.setOrientation(LinearLayout.HORIZONTAL);
            for (int c = 0; c < 2; c++) {
                final int idx = row * 2 + c;
                final int pct = AudioEnginesState.NEURAL_PRESET_PCTS[idx];
                LinearLayout tile = makeOptionTile(
                        AudioEnginesState.NEURAL_PRESET_NAMES[idx] + " · " + pct + "%",
                        dtsDescs[idx]);
                dtsLevelTiles[idx] = tile;
                dtsLevelTitles[idx] = (TextView) tile.getTag(TAG_PRIMARY);
                dtsLevelSubs[idx] = (TextView) tile.getTag(TAG_SECONDARY);
                dtsLevelBadges[idx] = (TextView) tile.getTag(TAG_BADGE);
                tile.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (!rustDsp.state.powerOn) return;
                        rustDsp.state.setSurroundMode(AudioEnginesState.SURROUND_DTS_NEURAL);
                        rustDsp.state.setNeuralPct(pct);
                        syncSurroundEngines(true);
                        refreshUi();
                    }
                });
                LinearLayout.LayoutParams lpTile = new LinearLayout.LayoutParams(
                        0, land ? ViewGroup.LayoutParams.MATCH_PARENT : dp(62), 1f);
                if (c == 0) lpTile.rightMargin = dp(8);
                r.addView(tile, lpTile);
            }
            LinearLayout.LayoutParams lpRow = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    land ? 0 : ViewGroup.LayoutParams.WRAP_CONTENT, land ? 1f : 0f);
            lpRow.topMargin = dp(8);
            lvlCard.addView(r, lpRow);
        }
        right.addView(lvlCard, fillParams(land));

        right.addView(vspace(8));
        right.addView(makeSpecRow(
                "BASS LOCK", "< 120 Hz Mono",
                "VOCAL LOCK", "0.0 dB Unity",
                "CPU LOAD", "0.06% RT Rust"));
        return combinePanes(left, right, land, 0.44f);
    }

    // --- Tab 3: Unified High-Frequency Restoration (Off / Sony DSEE HX / Clean-Room Rust HF) ---
    private View buildHfRestoreTab(boolean land) {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        // Top 3-Way HF Engine Selector Bar (eliminates mutual-exclusion confusion)
        LinearLayout modeBar = new LinearLayout(this);
        modeBar.setOrientation(LinearLayout.HORIZONTAL);
        modeBar.setGravity(Gravity.CENTER_VERTICAL);
        modeBar.setBackgroundDrawable(CieloIcons.roundRect(COL_CARD, COL_EDGE, dp(1), dp(12)));
        modeBar.setPadding(dp(10), dp(5), dp(8), dp(5));

        ImageView hfIcon = new ImageView(this);
        hfIcon.setImageDrawable(new CieloIcons.VectorIcon(CieloIcons.DSEE, COL_AA, dp(1.8f)));
        markDecorative(hfIcon);
        LinearLayout.LayoutParams lpHi = new LinearLayout.LayoutParams(dp(16), dp(16));
        lpHi.rightMargin = dp(7);
        modeBar.addView(hfIcon, lpHi);

        TextView hfLbl = makeSectionLabel("HF RESTORATION ENGINE (POST-SURROUND)");
        modeBar.addView(hfLbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout seg = makeSegContainer();
        for (int i = 0; i < 3; i++) {
            final int mode = i;
            TextView b = makeSegBtn(AudioEnginesState.HF_MODE_NAMES[i], 36);
            b.setPadding(dp(12), dp(4), dp(12), dp(4));
            b.setContentDescription("HF Restoration engine " + AudioEnginesState.HF_MODE_NAMES[i]);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (!rustDsp.state.powerOn) return;
                    rustDsp.state.setHfMode(mode);
                    rustDsp.pushAll(true);
                    updateTelemetryPolling();
                    refreshUi();
                }
            });
            hfModeBtns[i] = b;
            LinearLayout.LayoutParams lpB = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(36));
            if (i < 2) lpB.rightMargin = dp(3);
            seg.addView(b, lpB);
        }
        modeBar.addView(seg);
        root.addView(modeBar);
        root.addView(vspace(8));

        FrameLayout host = new FrameLayout(this);
        hfOffPane = buildHfOffPane();
        hfDseePane = buildDseePane(land);
        hfRustPane = buildRustHfPane(land);
        FrameLayout.LayoutParams lpFull = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                land ? ViewGroup.LayoutParams.MATCH_PARENT : ViewGroup.LayoutParams.WRAP_CONTENT);
        host.addView(hfOffPane, lpFull);
        host.addView(hfDseePane, lpFull);
        host.addView(hfRustPane, lpFull);
        root.addView(host, fillParams(land));
        return root;
    }

    private View buildHfOffPane() {
        LinearLayout card = makeCard();
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(20), dp(20), dp(20), dp(20));
        card.addView(makeSectionLabel("HIGH-FREQUENCY RESTORATION BYPASSED"));
        TextView h = new TextView(this);
        h.setText("Direct Pass-Through Above 13.5 kHz");
        h.setTextColor(COL_TEXT);
        h.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        h.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(h, topGap(6));
        card.addView(makeBodyText(
                "Both Sony DSEE HX and Clean-Room Rust HF are bypassed. Choose Sony DSEE HX (1x native f64 multi-band synthesis) or Rust HF (zero-latency pure Rust harmonic restorer) to recover upper harmonics from lossy streams.",
                12f), topGap(8));

        LinearLayout quickRow = new LinearLayout(this);
        quickRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView btnDsee = makeMiniBtn("Enable Sony DSEE HX", 150, 40);
        btnDsee.setTextColor(COL_AA_INK);
        btnDsee.setBackgroundDrawable(CieloIcons.pressable(COL_AA, COL_AA_PRESS, COL_AA, COL_AA_PRESS, 0, dp(9)));
        btnDsee.setContentDescription("Enable Sony DSEE HX high-frequency restoration");
        btnDsee.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!rustDsp.state.powerOn) return;
                rustDsp.state.setHfMode(AudioEnginesState.HF_MODE_DSEE);
                rustDsp.pushAll(true);
                updateTelemetryPolling();
                refreshUi();
            }
        });
        quickRow.addView(btnDsee, rightGap(10));

        TextView btnRust = makeMiniBtn("Enable Rust HF", 140, 40);
        btnRust.setTextColor(COL_AA);
        btnRust.setBackgroundDrawable(CieloIcons.pressable(COL_AA_TONAL, COL_WELL_PRESS, COL_AA_STROKE, COL_AA, dp(1), dp(9)));
        btnRust.setContentDescription("Enable Clean-Room Rust HF high-frequency restoration");
        btnRust.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!rustDsp.state.powerOn) return;
                rustDsp.state.setHfMode(AudioEnginesState.HF_MODE_RUST);
                rustDsp.pushAll(true);
                updateTelemetryPolling();
                refreshUi();
            }
        });
        quickRow.addView(btnRust);
        card.addView(quickRow, topGap(14));
        return card;
    }

    private View buildDseePane(boolean land) {
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);

        LinearLayout heroCard = makeCard();
        heroCard.setPadding(dp(12), dp(11), dp(12), dp(11));
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        ImageView iv = new ImageView(this);
        iv.setImageDrawable(new CieloIcons.VectorIcon(CieloIcons.DSEE, COL_AA, dp(1.8f)));
        markDecorative(iv);
        LinearLayout.LayoutParams lpIv = new LinearLayout.LayoutParams(dp(18), dp(18));
        lpIv.rightMargin = dp(7);
        hdr.addView(iv, lpIv);
        hdr.addView(makeSectionLabel("SONY DSEE HX · 1x NATIVE f64"),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        heroCard.addView(hdr);

        TextView title = new TextView(this);
        title.setText("Digital Sound Enhancement Engine HX");
        title.setTextColor(COL_TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        heroCard.addView(title, topGap(6));

        heroCard.addView(makeBodyText(
                "Restores high-frequency harmonics (13.5–21.5 kHz) and subtle fade-out tails lost during lossy compression (MP3, AAC, Spotify, YouTube Music, Bluetooth/AA) using Sony's HEQ + F76 multi-band synthesis engine.",
                11.6f), topGap(8));

        if (land) heroCard.addView(new View(this), new LinearLayout.LayoutParams(1, 0, 1f));
        heroCard.addView(makeCalloutBanner(
                "Runs post-surround with 10 ms smooth crossfade. Auto (AI) dynamically scales for Speech, Hi-Res, and Lossy audio."), topGap(8));
        left.addView(heroCard, fillParams(land));

        left.addView(vspace(8));
        left.addView(makeSpecRow(
                "TARGET BAND", "13.5 – 21.5 kHz",
                "AI ADAPTIVE", "Auto 5-Class",
                "CPU LOAD", "1.07% RT f64"));

        // Right pane: AI Auto + Sony F76 Restoration Strength
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);

        LinearLayout lvlCard = makeCard();
        LinearLayout dseeHdr = new LinearLayout(this);
        dseeHdr.setOrientation(LinearLayout.HORIZONTAL);
        dseeHdr.setGravity(Gravity.CENTER_VERTICAL);
        dseeHdr.addView(makeSectionLabel("RESTORATION STRENGTH (F76)"),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        dseeAutoBtn = makeMiniBtn("Auto (AI)", 92, 34);
        dseeAutoBtn.setContentDescription("Enable AI Adaptive Auto mode for Sony DSEE HX");
        dseeAutoBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!rustDsp.state.powerOn) return;
                rustDsp.state.setDseeAuto(true);
                rustDsp.state.setDseeOn(true);
                rustDsp.pushAll(true);
                updateTelemetryPolling();
                refreshUi();
            }
        });
        dseeHdr.addView(dseeAutoBtn);
        lvlCard.addView(dseeHdr);

        dseeStreamBadge = makeStreamBadge();
        lvlCard.addView(dseeStreamBadge, topGap(6));

        for (int row = 0; row < 2; row++) {
            LinearLayout r = new LinearLayout(this);
            r.setOrientation(LinearLayout.HORIZONTAL);
            for (int c = 0; c < 2; c++) {
                final int idx = row * 2 + c;
                final int level = AudioEnginesState.DSEE_LEVELS[idx];
                LinearLayout tile = makeOptionTile(
                        AudioEnginesState.DSEE_LEVEL_NAMES[idx] + " · Lv " + level,
                        AudioEnginesState.DSEE_LEVEL_DESCS[idx]);
                dseeLevelTiles[idx] = tile;
                dseeLevelTitles[idx] = (TextView) tile.getTag(TAG_PRIMARY);
                dseeLevelSubs[idx] = (TextView) tile.getTag(TAG_SECONDARY);
                dseeLevelBadges[idx] = (TextView) tile.getTag(TAG_BADGE);
                tile.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (!rustDsp.state.powerOn) return;
                        rustDsp.state.aiDirectorAuto = false;
                        rustDsp.state.setDseeAuto(false);
                        rustDsp.state.setDseeLevel(level);
                        rustDsp.state.setDseeOn(true);
                        rustDsp.pushAll(true);
                        updateTelemetryPolling();
                        refreshUi();
                    }
                });
                LinearLayout.LayoutParams lpTile = new LinearLayout.LayoutParams(
                        0, land ? ViewGroup.LayoutParams.MATCH_PARENT : dp(58), 1f);
                if (c == 0) lpTile.rightMargin = dp(8);
                r.addView(tile, lpTile);
            }
            LinearLayout.LayoutParams lpRow = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    land ? 0 : ViewGroup.LayoutParams.WRAP_CONTENT, land ? 1f : 0f);
            lpRow.topMargin = dp(8);
            lvlCard.addView(r, lpRow);
        }
        right.addView(lvlCard, fillParams(land));
        return combinePanes(left, right, land, 0.46f);
    }

    private View buildRustHfPane(boolean land) {
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);

        LinearLayout heroCard = makeCard();
        heroCard.setPadding(dp(12), dp(11), dp(12), dp(11));
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        ImageView iv = new ImageView(this);
        iv.setImageDrawable(new CieloIcons.VectorIcon(CieloIcons.RUST_HF, COL_AA, dp(1.8f)));
        markDecorative(iv);
        LinearLayout.LayoutParams lpIv = new LinearLayout.LayoutParams(dp(18), dp(18));
        lpIv.rightMargin = dp(7);
        hdr.addView(iv, lpIv);
        hdr.addView(makeSectionLabel("CLEAN-ROOM RUST HF · PURE no_std"),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        heroCard.addView(hdr);

        TextView title = new TextView(this);
        title.setText("Adaptive High-Frequency Harmonic Restorer");
        title.setTextColor(COL_TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        heroCard.addView(title, topGap(6));

        heroCard.addView(makeBodyText(
                "Pure Rust harmonic synthesizer with zero latency. Extracts 6–11 kHz musical detail to generate smooth 2nd and 3rd upper harmonics above 13.5 kHz so cymbals and vocals stay crisp without harshness.",
                11.6f), topGap(8));

        if (land) heroCard.addView(new View(this), new LinearLayout.LayoutParams(1, 0, 1f));
        heroCard.addView(makeCalloutBanner(
                "Runs post-surround at 0.0 ms latency. Auto (AI) dynamically adapts to Speech, Hi-Res, and Lossy streams."), topGap(8));
        left.addView(heroCard, fillParams(land));

        left.addView(vspace(8));
        left.addView(makeSpecRow(
                "LATENCY", "0.0 ms Real-Time",
                "AI ADAPTIVE", "Auto 5-Class",
                "CPU LOAD", "0.24% RT Rust"));

        // Right pane: AI Auto + Intensity Selector
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);

        LinearLayout lvlCard = makeCard();
        LinearLayout rustHdr = new LinearLayout(this);
        rustHdr.setOrientation(LinearLayout.HORIZONTAL);
        rustHdr.setGravity(Gravity.CENTER_VERTICAL);
        rustHdr.addView(makeSectionLabel("RESTORATION INTENSITY"),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        rustHfAutoBtn = makeMiniBtn("Auto (AI)", 92, 34);
        rustHfAutoBtn.setContentDescription("Enable AI Adaptive Auto mode for Clean-Room Rust HF");
        rustHfAutoBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!rustDsp.state.powerOn) return;
                rustDsp.state.setRustHfAuto(true);
                rustDsp.state.setRustHfOn(true);
                rustDsp.pushAll(true);
                updateTelemetryPolling();
                refreshUi();
            }
        });
        rustHdr.addView(rustHfAutoBtn);
        lvlCard.addView(rustHdr);

        rustHfStreamBadge = makeStreamBadge();
        lvlCard.addView(rustHfStreamBadge, topGap(6));

        for (int row = 0; row < 2; row++) {
            LinearLayout r = new LinearLayout(this);
            r.setOrientation(LinearLayout.HORIZONTAL);
            for (int c = 0; c < 2; c++) {
                final int idx = row * 2 + c;
                final int pct = AudioEnginesState.RUST_HF_PCTS[idx];
                LinearLayout tile = makeOptionTile(
                        AudioEnginesState.RUST_HF_NAMES[idx] + " · " + pct + "%",
                        AudioEnginesState.RUST_HF_DESCS[idx]);
                rustHfLevelTiles[idx] = tile;
                rustHfLevelTitles[idx] = (TextView) tile.getTag(TAG_PRIMARY);
                rustHfLevelSubs[idx] = (TextView) tile.getTag(TAG_SECONDARY);
                rustHfLevelBadges[idx] = (TextView) tile.getTag(TAG_BADGE);
                tile.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (!rustDsp.state.powerOn) return;
                        rustDsp.state.aiDirectorAuto = false;
                        rustDsp.state.setRustHfAuto(false);
                        rustDsp.state.setRustHfPct(pct);
                        rustDsp.state.setRustHfOn(true);
                        rustDsp.pushAll(true);
                        updateTelemetryPolling();
                        refreshUi();
                    }
                });
                LinearLayout.LayoutParams lpTile = new LinearLayout.LayoutParams(
                        0, land ? ViewGroup.LayoutParams.MATCH_PARENT : dp(58), 1f);
                if (c == 0) lpTile.rightMargin = dp(8);
                r.addView(tile, lpTile);
            }
            LinearLayout.LayoutParams lpRow = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    land ? 0 : ViewGroup.LayoutParams.WRAP_CONTENT, land ? 1f : 0f);
            lpRow.topMargin = dp(8);
            lvlCard.addView(r, lpRow);
        }
        right.addView(lvlCard, fillParams(land));
        return combinePanes(left, right, land, 0.46f);
    }

    // --- Layout & Widget Builders ---
    private View combinePanes(LinearLayout left, LinearLayout right, boolean land, float leftWeight) {
        LinearLayout body = new LinearLayout(this);
        if (land) {
            body.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams lpL = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, leftWeight);
            lpL.rightMargin = dp(8);
            body.addView(left, lpL);
            body.addView(right, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f - leftWeight));
        } else {
            body.setOrientation(LinearLayout.VERTICAL);
            body.addView(left, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            body.addView(vspace(10));
            body.addView(right, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        return body;
    }

    private TextView[] buildEqHeader(LinearLayout card, String title, final CieloEqView targetEq,
                                     View.OnClickListener onToggle, View.OnClickListener onFlat,
                                     View.OnClickListener onReset) {
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        hdr.addView(makeSectionLabel(title), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView eqBtn = makeMiniBtn("EQ OFF", 60, 32);
        eqBtn.setContentDescription("Toggle graphic equalizer");
        eqBtn.setOnClickListener(onToggle);
        hdr.addView(eqBtn, rightGap(5));

        TextView minus = makeMiniBtn("-1", 36, 32);
        minus.setContentDescription("Decrease selected band by 1 dB");
        minus.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { targetEq.nudgeSelectedBand(-1.0f); }
        });
        hdr.addView(minus, rightGap(5));

        TextView plus = makeMiniBtn("+1", 36, 32);
        plus.setContentDescription("Increase selected band by 1 dB");
        plus.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { targetEq.nudgeSelectedBand(1.0f); }
        });
        hdr.addView(plus, rightGap(5));

        TextView flat = makeMiniBtn("Flat", 46, 32);
        flat.setContentDescription("Flatten all EQ bands to 0 dB");
        flat.setOnClickListener(onFlat);
        hdr.addView(flat, rightGap(5));

        TextView reset = makeMiniBtn("Reset", 50, 32);
        reset.setContentDescription("Reset to default flat settings");
        reset.setOnClickListener(onReset);
        hdr.addView(reset);

        card.addView(hdr, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return new TextView[]{eqBtn, minus, plus, flat, reset};
    }

    private LinearLayout makeProcRow(View c1, View c2, View c3) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams p1 = new LinearLayout.LayoutParams(0, dp(60), 1f); p1.rightMargin = dp(8);
        LinearLayout.LayoutParams p2 = new LinearLayout.LayoutParams(0, dp(60), 1f); p2.rightMargin = dp(8);
        LinearLayout.LayoutParams p3 = new LinearLayout.LayoutParams(0, dp(60), 1f);
        row.addView(c1, p1);
        row.addView(c2, p2);
        row.addView(c3, p3);
        return row;
    }

    private LinearLayout makeSpecRow(String k1, String v1, String k2, String v2, String k3, String v3) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        String[] ks = {k1, k2, k3};
        String[] vs = {v1, v2, v3};
        for (int i = 0; i < 3; i++) {
            LinearLayout c = makeCard();
            c.setGravity(Gravity.CENTER_VERTICAL);
            c.addView(makeSectionLabel(ks[i]));
            TextView tv = new TextView(this);
            tv.setText(vs[i]);
            tv.setTextColor(COL_TEXT);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            tv.setTypeface(Typeface.DEFAULT_BOLD);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            c.addView(tv, topGap(3));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(56), 1f);
            if (i < 2) lp.rightMargin = dp(8);
            row.addView(c, lp);
        }
        return row;
    }

    private LinearLayout buildProcCard(int iconKind, String title, String subtitle, boolean wideSwitch) {
        LinearLayout card = new LinearLayout(this);
        card.setPadding(dp(11), dp(7), dp(11), dp(7));
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setClickable(true);
        card.setFocusable(true);

        if (wideSwitch) {
            // Cockpit horizontal toggle card with explicit right-side ON/OFF pill switch
            card.setOrientation(LinearLayout.HORIZONTAL);
            ImageView iv = new ImageView(this);
            iv.setImageDrawable(new CieloIcons.VectorIcon(iconKind, COL_MUTED, dp(1.8f)));
            markDecorative(iv);
            LinearLayout.LayoutParams lpIv = new LinearLayout.LayoutParams(dp(20), dp(20));
            lpIv.rightMargin = dp(10);
            card.addView(iv, lpIv);

            LinearLayout textCol = new LinearLayout(this);
            textCol.setOrientation(LinearLayout.VERTICAL);
            TextView tvTitle = new TextView(this);
            tvTitle.setText(title);
            tvTitle.setTextColor(COL_TEXT);
            tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
            tvTitle.setSingleLine(true);
            textCol.addView(tvTitle);

            TextView tvSub = new TextView(this);
            tvSub.setText(subtitle);
            tvSub.setTextColor(COL_MUTED);
            tvSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.2f);
            tvSub.setSingleLine(true);
            tvSub.setEllipsize(TextUtils.TruncateAt.END);
            textCol.addView(tvSub, topGap(2));
            card.addView(textCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView tvState = new TextView(this);
            tvState.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            tvState.setTypeface(Typeface.DEFAULT_BOLD);
            tvState.setGravity(Gravity.CENTER);
            tvState.setSingleLine(true);
            tvState.setPadding(dp(12), dp(6), dp(12), dp(6));
            card.addView(tvState, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            card.setTag(TAG_ICON, iv);
            card.setTag(TAG_PRIMARY, tvState);
            return card;
        }

        card.setOrientation(LinearLayout.VERTICAL);
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        ImageView iv = new ImageView(this);
        iv.setImageDrawable(new CieloIcons.VectorIcon(iconKind, COL_MUTED, dp(1.8f)));
        markDecorative(iv);
        LinearLayout.LayoutParams lpIv = new LinearLayout.LayoutParams(dp(15), dp(15));
        lpIv.rightMargin = dp(6);
        top.addView(iv, lpIv);

        TextView tvTitle = new TextView(this);
        tvTitle.setText(title);
        tvTitle.setTextColor(COL_TEXT);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tvTitle.setSingleLine(true);
        top.addView(tvTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(top);

        TextView tvSub = new TextView(this);
        tvSub.setText(subtitle);
        tvSub.setTextColor(COL_MUTED);
        tvSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        tvSub.setSingleLine(true);
        tvSub.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(tvSub, topGap(2));

        TextView tvState = new TextView(this);
        tvState.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.2f);
        tvState.setTypeface(Typeface.DEFAULT_BOLD);
        tvState.setSingleLine(true);
        card.addView(tvState, topGap(2));

        card.setTag(TAG_ICON, iv);
        card.setTag(TAG_PRIMARY, tvState);
        return card;
    }

    private LinearLayout makeOptionTile(String title, String subtitle) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER_VERTICAL);
        tile.setPadding(dp(12), dp(10), dp(12), dp(10));
        tile.setMinimumHeight(dp(56));
        tile.setClickable(true);
        tile.setFocusable(true);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView tvTitle = new TextView(this);
        tvTitle.setText(title);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tvTitle.setSingleLine(true);
        tvTitle.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(tvTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView badge = new TextView(this);
        badge.setText("ACTIVE");
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.8f);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setTextColor(COL_AA_INK);
        badge.setPadding(dp(6), dp(2), dp(6), dp(2));
        badge.setBackgroundDrawable(CieloIcons.roundRect(COL_AA, COL_AA, 0, dp(99)));
        badge.setVisibility(View.GONE);
        top.addView(badge);
        tile.addView(top);

        TextView tvSub = new TextView(this);
        tvSub.setText(subtitle);
        tvSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        tvSub.setSingleLine(true);
        tvSub.setEllipsize(TextUtils.TruncateAt.END);
        tile.addView(tvSub, topGap(4));

        tile.setTag(TAG_PRIMARY, tvTitle);
        tile.setTag(TAG_SECONDARY, tvSub);
        tile.setTag(TAG_BADGE, badge);
        return tile;
    }

    private LinearLayout makeIconTile(String label) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.HORIZONTAL);
        tile.setGravity(Gravity.CENTER_VERTICAL);
        tile.setPadding(dp(10), dp(5), dp(8), dp(5));
        tile.setMinimumHeight(dp(38));
        tile.setClickable(true);
        tile.setFocusable(true);
        ImageView iv = new ImageView(this);
        markDecorative(iv);
        LinearLayout.LayoutParams lpIv = new LinearLayout.LayoutParams(dp(16), dp(16));
        lpIv.rightMargin = dp(7);
        tile.addView(iv, lpIv);
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tile.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tile.setTag(TAG_ICON, iv);
        tile.setTag(TAG_PRIMARY, tv);
        return tile;
    }

    private TextView makeCalloutBanner(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(COL_MUTED);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.2f);
        tv.setLineSpacing(dp(2), 1.0f);
        tv.setPadding(dp(10), dp(7), dp(10), dp(7));
        tv.setBackgroundDrawable(CieloIcons.roundRect(COL_WELL, COL_EDGE, dp(1), dp(8)));
        return tv;
    }

    private TextView makeStreamBadge() {
        TextView tv = new TextView(this);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setPadding(dp(9), dp(4), dp(9), dp(4));
        return tv;
    }

    private LinearLayout makeSegContainer() {
        LinearLayout seg = new LinearLayout(this);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setBackgroundDrawable(CieloIcons.roundRect(COL_WELL, COL_EDGE, dp(1), dp(9)));
        seg.setPadding(dp(3), dp(3), dp(3), dp(3));
        return seg;
    }

    private TextView makeSegBtn(String label, int heightDp) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setGravity(Gravity.CENTER);
        b.setSingleLine(true);
        b.setMinimumHeight(dp(heightDp));
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundDrawable(CieloIcons.roundRect(COL_CARD, COL_EDGE, dp(1), dp(12)));
        card.setPadding(dp(10), dp(8), dp(10), dp(8));
        return card;
    }

    private TextView makeSectionLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(COL_MUTED);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        return tv;
    }

    private TextView makeBodyText(String text, float sp) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(COL_BODY);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setLineSpacing(dp(3), 1.0f);
        return tv;
    }

    private TextView makeMiniBtn(String text, int minWdp, int heightDp) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(COL_BODY);
        b.setGravity(Gravity.CENTER);
        b.setSingleLine(true);
        b.setMinimumWidth(dp(minWdp));
        b.setMinimumHeight(dp(heightDp));
        b.setPadding(dp(7), dp(4), dp(7), dp(4));
        b.setBackgroundDrawable(CieloIcons.pressable(COL_WELL, COL_WELL_PRESS, COL_EDGE, COL_EDGE_HI, dp(1), dp(8)));
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    private View vspace(int dpVal) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(dpVal)));
        return v;
    }

    private LinearLayout.LayoutParams topGap(int dpVal) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(dpVal);
        return lp;
    }

    private LinearLayout.LayoutParams rightGap(int dpVal) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(dpVal);
        return lp;
    }

    private LinearLayout.LayoutParams eqParams(boolean land) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, land ? 0 : dp(200), land ? 1f : 0f);
        lp.topMargin = dp(6);
        return lp;
    }

    private LinearLayout.LayoutParams fillParams(boolean land) {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                land ? 0 : ViewGroup.LayoutParams.WRAP_CONTENT, land ? 1f : 0f);
    }

    // --- UI Refresh ---
    private void refreshUi() {
        AudioEnginesState.RustDspState rs = rustDsp.state;
        DolbyState.ProfileData dp = dolby.state.current();
        boolean dLive = dolby.isLiveEngine();
        boolean rLive = rustDsp.isLive();
        boolean anyLive = dLive || rLive;

        if (flatEqView != null) {
            flatEqView.setState(rs.powerOn, rs.geqOn, 0, rs.geq);
        }
        if (dolbyEqView != null) {
            dolbyEqView.setBandFreqs(dolby.bandFreqs);
            dolbyEqView.setState(rs.powerOn && rs.surroundMode == AudioEnginesState.SURROUND_DOLBY,
                    dp.geqOn, dp.ieqPreset, dp.geq);
        }

        int ackSt = flatEqAck != null ? flatEqAck.state : FlatEqBridge.ACK_NONE;
        long ackTs = flatEqAck != null ? flatEqAck.timestampMs : 0L;
        String key = activeTab + "|" + dLive + "|" + rLive + "|" + rs.powerOn
                + "|" + flatEqCtlInstalled + "|" + rs.autoFlatEqOnBoot + "|" + flatEqFeedback
                + "|" + waitingForFlatEqAck + "|" + ackSt + "|" + ackTs
                + "|" + rs.seatMode + "|" + rs.headroomIdx + "|" + rs.geqOn
                + "|" + rs.aiDirectorAuto + "|" + rs.punchPct + "|" + rs.virtualBassPct
                + "|" + rs.surroundMode + "|" + rs.neuralPct
                + "|" + rs.dseeOn + "|" + rs.dseeAuto + "|" + rs.dseeLevel
                + "|" + rs.rustHfOn + "|" + rs.rustHfAuto + "|" + rs.rustHfPct
                + "|D:" + dolby.state.selectedProfile + "," + dp.geqOn + "," + dp.ieqPreset
                + "," + dp.surroundOn + "," + dp.dialogueOn + "," + dp.levelerOn;
        if (key.equals(lastUiKey)) return;
        lastUiKey = key;

        // Header Tabs (Dual-Accent OLED: Warm Amber for AI Studio, Cielo Teal for audio engines)
        for (int i = 0; i < TAB_COUNT; i++) {
            boolean sel = (i == activeTab);
            boolean isAiTab = (i == TAB_AI_STUDIO);
            tabBtns[i].setSelected(sel);
            if (sel) {
                int bg = isAiTab ? COL_AI_TONAL : COL_AA_TONAL;
                int stroke = isAiTab ? COL_AI : COL_AA;
                int fg = isAiTab ? COL_AI_FG : COL_AA;
                tabBtns[i].setBackgroundDrawable(CieloIcons.roundRect(bg, stroke, dp(1), dp(7)));
                tabIcons[i].setImageDrawable(new CieloIcons.VectorIcon(TAB_ICONS[i], fg, dp(1.8f)));
                tabLabels[i].setTextColor(fg);
            } else {
                tabBtns[i].setBackgroundDrawable(CieloIcons.pressable(0x00000000, COL_WELL_PRESS, 0x00000000, COL_EDGE_HI, dp(1), dp(7)));
                tabIcons[i].setImageDrawable(new CieloIcons.VectorIcon(TAB_ICONS[i], COL_MUTED, dp(1.8f)));
                tabLabels[i].setTextColor(COL_MUTED);
            }
        }

        // Engine Badge
        if (anyLive) {
            engineBadge.setText(dLive && rLive ? "DSP LIVE" : (rLive ? "RUST LIVE" : "DAX1 LIVE"));
            engineBadge.setTextColor(COL_PASS_FG);
            engineBadge.setBackgroundDrawable(CieloIcons.roundRect(COL_PASS_BG, COL_PASS_STROKE, dp(1), dp(99)));
        } else {
            engineBadge.setText("PREVIEW");
            engineBadge.setTextColor(COL_WARN_FG);
            engineBadge.setBackgroundDrawable(CieloIcons.roundRect(COL_WARN_BG, COL_WARN_STROKE, dp(1), dp(99)));
        }

        // Master Power Pill
        if (rs.powerOn) {
            powerBtn.setBackgroundDrawable(CieloIcons.pressable(COL_AA, COL_AA_PRESS, COL_AA, COL_AA_PRESS, 0, dp(99)));
            powerIcon.setImageDrawable(new CieloIcons.VectorIcon(CieloIcons.POWER, COL_AA_INK, dp(2.0f)));
            powerLabel.setText("ON");
            powerLabel.setTextColor(COL_AA_INK);
        } else {
            powerBtn.setBackgroundDrawable(CieloIcons.pressable(COL_WELL, COL_WELL_PRESS, COL_EDGE_HI, COL_EDGE_HI, dp(1), dp(99)));
            powerIcon.setImageDrawable(new CieloIcons.VectorIcon(CieloIcons.POWER, COL_MUTED, dp(2.0f)));
            powerLabel.setText("OFF");
            powerLabel.setTextColor(COL_MUTED);
        }

        refreshAiStudioTab(rs);
        refreshFlatEqTab(rs);
        refreshSurroundTab(rs, dp);
        refreshHfRestoreTab(rs);
    }

    private void refreshAiStudioTab(AudioEnginesState.RustDspState rs) {
        boolean pwr = rs.powerOn;
        boolean aiAuto = pwr && rs.aiDirectorAuto;

        if (aiAuto) {
            aiModePill.setText("AUTO AI");
            aiModePill.setTextColor(COL_AI_FG);
            aiModePill.setBackgroundDrawable(CieloIcons.roundRect(COL_AI_TONAL, COL_AI_STROKE, dp(1), dp(99)));
        } else if (pwr) {
            aiModePill.setText("MANUAL");
            aiModePill.setTextColor(COL_AA);
            aiModePill.setBackgroundDrawable(CieloIcons.roundRect(COL_AA_TONAL, COL_AA_STROKE, dp(1), dp(99)));
        } else {
            aiModePill.setText("STANDBY");
            aiModePill.setTextColor(COL_MUTED);
            aiModePill.setBackgroundDrawable(CieloIcons.roundRect(COL_WELL, COL_EDGE, dp(1), dp(99)));
        }

        aiAutoToggleBtn.setEnabled(pwr);
        aiAutoToggleBtn.setSelected(aiAuto);
        aiAutoToggleBtn.setAlpha(pwr ? 1f : 0.45f);
        if (aiAuto) {
            aiAutoToggleBtn.setText("AI Auto Director · ON");
            aiAutoToggleBtn.setTextColor(COL_AI_INK);
            aiAutoToggleBtn.setBackgroundDrawable(CieloIcons.pressable(COL_AI, COL_AI_PRESS, COL_AI, COL_AI_PRESS, 0, dp(9)));
        } else {
            aiAutoToggleBtn.setText("Enable AI Auto Director");
            aiAutoToggleBtn.setTextColor(pwr ? COL_AI_FG : COL_DISABLED);
            aiAutoToggleBtn.setBackgroundDrawable(CieloIcons.pressable(COL_AI_TONAL, COL_WELL_PRESS, COL_AI_STROKE, COL_AI, dp(1), dp(9)));
        }

        int activeProfile = rs.getActiveQuickProfile();
        for (int i = 0; i < 4; i++) {
            boolean sel = pwr && (i == activeProfile);
            if (i == AudioEnginesState.PROFILE_AUTO_AI) {
                styleAiOptionTile(quickProfileTiles[i], quickProfileTitles[i], quickProfileSubs[i], quickProfileBadges[i], sel, pwr);
            } else {
                styleOptionTile(quickProfileTiles[i], quickProfileTitles[i], quickProfileSubs[i], quickProfileBadges[i], sel, pwr);
            }
        }

        // Dynamic Punch badge & 4-way selector (Neutral slate on Off, Warm Amber when active)
        int punchIdx = AudioEnginesState.nearestLivelinessIndex(rs.punchPct);
        boolean punchOn = pwr && rs.punchPct > 0;
        punchValBadge.setText(punchOn ? (rs.punchPct + "% ACTIVE") : "OFF");
        punchValBadge.setTextColor(punchOn ? COL_AI_FG : COL_MUTED);
        punchValBadge.setBackgroundDrawable(CieloIcons.roundRect(
                punchOn ? COL_AI_TONAL : COL_WELL, punchOn ? COL_AI_STROKE : COL_EDGE, dp(1), dp(99)));
        styleSegGroupAccent(punchBtns, punchIdx, pwr,
                punchIdx > 0 ? COL_AI_TONAL : COL_WELL_PRESS,
                punchIdx > 0 ? COL_AI : COL_EDGE_HI,
                punchIdx > 0 ? COL_AI_FG : COL_TEXT);

        // Virtual Sub-Bass badge & 4-way selector (Neutral slate on Off, Indigo when active)
        int vbIdx = AudioEnginesState.nearestLivelinessIndex(rs.virtualBassPct);
        boolean vbOn = pwr && rs.virtualBassPct > 0;
        subBassValBadge.setText(vbOn ? (rs.virtualBassPct + "% ACTIVE") : "OFF");
        subBassValBadge.setTextColor(vbOn ? 0xFFA5B4FC : COL_MUTED);
        subBassValBadge.setBackgroundDrawable(CieloIcons.roundRect(
                vbOn ? 0xFF1E1B4B : COL_WELL, vbOn ? 0xFF4F46E5 : COL_EDGE, dp(1), dp(99)));
        styleSegGroupAccent(virtualBassBtns, vbIdx, pwr,
                vbIdx > 0 ? 0xFF1E1B4B : COL_WELL_PRESS,
                vbIdx > 0 ? 0xFF818CF8 : COL_EDGE_HI,
                vbIdx > 0 ? 0xFFA5B4FC : COL_TEXT);

        // 4-Stage Interactive Signal Chain: [Flat EQ] > [Surround] > [Liveliness] > [HF Restore]
        chainPills[0].setText("Flat EQ");
        styleChainPill(chainPills[0], true, true);
        chainPills[1].setText(rs.getActiveSurroundSummary());
        styleChainPill(chainPills[1], pwr && rs.surroundMode != AudioEnginesState.SURROUND_OFF, true);
        chainPills[2].setText(rs.getActiveLivelinessSummary());
        styleChainPill(chainPills[2], pwr && (rs.aiDirectorAuto || rs.punchPct > 0 || rs.virtualBassPct > 0), false);
        chainPills[3].setText(rs.getActiveHfSummary());
        styleChainPill(chainPills[3], pwr && (rs.dseeOn || rs.rustHfOn), true);

        updateStreamBadges(rs);
    }

    private void refreshFlatEqTab(AudioEnginesState.RustDspState rs) {
        if (waitingForFlatEqAck) {
            flatEqStatusPill.setText("SENDING...");
            flatEqStatusPill.setTextColor(COL_AA);
            flatEqStatusPill.setBackgroundDrawable(CieloIcons.roundRect(COL_AA_TONAL, COL_AA_STROKE, dp(1), dp(99)));
            flatEqSubText.setText("Waiting for MY16ADA sub-CPU ACK...");
        } else if (flatEqAck != null && flatEqAck.state == FlatEqBridge.ACK_OK) {
            flatEqStatusPill.setText("FLAT EQ · ACK OK");
            flatEqStatusPill.setTextColor(COL_PASS_FG);
            flatEqStatusPill.setBackgroundDrawable(CieloIcons.roundRect(COL_PASS_BG, COL_PASS_STROKE, dp(1), dp(99)));
            flatEqSubText.setText("MY16ADA sub-CPU confirmed (status=0) at " + flatEqAck.formatTime());
        } else if (flatEqAck != null && flatEqAck.state == FlatEqBridge.ACK_FAILED) {
            flatEqStatusPill.setText("ACK FAILED");
            flatEqStatusPill.setTextColor(COL_WARN_FG);
            flatEqStatusPill.setBackgroundDrawable(CieloIcons.roundRect(COL_WARN_BG, COL_WARN_STROKE, dp(1), dp(99)));
            flatEqSubText.setText("MY16ADA sub-CPU status=" + flatEqAck.status
                    + " at " + flatEqAck.formatTime() + " · Tap Apply to retry");
        } else if (flatEqCtlInstalled) {
            flatEqStatusPill.setText("SUB-CPU READY");
            flatEqStatusPill.setTextColor(COL_PASS_FG);
            flatEqStatusPill.setBackgroundDrawable(CieloIcons.roundRect(COL_PASS_BG, COL_PASS_STROKE, dp(1), dp(99)));
            flatEqSubText.setText(flatEqFeedback);
        } else {
            flatEqStatusPill.setText("FLAT BASE");
            flatEqStatusPill.setTextColor(COL_AA);
            flatEqStatusPill.setBackgroundDrawable(CieloIcons.roundRect(COL_AA_TONAL, COL_AA_STROKE, dp(1), dp(99)));
            flatEqSubText.setText(flatEqFeedback);
        }
        flatEqApplyBtn.setTextColor(COL_AA_INK);
        flatEqApplyBtn.setBackgroundDrawable(CieloIcons.pressable(COL_AA, COL_AA_PRESS, COL_AA, COL_AA_PRESS, 0, dp(9)));

        flatEqAutoBtn.setText(rs.autoFlatEqOnBoot ? "Boot: ON" : "Boot: OFF");
        flatEqAutoBtn.setTextColor(rs.autoFlatEqOnBoot ? COL_AA : COL_MUTED);
        flatEqAutoBtn.setBackgroundDrawable(CieloIcons.pressable(
                rs.autoFlatEqOnBoot ? COL_AA_TONAL : COL_WELL, COL_WELL_PRESS,
                rs.autoFlatEqOnBoot ? COL_AA_STROKE : COL_EDGE, COL_EDGE_HI, dp(1), dp(9)));

        int seatIdx = (rs.seatMode == AudioEnginesState.RustDspState.SEAT_DRIVER) ? 1
                : (rs.seatMode == AudioEnginesState.RustDspState.SEAT_PASSENGER ? 2 : 0);
        styleSegGroup(seatBtns, seatIdx, rs.powerOn);
        styleSegGroup(hrBtns, rs.headroomIdx, rs.powerOn);
        seatDelayLabel.setText("TA: " + rs.getSeatDelayLabel()
                + "  ·  " + (chainStatus.civicDspInConf ? "Rust DSP Registered" : "Local Preview"));
        styleEqCtrls(flatEqToggleBtn, flatEqMinusBtn, flatEqPlusBtn, flatEqZeroBtn, flatEqResetBtn,
                rs.powerOn, rs.geqOn, "EQ ON", "EQ OFF");
    }

    private void refreshSurroundTab(AudioEnginesState.RustDspState rs, DolbyState.ProfileData pd) {
        boolean pwr = rs.powerOn;
        styleSegGroup(surroundModeBtns, rs.surroundMode, pwr);
        surroundOffPane.setVisibility(rs.surroundMode == AudioEnginesState.SURROUND_OFF ? View.VISIBLE : View.GONE);
        surroundDolbyPane.setVisibility(rs.surroundMode == AudioEnginesState.SURROUND_DOLBY ? View.VISIBLE : View.GONE);
        surroundDtsPane.setVisibility(rs.surroundMode == AudioEnginesState.SURROUND_DTS_NEURAL ? View.VISIBLE : View.GONE);

        // Dolby Atmos sub-pane
        boolean dolbyOn = pwr && rs.surroundMode == AudioEnginesState.SURROUND_DOLBY;
        for (int i = 0; i < DolbyState.PROFILE_COUNT; i++) {
            boolean active = (i == dolby.state.selectedProfile) && dolbyOn;
            profileLabels[i].setText(dolby.profileNames[i]);
            profileTiles[i].setEnabled(dolbyOn);
            profileTiles[i].setSelected(active);
            profileTiles[i].setAlpha(dolbyOn ? 1f : 0.50f);
            if (active) {
                profileTiles[i].setBackgroundDrawable(CieloIcons.pressable(COL_AA_TONAL, COL_WELL_PRESS, COL_AA, COL_AA, dp(1), dp(10)));
                profileIcons[i].setImageDrawable(new CieloIcons.VectorIcon(PROFILE_ICONS[i], COL_AA, dp(1.8f)));
                profileLabels[i].setTextColor(COL_TEXT);
            } else {
                profileTiles[i].setBackgroundDrawable(CieloIcons.pressable(COL_WELL, COL_WELL_PRESS, COL_EDGE, COL_EDGE_HI, dp(1), dp(10)));
                profileIcons[i].setImageDrawable(new CieloIcons.VectorIcon(PROFILE_ICONS[i], dolbyOn ? COL_MUTED : COL_DISABLED, dp(1.8f)));
                profileLabels[i].setTextColor(dolbyOn ? COL_BODY : COL_DISABLED);
            }
        }
        styleSegGroup(ieqBtns, pd.ieqPreset, dolbyOn);
        styleEqCtrls(dolbyGeqBtn, dolbyMinusBtn, dolbyPlusBtn, dolbyFlatBtn, dolbyResetBtn, dolbyOn, pd.geqOn, "EQ ON", "EQ OFF");
        styleProcCard(dSurCard, dSurIcon, dSurState, CieloIcons.SURROUND, dolbyOn, pd.surroundOn, "ON", "OFF", false, false);
        styleProcCard(dDlgCard, dDlgIcon, dDlgState, CieloIcons.DIALOGUE, dolbyOn, pd.dialogueOn, "ON", "OFF", false, false);
        styleProcCard(dLvlCard, dLvlIcon, dLvlState, CieloIcons.LEVELER, dolbyOn, pd.levelerOn, "ON · -3dB", "OFF", true, false);

        // DTS Neural sub-pane
        boolean dtsOn = pwr && rs.surroundMode == AudioEnginesState.SURROUND_DTS_NEURAL;
        dtsActiveValue.setText(dtsOn ? ("ACTIVE · " + rs.neuralPct + "%") : "STANDBY");
        for (int i = 0; i < 4; i++) {
            boolean sel = dtsOn && (rs.neuralPct == AudioEnginesState.NEURAL_PRESET_PCTS[i]);
            styleOptionTile(dtsLevelTiles[i], dtsLevelTitles[i], dtsLevelSubs[i], dtsLevelBadges[i], sel, pwr);
        }
    }

    private void refreshHfRestoreTab(AudioEnginesState.RustDspState rs) {
        boolean pwr = rs.powerOn;
        int hfMode = rs.getHfMode();
        styleSegGroup(hfModeBtns, hfMode, pwr);
        hfOffPane.setVisibility(hfMode == AudioEnginesState.HF_MODE_OFF ? View.VISIBLE : View.GONE);
        hfDseePane.setVisibility(hfMode == AudioEnginesState.HF_MODE_DSEE ? View.VISIBLE : View.GONE);
        hfRustPane.setVisibility(hfMode == AudioEnginesState.HF_MODE_RUST ? View.VISIBLE : View.GONE);

        // Sony DSEE HX sub-pane
        boolean dseeOn = pwr && rs.dseeOn;
        styleAutoBtn(dseeAutoBtn, dseeOn && rs.dseeAuto, pwr);
        for (int i = 0; i < 4; i++) {
            boolean sel = dseeOn && !rs.dseeAuto && (rs.dseeLevel == AudioEnginesState.DSEE_LEVELS[i]);
            styleOptionTile(dseeLevelTiles[i], dseeLevelTitles[i], dseeLevelSubs[i], dseeLevelBadges[i], sel, pwr);
        }

        // Clean-Room Rust HF sub-pane
        boolean rustOn = pwr && rs.rustHfOn && !rs.dseeOn;
        styleAutoBtn(rustHfAutoBtn, rustOn && rs.rustHfAuto, pwr);
        for (int i = 0; i < 4; i++) {
            boolean sel = rustOn && !rs.rustHfAuto && (rs.rustHfPct == AudioEnginesState.RUST_HF_PCTS[i]);
            styleOptionTile(rustHfLevelTiles[i], rustHfLevelTitles[i], rustHfLevelSubs[i], rustHfLevelBadges[i], sel, pwr);
        }
        updateStreamBadges(rs);
    }

    private void styleAutoBtn(TextView btn, boolean active, boolean pwr) {
        if (btn == null) return;
        btn.setEnabled(pwr);
        btn.setSelected(active && pwr);
        btn.setAlpha(pwr ? 1f : 0.45f);
        if (active && pwr) {
            btn.setText("Auto (AI) · ON");
            btn.setTextColor(COL_AA_INK);
            btn.setBackgroundDrawable(CieloIcons.pressable(COL_AA, COL_AA_PRESS, COL_AA, COL_AA_PRESS, 0, dp(8)));
        } else {
            btn.setText("Auto (AI)");
            btn.setTextColor(pwr ? COL_AA : COL_DISABLED);
            btn.setBackgroundDrawable(CieloIcons.pressable(COL_WELL, COL_WELL_PRESS, COL_AA_STROKE, COL_AA, dp(1), dp(8)));
        }
    }

    private int computeDisplayHfPct(AudioEnginesState.RustDspState rs, boolean live) {
        if (!rs.powerOn) return 0;
        if (rs.isAnyHfAutoActive()) {
            return live ? AudioEnginesState.unpackTelemetryPct(lastStreamTelemetry) : 60;
        }
        if (rs.dseeOn) {
            if (rs.dseeLevel <= 8) return 100;
            if (rs.dseeLevel <= 10) return 75;
            if (rs.dseeLevel <= 12) return 50;
            return 25;
        }
        if (rs.rustHfOn) {
            return AudioEnginesState.RustDspState.clampPct(rs.rustHfPct);
        }
        return 0;
    }

    private void updateStreamBadges(AudioEnginesState.RustDspState rs) {
        boolean pwr = rs.powerOn;
        boolean live = rustDsp != null && rustDsp.isLive();

        if (aiStreamBanner != null) {
            if (!pwr) {
                aiStreamBanner.setText("Master DSP Off · Tap ON in header to engage");
                aiStreamBanner.setTextColor(COL_MUTED);
                aiStreamBanner.setBackgroundDrawable(CieloIcons.roundRect(COL_WELL, COL_EDGE, dp(1), dp(8)));
            } else if (rs.aiDirectorAuto) {
                aiStreamBanner.setText(live
                        ? AudioEnginesState.formatStreamTelemetry(lastStreamTelemetry)
                        : "AI Director Ready · Adapts HF Air, Punch & Sub-Bass");
                aiStreamBanner.setTextColor(COL_AI_FG);
                aiStreamBanner.setBackgroundDrawable(CieloIcons.roundRect(COL_AI_TONAL, COL_AI_STROKE, dp(1), dp(8)));
            } else if (rs.isAnyHfAutoActive()) {
                aiStreamBanner.setText(live
                        ? AudioEnginesState.formatStreamTelemetry(lastStreamTelemetry)
                        : ("HF Auto AI · " + rs.getActiveLivelinessSummary()));
                aiStreamBanner.setTextColor(COL_PASS_FG);
                aiStreamBanner.setBackgroundDrawable(CieloIcons.roundRect(COL_PASS_BG, COL_PASS_STROKE, dp(1), dp(8)));
            } else {
                aiStreamBanner.setText("Manual Mix · " + rs.getActiveLivelinessSummary() + " · " + rs.getActiveHfSummary());
                aiStreamBanner.setTextColor(COL_BODY);
                aiStreamBanner.setBackgroundDrawable(CieloIcons.roundRect(COL_WELL, COL_EDGE, dp(1), dp(8)));
            }
        }

        if (aiMeterView != null) {
            int hfPct = computeDisplayHfPct(rs, live);
            aiMeterView.setMeters(hfPct, rs.getEffectivePunchPct(), rs.getEffectiveVirtualBassPct(), pwr);
        }

        if (dseeStreamBadge != null) {
            if (pwr && rs.dseeOn && rs.dseeAuto) {
                dseeStreamBadge.setText(live
                        ? AudioEnginesState.formatStreamTelemetry(lastStreamTelemetry)
                        : "AI Auto Ready · Adapts to Speech, Hi-Res & Lossy");
                dseeStreamBadge.setTextColor(COL_PASS_FG);
                dseeStreamBadge.setBackgroundDrawable(CieloIcons.roundRect(COL_PASS_BG, COL_PASS_STROKE, dp(1), dp(8)));
            } else if (pwr && rs.dseeOn) {
                dseeStreamBadge.setText("Manual Sony F76 Lv " + rs.dseeLevel + " · Tap Auto (AI) for adaptive mode");
                dseeStreamBadge.setTextColor(COL_AA);
                dseeStreamBadge.setBackgroundDrawable(CieloIcons.roundRect(COL_AA_TONAL, COL_AA_STROKE, dp(1), dp(8)));
            } else {
                dseeStreamBadge.setText("Off · Tap Auto (AI) or any level below to enable");
                dseeStreamBadge.setTextColor(COL_MUTED);
                dseeStreamBadge.setBackgroundDrawable(CieloIcons.roundRect(COL_WELL, COL_EDGE, dp(1), dp(8)));
            }
        }
        if (rustHfStreamBadge != null) {
            boolean rOn = pwr && rs.rustHfOn && !rs.dseeOn;
            if (rOn && rs.rustHfAuto) {
                rustHfStreamBadge.setText(live
                        ? AudioEnginesState.formatStreamTelemetry(lastStreamTelemetry)
                        : "AI Auto Ready · Adapts to Speech, Hi-Res & Lossy");
                rustHfStreamBadge.setTextColor(COL_PASS_FG);
                rustHfStreamBadge.setBackgroundDrawable(CieloIcons.roundRect(COL_PASS_BG, COL_PASS_STROKE, dp(1), dp(8)));
            } else if (rOn) {
                rustHfStreamBadge.setText("Manual Rust HF " + rs.rustHfPct + "% · Tap Auto (AI) for adaptive mode");
                rustHfStreamBadge.setTextColor(COL_AA);
                rustHfStreamBadge.setBackgroundDrawable(CieloIcons.roundRect(COL_AA_TONAL, COL_AA_STROKE, dp(1), dp(8)));
            } else {
                rustHfStreamBadge.setText("Off · Tap Auto (AI) or any preset below to enable");
                rustHfStreamBadge.setTextColor(COL_MUTED);
                rustHfStreamBadge.setBackgroundDrawable(CieloIcons.roundRect(COL_WELL, COL_EDGE, dp(1), dp(8)));
            }
        }
    }

    private void styleSegGroup(TextView[] btns, int activeIdx, boolean pwr) {
        styleSegGroupAccent(btns, activeIdx, pwr, COL_AA_TONAL, COL_AA, COL_AA);
    }

    private void styleSegGroupAccent(TextView[] btns, int activeIdx, boolean pwr,
                                     int bgCol, int strokeCol, int textCol) {
        for (int i = 0; i < btns.length; i++) {
            boolean active = (i == activeIdx) && pwr;
            btns[i].setSelected(active);
            if (active) {
                btns[i].setBackgroundDrawable(CieloIcons.roundRect(bgCol, strokeCol, dp(1), dp(7)));
                btns[i].setTextColor(textCol);
            } else {
                btns[i].setBackgroundDrawable(CieloIcons.pressable(0x00000000, COL_WELL_PRESS, 0x00000000, COL_EDGE_HI, dp(1), dp(7)));
                btns[i].setTextColor(pwr ? COL_MUTED : COL_DISABLED);
            }
            btns[i].setEnabled(pwr);
        }
    }

    private void styleAiOptionTile(LinearLayout tile, TextView title, TextView sub, TextView badge, boolean active, boolean pwr) {
        tile.setAlpha(pwr ? 1f : 0.50f);
        tile.setEnabled(pwr);
        tile.setSelected(active && pwr);
        badge.setVisibility(active && pwr ? View.VISIBLE : View.GONE);
        if (active && pwr) {
            badge.setTextColor(COL_AI_INK);
            badge.setBackgroundDrawable(CieloIcons.roundRect(COL_AI, COL_AI, 0, dp(99)));
            tile.setBackgroundDrawable(CieloIcons.pressable(COL_AI_TONAL, COL_WELL_PRESS, COL_AI, COL_AI, dp(1), dp(11)));
            title.setTextColor(COL_AI_FG);
            sub.setTextColor(COL_BODY);
        } else {
            tile.setBackgroundDrawable(CieloIcons.pressable(COL_WELL, COL_WELL_PRESS, COL_EDGE, COL_EDGE_HI, dp(1), dp(11)));
            title.setTextColor(pwr ? COL_TEXT : COL_DISABLED);
            sub.setTextColor(COL_MUTED);
        }
    }

    private void styleOptionTile(LinearLayout tile, TextView title, TextView sub, TextView badge, boolean active, boolean pwr) {
        tile.setAlpha(pwr ? 1f : 0.50f);
        tile.setEnabled(pwr);
        tile.setSelected(active && pwr);
        badge.setVisibility(active && pwr ? View.VISIBLE : View.GONE);
        if (active && pwr) {
            tile.setBackgroundDrawable(CieloIcons.pressable(COL_AA_TONAL, COL_WELL_PRESS, COL_AA, COL_AA, dp(1), dp(11)));
            title.setTextColor(COL_AA);
            sub.setTextColor(COL_BODY);
        } else {
            tile.setBackgroundDrawable(CieloIcons.pressable(COL_WELL, COL_WELL_PRESS, COL_EDGE, COL_EDGE_HI, dp(1), dp(11)));
            title.setTextColor(pwr ? COL_TEXT : COL_DISABLED);
            sub.setTextColor(COL_MUTED);
        }
    }

    private void styleEqCtrls(TextView toggle, TextView minus, TextView plus, TextView flat, TextView reset,
                              boolean pwr, boolean eqOn, String onLbl, String offLbl) {
        toggle.setEnabled(pwr);
        minus.setEnabled(pwr && eqOn);
        plus.setEnabled(pwr && eqOn);
        flat.setEnabled(pwr);
        reset.setEnabled(pwr);
        minus.setAlpha(pwr && eqOn ? 1f : 0.45f);
        plus.setAlpha(pwr && eqOn ? 1f : 0.45f);
        flat.setAlpha(pwr ? 1f : 0.45f);
        reset.setAlpha(pwr ? 1f : 0.45f);
        if (pwr && eqOn) {
            toggle.setText(onLbl);
            toggle.setTextColor(COL_AA);
            toggle.setBackgroundDrawable(CieloIcons.pressable(COL_AA_TONAL, COL_WELL_PRESS, COL_AA, COL_AA, dp(1), dp(8)));
        } else {
            toggle.setText(offLbl);
            toggle.setTextColor(pwr ? COL_MUTED : COL_DISABLED);
            toggle.setBackgroundDrawable(CieloIcons.pressable(COL_WELL, COL_WELL_PRESS, COL_EDGE, COL_EDGE_HI, dp(1), dp(8)));
        }
    }

    private void styleChainPill(TextView tv, boolean active, boolean interactive) {
        if (active) {
            tv.setTextColor(COL_PASS_FG);
            tv.setBackgroundDrawable(interactive
                    ? CieloIcons.pressable(COL_PASS_BG, COL_WELL_PRESS, COL_PASS_STROKE, COL_PASS_FG, dp(1), dp(8))
                    : CieloIcons.roundRect(COL_PASS_BG, COL_PASS_STROKE, dp(1), dp(8)));
        } else {
            tv.setTextColor(COL_MUTED);
            tv.setBackgroundDrawable(interactive
                    ? CieloIcons.pressable(COL_WELL, COL_WELL_PRESS, COL_EDGE, COL_EDGE_HI, dp(1), dp(8))
                    : CieloIcons.roundRect(COL_WELL, COL_EDGE, dp(1), dp(8)));
        }
    }

    private void styleProcCard(LinearLayout card, ImageView icon, TextView stateTv, int iconKind,
                               boolean pwr, boolean on, String onText, String offText,
                               boolean warnWhenOn, boolean wideSwitch) {
        card.setEnabled(pwr);
        card.setSelected(pwr && on);
        card.setAlpha(pwr ? 1f : 0.50f);
        if (pwr && on) {
            int fg = warnWhenOn ? COL_WARN_FG : COL_AA;
            int bg = warnWhenOn ? COL_WARN_BG : COL_AA_TONAL;
            int st = warnWhenOn ? COL_WARN_STROKE : COL_AA;
            card.setBackgroundDrawable(CieloIcons.pressable(bg, COL_WELL_PRESS, st, fg, dp(1), dp(12)));
            icon.setImageDrawable(new CieloIcons.VectorIcon(iconKind, fg, dp(1.8f)));
            stateTv.setText(onText);
            if (wideSwitch) {
                stateTv.setTextColor(COL_AA_INK);
                stateTv.setBackgroundDrawable(CieloIcons.roundRect(fg, fg, 0, dp(99)));
            } else {
                stateTv.setTextColor(fg);
            }
        } else {
            card.setBackgroundDrawable(CieloIcons.pressable(COL_CARD, COL_WELL_PRESS, COL_EDGE, COL_EDGE_HI, dp(1), dp(12)));
            icon.setImageDrawable(new CieloIcons.VectorIcon(iconKind, COL_MUTED, dp(1.8f)));
            stateTv.setText(offText);
            if (wideSwitch) {
                stateTv.setTextColor(COL_MUTED);
                stateTv.setBackgroundDrawable(CieloIcons.roundRect(COL_WELL, COL_EDGE_HI, dp(1), dp(99)));
            } else {
                stateTv.setTextColor(COL_MUTED);
            }
        }
    }
}
