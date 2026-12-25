#include <dlfcn.h>
#include <math.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

typedef struct { uint32_t tl; uint16_t tm, th, cs; uint8_t n[6]; } uuid_t_ae;
typedef struct { size_t frame_count; void *raw; } abuf_t;
typedef struct {
    int32_t (*process)(void **self, abuf_t *in, abuf_t *out);
    int32_t (*command)(void **self, uint32_t code, uint32_t csz, void *cmd, uint32_t *rsz, void *rep);
    int32_t (*get_descriptor)(void **self, void *desc);
    void *process_reverse;
} itfe_t;
typedef struct {
    uint32_t tag, version;
    const char *name, *impl;
    int32_t (*create_effect)(const uuid_t_ae *uuid, int32_t sid, int32_t ioid, void ***ph);
    int32_t (*release_effect)(void **h);
    int32_t (*get_descriptor)(const uuid_t_ae *uuid, void *desc);
} aeli_v3_t;

static uint64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static void set_param(void **h, const itfe_t *it, uint32_t pid, int32_t val) {
    uint32_t pkt[5] = { 0, 4, 4, pid, (uint32_t)val };
    int32_t st = -1;
    uint32_t rsz = 4;
    it->command(h, 5 /* SET_PARAM */, sizeof(pkt), pkt, &rsz, &st);
}

static uint32_t get_param_u32(void **h, const itfe_t *it, uint32_t pid) {
    uint32_t cmd[4] = { 0, 4, 4, pid };
    uint32_t rep[6] = { 0 };
    uint32_t rsz = sizeof(rep);
    if (it->command(h, 8 /* GET_PARAM */, sizeof(cmd), cmd, &rsz, rep) != 0) return 0;
    return rep[4];
}

static const char *class_name(uint32_t cls) {
    switch (cls) {
        case 0: return "IDLE";
        case 1: return "SPEECH";
        case 2: return "HI-RES";
        case 3: return "HIGH_LOSSY";
        case 4: return "STD_LOSSY";
        case 5: return "HEAVY_LOSSY";
        default: return "UNKNOWN";
    }
}

/* Measure energy in [f_lo, f_hi] via Hann-windowed DFT on stereo left channel */
static double band_energy_db(const int16_t *pcm, size_t n_frames, uint32_t sr, double f_lo, double f_hi) {
    const size_t N = 2048;
    if (n_frames < N) return -120.0;
    /* Average over up to 8 evenly spaced windows across the second half of the track */
    size_t start_half = n_frames / 2;
    size_t avail = n_frames - start_half;
    size_t wins = (avail >= N) ? 8 : 1;
    if (wins * N > avail) wins = avail / N;
    if (wins == 0) wins = 1;
    size_t k_lo = (size_t)ceil(f_lo * (double)N / (double)sr);
    size_t k_hi = (size_t)floor(f_hi * (double)N / (double)sr);
    if (k_hi >= N / 2) k_hi = N / 2 - 1;
    size_t k_step = (k_hi > k_lo + 32) ? 2 : 1;
    double e_sum = 0.0;
    for (size_t w = 0; w < wins; w++) {
        size_t off = start_half + (w * (avail - N)) / (wins > 1 ? (wins - 1) : 1);
        for (size_t k = k_lo; k <= k_hi; k += k_step) {
            double re = 0.0, im = 0.0;
            double step = 2.0 * 3.14159265358979323846 * (double)k / (double)N;
            for (size_t n = 0; n < N; n++) {
                double hann = 0.5 * (1.0 - cos(2.0 * 3.14159265358979323846 * (double)n / (double)N));
                double x = ((double)pcm[(off + n) * 2] / 32768.0) * hann;
                double ph = step * (double)n;
                re += x * cos(ph);
                im -= x * sin(ph);
            }
            e_sum += re * re + im * im;
        }
    }
    double avg_e = e_sum / (double)wins;
    return 10.0 * log10(avg_e + 1e-12);
}

