#!/usr/bin/env python3
"""
Disk-frugal parallel streaming Creative Commons lossless FLAC + real human speech dataset builder
for the Civic10 AI Director.
- Queries Internet Archive metadata API for CC-licensed lossless FLAC albums across diverse genres
  (synthwave/electronic, indie rock/pop, electronic pop, neo-soul, live jazz, acoustic guitar,
   orchestral, industrial rock, hip-hop/beats, vocal rock/pop, DnB/house, funk) plus real human
  LibriVox public-domain audiobooks and macOS speech voices.
- Streams 14s active snippets via ffmpeg (4 concurrent workers, per-track temp dirs), builds the real
  codec ladder (Lossless 48k/44.1k, MP3 320k/192k/128k/96k/64k, AAC 128k, loud-compressed, thin-bass),
  extracts bit-exact 12-feature vectors using our compiled Rust DSP binary, and IMMEDIATELY deletes
  all audio files after each track so peak disk usage stays <150 MB and 0 tracks remain on disk.
- Pass `--resume` to preserve existing rows in dataset_cc.csv and only extract new source groups.
"""
import concurrent.futures
import csv
import json
import os
import shutil
import subprocess
import sys
import threading
import urllib.parse
import urllib.request
from pathlib import Path

OUT_DIR = Path("/tmp/civic_ai_director")
TMP_WAV = OUT_DIR / "tmp_wavs"
DATASET_CSV = OUT_DIR / "dataset_cc.csv"
TRAINER_BIN = Path("tools/head_unit/civic_dsp_rs/target/release/examples/ai_director_train")
MAX_WORKERS = 4

CSV_LOCK = threading.Lock()
PRINT_LOCK = threading.Lock()

# Verified Creative Commons / Public Domain lossless FLAC items on Internet Archive
IA_COLLECTIONS = [
    # Batch 1
    # (ia_identifier, genre, dyn_profile, bass_profile, max_tracks)
    ("Home-Odyssey", "synthwave_electronic", "compressed", "heavy", 5),
    ("diymVA07", "indie_rock_electronic", "normal", "normal", 5),
    ("SteveCombsSteveCombs", "electronic_pop", "compressed", "normal", 5),
    ("Njhb-BlueGoose", "neo_soul_live", "dynamic", "normal", 3),
    ("hl2024-09-29.album", "jazz_live_horns", "dynamic", "thin", 4),
    ("a-second-fiery-flying-roll", "acoustic_guitar", "dynamic", "thin", 3),
    ("MusopenCollectionAsFlac", "orchestral_classical", "dynamic", "thin", 4),
    # Batch 2 — industrial rock, hip-hop/beats, vocal rock/pop, electronic/DnB/house, funk
    ("nine_inch_nails_the_slip", "industrial_rock_studio", "compressed", "heavy", 5),
    ("nineinchnails_ghosts_I_IV", "ambient_electronic_studio", "dynamic", "heavy", 5),
    ("DWK217", "hiphop_beats", "compressed", "heavy", 5),
    ("Mam135-Evenings-NorthDormEp", "chill_electronic_beats", "normal", "heavy", 4),
    ("HungryLucy_BeforeWeStand", "vocal_rock_pop", "compressed", "normal", 5),
    ("starfrosch-mostwanted", "electronic_dnb_pop", "compressed", "heavy", 5),
    ("diymAR06", "indie_rock_vocal", "normal", "normal", 4),
    ("fixture", "hiphop_funk", "normal", "heavy", 4),
    # Batch 3 — Peter's core genres: Techno/House, EDM, R&B, Indie Pop
    ("exp036", "techno_house", "compressed", "heavy", 6),
    ("dmp003", "techno_electro", "compressed", "heavy", 6),
    ("SSTAR04", "edm_synthpop", "compressed", "heavy", 5),
    ("free_music_by_eatme", "edm_house_dnb", "compressed", "heavy", 6),
    ("LoyaltyFreakMusic-INSTRUMENTALRBBEATSTOSINGORRAPON", "rnb_modern", "normal", "heavy", 6),
    ("Kraut_fuer_alle", "rnb_soul_groove", "normal", "normal", 4),
    ("mmm016", "indie_pop_va", "normal", "normal", 4),
    ("colektro1", "electropop_indie", "compressed", "normal", 4),
    ("mmm013", "indie_pop_vocal", "normal", "normal", 4),
]

# Real human public-domain speech (LibriVox audiobooks on Internet Archive)
LIBRIVOX_COLLECTIONS = [
    ("heartofamystery_2005_librivox", 3),
    ("williamagain_1902_librivox", 3),
]

