//! Bit-exact feature extractor & tiny MLP trainer for the Civic10 AI Audio Director.
//!
//! Runs the EXACT `#![no_std]` `CivicDspEngine` on every WAV in `/tmp/civic_ai_director/manifest.csv`,
//! extracts 12-feature acoustic snapshots at 0.5 s intervals (zero train/inference skew),
//! trains a 12 -> 16 -> 16 -> 8 MLP (~2.4 KB weights) with a grouped train/val split by source track,
//! and exports `tools/head_unit/civic_dsp_rs/ai_director/ai_director_weights.rs`.

use std::collections::{BTreeMap, BTreeSet};
use std::fs::{self, File};
use std::io::{BufRead, BufReader, BufWriter, Read, Write};
use std::path::Path;

use civic_dsp::dsp::{CivicDspEngine, HF_RESTORE_AUTO};

const IN_DIM: usize = 12;
const H1_DIM: usize = 24;
const H2_DIM: usize = 24;
const NUM_CLS: usize = 5;
const NUM_REG: usize = 3; // [target_hf, target_punch, target_vb]
const OUT_DIM: usize = NUM_CLS + NUM_REG;

const CLASS_NAMES: [&str; NUM_CLS] = ["SPEECH", "HIRES", "HIGH_LOSSY", "STD_LOSSY", "HEAVY_LOSSY"];

#[derive(Clone)]
struct Sample {
    group: String,
    wav_name: String,
    cls: usize,
    reg: [f32; NUM_REG],
    feat: [f32; IN_DIM],
}

fn read_wav_stereo_i16(path: &str) -> Result<(u32, Vec<i16>), String> {
    let mut f = File::open(path).map_err(|e| format!("open {path}: {e}"))?;
    let mut hdr = [0u8; 12];
    f.read_exact(&mut hdr).map_err(|e| format!("hdr {path}: {e}"))?;
    if &hdr[0..4] != b"RIFF" || &hdr[8..12] != b"WAVE" {
        return Err(format!("not RIFF/WAVE: {path}"));
    }
    let mut sr = 48000u32;
    let mut ch = 2u16;
    let mut bits = 16u16;
    loop {
        let mut chdr = [0u8; 8];
        if f.read_exact(&mut chdr).is_err() {
            return Err(format!("no data chunk: {path}"));
        }
        let csz = u32::from_le_bytes([chdr[4], chdr[5], chdr[6], chdr[7]]) as usize;
        if &chdr[0..4] == b"fmt " && csz >= 16 {
            let mut fmt = vec![0u8; csz];
            f.read_exact(&mut fmt).map_err(|e| format!("fmt {path}: {e}"))?;
            ch = u16::from_le_bytes([fmt[2], fmt[3]]);
            sr = u32::from_le_bytes([fmt[4], fmt[5], fmt[6], fmt[7]]);
            bits = u16::from_le_bytes([fmt[14], fmt[15]]);
            if csz % 2 == 1 {
                let mut pad = [0u8; 1];
                let _ = f.read_exact(&mut pad);
            }
        } else if &chdr[0..4] == b"data" {
            if ch != 2 || bits != 16 {
                return Err(format!("need 16-bit stereo: {path} (ch={ch}, bits={bits})"));
            }
            let mut raw = vec![0u8; csz];
            f.read_exact(&mut raw).map_err(|e| format!("data {path}: {e}"))?;
            let mut pcm = Vec::with_capacity(csz / 2);
            for chunk in raw.chunks_exact(2) {
                pcm.push(i16::from_le_bytes([chunk[0], chunk[1]]));
            }
            return Ok((sr, pcm));
        } else {
            let skip = csz + (csz & 1);
            let mut junk = vec![0u8; skip];
            f.read_exact(&mut junk).map_err(|e| format!("skip {path}: {e}"))?;
        }
    }
}

