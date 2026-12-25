use std::env;
use std::path::{Path, PathBuf};
use std::process::Command;

fn collect_files(dir: &Path, c_out: &mut Vec<PathBuf>, h_out: &mut Vec<PathBuf>) {
    if let Ok(entries) = std::fs::read_dir(dir) {
        for entry in entries.flatten() {
            let p = entry.path();
            if p.is_dir() {
                collect_files(&p, c_out, h_out);
            } else {
                match p.extension().and_then(|s| s.to_str()) {
                    Some("c") => c_out.push(p),
                    Some("h") => h_out.push(p),
                    _ => {}
                }
            }
        }
    }
}

fn main() {
    let manifest_dir = PathBuf::from(env::var("CARGO_MANIFEST_DIR").unwrap());
    let dsee_dir = manifest_dir.join("dsee_c");
    let out_dir = PathBuf::from(env::var("OUT_DIR").unwrap());
    let target = env::var("TARGET").unwrap();

    let mut c_files = Vec::new();
    let mut h_files = Vec::new();
    collect_files(&dsee_dir, &mut c_files, &mut h_files);
    c_files.sort();
    h_files.sort();
    for p in c_files.iter().chain(h_files.iter()) {
        println!("cargo:rerun-if-changed={}", p.display());
    }

    let ndk = env::var("NDK").unwrap_or_else(|_| "/opt/homebrew/share/android-ndk".to_string());
    let ndk_bin = PathBuf::from(&ndk).join("toolchains/llvm/prebuilt/darwin-x86_64/bin");

    let (cc, ar, extra_flags): (String, String, Vec<&str>) =
        if target.starts_with("armv7-linux-androideabi") {
            (
                ndk_bin.join("armv7a-linux-androideabi21-clang").to_string_lossy().into_owned(),
                ndk_bin.join("llvm-ar").to_string_lossy().into_owned(),
                vec![
                    "-mcpu=cortex-a9",
                    "-fPIC",
                    "-fvisibility=hidden",
                    "-fno-unwind-tables",
                    "-fno-asynchronous-unwind-tables",
                    "-fno-stack-protector",
                    "-U_FORTIFY_SOURCE",
                    "-D_FORTIFY_SOURCE=0",
                ],
            )
        } else if target.starts_with("aarch64-linux-android") {
            (
                ndk_bin.join("aarch64-linux-android21-clang").to_string_lossy().into_owned(),
                ndk_bin.join("llvm-ar").to_string_lossy().into_owned(),
                vec!["-fPIC", "-fvisibility=hidden", "-fno-unwind-tables"],
            )
        } else {
            ("cc".to_string(), "ar".to_string(), vec!["-fPIC", "-fvisibility=hidden"])
        };

    let includes = [
        dsee_dir.join("include"),
        dsee_dir.join("common"),
        dsee_dir.join("common/ext80"),
        dsee_dir.join("dsx"),
        dsee_dir.join("dsx/band"),
        dsee_dir.join("open/codebook"),
    ];

    let mut objs = Vec::with_capacity(c_files.len());
    for (idx, src) in c_files.iter().enumerate() {
        let obj = out_dir.join(format!("dsee_{:02}.o", idx));
        let mut cmd = Command::new(&cc);
        cmd.args(["-O3", "-std=c11", "-w", "-c", "-D__declspec(x)=", "-DDSEE_BUILDING=1"]);
        cmd.args(&extra_flags);
        for inc in &includes {
            cmd.arg(format!("-I{}", inc.display()));
        }
        cmd.arg(src).arg("-o").arg(&obj);
        let status = cmd.status().expect("failed to invoke C compiler for dsee_c");
        assert!(status.success(), "C compilation failed for {}", src.display());
        objs.push(obj);
    }

    let lib_path = out_dir.join("libdsee_1x.a");
    let _ = std::fs::remove_file(&lib_path);
    let mut ar_cmd = Command::new(&ar);
    ar_cmd.arg("rcs").arg(&lib_path);
    for obj in &objs {
        ar_cmd.arg(obj);
    }
    let ar_status = ar_cmd.status().expect("failed to invoke ar for libdsee_1x.a");
    assert!(ar_status.success(), "ar failed for libdsee_1x.a");

    println!("cargo:rustc-link-search=native={}", out_dir.display());
    println!("cargo:rustc-link-lib=static=dsee_1x");
    if target.contains("android") {
        println!("cargo:rustc-link-lib=m");
    }
}
