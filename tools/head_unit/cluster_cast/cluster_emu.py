#!/usr/bin/env python3
"""Civic Cluster H.264 Display Receiver / Emulator (576x192, TCP :5290).

Speaks the exact FrameSender wire protocol ([u32 big-endian len][Annex-B H.264 NAL])
so you can test ClusterCast on an Android emulator or phone without the car:
  adb -s <serial> reverse tcp:5290 tcp:5290
  python3 cluster_emu.py --port 5290 --duration 15 --out /tmp/cluster_test
"""
import argparse
import os
import socket
import struct
import subprocess
import sys
import time


def recv_exact(sock, n):
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            return None
        buf.extend(chunk)
    return bytes(buf)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=5290)
    ap.add_argument("--duration", type=float, default=15.0)
    ap.add_argument("--out", default="/tmp/cluster_emu")
    ap.add_argument("--live", action="store_true", help="Pipe live stream into ffplay window")
    args = ap.parse_args()

    os.makedirs(args.out, exist_ok=True)
    h264_path = os.path.join(args.out, "stream.h264")
    log_path = os.path.join(args.out, "packets.csv")

    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((args.host, args.port))
    srv.listen(2)
    srv.settimeout(args.duration + 10)
    print(f"[cluster_emu] Listening on {args.host}:{args.port} (writing {h264_path})", flush=True)

    ffplay = None
    if args.live:
        ffplay = subprocess.Popen(
            ["ffplay", "-fflags", "nobuffer", "-flags", "low_delay",
             "-framedrop", "-window_title", "Civic Cluster 576x192",
             "-x", "864", "-y", "288", "-f", "h264", "-i", "pipe:0"],
            stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )

    try:
        conn, addr = srv.accept()
    except socket.timeout:
        print("[cluster_emu] Timed out waiting for ClusterCast connection", flush=True)
        sys.exit(2)

    print(f"[cluster_emu] Connected from {addr}", flush=True)
    conn.settimeout(3.0)
    t0 = time.monotonic()
    pkts = 0
    total_bytes = 0

    with open(h264_path, "wb") as hf, open(log_path, "w") as lf:
        lf.write("t_sec,size\n")
        while time.monotonic() - t0 < args.duration:
            try:
                hdr = recv_exact(conn, 4)
            except socket.timeout:
                continue
            if not hdr:
                break
            length = struct.unpack(">I", hdr)[0]
            if length <= 0 or length > 2 * 1024 * 1024:
                print(f"[cluster_emu] Bad packet length: {length}", flush=True)
                break
            payload = recv_exact(conn, length)
            if not payload:
                break
            dt = time.monotonic() - t0
            hf.write(payload)
            hf.flush()
            lf.write(f"{dt:.3f},{length}\n")
            pkts += 1
            total_bytes += length
            if ffplay and ffplay.stdin:
                try:
                    ffplay.stdin.write(payload)
                    ffplay.stdin.flush()
                except BrokenPipeError:
                    ffplay = None

    conn.close()
    srv.close()
    if ffplay:
        try:
            ffplay.stdin.close()
            ffplay.terminate()
        except Exception:
            pass

    elapsed = max(0.001, time.monotonic() - t0)
    print(f"[cluster_emu] Captured {pkts} packets, {total_bytes} bytes in {elapsed:.1f}s ({pkts/elapsed:.1f} pkt/s)", flush=True)

    # Decode 1 fps thumbnails via ffmpeg for visual verification
    if total_bytes > 0:
        frames_pat = os.path.join(args.out, "frame_%03d.png")
        r = subprocess.run(
            ["ffmpeg", "-y", "-f", "h264", "-i", h264_path, "-vf", "fps=1", frames_pat],
            capture_output=True, text=True,
        )
        pngs = sorted(f for f in os.listdir(args.out) if f.startswith("frame_") and f.endswith(".png"))
        print(f"[cluster_emu] Decoded {len(pngs)} PNG frames into {args.out}", flush=True)


if __name__ == "__main__":
    main()
