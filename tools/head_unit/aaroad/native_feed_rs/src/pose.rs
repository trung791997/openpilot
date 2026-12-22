// Zero-allocation single-pass JSON parser for 20 Hz Feed pose packets ("v":1,"t":"p",...).
// Only handles flat top-level fields of pose packets; skips unknown or nested values safely.

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Pose {
    pub lat: f64,
    pub lon: f64,
    pub hdg: f64,
    pub spd: f64,
    pub age: f64,
    pub flags: i32, // bit0=b, bit1=bl, bit2=br, bit3=tl, bit4=tr
}

fn skip_ws(b: &[u8], i: &mut usize) {
    while *i < b.len() {
        match b[*i] {
            b' ' | b'\t' | b'\r' | b'\n' => *i += 1,
            _ => break,
        }
    }
}

// Parses a JSON string starting at opening '"', returns unescaped slice if no escapes were present
// (or None for malformed string), and leaves *i right after closing '"'.
fn read_key<'a>(b: &'a [u8], i: &mut usize) -> Option<&'a [u8]> {
    if *i >= b.len() || b[*i] != b'"' {
        return None;
    }
    *i += 1;
    let start = *i;
    let mut escaped = false;
    while *i < b.len() {
        let c = b[*i];
        if c == b'\\' {
            escaped = true;
            *i += 2;
            continue;
        }
        if c == b'"' {
            let s = &b[start..*i];
            *i += 1;
            return if escaped { Some(b"") } else { Some(s) };
        }
        *i += 1;
    }
    None
}

fn read_simple_string<'a>(b: &'a [u8], i: &mut usize) -> Option<&'a [u8]> {
    read_key(b, i)
}

fn skip_value(b: &[u8], i: &mut usize) -> bool {
    skip_ws(b, i);
    if *i >= b.len() {
        return false;
    }
    match b[*i] {
        b'"' => read_key(b, i).is_some(),
        b'{' | b'[' => {
            let mut depth = 0usize;
            while *i < b.len() {
                match b[*i] {
                    b'"' => {
                        if read_key(b, i).is_none() {
                            return false;
                        }
                        continue;
                    }
                    b'{' | b'[' => depth += 1,
                    b'}' | b']' => {
                        depth = depth.saturating_sub(1);
                        *i += 1;
                        if depth == 0 {
                            return true;
                        }
                        continue;
                    }
                    _ => {}
                }
                *i += 1;
            }
            false
        }
        _ => {
            let start = *i;
            while *i < b.len() {
                match b[*i] {
                    b',' | b'}' | b']' | b' ' | b'\t' | b'\r' | b'\n' => break,
                    _ => *i += 1,
                }
            }
            *i > start
        }
    }
}

fn parse_number_token(b: &[u8], i: &mut usize) -> Option<f64> {
    skip_ws(b, i);
    let start = *i;
    while *i < b.len() {
        match b[*i] {
            b'-' | b'+' | b'.' | b'e' | b'E' | b'0'..=b'9' => *i += 1,
            _ => break,
        }
    }
    if *i == start {
        return None;
    }
    let s = core::str::from_utf8(&b[start..*i]).ok()?;
    let v = s.parse::<f64>().ok()?;
    if v.is_finite() {
        Some(v)
    } else {
        None
    }
}

fn parse_opt_f64(b: &[u8], i: &mut usize) -> Option<f64> {
    if let Some(v) = parse_number_token(b, i) {
        Some(v)
    } else if skip_value(b, i) {
        Some(0.0)
    } else {
        None
    }
}

fn parse_opt_int_flag(b: &[u8], i: &mut usize) -> Option<bool> {
    skip_ws(b, i);
    if *i < b.len() && (b[*i] == b'-' || b[*i].is_ascii_digit()) {
        let v = parse_number_token(b, i)?;
        Some((v as i64) == 1)
    } else {
        if !skip_value(b, i) {
            return None;
        }
        Some(false)
    }
}

