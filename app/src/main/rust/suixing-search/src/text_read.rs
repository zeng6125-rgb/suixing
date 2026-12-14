//! Windowed text scan: hash all original UTF-16 units, allocate only requested logical lines.
use crate::{
    STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer, check_cancelled, open_regular,
    task,
};
use memchr::{memchr, memchr2};
use std::io::Read;
use std::ops::Range;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use std::slice;
use std::sync::atomic::AtomicBool;
const COMPAT: i32 = 4;
const STATUS_BINARY: i32 = 5;
const MAGIC: u32 = 0x3154_5853;
const MAX_BYTES: usize = 4 * 1024 * 1024;
const MAX_PATH_BYTES: usize = 4096;
const BINARY_PROBE_BYTES: usize = 4096;
const POLL_CHARS: usize = 1024;

#[inline]
fn hash_str_utf16(
    s: &str,
    mut length: u32,
    mut hash: u32,
    cancelled: &AtomicBool,
) -> Result<(u32, u32), i32> {
    if s.is_ascii() {
        for (idx, &b) in s.as_bytes().iter().enumerate() {
            if idx & (POLL_CHARS - 1) == 0 {
                check_cancelled(cancelled)?;
            }
            length += 1;
            hash = hash.wrapping_mul(31).wrapping_add(u32::from(b));
        }
        return Ok((length, hash));
    }
    let mut chars_seen = 0usize;
    let mut units = [0u16; 2];
    for ch in s.chars() {
        if chars_seen & (POLL_CHARS - 1) == 0 {
            check_cancelled(cancelled)?;
        }
        chars_seen += 1;
        for &unit in ch.encode_utf16(&mut units).iter() {
            length += 1;
            hash = hash.wrapping_mul(31).wrapping_add(u32::from(unit));
        }
    }
    Ok((length, hash))
}

#[inline]
fn utf16_len_of_str(s: &str) -> usize {
    if s.is_ascii() {
        s.len()
    } else {
        s.encode_utf16().count()
    }
}

fn append_str_utf16_le(response: &mut Vec<u8>, s: &str, cancelled: &AtomicBool) -> Result<(), i32> {
    let unit_len = utf16_len_of_str(s);
    response.extend_from_slice(&(unit_len as u32).to_le_bytes());
    if unit_len == 0 {
        return Ok(());
    }
    if s.is_ascii() {
        let bytes = s.as_bytes();
        response.reserve(bytes.len() * 2);
        let mut buf = [0u8; 64];
        for poll_chunk in bytes.chunks(POLL_CHARS) {
            check_cancelled(cancelled)?;
            for chunk in poll_chunk.chunks(32) {
                for (i, &b) in chunk.iter().enumerate() {
                    buf[i * 2] = b;
                    buf[i * 2 + 1] = 0;
                }
                response.extend_from_slice(&buf[..chunk.len() * 2]);
            }
        }
        return Ok(());
    }
    response.reserve(unit_len * 2);
    let mut buf = [0u8; 64];
    let mut buf_len = 0usize;
    let mut emitted = 0usize;
    for unit in s.encode_utf16() {
        if emitted & (POLL_CHARS - 1) == 0 {
            check_cancelled(cancelled)?;
        }
        emitted += 1;
        let le = unit.to_le_bytes();
        buf[buf_len] = le[0];
        buf[buf_len + 1] = le[1];
        buf_len += 2;
        if buf_len == buf.len() {
            response.extend_from_slice(&buf);
            buf_len = 0;
        }
    }
    if buf_len > 0 {
        response.extend_from_slice(&buf[..buf_len]);
    }
    Ok(())
}

/// # Safety
/// `output` is aligned writable SearchBuffer storage owned by caller until this call exits.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_text_read(
    id: u64,
    fd: i32,
    offset: u32,
    limit: u32,
    max_bytes: u32,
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
    if fd < 0
        || offset == 0
        || !(1..=5000).contains(&limit)
        || max_bytes == 0
        || max_bytes as usize > MAX_BYTES
    {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let cancelled = task(id).ok_or(STATUS_REQUEST_ERROR)?;
        check_cancelled(&cancelled)?;
        let bytes = read(fd, max_bytes as usize, &cancelled)?;
        let response = encode_text_window(&bytes, offset, limit, &cancelled)?;
        let owned = response.into_boxed_slice();
        let len = owned.len();
        unsafe {
            output.write(SearchBuffer {
                data: Box::into_raw(owned) as *mut u8,
                len,
            });
        }
        Ok::<(), i32>(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(e)) => e,
        Err(_) => STATUS_PANIC,
    }
}

