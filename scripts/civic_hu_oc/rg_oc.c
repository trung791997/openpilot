#define _GNU_SOURCE
#define _LARGEFILE64_SOURCE
/* rg_oc: mild CPU overclock for the 10th-gen Civic head unit (Tegra 3, kernel 3.1.10+, fw 1.F1A3.79), RAM-only.
 *
 *   rg_oc check          read every word and the regulator, change nothing
 *   rg_oc on  [khz]      voltage up first, then clock (default 1400000 kHz @ VID 0x44 = 1170 mV)
 *   rg_oc off            clock down first, then voltage; kernel words back to stock
 *   rg_oc watch [khz]    daemon: on while the car is on, off within 0.25 s of key-off (long before LP0 suspend),
 *                        clock capped the moment the screen sleeps, off at die >= 78 C or a regulator fault;
 *                        stop with `touch /dev/rg/oc.stop` or SIGTERM
 *
 * Same sequence as the deployed scripts in the notes: cap 900 MHz, I2C fix, pulse-skipper delay, voltage up in
 * 10 mV / 50 ms steps, then clock up in 100 MHz steps (never one jump); key-off / screen-off checked before every
 * voltage and clock step. Built with -DRG_FAKE, every device is a file under $RG_ROOT (emulator test only).
 *
 * Nothing is written to flash: kernel RAM words via /dev/mem and the CPU regulator's volatile VID register.
 * A reboot or power cut returns the unit to stock. Every write is gated: the tool refuses unless each word holds
 * its stock value (or exactly the value this tool wrote).
 *
 * Facts (word addresses, stock values, regulator registers, ordering rules) come from public notes on the same
 * unit family ("cpu-overclock.md", firmware 1.F1A2.45); the code is ours. Known failure modes from those notes:
 * a clock above what the voltage supports freezes the unit; 80 mV voltage jumps under load froze it; the I2C
 * interrupt handler loses transfers above stock clock (patched below); resuming from LP0 with the raised tables
 * in RAM runs the CPU at full clock on stock voltage (hence `off` at key-off, before the 55 s LP0 timer).
 */
#include <errno.h>
#ifdef __APPLE__
#define off64_t off_t
#define pread64 pread
#define pwrite64 pwrite
#define O_LARGEFILE 0
#endif
#include <fcntl.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <sys/wait.h>
#ifdef __BIONIC__
#include <sys/system_properties.h>
#endif
#include <time.h>
#include <unistd.h>
#include <linux/i2c.h>
#include <linux/i2c-dev.h>
#include <pthread.h>

#define STOCK_KHZ 900000u
#define MIN_KHZ 450000u
#define VID_STOCK 0x2e      /* 950 mV, 10 mV per step */
#define VID_MAX 0x44        /* 1170 mV: highest this tool will set */
#define REG_BUS "/dev/i2c-4"
#define REG_ADDR 0x3a
#define REG_VID 0x07
#define REG_STATUS 0x04
#define REG_VIDMAX 0x02     /* hard ceiling: the regulator flags status bit 1 and holds the output at this when VID is
                             * above it (car 12-16: VID 0x44 read back but status 0x02); raised before VID goes up */
#define VIDMAX_SAVED "/dev/rg/oc.vidmax"   /* the ceiling as found, so `off` (any process) can put it back */
#define TEMP_HOT 78000      /* millidegrees: go back to stock */
#define TEMP_OK 70000       /* allowed to come back on */
#define LOG "/dev/rg/oc.log"
#define STOP "/dev/rg/oc.stop"
#define CF "/sys/devices/system/cpu/cpu0/cpufreq/"
#define USER_CAP "/sys/module/cpu_tegra/parameters/cpu_user_cap"

/* word index = physical address / 4 (kernel virt 0xc0000000 = phys 0x80000000) */
enum { W_FT0, W_FT1, W_CPUG, W_DVFS20, W_DVFS43, W_SKIP, W_I2C_A, W_I2C_B, NW };
/* Verified against Civic 1.F1A3.79 nor_boot.img kernel Image + kallsyms:
 *   freq_table_900MHz+0x4  = 0x8084cbdc (539046647)
 *   freq_table_900MHz+0xc  = 0x8084cbe4 (539046649)
 *   tegra_clk_virtual_cpu_g+0x38 = 0x808412e8 (539034810)
 *   cpu_dvfs_table[35]+0x50      = 0x80858c40 (539058960)
 *   cpu_dvfs_table[35]+0xac      = 0x80858c9c (539058983)
 *   skipper_delay                = 0x80841460 (539034904)
 *   tegra_i2c_isr+0x3c           = 0x803efac8 (537902770)
 *   tegra_i2c_isr+0x2f0          = 0x803efd7c (537902943)
 *   cpufreq_cpu_data (per-cpu)   = 0x80811e6c, __per_cpu_offset[0] = 0x808370f0 (539024444)
 */