/* Measure mean 20 ms short-term crest factor (peak / RMS in dB) across active frames */
static double short_term_crest_db(const int16_t *pcm, size_t n_frames, uint32_t sr) {
    size_t win = (size_t)(sr / 50U); /* 20 ms */
    if (win < 64 || n_frames < win) return 0.0;
    double sum_db = 0.0;
    size_t active = 0;
    for (size_t pos = 0; pos + win <= n_frames; pos += win) {
        double sq = 0.0;
        double pk = 0.0;
        for (size_t i = 0; i < win; i++) {
            double l = (double)pcm[(pos + i) * 2] / 32768.0;
            double r = (double)pcm[(pos + i) * 2 + 1] / 32768.0;
            double m = 0.5 * (l + r);
            double am = fabs(m);
            if (am > pk) pk = am;
            sq += m * m;
        }
        double rms = sqrt(sq / (double)win);
        if (rms > 0.003) { /* > -50 dBFS active frame */
            sum_db += 20.0 * log10(pk / rms);
            active++;
        }
    }
    return active > 0 ? (sum_db / (double)active) : 0.0;
}

/* Stream a 16-bit stereo PCM WAV file through libcivic_dsp.so in 128-frame blocks */
static int run_wav_mode(void **h, const itfe_t *it, const char *wav_path, const char *mode) {
    FILE *fp = fopen(wav_path, "rb");
    if (!fp) { fprintf(stderr, "cannot open %s\n", wav_path); return 10; }
    uint8_t hdr[12];
    if (fread(hdr, 1, 12, fp) != 12 || memcmp(hdr, "RIFF", 4) != 0 || memcmp(hdr + 8, "WAVE", 4) != 0) {
        fprintf(stderr, "not a RIFF/WAVE file: %s\n", wav_path);
        fclose(fp);
        return 11;
    }
    uint32_t sr = 48000, channels = 2, bits = 16, data_bytes = 0;
    while (!feof(fp)) {
        uint8_t chdr[8];
        if (fread(chdr, 1, 8, fp) != 8) break;
        uint32_t csz = (uint32_t)chdr[4] | ((uint32_t)chdr[5] << 8)
                     | ((uint32_t)chdr[6] << 16) | ((uint32_t)chdr[7] << 24);
        if (memcmp(chdr, "fmt ", 4) == 0 && csz >= 16) {
            uint8_t fmt[16];
            if (fread(fmt, 1, 16, fp) != 16) break;
            channels = (uint32_t)fmt[2] | ((uint32_t)fmt[3] << 8);
            sr = (uint32_t)fmt[4] | ((uint32_t)fmt[5] << 8)
               | ((uint32_t)fmt[6] << 16) | ((uint32_t)fmt[7] << 24);
            bits = (uint32_t)fmt[14] | ((uint32_t)fmt[15] << 8);
            if (csz > 16) fseek(fp, (long)((csz - 16) + (csz & 1)), SEEK_CUR);
        } else if (memcmp(chdr, "data", 4) == 0) {
            data_bytes = csz;
            break;
        } else {
            fseek(fp, (long)(csz + (csz & 1)), SEEK_CUR);
        }
    }
    if (channels != 2 || bits != 16 || data_bytes == 0 || data_bytes > (256U * 1024U * 1024U)) {
        fprintf(stderr, "need 16-bit stereo WAV (<=256MB), got ch=%u bits=%u bytes=%u\n", channels, bits, data_bytes);
        fclose(fp);
        return 12;
    }
    size_t total_frames = data_bytes / 4;
    int16_t *in_buf = (int16_t *)malloc(total_frames * 4);
    int16_t *out_buf = (int16_t *)malloc(total_frames * 4);
    if (!in_buf || !out_buf) { fclose(fp); free(in_buf); free(out_buf); return 13; }
    size_t got = fread(in_buf, 4, total_frames, fp);
    fclose(fp);
    total_frames = got;

    /* Configure engine sample rate to match the WAV file (44.1 kHz or 48 kHz) */
    if (sr == 44100 || sr == 48000) {
        typedef struct {
            abuf_t buf; uint32_t sr; uint32_t ch; uint8_t acc; uint8_t fmt; uint16_t pad; uint32_t mask;
        } bcfg_t;
        struct { bcfg_t in_cfg; bcfg_t out_cfg; } cfg;
        memset(&cfg, 0, sizeof(cfg));
        cfg.in_cfg.sr = sr; cfg.in_cfg.ch = 3; cfg.in_cfg.fmt = 1; cfg.in_cfg.mask = 0x1F;
        cfg.out_cfg.sr = sr; cfg.out_cfg.ch = 3; cfg.out_cfg.fmt = 1; cfg.out_cfg.mask = 0x1F;
        int32_t cst = 0; uint32_t crsz = 4;
        it->command(h, 1 /* SET_CONFIG */, sizeof(cfg), &cfg, &crsz, &cst);
    }

    /* Pure Flat-EQ + requested Auto engine only */
    set_param(h, it, 1, 0);     // Cabin EQ OFF
    set_param(h, it, 5, 0);     // Seat Balanced
    set_param(h, it, 6, 0);     // GEQ OFF
    set_param(h, it, 7, 100);   // Stage 100%
    set_param(h, it, 8, 0);     // Bass 0
    set_param(h, it, 9, 0);     // Clarity 0
    set_param(h, it, 4, 0);     // Headroom 0
    set_param(h, it, 10, 0);    // Neural OFF
    set_param(h, it, 14, 0);    // Punch OFF
    set_param(h, it, 15, 0);    // Virtual Bass OFF
    int is_liveliness = 0;
    if (strcmp(mode, "dsee_auto") == 0) {
        set_param(h, it, 11, 0);
        set_param(h, it, 12, 1); /* LEVEL_AUTO */
    } else if (strcmp(mode, "rust_auto") == 0) {
        set_param(h, it, 12, 0);
        set_param(h, it, 11, 101); /* HF_RESTORE_AUTO */
    } else if (strcmp(mode, "liveliness") == 0) {
        set_param(h, it, 11, 0);
        set_param(h, it, 12, 1);   /* DSEE HX Auto */
        set_param(h, it, 14, 50);  /* Dynamic Punch 50% */
        set_param(h, it, 15, 50);  /* Virtual Sub-Bass 50% */
        is_liveliness = 1;
    } else if (strcmp(mode, "rust_live") == 0) {
        set_param(h, it, 12, 0);
        set_param(h, it, 11, 101); /* Rust HF Auto (0 ms latency) */
        set_param(h, it, 14, 50);  /* Dynamic Punch 50% */
        set_param(h, it, 15, 50);  /* Virtual Sub-Bass 50% */
        is_liveliness = 1;
    } else {
        fprintf(stderr, "unknown mode: %s (use dsee_auto, rust_auto, liveliness, or rust_live)\n", mode);
        free(in_buf); free(out_buf);
        return 14;
    }
    int32_t st = 0; uint32_t rsz = 4;
    it->command(h, 2 /* RESET */, 0, NULL, &rsz, &st);

    const size_t BLK = 128;
    uint32_t class_hist[6] = { 0 };
    uint64_t t0 = now_ns();
    int32_t peak = 0;
    size_t pos = 0;
    size_t blocks = 0;
    uint64_t pct_sum = 0;
    size_t pct_cnt = 0;
    while (pos + BLK <= total_frames) {
        abuf_t ib = { BLK, in_buf + pos * 2 };
        abuf_t ob = { BLK, out_buf + pos * 2 };
        it->process(h, &ib, &ob);
        for (size_t i = 0; i < BLK * 2; i++) {
            int32_t v = abs((int)out_buf[pos * 2 + i]);
            if (v > peak) peak = v;
        }
        pos += BLK;
        blocks++;
        /* Sample telemetry in steady state (after first 1.5 s) */
        if (pos >= (size_t)(sr * 3 / 2) && (blocks % 16) == 0) {
            uint32_t tel = get_param_u32(h, it, 13);
            uint32_t cls = (tel >> 8) & 0xFF;
            uint32_t pct = tel & 0xFF;
            if (cls < 6) class_hist[cls]++;
            pct_sum += pct;
            pct_cnt++;
        }
    }
    uint64_t dt_ns = now_ns() - t0;
    uint32_t final_tel = get_param_u32(h, it, 13);
    uint32_t final_cls = (final_tel >> 8) & 0xFF;
    uint32_t final_pct = final_tel & 0xFF;
    /* Prefer dominant active (non-IDLE) class; fall back to IDLE only if track was silent */
    uint32_t dom_cls = final_cls, dom_cnt = 0;
    for (uint32_t c = 1; c < 6; c++) {
        if (class_hist[c] > dom_cnt) { dom_cnt = class_hist[c]; dom_cls = c; }
    }
    if (dom_cnt == 0 && class_hist[0] > 0) {
        dom_cls = 0;
    }
    double avg_pct = pct_cnt > 0 ? (double)pct_sum / (double)pct_cnt : (double)final_pct;
    double dur_s = (double)pos / (double)sr;
    double rt_pct = 100.0 * ((double)dt_ns * 1e-9) / (dur_s > 0.0 ? dur_s : 1.0);
    double hf_in_db = band_energy_db(in_buf, pos, sr, 13500.0, 20500.0);
    double hf_out_db = band_energy_db(out_buf, pos, sr, 13500.0, 20500.0);
    if (is_liveliness) {
        double crest_in = short_term_crest_db(in_buf, pos, sr);
        double crest_out = short_term_crest_db(out_buf, pos, sr);
        double vb_in_db = band_energy_db(in_buf, pos, sr, 85.0, 220.0);
        double vb_out_db = band_energy_db(out_buf, pos, sr, 85.0, 220.0);
        printf("WAV_TEST mode=%-10s sr=%u dur=%.1fs dom=%-11s avg_pct=%5.1f%% hf_delta=%+5.1fdB vb_85_220_delta=%+5.2fdB crest=%.2f->%.2fdB (%+.2fdB) rt_cpu=%.2f%% peak=%d file=%s\n",
               mode, sr, dur_s, class_name(dom_cls), avg_pct,
               hf_out_db - hf_in_db, vb_out_db - vb_in_db,
               crest_in, crest_out, crest_out - crest_in,
               rt_pct, peak, wav_path);
    } else {
        printf("WAV_TEST mode=%-9s sr=%u dur=%.1fs dom=%-11s final=%-11s avg_pct=%5.1f%% final_pct=%3u%% hf_in=%6.1fdB hf_out=%6.1fdB hf_delta=%+5.1fdB rt_cpu=%.2f%% peak=%d file=%s\n",
               mode, sr, dur_s, class_name(dom_cls), class_name(final_cls), avg_pct, final_pct,
               hf_in_db, hf_out_db, hf_out_db - hf_in_db, rt_pct, peak, wav_path);
    }
    free(in_buf);
    free(out_buf);
    return 0;
}