fn extract_samples(manifest_path: &str, csv_out_path: &str, append: bool) -> Vec<Sample> {
    let f = File::open(manifest_path).expect("failed to open manifest.csv");
    let reader = BufReader::new(f);
    let write_hdr = !append || !Path::new(csv_out_path).exists() || fs::metadata(csv_out_path).map(|m| m.len() == 0).unwrap_or(true);
    let file_out = fs::OpenOptions::new()
        .create(true)
        .write(true)
        .append(append)
        .truncate(!append)
        .open(csv_out_path)
        .expect("open dataset.csv");
    let mut csv_w = BufWriter::new(file_out);
    if write_hdr {
        writeln!(
            csv_w,
            "group,wav,cls,t_hf,t_punch,t_vb,sub_bass,mid_bass,voice,b1,peak_r21,peak_r32,peak_r31,inst_r32,mod4,mler,crest,stereo_width"
        )
        .unwrap();
    }

    let mut samples = Vec::new();
    let mut eng = CivicDspEngine::new(48000);
    let mut out_blk = [0i16; 256];

    for (line_idx, line) in reader.lines().enumerate() {
        let line = line.unwrap();
        if line_idx == 0 || line.trim().is_empty() {
            continue;
        }
        let cols: Vec<&str> = line.split(',').collect();
        if cols.len() < 7 {
            continue;
        }
        let wav_path = cols[0];
        let group = cols[1].to_string();
        let cls: usize = cols[2].parse().unwrap();
        let t_hf: f32 = cols[4].parse().unwrap();
        let t_p: f32 = cols[5].parse().unwrap();
        let t_vb: f32 = cols[6].parse().unwrap();

        let (sr, pcm) = match read_wav_stereo_i16(wav_path) {
            Ok(v) => v,
            Err(e) => {
                eprintln!("[skip] {e}");
                continue;
            }
        };

        eng.configure(sr);
        eng.enabled = true;
        eng.eq_enabled = false;
        eng.set_seat_mode(0);
        eng.set_headroom_mdb(0);
        eng.geq_enabled = false;
        eng.set_stage_width_pct(100);
        eng.set_neural_surround_pct(0);
        eng.set_dsee_hx_level(0);
        eng.set_hf_restore_pct(HF_RESTORE_AUTO);
        eng.set_punch_pct(0);
        eng.set_virtual_bass_pct(0);
        eng.reset();

        let total_frames = pcm.len() / 2;
        let warmup_frames = (sr as usize) * 2; // 2.0 s warmup for steady-state peak-hold + 4 Hz mod
        let step_frames = (sr as usize) / 2;   // 0.5 s snapshot stride
        let mut next_snap = warmup_frames;
        let wav_name = Path::new(wav_path)
            .file_name()
            .unwrap()
            .to_string_lossy()
            .to_string();

        let mut pos = 0usize;
        while pos + 128 <= total_frames {
            let in_slice = &pcm[pos * 2..(pos + 128) * 2];
            eng.process_i16(in_slice, &mut out_blk, 128, false);
            pos += 128;
            if pos >= next_snap {
                let feat = eng.ai_features();
                // Skip silent snapshots
                if feat.iter().any(|&v| v > 1e-5) {
                    writeln!(
                        csv_w,
                        "{},{},{},{:.3},{:.3},{:.3},{:.6},{:.6},{:.6},{:.6},{:.6},{:.6},{:.6},{:.6},{:.6},{:.6},{:.6},{:.6}",
                        group, wav_name, cls, t_hf, t_p, t_vb,
                        feat[0], feat[1], feat[2], feat[3], feat[4], feat[5],
                        feat[6], feat[7], feat[8], feat[9], feat[10], feat[11]
                    )
                    .unwrap();
                    samples.push(Sample {
                        group: group.clone(),
                        wav_name: wav_name.clone(),
                        cls,
                        reg: [t_hf, t_p, t_vb],
                        feat,
                    });
                }
                next_snap += step_frames;
            }
        }
    }
    csv_w.flush().unwrap();
    samples
}

/// Deterministic xorshift64 PRNG for reproducible weight init & shuffling
struct Rng(u64);
impl Rng {
    fn next_u64(&mut self) -> u64 {
        let mut x = self.0;
        x ^= x << 13;
        x ^= x >> 7;
        x ^= x << 17;
        self.0 = x;
        x
    }
    fn next_f32(&mut self) -> f32 {
        ((self.next_u64() >> 40) as f32) / ((1u32 << 24) as f32)
    }
    fn uniform(&mut self, lo: f32, hi: f32) -> f32 {
        lo + (hi - lo) * self.next_f32()
    }
}

struct Mlp {
    w1: [[f32; IN_DIM]; H1_DIM],
    b1: [f32; H1_DIM],
    w2: [[f32; H1_DIM]; H2_DIM],
    b2: [f32; H2_DIM],
    w3: [[f32; H2_DIM]; OUT_DIM],
    b3: [f32; OUT_DIM],
}