static const struct { const char *name; uint32_t idx, stock; } W[NW] = {
    {"freq_table[0]", 539046647u, 450000u},
    {"freq_table[1]", 539046649u, 900000u},
    {"cpu_g max Hz", 539034810u, 900000000u},
    {"dvfs cap 20", 539058960u, 900000000u},
    {"dvfs cap 43", 539058983u, 900000000u},
    {"pulse skipper us", 539034904u, 10u},
    {"i2c isr beq", 537902770u, 0x0a000071u},
    {"i2c isr warn", 537902943u, 0xe5910000u},
};
static const uint32_t I2C_FIXED[2] = {0x0a00000fu, 0xeaffff62u};
#define W_PCPU_OFF0 539024444u          /* __per_cpu_offset[0] @ phys 0x808370f0 */
#define CPUFREQ_DATA_PHYS 0x80811e6cu   /* cpufreq_cpu_data base @ phys 0x80811e6c */
#define W_POLPTR 542396315u             /* fallback / RG_FAKE slot */
/* policy words: +4 cpuinfo.max_freq, +5 cpuinfo.min_freq, +7 min, +8 max */

static int memfd = -1;
static FILE *logf;
static volatile int fb_asleep;      /* set by the screen-sleep thread */

#ifdef RG_FAKE
/* Emulator test build: /dev/mem, the regulator, sysfs, car state and screen state are files under $RG_ROOT,
 * and a tiny cpufreq model decides the current clock. Every change is traced with the resulting (VID, clock). */
static char froot[200];
static const char *P(const char *path) {
    /* per thread: the screen-sleep thread calls this every 10 ms, and with one shared ring both threads could take
     * the same slot, so the main loop's "is there a stop file" check sometimes looked at the fake "fb" file instead
     * (which always exists) and quit at once (fake build only; the real build uses the paths as they are) */
    static __thread char b[4][300]; static __thread int k; k = (k + 1) & 3;
    const char *n = strrchr(path, '/'); snprintf(b[k], sizeof b[k], "%s/%s", froot, n ? n + 1 : path); return b[k];
}
#define MEMPATH P("mem")
#else
#define P(x) (x)
#define MEMPATH "/dev/mem"
#endif

static void lg(const char *fmt, ...) {
    char b[256]; va_list ap; va_start(ap, fmt); vsnprintf(b, sizeof b, fmt, ap); va_end(ap);
    time_t t = time(0); struct tm tm; localtime_r(&t, &tm);
    fprintf(stderr, "%s\n", b);
    if (logf) { fprintf(logf, "%02d:%02d:%02d %s\n", tm.tm_hour, tm.tm_min, tm.tm_sec, b); fflush(logf); }
}

static int rd(uint32_t idx, uint32_t *v) {
    return pread64(memfd, v, 4, (off64_t)idx * 4) == 4 ? 0 : -1;
}
static int wr(uint32_t idx, uint32_t v) {
    uint32_t back;
    if (pwrite64(memfd, &v, 4, (off64_t)idx * 4) != 4) return -1;
#ifdef RG_FAKE
    { void ftrace(const char *, unsigned, unsigned); ftrace("mem", idx, v); }
#endif
    return rd(idx, &back) == 0 && back == v ? 0 : -1;
}

#ifdef RG_FAKE
static int sysw_fake(const char *path, unsigned v);
#endif
static int sysw(const char *path, unsigned v) {
#ifdef RG_FAKE
    if (sysw_fake(path, v)) return -1;
#endif
    int fd = open(P(path), O_WRONLY | O_TRUNC); if (fd < 0) return -1;
    char b[32]; int n = snprintf(b, sizeof b, "%u", v);
    int r = write(fd, b, n) == n ? 0 : -1; close(fd);
#ifdef RG_FAKE
    { void ftrace(const char *, unsigned, unsigned); ftrace(strstr(path, "user_cap") ? "cap" : "max", 0, v); }
#endif
    return r;
}
static long sysr(const char *path) {
#ifdef RG_FAKE
    long fake_cur(void); if (strstr(path, "scaling_cur_freq")) return fake_cur();
#endif
    char b[32] = {0}; int fd = open(P(path), O_RDONLY); if (fd < 0) return -1;
    int n = read(fd, b, sizeof b - 1); close(fd); return n > 0 ? strtol(b, 0, 10) : -1;
}

