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

static void set_param(void **h, const itfe_t *it, uint32_t pid, int32_t val) {
    uint32_t pkt[5] = { 0, 4, 4, pid, (uint32_t)val };
    int32_t st = -1;
    uint32_t rsz = 4;
    it->command(h, 5 /* SET_PARAM */, sizeof(pkt), pkt, &rsz, &st);
}

static uint64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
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
    aeli->release_effect(h);
    return 0;
}
