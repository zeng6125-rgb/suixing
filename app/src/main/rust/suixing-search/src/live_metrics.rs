//! Zero-allocation `/proc` and `/sys` metric sampling for `LiveSampler`.
//! Reads `/proc/stat`, `/proc/self/status`, and cached GPU sysfs paths into fixed stack buffers
//! in a single JNI call so 1 Hz sampling does not allocate Java readers or per-line Strings.

use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer};
use std::fs::File;
use std::io::Read;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::Path;
use std::ptr;
use std::slice;

const MAGIC_PROBE: u32 = 0x314D_5853; // "SXM1"
const MAX_PATH_BYTES: usize = 1024;
const STAT_NOT_REQUESTED: i64 = 0;
const STAT_OK: i64 = 1;
const STAT_UNREADABLE: i64 = -1;
const STAT_INVALID: i64 = -2;

const GPU_BUSY_PATHS: &[&str] = &["/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage"];
const GPU_FREQ_PATHS: &[&str] = &[
    "/sys/class/kgsl/kgsl-3d0/gpuclk",
    "/sys/class/kgsl/kgsl-3d0/devfreq/cur_freq",
];

#[inline]
fn parse_unsigned_i64(bytes: &[u8]) -> Option<i64> {
    if bytes.is_empty() {
        return None;
    }
    let mut acc = 0i64;
    for &b in bytes {
        if !b.is_ascii_digit() {
            return None;
        }
        let d = i64::from(b - b'0');
        if acc > (i64::MAX - d) / 10 {
            return None;
        }
        acc = acc * 10 + d;
    }
    Some(acc)
}

/// Parses the first line of `/proc/stat` (`cpu user nice system idle iowait ...`) into `(total, idle)`.
pub(crate) fn parse_proc_stat_cpu_line(bytes: &[u8]) -> Option<(i64, i64)> {
    let line_end = bytes
        .iter()
        .position(|&b| b == b'\n' || b == b'\r')
        .unwrap_or(bytes.len());
    let line = &bytes[..line_end];
    if !line.starts_with(b"cpu ") {
        return None;
    }
    let len = line.len();
    let mut i = 0usize;
    while i < len && line[i] != b' ' {
        i += 1;
    }
    let mut total = 0i64;
    let mut idle = 0i64;
    let mut col = 0usize;
    while i < len {
        while i < len && line[i] == b' ' {
            i += 1;
        }
        if i >= len {
            break;
        }
        let start = i;
        while i < len && line[i] != b' ' {
            i += 1;
        }
        let Some(value) = parse_unsigned_i64(&line[start..i]) else {
            continue;
        };
        total = total.wrapping_add(value);
        if col == 3 || col == 4 {
            idle = idle.wrapping_add(value);
        }
        col += 1;
    }
    if col < 5 { None } else { Some((total, idle)) }
}

/// Parses a single `Threads:` line from `/proc/self/status`.
fn parse_threads_line(line: &[u8]) -> Option<Option<i32>> {
    if !line.starts_with(b"Threads:") {
        return None;
    }
    let mut i = 8usize;
    let mut end = line.len();
    while i < end && line[i] <= b' ' {
        i += 1;
    }
    while end > i && line[end - 1] <= b' ' {
        end -= 1;
    }
    Some(parse_unsigned_i64(&line[i..end]).map(|v| v as i32))
}

/// Parses `/proc/self/status` bytes for the `Threads:` field.
#[cfg(test)]
pub(crate) fn parse_proc_status_threads(bytes: &[u8]) -> Option<i32> {
    for raw_line in bytes.split(|&b| b == b'\n') {
        let line = raw_line.strip_suffix(b"\r").unwrap_or(raw_line);
        if let Some(parsed) = parse_threads_line(line) {
            return parsed;
        }
    }
    None
}

/// Extracts the first signed 32-bit decimal integer from arbitrary sysfs text (e.g. `42 %` or `585000000`).
pub(crate) fn parse_first_int(bytes: &[u8]) -> Option<i32> {
    let n = bytes.len();
    let mut i = 0usize;
    while i < n {
        let b = bytes[i];
        if b.is_ascii_digit() || (b == b'-' && i + 1 < n && bytes[i + 1].is_ascii_digit()) {
            let start = i;
            i += 1;
            while i < n && bytes[i].is_ascii_digit() {
                i += 1;
            }
            return std::str::from_utf8(&bytes[start..i]).ok()?.parse::<i32>().ok();
        }
        i += 1;
    }
    None
}