pub fn parse_pose(input: &[u8]) -> Option<Pose> {
    let mut i = 0usize;
    skip_ws(input, &mut i);
    if i >= input.len() || input[i] != b'{' {
        return None;
    }
    i += 1;

    let mut is_v1 = false;
    let mut is_pose = false;
    let mut lat: Option<f64> = None;
    let mut lon: Option<f64> = None;
    let mut hdg: Option<f64> = None;
    let mut spd = 0.0f64;
    let mut age = 0.0f64;
    let mut flags = 0i32;

    loop {
        skip_ws(input, &mut i);
        if i >= input.len() {
            return None;
        }
        if input[i] == b'}' {
            break;
        }
        let key = read_key(input, &mut i)?;
        skip_ws(input, &mut i);
        if i >= input.len() || input[i] != b':' {
            return None;
        }
        i += 1;
        skip_ws(input, &mut i);

        match key {
            b"v" => {
                let v = parse_number_token(input, &mut i)?;
                is_v1 = (v as i64) == 1;
                if !is_v1 {
                    return None;
                }
            }
            b"t" => {
                let t = read_simple_string(input, &mut i)?;
                is_pose = t == b"p";
                if !is_pose {
                    return None;
                }
            }
            b"lat" => lat = Some(parse_number_token(input, &mut i)?),
            b"lon" => lon = Some(parse_number_token(input, &mut i)?),
            b"hdg" => hdg = Some(parse_number_token(input, &mut i)?),
            b"spd" => spd = parse_opt_f64(input, &mut i)?,
            b"age" => age = parse_opt_f64(input, &mut i)?,
            b"b" => {
                if parse_opt_int_flag(input, &mut i)? {
                    flags |= 1 << 0;
                }
            }
            b"bl" => {
                if parse_opt_int_flag(input, &mut i)? {
                    flags |= 1 << 1;
                }
            }
            b"br" => {
                if parse_opt_int_flag(input, &mut i)? {
                    flags |= 1 << 2;
                }
            }
            b"tl" => {
                if parse_opt_int_flag(input, &mut i)? {
                    flags |= 1 << 3;
                }
            }
            b"tr" => {
                if parse_opt_int_flag(input, &mut i)? {
                    flags |= 1 << 4;
                }
            }
            _ => {
                if !skip_value(input, &mut i) {
                    return None;
                }
            }
        }

        skip_ws(input, &mut i);
        if i >= input.len() {
            return None;
        }
        match input[i] {
            b',' => i += 1,
            b'}' => break,
            _ => return None,
        }
    }

    if !is_v1 || !is_pose {
        return None;
    }
    Some(Pose {
        lat: lat?,
        lon: lon?,
        hdg: hdg?,
        spd,
        age,
        flags,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_full_pose_with_flags() {
        let j = br#"{"v":1,"t":"p","lat":30.267153,"lon":-97.743061,"hdg":182.5,"spd":19.4,"age":0.042,"b":1,"br":1,"tl":1}"#;
        let p = parse_pose(j).unwrap();
        assert!((p.lat - 30.267153).abs() < 1e-9);
        assert!((p.lon - -97.743061).abs() < 1e-9);
        assert!((p.hdg - 182.5).abs() < 1e-9);
        assert!((p.spd - 19.4).abs() < 1e-9);
        assert!((p.age - 0.042).abs() < 1e-9);
        assert_eq!(p.flags, 1 | 4 | 8);
    }

    #[test]
    fn parses_minimal_pose_with_whitespace_and_nested_unknown() {
        let j = br#" { "note": "fake \"lat\":99", "meta": {"a":[1,2,{"k":"v"}]}, "v" : 1 , "t" : "p" , "lat" : 37.77 , "lon" : -122.42 , "hdg" : 0 } "#;
        let p = parse_pose(j).unwrap();
        assert!((p.lat - 37.77).abs() < 1e-9);
        assert!((p.lon - -122.42).abs() < 1e-9);
        assert_eq!(p.hdg, 0.0);
        assert_eq!(p.spd, 0.0);
        assert_eq!(p.age, 0.0);
        assert_eq!(p.flags, 0);
    }

    #[test]
    fn parses_pose_with_null_spd_and_age() {
        let j = br#"{"v":1,"t":"p","lat":30.267153,"lon":-97.743061,"hdg":182.5,"spd":null,"age":null,"b":1}"#;
        let p = parse_pose(j).unwrap();
        assert!((p.lat - 30.267153).abs() < 1e-9);
        assert_eq!(p.spd, 0.0);
        assert_eq!(p.age, 0.0);
        assert_eq!(p.flags, 1);
    }

    #[test]
    fn rejects_non_pose_and_incomplete_and_v2() {
        assert!(parse_pose(br#"{"v":1,"t":"b"}"#).is_none());
        assert!(parse_pose(br#"{"v":1,"t":"s","mode":"chill"}"#).is_none());
        assert!(parse_pose(br#"{"v":1,"t":"aavideo","f":1}"#).is_none());
        assert!(parse_pose(br#"{"v":2,"t":"p","lat":1,"lon":2,"hdg":3}"#).is_none());
        assert!(parse_pose(br#"{"v":1,"t":"p","lat":1,"lon":2}"#).is_none());
        assert!(parse_pose(br#"{"v":1,"t":"p","lat":1,"lon":2,"hdg":"bad"}"#).is_none());
    }
}
