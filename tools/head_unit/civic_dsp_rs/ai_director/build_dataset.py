#!/usr/bin/env python3
"""
Builds a real-audio multi-genre & multi-voice dataset for the Civic10 Tiny AI Director.
Outputs WAVs + manifest.csv into /tmp/civic_ai_director/ (keeps raw audio outside git).
"""
import csv
import os
import subprocess
import sys
from pathlib import Path

OUT_DIR = Path("/tmp/civic_ai_director")
SRC_DIR = OUT_DIR / "sources"
WAV_DIR = OUT_DIR / "wavs"
MANIFEST = OUT_DIR / "manifest.csv"

ADB_SERIAL = os.environ.get("ADB_SERIAL", "emulator-5554")

# 18 diverse stereo full-band music tracks on Android emulator (/product/media/audio/ringtones/)
EMU_TRACKS = [
    ("ArgoNavis.ogg", "pop_synth", "normal", "normal"),
    ("CrazyDream.ogg", "pop_upbeat", "compressed", "normal"),
    ("Andromeda.ogg", "ambient_bright", "dynamic", "thin"),
    ("Aquila.ogg", "ambient_soft", "dynamic", "thin"),
    ("Backroad.ogg", "rock_guitar", "normal", "normal"),
    ("BeatPlucker.ogg", "electronic_pluck", "compressed", "normal"),
    ("BentleyDubs.ogg", "electronic_dub", "compressed", "heavy"),
    ("Big_Easy.ogg", "jazz_swing", "dynamic", "normal"),
    ("Bollywood.ogg", "world_perc", "normal", "normal"),
    ("BussaMove.ogg", "electronic_bass", "compressed", "heavy"),
    ("Cairo.ogg", "world_strings", "dynamic", "thin"),
    ("Calypso_Steel.ogg", "steel_drums", "dynamic", "thin"),
    ("CaribbeanIce.ogg", "chill_perc", "normal", "normal"),
    ("Champagne_Edition.ogg", "club_synth", "compressed", "heavy"),
    ("Club_Cubano.ogg", "latin_jazz", "normal", "normal"),
    ("CrayonRock.ogg", "rock_drums", "compressed", "normal"),
    ("DancinFool.ogg", "funk_dance", "compressed", "normal"),
    ("DonMessWivIt.ogg", "hiphop_beat", "compressed", "heavy"),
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


def run(cmd):
    subprocess.run(cmd, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def ensure_sources():
    SRC_DIR.mkdir(parents=True, exist_ok=True)
    WAV_DIR.mkdir(parents=True, exist_ok=True)
    tracks = []

    for fname, genre, dyn, bass in EMU_TRACKS:
        dst = SRC_DIR / fname
        if not dst.exists():
            # Try /product/media/audio/ringtones first, then /system/media/audio/ringtones
            ok = False
            for base in ("/product/media/audio/ringtones", "/system/media/audio/ringtones"):
                res = subprocess.run(
                    ["adb", "-s", ADB_SERIAL, "pull", f"{base}/{fname}", str(dst)],
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                )
                if res.returncode == 0 and dst.exists() and dst.stat().st_size > 1000:
                    ok = True
                    break
            if not ok:
                print(f"[warn] skipping missing emulator track {fname}")
                continue
        tracks.append((dst.stem.lower(), dst, genre, dyn, bass))

    # Add real lossless classical piano (Debussy FLAC) if present
    deb = Path("/tmp/civic_music_test/debussy.flac")
    if deb.exists():
        tracks.append(("debussy_piano", deb, "classical_piano", "dynamic", "thin"))

    return tracks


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


def loop_and_encode(src_path, out_wav, sr=48000, af=None, codec_steps=None):
    """Loop short clips cleanly to 12 seconds so 5.5s peak-hold & 4 Hz mod features reach steady state."""
    tmp_in = OUT_DIR / "_tmp_loop.wav"
    af_chain = "aresample={sr},aformat=sample_fmts=s16:channel_layouts=stereo".format(sr=sr)
    if af:
        af_chain = af + "," + af_chain
    run([
        "ffmpeg", "-y", "-stream_loop", "-1", "-i", str(src_path),
        "-t", "12.0", "-af", af_chain, "-ar", str(sr), "-ac", "2", str(tmp_in),
    ])
    if not codec_steps:
        os.replace(tmp_in, out_wav)
        return
    enc_ext, enc_args = codec_steps
    tmp_enc = OUT_DIR / f"_tmp_enc.{enc_ext}"
    run(["ffmpeg", "-y", "-i", str(tmp_in)] + enc_args + [str(tmp_enc)])
    run(["ffmpeg", "-y", "-i", str(tmp_enc), "-ar", str(sr), "-ac", "2", "-c:a", "pcm_s16le", str(out_wav)])
    tmp_enc.unlink(missing_ok=True)
    tmp_in.unlink(missing_ok=True)


def build_music(tracks, rows):
    # Class IDs: 0=SPEECH, 1=HIRES, 2=HIGH_LOSSY, 3=STD_LOSSY, 4=HEAVY_LOSSY
    for group_id, src_path, genre, dyn, bass in tracks:
        p_base = target_punch_for(dyn)
        vb_base = target_vb_for(bass)

        variants = [
            # (suffix, sr, af, codec_steps, cls_id, cls_name, t_hf, t_punch, t_vb)
            ("hires_48k", 48000, None, None, 1, "HIRES", 0.10, p_base, vb_base),
            ("hires_44k1", 44100, None, None, 1, "HIRES", 0.10, p_base, vb_base),
            ("mp3_320k", 48000, None, ("mp3", ["-c:a", "libmp3lame", "-b:a", "320k"]), 2, "HIGH_LOSSY", 0.25, p_base, vb_base),
            ("mp3_192k", 48000, None, ("mp3", ["-c:a", "libmp3lame", "-b:a", "192k"]), 2, "HIGH_LOSSY", 0.28, p_base, vb_base),
            ("mp3_128k", 48000, None, ("mp3", ["-c:a", "libmp3lame", "-b:a", "128k"]), 3, "STD_LOSSY", 0.72, p_base, vb_base),
            ("aac_128k", 48000, None, ("m4a", ["-c:a", "aac", "-b:a", "128k"]), 3, "STD_LOSSY", 0.72, p_base, vb_base),
            ("mp3_96k", 48000, None, ("mp3", ["-c:a", "libmp3lame", "-b:a", "96k"]), 4, "HEAVY_LOSSY", 0.90, p_base, vb_base),
            ("mp3_64k", 48000, None, ("mp3", ["-c:a", "libmp3lame", "-b:a", "64k"]), 4, "HEAVY_LOSSY", 0.95, p_base, vb_base),
            # Loudness-squashed streaming master -> teaches AI Director to boost Dynamic Punch
            ("loud_comp_128k", 48000, "acompressor=threshold=-20dB:ratio=6:attack=5:release=60:makeup=5",
             ("mp3", ["-c:a", "libmp3lame", "-b:a", "128k"]), 3, "STD_LOSSY", 0.72, target_punch_for(dyn, extra_comp=True), vb_base),
            # Thin-bass radio/head-unit master -> teaches AI Director to boost Virtual Sub-Bass
            ("thin_bass_192k", 48000, "highpass=f=70,equalizer=f=130:t=q:w=1.2:g=-6",
             ("mp3", ["-c:a", "libmp3lame", "-b:a", "192k"]), 2, "HIGH_LOSSY", 0.28, p_base, 0.60),
        ]

        for suffix, sr, af, codec_steps, cls_id, cls_name, t_hf, t_p, t_vb in variants:
            out_wav = WAV_DIR / f"m_{group_id}_{suffix}.wav"
            if not out_wav.exists():
                loop_and_encode(src_path, out_wav, sr=sr, af=af, codec_steps=codec_steps)
            rows.append([str(out_wav), f"music_{group_id}", cls_id, cls_name, f"{t_hf:.2f}", f"{t_p:.2f}", f"{t_vb:.2f}"])


def build_speech(tracks, rows):
    bed_src = tracks[0][1] if tracks else None
    for idx, (voice, rate, text) in enumerate(SPEECH_PROMPTS):
        group_id = f"speech_{voice.lower()}_{idx}"
        raw_aiff = SRC_DIR / f"{group_id}.aiff"
        if not raw_aiff.exists():
            run(["say", "-v", voice, "-r", str(rate), "-o", str(raw_aiff), text])

        speech_variants = [
            ("clean_48k", 48000, None, None),
            ("podcast_128k", 48000, None, ("mp3", ["-c:a", "libmp3lame", "-b:a", "128k"])),
            ("podcast_64k", 48000, None, ("mp3", ["-c:a", "libmp3lame", "-b:a", "64k"])),
            ("warm_radio", 48000, "equalizer=f=140:t=q:w=1.0:g=4,lowpass=f=7500",
             ("mp3", ["-c:a", "libmp3lame", "-b:a", "128k"])),
        ]
        for suffix, sr, af, codec_steps in speech_variants:
            out_wav = WAV_DIR / f"s_{group_id}_{suffix}.wav"
            if not out_wav.exists():
                loop_and_encode(raw_aiff, out_wav, sr=sr, af=af, codec_steps=codec_steps)
            rows.append([str(out_wav), group_id, 0, "SPEECH", "0.00", "0.00", "0.00"])

        # Add 1 quiet-background-music podcast edge case for first 3 voices
        if bed_src and idx < 3:
            out_wav = WAV_DIR / f"s_{group_id}_bed_128k.wav"
            if not out_wav.exists():
                tmp_mix = OUT_DIR / "_tmp_mix.wav"
                tmp_enc = OUT_DIR / "_tmp_mix.mp3"
                run([
                    "ffmpeg", "-y",
                    "-stream_loop", "-1", "-i", str(raw_aiff),
                    "-stream_loop", "-1", "-i", str(bed_src),
                    "-filter_complex", "[0:a]aresample=48000,aformat=channel_layouts=stereo,volume=1.0[v];[1:a]aresample=48000,aformat=channel_layouts=stereo,volume=0.07[b];[v][b]amix=inputs=2:duration=first[out]",
                    "-map", "[out]", "-t", "12.0", "-ar", "48000", "-ac", "2", str(tmp_mix),
                ])
                run(["ffmpeg", "-y", "-i", str(tmp_mix), "-c:a", "libmp3lame", "-b:a", "128k", str(tmp_enc)])
                run(["ffmpeg", "-y", "-i", str(tmp_enc), "-ar", "48000", "-ac", "2", "-c:a", "pcm_s16le", str(out_wav)])
                tmp_mix.unlink(missing_ok=True)
                tmp_enc.unlink(missing_ok=True)
            rows.append([str(out_wav), group_id, 0, "SPEECH", "0.00", "0.00", "0.00"])


def main():
    tracks = ensure_sources()
    if not tracks:
        print("ERROR: no source music tracks found", file=sys.stderr)
        sys.exit(1)
    rows = []
    build_music(tracks, rows)
    build_speech(tracks, rows)
    with open(MANIFEST, "w", newline="") as fp:
        w = csv.writer(fp)
        w.writerow(["wav_path", "source_group", "class_id", "class_name", "target_hf", "target_punch", "target_vb"])
        w.writerows(rows)
    print(f"Built AI Director dataset: {len(rows)} WAV clips across {len(tracks)} music + {len(SPEECH_PROMPTS)} speech groups -> {MANIFEST}")


if __name__ == "__main__":
    main()