SPEECH_PROMPTS = [
    ("Samantha", 185, "Welcome back to the daily automotive tech briefing. Today we are testing real-time digital signal processing inside a 2019 Honda Civic head unit, comparing lossless audio against compressed Bluetooth streams."),
    ("Daniel", 175, "Good afternoon everyone. In this episode we break down how psychoacoustic bass harmonics let small six and a half inch door speakers sound fuller without rattling the interior trim panels."),
    ("Karen", 180, "Traffic is moving smoothly along the interstate this morning. Coming up next, we have a five-minute news summary followed by local weather and your weekend forecast."),
    ("Moira", 170, "Chapter four. The engineer paused by the workbench and checked the oscilloscope trace one more time before sealing the aluminum enclosure and heading out to the garage."),
    ("Rishi", 190, "When you listen to a podcast while driving, clarity in the vocal midrange matters far more than artificial treble sparkle or boosted sub-bass rumble."),
    ("Tessa", 180, "Here are three quick tips for getting better sound in a factory car stereo: start with a flat equalizer curve, protect your headroom, and avoid stacking competing surround effects."),
    ("Fred", 165, "Testing low-bitrate voice playback and spoken word navigation prompts. Turn right in four hundred feet, then merge onto the highway toward downtown."),
]


def log(msg):
    with PRINT_LOCK:
        print(msg, flush=True)


def run(cmd, timeout=90):
    subprocess.run(cmd, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=timeout)


def target_punch_for(dyn_profile, extra_comp=False):
    if extra_comp:
        return 0.65
    if dyn_profile == "compressed":
        return 0.50
    if dyn_profile == "dynamic":
        return 0.15
    return 0.35


def target_vb_for(bass_profile):
    if bass_profile == "heavy":
        return 0.22
    if bass_profile == "thin":
        return 0.55
    return 0.40


def load_existing_groups(csv_path):
    groups = set()
    if not csv_path.exists():
        return groups
    with open(csv_path, newline="") as fp:
        r = csv.reader(fp)
        next(r, None)
        for row in r:
            if row:
                groups.add(row[0])
    return groups


def fetch_ia_audio(item_id, max_tracks, extensions=(".flac",), min_bytes=5_000_000, max_bytes=120_000_000):
    url = f"https://archive.org/metadata/{item_id}"
    req = urllib.request.Request(url, headers={"User-Agent": "CivicDspDatasetBuilder/1.0"})
    try:
        with urllib.request.urlopen(req, timeout=20) as resp:
            meta = json.loads(resp.read().decode("utf-8"))
    except Exception as e:
        log(f"[warn] metadata failed for {item_id}: {e}")
        return []
    files = meta.get("files", [])
    matched = []
    for f in files:
        name = f.get("name", "")
        low = name.lower()
        if not any(low.endswith(ext) for ext in extensions):
            continue
        # Skip low-bitrate 64kb LibriVox derivatives when 128kb/OGG exists
        if "_64kb.mp3" in low:
            continue
        size = int(f.get("size", 0) or 0)
        if size < min_bytes or size > max_bytes:
            continue
        matched.append(name)
    matched.sort()
    if len(matched) > max_tracks:
        step = len(matched) / max_tracks
        matched = [matched[int(i * step)] for i in range(max_tracks)]
    return [f"https://archive.org/download/{item_id}/{urllib.parse.quote(name)}" for name in matched]


def encode_variant(work_dir, src_wav, out_wav, sr=48000, af=None, codec_steps=None):
    tmp_in = work_dir / "_tmp_pre.wav"
    af_chain = f"aresample={sr},aformat=sample_fmts=s16:channel_layouts=stereo"
    if af:
        af_chain = af + "," + af_chain
    run(["ffmpeg", "-y", "-i", str(src_wav), "-af", af_chain, "-ar", str(sr), "-ac", "2", str(tmp_in)])
    if not codec_steps:
        os.replace(tmp_in, out_wav)
        return
    enc_ext, enc_args = codec_steps
    tmp_enc = work_dir / f"_tmp_enc.{enc_ext}"
    run(["ffmpeg", "-y", "-i", str(tmp_in)] + enc_args + [str(tmp_enc)])
    run(["ffmpeg", "-y", "-i", str(tmp_enc), "-ar", str(sr), "-ac", "2", "-c:a", "pcm_s16le", str(out_wav)])
    tmp_enc.unlink(missing_ok=True)
    tmp_in.unlink(missing_ok=True)