impl Mlp {
    fn new(rng: &mut Rng) -> Self {
        let s1 = (2.0 / IN_DIM as f32).sqrt();
        let s2 = (2.0 / H1_DIM as f32).sqrt();
        let s3 = (1.0 / H2_DIM as f32).sqrt();
        let mut m = Self {
            w1: [[0.0; IN_DIM]; H1_DIM],
            b1: [0.0; H1_DIM],
            w2: [[0.0; H1_DIM]; H2_DIM],
            b2: [0.0; H2_DIM],
            w3: [[0.0; H2_DIM]; OUT_DIM],
            b3: [0.0; OUT_DIM],
        };
        for i in 0..H1_DIM {
            for j in 0..IN_DIM {
                m.w1[i][j] = rng.uniform(-s1, s1);
            }
        }
        for i in 0..H2_DIM {
            for j in 0..H1_DIM {
                m.w2[i][j] = rng.uniform(-s2, s2);
            }
        }
        for i in 0..OUT_DIM {
            for j in 0..H2_DIM {
                m.w3[i][j] = rng.uniform(-s3, s3);
            }
        }
        m
    }

    fn forward(&self, x: &[f32; IN_DIM]) -> ([f32; H1_DIM], [f32; H2_DIM], [f32; OUT_DIM]) {
        let mut h1 = [0.0f32; H1_DIM];
        for i in 0..H1_DIM {
            let mut s = self.b1[i];
            for j in 0..IN_DIM {
                s += self.w1[i][j] * x[j];
            }
            h1[i] = s.max(0.0);
        }
        let mut h2 = [0.0f32; H2_DIM];
        for i in 0..H2_DIM {
            let mut s = self.b2[i];
            for j in 0..H1_DIM {
                s += self.w2[i][j] * h1[j];
            }
            h2[i] = s.max(0.0);
        }
        let mut out = [0.0f32; OUT_DIM];
        for i in 0..OUT_DIM {
            let mut s = self.b3[i];
            for j in 0..H2_DIM {
                s += self.w3[i][j] * h2[j];
            }
            out[i] = s;
        }
        (h1, h2, out)
    }

    fn flatten(&self) -> Vec<f32> {
        let mut v = Vec::with_capacity(640);
        for r in &self.w1 { v.extend_from_slice(r); }
        v.extend_from_slice(&self.b1);
        for r in &self.w2 { v.extend_from_slice(r); }
        v.extend_from_slice(&self.b2);
        for r in &self.w3 { v.extend_from_slice(r); }
        v.extend_from_slice(&self.b3);
        v
    }

    fn load_flat(&mut self, v: &[f32]) {
        let mut k = 0;
        for r in &mut self.w1 { r.copy_from_slice(&v[k..k + IN_DIM]); k += IN_DIM; }
        self.b1.copy_from_slice(&v[k..k + H1_DIM]); k += H1_DIM;
        for r in &mut self.w2 { r.copy_from_slice(&v[k..k + H1_DIM]); k += H1_DIM; }
        self.b2.copy_from_slice(&v[k..k + H2_DIM]); k += H2_DIM;
        for r in &mut self.w3 { r.copy_from_slice(&v[k..k + H2_DIM]); k += H2_DIM; }
        self.b3.copy_from_slice(&v[k..k + OUT_DIM]);
    }
}

fn sigmoid(x: f32) -> f32 {
    1.0 / (1.0 + (-x).exp())
}

fn softmax5(logits: &[f32]) -> [f32; NUM_CLS] {
    let mut mx = logits[0];
    for i in 1..NUM_CLS {
        if logits[i] > mx { mx = logits[i]; }
    }
    let mut ex = [0.0f32; NUM_CLS];
    let mut sum = 0.0f32;
    for i in 0..NUM_CLS {
        ex[i] = (logits[i] - mx).exp();
        sum += ex[i];
    }
    for i in 0..NUM_CLS {
        ex[i] /= sum;
    }
    ex
}

