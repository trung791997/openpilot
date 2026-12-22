package com.starpilot.dolbycielo;

import android.app.Activity;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.os.Bundle;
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
 * Dolby Cielo — Unified Civic Cockpit OLED / Cielo Precision audio studio.
 * Tabs:
 *   0 = Dolby Atmos (DAX1)
 *   1 = ViPER FX (Option A — direct libv4a_fx_ics.so controller)
 *   2 = Rust DSP (Option B — pure #![no_std] libcivic_dsp.so controller)
 * Fits zero-scroll inside 800x480 landscape (2019 Civic HU, API 17) with portrait fallback.
 */
public final class MainActivity extends Activity implements DolbyBridge.Listener {
    private static final int TAB_DOLBY = 0;
    private static final int TAB_VIPER = 1;
    private static final int TAB_RUST = 2;

    // Civic Cockpit OLED / Cielo Precision tokens
    private static final int COL_BG = 0xFF070A0F;
    private static final int COL_CARD = 0xFF10151E;
    private static final int COL_WELL = 0xFF171E2B;
    private static final int COL_WELL_PRESS = 0xFF212B3D;
    private static final int COL_EDGE = 0xFF222B3A;
    private static final int COL_EDGE_HI = 0xFF334155;
    private static final int COL_TEXT = 0xFFF4F7FB;
    private static final int COL_BODY = 0xFFCBD5E1;
    private static final int COL_MUTED = 0xFF94A3B8;

    private static final int COL_AA = 0xFF5EEAD4;
    private static final int COL_AA_PRESS = 0xFF3CD4BE;
    private static final int COL_AA_INK = 0xFF041B1E;
    private static final int COL_AA_TONAL = 0xFF0B292D;
    private static final int COL_AA_STROKE = 0xFF1E5A63;

    private static final int COL_PASS_BG = 0xFF0D2B20;
    private static final int COL_PASS_STROKE = 0xFF1D5E45;
    private static final int COL_PASS_FG = 0xFF34D399;

    private static final int COL_WARN_BG = 0xFF2B1F0A;
    private static final int COL_WARN_STROKE = 0xFF614515;
    private static final int COL_WARN_FG = 0xFFFBBF24;

    private static final int[] PROFILE_ICONS = {
            CieloIcons.MOVIE, CieloIcons.MUSIC, CieloIcons.GAME,
            CieloIcons.VOICE, CieloIcons.CUSTOM, CieloIcons.CUSTOM
    };
    private static final String[] TAB_NAMES = {"Dolby", "ViPER FX", "Rust DSP"};
    private static final String[] VIPER_HR_LABELS = {"0 dB", "-1.5", "-3 dB"};
    private static final String[] RUST_HR_LABELS = {"0 dB", "-2 dB", "-3 dB"};

    private DolbyBridge dolby;
    private ViperBridge viper;
    private CivicDspBridge rustDsp;
    private DolbyBridge.ChainStatus chainStatus;

    private float density;
    private boolean isLandscape;
    private boolean resumed;
    private int activeTab = TAB_DOLBY;
    private String lastUiKey = "";

    // Header
    private final TextView[] tabBtns = new TextView[3];
    private TextView engineBadge;
    private LinearLayout powerBtn;
    private ImageView powerIcon;
    private TextView powerLabel;
    private final View[] tabBodies = new View[3];

    // Tab 0: Dolby Atmos
    private final LinearLayout[] profileTiles = new LinearLayout[DolbyState.PROFILE_COUNT];
    private final ImageView[] profileIcons = new ImageView[DolbyState.PROFILE_COUNT];
    private final TextView[] profileLabels = new TextView[DolbyState.PROFILE_COUNT];
    private final TextView[] ieqBtns = new TextView[4];
    private final TextView[] chainBadges = new TextView[3];
    private TextView dolbyGeqBtn, dolbyMinusBtn, dolbyPlusBtn, dolbyFlatBtn, dolbyResetBtn;
    private CieloEqView dolbyEqView;
    private LinearLayout dSurCard, dDlgCard, dLvlCard;
    private ImageView dSurIcon, dDlgIcon, dLvlIcon;
    private TextView dSurState, dDlgState, dLvlState;

    // Tab 1: ViPER FX (Option A)
    private final LinearLayout[] viperPresetTiles = new LinearLayout[4];
    private final TextView[] viperPresetLabels = new TextView[4];
    private TextView viperConvToggle, viperKernelBtn, viperCrossText;
    private final TextView[] viperHrBtns = new TextView[3];
    private TextView viperEqBtn, viperMinusBtn, viperPlusBtn, viperFlatBtn, viperResetBtn;
    private CieloEqView viperEqView;
    private LinearLayout vBassCard, vClrCard, vSurCard;
    private ImageView vBassIcon, vClrIcon, vSurIcon;
    private TextView vBassState, vClrState, vSurState;

    // Tab 2: Rust DSP (Option B)
    private final TextView[] rustSeatBtns = new TextView[3];
    private TextView rustSeatLabel;
    private final LinearLayout[] rustPresetTiles = new LinearLayout[AudioEnginesState.RustDspState.PRESET_NAMES.length];
    private final TextView[] rustPresetLabels = new TextView[AudioEnginesState.RustDspState.PRESET_NAMES.length];
    private final TextView[] rustHrBtns = new TextView[3];
    private TextView rustEqBtn, rustMinusBtn, rustPlusBtn, rustFlatBtn, rustResetBtn;
    private CieloEqView rustEqView;
    private LinearLayout rCabinCard, rStageCard, rSubAirCard;
    private ImageView rCabinIcon, rStageIcon, rSubAirIcon;
    private TextView rCabinState, rStageState, rSubAirState;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        density = getResources().getDisplayMetrics().density;
        dolby = new DolbyBridge(this, this);
        viper = new ViperBridge(this);
        rustDsp = DolbyEngineService.getRustDsp(this);
        chainStatus = DolbyBridge.readChainStatus();
        buildUi();
        dolby.bind();
        viper.attach();
        enforceSingleCabinEngine(true);
        refreshUi();
    }

    /**
     * Option A (ViPER4Android Civic10_Stage_TA_48k.irs) and Option B (Civic10 Rust NEON DSP)
     * both apply 1.3 ms L-channel Time Alignment, -1.0 dB L-trim, and the Civic10 cabin EQ.
     * Running both active on Session 0 simultaneously double-delays Left by 2.6 ms + -2 dB,
     * triggering the Haas effect so the driver hears audio pulled exclusively to the right speaker.
     */
    private void enforceSingleCabinEngine(boolean preferRust) {
        if (viper == null || rustDsp == null) return;
        if (viper.state.powerOn && rustDsp.state.powerOn) {
            if (preferRust && rustDsp.isLive()) {
                viper.state.powerOn = false;
                viper.pushAll(true);
            } else {
                rustDsp.state.powerOn = false;
                rustDsp.pushAll(true);
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (dolby != null && dolby.isLiveEngine() && dolby.state.powerOn && activeTab == TAB_DOLBY) {
            dolby.setVisualizerEnabled(true);
        }
        refreshUi();
    }

    @Override
    protected void onPause() {
        resumed = false;
        if (dolby != null) dolby.setVisualizerEnabled(false);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (dolby != null) dolby.unbind();
        if (viper != null) viper.release();
        // rustDsp is owned by DolbyEngineService so Session 0 Rust NEON DSP stays active in background.
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        lastUiKey = "";
        buildUi();
        refreshUi();
    }

    @Override
    public void onStateChanged() {
        if (dolby != null && dolby.isLiveEngine() && dolby.state.powerOn && resumed && activeTab == TAB_DOLBY) {
            dolby.setVisualizerEnabled(true);
        } else if (dolby != null) {
            dolby.setVisualizerEnabled(false);
        }
        refreshUi();
    }

    @Override
    public void onVisualizerFrame(float[] gainsDb, float[] excitationsDb) {
        if (dolbyEqView != null && activeTab == TAB_DOLBY) {
            dolbyEqView.setVisualizerData(gainsDb, excitationsDb);
        }
    }

    private int dp(float v) {
        return Math.round(v * density);
    }

    private void switchTab(int tab) {
        if (activeTab == tab) return;
        activeTab = tab;
        if (dolby != null) {
            dolby.setVisualizerEnabled(resumed && tab == TAB_DOLBY && dolby.isLiveEngine() && dolby.state.powerOn);
        }
        for (int i = 0; i < 3; i++) {
            if (tabBodies[i] != null) tabBodies[i].setVisibility(i == tab ? View.VISIBLE : View.GONE);
        }
        lastUiKey = "";
        refreshUi();
    }

    private void buildUi() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        isLandscape = dm.widthPixels >= dm.heightPixels;

        FrameLayout contentHost = new FrameLayout(this);
        tabBodies[TAB_DOLBY] = buildDolbyTab(isLandscape);
        tabBodies[TAB_VIPER] = buildViperTab(isLandscape);
        tabBodies[TAB_RUST] = buildRustTab(isLandscape);
        for (int i = 0; i < 3; i++) {
            tabBodies[i].setVisibility(i == activeTab ? View.VISIBLE : View.GONE);
            contentHost.addView(tabBodies[i], new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    isLandscape ? ViewGroup.LayoutParams.MATCH_PARENT : ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        if (isLandscape) {
            LinearLayout root = new LinearLayout(this);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackgroundColor(COL_BG);
            root.setPadding(dp(8), dp(6), dp(8), dp(6));
            root.addView(buildHeader(), new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            root.addView(vspace(6));
            root.addView(contentHost, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));
            setContentView(root);
        } else {
            ScrollView sv = new ScrollView(this);
            sv.setBackgroundColor(COL_BG);
            sv.setFillViewport(true);
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setPadding(dp(10), dp(10), dp(10), dp(14));
            col.addView(buildHeader(), new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            col.addView(vspace(8));
            col.addView(contentHost, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            sv.addView(col);
            setContentView(sv);
        }
    }

    private View buildHeader() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundDrawable(CieloIcons.roundRect(COL_CARD, COL_EDGE, dp(1), dp(12)));
        bar.setPadding(dp(9), dp(5), dp(7), dp(5));

        ImageView logo = new ImageView(this);
        logo.setImageDrawable(new CieloIcons.VectorIcon(CieloIcons.LOGO, COL_AA, dp(2.0f)));
        LinearLayout.LayoutParams lpLogo = new LinearLayout.LayoutParams(dp(24), dp(24));
        lpLogo.rightMargin = dp(7);
        bar.addView(logo, lpLogo);

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("Cielo Audio");
        title.setTextColor(COL_TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        titles.addView(title);

        TextView sub = new TextView(this);
        sub.setText("2019 Civic · 48 kHz");
        sub.setTextColor(COL_MUTED);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
        sub.setSingleLine(true);
        titles.addView(sub);
        bar.addView(titles, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Spacer pushes 3-tab switcher neatly to center
        bar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));

        LinearLayout seg = new LinearLayout(this);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setBackgroundDrawable(CieloIcons.roundRect(COL_WELL, COL_EDGE, dp(1), dp(9)));
        seg.setPadding(dp(2), dp(2), dp(2), dp(2));
        for (int i = 0; i < 3; i++) {
            final int t = i;
            TextView b = new TextView(this);
            b.setText(TAB_NAMES[i]);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
            b.setTypeface(Typeface.DEFAULT_BOLD);
            b.setIncludeFontPadding(false);
            b.setGravity(Gravity.CENTER);
            b.setSingleLine(true);
            b.setMinWidth(dp(64));
            b.setPadding(dp(11), dp(4), dp(13), dp(4));
            b.setMinimumHeight(dp(28));
            b.setClickable(true);
            b.setFocusable(true);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { switchTab(t); }
            });
            tabBtns[i] = b;
            LinearLayout.LayoutParams lpB = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(28));
            if (i < 2) lpB.rightMargin = dp(2);
            seg.addView(b, lpB);
        }
        bar.addView(seg);

        bar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));

        engineBadge = new TextView(this);
        engineBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
        engineBadge.setTypeface(Typeface.DEFAULT_BOLD);
        engineBadge.setPadding(dp(7), dp(4), dp(7), dp(4));
        engineBadge.setSingleLine(true);
        LinearLayout.LayoutParams lpBadge = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpBadge.rightMargin = dp(6);
        bar.addView(engineBadge, lpBadge);

        powerBtn = new LinearLayout(this);
        powerBtn.setOrientation(LinearLayout.HORIZONTAL);
        powerBtn.setGravity(Gravity.CENTER);
        powerBtn.setMinimumWidth(dp(72));
        powerBtn.setMinimumHeight(dp(32));
        powerBtn.setPadding(dp(9), dp(4), dp(11), dp(4));
        powerBtn.setClickable(true);
        powerBtn.setFocusable(true);
        powerBtn.setContentDescription("Master Engine Power");

        powerIcon = new ImageView(this);
        LinearLayout.LayoutParams lpPi = new LinearLayout.LayoutParams(dp(15), dp(15));
        lpPi.rightMargin = dp(4);
        powerBtn.addView(powerIcon, lpPi);

        powerLabel = new TextView(this);
        powerLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        powerLabel.setTypeface(Typeface.DEFAULT_BOLD);
        powerLabel.setSingleLine(true);
        powerBtn.addView(powerLabel);

        powerBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (activeTab == TAB_DOLBY) {
                    dolby.setPower(!dolby.state.powerOn);
                    dolby.setVisualizerEnabled(resumed && dolby.isLiveEngine() && dolby.state.powerOn);
                } else if (activeTab == TAB_VIPER) {
                    viper.state.powerOn = !viper.state.powerOn;
                    if (viper.state.powerOn && rustDsp.state.powerOn) {
                        rustDsp.state.powerOn = false;
                        rustDsp.pushAll(true);
                    }
                    viper.pushAll(true);
                } else {
                    rustDsp.state.powerOn = !rustDsp.state.powerOn;
                    if (rustDsp.state.powerOn && viper.state.powerOn) {
                        viper.state.powerOn = false;
                        viper.pushAll(true);
                    }
                    rustDsp.pushAll(true);
                }
                refreshUi();
            }
        });
        bar.addView(powerBtn);
        return bar;
    }

    // --- Tab 0: Dolby Atmos ---
    private View buildDolbyTab(boolean land) {
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);

        LinearLayout profCard = makeCard();
        profCard.addView(makeSectionLabel("SOUND PROFILES"));
        for (int row = 0; row < 3; row++) {
            LinearLayout r = new LinearLayout(this);
            r.setOrientation(LinearLayout.HORIZONTAL);
            for (int c = 0; c < 2; c++) {
                final int idx = row * 2 + c;
                LinearLayout tile = makeIconTile(dolby.profileNames[idx]);
                profileTiles[idx] = tile;
                profileIcons[idx] = (ImageView) tile.getTag(0x7F010001);
                profileLabels[idx] = (TextView) tile.getTag(0x7F010002);
                tile.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        dolby.selectProfile(idx);
                        refreshUi();
                    }
                });
                LinearLayout.LayoutParams lpTile = new LinearLayout.LayoutParams(
                        0, land ? ViewGroup.LayoutParams.MATCH_PARENT : dp(46), 1f);
                if (c == 0) lpTile.rightMargin = dp(5);
                r.addView(tile, lpTile);
            }
            LinearLayout.LayoutParams lpRow = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    land ? 0 : ViewGroup.LayoutParams.WRAP_CONTENT, land ? 1f : 0f);
            lpRow.topMargin = dp(4);
            profCard.addView(r, lpRow);
        }
        left.addView(profCard, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                land ? 0 : ViewGroup.LayoutParams.WRAP_CONTENT, land ? 1f : 0f));

        left.addView(vspace(6));
        LinearLayout ieqCard = makeCard();
        ieqCard.addView(makeSectionLabel("INTELLIGENT EQ"));
        LinearLayout seg = makeSegContainer();
        for (int i = 0; i < 4; i++) {
            final int preset = i;
            TextView b = makeSegBtn(DolbyState.IEQ_NAMES[i]);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (!dolby.state.powerOn) return;
                    dolby.setIeqPreset(preset);
                    refreshUi();
                }
            });
            ieqBtns[i] = b;
            LinearLayout.LayoutParams lpB = new LinearLayout.LayoutParams(0, dp(28), 1f);
            if (i < 3) lpB.rightMargin = dp(2);
            seg.addView(b, lpB);
        }
        ieqCard.addView(seg, topGap(4));
        left.addView(ieqCard);

        left.addView(vspace(6));
        LinearLayout chainCard = makeCard();
        chainCard.addView(makeSectionLabel("AUDIO CHAIN"));
        LinearLayout chainRow = new LinearLayout(this);
        chainRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] chainNames = {"DAX1", "V4A FX", "Rust DSP"};
        for (int i = 0; i < 3; i++) {
            TextView pill = new TextView(this);
            pill.setText(chainNames[i]);
            pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
            pill.setTypeface(Typeface.DEFAULT_BOLD);
            pill.setGravity(Gravity.CENTER);
            pill.setSingleLine(true);
            pill.setPadding(dp(4), dp(4), dp(4), dp(4));
            chainBadges[i] = pill;
            LinearLayout.LayoutParams lpC = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i < 2) lpC.rightMargin = dp(4);
            chainRow.addView(pill, lpC);
        }
        chainCard.addView(chainRow, topGap(4));
        left.addView(chainCard);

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
        TextView[] ctrls = buildEqHeader(eqCard, "20-BAND EQ", dolbyEqView,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (!dolby.state.powerOn) return;
                        DolbyState.ProfileData pd = dolby.state.current();
                        pd.geqOn = !pd.geqOn;
                        dolby.pushCurrentSettings();
                        refreshUi();
                    }
                },
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (!dolby.state.powerOn) return;
                        float[] g = dolby.state.current().geq;
                        for (int i = 0; i < g.length; i++) g[i] = 0f;
                        dolby.pushGeq(true);
                        refreshUi();
                    }
                },
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (!dolby.state.powerOn) return;
                        dolby.resetCurrentProfile();
                        refreshUi();
                    }
                });
        dolbyGeqBtn = ctrls[0]; dolbyMinusBtn = ctrls[1]; dolbyPlusBtn = ctrls[2];
        dolbyFlatBtn = ctrls[3]; dolbyResetBtn = ctrls[4];
        eqCard.addView(dolbyEqView, eqParams(land));
        right.addView(eqCard, fillParams(land));

        right.addView(vspace(6));
        dSurCard = buildProcCard(CieloIcons.SURROUND, "Surround", "Virtual stage");
        dSurIcon = (ImageView) dSurCard.getTag(0x7F010001); dSurState = (TextView) dSurCard.getTag(0x7F010002);
        dSurCard.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!dolby.state.powerOn) return;
                dolby.state.current().surroundOn = !dolby.state.current().surroundOn;
                dolby.pushCurrentSettings(); refreshUi();
            }
        });
        dDlgCard = buildProcCard(CieloIcons.DIALOGUE, "Dialogue", "Vocal clarity");
        dDlgIcon = (ImageView) dDlgCard.getTag(0x7F010001); dDlgState = (TextView) dDlgCard.getTag(0x7F010002);
        dDlgCard.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!dolby.state.powerOn) return;
                dolby.state.current().dialogueOn = !dolby.state.current().dialogueOn;
                dolby.pushCurrentSettings(); refreshUi();
            }
        });
        dLvlCard = buildProcCard(CieloIcons.LEVELER, "Leveler", "Volume norm");
        dLvlIcon = (ImageView) dLvlCard.getTag(0x7F010001); dLvlState = (TextView) dLvlCard.getTag(0x7F010002);
        dLvlCard.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!dolby.state.powerOn) return;
                dolby.state.current().levelerOn = !dolby.state.current().levelerOn;
                dolby.pushCurrentSettings(); refreshUi();
            }
        });
        right.addView(makeProcRow(dSurCard, dDlgCard, dLvlCard));
        return combinePanes(left, right, land);
    }

    // --- Tab 1: ViPER FX (Option A) ---
    private View buildViperTab(boolean land) {
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);

        LinearLayout presetCard = makeCard();
        presetCard.addView(makeSectionLabel("VIPER PRESETS"));
        for (int row = 0; row < 2; row++) {
            LinearLayout r = new LinearLayout(this);
            r.setOrientation(LinearLayout.HORIZONTAL);
            for (int c = 0; c < 2; c++) {
                final int idx = row * 2 + c;
                LinearLayout tile = makeTextTile(AudioEnginesState.ViperState.PRESET_NAMES[idx]);
                viperPresetTiles[idx] = tile;
                viperPresetLabels[idx] = (TextView) tile.getTag(0x7F010002);
                tile.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (!viper.state.powerOn) return;
                        viper.state.applyPreset(idx);
                        viper.pushAll(true);
                        refreshUi();
                    }
                });
                LinearLayout.LayoutParams lpTile = new LinearLayout.LayoutParams(
                        0, land ? ViewGroup.LayoutParams.MATCH_PARENT : dp(46), 1f);
                if (c == 0) lpTile.rightMargin = dp(5);
                r.addView(tile, lpTile);
            }
            LinearLayout.LayoutParams lpRow = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    land ? 0 : ViewGroup.LayoutParams.WRAP_CONTENT, land ? 1f : 0f);
            lpRow.topMargin = dp(5);
            presetCard.addView(r, lpRow);
        }
        left.addView(presetCard, fillParams(land));

        left.addView(vspace(6));
        LinearLayout convCard = makeCard();
        LinearLayout convHdr = new LinearLayout(this);
        convHdr.setOrientation(LinearLayout.HORIZONTAL);
        convHdr.setGravity(Gravity.CENTER_VERTICAL);
        convHdr.addView(makeSectionLabel("CONVOLVER (.IRS)"), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        viperConvToggle = makeMiniBtn("ON", 46);
        viperConvToggle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!viper.state.powerOn) return;
                viper.state.convolverOn = !viper.state.convolverOn;
                viper.pushAll(true);
                refreshUi();
            }
        });
        convHdr.addView(viperConvToggle);
        convCard.addView(convHdr);

        viperKernelBtn = makeMiniBtn(viper.state.kernelName, 120);
        viperKernelBtn.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        viperKernelBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!viper.state.powerOn) return;
                viper.cycleKernel();
                refreshUi();
            }
        });
        convCard.addView(viperKernelBtn, topGap(5));

        viperCrossText = new TextView(this);
        viperCrossText.setTextColor(COL_MUTED);
        viperCrossText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
        viperCrossText.setSingleLine(true);
        convCard.addView(viperCrossText, topGap(4));
        left.addView(convCard);

        left.addView(vspace(6));
        LinearLayout hrCard = makeCard();
        hrCard.addView(makeSectionLabel("OUTPUT HEADROOM"));
        LinearLayout hrSeg = makeSegContainer();
        for (int i = 0; i < 3; i++) {
            final int hIdx = i;
            TextView b = makeSegBtn(VIPER_HR_LABELS[i]);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (!viper.state.powerOn) return;
                    viper.state.headroomIdx = hIdx;
                    viper.pushAll(true);
                    refreshUi();
                }
            });
            viperHrBtns[i] = b;
            LinearLayout.LayoutParams lpB = new LinearLayout.LayoutParams(0, dp(28), 1f);
            if (i < 2) lpB.rightMargin = dp(2);
            hrSeg.addView(b, lpB);
        }
        hrCard.addView(hrSeg, topGap(4));
        left.addView(hrCard);

        // Right pane
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);

        LinearLayout eqCard = makeCard();
        viperEqView = new CieloEqView(this, AudioEnginesState.EQ10_COUNT, AudioEnginesState.EQ10_FREQS,
                new CieloEqView.OnEqChangeListener() {
                    @Override public void onBandChanged(int bandIndex, float db, boolean commit) {
                        viper.pushEqBand(bandIndex, db, commit);
                    }
                });
        TextView[] ctrls = buildEqHeader(eqCard, "10-BAND FIR EQ", viperEqView,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (!viper.state.powerOn) return;
                        viper.state.firEqOn = !viper.state.firEqOn;
                        viper.pushAll(true); refreshUi();
                    }
                },
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (!viper.state.powerOn) return;
                        for (int i = 0; i < AudioEnginesState.EQ10_COUNT; i++) viper.state.firEq[i] = 0f;
                        viper.pushAll(true); refreshUi();
                    }
                },
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (!viper.state.powerOn) return;
                        viper.state.applyPreset(0); // Civic10 Stage default
                        viper.pushAll(true); refreshUi();
                    }
                });
        viperEqBtn = ctrls[0]; viperMinusBtn = ctrls[1]; viperPlusBtn = ctrls[2];
        viperFlatBtn = ctrls[3]; viperResetBtn = ctrls[4];
        eqCard.addView(viperEqView, eqParams(land));
        right.addView(eqCard, fillParams(land));

        right.addView(vspace(6));
        vBassCard = buildProcCard(CieloIcons.LEVELER, "ViPER Bass", "Sub harmonic");
        vBassIcon = (ImageView) vBassCard.getTag(0x7F010001); vBassState = (TextView) vBassCard.getTag(0x7F010002);
        vBassCard.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!viper.state.powerOn) return;
                viper.state.bassOn = !viper.state.bassOn;
                viper.pushAll(true); refreshUi();
            }
        });
        vClrCard = buildProcCard(CieloIcons.DIALOGUE, "Clarity", "Treble detail");
        vClrIcon = (ImageView) vClrCard.getTag(0x7F010001); vClrState = (TextView) vClrCard.getTag(0x7F010002);
        vClrCard.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!viper.state.powerOn) return;
                viper.state.clarityOn = !viper.state.clarityOn;
                viper.pushAll(true); refreshUi();
            }
        });
        vSurCard = buildProcCard(CieloIcons.SURROUND, "Field Surr.", "Stereo depth");
        vSurIcon = (ImageView) vSurCard.getTag(0x7F010001); vSurState = (TextView) vSurCard.getTag(0x7F010002);
        vSurCard.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!viper.state.powerOn) return;
                viper.state.surroundOn = !viper.state.surroundOn;
                viper.pushAll(true); refreshUi();
            }
        });
        right.addView(makeProcRow(vBassCard, vClrCard, vSurCard));
        return combinePanes(left, right, land);
    }

    // --- Tab 2: Rust DSP (Option B) ---
    private View buildRustTab(boolean land) {
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);

        LinearLayout seatCard = makeCard();
        seatCard.addView(makeSectionLabel("SEAT FOCUS (TA)"));
        LinearLayout seatSeg = makeSegContainer();
        for (int i = 0; i < 3; i++) {
            final int mode = AudioEnginesState.RustDspState.SEAT_MODES[i];
            TextView b = makeSegBtn(AudioEnginesState.RustDspState.SEAT_NAMES[i]);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (!rustDsp.state.powerOn) return;
                    rustDsp.state.seatMode = mode;
                    rustDsp.pushAll(true);
                    refreshUi();
                }
            });
            rustSeatBtns[i] = b;
            LinearLayout.LayoutParams lpB = new LinearLayout.LayoutParams(0, dp(28), 1f);
            if (i < 2) lpB.rightMargin = dp(2);
            seatSeg.addView(b, lpB);
        }
        seatCard.addView(seatSeg, topGap(4));
        rustSeatLabel = new TextView(this);
        rustSeatLabel.setTextColor(COL_MUTED);
        rustSeatLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
        rustSeatLabel.setSingleLine(true);
        seatCard.addView(rustSeatLabel, topGap(4));
        left.addView(seatCard);

        left.addView(vspace(6));
        LinearLayout presetCard = makeCard();
        presetCard.addView(makeSectionLabel("RUST PROFILES"));
        for (int row = 0; row < 3; row++) {
            LinearLayout r = new LinearLayout(this);
            r.setOrientation(LinearLayout.HORIZONTAL);
            for (int c = 0; c < 2; c++) {
                final int idx = row * 2 + c;
                LinearLayout tile = makeTextTile(AudioEnginesState.RustDspState.PRESET_NAMES[idx]);
                tile.setMinimumHeight(dp(34));
                tile.setPadding(dp(4), dp(4), dp(4), dp(4));
                rustPresetTiles[idx] = tile;
                rustPresetLabels[idx] = (TextView) tile.getTag(0x7F010002);
                rustPresetLabels[idx].setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
                tile.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (!rustDsp.state.powerOn) return;
                        rustDsp.state.applyPreset(idx);
                        rustDsp.pushAll(true);
                        refreshUi();
                    }
                });
                LinearLayout.LayoutParams lpTile = new LinearLayout.LayoutParams(
                        0, land ? ViewGroup.LayoutParams.MATCH_PARENT : dp(42), 1f);
                if (c == 0) lpTile.rightMargin = dp(5);
                r.addView(tile, lpTile);
            }
            LinearLayout.LayoutParams lpRow = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    land ? 0 : ViewGroup.LayoutParams.WRAP_CONTENT, land ? 1f : 0f);
            lpRow.topMargin = dp(4);
            presetCard.addView(r, lpRow);
        }
        left.addView(presetCard, fillParams(land));

        left.addView(vspace(6));
        LinearLayout hrCard = makeCard();
        hrCard.addView(makeSectionLabel("HEADROOM STAGING"));
        LinearLayout hrSeg = makeSegContainer();
        for (int i = 0; i < 3; i++) {
            final int hIdx = i;
            TextView b = makeSegBtn(RUST_HR_LABELS[i]);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (!rustDsp.state.powerOn) return;
                    rustDsp.state.headroomIdx = hIdx;
                    rustDsp.pushAll(true);
                    refreshUi();
                }
            });
            rustHrBtns[i] = b;
            LinearLayout.LayoutParams lpB = new LinearLayout.LayoutParams(0, dp(28), 1f);
            if (i < 2) lpB.rightMargin = dp(2);
            hrSeg.addView(b, lpB);
        }
        hrCard.addView(hrSeg, topGap(4));
        left.addView(hrCard);

        // Right pane
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);

        LinearLayout eqCard = makeCard();
        rustEqView = new CieloEqView(this, AudioEnginesState.EQ10_COUNT, AudioEnginesState.EQ10_FREQS,
                new CieloEqView.OnEqChangeListener() {
                    @Override public void onBandChanged(int bandIndex, float db, boolean commit) {
                        rustDsp.pushEqBand(bandIndex, db, commit);
                    }
                });
        TextView[] ctrls = buildEqHeader(eqCard, "10-BAND NEON EQ", rustEqView,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (!rustDsp.state.powerOn) return;
                        rustDsp.state.geqOn = !rustDsp.state.geqOn;
                        rustDsp.pushAll(true); refreshUi();
                    }
                },
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (!rustDsp.state.powerOn) return;
                        for (int i = 0; i < AudioEnginesState.EQ10_COUNT; i++) rustDsp.state.geq[i] = 0f;
                        rustDsp.pushAll(true); refreshUi();
                    }
                },
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (!rustDsp.state.powerOn) return;
                        rustDsp.state.applyPreset(0);
                        rustDsp.pushAll(true); refreshUi();
                    }
                });
        rustEqBtn = ctrls[0]; rustMinusBtn = ctrls[1]; rustPlusBtn = ctrls[2];
        rustFlatBtn = ctrls[3]; rustResetBtn = ctrls[4];
        eqCard.addView(rustEqView, eqParams(land));
        right.addView(eqCard, fillParams(land));

        right.addView(vspace(6));
        rCabinCard = buildProcCard(CieloIcons.CUSTOM, "Cabin EQ", "5-biquad VDC");
        rCabinIcon = (ImageView) rCabinCard.getTag(0x7F010001); rCabinState = (TextView) rCabinCard.getTag(0x7F010002);
        rCabinCard.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!rustDsp.state.powerOn) return;
                rustDsp.state.cabinEqOn = !rustDsp.state.cabinEqOn;
                rustDsp.pushAll(true); refreshUi();
            }
        });
        rStageCard = buildProcCard(CieloIcons.SURROUND, "Wide Stage", "Mono-safe M/S");
        rStageIcon = (ImageView) rStageCard.getTag(0x7F010001); rStageState = (TextView) rStageCard.getTag(0x7F010002);
        rStageCard.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!rustDsp.state.powerOn) return;
                rustDsp.state.wideStageOn = !rustDsp.state.wideStageOn;
                rustDsp.pushAll(true); refreshUi();
            }
        });
        rSubAirCard = buildProcCard(CieloIcons.LEVELER, "Sub + Air", "65Hz / 3.5kHz");
        rSubAirIcon = (ImageView) rSubAirCard.getTag(0x7F010001); rSubAirState = (TextView) rSubAirCard.getTag(0x7F010002);
        rSubAirCard.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!rustDsp.state.powerOn) return;
                rustDsp.state.subAirOn = !rustDsp.state.subAirOn;
                rustDsp.pushAll(true); refreshUi();
            }
        });
        right.addView(makeProcRow(rCabinCard, rStageCard, rSubAirCard));
        return combinePanes(left, right, land);
    }

    private View combinePanes(LinearLayout left, LinearLayout right, boolean land) {
        LinearLayout body = new LinearLayout(this);
        if (land) {
            body.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams lpL = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.36f);
            lpL.rightMargin = dp(6);
            body.addView(left, lpL);
            body.addView(right, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.64f));
        } else {
            body.setOrientation(LinearLayout.VERTICAL);
            body.addView(right, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            body.addView(vspace(8));
            body.addView(left, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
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

        TextView eqBtn = makeMiniBtn("EQ ON", 56);
        eqBtn.setOnClickListener(onToggle);
        hdr.addView(eqBtn, rightGap(4));

        TextView minus = makeMiniBtn("-1", 32);
        minus.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { targetEq.nudgeSelectedBand(-1.0f); }
        });
        hdr.addView(minus, rightGap(4));

        TextView plus = makeMiniBtn("+1", 32);
        plus.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { targetEq.nudgeSelectedBand(1.0f); }
        });
        hdr.addView(plus, rightGap(4));

        TextView flat = makeMiniBtn("Flat", 42);
        flat.setOnClickListener(onFlat);
        hdr.addView(flat, rightGap(4));

        TextView reset = makeMiniBtn("Reset", 46);
        reset.setOnClickListener(onReset);
        hdr.addView(reset);

        card.addView(hdr, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return new TextView[]{eqBtn, minus, plus, flat, reset};
    }

    private LinearLayout makeProcRow(View c1, View c2, View c3) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams p1 = new LinearLayout.LayoutParams(0, dp(58), 1f); p1.rightMargin = dp(6);
        LinearLayout.LayoutParams p2 = new LinearLayout.LayoutParams(0, dp(58), 1f); p2.rightMargin = dp(6);
        LinearLayout.LayoutParams p3 = new LinearLayout.LayoutParams(0, dp(58), 1f);
        row.addView(c1, p1);
        row.addView(c2, p2);
        row.addView(c3, p3);
        return row;
    }

    private LinearLayout buildProcCard(int iconKind, String title, String subtitle) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(9), dp(5), dp(9), dp(5));
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setClickable(true);
        card.setFocusable(true);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        ImageView iv = new ImageView(this);
        iv.setImageDrawable(new CieloIcons.VectorIcon(iconKind, COL_MUTED, dp(1.8f)));
        LinearLayout.LayoutParams lpIv = new LinearLayout.LayoutParams(dp(15), dp(15));
        lpIv.rightMargin = dp(6);
        top.addView(iv, lpIv);

        TextView tvTitle = new TextView(this);
        tvTitle.setText(title);
        tvTitle.setTextColor(COL_TEXT);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tvTitle.setSingleLine(true);
        top.addView(tvTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(top);

        TextView tvSub = new TextView(this);
        tvSub.setText(subtitle);
        tvSub.setTextColor(COL_MUTED);
        tvSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
        tvSub.setSingleLine(true);
        card.addView(tvSub, topGap(1));

        TextView tvState = new TextView(this);
        tvState.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        tvState.setTypeface(Typeface.DEFAULT_BOLD);
        tvState.setSingleLine(true);
        card.addView(tvState, topGap(1));

        card.setTag(0x7F010001, iv);
        card.setTag(0x7F010002, tvState);
        return card;
    }

    private LinearLayout makeIconTile(String label) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.HORIZONTAL);
        tile.setGravity(Gravity.CENTER_VERTICAL);
        tile.setPadding(dp(8), dp(4), dp(6), dp(4));
        tile.setMinimumHeight(dp(34));
        tile.setClickable(true);
        tile.setFocusable(true);
        ImageView iv = new ImageView(this);
        LinearLayout.LayoutParams lpIv = new LinearLayout.LayoutParams(dp(16), dp(16));
        lpIv.rightMargin = dp(6);
        tile.addView(iv, lpIv);
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tile.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tile.setTag(0x7F010001, iv);
        tile.setTag(0x7F010002, tv);
        return tile;
    }

    private LinearLayout makeTextTile(String label) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER);
        tile.setPadding(dp(6), dp(6), dp(6), dp(6));
        tile.setMinimumHeight(dp(42));
        tile.setClickable(true);
        tile.setFocusable(true);
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tile.addView(tv);
        tile.setTag(0x7F010002, tv);
        return tile;
    }

    private LinearLayout makeSegContainer() {
        LinearLayout seg = new LinearLayout(this);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setBackgroundDrawable(CieloIcons.roundRect(COL_WELL, COL_EDGE, dp(1), dp(8)));
        seg.setPadding(dp(2), dp(2), dp(2), dp(2));
        return seg;
    }

    private TextView makeSegBtn(String label) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setGravity(Gravity.CENTER);
        b.setSingleLine(true);
        b.setMinimumHeight(dp(28));
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundDrawable(CieloIcons.roundRect(COL_CARD, COL_EDGE, dp(1), dp(12)));
        card.setPadding(dp(8), dp(6), dp(8), dp(7));
        return card;
    }

    private TextView makeSectionLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(COL_MUTED);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setSingleLine(true);
        return tv;
    }

    private TextView makeMiniBtn(String text, int minWdp) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(COL_BODY);
        b.setGravity(Gravity.CENTER);
        b.setSingleLine(true);
        b.setMinimumWidth(dp(minWdp));
        b.setMinimumHeight(dp(28));
        b.setPadding(dp(6), dp(3), dp(6), dp(3));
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
        lp.topMargin = dp(5);
        return lp;
    }

    private LinearLayout.LayoutParams fillParams(boolean land) {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                land ? 0 : ViewGroup.LayoutParams.WRAP_CONTENT, land ? 1f : 0f);
    }

    private void refreshUi() {
        boolean dLive = dolby.isLiveEngine();
        boolean vLive = viper.isLive();
        boolean rLive = rustDsp.isLive();
        boolean activeLive = (activeTab == TAB_DOLBY) ? dLive : (activeTab == TAB_VIPER ? vLive : rLive);
        boolean activePwr = (activeTab == TAB_DOLBY) ? dolby.state.powerOn
                : (activeTab == TAB_VIPER ? viper.state.powerOn : rustDsp.state.powerOn);

        // Sync active EQ view values cleanly
        DolbyState.ProfileData dp = dolby.state.current();
        if (dolbyEqView != null) {
            dolbyEqView.setBandFreqs(dolby.bandFreqs);
            dolbyEqView.setState(dolby.state.powerOn, dp.geqOn, dp.ieqPreset, dp.geq);
        }
        if (viperEqView != null) {
            viperEqView.setState(viper.state.powerOn, viper.state.firEqOn, 0, viper.state.firEq);
        }
        if (rustEqView != null) {
            rustEqView.setState(rustDsp.state.powerOn, rustDsp.state.geqOn, 0, rustDsp.state.geq);
        }

        String key = activeTab + "|" + activeLive + "|" + activePwr
                + "|D:" + dolby.state.selectedProfile + "," + dp.geqOn + "," + dp.ieqPreset + "," + dp.surroundOn + "," + dp.dialogueOn + "," + dp.levelerOn
                + "|V:" + viper.state.presetIdx + "," + viper.state.convolverOn + "," + viper.state.kernelName + "," + viper.state.firEqOn + "," + viper.state.bassOn + "," + viper.state.clarityOn + "," + viper.state.surroundOn + "," + viper.state.headroomIdx
                + "|R:" + rustDsp.state.presetIdx + "," + rustDsp.state.seatMode + "," + rustDsp.state.cabinEqOn + "," + rustDsp.state.geqOn + "," + rustDsp.state.wideStageOn + "," + rustDsp.state.subAirOn + "," + rustDsp.state.headroomIdx
                + "|C:" + chainStatus.dolbyInConf + "," + chainStatus.v4aInConf + "," + chainStatus.civicDspInConf;
        if (key.equals(lastUiKey)) return;
        lastUiKey = key;

        // Header tabs
        for (int i = 0; i < 3; i++) {
            boolean sel = (i == activeTab);
            if (sel) {
                tabBtns[i].setBackgroundDrawable(CieloIcons.roundRect(COL_AA_TONAL, COL_AA_STROKE, dp(1), dp(7)));
                tabBtns[i].setTextColor(COL_AA);
            } else {
                tabBtns[i].setBackgroundDrawable(null);
                tabBtns[i].setTextColor(COL_MUTED);
            }
        }

        // Engine badge
        if (activeLive) {
            engineBadge.setText(activeTab == TAB_RUST ? "RUST LIVE" : (activeTab == TAB_VIPER ? "V4A LIVE" : "DAX1 LIVE"));
            engineBadge.setTextColor(COL_PASS_FG);
            engineBadge.setBackgroundDrawable(CieloIcons.roundRect(COL_PASS_BG, COL_PASS_STROKE, dp(1), dp(99)));
        } else {
            engineBadge.setText("PREVIEW");
            engineBadge.setTextColor(COL_WARN_FG);
            engineBadge.setBackgroundDrawable(CieloIcons.roundRect(COL_WARN_BG, COL_WARN_STROKE, dp(1), dp(99)));
        }

        // Power pill
        if (activePwr) {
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

        refreshDolby(dLive, vLive, rLive);
        refreshViper();
        refreshRust();
    }

    private void refreshDolby(boolean dLive, boolean vLive, boolean rLive) {
        boolean pwr = dolby.state.powerOn;
        DolbyState.ProfileData pd = dolby.state.current();
        for (int i = 0; i < DolbyState.PROFILE_COUNT; i++) {
            boolean active = (i == dolby.state.selectedProfile) && pwr;
            profileLabels[i].setText(dolby.profileNames[i]);
            profileTiles[i].setAlpha(pwr ? 1f : 0.6f);
            if (active) {
                profileTiles[i].setBackgroundDrawable(CieloIcons.pressable(COL_AA_TONAL, COL_WELL_PRESS, COL_AA, COL_AA, dp(1), dp(10)));
                profileIcons[i].setImageDrawable(new CieloIcons.VectorIcon(PROFILE_ICONS[i], COL_AA, dp(1.8f)));
                profileLabels[i].setTextColor(COL_TEXT);
            } else {
                profileTiles[i].setBackgroundDrawable(CieloIcons.pressable(COL_WELL, COL_WELL_PRESS, COL_EDGE, COL_EDGE_HI, dp(1), dp(10)));
                profileIcons[i].setImageDrawable(new CieloIcons.VectorIcon(PROFILE_ICONS[i], pwr ? COL_MUTED : 0xFF526277, dp(1.8f)));
                profileLabels[i].setTextColor(pwr ? COL_BODY : 0xFF64748B);
            }
        }
        styleSegGroup(ieqBtns, pd.ieqPreset, pwr);
        styleChainBadge(chainBadges[0], dLive || chainStatus.dolbyInConf);
        styleChainBadge(chainBadges[1], vLive || chainStatus.v4aInConf);
        styleChainBadge(chainBadges[2], rLive || chainStatus.civicDspInConf);
        styleEqCtrls(dolbyGeqBtn, dolbyMinusBtn, dolbyPlusBtn, dolbyFlatBtn, dolbyResetBtn, pwr, pd.geqOn, "EQ ON", "EQ OFF");
        styleProcCard(dSurCard, dSurIcon, dSurState, CieloIcons.SURROUND, pwr, pd.surroundOn, "ON", "OFF", false);
        styleProcCard(dDlgCard, dDlgIcon, dDlgState, CieloIcons.DIALOGUE, pwr, pd.dialogueOn, "ON", "OFF", false);
        styleProcCard(dLvlCard, dLvlIcon, dLvlState, CieloIcons.LEVELER, pwr, pd.levelerOn, "ON · -3dB", "OFF", true);
    }

    private void refreshViper() {
        AudioEnginesState.ViperState vs = viper.state;
        boolean pwr = vs.powerOn;
        for (int i = 0; i < 4; i++) {
            styleTextTile(viperPresetTiles[i], viperPresetLabels[i], i == vs.presetIdx, pwr);
        }
        viperConvToggle.setEnabled(pwr);
        viperConvToggle.setText(pwr && vs.convolverOn ? "ON" : "OFF");
        viperConvToggle.setTextColor(pwr && vs.convolverOn ? COL_AA : COL_MUTED);
        viperConvToggle.setBackgroundDrawable(CieloIcons.pressable(
                pwr && vs.convolverOn ? COL_AA_TONAL : COL_WELL, COL_WELL_PRESS,
                pwr && vs.convolverOn ? COL_AA_STROKE : COL_EDGE, COL_EDGE_HI, dp(1), dp(8)));
        viperKernelBtn.setText(vs.kernelName);
        viperKernelBtn.setEnabled(pwr && vs.convolverOn);
        viperKernelBtn.setAlpha(pwr && vs.convolverOn ? 1f : 0.45f);
        viperCrossText.setText("Cross-channel: " + vs.crossChannel + "%  ·  Tap to cycle");
        styleSegGroup(viperHrBtns, vs.headroomIdx, pwr);
        styleEqCtrls(viperEqBtn, viperMinusBtn, viperPlusBtn, viperFlatBtn, viperResetBtn, pwr, vs.firEqOn, "FIR ON", "FIR OFF");
        styleProcCard(vBassCard, vBassIcon, vBassState, CieloIcons.LEVELER, pwr, vs.bassOn, "ON · +" + vs.bassDb + "dB", "OFF", false);
        styleProcCard(vClrCard, vClrIcon, vClrState, CieloIcons.DIALOGUE, pwr, vs.clarityOn, "ON · +" + vs.clarityDb + "dB", "OFF", false);
        styleProcCard(vSurCard, vSurIcon, vSurState, CieloIcons.SURROUND, pwr, vs.surroundOn, "ON · D" + vs.surroundDepth, "OFF", false);
    }

    private void refreshRust() {
        AudioEnginesState.RustDspState rs = rustDsp.state;
        boolean pwr = rs.powerOn;
        int seatIdx = (rs.seatMode == AudioEnginesState.RustDspState.SEAT_BALANCED) ? 1
                : (rs.seatMode == AudioEnginesState.RustDspState.SEAT_PASSENGER ? 2 : 0);
        styleSegGroup(rustSeatBtns, seatIdx, pwr);
        rustSeatLabel.setText("Delay: " + rs.getSeatDelayLabel() + "  ·  Zero-alloc no_std");
        for (int i = 0; i < rustPresetTiles.length; i++) {
            styleTextTile(rustPresetTiles[i], rustPresetLabels[i], i == rs.presetIdx, pwr);
        }
        styleSegGroup(rustHrBtns, rs.headroomIdx, pwr);
        styleEqCtrls(rustEqBtn, rustMinusBtn, rustPlusBtn, rustFlatBtn, rustResetBtn, pwr, rs.geqOn, "EQ ON", "EQ OFF");
        styleProcCard(rCabinCard, rCabinIcon, rCabinState, CieloIcons.CUSTOM, pwr, rs.cabinEqOn, "ON · VDC", "OFF", false);
        styleProcCard(rStageCard, rStageIcon, rStageState, CieloIcons.SURROUND, pwr, rs.wideStageOn, "ON · " + rs.stageWidthPct + "%", "OFF", false);
        styleProcCard(rSubAirCard, rSubAirIcon, rSubAirState, CieloIcons.LEVELER, pwr, rs.subAirOn,
                rs.getSubAirLabel(), "OFF", false);
    }

    private void styleSegGroup(TextView[] btns, int activeIdx, boolean pwr) {
        for (int i = 0; i < btns.length; i++) {
            boolean active = (i == activeIdx) && pwr;
            if (active) {
                btns[i].setBackgroundDrawable(CieloIcons.roundRect(COL_AA_TONAL, COL_AA_STROKE, dp(1), dp(7)));
                btns[i].setTextColor(COL_AA);
            } else {
                btns[i].setBackgroundDrawable(null);
                btns[i].setTextColor(pwr ? COL_MUTED : 0xFF526277);
            }
            btns[i].setEnabled(pwr);
        }
    }

    private void styleTextTile(LinearLayout tile, TextView label, boolean active, boolean pwr) {
        tile.setAlpha(pwr ? 1f : 0.6f);
        tile.setEnabled(pwr);
        if (active && pwr) {
            tile.setBackgroundDrawable(CieloIcons.pressable(COL_AA_TONAL, COL_WELL_PRESS, COL_AA, COL_AA, dp(1), dp(10)));
            label.setTextColor(COL_AA);
        } else {
            tile.setBackgroundDrawable(CieloIcons.pressable(COL_WELL, COL_WELL_PRESS, COL_EDGE, COL_EDGE_HI, dp(1), dp(10)));
            label.setTextColor(pwr ? COL_BODY : 0xFF64748B);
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
            toggle.setBackgroundDrawable(CieloIcons.pressable(COL_AA_TONAL, COL_WELL_PRESS, COL_AA_STROKE, COL_AA, dp(1), dp(8)));
        } else {
            toggle.setText(offLbl);
            toggle.setTextColor(pwr ? COL_MUTED : 0xFF526277);
            toggle.setBackgroundDrawable(CieloIcons.pressable(COL_WELL, COL_WELL_PRESS, COL_EDGE, COL_EDGE_HI, dp(1), dp(8)));
        }
    }

    private void styleChainBadge(TextView tv, boolean present) {
        if (present) {
            tv.setTextColor(COL_PASS_FG);
            tv.setBackgroundDrawable(CieloIcons.roundRect(COL_PASS_BG, COL_PASS_STROKE, dp(1), dp(7)));
        } else {
            tv.setTextColor(COL_MUTED);
            tv.setBackgroundDrawable(CieloIcons.roundRect(COL_WELL, COL_EDGE, dp(1), dp(7)));
        }
    }

    private void styleProcCard(LinearLayout card, ImageView icon, TextView stateTv, int iconKind,
                               boolean pwr, boolean on, String onText, String offText, boolean warnWhenOn) {
        card.setEnabled(pwr);
        card.setAlpha(pwr ? 1f : 0.55f);
        if (pwr && on) {
            int fg = warnWhenOn ? COL_WARN_FG : COL_AA;
            int bg = warnWhenOn ? COL_WARN_BG : COL_AA_TONAL;
            int st = warnWhenOn ? COL_WARN_STROKE : COL_AA;
            card.setBackgroundDrawable(CieloIcons.pressable(bg, COL_WELL_PRESS, st, fg, dp(1), dp(12)));
            icon.setImageDrawable(new CieloIcons.VectorIcon(iconKind, fg, dp(1.8f)));
            stateTv.setText(onText);
            stateTv.setTextColor(fg);
        } else {
            card.setBackgroundDrawable(CieloIcons.pressable(COL_CARD, COL_WELL_PRESS, COL_EDGE, COL_EDGE_HI, dp(1), dp(12)));
            icon.setImageDrawable(new CieloIcons.VectorIcon(iconKind, COL_MUTED, dp(1.8f)));
            stateTv.setText(offText);
            stateTv.setTextColor(COL_MUTED);
        }
    }
}