def extract_rows_locked(work_dir, rows):
    manifest_path = work_dir / "manifest.csv"
    with open(manifest_path, "w", newline="") as fp:
        w = csv.writer(fp)
        w.writerow(["wav_path", "source_group", "class_id", "class_name", "target_hf", "target_punch", "target_vb"])
        w.writerows(rows)
    with CSV_LOCK:
        res = subprocess.run(
            [str(TRAINER_BIN), "--extract-append", str(manifest_path), str(DATASET_CSV)],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
            text=True,
        )
        if res.returncode != 0:
            raise RuntimeError(f"extract-append failed ({res.returncode}): {res.stderr.strip()}")


def process_music_track(task):
    url, group_id, dyn, bass = task
    work_dir = TMP_WAV / group_id
    work_dir.mkdir(parents=True, exist_ok=True)
    clip_wav = work_dir / "base_14s.wav"
    try:
        try:
            run([
                "ffmpeg", "-y", "-ss", "30", "-t", "14", "-i", url,
                "-ar", "48000", "-ac", "2", "-c:a", "pcm_s16le", str(clip_wav),
            ], timeout=75)
        except Exception:
            run([
                "ffmpeg", "-y", "-ss", "10", "-t", "14", "-i", url,
                "-ar", "48000", "-ac", "2", "-c:a", "pcm_s16le", str(clip_wav),
            ], timeout=75)

        if not clip_wav.exists() or clip_wav.stat().st_size < 1_500_000:
            log(f"[skip] too short: {group_id}")
            return False

        p_base = target_punch_for(dyn)
        vb_base = target_vb_for(bass)
        variants = [
            ("hires_48k", 48000, None, None, 1, "HIRES", 0.10, p_base, vb_base),
            ("hires_44k1", 44100, None, None, 1, "HIRES", 0.10, p_base, vb_base),
            ("mp3_320k", 48000, None, ("mp3", ["-c:a", "libmp3lame", "-b:a", "320k"]), 2, "HIGH_LOSSY", 0.25, p_base, vb_base),
            ("mp3_192k", 48000, None, ("mp3", ["-c:a", "libmp3lame", "-b:a", "192k"]), 2, "HIGH_LOSSY", 0.28, p_base, vb_base),
            ("mp3_128k", 48000, None, ("mp3", ["-c:a", "libmp3lame", "-b:a", "128k"]), 3, "STD_LOSSY", 0.72, p_base, vb_base),
            ("aac_128k", 48000, None, ("m4a", ["-c:a", "aac", "-b:a", "128k"]), 3, "STD_LOSSY", 0.72, p_base, vb_base),
            ("mp3_96k", 48000, None, ("mp3", ["-c:a", "libmp3lame", "-b:a", "96k"]), 4, "HEAVY_LOSSY", 0.90, p_base, vb_base),
            ("mp3_64k", 48000, None, ("mp3", ["-c:a", "libmp3lame", "-b:a", "64k"]), 4, "HEAVY_LOSSY", 0.95, p_base, vb_base),
            ("loud_comp_128k", 48000, "acompressor=threshold=-20dB:ratio=6:attack=5:release=60:makeup=5",
             ("mp3", ["-c:a", "libmp3lame", "-b:a", "128k"]), 3, "STD_LOSSY", 0.72, target_punch_for(dyn, extra_comp=True), vb_base),
            ("thin_bass_192k", 48000, "highpass=f=70,equalizer=f=130:t=q:w=1.2:g=-6",
             ("mp3", ["-c:a", "libmp3lame", "-b:a", "192k"]), 2, "HIGH_LOSSY", 0.28, p_base, 0.60),
        ]
        rows = []
        for suffix, sr, af, codec_steps, cls_id, cls_name, t_hf, t_p, t_vb in variants:
            out_wav = work_dir / f"m_{group_id}_{suffix}.wav"
            encode_variant(work_dir, clip_wav, out_wav, sr=sr, af=af, codec_steps=codec_steps)
            rows.append([str(out_wav), f"music_{group_id}", cls_id, cls_name, f"{t_hf:.2f}", f"{t_p:.2f}", f"{t_vb:.2f}"])

        extract_rows_locked(work_dir, rows)
        return True
    except Exception as e:
        log(f"[skip] failed {group_id}: {e}")
        return False
    finally:
        shutil.rmtree(work_dir, ignore_errors=True)


