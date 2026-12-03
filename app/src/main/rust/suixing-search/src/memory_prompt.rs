//! Exact Java UTF-16 key ordering and take(400), over one immutable memory snapshot.

use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer};
use std::cmp::Ordering;
use std::collections::BinaryHeap;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use std::slice;

const MAGIC: u32 = 0x3150_5853;
const MAGIC_CONTEXT: u32 = 0x3250_5853;
const COMPATIBILITY: i32 = 4;
const MAX_REQUEST: usize = 4 * 1024 * 1024;
const MAX_RESPONSE: usize = 4 * 1024 * 1024;
const MAX_ENTRIES: usize = 65_536;
const TAKE_ENTRIES: usize = 40;
const TAKE_VALUE_UNITS: usize = 400;

/// # Safety
/// Request bytes remain readable and output remains writable/aligned throughout this pure call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_memory_prompt(
    request: *const u8,
    len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if output.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    // SAFETY: JNI retains the writable output until this synchronous call exits.
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        })
    };
    if request.is_null() || !(8..=MAX_REQUEST).contains(&len) {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: JNI owns these request bytes for this complete synchronous computation.
        let bytes = unsafe { slice::from_raw_parts(request, len) };
        let result = format(bytes)?.into_boxed_slice();
        let len = result.len();
        let data = Box::into_raw(result) as *mut u8;
        // SAFETY: output remains writable; JNI returns the exact pointer/length to sx_search_free.
        unsafe { output.write(SearchBuffer { data, len }) };
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

struct Input<'a> {
    bytes: &'a [u8],
    at: usize,
}
impl<'a> Input<'a> {
    fn integer(&mut self) -> Result<u32, i32> {
        let end = self.at.checked_add(4).ok_or(STATUS_REQUEST_ERROR)?;
        let value = self.bytes.get(self.at..end).ok_or(STATUS_REQUEST_ERROR)?;
        self.at = end;
        Ok(u32::from_le_bytes([value[0], value[1], value[2], value[3]]))
    }
    fn utf16(&mut self) -> Result<&'a [u8], i32> {
        let units = self.integer()? as usize;
        let end = units
            .checked_mul(2)
            .and_then(|len| self.at.checked_add(len))
            .ok_or(STATUS_REQUEST_ERROR)?;
        let value = self.bytes.get(self.at..end).ok_or(STATUS_REQUEST_ERROR)?;
        self.at = end;
        Ok(value)
    }
}

#[derive(Clone, Copy)]
struct Entry<'a> {
    key: &'a [u8],
    value: &'a [u8],
    ordinal: usize,
}
fn compare_utf16(left: &[u8], right: &[u8]) -> Ordering {
    // Byte lexicographic ordering of UTF16LE is incorrect; compare unsigned Java Char values.
    left.chunks_exact(2)
        .map(|unit| u16::from_le_bytes([unit[0], unit[1]]))
        .cmp(
            right
                .chunks_exact(2)
                .map(|unit| u16::from_le_bytes([unit[0], unit[1]])),
        )
}
impl Ord for Entry<'_> {
    fn cmp(&self, other: &Self) -> Ordering {
        compare_utf16(self.key, other.key).then(self.ordinal.cmp(&other.ordinal))
    }
}
impl PartialOrd for Entry<'_> {
    fn partial_cmp(&self, other: &Self) -> Option<Ordering> {
        Some(self.cmp(other))
    }
}
impl PartialEq for Entry<'_> {
    fn eq(&self, other: &Self) -> bool {
        self.ordinal == other.ordinal && self.key == other.key
    }
}
impl Eq for Entry<'_> {}

fn select_chosen<'a>(input: &mut Input<'a>, count: usize) -> Result<Vec<Entry<'a>>, i32> {
    if count > MAX_ENTRIES {
        return Err(COMPATIBILITY);
    }
    // Selection retains forty borrowed entries; the source map and all values stay Kotlin-owned.
    let mut chosen: BinaryHeap<Entry<'_>> = BinaryHeap::with_capacity(TAKE_ENTRIES);
    for ordinal in 0..count {
        let entry = Entry {
            key: input.utf16()?,
            value: input.utf16()?,
            ordinal,
        };
        if chosen.len() < TAKE_ENTRIES {
            chosen.push(entry);
        } else if let Some(mut greatest) = chosen.peek_mut()
            && entry < *greatest
        {
            *greatest = entry;
        }
    }
    Ok(chosen.into_sorted_vec())
}

fn memory_body_bytes<'a>(chosen: &[Entry<'a>]) -> Result<usize, i32> {
    let mut total = 0usize;
    for (index, entry) in chosen.iter().enumerate() {
        let value_len = entry.value.len().min(TAKE_VALUE_UNITS * 2);
        let added = entry
            .key
            .len()
            .checked_add(value_len)
            .and_then(|size| size.checked_add(if index == 0 { 8 } else { 10 }))
            .ok_or(COMPATIBILITY)?;
        total = total.checked_add(added).ok_or(COMPATIBILITY)?;
        if total > MAX_RESPONSE {
            return Err(COMPATIBILITY);
        }
    }
    Ok(total)
}

