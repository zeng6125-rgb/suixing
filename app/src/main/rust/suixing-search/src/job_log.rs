//! Fast reverse-scan background job log readers behind the shared C ABI.
//!
//! Replaces Kotlin's full-window `String(bytes).lines().takeLast(tail)` allocations with bounded
//! `seek(End)` + SIMD `memrchr2(b'\n', b'\r')` reverse scanning.

use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer};
use memchr::memrchr2;
use std::fs::File;
use std::io::{ErrorKind, Read, Seek, SeekFrom};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::Path;
use std::ptr;
use std::slice;

const MAX_PATH_BYTES: usize = 4096;
const MAX_READ_BYTES_CAP: usize = 4 * 1024 * 1024;
const STATUS_COMPATIBILITY: i32 = 4;

fn read_tail_window(path: &Path, max_bytes: usize) -> Result<Option<(Vec<u8>, bool)>, i32> {
    let mut file = match File::open(path) {
        Ok(f) => f,
        Err(err) if err.kind() == ErrorKind::NotFound => return Ok(None),
        Err(_) => return Err(STATUS_COMPATIBILITY),
    };
    let total_len = file
        .metadata()
        .map_err(|_| STATUS_COMPATIBILITY)?
        .len();
    if total_len == 0 {
        return Ok(None);
    }
    let to_read = (total_len as usize).min(max_bytes);
    let truncated = (to_read as u64) < total_len;
    if truncated {
        file.seek(SeekFrom::Start(total_len - to_read as u64))
            .map_err(|_| STATUS_COMPATIBILITY)?;
    }
    let mut buf = vec![0u8; to_read];
    let mut filled = 0usize;
    while filled < to_read {
        match file.read(&mut buf[filled..]) {
            Ok(0) => break,
            Ok(n) => filled += n,
            Err(err) if err.kind() == ErrorKind::Interrupted => continue,
            Err(_) => return Err(STATUS_COMPATIBILITY),
        }
    }
    buf.truncate(filled);
    Ok(Some((buf, truncated)))
}

fn truncate_utf16_units(s: &str, max_units: usize) -> &str {
    if max_units == 0 {
        return s;
    }
    if s.is_ascii() {
        return &s[..s.len().min(max_units)];
    }
    let mut units = 0usize;
    let mut end = 0usize;
    for ch in s.chars() {
        let need = ch.len_utf16();
        if units + need > max_units {
            break;
        }
        units += need;
        end += ch.len_utf8();
    }
    &s[..end]
}

/// Exact parity with `readJobLastLine(file, window).take(maxChars)`.
fn extract_last_line(bytes: &[u8], truncated: bool, max_units: usize) -> Result<Vec<u8>, i32> {
    let text = std::str::from_utf8(bytes).map_err(|_| STATUS_COMPATIBILITY)?;
    let body = if truncated {
        match memchr::memchr(b'\n', text.as_bytes()) {
            Some(pos) => &text[pos + 1..],
            None => text,
        }
    } else {
        text
    };
    let b = body.as_bytes();
    let mut end = b.len();
    while end > 0 {
        if let Some(delim) = memrchr2(b'\n', b'\r', &b[..end]) {
            let line = &body[delim + 1..end];
            if !line.is_empty() {
                return Ok(truncate_utf16_units(line, max_units).as_bytes().to_vec());
            }
            end = if b[delim] == b'\n' && delim > 0 && b[delim - 1] == b'\r' {
                delim - 1
            } else {
                delim
            };
        } else {
            let line = &body[..end];
            if !line.is_empty() {
                return Ok(truncate_utf16_units(line, max_units).as_bytes().to_vec());
            }
            break;
        }
    }
    Ok(Vec::new())
}

/// Exact parity with `text.removeSuffix("\n").removeSuffix("\r").lines().takeLast(tail).joinToString("\n")`.
fn extract_tail_lines(bytes: &[u8], tail: usize) -> Result<Vec<u8>, i32> {
    let text = std::str::from_utf8(bytes).map_err(|_| STATUS_COMPATIBILITY)?;
    let mut trimmed = text;
    if let Some(stripped) = trimmed.strip_suffix('\n') {
        trimmed = stripped;
    }
    if let Some(stripped) = trimmed.strip_suffix('\r') {
        trimmed = stripped;
    }
    if trimmed.is_empty() {
        return Ok(Vec::new());
    }
    let b = trimmed.as_bytes();
    // Locate the start byte of the last `tail` logical lines without splitting earlier lines.
    // Crossing `tail` delimiters from the right lands on the start of the `tail`-th line from the end.
    let mut remaining = tail.max(1);
    let mut cursor = b.len();
    let mut start = 0usize;
    while cursor > 0 {
        let Some(delim) = memrchr2(b'\n', b'\r', &b[..cursor]) else {
            start = 0;
            break;
        };
        remaining -= 1;
        if remaining == 0 {
            start = delim + 1;
            break;
        }
        cursor = if b[delim] == b'\n' && delim > 0 && b[delim - 1] == b'\r' {
            delim - 1
        } else {
            delim
        };
    }
    let slice_bytes = &b[start..];
    // Fast path: if there is no `\r`, the slice already uses pure `\n` separators.
    if memchr::memchr(b'\r', slice_bytes).is_none() {
        return Ok(slice_bytes.to_vec());
    }
    // Normalize `\r\n` and standalone `\r` to `\n` (matching Kotlin `.lines().joinToString("\n")`).
    let mut out = Vec::with_capacity(slice_bytes.len());
    let mut i = 0usize;
    while i < slice_bytes.len() {
        if slice_bytes[i] == b'\r' {
            out.push(b'\n');
            if i + 1 < slice_bytes.len() && slice_bytes[i + 1] == b'\n' {
                i += 2;
            } else {
                i += 1;
            }
        } else {
            out.push(slice_bytes[i]);
            i += 1;
        }
    }
    Ok(out)
}