static void msleep(int ms) { struct timespec t = {ms / 1000, (ms % 1000) * 1000000L}; nanosleep(&t, 0); }

/* regulator: SMBus byte access, forced (the kernel driver owns the address) */
static int reg_io(int write, uint8_t reg, uint8_t *val) {
#ifdef RG_FAKE
    int ff = open(P("reg"), O_RDWR); if (ff < 0) return -1;
    int rr = (write ? pwrite(ff, val, 1, reg) : pread(ff, val, 1, reg)) == 1 ? 0 : -1;
    if (!write && rr == 0 && reg == REG_STATUS) {   /* like the chip: bit 1 while VID is above the ceiling */
        uint8_t vd = 0, vm = 0; pread(ff, &vd, 1, REG_VID); pread(ff, &vm, 1, REG_VIDMAX); if (vd > vm) *val |= 0x02;
    }
    close(ff);
    if (write && rr == 0) { void ftrace(const char *, unsigned, unsigned); ftrace("reg", reg, *val); }
    return rr;
#endif
    int fd = open(REG_BUS, O_RDWR); if (fd < 0) return -1;
    int r = -1;
    if (ioctl(fd, I2C_SLAVE_FORCE, REG_ADDR) == 0) {
        for (int tries = 0; tries < 5 && r < 0; tries++) {
            union i2c_smbus_data d; struct i2c_smbus_ioctl_data a;
            a.read_write = write ? I2C_SMBUS_WRITE : I2C_SMBUS_READ;
            a.command = reg; a.size = I2C_SMBUS_BYTE_DATA; a.data = &d;
            if (write) d.byte = *val;
            if (ioctl(fd, I2C_SMBUS, &a) == 0) { if (!write) *val = d.byte; r = 0; } else msleep(5);
        }
    }
    close(fd); return r;
}
static int vid_get(void) { uint8_t v; return reg_io(0, REG_VID, &v) ? -1 : v; }
static int reg_status(void) { uint8_t v; return reg_io(0, REG_STATUS, &v) ? -1 : v; }
static int vidmax_get(void) { uint8_t v; return reg_io(0, REG_VIDMAX, &v) ? -1 : v; }
static int vidmax_set(int v) { uint8_t b = v; return reg_io(1, REG_VIDMAX, &b) == 0 && vidmax_get() == v ? 0 : -1; }
static int vid_set(int v) { uint8_t b = v; return reg_io(1, REG_VID, &b) == 0 && vid_get() == v ? 0 : -1; }
static int car_on(void);
static int guarded;      /* set while `watch` runs: abort a ramp-up on key-off or screen-off */
static int must_abort(void) { return guarded && (fb_asleep || !car_on()); }
/* one 10 mV step every 50 ms; going up, stop as soon as the car goes off or the screen sleeps */
static int vid_ramp(int to) {
    int v = vid_get(); if (v < 0) return -1;
    while (v != to) {
        if (v < to && must_abort()) { lg("ramp: aborted at VID %#x (key-off / screen-off)", v); return -1; }
        v += v < to ? 1 : -1; if (vid_set(v)) { lg("VID write %#x failed", v); return -1; } msleep(50);
    }
    return 0;
}

/* die temperature in millidegrees, first readable source; -1 if none */
static const char *temp_path;
static long temp_get(void) {
    /* TMP411 remote (die) sensor on I2C bus 4, millidegrees: the Clarity unit has no thermal zone (car 12-15; path
     * from Mylo's HeadUnitRE hardware notes, facts only). Above stock clock its reads can fail (I2C interrupt race):
     * the watch treats 3 failed reads in a row as a fault and goes back to stock. */
    static const char *cands[] = {"/sys/bus/i2c/drivers/tmon-tmp411-sensor/4-004d/remote_temp",
        "/sys/class/thermal/thermal_zone0/temp", "/sys/class/hwmon/hwmon0/device/temp2_input",
        "/sys/class/hwmon/hwmon0/temp2_input", "/sys/class/hwmon/hwmon0/device/temp1_input", 0};
    if (!temp_path) for (int i = 0; cands[i]; i++) if (sysr(cands[i]) > 0) { temp_path = cands[i]; break; }
#ifdef RG_FAKE
    if (!temp_path && sysr("temp") > 0) temp_path = "temp";
#endif
    if (!temp_path) return -1;
    long t = sysr(temp_path);
    return t >= 0 && t < 1000 ? t * 1000 : t;   /* some drivers report whole degrees */
}