fn load_samples_csv(csv_path: &str) -> Vec<Sample> {
    let f = File::open(csv_path).expect("failed to open dataset csv");
    let reader = BufReader::new(f);
    let mut samples = Vec::new();
    for (idx, line) in reader.lines().enumerate() {
        let line = line.unwrap();
        if idx == 0 || line.trim().is_empty() {
            continue;
        }
        let c: Vec<&str> = line.split(',').collect();
        if c.len() < 18 {
            continue;
        }
        let mut feat = [0.0f32; IN_DIM];
        for j in 0..IN_DIM {
            feat[j] = c[6 + j].parse().unwrap_or(0.0);
        }
        samples.push(Sample {
            group: c[0].to_string(),
            wav_name: c[1].to_string(),
            cls: c[2].parse().unwrap_or(0),
            reg: [
                c[3].parse().unwrap_or(0.0),
                c[4].parse().unwrap_or(0.0),
                c[5].parse().unwrap_or(0.0),
            ],
            feat,
        });
    }
    samples
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.len() >= 4 && args[1] == "--extract-append" {
        let _ = extract_samples(&args[2], &args[3], true);
        return;
    }

    let weights_out = "tools/head_unit/civic_dsp_rs/ai_director/ai_director_weights.rs";
    let samples = if args.len() >= 3 && args[1] == "--train-csv" {
        let s = load_samples_csv(&args[2]);
        println!("Loaded {} feature snapshots from {}", s.len(), &args[2]);
        s
    } else {
        let manifest = "/tmp/civic_ai_director/manifest.csv";
        let dataset_csv = "/tmp/civic_ai_director/dataset.csv";
        let s = extract_samples(manifest, dataset_csv, false);
        println!("Extracted {} feature snapshots -> {}", s.len(), dataset_csv);
        s
    };
    assert!(!samples.is_empty(), "no samples extracted");

    // Verify source bandwidth: only music groups whose lossless source actually contains >17.5 kHz
    // air (peak_r32 >= 0.075 or peak_r31 >= 0.03) can serve as clean ground truth for HIRES vs LOSSY.
    // Automatically verify which music source groups are genuinely full-band by comparing each
    // track's lossless hires_48k HF ratio against its own mp3_128k encode (keeps warm acoustic/jazz
    // lossless masters that genuinely lose air at 128k while rejecting bandlimited/dark sources).
    let mut fullband_groups = BTreeSet::new();
    let mut hires_stats: BTreeMap<String, (f32, usize)> = BTreeMap::new();
    let mut mp3_128_stats: BTreeMap<String, (f32, usize)> = BTreeMap::new();
    for s in &samples {
        if s.wav_name.contains("hires_48k") {
            let e = hires_stats.entry(s.group.clone()).or_insert((0.0, 0));
            e.0 += s.feat[5]; // peak_r32
            e.1 += 1;
        } else if s.wav_name.contains("mp3_128k") {
            let e = mp3_128_stats.entry(s.group.clone()).or_insert((0.0, 0));
            e.0 += s.feat[5]; // peak_r32
            e.1 += 1;
        }
    }
    for (g, (s32, n)) in &hires_stats {
        let hires_r32 = s32 / (*n as f32);
        let passes = if let Some((m32, mn)) = mp3_128_stats.get(g) {
            let mp3_r32 = m32 / (*mn as f32);
            hires_r32 >= 0.020 && hires_r32 >= 2.0 * mp3_r32
        } else {
            hires_r32 >= 0.040
        };
        if passes {
            fullband_groups.insert(g.clone());
        }
    }
    println!(
        "Verified full-band music sources ({}/{}): {:?}",
        fullband_groups.len(),
        hires_stats.len(),
        fullband_groups
    );

    // Filter dataset to verified full-band music + all speech groups (no poisoned bandlimited "HIRES" labels!)
    let clean_samples: Vec<Sample> = samples
        .into_iter()
        .filter(|s| s.group.starts_with("speech_") || fullband_groups.contains(&s.group))
        .collect();
    let samples = clean_samples;

    // Grouped ~80/20 train/val split by source_group (zero song/voice leakage!)
    let mut music_groups: Vec<String> = Vec::new();
    let mut speech_groups: Vec<String> = Vec::new();
    let mut seen = BTreeSet::new();
    for s in &samples {
        if seen.insert(s.group.clone()) {
            if s.group.starts_with("speech_") {
                speech_groups.push(s.group.clone());
            } else {
                music_groups.push(s.group.clone());
            }
        }
    }
    music_groups.sort();
    speech_groups.sort();
    let mut val_groups = BTreeSet::new();
    for (i, g) in music_groups.iter().enumerate() {
        if (music_groups.len() >= 5 && i % 5 == 2) || (music_groups.len() < 5 && i == 0) {
            val_groups.insert(g.clone());
        }
    }
    for (i, g) in speech_groups.iter().enumerate() {
        if i % 3 == 0 {
            val_groups.insert(g.clone());
        }
    }

    let mut train_idx = Vec::new();
    let mut val_idx = Vec::new();
    for (i, s) in samples.iter().enumerate() {
        if val_groups.contains(&s.group) {
            val_idx.push(i);
        } else {
            train_idx.push(i);
        }
    }
    println!(
        "Clean grouped split: {} train snapshots ({} groups) | {} val snapshots ({} held-out groups: {:?})",
        train_idx.len(),
        seen.len() - val_groups.len(),
        val_idx.len(),
        val_groups.len(),
        val_groups
    );

    assert!(
        !train_idx.is_empty() && !val_idx.is_empty(),
        "Need at least 2 distinct source groups to form non-empty train ({}) and val ({}) splits",
        train_idx.len(),
        val_idx.len()
    );

    // Log-compress the 8 energy-ratio features (0..8) so codec cliffs (-60..0 dB) are linearly separable
    let log_feat = |f: &[f32; IN_DIM]| -> [f32; IN_DIM] {
        let mut out = *f;
        for j in 0..8 {
            out[j] = (out[j] + 1e-6).ln();
        }
        out
    };

    // Feature standardization (strictly from train split)
    let mut mean = [0.0f32; IN_DIM];
    let mut var = [0.0f32; IN_DIM];
    for &i in &train_idx {
        let lf = log_feat(&samples[i].feat);
        for j in 0..IN_DIM {
            mean[j] += lf[j];
        }
    }
    for j in 0..IN_DIM {
        mean[j] /= train_idx.len() as f32;
    }
    for &i in &train_idx {
        let lf = log_feat(&samples[i].feat);
        for j in 0..IN_DIM {
            let d = lf[j] - mean[j];
            var[j] += d * d;
        }
    }
    let mut inv_std = [1.0f32; IN_DIM];
    for j in 0..IN_DIM {
        let std = (var[j] / train_idx.len() as f32).sqrt();
        inv_std[j] = if std > 1e-4 { 1.0 / std } else { 1.0 };
    }

    let norm_feat = |f: &[f32; IN_DIM]| -> [f32; IN_DIM] {
        let lf = log_feat(f);
        let mut x = [0.0f32; IN_DIM];
        for j in 0..IN_DIM {
            x[j] = ((lf[j] - mean[j]) * inv_std[j]).clamp(-8.0, 8.0);
        }
        x
    };

    // Class weights to balance Speech / HiRes / High / Std / Heavy
    let mut cls_cnt = [0usize; NUM_CLS];
    for &i in &train_idx {
        cls_cnt[samples[i].cls] += 1;
    }
    let mut cls_w = [1.0f32; NUM_CLS];
    for c in 0..NUM_CLS {
        cls_w[c] = (train_idx.len() as f32) / ((NUM_CLS * cls_cnt[c].max(1)) as f32);
    }

    let mut rng = Rng(0xC171_C10_2026);
    let mut mlp = Mlp::new(&mut rng);
    let n_params = mlp.flatten().len();
    let mut adam_m = vec![0.0f32; n_params];
    let mut adam_v = vec![0.0f32; n_params];

    let epochs = 420usize;
    let batch_size = 64usize;
    let mut step = 0usize;
    let mut order = train_idx.clone();

    for ep in 0..epochs {
        // Fisher-Yates shuffle
        for i in (1..order.len()).rev() {
            let j = (rng.next_u64() as usize) % (i + 1);
            order.swap(i, j);
        }
        let lr = 0.008 * 0.5 * (1.0 + (std::f32::consts::PI * (ep as f32) / (epochs as f32)).cos());
        let wd = 3e-4f32;

        for batch in order.chunks(batch_size) {
            let mut gw1 = [[0.0f32; IN_DIM]; H1_DIM];
            let mut gb1 = [0.0f32; H1_DIM];
            let mut gw2 = [[0.0f32; H1_DIM]; H2_DIM];
            let mut gb2 = [0.0f32; H2_DIM];
            let mut gw3 = [[0.0f32; H2_DIM]; OUT_DIM];
            let mut gb3 = [0.0f32; OUT_DIM];

            let inv_b = 1.0 / (batch.len() as f32);
            for &idx in batch {
                let s = &samples[idx];
                let x = norm_feat(&s.feat);
                let (h1, h2, out) = mlp.forward(&x);
                let probs = softmax5(&out[0..NUM_CLS]);
                let w_c = cls_w[s.cls];

                let mut dout = [0.0f32; OUT_DIM];
                for c in 0..NUM_CLS {
                    let y = if c == s.cls { 1.0 } else { 0.0 };
                    dout[c] = (probs[c] - y) * w_c * inv_b;
                }
                for r in 0..NUM_REG {
                    let pred = sigmoid(out[NUM_CLS + r]);
                    let err = pred - s.reg[r];
                    dout[NUM_CLS + r] = 4.0 * err * pred * (1.0 - pred) * inv_b;
                }

                let mut dh2 = [0.0f32; H2_DIM];
                for i in 0..OUT_DIM {
                    gb3[i] += dout[i];
                    for j in 0..H2_DIM {
                        gw3[i][j] += dout[i] * h2[j];
                        dh2[j] += dout[i] * mlp.w3[i][j];
                    }
                }
                for j in 0..H2_DIM {
                    if h2[j] <= 0.0 { dh2[j] = 0.0; }
                }

                let mut dh1 = [0.0f32; H1_DIM];
                for i in 0..H2_DIM {
                    gb2[i] += dh2[i];
                    for j in 0..H1_DIM {
                        gw2[i][j] += dh2[i] * h1[j];
                        dh1[j] += dh2[i] * mlp.w2[i][j];
                    }
                }
                for j in 0..H1_DIM {
                    if h1[j] <= 0.0 { dh1[j] = 0.0; }
                }

                for i in 0..H1_DIM {
                    gb1[i] += dh1[i];
                    for j in 0..IN_DIM {
                        gw1[i][j] += dh1[i] * x[j];
                    }
                }
            }

            let mut params = mlp.flatten();
            let mut grads = Vec::with_capacity(n_params);
            for r in &gw1 { grads.extend_from_slice(r); }
            grads.extend_from_slice(&gb1);
            for r in &gw2 { grads.extend_from_slice(r); }
            grads.extend_from_slice(&gb2);
            for r in &gw3 { grads.extend_from_slice(r); }
            grads.extend_from_slice(&gb3);

            step += 1;
            let b1 = 0.9f32;
            let b2 = 0.999f32;
            let bc1 = 1.0 - b1.powi(step as i32);
            let bc2 = 1.0 - b2.powi(step as i32);
            for k in 0..n_params {
                adam_m[k] = b1 * adam_m[k] + (1.0 - b1) * grads[k];
                adam_v[k] = b2 * adam_v[k] + (1.0 - b2) * grads[k] * grads[k];
                let m_hat = adam_m[k] / bc1;
                let v_hat = adam_v[k] / bc2;
                params[k] -= lr * (m_hat / (v_hat.sqrt() + 1e-8) + wd * params[k]);
            }
            mlp.load_flat(&params);
        }
    }

    // Evaluate on held-out validation tracks
    let mut conf = [[0usize; NUM_CLS]; NUM_CLS];
    let mut correct = 0usize;
    let mut reg_mae = [0.0f32; NUM_REG];
    let mut per_wav: BTreeMap<String, (usize, [usize; NUM_CLS], [f32; NUM_REG], usize)> = BTreeMap::new();

    for &i in &val_idx {
        let s = &samples[i];
        let x = norm_feat(&s.feat);
        let (_, _, out) = mlp.forward(&x);
        let mut pred_c = 0usize;
        for c in 1..NUM_CLS {
            if out[c] > out[pred_c] { pred_c = c; }
        }
        conf[s.cls][pred_c] += 1;
        if pred_c == s.cls { correct += 1; }
        let mut preds = [0.0f32; NUM_REG];
        for r in 0..NUM_REG {
            preds[r] = sigmoid(out[NUM_CLS + r]);
            reg_mae[r] += (preds[r] - s.reg[r]).abs();
        }
        let e = per_wav.entry(s.wav_name.clone()).or_insert((s.cls, [0; NUM_CLS], [0.0; NUM_REG], 0));
        e.1[pred_c] += 1;
        for r in 0..NUM_REG { e.2[r] += preds[r]; }
        e.3 += 1;
    }

    let val_acc = 100.0 * (correct as f32) / (val_idx.len() as f32);
    println!("\n=== HELD-OUT VALIDATION RESULTS ({} snapshots, {} params = {} bytes) ===",
        val_idx.len(), n_params, n_params * 4);
    println!("Snapshot Class Accuracy: {:.1}% ({}/{})", val_acc, correct, val_idx.len());
    println!(
        "Continuous Target MAE:   HF={:.3}  Punch={:.3}  VirtualBass={:.3}",
        reg_mae[0] / val_idx.len() as f32,
        reg_mae[1] / val_idx.len() as f32,
        reg_mae[2] / val_idx.len() as f32
    );

    println!("\nConfusion Matrix (rows=true, cols=pred):");
    print!("{:<12}", "TRUE \\ PRED");
    for name in &CLASS_NAMES { print!("{:>12}", name); }
    println!();
    for r in 0..NUM_CLS {
        print!("{:<12}", CLASS_NAMES[r]);
        for c in 0..NUM_CLS { print!("{:>12}", conf[r][c]); }
        println!();
    }

    // Track-level majority vote accuracy
    let mut track_ok = 0usize;
    let mut track_tot = 0usize;
    println!("\nSample Held-Out Track Predictions (majority vote):");
    for (wav, (true_c, votes, reg_sum, cnt)) in &per_wav {
        let mut pred_c = 0usize;
        for c in 1..NUM_CLS {
            if votes[c] > votes[pred_c] { pred_c = c; }
        }
        if pred_c == *true_c { track_ok += 1; }
        track_tot += 1;
        if wav.contains("debussy") || wav.starts_with("s_") || wav.contains("hires_48k") || wav.contains("mp3_128k") || wav.contains("mp3_64k") || wav.contains("loud_comp") || wav.contains("thin_bass") {
            println!(
                "  {:<36} true={:<11} pred={:<11} hf={:4.0}% punch={:4.0}% vb={:4.0}%",
                wav,
                CLASS_NAMES[*true_c],
                CLASS_NAMES[pred_c],
                100.0 * reg_sum[0] / *cnt as f32,
                100.0 * reg_sum[1] / *cnt as f32,
                100.0 * reg_sum[2] / *cnt as f32
            );
        }
    }
    println!(
        "Track-Level Majority-Vote Accuracy: {:.1}% ({}/{})",
        100.0 * (track_ok as f32) / (track_tot as f32),
        track_ok,
        track_tot
    );

    // Export #![no_std] Rust weight table
    let mut out = String::new();
    out.push_str(&format!(
        "// Auto-generated by examples/ai_director_train.rs — tiny {}->{}->{}->{} MLP ({} bytes)\n",
        IN_DIM, H1_DIM, H2_DIM, OUT_DIM, n_params * 4
    ));
    out.push_str("// Pure #![no_std] static weights, zero heap allocations.\n\n");
    out.push_str(&format!("pub const FEAT_MEAN: [f32; {}] = {:?};\n", IN_DIM, mean));
    out.push_str(&format!("pub const FEAT_INV_STD: [f32; {}] = {:?};\n", IN_DIM, inv_std));
    out.push_str(&format!("pub const W1: [[f32; {}]; {}] = {:?};\n", IN_DIM, H1_DIM, mlp.w1));
    out.push_str(&format!("pub const B1: [f32; {}] = {:?};\n", H1_DIM, mlp.b1));
    out.push_str(&format!("pub const W2: [[f32; {}]; {}] = {:?};\n", H1_DIM, H2_DIM, mlp.w2));
    out.push_str(&format!("pub const B2: [f32; {}] = {:?};\n", H2_DIM, mlp.b2));
    out.push_str(&format!("pub const W3: [[f32; {}]; {}] = {:?};\n", H2_DIM, OUT_DIM, mlp.w3));
    out.push_str(&format!("pub const B3: [f32; {}] = {:?};\n", OUT_DIM, mlp.b3));
    fs::write(weights_out, out).expect("write ai_director_weights.rs");
    println!("\nExported #![no_std] weights -> {}", weights_out);
}