fn append_memory_body<'a>(response: &mut Vec<u8>, chosen: &[Entry<'a>]) {
    const LF: [u8; 2] = [b'\n', 0];
    const DASH_SPACE: [u8; 4] = [b'-', 0, b' ', 0];
    const COLON_SPACE: [u8; 4] = [b':', 0, b' ', 0];
    for (index, entry) in chosen.iter().enumerate() {
        let value = &entry.value[..entry.value.len().min(TAKE_VALUE_UNITS * 2)];
        if index > 0 {
            response.extend_from_slice(&LF);
        }
        response.extend_from_slice(&DASH_SPACE);
        response.extend_from_slice(entry.key);
        response.extend_from_slice(&COLON_SPACE);
        response.extend_from_slice(value);
    }
}

fn format(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    let mut input = Input { bytes, at: 0 };
    if input.integer()? != MAGIC {
        return Err(STATUS_REQUEST_ERROR);
    }
    let count = input.integer()? as usize;
    let chosen = select_chosen(&mut input, count)?;
    if input.at != bytes.len() {
        return Err(STATUS_REQUEST_ERROR);
    }
    let body_size = memory_body_bytes(&chosen)?;
    let total_size = 8usize.checked_add(body_size).ok_or(COMPATIBILITY)?;
    if total_size > MAX_RESPONSE {
        return Err(COMPATIBILITY);
    }
    let mut response = Vec::with_capacity(total_size);
    response.extend_from_slice(&[0u8; 8]);
    append_memory_body(&mut response, &chosen);
    let units = (response.len() - 8) / 2;
    response[0..4].copy_from_slice(&MAGIC.to_le_bytes());
    response[4..8].copy_from_slice(&(units as u32).to_le_bytes());
    Ok(response)
}

#[inline]
fn is_kotlin_ws_u16le(lo: u8, hi: u8) -> bool {
    let unit = u16::from_le_bytes([lo, hi]);
    if unit < 0x80 {
        return matches!(unit, 0x0009..=0x000d | 0x001c..=0x0020);
    }
    matches!(
        unit,
        0x00a0 | 0x1680 | 0x2000..=0x200a | 0x2028 | 0x2029 | 0x202f | 0x205f | 0x3000
    )
}

fn trim_utf16le(mut bytes: &[u8]) -> &[u8] {
    while bytes.len() >= 2 && is_kotlin_ws_u16le(bytes[0], bytes[1]) {
        bytes = &bytes[2..];
    }
    while bytes.len() >= 2 && is_kotlin_ws_u16le(bytes[bytes.len() - 2], bytes[bytes.len() - 1]) {
        bytes = &bytes[..bytes.len() - 2];
    }
    bytes
}

fn push_str_u16le(out: &mut Vec<u8>, text: &str) {
    for unit in text.encode_utf16() {
        out.extend_from_slice(&unit.to_le_bytes());
    }
}

fn format_injected_user_context(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    const PROFILE_HEADER: &str = "\n\n## 关于用户（画像）\n";
    const MEMORY_HEADER: &str = "\n\n## 你记得的事\n";

    let mut input = Input { bytes, at: 0 };
    if input.integer()? != MAGIC_CONTEXT {
        return Err(STATUS_REQUEST_ERROR);
    }
    let flags = input.integer()?;
    if flags > 3 {
        return Err(STATUS_REQUEST_ERROR);
    }
    let inject_profile = (flags & 1) != 0;
    let inject_memory = (flags & 2) != 0;
    let raw_profile = input.utf16()?;
    let memory_count = input.integer()? as usize;
    let chosen = if inject_memory {
        select_chosen(&mut input, memory_count)?
    } else {
        for _ in 0..memory_count {
            let _ = input.utf16()?;
            let _ = input.utf16()?;
        }
        Vec::new()
    };
    if input.at != bytes.len() {
        return Err(STATUS_REQUEST_ERROR);
    }

    let about = if inject_profile {
        trim_utf16le(raw_profile)
    } else {
        &[]
    };
    let mut total_size = 8usize;
    if !about.is_empty() {
        let header_bytes = PROFILE_HEADER.encode_utf16().count() * 2;
        total_size = total_size
            .checked_add(header_bytes + about.len())
            .ok_or(COMPATIBILITY)?;
    }
    if !chosen.is_empty() {
        let header_bytes = MEMORY_HEADER.encode_utf16().count() * 2;
        let body_bytes = memory_body_bytes(&chosen)?;
        total_size = total_size
            .checked_add(header_bytes + body_bytes)
            .ok_or(COMPATIBILITY)?;
    }
    if total_size > MAX_RESPONSE {
        return Err(COMPATIBILITY);
    }
    let mut response = Vec::with_capacity(total_size);
    response.extend_from_slice(&[0u8; 8]);
    if !about.is_empty() {
        push_str_u16le(&mut response, PROFILE_HEADER);
        response.extend_from_slice(about);
    }
    if !chosen.is_empty() {
        push_str_u16le(&mut response, MEMORY_HEADER);
        append_memory_body(&mut response, &chosen);
    }
    let units = (response.len() - 8) / 2;
    response[0..4].copy_from_slice(&MAGIC_CONTEXT.to_le_bytes());
    response[4..8].copy_from_slice(&(units as u32).to_le_bytes());
    Ok(response)
}