static uint32_t pol_w;   /* word index of cpu0's policy */
static uint32_t resolve_polptr_idx(void) {
    uint32_t off0 = 0;
    if (rd(W_PCPU_OFF0, &off0) == 0 && off0 != 0 && (off0 & 3) == 0) {
        uint32_t phys = CPUFREQ_DATA_PHYS + off0;
        if (phys >= 0x80000000u && phys < 0xc0000000u) return phys / 4;
    }
    return W_POLPTR;
}
static int find_policy(void) {
    uint32_t p, a, b, c, d, pidx = resolve_polptr_idx();
    if (rd(pidx, &p)) return -1;
    if (p < 0xc0000000u || p >= 0xf0000000u || (p & 3)) { lg("policy pointer %#x not a kernel address", p); return -1; }
    uint32_t w = (p - 0x40000000u) / 4;
    pol_w = 0;
    rd(w + 4, &a); rd(w + 5, &b); rd(w + 7, &c); rd(w + 8, &d);
    long smax = sysr(CF "scaling_max_freq"), smin = sysr(CF "scaling_min_freq");
    lg("policy @%#x: cpuinfo max %u min %u, min %u max %u (sysfs %ld/%ld)", p, a, b, c, d, smin, smax);
    /* the words must match what the kernel itself reports */
    if (b != MIN_KHZ || c != (uint32_t)smin || d != (uint32_t)smax || (a != STOCK_KHZ && a != d && !(a >= 1000000u && a <= 1400000u))) return -1;
    pol_w = w;
    return 0;
}

static int target_khz = 1400000;
static uint32_t on_value(int i) {
    switch (i) {
    case W_FT0: return STOCK_KHZ;
    case W_FT1: return target_khz;
    case W_CPUG: case W_DVFS20: case W_DVFS43: return (uint32_t)target_khz * 1000u;
    case W_SKIP: return 100;
    case W_I2C_A: return I2C_FIXED[0];
    default: return I2C_FIXED[1];
    }
}

static int ours(int i, uint32_t v);

/* 0 = all stock, 1 = all as `on` wrote them, -1 = anything else (refuse) */
static int state(int verbose) {
    int stock = 1, on = 1;
    for (int i = 0; i < NW; i++) {
        uint32_t v; if (rd(W[i].idx, &v)) { lg("/dev/mem read failed (%s)", strerror(errno)); return -1; }
        int is_stock = v == W[i].stock, is_on = v == on_value(i);
        /* the I2C fix may stay in place while the clock is stock */
        if (i >= W_I2C_A && v == on_value(i)) is_stock = 1;
        if (verbose) lg("%-18s %#010x  %s", W[i].name, v, is_stock ? "stock" : is_on ? "ours" :
                         ours(i, v) ? "ours (other target)" : "UNKNOWN");   /* label only: a watch at another speed */
        stock &= is_stock; on &= is_on;
    }
    return stock ? 0 : on ? 1 : -1;
}

static int cpu_off(void);

