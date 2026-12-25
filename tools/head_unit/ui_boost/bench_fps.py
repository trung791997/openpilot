#!/usr/bin/env python3
"""Deterministic hardware FPS + HWUI Draw/Process/Execute benchmark for 2019 Civic HU DaLauncher.

Usage:
  python3 tools/head_unit/ui_boost/bench_fps.py [--profile-hwui] [--check-ab-cluster] [--swipes 6]
"""
import argparse
import os
import re
import subprocess
import sys
import time

HU_HOST = os.environ.get("HU_HOST", "100.79.53.19")
HERE = os.path.dirname(os.path.abspath(__file__))
SSHA = os.path.normpath(os.path.join(HERE, "..", "ssh", "sshadb.sh"))
LAUNCHER_PKG = "com.mitsubishielectric.ada.app.dalauncher"
LAUNCHER_LAYER = f"{LAUNCHER_PKG}/{LAUNCHER_PKG}.Launcher"
CLUSTER_MODE_PATH = "/data/local/tmp/cluster_mode.properties"


def hu_shell(cmd: str, timeout: int = 45) -> str:
    env = dict(os.environ, HU_HOST=HU_HOST)
    res = subprocess.run(
        ["bash", SSHA, "shell", cmd],
        env=env,
        capture_output=True,
        text=True,
        timeout=timeout,
    )
    if res.returncode != 0:
        raise RuntimeError(f"SSH shell failed rc={res.returncode}: {res.stderr.strip()}")
    return res.stdout