/// Single-pass path-based text window reader with integrated 4096-byte NUL binary detection.
/// Returns `STATUS_BINARY (5)` immediately when a NUL byte is found in the first 4096 bytes.
///
/// # Safety
/// `path_utf8` (`path_len` readable UTF-8 bytes) and `output` (writable `SearchBuffer`) must be
/// valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_text_read_path(
    id: u64,
    path_utf8: *const u8,
    path_len: usize,
    offset: u32,
    limit: u32,
    max_bytes: u32,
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
        || offset == 0
        || !(1..=5000).contains(&limit)
        || max_bytes == 0
        || max_bytes as usize > MAX_BYTES
    {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let cancelled = task(id).ok_or(STATUS_REQUEST_ERROR)?;
        check_cancelled(&cancelled)?;
        let raw_path = unsafe { slice::from_raw_parts(path_utf8, path_len) };
        let path_str = std::str::from_utf8(raw_path).map_err(|_| COMPAT)?;
        if path_str.contains('\0') {
            return Err(COMPAT);
        }
        let bytes = read_path_with_binary_probe(path_str, max_bytes as usize, &cancelled)?;
        let response = encode_text_window(&bytes, offset, limit, &cancelled)?;
        let owned = response.into_boxed_slice();
        let len = owned.len();
        unsafe {
            output.write(SearchBuffer {
                data: Box::into_raw(owned) as *mut u8,
                len,
            });
        }
        Ok::<(), i32>(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(e)) => e,
        Err(_) => STATUS_PANIC,
    }
}

fn read_path_with_binary_probe(
    path: &str,
    max: usize,
    cancelled: &AtomicBool,
) -> Result<Vec<u8>, i32> {
    let mut file = open_regular(path).map_err(|_| COMPAT)?;
    let meta = file.metadata().map_err(|_| COMPAT)?;
    if !meta.is_file() || meta.len() > max as u64 {
        return Err(COMPAT);
    }
    let mut bytes = Vec::with_capacity((meta.len() as usize).min(max));
    let mut block = [0u8; 8192];
    loop {
        check_cancelled(cancelled)?;
        let n = match file.read(&mut block) {
            Ok(0) => break,
            Ok(n) => n,
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(_) => return Err(COMPAT),
        };
        let probe_remaining = BINARY_PROBE_BYTES.saturating_sub(bytes.len());
        if probe_remaining > 0 && memchr(0, &block[..n.min(probe_remaining)]).is_some() {
            return Err(STATUS_BINARY);
        }
        if bytes.len() + n > max {
            return Err(COMPAT);
        }
        bytes.extend_from_slice(&block[..n]);
    }
    Ok(bytes)
}

fn encode_text_window(
    bytes: &[u8],
    offset: u32,
    limit: u32,
    cancelled: &AtomicBool,
) -> Result<Vec<u8>, i32> {
    let text = std::str::from_utf8(bytes).map_err(|_| COMPAT)?;
    let mut selected_ranges: Vec<Range<usize>> = Vec::new();
    let mut number = 1u32;
    let mut length = 0u32;
    let mut hash = 0u32;
    let end_offset = u64::from(offset) + u64::from(limit);
    let selected = |n: u32| n >= offset && u64::from(n) < end_offset;

    let mut pos = 0usize;
    while let Some(rel) = memchr2(b'\r', b'\n', &bytes[pos..]) {
        check_cancelled(cancelled)?;
        let stop = pos + rel;
        let seg = &text[pos..stop];
        (length, hash) = hash_str_utf16(seg, length, hash, cancelled)?;
        if selected(number) {
            selected_ranges.push(pos..stop);
        }
        let term = bytes[stop];
        length += 1;
        hash = hash.wrapping_mul(31).wrapping_add(u32::from(term));
        pos = stop + 1;
        if term == b'\r' && bytes.get(pos) == Some(&b'\n') {
            length += 1;
            hash = hash.wrapping_mul(31).wrapping_add(10);
            pos += 1;
        }
        number += 1;
    }
    check_cancelled(cancelled)?;
    let tail = &text[pos..];
    (length, hash) = hash_str_utf16(tail, length, hash, cancelled)?;
    if selected(number) {
        selected_ranges.push(pos..bytes.len());
    }
    check_cancelled(cancelled)?;
    let estimated_utf16_bytes: usize = selected_ranges
        .iter()
        .map(|r| 4 + utf16_len_of_str(&text[r.clone()]) * 2)
        .sum();
    let mut response = Vec::with_capacity(20 + estimated_utf16_bytes);
    let mut header = [0u8; 20];
    for (idx, value) in [MAGIC, number, selected_ranges.len() as u32, length, hash]
        .into_iter()
        .enumerate()
    {
        header[idx * 4..idx * 4 + 4].copy_from_slice(&value.to_le_bytes());
    }
    response.extend_from_slice(&header);
    for range in selected_ranges {
        check_cancelled(cancelled)?;
        append_str_utf16_le(&mut response, &text[range], cancelled)?;
    }
    check_cancelled(cancelled)?;
    Ok(response)
}

