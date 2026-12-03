//! Deterministic shell-command path literal extraction, relative traversal guard, optimistic file
//! revision hashing, and Android package-name validation over exact UTF-16 code units.
//!
//! Mirrors `FileMutationObservation.fileObservationRoots` literal scanning,
//! `FileTools.hasNoParentSegment`, `FileTools.revisionOf`, and `ShellTools.isValidPackageName`.

use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::{ptr, slice};

const STATUS_COMPATIBILITY: i32 = 4;
const MAX_COMMAND_SCAN_UNITS: usize = 64_000;
const MAX_OBSERVED_LITERALS: usize = 8;
const MAX_INPUT_UNITS: usize = 4 * 1024 * 1024;
const MAX_OUTPUT_BYTES: usize = 4 * 1024 * 1024;

fn initialize(output: *mut SearchBuffer) -> bool {
    if output.is_null() {
        return false;
    }
    // SAFETY: caller provides writable, aligned SearchBuffer storage.
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        });
    }
    true
}

fn emit(output: *mut SearchBuffer, work: impl FnOnce() -> Result<Vec<u8>, i32>) -> i32 {
    let result = catch_unwind(AssertUnwindSafe(|| {
        let data = work()?;
        if data.len() > MAX_OUTPUT_BYTES {
            return Err(STATUS_COMPATIBILITY);
        }
        let owned = data.into_boxed_slice();
        let len = owned.len();
        let ptr = Box::into_raw(owned) as *mut u8;
        // SAFETY: validated output pointer before calling emit.
        unsafe { output.write(SearchBuffer { data: ptr, len }) };
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[inline]
fn is_shell_delimiter_or_space(c: u16) -> bool {
    matches!(
        c,
        0x20 | 0x09 | 0x0a | 0x0d | 0x0b | 0x0c | 0x3b | 0x7c | 0x26 | 0x3c | 0x3e
    )
}

#[inline]
fn starts_with_ascii(units: &[u16], prefix: &[u8]) -> bool {
    units.len() >= prefix.len()
        && units[..prefix.len()]
            .iter()
            .zip(prefix)
            .all(|(&u, &b)| u == u16::from(b))
}

#[inline]
fn is_usable_observed_path(word: &[u16]) -> bool {
    if word.first().copied() != Some(b'/' as u16) {
        return false;
    }
    if starts_with_ascii(word, b"/proc/")
        || starts_with_ascii(word, b"/sys/")
        || starts_with_ascii(word, b"/dev/")
    {
        return false;
    }
    !word
        .iter()
        .any(|&u| u == b'$' as u16 || u == b'`' as u16 || u == b'*' as u16 || u == b'?' as u16)
}

pub(crate) fn extract_observed_literals_u16(command: &[u16]) -> Result<Vec<u8>, i32> {
    let limit = command.len().min(MAX_COMMAND_SCAN_UNITS);
    let mut literals: [&[u16]; MAX_OBSERVED_LITERALS] = [&[]; MAX_OBSERVED_LITERALS];
    let mut count = 0usize;
    let mut i = 0usize;

    while i < limit && count < MAX_OBSERVED_LITERALS {
        let ch = command[i];
        if is_shell_delimiter_or_space(ch) {
            i += 1;
            continue;
        }
        if ch == b'"' as u16 || ch == b'\'' as u16 {
            let mut close = i + 1;
            while close < limit && command[close] != ch {
                close += 1;
            }
            if close < limit && close > i + 1 {
                if command[i + 1] == b'/' as u16 {
                    let word = &command[i + 1..close];
                    if is_usable_observed_path(word) {
                        literals[count] = word;
                        count += 1;
                    }
                }
                i = close + 1;
                continue;
            }
            i += 1;
            while i < limit && !is_shell_delimiter_or_space(command[i]) {
                i += 1;
            }
            continue;
        }
        let start = i;
        while i < limit && !is_shell_delimiter_or_space(command[i]) {
            i += 1;
        }
        if command[start] == b'/' as u16 {
            let word = &command[start..i];
            if is_usable_observed_path(word) {
                literals[count] = word;
                count += 1;
            }
        }
    }

    let mut total_bytes = 4usize;
    for word in &literals[..count] {
        total_bytes = total_bytes
            .checked_add(4)
            .and_then(|n| n.checked_add(word.len().saturating_mul(2)))
            .ok_or(STATUS_COMPATIBILITY)?;
    }
    let mut out = Vec::with_capacity(total_bytes);
    out.extend_from_slice(&(count as u32).to_le_bytes());
    for word in &literals[..count] {
        out.extend_from_slice(&(word.len() as u32).to_le_bytes());
        #[cfg(target_endian = "little")]
        {
            let raw = unsafe {
                slice::from_raw_parts(word.as_ptr().cast::<u8>(), std::mem::size_of_val(*word))
            };
            out.extend_from_slice(raw);
        }
        #[cfg(target_endian = "big")]
        {
            for &u in *word {
                out.extend_from_slice(&u.to_le_bytes());
            }
        }
    }
    Ok(out)
}

pub(crate) fn has_no_parent_segment_u16(path: &[u16]) -> bool {
    let mut start = 0usize;
    let n = path.len();
    for i in 0..=n {
        if i == n || path[i] == b'/' as u16 || path[i] == b'\\' as u16 {
            if i - start == 2 && path[start] == b'.' as u16 && path[start + 1] == b'.' as u16 {
                return false;
            }
            start = i + 1;
        }
    }
    true
}

pub(crate) fn is_valid_package_name_u16(pkg: &[u16]) -> bool {
    if pkg.is_empty() {
        return false;
    }
    pkg.iter().all(|&u| {
        u < 0x80 && {
            let b = u as u8;
            b.is_ascii_alphanumeric() || b == b'.' || b == b'_'
        }
    })
}

#[inline]
fn write_u32_hex_lower(mut value: u32, dst: &mut [u16]) -> usize {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    if value == 0 {
        dst[0] = u16::from(b'0');
        return 1;
    }
    let mut tmp = [0u8; 8];
    let mut pos = 8usize;
    while value != 0 {
        pos -= 1;
        tmp[pos] = HEX[(value & 0xf) as usize];
        value >>= 4;
    }
    let len = 8 - pos;
    for (idx, &b) in tmp[pos..8].iter().enumerate() {
        dst[idx] = u16::from(b);
    }
    len
}

pub(crate) fn revision_of_u16(text: &[u16], out: &mut [u16; 20]) -> usize {
    let mut hash = 0u32;
    for &unit in text {
        hash = hash.wrapping_mul(31).wrapping_add(u32::from(unit));
    }
    let mut pos = write_u32_hex_lower(text.len() as u32, out);
    out[pos] = u16::from(b'-');
    pos += 1;
    pos += write_u32_hex_lower(hash, &mut out[pos..]);
    pos
}

/// # Safety
/// Non-empty `command` points to `len` readable UTF-16 units; `output` is writable `SearchBuffer`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_file_extract_observed_literals(
    command: *const u16,
    len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if !initialize(output) {
        return STATUS_REQUEST_ERROR;
    }
    if len > MAX_INPUT_UNITS {
        return STATUS_COMPATIBILITY;
    }
    if len > 0 && command.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    emit(output, || {
        let units = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(command, len) }
        };
        extract_observed_literals_u16(units)
    })
}

/// # Safety
/// Non-empty `path` points to `len` readable UTF-16 units.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_file_has_no_parent_segment(path: *const u16, len: usize) -> i32 {
    if len > 0 && path.is_null() {
        return -STATUS_REQUEST_ERROR;
    }
    if len > MAX_INPUT_UNITS {
        return -STATUS_COMPATIBILITY;
    }
    catch_unwind(AssertUnwindSafe(|| {
        let units = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(path, len) }
        };
        i32::from(has_no_parent_segment_u16(units))
    }))
    .unwrap_or(-STATUS_PANIC)
}