def parse_sf_latency(text: str):
    lines = [l.strip() for l in text.splitlines() if l.strip()]
    if not lines:
        return None
    try:
        refresh_ms = int(lines[0]) / 1e6
    except ValueError:
        return None
    frames = []
    for l in lines[1:]:
        parts = l.split()
        if len(parts) != 3:
            continue
        try:
            a, b, c = int(parts[0]), int(parts[1]), int(parts[2])
        except ValueError:
            continue
        if b > 0 and b != (1 << 63) - 1:
            frames.append((a, b, c))
    deltas = []
    render_ms = []
    for i in range(1, len(frames)):
        dt = (frames[i][1] - frames[i - 1][1]) / 1e6
        if 1.0 < dt < 150.0:
            deltas.append(dt)
        rm = (frames[i][2] - frames[i][0]) / 1e6
        if 0.0 <= rm < 500.0:
            render_ms.append(rm)
    out = {"refresh_ms": refresh_ms, "frames": len(frames)}
    if deltas:
        ds = sorted(deltas)
        n = len(ds)
        mean_dt = sum(ds) / n
        jank = sum(1 for d in ds if d > refresh_ms * 1.15)
        severe = sum(1 for d in ds if d > 35.0)
        # Also report pure <= 25ms VSYNC-locked tail vs slow intervals
        out.update(
            {
                "n": n,
                "avg_fps": 1000.0 / mean_dt,
                "mean_ms": mean_dt,
                "p50_ms": ds[n // 2],
                "p90_ms": ds[int(n * 0.9)],
                "p95_ms": ds[min(n - 1, int(n * 0.95))],
                "max_ms": ds[-1],
                "jank": jank,
                "jank_pct": 100.0 * jank / n,
                "severe": severe,
                "severe_pct": 100.0 * severe / n,
                "worst": [round(x, 1) for x in ds[-8:]],
                "deltas_sample": [round(x, 1) for x in deltas[-20:]],
            }
        )
    if render_ms:
        rs = sorted(render_ms)
        rn = len(rs)
        out.update(
            {
                "render_p50": rs[rn // 2],
                "render_p90": rs[int(rn * 0.9)],
                "render_max": rs[-1],
            }
        )
    return out


def parse_gfxinfo(text: str):
    res = {"caches": [], "profile_rows": 0}
    draws, procs, execs, totals = [], [], [], []
    in_profile = False
    for raw in text.splitlines():
        l = raw.strip()
        if any(k in l for k in ("TextureCache", "LayerCache", "PathCache", "FontRenderer 0", "frames rendered")):
            res["caches"].append(l)
        if l.startswith("Draw") and "Process" in l and "Execute" in l:
            in_profile = True
            continue
        if in_profile:
            m = re.match(r"^([0-9]+(?:\.[0-9]+)?)\s+([0-9]+(?:\.[0-9]+)?)\s+([0-9]+(?:\.[0-9]+)?)$", l)
            if m:
                d, p, e = float(m.group(1)), float(m.group(2)), float(m.group(3))
                draws.append(d)
                procs.append(p)
                execs.append(e)
                totals.append(d + p + e)
            elif l.startswith("View hierarchy:") or l.startswith("Total"):
                in_profile = False
    if totals:
        def stats(arr):
            s = sorted(arr)
            n = len(s)
            return (s[n // 2], s[int(n * 0.9)], s[-1])
        res["profile_rows"] = len(totals)
        res["draw"] = stats(draws)
        res["proc"] = stats(procs)
        res["exec"] = stats(execs)
        res["total"] = stats(totals)
        res["over16"] = sum(1 for t in totals if t > 16.67)
    return res


def run_pass(label: str, swipes: int) -> dict:
    swipe_cmds = []
    for i in range(swipes):
        if (i // 2) % 2 == 0:
            swipe_cmds.append("input swipe 680 260 120 260")
        else:
            swipe_cmds.append("input swipe 120 260 680 260")
        swipe_cmds.append("sleep 0.6" if i % 2 == 0 else "sleep 0.8")
    script = "\n".join(
        [
            "am start -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null 2>&1",
            "sleep 0.8",
            f'dumpsys SurfaceFlinger --latency-clear "{LAUNCHER_LAYER}" >/dev/null 2>&1 || true',
            *swipe_cmds,
            "echo ===SECTION_SF===",
            f'dumpsys SurfaceFlinger --latency "{LAUNCHER_LAYER}" 2>&1 || true',
            "echo ===SECTION_GFX===",
            f"dumpsys gfxinfo {LAUNCHER_PKG} 2>&1 || true",
            "echo ===SECTION_CPU===",
            "cat /proc/loadavg",
            'dumpsys cpuinfo | grep -E "Load:|TOTAL|dalauncher|surfaceflinger|externaldisplay|phonecoord|hondahack|ksmd|androidauto" || true',
        ]
    )
    out = hu_shell(script, timeout=60)
    sf_part = out.split("===SECTION_SF===")[1].split("===SECTION_GFX===")[0]
    gfx_part = out.split("===SECTION_GFX===")[1].split("===SECTION_CPU===")[0]
    cpu_part = out.split("===SECTION_CPU===")[1].strip()

    sf = parse_sf_latency(sf_part)
    gfx = parse_gfxinfo(gfx_part)

    print(f"\n=== PASS: {label} ({swipes} swipes) ===")
    if sf and "n" in sf:
        print(
            f"SF: {sf['avg_fps']:.1f} fps | mean={sf['mean_ms']:.2f}ms p50={sf['p50_ms']:.2f}ms "
            f"p90={sf['p90_ms']:.2f}ms p95={sf['p95_ms']:.2f}ms max={sf['max_ms']:.2f}ms | "
            f"jank(>19ms)={sf['jank']}/{sf['n']} ({sf['jank_pct']:.1f}%) "
            f"severe(>35ms)={sf['severe']}/{sf['n']} ({sf['severe_pct']:.1f}%)"
        )
        print(f"    worst={sf['worst']}")
        print(f"    last20_dt={sf['deltas_sample']}")
        if "render_p50" in sf:
            print(
                f"    render(submit->ready): p50={sf['render_p50']:.2f}ms "
                f"p90={sf['render_p90']:.2f}ms max={sf['render_max']:.2f}ms"
            )
    else:
        print(f"SF: insufficient frames ({sf})")

    if gfx["profile_rows"] > 0:
        d, p, e, t = gfx["draw"], gfx["proc"], gfx["exec"], gfx["total"]
        print(
            f"HWUI ({gfx['profile_rows']} frames, >16.7ms={gfx['over16']}): "
            f"Draw p50/p90/max={d[0]:.2f}/{d[1]:.2f}/{d[2]:.2f} | "
            f"Proc={p[0]:.2f}/{p[1]:.2f}/{p[2]:.2f} | "
            f"Exec={e[0]:.2f}/{e[1]:.2f}/{e[2]:.2f} | "
            f"Total={t[0]:.2f}/{t[1]:.2f}/{t[2]:.2f} ms"
        )
    else:
        print("HWUI: no per-frame Draw/Process/Execute rows (enable --profile-hwui)")
    for c in gfx["caches"]:
        print(f"    {c}")
    print("CPU:")
    for line in cpu_part.splitlines()[:10]:
        print(f"    {line}")
    return {"label": label, "sf": sf, "gfx": gfx, "cpu": cpu_part}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--profile-hwui", action="store_true")
    ap.add_argument("--check-ab-cluster", action="store_true")
    ap.add_argument("--swipes", type=int, default=6)
    args = ap.parse_args()

    orig_cluster = None
    try:
        if args.profile_hwui:
            # debug.hwui.profile is read at ViewRootImpl creation on Android 4.2.2;
            # DaLauncher is android:persistent=true so kill its PID instead of force-stop.
            hu_shell(
                "setprop debug.hwui.profile true && "
                f'for d in /proc/[0-9]*; do IFS= read -r c < "$d/cmdline" 2>/dev/null || continue; '
                f'case "$c" in {LAUNCHER_PKG}*) kill "${{d#/proc/}}" 2>/dev/null || true ;; esac; done; '
                "sleep 4 && "
                "am start -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null 2>&1 && "
                "sleep 1 && "
                "[ -f /data/local/tmp/ui_boost.sh ] && sh /data/local/tmp/ui_boost.sh >/dev/null 2>&1 || true"
            )

        if args.check_ab_cluster:
            orig_cluster = hu_shell(f"cat {CLUSTER_MODE_PATH} 2>/dev/null || true")
            cur_mode = "map"
            for line in orig_cluster.splitlines():
                if line.strip().startswith("mode="):
                    cur_mode = line.strip().split("=", 1)[1]
            run_pass(f"cluster_mode={cur_mode}", args.swipes)
            new_lines = []
            saw_mode = False
            for line in orig_cluster.splitlines():
                if line.strip().startswith("mode="):
                    new_lines.append("mode=cielo")
                    saw_mode = True
                else:
                    new_lines.append(line)
            if not saw_mode:
                new_lines.append("mode=cielo")
            cmds = [f'echo "{line}" {">" if idx == 0 else ">>"} {CLUSTER_MODE_PATH}' for idx, line in enumerate(new_lines)]
            hu_shell("\n".join(cmds) + "\nsleep 3")
            run_pass("cluster_mode=cielo (GlRoads paused)", args.swipes)
        else:
            run_pass("current", args.swipes)
    finally:
        if orig_cluster is not None:
            try:
                orig_lines = [l for l in orig_cluster.splitlines() if l.strip()]
                if orig_lines:
                    cmds = [f'echo "{line}" {">" if idx == 0 else ">>"} {CLUSTER_MODE_PATH}' for idx, line in enumerate(orig_lines)]
                    hu_shell("\n".join(cmds))
            except Exception as ex:
                print(f"WARN: failed to restore {CLUSTER_MODE_PATH}: {ex}", file=sys.stderr)
        if args.profile_hwui:
            try:
                hu_shell("setprop debug.hwui.profile false")
            except Exception as ex:
                print(f"WARN: failed to reset debug.hwui.profile: {ex}", file=sys.stderr)


if __name__ == "__main__":
    main()