fn read_prefix<const N: usize>(path: &Path, buf: &mut [u8; N]) -> Option<usize> {
    let mut file = File::open(path).ok()?;
    let mut total = 0usize;
    while total < N {
        match file.read(&mut buf[total..]) {
            Ok(0) => break,
            Ok(n) => total += n,
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(_) => return None,
        }
    }
    Some(total)
}

fn read_proc_status_threads_from_file(path: &Path) -> Option<i32> {
    let mut file = File::open(path).ok()?;
    let mut buf = [0u8; 4096];
    let mut carry = 0usize;
    loop {
        let n = match file.read(&mut buf[carry..]) {
            Ok(0) => {
                if carry > 0 {
                    let line = buf[..carry].strip_suffix(b"\r").unwrap_or(&buf[..carry]);
                    if let Some(parsed) = parse_threads_line(line) {
                        return parsed;
                    }
                }
                return None;
            }
            Ok(n) => n,
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(_) => return None,
        };
        let valid = carry + n;
        let mut start = 0usize;
        while let Some(rel) = memchr::memchr(b'\n', &buf[start..valid]) {
            let nl = start + rel;
            let raw = &buf[start..nl];
            let line = raw.strip_suffix(b"\r").unwrap_or(raw);
            if let Some(parsed) = parse_threads_line(line) {
                return parsed;
            }
            start = nl + 1;
        }
        let rem = valid - start;
        if rem == buf.len() {
            // Line exceeds 4 KiB; cannot be a short `Threads:` line. Drop it cleanly.
            carry = 0;
        } else {
            buf.copy_within(start..valid, 0);
            carry = rem;
        }
    }
}

#[cfg(unix)]
fn path_readable(path: &str) -> bool {
    use std::ffi::CString;
    let Ok(c_path) = CString::new(path) else {
        return false;
    };
    // SAFETY: `c_path` is a NUL-terminated path string.
    unsafe { libc::access(c_path.as_ptr(), libc::R_OK) == 0 }
}

#[cfg(not(unix))]
fn path_readable(path: &str) -> bool {
    File::open(Path::new(path)).is_ok()
}

fn contains_ascii_gpu(bytes: &[u8]) -> bool {
    bytes.windows(3).any(|w| w.eq_ignore_ascii_case(b"gpu"))
}

fn probe_devfreq_gpu_freq(devfreq_root: &Path) -> Option<String> {
    let entries = std::fs::read_dir(devfreq_root).ok()?;
    let mut name_buf = [0u8; 256];
    for entry in entries.flatten() {
        let dir = entry.path();
        let name_path = dir.join("name");
        let Some(len) = read_prefix(&name_path, &mut name_buf) else {
            continue;
        };
        if !contains_ascii_gpu(&name_buf[..len]) {
            continue;
        }
        let freq_path = dir.join("cur_freq");
        let Some(freq_str) = freq_path.to_str() else {
            continue;
        };
        if path_readable(freq_str) {
            return Some(freq_str.to_owned());
        }
    }
    None
}

fn encode_probe(busy: Option<&str>, freq: Option<&str>) -> Vec<u8> {
    let busy_bytes = busy.unwrap_or("").as_bytes();
    let freq_bytes = freq.unwrap_or("").as_bytes();
    let mut out = Vec::with_capacity(12 + busy_bytes.len() + freq_bytes.len());
    out.extend_from_slice(&MAGIC_PROBE.to_le_bytes());
    out.extend_from_slice(&(busy_bytes.len() as u32).to_le_bytes());
    out.extend_from_slice(busy_bytes);
    out.extend_from_slice(&(freq_bytes.len() as u32).to_le_bytes());
    out.extend_from_slice(freq_bytes);
    out
}