/// # Safety
/// Request bytes remain readable and output remains writable/aligned throughout this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_injected_user_context(
    request: *const u8,
    len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if output.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        })
    };
    if request.is_null() || !(16..=MAX_REQUEST).contains(&len) {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let bytes = unsafe { slice::from_raw_parts(request, len) };
        let result = format_injected_user_context(bytes)?.into_boxed_slice();
        let len = result.len();
        let data = Box::into_raw(result) as *mut u8;
        unsafe { output.write(SearchBuffer { data, len }) };
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn push_utf16(out: &mut Vec<u8>, s: &str) {
        let units: Vec<u16> = s.encode_utf16().collect();
        out.extend_from_slice(&(units.len() as u32).to_le_bytes());
        for u in units {
            out.extend_from_slice(&u.to_le_bytes());
        }
    }

    #[test]
    fn selects_top_40_by_unsigned_utf16_order_and_truncates_values() {
        let mut req = Vec::new();
        req.extend_from_slice(&MAGIC.to_le_bytes());
        req.extend_from_slice(&45u32.to_le_bytes());
        let long_val = "v".repeat(450);
        for i in (0..45).rev() {
            let key = if i == 44 {
                "\u{ffff}_last".to_string()
            } else {
                format!("k_{i:02}")
            };
            push_utf16(&mut req, &key);
            push_utf16(&mut req, &long_val);
        }
        let wire = format(&req).unwrap();
        assert_eq!(u32::from_le_bytes(wire[0..4].try_into().unwrap()), MAGIC);
        let units = u32::from_le_bytes(wire[4..8].try_into().unwrap()) as usize;
        assert_eq!(wire.len(), 8 + units * 2);
        let decoded: Vec<u16> = wire[8..]
            .chunks_exact(2)
            .map(|c| u16::from_le_bytes([c[0], c[1]]))
            .collect();
        let text = String::from_utf16(&decoded).unwrap();
        let lines: Vec<&str> = text.lines().collect();
        assert_eq!(lines.len(), 40);
        assert!(lines[0].starts_with("- k_00: v"));
        assert!(lines[39].starts_with("- k_39: v"));
        assert!(!text.contains("\u{ffff}_last"));
        assert_eq!(lines[0].len(), "- k_00: ".len() + 400);
    }

    #[test]
    fn injected_user_context_matches_kotlin_section_trim_and_switches() {
        let mut req = Vec::new();
        req.extend_from_slice(&MAGIC_CONTEXT.to_le_bytes());
        req.extend_from_slice(&3u32.to_le_bytes()); // profile + memory
        push_utf16(&mut req, "  \u{3000}PROFILE\t ");
        req.extend_from_slice(&2u32.to_le_bytes());
        push_utf16(&mut req, "b");
        push_utf16(&mut req, "two");
        push_utf16(&mut req, "a");
        push_utf16(&mut req, "one");

        let wire = format_injected_user_context(&req).unwrap();
        assert_eq!(
            u32::from_le_bytes(wire[0..4].try_into().unwrap()),
            MAGIC_CONTEXT
        );
        let decoded: Vec<u16> = wire[8..]
            .chunks_exact(2)
            .map(|c| u16::from_le_bytes([c[0], c[1]]))
            .collect();
        assert_eq!(
            String::from_utf16(&decoded).unwrap(),
            "\n\n## 关于用户（画像）\nPROFILE\n\n## 你记得的事\n- a: one\n- b: two"
        );

        // Non-breaking space \u00A0 IS trimmed by Kotlin String.trim() / Char.isWhitespace().
        let mut nbsp_req = Vec::new();
        nbsp_req.extend_from_slice(&MAGIC_CONTEXT.to_le_bytes());
        nbsp_req.extend_from_slice(&1u32.to_le_bytes()); // profile only
        push_utf16(&mut nbsp_req, "\u{00a0}");
        nbsp_req.extend_from_slice(&0u32.to_le_bytes());
        let nbsp_wire = format_injected_user_context(&nbsp_req).unwrap();
        assert_eq!(u32::from_le_bytes(nbsp_wire[4..8].try_into().unwrap()), 0);
    }
}