def process_human_speech_track(task):
    url, group_id = task
    work_dir = TMP_WAV / group_id
    work_dir.mkdir(parents=True, exist_ok=True)
    base_wav = work_dir / "base_14s.wav"
    try:
        # Start at t=45s to skip LibriVox intro jingles/disclaimers and capture pure human narration
        run([
            "ffmpeg", "-y", "-ss", "45", "-t", "14", "-i", url,
            "-ar", "48000", "-ac", "2", "-c:a", "pcm_s16le", str(base_wav),
        ], timeout=75)
        if not base_wav.exists() or base_wav.stat().st_size < 1_500_000:
            return False

        rows = []
        for suffix, sr, af, codec_steps in [
            ("clean_48k", 48000, None, None),
            ("podcast_128k", 48000, None, ("mp3", ["-c:a", "libmp3lame", "-b:a", "128k"])),
            ("podcast_64k", 48000, None, ("mp3", ["-c:a", "libmp3lame", "-b:a", "64k"])),
            ("warm_radio", 48000, "equalizer=f=140:t=q:w=1.0:g=4,lowpass=f=7500",
             ("mp3", ["-c:a", "libmp3lame", "-b:a", "128k"])),
        ]:
            out_wav = work_dir / f"s_{group_id}_{suffix}.wav"
            encode_variant(work_dir, base_wav, out_wav, sr=sr, af=af, codec_steps=codec_steps)
            rows.append([str(out_wav), group_id, 0, "SPEECH", "0.00", "0.00", "0.00"])

        # Podcast-with-music-bed variant
        bed_wav = work_dir / f"s_{group_id}_bed.wav"
        run([
            "ffmpeg", "-y", "-i", str(base_wav),
            "-f", "lavfi", "-t", "14.0",
            "-i", "anoisesrc=color=pink:amplitude=0.025:r=48000,lowpass=f=2200,aformat=channel_layouts=stereo",
            "-filter_complex", "[0:a][1:a]amix=inputs=2:duration=first:normalize=0",
            "-ar", "48000", "-ac", "2", "-c:a", "pcm_s16le", str(bed_wav),
        ])
        out_wav = work_dir / f"s_{group_id}_podcast_bed_128k.wav"
        encode_variant(work_dir, bed_wav, out_wav, sr=48000, af=None,
                       codec_steps=("mp3", ["-c:a", "libmp3lame", "-b:a", "128k"]))
        rows.append([str(out_wav), group_id, 0, "SPEECH", "0.00", "0.00", "0.00"])

        extract_rows_locked(work_dir, rows)
        return True
    except Exception as e:
        log(f"[skip] human speech {group_id}: {e}")
        return False
    finally:
        shutil.rmtree(work_dir, ignore_errors=True)


def process_speech_groups(existing_groups):
    for idx, (voice, rate, text) in enumerate(SPEECH_PROMPTS):
        group_id = f"speech_{voice.lower()}_{idx}"
        if group_id in existing_groups:
            continue
        work_dir = TMP_WAV / group_id
        work_dir.mkdir(parents=True, exist_ok=True)
        try:
            raw_aiff = work_dir / f"{group_id}.aiff"
            base_wav = work_dir / f"{group_id}_base.wav"
            run(["say", "-v", voice, "-r", str(rate), "-o", str(raw_aiff), text])
            run([
                "ffmpeg", "-y", "-stream_loop", "-1", "-i", str(raw_aiff),
                "-t", "12.0", "-ar", "48000", "-ac", "2", "-c:a", "pcm_s16le", str(base_wav),
            ])
            rows = []
            for suffix, sr, af, codec_steps in [
                ("clean_48k", 48000, None, None),
                ("podcast_128k", 48000, None, ("mp3", ["-c:a", "libmp3lame", "-b:a", "128k"])),
                ("podcast_64k", 48000, None, ("mp3", ["-c:a", "libmp3lame", "-b:a", "64k"])),
                ("warm_radio", 48000, "equalizer=f=140:t=q:w=1.0:g=4,lowpass=f=7500",
                 ("mp3", ["-c:a", "libmp3lame", "-b:a", "128k"])),
            ]:
                out_wav = work_dir / f"s_{group_id}_{suffix}.wav"
                encode_variant(work_dir, base_wav, out_wav, sr=sr, af=af, codec_steps=codec_steps)
                rows.append([str(out_wav), group_id, 0, "SPEECH", "0.00", "0.00", "0.00"])

            if idx < 2:
                bed_wav = work_dir / f"s_{group_id}_bed.wav"
                run([
                    "ffmpeg", "-y", "-i", str(base_wav),
                    "-f", "lavfi", "-t", "12.0",
                    "-i", "anoisesrc=color=pink:amplitude=0.025:r=48000,lowpass=f=2200,aformat=channel_layouts=stereo",
                    "-filter_complex", "[0:a][1:a]amix=inputs=2:duration=first:normalize=0",
                    "-ar", "48000", "-ac", "2", "-c:a", "pcm_s16le", str(bed_wav),
                ])
                out_wav = work_dir / f"s_{group_id}_podcast_bed_128k.wav"
                encode_variant(work_dir, bed_wav, out_wav, sr=48000, af=None,
                               codec_steps=("mp3", ["-c:a", "libmp3lame", "-b:a", "128k"]))
                rows.append([str(out_wav), group_id, 0, "SPEECH", "0.00", "0.00", "0.00"])

            extract_rows_locked(work_dir, rows)
            log(f"  [speech ok] {group_id}")
        finally:
            shutil.rmtree(work_dir, ignore_errors=True)