/// Probes GPU busy and frequency sysfs paths once per `LiveSampler` instance.
///
/// # Safety
/// `output` must point to writable `SearchBuffer` storage.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_live_metrics_probe_gpu(output: *mut SearchBuffer) -> i32 {
    if output.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        });
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let busy = GPU_BUSY_PATHS
            .iter()
            .copied()
            .find(|p| path_readable(p));
        let fixed_freq = GPU_FREQ_PATHS
            .iter()
            .copied()
            .find(|p| path_readable(p))
            .map(str::to_owned);
        let freq = fixed_freq.or_else(|| probe_devfreq_gpu_freq(Path::new("/sys/class/devfreq")));
        let bytes = encode_probe(busy, freq.as_deref()).into_boxed_slice();
        let len = bytes.len();
        let data = Box::into_raw(bytes) as *mut u8;
        unsafe { output.write(SearchBuffer { data, len }) };
    }));
    match result {
        Ok(()) => STATUS_OK,
        Err(_) => STATUS_PANIC,
    }
}

/// Samples `/proc/stat`, `/proc/self/status` (`Threads`), and cached GPU sysfs paths into 6 `i64`
/// slots: `[stat_status, sys_total, sys_idle, threads, gpu_busy_percent, gpu_freq_mhz]`.
///
/// # Safety
/// `out_values` must point to 6 writable `i64` slots; non-empty path pointers must be readable UTF-8.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_live_metrics_sample(
    read_stat: bool,
    gpu_busy_path: *const u8,
    gpu_busy_len: usize,
    gpu_freq_path: *const u8,
    gpu_freq_len: usize,
    out_values: *mut i64,
) -> i32 {
    if out_values.is_null()
        || (gpu_busy_len != 0 && gpu_busy_path.is_null())
        || (gpu_freq_len != 0 && gpu_freq_path.is_null())
        || gpu_busy_len > MAX_PATH_BYTES
        || gpu_freq_len > MAX_PATH_BYTES
    {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let mut values = [STAT_NOT_REQUESTED, 0i64, 0i64, -1i64, -1i64, -1i64];

        if read_stat {
            let mut stat_buf = [0u8; 512];
            match read_prefix(Path::new("/proc/stat"), &mut stat_buf) {
                None => values[0] = STAT_UNREADABLE,
                Some(n) => match parse_proc_stat_cpu_line(&stat_buf[..n]) {
                    Some((total, idle)) => {
                        values[0] = STAT_OK;
                        values[1] = total;
                        values[2] = idle;
                    }
                    None => values[0] = STAT_INVALID,
                },
            }
        }

        if let Some(threads) = read_proc_status_threads_from_file(Path::new("/proc/self/status")) {
            values[3] = i64::from(threads);
        }

        if gpu_busy_len > 0 {
            let raw = unsafe { slice::from_raw_parts(gpu_busy_path, gpu_busy_len) };
            if let Ok(path) = std::str::from_utf8(raw)
                && !path.contains('\0')
            {
                let mut buf = [0u8; 128];
                if let Some(n) = read_prefix(Path::new(path), &mut buf)
                    && let Some(pct) = parse_first_int(&buf[..n])
                {
                    values[4] = i64::from(pct.clamp(0, 100));
                }
            }
        }

        if gpu_freq_len > 0 {
            let raw = unsafe { slice::from_raw_parts(gpu_freq_path, gpu_freq_len) };
            if let Ok(path) = std::str::from_utf8(raw)
                && !path.contains('\0')
            {
                let mut buf = [0u8; 128];
                if let Some(n) = read_prefix(Path::new(path), &mut buf)
                    && let Some(hz) = parse_first_int(&buf[..n])
                {
                    let mhz = hz / 1_000_000;
                    if mhz > 0 {
                        values[5] = i64::from(mhz);
                    }
                }
            }
        }

        unsafe {
            slice::from_raw_parts_mut(out_values, 6).copy_from_slice(&values);
        }
    }));
    match result {
        Ok(()) => STATUS_OK,
        Err(_) => STATUS_PANIC,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn temp_dir(tag: &str) -> std::path::PathBuf {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("sx-live-metrics-{tag}-{nonce}"));
        fs::create_dir_all(&dir).expect("create temp dir");
        dir
    }

    #[test]
    fn proc_stat_cpu_line_parser_matches_kotlin_rules() {
        let sample = b"cpu  10132153 290696 3084719 46828483 16683 0 25195 0 0 0\ncpu0 1 2 3 4 5\n";
        let (total, idle) = parse_proc_stat_cpu_line(sample).unwrap();
        assert_eq!(total, 10132153 + 290696 + 3084719 + 46828483 + 16683 + 25195);
        assert_eq!(idle, 46828483 + 16683);

        // Fewer than 5 valid columns returns None; non-numeric token is skipped like Kotlin.
        assert_eq!(parse_proc_stat_cpu_line(b"cpu 1 2 3 4\n"), None);
        assert_eq!(parse_proc_stat_cpu_line(b"cpu0 1 2 3 4 5\n"), None);
        assert_eq!(
            parse_proc_stat_cpu_line(b"cpu 10 bad 20 30 40 50\n"),
            Some((150, 90))
        );
        // Overflowing unsigned column is skipped.
        assert_eq!(
            parse_proc_stat_cpu_line(b"cpu 99999999999999999999 1 2 3 4 5\n"),
            Some((15, 9))
        );
    }

    #[test]
    fn proc_status_threads_and_first_int_match_kotlin_edge_cases() {
        let status = b"Name:\tsuixing\nState:\tS (sleeping)\nPid:\t1234\nThreads:\t37\r\nSigQ:\t0/1\n";
        assert_eq!(parse_proc_status_threads(status), Some(37));
        assert_eq!(parse_proc_status_threads(b"Threads:   \n"), None);
        assert_eq!(parse_proc_status_threads(b"Threads:\t12abc\n"), None);

        // Test chunked streaming across 4 KiB boundary in read_proc_status_threads_from_file.
        let dir = temp_dir("status");
        let path = dir.join("status");
        let mut padded = "Dummy:\t".to_owned();
        padded.push_str(&"x".repeat(4080));
        padded.push_str("\nThreads:\t42\nTail:\t1\n");
        fs::write(&path, padded).unwrap();
        assert_eq!(read_proc_status_threads_from_file(&path), Some(42));

        // First integer parser.
        assert_eq!(parse_first_int(b"  68 %\n"), Some(68));
        assert_eq!(parse_first_int(b"585000000\n"), Some(585_000_000));
        assert_eq!(parse_first_int(b"val=-12m"), Some(-12));
        assert_eq!(parse_first_int(b"dash-only - x 9"), Some(9));
        assert_eq!(parse_first_int(b"9999999999999"), None);
        assert_eq!(parse_first_int(b"no digits"), None);

        // Devfreq probe finds GPU cur_freq case-insensitively.
        let devfreq = dir.join("devfreq");
        let other = devfreq.join("ddr");
        let gpu = devfreq.join("mali0");
        fs::create_dir_all(&other).unwrap();
        fs::create_dir_all(&gpu).unwrap();
        fs::write(other.join("name"), "memory-bus\n").unwrap();
        fs::write(gpu.join("name"), "Adreno-GPU-3d0\n").unwrap();
        fs::write(gpu.join("cur_freq"), "710000000\n").unwrap();
        let found = probe_devfreq_gpu_freq(&devfreq).expect("gpu cur_freq");
        assert!(found.ends_with("cur_freq"));

        // Sample FFI reads gpu busy/freq files directly.
        let busy_file = dir.join("gpu_busy");
        fs::write(&busy_file, " 120 %\n").unwrap();
        let busy_str = busy_file.to_str().unwrap();
        let mut out = [0i64; 6];
        assert_eq!(
            unsafe {
                sx_live_metrics_sample(
                    false,
                    busy_str.as_ptr(),
                    busy_str.len(),
                    found.as_ptr(),
                    found.len(),
                    out.as_mut_ptr(),
                )
            },
            STATUS_OK
        );
        assert_eq!(out[0], STAT_NOT_REQUESTED);
        assert_eq!(out[4], 100); // clamped to 0..=100
        assert_eq!(out[5], 710); // 710_000_000 Hz -> 710 MHz

        let _ = fs::remove_dir_all(&dir);
    }
}