/// # Safety
/// `path_utf8` must point to `path_len` readable UTF-8 bytes and `output` must be writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_job_log_last_line(
    path_utf8: *const u8,
    path_len: usize,
    window_bytes: u32,
    max_units: u32,
    output: *mut SearchBuffer,
) -> i32 {
    if output.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        });
    }
    if path_utf8.is_null()
        || path_len == 0
        || path_len > MAX_PATH_BYTES
        || window_bytes == 0
        || (window_bytes as usize) > MAX_READ_BYTES_CAP
    {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let raw = unsafe { slice::from_raw_parts(path_utf8, path_len) };
        let path_str = std::str::from_utf8(raw).map_err(|_| STATUS_COMPATIBILITY)?;
        if path_str.contains('\0') {
            return Err(STATUS_COMPATIBILITY);
        }
        let Some((bytes, truncated)) = read_tail_window(Path::new(path_str), window_bytes as usize)?
        else {
            return Ok(());
        };
        let line = extract_last_line(&bytes, truncated, max_units as usize)?;
        if !line.is_empty() {
            let owned = line.into_boxed_slice();
            let len = owned.len();
            let data = Box::into_raw(owned) as *mut u8;
            unsafe { output.write(SearchBuffer { data, len }) };
        }
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

/// # Safety
/// `path_utf8` must point to `path_len` readable UTF-8 bytes and `output` must be writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_job_log_tail(
    path_utf8: *const u8,
    path_len: usize,
    tail_lines: u32,
    max_read_bytes: u32,
    output: *mut SearchBuffer,
) -> i32 {
    if output.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        });
    }
    if path_utf8.is_null()
        || path_len == 0
        || path_len > MAX_PATH_BYTES
        || tail_lines == 0
        || tail_lines > 10_000
        || max_read_bytes == 0
        || (max_read_bytes as usize) > MAX_READ_BYTES_CAP
    {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let raw = unsafe { slice::from_raw_parts(path_utf8, path_len) };
        let path_str = std::str::from_utf8(raw).map_err(|_| STATUS_COMPATIBILITY)?;
        if path_str.contains('\0') {
            return Err(STATUS_COMPATIBILITY);
        }
        let Some((bytes, _)) = read_tail_window(Path::new(path_str), max_read_bytes as usize)?
        else {
            return Ok(());
        };
        let tail = extract_tail_lines(&bytes, tail_lines as usize)?;
        if !tail.is_empty() {
            let owned = tail.into_boxed_slice();
            let len = owned.len();
            let data = Box::into_raw(owned) as *mut u8;
            unsafe { output.write(SearchBuffer { data, len }) };
        }
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extract_tail_lines_matches_kotlin_crlf_and_trailing_newline_semantics() {
        let raw = b"line1\r\nline2\rline3\nline4\n";
        assert_eq!(
            String::from_utf8(extract_tail_lines(raw, 2).unwrap()).unwrap(),
            "line3\nline4"
        );
        assert_eq!(
            String::from_utf8(extract_tail_lines(raw, 10).unwrap()).unwrap(),
            "line1\nline2\nline3\nline4"
        );
        assert_eq!(
            String::from_utf8(extract_tail_lines(b"only-one", 1).unwrap()).unwrap(),
            "only-one"
        );
        // Trailing blank line before final newline is preserved like Kotlin `.lines()`.
        assert_eq!(
            String::from_utf8(extract_tail_lines(b"a\nb\n\n", 2).unwrap()).unwrap(),
            "b\n"
        );
    }

    #[test]
    fn extract_last_line_skips_partial_head_when_truncated_and_empty_trailing_lines() {
        let raw = b"partial_head\nfirst\nlast non-empty line\n\r\n";
        assert_eq!(
            String::from_utf8(extract_last_line(raw, true, 160).unwrap()).unwrap(),
            "last non-empty line"
        );
        // Single line truncated has no newline -> returns the text itself (matching substringAfter(nl, text)).
        assert_eq!(
            String::from_utf8(extract_last_line(b"single_long_line", true, 6).unwrap()).unwrap(),
            "single"
        );
        // UTF-16 truncation respects surrogate pairs / CJK cleanly.
        assert_eq!(
            String::from_utf8(extract_last_line("日志完成🎉tail".as_bytes(), false, 5).unwrap()).unwrap(),
            "日志完成"
        );
    }
}