static int cpu_on(void) {
    int s = state(0);
    if (s == 1) return 0;
    if (s < 0) { lg("refusing: kernel words are not stock (different firmware?)"); return -1; }
    if (find_policy()) { lg("refusing: policy words do not match"); return -1; }
    int v = vid_get(), st = reg_status();
    if (v != VID_STOCK || st != 0) { lg("refusing: regulator VID %#x status %#x (want %#x / 0)", v, st, VID_STOCK); return -1; }
    int vid = VID_MAX;   /* 1170 mV: what 1400 MHz ran at in the notes; lower clocks keep the same margin */
    lg("on: %d kHz @ VID %#x (%d mV)", target_khz, vid, 950 + (vid - VID_STOCK) * 10);
    sysw(USER_CAP, STOCK_KHZ);                                     /* hold 900 MHz while we prepare */
    for (int i = W_I2C_A; i <= W_I2C_B; i++) if (wr(W[i].idx, on_value(i))) goto fail;
    if (wr(W[W_SKIP].idx, 100)) goto fail;                         /* 100 us around PLL relock */
    {   /* ceiling up to the target first (never above VID_MAX); keep the value found so `off` restores it */
        int vm = vidmax_get();
        if (vm < 0) { lg("on: cannot read the regulator ceiling"); goto fail; }
        if (vm < vid) {
            if (access(P(VIDMAX_SAVED), F_OK) != 0) { FILE *f = fopen(P(VIDMAX_SAVED), "w"); if (!f) goto fail; fprintf(f, "%d\n", vm); fclose(f); }
            if (vidmax_set(vid)) { lg("on: ceiling write %#x failed", vid); goto fail; }
            lg("on: regulator ceiling %#x -> %#x", vm, vid);
        }
    }
    if (vid_ramp(vid)) goto fail;                                  /* voltage first */
    msleep(200);                                                   /* let the regulator settle */
    if (must_abort()) { lg("on: aborted at full voltage (key-off / screen-off)"); errno = EINTR; goto fail; }
    {   /* settled = status 0 and VID read back at the target; give it up to 1 s (car 12-16: one read 200 ms after the
         * ramp failed every time at 0x44), and log what it reported so a real fault can be told from a slow flag */
        int rs = -1, rv = -1;
        for (int i = 0; i < 9; i++) { rs = reg_status(); rv = vid_get(); if (rs == 0 && rv == vid) break; msleep(100); }
        if (rs != 0 || rv != vid) { lg("on: regulator not settled at %#x (status %#x, VID read %#x)", vid, rs, rv); goto fail; }
    }
    if (wr(W[W_FT0].idx, STOCK_KHZ)) goto fail;
    /* then clock, 100 MHz at a time, one second apart (one 900 -> high jump froze the unit in the notes) */
    int final = target_khz;
    for (int k = 1000000; k <= final; k += 100000) {
        if (k + 100000 > final) k = final;
        if (must_abort()) { lg("on: aborted at %d kHz (key-off / screen-off)", k); errno = EINTR; target_khz = final; goto fail; }
        target_khz = k;
        for (int i = W_FT1; i <= W_DVFS43; i++) if (wr(W[i].idx, on_value(i))) { target_khz = final; goto fail; }
        if (wr(pol_w + 4, k)) { target_khz = final; goto fail; }    /* cpuinfo.max_freq, so sysfs accepts it */
        if (k == 1000000) sysw(USER_CAP, 0);
        if (sysw(CF "scaling_max_freq", k)) { target_khz = final; goto fail; }
        lg("on: step %d kHz, cur %ld", k, sysr(CF "scaling_cur_freq"));
        if (k == final) break;
        for (int j = 0; j < 20; j++) {                             /* 1 s between steps, still watching the key */
            if (must_abort()) { lg("on: aborted after %d kHz (key-off / screen-off)", k); errno = EINTR; target_khz = final; goto fail; }
            msleep(50);
        }
    }
    target_khz = final;
    lg("on: cur %ld kHz, VID %#x, status %#x, temp %ld", sysr(CF "scaling_cur_freq"), vid_get(), reg_status(), temp_get());
    return 0;
fail:
    lg("on: step failed (%s), going back to stock", strerror(errno));
    cpu_off();
    return -1;
}

/* a value `on` could have written at any target (the off path writes nothing else) */
static int ours(int i, uint32_t v) {
    switch (i) {
    case W_FT0: return v == STOCK_KHZ;
    case W_FT1: return v >= 1000000u && v <= 1400000u;
    case W_CPUG: case W_DVFS20: case W_DVFS43: return v >= 1000000000u && v <= 1400000000u;
    case W_SKIP: return v == 100;
    default: return 0;
    }
}

