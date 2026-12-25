# Civic10 Tiny AI Audio Director (Dataset & Trainer Prototype)

Trains a tiny **12 → 16 → 16 → 8 MLP (616 parameters = 2.46 KB)** designed to run directly inside the `#![no_std]` Rust `libcivic_dsp.so` AudioFlinger callback at ~8 Hz (<0.01% CPU, zero heap allocations).

## Bit-Exact 12-Feature Vector (`CivicDspEngine::ai_features()`)
Extracted by the exact same Rust biquads & envelopes that run on the 2019 Civic MY16ADA head unit (zero train/inference skew):
1. `sub_bass` (`<60 Hz / total`, log-compressed)
2. `mid_bass` (`85–220 Hz / total`, log-compressed)
3. `voice` (`300–3400 Hz / total`, log-compressed)
4. `b1` (`8–12 kHz / total`, log-compressed)
5. `peak_r21` (5.5 s peak-hold `14.2 / 9.8 kHz`, log-compressed)
6. `peak_r32` (5.5 s peak-hold `17.6 / 14.2 kHz`, log-compressed)
7. `peak_r31` (5.5 s peak-hold `17.6 / 9.8 kHz`, log-compressed)
8. `inst_r32` (instantaneous `17.6 / 14.2 kHz`, log-compressed)
9. `mod4` (Scheirer & Slaney 4 Hz syllabic modulation energy)
10. `mler` (Low-Energy Frame Rate — inter-word pauses)
11. `crest` (smoothed short-term peak/RMS crest factor — detects loudness-compressed tracks)
12. `stereo_width` (`side / (mid + side)`)

## Outputs
- **5 stream class logits**: `SPEECH`, `HIRES`, `HIGH_LOSSY`, `STD_LOSSY`, `HEAVY_LOSSY`
- **3 continuous DSP targets (`0..1`)**: `target_hf`, `target_punch`, `target_vb`

## Quick Run
```bash
# 1. Build real-audio WAV dataset + manifest into /tmp/civic_ai_director/
python3 tools/head_unit/civic_dsp_rs/ai_director/build_dataset.py

# 2. Extract bit-exact Rust features, train MLP with grouped split, export weights
export PATH="$HOME/.cargo/bin:$PATH"
cargo run --manifest-path tools/head_unit/civic_dsp_rs/Cargo.toml --release --features std --example ai_director_train
```

Exported `#![no_std]` weights are written to `tools/head_unit/civic_dsp_rs/ai_director/ai_director_weights.rs`.