#[cfg(unix)]
fn read(fd: i32, max: usize, cancelled: &AtomicBool) -> Result<Vec<u8>, i32> {
    use std::fs::File;
    use std::mem::ManuallyDrop;
    use std::os::fd::FromRawFd;
    use std::os::unix::fs::FileExt;
    let file = ManuallyDrop::new(unsafe { File::from_raw_fd(fd) });
    let meta = file.metadata().map_err(|_| COMPAT)?;
    if !meta.is_file() || meta.len() > max as u64 {
        return Err(COMPAT);
    }
    let mut bytes = Vec::with_capacity(meta.len() as usize);
    let mut block = [0u8; 8192];
    loop {
        check_cancelled(cancelled)?;
        let n = match file.read_at(&mut block, bytes.len() as u64) {
            Ok(n) => n,
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(_) => return Err(COMPAT),
        };
        if n == 0 {
            break;
        }
        if bytes.len() + n > max {
            return Err(COMPAT);
        }
        bytes.extend_from_slice(&block[..n]);
    }
    Ok(bytes)
}
#[cfg(not(unix))]
fn read(_fd: i32, _max: usize, cancelled: &AtomicBool) -> Result<Vec<u8>, i32> {
    check_cancelled(cancelled)?;
    Err(COMPAT)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hash_and_utf16_le_encoding_preserve_crlf_and_non_ascii_parity() {
        let cancelled = AtomicBool::new(false);
        let sample = "alpha\r\n中🙂beta\rgamma\n";
        let bytes = sample.as_bytes();
        let mut length = 0u32;
        let mut hash = 0u32;
        let mut pos = 0usize;
        let mut line_slices = Vec::new();
        while let Some(rel) = memchr2(b'\r', b'\n', &bytes[pos..]) {
            let stop = pos + rel;
            (length, hash) = hash_str_utf16(&sample[pos..stop], length, hash, &cancelled).unwrap();
            line_slices.push(&sample[pos..stop]);
            let term = bytes[stop];
            length += 1;
            hash = hash.wrapping_mul(31).wrapping_add(u32::from(term));
            pos = stop + 1;
            if term == b'\r' && bytes.get(pos) == Some(&b'\n') {
                length += 1;
                hash = hash.wrapping_mul(31).wrapping_add(10);
                pos += 1;
            }
        }
        (length, hash) = hash_str_utf16(&sample[pos..], length, hash, &cancelled).unwrap();
        line_slices.push(&sample[pos..]);

        let expected_units: Vec<u16> = sample.encode_utf16().collect();
        let mut expected_hash = 0u32;
        for &u in &expected_units {
            expected_hash = expected_hash.wrapping_mul(31).wrapping_add(u32::from(u));
        }
        assert_eq!(length as usize, expected_units.len());
        assert_eq!(hash, expected_hash);
        assert_eq!(line_slices, vec!["alpha", "中🙂beta", "gamma", ""]);

        let mut encoded = Vec::new();
        append_str_utf16_le(&mut encoded, "中🙂beta", &cancelled).unwrap();
        let unit_count = u32::from_le_bytes(encoded[0..4].try_into().unwrap()) as usize;
        let decoded_units: Vec<u16> = encoded[4..]
            .chunks_exact(2)
            .map(|p| u16::from_le_bytes([p[0], p[1]]))
            .collect();
        assert_eq!(unit_count, decoded_units.len());
        assert_eq!(String::from_utf16(&decoded_units).unwrap(), "中🙂beta");
    }

    #[test]
    fn path_reader_detects_binary_in_first_4096_bytes_and_reads_text_in_one_pass() {
        let nonce = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("sx-text-read-{nonce}"));
        std::fs::create_dir_all(&dir).unwrap();
        let txt = dir.join("note.txt");
        let bin = dir.join("blob.bin");
        std::fs::write(&txt, "one\ntwo\nthree").unwrap();
        std::fs::write(&bin, b"PNG\0binary").unwrap();

        let never = AtomicBool::new(false);
        assert_eq!(
            read_path_with_binary_probe(bin.to_str().unwrap(), MAX_BYTES, &never),
            Err(STATUS_BINARY)
        );
        let data = read_path_with_binary_probe(txt.to_str().unwrap(), MAX_BYTES, &never).unwrap();
        let encoded = encode_text_window(&data, 2, 1, &never).unwrap();
        assert_eq!(u32::from_le_bytes(encoded[0..4].try_into().unwrap()), MAGIC);
        assert_eq!(u32::from_le_bytes(encoded[4..8].try_into().unwrap()), 3); // total lines
        assert_eq!(u32::from_le_bytes(encoded[8..12].try_into().unwrap()), 1); // count

        let _ = std::fs::remove_dir_all(&dir);
    }
}