static int cpu_off(void) {
    sysw(USER_CAP, STOCK_KHZ);                                     /* clock first */
    sysw(CF "scaling_max_freq", STOCK_KHZ);
    for (int i = 0; i < 40 && sysr(CF "scaling_cur_freq") > (long)STOCK_KHZ; i++) msleep(25);
    if (sysr(CF "scaling_cur_freq") > (long)STOCK_KHZ) lg("off: clock still above 900 MHz, keeping voltage");
    else {
        uint32_t v;
        if (!pol_w && find_policy()) pol_w = 0;
        /* only undo a value this tool could have written */
        if (pol_w && rd(pol_w + 4, &v) == 0 && v >= 1000000u && v <= 1400000u) wr(pol_w + 4, STOCK_KHZ);
        if (pol_w && rd(pol_w + 8, &v) == 0 && v >= 1000000u && v <= 1400000u) wr(pol_w + 8, STOCK_KHZ);  /* policy->max */
        for (int i = W_FT0; i <= W_SKIP; i++)
            if (rd(W[i].idx, &v) == 0 && v != W[i].stock && ours(i, v)) wr(W[i].idx, W[i].stock);
        int vid = vid_get();
        if (vid > VID_STOCK && vid <= VID_MAX) vid_ramp(VID_STOCK);  /* then voltage */
        /* then the ceiling back to what `on` found, once the voltage is at stock and only if it still holds ours */
        long saved = sysr(VIDMAX_SAVED), vm = vidmax_get();
        if (saved >= VID_STOCK && saved < VID_MAX && vid_get() == VID_STOCK && vm > saved && vm <= VID_MAX) {
            if (vidmax_set((int)saved) == 0) { unlink(P(VIDMAX_SAVED)); lg("off: regulator ceiling back to %#lx", saved); }
            else lg("off: ceiling restore to %#lx failed (harmless: voltage is at stock)", saved);
        } else if (saved >= 0 && vm == saved) unlink(P(VIDMAX_SAVED));
    }
    sysw(USER_CAP, 0);
    lg("off: cur %ld kHz, VID %#x", sysr(CF "scaling_cur_freq"), vid_get());
    return 0;
}

#ifndef __BIONIC__
static void prop_get_cmd(const char *name, char *out, size_t sz) {
    out[0] = 0;
    int pf[2];
    if (pipe(pf) != 0) return;
    pid_t pid = fork();
    if (pid == 0) {
        close(pf[0]);
        dup2(pf[1], 1);
        close(pf[1]);
        int dn = open("/dev/null", O_WRONLY);
        if (dn >= 0) { dup2(dn, 2); close(dn); }
        execl("/system/bin/getprop", "getprop", name, (char *)0);
        _exit(127);
    }
    close(pf[1]);
    if (pid > 0) {
        ssize_t n = read(pf[0], out, sz - 1);
        if (n > 0) {
            out[n] = 0;
            while (n > 0 && (out[n-1] == '\n' || out[n-1] == '\r')) out[--n] = 0;
        }
        int st;
        waitpid(pid, &st, 0);
    }
    close(pf[0]);
}
#endif
static int car_on(void) {
#ifdef RG_FAKE
    return sysr("car") == 1;
#endif
#ifdef __BIONIC__
    char a[PROP_VALUE_MAX] = {0}, b[PROP_VALUE_MAX] = {0};
    __system_property_get("sys.hmi_service_started", a);
    __system_property_get("sys.hmi_service_keyoff", b);
#else
    char a[64] = {0}, b[64] = {0};
    prop_get_cmd("sys.hmi_service_started", a, sizeof a);
    prop_get_cmd("sys.hmi_service_keyoff", b, sizeof b);
#endif
    return strcmp(a, "1") == 0 && strcmp(b, "1") != 0;
}

/* Screen sleep: the kernel suspends ~150 ms after wait_for_fb_sleep returns, so cap the clock at once
 * (no voltage ramp here: the regulator resets to stock in LP0, and stock tables make resume run at 900 MHz). */
static void fast_cap(void) {
    sysw(USER_CAP, STOCK_KHZ); sysw(CF "scaling_max_freq", STOCK_KHZ);
    uint32_t v;
    for (int i = W_FT0; i <= W_SKIP; i++) if (rd(W[i].idx, &v) == 0 && v != W[i].stock) {
        int ok = (i == W_FT0) ? v == STOCK_KHZ : (i == W_FT1) ? v >= 1000000u && v <= 1400000u
               : (i == W_SKIP) ? v == 100 : v >= 1000000000u && v <= 1400000000u;
        if (ok && i != W_SKIP) wr(W[i].idx, W[i].stock);
    }
    if (pol_w && rd(pol_w + 4, &v) == 0 && v >= 1000000u && v <= 1400000u) wr(pol_w + 4, STOCK_KHZ);
}
static int fb_blocking_read(const char *path) {
#ifdef RG_FAKE
    /* fake: the file "fb" holds 1 while the screen sleeps */
    for (;;) { long s = sysr("fb"); if ((strstr(path, "sleep") && s == 1) || (strstr(path, "wake") && s != 1)) return 0; msleep(10); }
#endif
    char b[16]; int fd = open(path, O_RDONLY); if (fd < 0) return -1;
    int n = read(fd, b, sizeof b); close(fd); return n >= 0 ? 0 : -1;
}
static void *fb_thread(void *x) {
    (void)x;
    for (;;) {
        if (fb_blocking_read("/sys/power/wait_for_fb_sleep")) { lg("fb: no wait_for_fb_sleep, relying on key-off only"); return 0; }
        fb_asleep = 1; fast_cap(); lg("fb: screen off, clock capped at 900 MHz");
        if (fb_blocking_read("/sys/power/wait_for_fb_wake")) return 0;
        fb_asleep = 0; lg("fb: screen on");
    }
}