def main():
    if not TRAINER_BIN.exists():
        print(f"ERROR: build trainer first: {TRAINER_BIN}", file=sys.stderr)
        sys.exit(1)
    resume = "--resume" in sys.argv[1:]
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    if not resume:
        DATASET_CSV.unlink(missing_ok=True)
    existing_groups = load_existing_groups(DATASET_CSV) if resume else set()
    if resume:
        log(f"Resume mode: keeping {len(existing_groups)} existing source groups in {DATASET_CSV}")

    shutil.rmtree(TMP_WAV, ignore_errors=True)
    TMP_WAV.mkdir(parents=True, exist_ok=True)

    music_tasks = []
    for item_id, genre, dyn, bass, max_tracks in IA_COLLECTIONS:
        norm_id = item_id.lower().replace("-", "_").replace(".", "_")
        # Quick skip if all expected tracks for this collection are already in CSV
        if resume and any(g.startswith(f"music_{norm_id}_") for g in existing_groups):
            log(f"[skip-cached] {item_id} ({genre})")
            continue
        urls = fetch_ia_audio(item_id, max_tracks, extensions=(".flac",))
        log(f"[IA] {item_id} ({genre}): found {len(urls)} CC FLACs")
        for i, u in enumerate(urls):
            gid = f"{norm_id}_{i}"
            if f"music_{gid}" not in existing_groups:
                music_tasks.append((u, gid, dyn, bass))

    speech_tasks = []
    for item_id, max_tracks in LIBRIVOX_COLLECTIONS:
        norm_id = item_id.lower().replace("-", "_").replace(".", "_")
        if resume and any(g.startswith(f"speech_lv_{norm_id}_") for g in existing_groups):
            log(f"[skip-cached] {item_id} (LibriVox human speech)")
            continue
        urls = fetch_ia_audio(item_id, max_tracks, extensions=(".mp3", ".ogg", ".flac"), min_bytes=2_000_000)
        log(f"[IA-Speech] {item_id}: found {len(urls)} human narration tracks")
        for i, u in enumerate(urls):
            gid = f"speech_lv_{norm_id}_{i}"
            if gid not in existing_groups:
                speech_tasks.append((u, gid))

    log(f"Starting parallel extraction: {len(music_tasks)} new CC FLACs + {len(speech_tasks)} human speech tracks ({MAX_WORKERS} workers)...")
    ok_music = 0
    ok_speech = 0
    with concurrent.futures.ThreadPoolExecutor(max_workers=MAX_WORKERS) as ex:
        futs = {}
        for t in music_tasks:
            futs[ex.submit(process_music_track, t)] = ("music", t[1])
        for t in speech_tasks:
            futs[ex.submit(process_human_speech_track, t)] = ("speech", t[1])
        for fut in concurrent.futures.as_completed(futs):
            kind, gid = futs[fut]
            if fut.result():
                if kind == "music":
                    ok_music += 1
                    log(f"  [music ok #{ok_music}/{len(music_tasks)}] {gid} extracted & cleaned up")
                else:
                    ok_speech += 1
                    log(f"  [human speech ok #{ok_speech}/{len(speech_tasks)}] {gid} extracted & cleaned up")

    process_speech_groups(existing_groups)
    shutil.rmtree(TMP_WAV, ignore_errors=True)
    log(f"\nDONE: +{ok_music} new CC FLACs + {ok_speech} real human speech tracks -> {DATASET_CSV} (0 audio files left on disk)")


if __name__ == "__main__":
    main()