int main(int argc, char **argv) {
    const char *path = (argc > 1) ? argv[1] : "./libcivic_dsp.so";
    void *lib = dlopen(path, RTLD_NOW | RTLD_LOCAL);
    if (!lib) { fprintf(stderr, "dlopen failed: %s\n", dlerror()); return 1; }
    const aeli_v3_t *aeli = (const aeli_v3_t *)dlsym(lib, "AELI");
    if (!aeli) { fprintf(stderr, "dlsym AELI failed: %s\n", dlerror()); return 2; }

    uuid_t_ae uuid = { 0x9c4d10c0U, 0x4800, 0x4a17, 0xb100, { 0x00, 0xc1, 0x71, 0xcd, 0x50, 0x01 } };
    void **h = NULL;
    if (aeli->create_effect(&uuid, 0, 0, &h) != 0 || !h) {
        fprintf(stderr, "create_effect failed\n");
        return 3;
    }
    const itfe_t *it = *(const itfe_t **)h;
    int32_t st = 0; uint32_t rsz = 4;
    it->command(h, 3 /* ENABLE */, 0, NULL, &rsz, &st);

    if (argc >= 5 && strcmp(argv[2], "--wav") == 0) {
        int rc = run_wav_mode(h, it, argv[3], argv[4]);
        aeli->release_effect(h);
        return rc;
    }

    // Enable ALL Option B DSP stages simultaneously
    set_param(h, it, 1, 1);      // Cabin 5-band VDC EQ ON
    set_param(h, it, 5, 1);      // Seat Mode = Driver (1.30 ms L TA)
    set_param(h, it, 6, 1);      // 10-band GEQ ON
    set_param(h, it, 7, 135);    // Wide Stage = 135%
    set_param(h, it, 8, 3500);   // Sub-Bass = +3.5 dB
    set_param(h, it, 9, 2000);   // Clarity = +2.0 dB
    set_param(h, it, 4, -3000);  // Headroom = -3.0 dB
    for (uint32_t b = 0; b < 10; b++) {
        int32_t g = (b == 1) ? 3500 : (b == 5 ? 1500 : (b == 8 ? -1500 : 1000));
        set_param(h, it, 100 + b, g);
    }

    enum { FRAMES = 512, BLOCKS = 2000 };
    int16_t in[FRAMES * 2], out[FRAMES * 2];
    for (int i = 0; i < FRAMES; i++) {
        double t = (double)i / 48000.0;
        in[i * 2]     = (int16_t)(16000.0 * sin(2.0 * 3.1415926535 * 440.0 * t));
        in[i * 2 + 1] = (int16_t)(14000.0 * sin(2.0 * 3.1415926535 * 440.0 * t + 0.4));
    }
    abuf_t ib = { FRAMES, in }, ob = { FRAMES, out };
    // Warmup
    for (int i = 0; i < 10; i++) it->process(h, &ib, &ob);

    uint64_t t0 = now_ns();
    int32_t peak = 0;
    for (int i = 0; i < BLOCKS; i++) {
        it->process(h, &ib, &ob);
        int32_t v = abs((int)out[(i & 255) * 2]);
        if (v > peak) peak = v;
    }
    uint64_t dt_ns = now_ns() - t0;
    double us_per_block = (double)dt_ns / (double)BLOCKS / 1000.0;
    double budget_us = (double)FRAMES * 1000000.0 / 48000.0; // 10666.7 us
    double rt_pct = 100.0 * us_per_block / budget_us;
    printf("CIVIC_DSP_BENCH_OK blocks=%d frames=%d us_per_block=%.2f budget_us=%.1f rt_cpu_pct=%.3f%% peak=%d\n",
           BLOCKS, FRAMES, us_per_block, budget_us, rt_pct, peak);

    // Pure Flat-EQ + DTS Neural Surround ONLY (no cabin EQ, no GEQ, no shelves, no TA/trim)
    set_param(h, it, 1, 0);      // Cabin EQ OFF (Flat EQ)
    set_param(h, it, 5, 0);      // Seat Mode = Balanced (no TA/trim)
    set_param(h, it, 6, 0);      // 10-band GEQ OFF
    set_param(h, it, 7, 100);    // Static M/S width = 100% (off)
    set_param(h, it, 8, 0);      // Bass shelf = 0
    set_param(h, it, 9, 0);      // Clarity shelf = 0
    set_param(h, it, 4, 0);      // Headroom = 0 dB
    set_param(h, it, 10, 75);    // DTS Neural-style adaptive surround = 75%
    it->command(h, 2 /* RESET */, 0, NULL, &rsz, &st);

    for (int i = 0; i < 10; i++) it->process(h, &ib, &ob);
    uint64_t nt0 = now_ns();
    for (int i = 0; i < BLOCKS; i++) {
        it->process(h, &ib, &ob);
    }
    uint64_t ndt_ns = now_ns() - nt0;
    int32_t npeak = 0;
    for (int i = 0; i < FRAMES * 2; i++) {
        int32_t v = abs((int)out[i]);
        if (v > npeak) npeak = v;
    }
    double nus = (double)ndt_ns / (double)BLOCKS / 1000.0;
    double nrt_pct = 100.0 * nus / budget_us;
    printf("CIVIC_DSP_NEURAL_FLATEQ_OK blocks=%d frames=%d us_per_block=%.2f rt_cpu_pct=%.3f%% peak=%d\n",
           BLOCKS, FRAMES, nus, nrt_pct, npeak);

    // Realistic multi-tone lossy signal (< 11 kHz) so HF Restorer & Sony F76 run full synthesis
    int16_t in_lossy[FRAMES * 2];
    for (int i = 0; i < FRAMES; i++) {
        double t = (double)i / 48000.0;
        double m = 5000.0 * sin(2.0 * 3.1415926535 * 440.0 * t)
                 + 4500.0 * sin(2.0 * 3.1415926535 * 5500.0 * t)
                 + 4500.0 * sin(2.0 * 3.1415926535 * 8000.0 * t)
                 + 3500.0 * sin(2.0 * 3.1415926535 * 10500.0 * t);
        double s = 1800.0 * sin(2.0 * 3.1415926535 * 1370.0 * t);
        in_lossy[i * 2]     = (int16_t)(m + s);
        in_lossy[i * 2 + 1] = (int16_t)(m - s);
    }
    abuf_t ib_lossy = { FRAMES, in_lossy };

    // Pure Flat-EQ + DTS Neural Surround (50%) + Clean-Room HF Restorer (75%)
    set_param(h, it, 10, 50);
    set_param(h, it, 11, 75);
    it->command(h, 2 /* RESET */, 0, NULL, &rsz, &st);
    for (int i = 0; i < 10; i++) it->process(h, &ib_lossy, &ob);
    uint64_t ht0 = now_ns();
    for (int i = 0; i < BLOCKS; i++) {
        it->process(h, &ib_lossy, &ob);
    }
    uint64_t hdt_ns = now_ns() - ht0;
    int32_t hpeak = 0;
    for (int i = 0; i < FRAMES * 2; i++) {
        int32_t v = abs((int)out[i]);
        if (v > hpeak) hpeak = v;
    }
    double hus = (double)hdt_ns / (double)BLOCKS / 1000.0;
    double hrt_pct = 100.0 * hus / budget_us;
    printf("CIVIC_DSP_NEURAL_HF_FLATEQ_OK blocks=%d frames=%d us_per_block=%.2f rt_cpu_pct=%.3f%% peak=%d\n",
           BLOCKS, FRAMES, hus, hrt_pct, hpeak);

    // Pure Flat-EQ + Native Sony DSEE HX 1x (HEQ+F76 level 12) ONLY
    set_param(h, it, 10, 0);     // Neural OFF
    set_param(h, it, 11, 0);     // Clean-room HF OFF
    set_param(h, it, 12, 12);    // Sony DSEE HX 1x level 12
    it->command(h, 2 /* RESET */, 0, NULL, &rsz, &st);
    for (int i = 0; i < 10; i++) it->process(h, &ib_lossy, &ob);
    uint64_t dt0 = now_ns();
    for (int i = 0; i < BLOCKS; i++) {
        it->process(h, &ib_lossy, &ob);
    }
    uint64_t ddt_ns = now_ns() - dt0;
    int32_t dpeak = 0;
    for (int i = 0; i < FRAMES * 2; i++) {
        int32_t v = abs((int)out[i]);
        if (v > dpeak) dpeak = v;
    }
    double dus = (double)ddt_ns / (double)BLOCKS / 1000.0;
    double drt_pct = 100.0 * dus / budget_us;
    printf("CIVIC_DSP_DSEE_HX_FLATEQ_OK blocks=%d frames=%d us_per_block=%.2f rt_cpu_pct=%.3f%% peak=%d\n",
           BLOCKS, FRAMES, dus, drt_pct, dpeak);

    // Pure Flat-EQ + DTS Neural Surround (50%) + Native Sony DSEE HX 1x (level 12)
    set_param(h, it, 10, 50);
    set_param(h, it, 12, 12);
    it->command(h, 2 /* RESET */, 0, NULL, &rsz, &st);
    for (int i = 0; i < 10; i++) it->process(h, &ib_lossy, &ob);
    uint64_t ndt0 = now_ns();
    for (int i = 0; i < BLOCKS; i++) {
        it->process(h, &ib_lossy, &ob);
    }
    uint64_t nddt_ns = now_ns() - ndt0;
    int32_t ndpeak = 0;
    for (int i = 0; i < FRAMES * 2; i++) {
        int32_t v = abs((int)out[i]);
        if (v > ndpeak) ndpeak = v;
    }
    double ndus = (double)nddt_ns / (double)BLOCKS / 1000.0;
    double ndrt_pct = 100.0 * ndus / budget_us;
    printf("CIVIC_DSP_NEURAL_DSEE_FLATEQ_OK blocks=%d frames=%d us_per_block=%.2f rt_cpu_pct=%.3f%% peak=%d\n",
           BLOCKS, FRAMES, ndus, ndrt_pct, ndpeak);

    aeli->release_effect(h);
    return 0;
}