static volatile sig_atomic_t quit;
static void on_sig(int s) { (void)s; quit = 1; }

static int watch(void) {
    struct sigaction sa; memset(&sa, 0, sizeof sa);
    sa.sa_handler = on_sig; sigaction(SIGTERM, &sa, 0); sigaction(SIGINT, &sa, 0);
    sa.sa_handler = SIG_IGN; sigaction(SIGHUP, &sa, 0);
    unlink(P(STOP));
    guarded = 1;
    pthread_t th; pthread_create(&th, 0, fb_thread, 0); pthread_detach(th);
    int applied = state(0) == 1, on_for = 0, tripped = 0;
    lg("watch: %d kHz, temp source %s", target_khz, temp_get() >= 0 ? temp_path : "NONE");
    if (temp_get() < 0) { lg("watch: no temperature reading, refusing"); return 1; }
    long t = temp_get(); int st = reg_status(), tick = 0, bad = 0;
    while (!quit && access(P(STOP), F_OK) != 0) {
        /* key-off and screen-off every 250 ms; temperature and regulator status (I2C) once a second */
        int on = car_on() && !fb_asleep;
        on_for = on ? on_for + 1 : 0;
        if (tick++ % 4 == 0) {   /* read even at stock: a fault trip clears only once it is gone */
            t = temp_get(); st = reg_status();
            bad = t < 0 ? bad + 1 : 0;
        }
        int blind = bad >= 3;   /* no temperature for 3 s: not safe to stay up */
        if (applied && (!on || t >= TEMP_HOT || st != 0 || blind)) {
            lg("watch: %s (temp %ld, status %#x) -> stock", !on ? "key-off / screen-off" : blind ? "temperature unreadable"
                : t >= TEMP_HOT ? "hot" : "regulator fault", t, st);
            cpu_off(); applied = 0; if (on) tripped = 1;
        }
        if (tripped && t >= 0 && t <= TEMP_OK && st == 0) { tripped = 0; lg("watch: trip cleared (temp %ld)", t); }
        if (!applied && !tripped && on_for >= 12) {     /* car on (and screen on) for 3 s */
            applied = cpu_on() == 0;
            if (!applied) { on = car_on() && !fb_asleep; tripped = on; on_for = 0; }   /* aborted by key-off: not a trip */
        }
        msleep(250);
    }
    if (applied || state(0) != 0) cpu_off();
    lg("watch: stopped");
    return 0;
}