/// # Safety
/// Non-empty `text` points to `len` readable UTF-16 units; `out_units` holds at least 20 `u16`s
/// and `out_len` is writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_file_revision_of(
    text: *const u16,
    len: usize,
    out_units: *mut u16,
    out_len: *mut usize,
) -> i32 {
    if out_units.is_null() || out_len.is_null() || (len > 0 && text.is_null()) {
        return STATUS_REQUEST_ERROR;
    }
    if len > MAX_INPUT_UNITS {
        return STATUS_COMPATIBILITY;
    }
    catch_unwind(AssertUnwindSafe(|| {
        let units = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(text, len) }
        };
        let mut buf = [0u16; 20];
        let written = revision_of_u16(units, &mut buf);
        unsafe {
            ptr::copy_nonoverlapping(buf.as_ptr(), out_units, written);
            out_len.write(written);
        }
        STATUS_OK
    }))
    .unwrap_or(STATUS_PANIC)
}

/// # Safety
/// Non-empty `pkg` points to `len` readable UTF-16 units.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_shell_is_valid_package_name(pkg: *const u16, len: usize) -> i32 {
    if len > 0 && pkg.is_null() {
        return -STATUS_REQUEST_ERROR;
    }
    if len > MAX_INPUT_UNITS {
        return -STATUS_COMPATIBILITY;
    }
    catch_unwind(AssertUnwindSafe(|| {
        let units = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(pkg, len) }
        };
        i32::from(is_valid_package_name_u16(units))
    }))
    .unwrap_or(-STATUS_PANIC)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn u16s(s: &str) -> Vec<u16> {
        s.encode_utf16().collect()
    }

    fn decode_strings(bytes: &[u8]) -> Vec<String> {
        let count = u32::from_le_bytes(bytes[0..4].try_into().unwrap()) as usize;
        let mut pos = 4usize;
        let mut out = Vec::with_capacity(count);
        for _ in 0..count {
            let n = u32::from_le_bytes(bytes[pos..pos + 4].try_into().unwrap()) as usize;
            pos += 4;
            let mut item = Vec::with_capacity(n);
            for _ in 0..n {
                item.push(u16::from_le_bytes([bytes[pos], bytes[pos + 1]]));
                pos += 2;
            }
            out.push(String::from_utf16(&item).unwrap());
        }
        assert_eq!(pos, bytes.len());
        out
    }

    #[test]
    fn extracts_observed_literals_and_validates_paths_revisions_and_packages() {
        let cmd = r#"cp "/sdcard/my doc.txt" '/data/local/tmp/a b'; ls /proc/self /sys/class /dev/null /tmp/$VAR /tmp/*.txt /tmp/ok.log && echo "/tmp/unclosed /tmp/after"#;
        let got = decode_strings(&extract_observed_literals_u16(&u16s(cmd)).unwrap());
        assert_eq!(
            got,
            vec![
                "/sdcard/my doc.txt",
                "/data/local/tmp/a b",
                "/tmp/ok.log",
                "/tmp/after"
            ]
        );

        // Surrogate-containing path is preserved intact.
        let raw_cmd = [
            b'/' as u16,
            b't' as u16,
            b'/' as u16,
            0xD800,
            b' ' as u16,
            b'/' as u16,
            0xD83D,
            0xDE00,
        ];
        let raw_out = extract_observed_literals_u16(&raw_cmd).unwrap();
        assert_eq!(u32::from_le_bytes(raw_out[0..4].try_into().unwrap()), 2);

        // At most 8 literals are captured.
        let many = "/a /b /c /d /e /f /g /h /i /j";
        assert_eq!(
            decode_strings(&extract_observed_literals_u16(&u16s(many)).unwrap()).len(),
            8
        );

        // Parent-segment traversal checks.
        assert!(has_no_parent_segment_u16(&u16s("a/b/c.txt")));
        assert!(has_no_parent_segment_u16(&u16s("..hidden/file..txt")));
        assert!(!has_no_parent_segment_u16(&u16s("..")));
        assert!(!has_no_parent_segment_u16(&u16s("a/../b")));
        assert!(!has_no_parent_segment_u16(&u16s("a\\..\\b")));
        assert!(!has_no_parent_segment_u16(&u16s("a/..")));

        // Revision hash matches Java String.hashCode() exactly.
        let mut buf = [0u16; 20];
        let n0 = revision_of_u16(&u16s(""), &mut buf);
        assert_eq!(String::from_utf16(&buf[..n0]).unwrap(), "0-0");
        let n1 = revision_of_u16(&u16s("hello"), &mut buf);
        // Java "hello".hashCode() = 99162322 = 0x5e918d2
        assert_eq!(String::from_utf16(&buf[..n1]).unwrap(), "5-5e918d2");
        let n2 = revision_of_u16(&u16s("中文😀"), &mut buf);
        // len = 4 UTF-16 units
        assert!(String::from_utf16(&buf[..n2]).unwrap().starts_with("4-"));

        // Package name validation.
        assert!(is_valid_package_name_u16(&u16s("com.suixing.agent_1")));
        assert!(!is_valid_package_name_u16(&u16s("")));
        assert!(!is_valid_package_name_u16(&u16s("com.bad;rm -rf /")));
        assert!(!is_valid_package_name_u16(&u16s("com.bad-name")));
    }
}