int main(int argc, char **argv) {
    if (argc < 2) { fprintf(stderr, "usage: rg_oc check|on [khz]|off|watch [khz]\n"); return 2; }
    if (argc > 2 && strcmp(argv[1], "poke")) {
        target_khz = atoi(argv[2]);
        if (target_khz < 1000000 || target_khz > 1400000 || target_khz % 1000) { fprintf(stderr, "khz must be 1000000..1400000\n"); return 2; }
    }
#ifdef RG_FAKE
    snprintf(froot, sizeof froot, "%s", getenv("RG_ROOT") ? getenv("RG_ROOT") : "/data/local/tmp/octest");
#endif
    logf = fopen(P(LOG), "a");
#ifdef RG_FAKE
    memfd = open(MEMPATH, O_RDWR | O_CREAT | O_LARGEFILE, 0600);
#else
    memfd = open(MEMPATH, strcmp(argv[1], "check") ? O_RDWR | O_SYNC : O_RDONLY);
#endif
    if (memfd < 0) { lg("/dev/mem: %s", strerror(errno)); return 1; }
#ifdef RG_FAKE
    /* test-only commands: seed stock hardware, poke a word, dump state as one line */
    if (!strcmp(argv[1], "seed")) {
        uint32_t pol = 0xc0900000u, pw = (pol - 0x40000000u) / 4;
        for (int i = 0; i < NW; i++) pwrite64(memfd, &W[i].stock, 4, (off64_t)W[i].idx * 4);
        pwrite64(memfd, &pol, 4, (off64_t)W_POLPTR * 4);
        uint32_t pv[9] = {0, 0, 0, 0, STOCK_KHZ, MIN_KHZ, 0, MIN_KHZ, STOCK_KHZ};
        for (int i = 4; i <= 8; i++) if (i != 6) pwrite64(memfd, &pv[i], 4, (off64_t)(pw + i) * 4);
        uint8_t r[256] = {0}; r[REG_VID] = VID_STOCK; r[REG_VIDMAX] = 0x3c;   /* test ceiling: below the 0x44 target */ int f = open(P("reg"), O_RDWR | O_CREAT | O_TRUNC, 0600); write(f, r, 256); close(f);
        return 0;
    }
    if (!strcmp(argv[1], "poke") && argc > 3) { uint32_t v = strtoul(argv[3], 0, 0); return pwrite64(memfd, &v, 4, (off64_t)strtoul(argv[2], 0, 0) * 4) == 4 ? 0 : 1; }
    if (!strcmp(argv[1], "dump")) {
        uint32_t v; printf("state=%d vid=%#x cur=%ld vidmax=%#x", state(0), vid_get(), sysr(CF "scaling_cur_freq"), vidmax_get());
        for (int i = 0; i < NW; i++) { rd(W[i].idx, &v); printf(" %u", v); }
        find_policy(); if (pol_w) { rd(pol_w + 4, &v); printf(" pol4=%u", v); rd(pol_w + 8, &v); printf(" pol8=%u", v); }
        printf("\n"); return 0;
    }
#endif
    if (!strcmp(argv[1], "check")) {
        int s = state(1), p = find_policy();
        lg("regulator ceiling (VIDMAX) %#x", vidmax_get());
        lg("state %s, policy %s, VID %#x status %#x, temp %ld (%s), cur %ld kHz, car %s", s == 0 ? "STOCK" : s == 1 ? "ON" : "UNKNOWN",
           p ? "MISMATCH" : "ok", vid_get(), reg_status(), temp_get(), temp_path ? temp_path : "none",
           sysr(CF "scaling_cur_freq"), car_on() ? "on" : "off");
        return s < 0 || p ? 1 : 0;
    }
    if (!strcmp(argv[1], "on")) return cpu_on() ? 1 : 0;
    if (!strcmp(argv[1], "off")) return cpu_off();
    if (!strcmp(argv[1], "watch")) return watch();
    return 2;
}

#ifdef RG_FAKE
/* cpufreq model: the clock is the highest table entry <= min(scaling_max, user cap); scaling_max is refused above
 * cpuinfo.max (policy word +4), like the kernel. A trace line per change: what changed, then VID and clock after it. */
long fake_cur(void) {
    long mx = 0, cap = 0; uint32_t t1 = 0;
    char b[32] = {0}; int fd = open(P("scaling_max_freq"), O_RDONLY); if (fd >= 0) { read(fd, b, 31); close(fd); mx = atol(b); }
    memset(b, 0, sizeof b); fd = open(P("cpu_user_cap"), O_RDONLY); if (fd >= 0) { read(fd, b, 31); close(fd); cap = atol(b); }
    rd(W[W_FT1].idx, &t1);
    long lim = mx; if (cap > 0 && cap < lim) lim = cap;
    return (long)t1 <= lim ? (long)t1 : 900000;
}
static int sysw_fake(const char *path, unsigned v) {
    if (strstr(path, "scaling_max_freq")) {
        uint32_t p, mx; if (rd(W_POLPTR, &p)) return -1;
        rd((p - 0x40000000u) / 4 + 4, &mx);
        if (v > mx) return -1;
        uint32_t w8 = v; pwrite64(memfd, &w8, 4, (off64_t)((p - 0x40000000u) / 4 + 8) * 4);   /* policy->max follows */
    }
    return 0;
}
void ftrace(const char *what, unsigned a, unsigned v) {
    static int busy; if (busy) return; busy = 1;
    FILE *f = fopen(P("trace"), "a");
    uint8_t vid = 0; int ff = open(P("reg"), O_RDONLY); if (ff >= 0) { pread(ff, &vid, 1, REG_VID); close(ff); }
    if (f) { fprintf(f, "%s %u %u vid=%u cur=%ld\n", what, a, v, vid, fake_cur()); fclose(f); }
    busy = 0;
}
#endif
