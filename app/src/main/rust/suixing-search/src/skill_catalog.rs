//! Skill document ranges and prompt catalogue formatting over exact UTF-16.
//! Filesystem discovery, enabled/origin state, install paths and arbitrary Java regex stay Kotlin.

use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer, java_whitespace};
use std::collections::{HashMap, HashSet};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::{ptr, slice};

const MAGIC: u32 = 0x314b_5853;
const MAGIC_URL_ID: u32 = 0x334b_5853;
const STATUS_COMPATIBILITY: i32 = 4;
const MAX_UNITS: usize = 2 * 1024 * 1024;
const MAX_METADATA_BYTES: usize = 8 * 1024 * 1024;
const MAX_OUTPUT_UNITS: usize = 4 * 1024 * 1024;
const MAX_ENTRIES: usize = 4096;
const MAX_SKILLS: usize = 16_384;
const MAX_KEYS: usize = 65_536;

fn emit(output: *mut SearchBuffer, work: impl FnOnce() -> Result<Vec<u8>, i32>) -> i32 {
    let result = catch_unwind(AssertUnwindSafe(|| {
        let owned = work()?.into_boxed_slice();
        let len = owned.len();
        let data = Box::into_raw(owned) as *mut u8;
        // SAFETY: all entry points validate the ABI's writable output before calling emit.
        unsafe { output.write(SearchBuffer { data, len }) };
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

fn initialize(output: *mut SearchBuffer) -> bool {
    if output.is_null() {
        return false;
    }
    // SAFETY: the entry point's caller provides aligned writable output storage.
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        })
    };
    true
}

/// # Safety
/// Nonempty text is aligned readable immutable UTF-16 for length units. Output is writable
/// SearchBuffer storage. Both are retained until this call returns; release with sx_search_free.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_skill_document(
    text: *const u16,
    length: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if !initialize(output) {
        return STATUS_REQUEST_ERROR;
    }
    if length > MAX_UNITS {
        return STATUS_COMPATIBILITY;
    }
    if length > 0 && text.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    emit(output, || {
        // SAFETY: nonempty pointer and bounded length were checked by the ABI contract.
        let text = if length == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(text, length) }
        };
        document(text)
    })
}

/// # Safety
/// The same UTF-16/output ownership contract as sx_skill_document applies.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_skill_one_line(
    text: *const u16,
    length: usize,
    limit: i32,
    output: *mut SearchBuffer,
) -> i32 {
    if !initialize(output) {
        return STATUS_REQUEST_ERROR;
    }
    if length > MAX_UNITS || limit < 0 {
        return STATUS_COMPATIBILITY;
    }
    if length > 0 && text.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    emit(output, || {
        // SAFETY: nonempty pointer and bounded length were checked by the ABI contract.
        let text = if length == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(text, length) }
        };
        utf16_bytes(&one_line(text, limit as usize)?)
    })
}

/// # Safety
/// Request is a bounded immutable readable byte range and output is aligned writable storage.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_skill_catalog(
    request: *const u8,
    length: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if !initialize(output) {
        return STATUS_REQUEST_ERROR;
    }
    if length > MAX_METADATA_BYTES {
        return STATUS_COMPATIBILITY;
    }
    if request.is_null() || length < 20 {
        return STATUS_REQUEST_ERROR;
    }
    emit(output, || {
        // SAFETY: the caller retains this nonempty bounded request throughout the call.
        catalog(unsafe { slice::from_raw_parts(request, length) })
    })
}

#[derive(Clone, Copy)]
struct Range {
    start: usize,
    end: usize,
}

impl Range {
    fn len(self) -> usize {
        self.end - self.start
    }
}

#[inline]
fn whitespace(unit: u16) -> bool {
    if unit < 0x80 {
        return matches!(unit, 0x09..=0x0d | 0x1c..=0x20);
    }
    char::from_u32(u32::from(unit)).is_some_and(java_whitespace)
}

fn trim_start(text: &[u16], mut range: Range, predicate: fn(u16) -> bool) -> Range {
    while range.start < range.end && predicate(text[range.start]) {
        range.start += 1;
    }
    range
}

fn trim_end(text: &[u16], mut range: Range, predicate: fn(u16) -> bool) -> Range {
    while range.start < range.end && predicate(text[range.end - 1]) {
        range.end -= 1;
    }
    range
}

fn trim(text: &[u16], range: Range, predicate: fn(u16) -> bool) -> Range {
    trim_end(text, trim_start(text, range, predicate), predicate)
}

fn body_prefix(unit: u16) -> bool {
    matches!(unit, 0x0a | 0x0d | 0x20 | 0x09)
}
fn quotes(unit: u16) -> bool {
    matches!(unit, 0x22 | 0x27 | 0x20)
}

/// Kotlin lineSequence recognizes CRLF, LF and CR, including a final empty line.
fn line_at(text: &[u16], at: usize, end: usize) -> (Range, usize) {
    let mut stop = at;
    while stop < end && !matches!(text[stop], 0x0a | 0x0d) {
        stop += 1;
    }
    let next = if stop == end {
        end + 1
    } else if text[stop] == 0x0d && stop + 1 < end && text[stop + 1] == 0x0a {
        stop + 2
    } else {
        stop + 1
    };
    (
        Range {
            start: at,
            end: stop,
        },
        next,
    )
}

fn ascii(text: &[u16], range: Range, value: &[u8]) -> bool {
    range.len() == value.len()
        && text[range.start..range.end]
            .iter()
            .zip(value)
            .all(|(&left, &right)| left == u16::from(right))
}

fn document(text: &[u16]) -> Result<Vec<u8>, i32> {
    let full = Range {
        start: 0,
        end: text.len(),
    };
    let beginning = trim_start(text, full, whitespace);
    let mut body = full;
    let mut header = None;
    if text.get(beginning.start..beginning.start + 3) == Some(&[0x2d, 0x2d, 0x2d]) {
        let mut at = beginning.start + 3;
        while at + 4 <= text.len() {
            if text[at..at + 4] == [0x0a, 0x2d, 0x2d, 0x2d] {
                header = Some(trim(
                    text,
                    Range {
                        start: beginning.start + 3,
                        end: at,
                    },
                    whitespace,
                ));
                body = trim_start(
                    text,
                    Range {
                        start: at + 4,
                        end: text.len(),
                    },
                    body_prefix,
                );
                break;
            }
            at += 1;
        }
    }
    if header.is_none() {
        body = trim(text, full, whitespace);
    }
    let mut entries: Vec<(Range, Range)> = Vec::new();
    let mut indices: HashMap<&[u16], usize> = HashMap::new();
    if let Some(header) = header {
        let mut at = header.start;
        while at <= header.end {
            let (line, next) = line_at(text, at, header.end);
            at = next;
            let line = trim(text, line, whitespace);
            if line.len() == 0 || text[line.start] == 0x23 {
                continue;
            }
            let colon = text[line.start..line.end]
                .iter()
                .position(|&unit| unit == 0x3a);
            let Some(colon) = colon.map(|offset| line.start + offset) else {
                continue;
            };
            let key = trim(
                text,
                Range {
                    start: line.start,
                    end: colon,
                },
                whitespace,
            );
            let value = trim(
                text,
                trim(
                    text,
                    Range {
                        start: colon + 1,
                        end: line.end,
                    },
                    whitespace,
                ),
                quotes,
            );
            let key_text = &text[key.start..key.end];
            if let Some(&index) = indices.get(key_text) {
                entries[index].1 = value;
            } else {
                if entries.len() >= MAX_ENTRIES {
                    return Err(STATUS_COMPATIBILITY);
                }
                indices.insert(key_text, entries.len());
                entries.push((key, value));
            }
        }
    }
    let mut name = None;
    let mut description = None;
    for &(key, value) in &entries {
        if trim(text, value, whitespace).len() == 0 {
            continue;
        }
        if ascii(text, key, b"name") {
            name = Some(value);
        }
        if ascii(text, key, b"description") {
            description = Some(value);
        }
    }
    let description = description.unwrap_or_else(|| {
        let mut at = body.start;
        while at <= body.end {
            let (line, next) = line_at(text, at, body.end);
            at = next;
            if trim(text, line, whitespace).len() > 0 {
                return Range {
                    start: line.start,
                    end: line.start + line.len().min(120),
                };
            }
        }
        Range { start: 0, end: 0 }
    });
    let mut output = Vec::with_capacity(32 + entries.len() * 16);
    output.extend_from_slice(&MAGIC.to_le_bytes());
    write_range(&mut output, body);
    if let Some(name) = name {
        write_range(&mut output, name);
    } else {
        output.extend_from_slice(&u32::MAX.to_le_bytes());
        output.extend_from_slice(&0u32.to_le_bytes());
    }
    write_range(&mut output, description);
    output.extend_from_slice(&(entries.len() as u32).to_le_bytes());
    for (key, value) in entries {
        write_range(&mut output, key);
        write_range(&mut output, value);
    }
    Ok(output)
}

fn write_range(output: &mut Vec<u8>, range: Range) {
    output.extend_from_slice(&(range.start as u32).to_le_bytes());
    output.extend_from_slice(&(range.len() as u32).to_le_bytes());
}

fn cleaned(unit: u16) -> u16 {
    if unit <= 0x1f
        || (0x7f..=0x9f).contains(&unit)
        || matches!(unit, 0x200b | 0x200c | 0x200d | 0x2060 | 0xfeff)
    {
        0x20
    } else {
        unit
    }
}

/// This is the common ASCII subset of the platform's \s+ pattern, after cleanup.
/// Platform-sensitive Unicode whitespace selects the complete original Regex path below.
fn regex_whitespace(unit: u16) -> bool {
    matches!(unit, 0x20 | 0x09 | 0x0a | 0x0b | 0x0c | 0x0d)
}

fn one_line(text: &[u16], limit: usize) -> Result<Vec<u16>, i32> {
    let mut flat = Vec::with_capacity(text.len());
    let mut previous_space = false;
    for &unit in text {
        let unit = cleaned(unit);
        // Android/ICU and desktop Regex need not classify Unicode spaces identically.
        // Ordinary non-ASCII text remains native; only sensitive spaces select compatibility.
        if unit > 0x7f && (whitespace(unit) || unit == 0x180e) {
            return Err(STATUS_COMPATIBILITY);
        }
        let space = regex_whitespace(unit);
        if !space || !previous_space {
            flat.push(if space { 0x20 } else { unit });
        }
        previous_space = space;
    }
    let range = trim(
        &flat,
        Range {
            start: 0,
            end: flat.len(),
        },
        whitespace,
    );
    if range.len() <= limit {
        if range.start > 0 {
            flat.copy_within(range.start..range.end, 0);
        }
        flat.truncate(range.len());
        return Ok(flat);
    }
    let clipped = trim_end(
        &flat,
        Range {
            start: range.start,
            end: range.start + limit,
        },
        whitespace,
    );
    let len = clipped.len();
    if clipped.start > 0 {
        flat.copy_within(clipped.start..clipped.end, 0);
    }
    flat.truncate(len);
    flat.push(0x2026);
    Ok(flat)
}

fn utf16_bytes(text: &[u16]) -> Result<Vec<u8>, i32> {
    if text.len() > MAX_OUTPUT_UNITS {
        return Err(STATUS_COMPATIBILITY);
    }
    let mut bytes = Vec::with_capacity(text.len() * 2);
    let mut buf = [0u8; 64];
    for chunk in text.chunks(32) {
        for (i, &unit) in chunk.iter().enumerate() {
            let le = unit.to_le_bytes();
            buf[i * 2] = le[0];
            buf[i * 2 + 1] = le[1];
        }
        bytes.extend_from_slice(&buf[..chunk.len() * 2]);
    }
    Ok(bytes)
}

struct Input<'a> {
    bytes: &'a [u8],
    at: usize,
}
impl<'a> Input<'a> {
    fn take(&mut self, count: usize) -> Result<&'a [u8], i32> {
        let end = self.at.checked_add(count).ok_or(STATUS_REQUEST_ERROR)?;
        let value = self.bytes.get(self.at..end).ok_or(STATUS_REQUEST_ERROR)?;
        self.at = end;
        Ok(value)
    }
    fn u32(&mut self) -> Result<u32, i32> {
        let value = self.take(4)?;
        Ok(u32::from_le_bytes([value[0], value[1], value[2], value[3]]))
    }
    fn index(&mut self, count: usize) -> Result<usize, i32> {
        let index = self.u32()? as usize;
        if index >= count {
            return Err(STATUS_REQUEST_ERROR);
        }
        Ok(index)
    }
}

struct TextOutput(Vec<u16>);
impl TextOutput {
    fn append(&mut self, text: &[u16]) -> Result<(), i32> {
        if self
            .0
            .len()
            .checked_add(text.len())
            .is_none_or(|size| size > MAX_OUTPUT_UNITS)
        {
            return Err(STATUS_COMPATIBILITY);
        }
        self.0.extend_from_slice(text);
        Ok(())
    }
    fn ascii(&mut self, text: &[u8]) -> Result<(), i32> {
        if self
            .0
            .len()
            .checked_add(text.len())
            .is_none_or(|size| size > MAX_OUTPUT_UNITS)
        {
            return Err(STATUS_COMPATIBILITY);
        }
        self.0.extend(text.iter().map(|&unit| u16::from(unit)));
        Ok(())
    }
}

fn summary<'a>(
    keys: &[Vec<u16>],
    cache: &'a mut [Option<Vec<u16>>],
    index: usize,
    limit: usize,
) -> Result<&'a [u16], i32> {
    if cache[index].is_none() {
        cache[index] = Some(one_line(&keys[index], limit)?);
    }
    cache[index].as_deref().ok_or(STATUS_REQUEST_ERROR)
}

fn catalog(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    let mut input = Input { bytes, at: 0 };
    if input.u32()? != MAGIC {
        return Err(STATUS_REQUEST_ERROR);
    }
    let limit = input.u32()? as usize;
    let key_count = input.u32()? as usize;
    let row_count = input.u32()? as usize;
    let preamble = input.u32()? as usize;
    if preamble >= key_count
        || key_count > (bytes.len() - input.at) / 4
        || row_count > (bytes.len() - input.at) / 12
    {
        return Err(STATUS_REQUEST_ERROR);
    }
    if limit > MAX_UNITS || key_count > MAX_KEYS || row_count > MAX_SKILLS {
        return Err(STATUS_COMPATIBILITY);
    }
    let mut keys = Vec::with_capacity(key_count);
    let mut seen = HashSet::new();
    for _ in 0..key_count {
        let length = input.u32()? as usize;
        let raw = input.take(length.checked_mul(2).ok_or(STATUS_REQUEST_ERROR)?)?;
        let key: Vec<u16> = raw
            .chunks_exact(2)
            .map(|unit| u16::from_le_bytes([unit[0], unit[1]]))
            .collect();
        if !seen.insert(raw) {
            return Err(STATUS_REQUEST_ERROR);
        }
        keys.push(key);
    }
    let mut output = TextOutput(Vec::new());
    let mut cache = vec![None; key_count];
    if row_count > 0 {
        output.append(&keys[preamble])?;
    }
    for _ in 0..row_count {
        let id = input.index(key_count)?;
        let name = input.index(key_count)?;
        let description = input.index(key_count)?;
        output.ascii(b"- ")?;
        output.append(summary(&keys, &mut cache, name, limit)?)?;
        output.ascii(b" (id: ")?;
        output.append(&keys[id])?;
        output.ascii(b"): ")?;
        output.append(summary(&keys, &mut cache, description, limit)?)?;
        output.ascii(b"\n")?;
    }
    if input.at != bytes.len() {
        return Err(STATUS_REQUEST_ERROR);
    }
    let range = trim(
        &output.0,
        Range {
            start: 0,
            end: output.0.len(),
        },
        whitespace,
    );
    utf16_bytes(&output.0[range.start..range.end])
}

const MAGIC_PRUNE: u32 = 0x324b_5853;
const MAX_HEADER_UNITS: usize = 32_768;

#[inline]
fn is_java_char_ws(unit: u16) -> bool {
    whitespace(unit)
}

#[inline]
fn trim_java_ws_range(text: &[u16], mut range: Range) -> Range {
    while range.start < range.end && is_java_char_ws(text[range.start]) {
        range.start += 1;
    }
    while range.start < range.end && is_java_char_ws(text[range.end - 1]) {
        range.end -= 1;
    }
    range
}

#[inline]
fn first_non_java_ws(text: &[u16], mut at: usize, end: usize) -> usize {
    while at < end && is_java_char_ws(text[at]) {
        at += 1;
    }
    at
}

pub(crate) fn header_end_offset_u16(text: &[u16], eof: bool) -> (usize, bool) {
    let limit = text.len().min(MAX_HEADER_UNITS);
    let mut cursor = 0usize;
    let mut first = true;
    let mut frontmatter = false;
    let mut header_ended = false;
    let mut broke = false;

    while cursor < limit {
        let line_start = cursor;
        if let Some(rel) = text[cursor..limit].iter().position(|&unit| unit == 0x0a) {
            cursor += rel + 1;
        } else {
            cursor = limit;
            if !eof && limit < MAX_HEADER_UNITS {
                // Current line is still incomplete and buffer has room up to MAX_HEADER_UNITS.
                return (limit, false);
            }
        }
        let line_end = cursor;
        if line_end == line_start {
            break;
        }
        let mut trimmed_end = line_end;
        while trimmed_end > line_start && matches!(text[trimmed_end - 1], 0x0a | 0x0d) {
            trimmed_end -= 1;
        }
        let non_ws = first_non_java_ws(text, line_start, trimmed_end);
        let blank = non_ws >= trimmed_end;
        if first && blank {
            continue;
        }
        if first {
            first = false;
            frontmatter = non_ws + 3 <= trimmed_end
                && text[non_ws] == 0x2d
                && text[non_ws + 1] == 0x2d
                && text[non_ws + 2] == 0x2d;
            if !frontmatter && !blank {
                broke = true;
                break;
            }
        } else if frontmatter && !header_ended {
            if line_start + 3 <= trimmed_end
                && text[line_start] == 0x2d
                && text[line_start + 1] == 0x2d
                && text[line_start + 2] == 0x2d
            {
                header_ended = true;
            }
        } else if !blank {
            broke = true;
            break;
        }
    }

    let complete = broke || eof || limit >= MAX_HEADER_UNITS;
    (cursor, complete)
}

fn first_line_trimmed_u16(text: &[u16]) -> &[u16] {
    let end = text
        .iter()
        .position(|&unit| matches!(unit, 0x0a | 0x0d))
        .unwrap_or(text.len());
    let range = trim_java_ws_range(text, Range { start: 0, end });
    &text[range.start..range.end]
}

fn push_ascii_u16(out: &mut Vec<u16>, bytes: &[u8]) {
    out.extend(bytes.iter().map(|&b| u16::from(b)));
}

pub(crate) fn compose_skill_u16(
    id: &[u16],
    description: &[u16],
    body: &[u16],
) -> Result<Vec<u8>, i32> {
    let id_part = first_line_trimmed_u16(id);
    let desc_part = first_line_trimmed_u16(description);
    let body_range = trim_java_ws_range(
        body,
        Range {
            start: 0,
            end: body.len(),
        },
    );
    let body_part = &body[body_range.start..body_range.end];
    let total_units = 4usize
        .checked_add(6 + id_part.len() + 1)
        .and_then(|n| n.checked_add(13 + desc_part.len() + 1))
        .and_then(|n| n.checked_add(4 + 1))
        .and_then(|n| n.checked_add(body_part.len() + 1))
        .ok_or(STATUS_COMPATIBILITY)?;
    if total_units > MAX_OUTPUT_UNITS {
        return Err(STATUS_COMPATIBILITY);
    }
    let mut units = Vec::with_capacity(total_units);
    push_ascii_u16(&mut units, b"---\nname: ");
    units.extend_from_slice(id_part);
    push_ascii_u16(&mut units, b"\ndescription: ");
    units.extend_from_slice(desc_part);
    push_ascii_u16(&mut units, b"\n---\n\n");
    units.extend_from_slice(body_part);
    units.push(0x0a);
    utf16_bytes(&units)
}

#[inline]
fn eq_ascii_icase(units: &[u16], lower: &[u8]) -> bool {
    units.len() == lower.len()
        && units
            .iter()
            .zip(lower.iter())
            .all(|(&u, &b)| u < 0x80 && (u as u8).to_ascii_lowercase() == b)
}

pub(crate) fn skill_source_of_u16(raw: &[u16]) -> Result<i32, i32> {
    if raw.iter().any(|&u| u >= 0x80) {
        return Err(STATUS_COMPATIBILITY);
    }
    let range = trim_java_ws_range(
        raw,
        Range {
            start: 0,
            end: raw.len(),
        },
    );
    let trimmed = &raw[range.start..range.end];
    Ok(if eq_ascii_icase(trimmed, b"downloaded") {
        1
    } else if eq_ascii_icase(trimmed, b"builtin") {
        2
    } else {
        0
    })
}

fn prune_state_wire(bytes: &[u8]) -> Result<Vec<i32>, i32> {
    let mut input = Input { bytes, at: 0 };
    if input.u32()? != MAGIC_PRUNE {
        return Err(STATUS_REQUEST_ERROR);
    }
    let disabled_count = input.u32()? as usize;
    let origin_count = input.u32()? as usize;
    let live_count = input.u32()? as usize;
    if disabled_count > MAX_KEYS
        || origin_count > MAX_KEYS
        || live_count > MAX_KEYS
        || (disabled_count + origin_count + live_count) > (bytes.len() - input.at) / 4
    {
        return Err(STATUS_COMPATIBILITY);
    }

    let mut disabled = Vec::with_capacity(disabled_count);
    for _ in 0..disabled_count {
        let units = input.u32()? as usize;
        let slice = input.take(units.checked_mul(2).ok_or(STATUS_REQUEST_ERROR)?)?;
        disabled.push(slice);
    }
    let mut origins = Vec::with_capacity(origin_count);
    for _ in 0..origin_count {
        let units = input.u32()? as usize;
        let slice = input.take(units.checked_mul(2).ok_or(STATUS_REQUEST_ERROR)?)?;
        origins.push(slice);
    }
    let mut live_set = HashSet::with_capacity(live_count);
    for _ in 0..live_count {
        let units = input.u32()? as usize;
        let slice = input.take(units.checked_mul(2).ok_or(STATUS_REQUEST_ERROR)?)?;
        live_set.insert(slice);
    }
    if input.at != bytes.len() {
        return Err(STATUS_REQUEST_ERROR);
    }

    let mut out = Vec::with_capacity(2 + disabled_count + origin_count);
    out.push(0);
    out.push(0);
    let mut kept_disabled = 0i32;
    for (idx, slice) in disabled.iter().enumerate() {
        if live_set.contains(slice) {
            out.push(idx as i32);
            kept_disabled += 1;
        }
    }
    let mut kept_origins = 0i32;
    for (idx, slice) in origins.iter().enumerate() {
        if live_set.contains(slice) {
            out.push(idx as i32);
            kept_origins += 1;
        }
    }
    out[0] = kept_disabled;
    out[1] = kept_origins;
    Ok(out)
}

/// # Safety
/// Nonempty `text` stays readable for `length` UTF-16 code units.
/// Returns `((complete as i64) << 32) | (end_offset as i64)` or `-STATUS_*` on error.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_skill_header_end_offset(
    text: *const u16,
    length: usize,
    eof: bool,
) -> i64 {
    if length > 0 && text.is_null() {
        return -i64::from(STATUS_REQUEST_ERROR);
    }
    if length > MAX_UNITS {
        return -i64::from(STATUS_COMPATIBILITY);
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let text = if length == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(text, length) }
        };
        let (end_offset, complete) = header_end_offset_u16(text, eof);
        (i64::from(complete) << 32) | (end_offset as i64)
    })) {
        Ok(packed) => packed,
        Err(_) => -i64::from(STATUS_PANIC),
    }
}

/// # Safety
/// Nonempty UTF-16 slices remain readable; `output` is writable `SearchBuffer`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_skill_compose(
    id: *const u16,
    id_len: usize,
    description: *const u16,
    description_len: usize,
    body: *const u16,
    body_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if !initialize(output) {
        return STATUS_REQUEST_ERROR;
    }
    if id_len > MAX_UNITS || description_len > MAX_UNITS || body_len > MAX_UNITS {
        return STATUS_COMPATIBILITY;
    }
    if (id_len > 0 && id.is_null())
        || (description_len > 0 && description.is_null())
        || (body_len > 0 && body.is_null())
    {
        return STATUS_REQUEST_ERROR;
    }
    emit(output, || {
        let id = if id_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(id, id_len) }
        };
        let description = if description_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(description, description_len) }
        };
        let body = if body_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(body, body_len) }
        };
        compose_skill_u16(id, description, body)
    })
}

/// # Safety
/// Nonempty `raw` stays readable for `length` UTF-16 code units.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_skill_source_of(raw: *const u16, length: usize) -> i32 {
    if length > 0 && raw.is_null() {
        return -STATUS_REQUEST_ERROR;
    }
    if length > MAX_UNITS {
        return -STATUS_COMPATIBILITY;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let raw = if length == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(raw, length) }
        };
        skill_source_of_u16(raw)
    })) {
        Ok(Ok(code)) => code,
        Ok(Err(status)) => -status,
        Err(_) => -STATUS_PANIC,
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn sx_skill_admission_policy(external: bool, source_code: i32) -> i32 {
    if !(0..=2).contains(&source_code) {
        return -STATUS_REQUEST_ERROR;
    }
    if external { (source_code << 1) | 1 } else { 0 }
}

/// # Safety
/// Request bytes stay readable and `output` is writable `SearchBuffer` (encoded LE i32 array).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_skill_prune_state(
    request: *const u8,
    length: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if !initialize(output) {
        return STATUS_REQUEST_ERROR;
    }
    if length > MAX_METADATA_BYTES {
        return STATUS_COMPATIBILITY;
    }
    if request.is_null() || length < 16 {
        return STATUS_REQUEST_ERROR;
    }
    emit(output, || {
        let req = unsafe { slice::from_raw_parts(request, length) };
        let indices = prune_state_wire(req)?;
        let mut bytes = Vec::with_capacity(indices.len() * 4);
        for v in indices {
            bytes.extend_from_slice(&v.to_le_bytes());
        }
        Ok(bytes)
    })
}

#[inline]
fn is_skill_whitespace_u16(unit: u16) -> bool {
    if unit <= 0x20 {
        return unit == 0x20 || (0x09..=0x0d).contains(&unit) || (0x1c..=0x1f).contains(&unit);
    }
    if unit < 0x80 {
        return false;
    }
    char::from_u32(u32::from(unit)).is_some_and(java_whitespace)
}

fn sanitize_skill_id_units(units: &[u16]) -> Result<Vec<u16>, i32> {
    let mut start = 0usize;
    let mut end = units.len();
    while start < end && is_skill_whitespace_u16(units[start]) {
        start += 1;
    }
    while end > start && is_skill_whitespace_u16(units[end - 1]) {
        end -= 1;
    }
    let trimmed = &units[start..end];
    let mut mapped = Vec::with_capacity(trimmed.len().max(5));
    for &u in trimmed {
        if u < 0x80 {
            let b = u as u8;
            if b.is_ascii_alphanumeric() || b == b'-' || b == b'_' || b == b'.' {
                mapped.push(u);
            } else {
                mapped.push(b'-' as u16);
            }
        } else if (0xD800..=0xDFFF).contains(&u) {
            mapped.push(b'-' as u16);
        } else if (0x4E00..=0x9FFF).contains(&u) {
            mapped.push(u);
        } else {
            return Err(STATUS_COMPATIBILITY);
        }
    }
    let mut lo = 0usize;
    let mut hi = mapped.len();
    while lo < hi && matches!(mapped[lo], 0x2E | 0x2D | 0x20) {
        lo += 1;
    }
    while hi > lo && matches!(mapped[hi - 1], 0x2E | 0x2D | 0x20) {
        hi -= 1;
    }
    if lo >= hi {
        mapped.clear();
        mapped.extend_from_slice(&[
            b's' as u16,
            b'k' as u16,
            b'i' as u16,
            b'l' as u16,
            b'l' as u16,
        ]);
        return Ok(mapped);
    }
    if lo > 0 {
        mapped.copy_within(lo..hi, 0);
    }
    mapped.truncate(hi - lo);
    Ok(mapped)
}

fn encode_skill_u16_le(units: &[u16]) -> Result<Vec<u8>, i32> {
    if units.len() > MAX_OUTPUT_UNITS {
        return Err(STATUS_COMPATIBILITY);
    }
    let mut out = Vec::with_capacity(units.len() * 2);
    for &u in units {
        out.extend_from_slice(&u.to_le_bytes());
    }
    Ok(out)
}

#[inline]
fn slice_before_u16(units: &[u16], delim: u16) -> &[u16] {
    match units.iter().position(|&u| u == delim) {
        Some(idx) => &units[..idx],
        None => units,
    }
}

#[inline]
fn slice_before_last_u16(units: &[u16], delim: u16) -> &[u16] {
    match units.iter().rposition(|&u| u == delim) {
        Some(idx) => &units[..idx],
        None => units,
    }
}

#[inline]
fn slice_after_u16_or_empty(units: &[u16], delim: u16) -> &[u16] {
    match units.iter().position(|&u| u == delim) {
        Some(idx) => &units[idx + 1..],
        None => &[],
    }
}

#[inline]
fn slice_after_last_u16(units: &[u16], delim: u16) -> &[u16] {
    match units.iter().rposition(|&u| u == delim) {
        Some(idx) => &units[idx + 1..],
        None => units,
    }
}

fn slice_after_scheme_or_empty(units: &[u16]) -> &[u16] {
    const SCHEME: [u16; 3] = [b':' as u16, b'/' as u16, b'/' as u16];
    if units.len() < 3 {
        return &[];
    }
    for i in 0..=units.len() - 3 {
        if units[i..i + 3] == SCHEME {
            return &units[i + 3..];
        }
    }
    &[]
}

fn is_skill_entry_filename(units: &[u16]) -> Result<bool, i32> {
    const TARGET: &[u8; 8] = b"SKILL.md";
    if units.len() != TARGET.len() {
        return Ok(false);
    }
    for (&u, &t) in units.iter().zip(TARGET.iter()) {
        if u >= 0x80 {
            return Err(STATUS_COMPATIBILITY);
        }
        if !(u as u8).eq_ignore_ascii_case(&t) {
            return Ok(false);
        }
    }
    Ok(true)
}

fn skill_id_from_url_wire(req: &[u8]) -> Result<Vec<u8>, i32> {
    if req.len() < 12 {
        return Err(STATUS_REQUEST_ERROR);
    }
    let mut pos = 0usize;
    let read_u32 = |pos: &mut usize| -> Result<u32, i32> {
        if req.len() - *pos < 4 {
            return Err(STATUS_REQUEST_ERROR);
        }
        let v = u32::from_le_bytes(req[*pos..*pos + 4].try_into().unwrap());
        *pos += 4;
        Ok(v)
    };
    let read_u16_vec = |pos: &mut usize| -> Result<Vec<u16>, i32> {
        let len = read_u32(pos)? as usize;
        let bytes_len = len.checked_mul(2).ok_or(STATUS_REQUEST_ERROR)?;
        if req.len() - *pos < bytes_len {
            return Err(STATUS_REQUEST_ERROR);
        }
        let mut out = Vec::with_capacity(len);
        for chunk in req[*pos..*pos + bytes_len].chunks_exact(2) {
            out.push(u16::from_le_bytes([chunk[0], chunk[1]]));
        }
        *pos += bytes_len;
        Ok(out)
    };

    if read_u32(&mut pos)? != MAGIC_URL_ID {
        return Err(STATUS_REQUEST_ERROR);
    }
    let url = read_u16_vec(&mut pos)?;
    let taken_count = read_u32(&mut pos)? as usize;
    if taken_count > MAX_KEYS {
        return Err(STATUS_COMPATIBILITY);
    }
    let mut taken: HashSet<Vec<u16>> = HashSet::with_capacity(taken_count);
    for _ in 0..taken_count {
        taken.insert(read_u16_vec(&mut pos)?);
    }
    if pos != req.len() {
        return Err(STATUS_REQUEST_ERROR);
    }

    let path = slice_before_u16(slice_before_u16(&url, b'#' as u16), b'?' as u16);
    let after_scheme = slice_after_scheme_or_empty(path);
    let host = slice_before_u16(slice_before_u16(after_scheme, b'/' as u16), b':' as u16);
    let mut rest = slice_after_u16_or_empty(after_scheme, b'/' as u16);
    while rest.last().copied() == Some(b'/' as u16) {
        rest = &rest[..rest.len() - 1];
    }
    let last = slice_after_last_u16(rest, b'/' as u16);
    let last_blank = last.iter().all(|&u| is_skill_whitespace_u16(u));
    let named = if last_blank || is_skill_entry_filename(last)? {
        host
    } else {
        slice_before_last_u16(last, b'.' as u16)
    };
    let base = sanitize_skill_id_units(named)?;
    if !taken.contains(&base) {
        return encode_skill_u16_le(&base);
    }
    let mut candidate = Vec::with_capacity(base.len() + 12);
    let mut suffix = 2u32;
    let mut digits = [0u8; 10];
    loop {
        candidate.clear();
        candidate.extend_from_slice(&base);
        candidate.push(b'-' as u16);
        let mut n = suffix;
        let mut dpos = 10usize;
        while n > 0 {
            dpos -= 1;
            digits[dpos] = b'0' + (n % 10) as u8;
            n /= 10;
        }
        for &b in &digits[dpos..10] {
            candidate.push(u16::from(b));
        }
        if !taken.contains(&candidate) {
            return encode_skill_u16_le(&candidate);
        }
        suffix = suffix.checked_add(1).ok_or(STATUS_COMPATIBILITY)?;
    }
}

/// # Safety
/// Non-empty `id` stays readable for `length` UTF-16 units; `output` is writable `SearchBuffer`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_skill_sanitize_id(
    id: *const u16,
    length: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if !initialize(output) {
        return STATUS_REQUEST_ERROR;
    }
    if length > MAX_UNITS {
        return STATUS_COMPATIBILITY;
    }
    if length > 0 && id.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    emit(output, || {
        let units = if length == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(id, length) }
        };
        let cleaned = sanitize_skill_id_units(units)?;
        encode_skill_u16_le(&cleaned)
    })
}

/// # Safety
/// `request` stays readable for `length` bytes; `output` is writable `SearchBuffer`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_skill_id_from_url(
    request: *const u8,
    length: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if !initialize(output) {
        return STATUS_REQUEST_ERROR;
    }
    if length > MAX_METADATA_BYTES {
        return STATUS_COMPATIBILITY;
    }
    if request.is_null() || length < 12 {
        return STATUS_REQUEST_ERROR;
    }
    emit(output, || {
        let req = unsafe { slice::from_raw_parts(request, length) };
        skill_id_from_url_wire(req)
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn u16s(s: &str) -> Vec<u16> {
        s.encode_utf16().collect()
    }

    fn from_utf16le(bytes: &[u8]) -> String {
        let units: Vec<u16> = bytes
            .chunks_exact(2)
            .map(|c| u16::from_le_bytes([c[0], c[1]]))
            .collect();
        String::from_utf16(&units).unwrap()
    }

    #[test]
    fn skill_header_compose_source_and_state_rules_match_kotlin() {
        let md = u16s("\n  \n---\nname: a\n---\n\nFirst body line\nSecond body line\n");
        let (end, done) = header_end_offset_u16(&md, true);
        assert!(done);
        assert_eq!(
            String::from_utf16_lossy(&md[..end]),
            "\n  \n---\nname: a\n---\n\nFirst body line\n"
        );

        let partial = u16s("---\nname: incomplete");
        assert_eq!(
            header_end_offset_u16(&partial, false),
            (partial.len(), false)
        );
        assert_eq!(header_end_offset_u16(&partial, true), (partial.len(), true));

        let composed = compose_skill_u16(
            &u16s("  my-id \nignored"),
            &u16s(" desc\r\nignored "),
            &u16s("\n  step 1\nstep 2  \n"),
        )
        .unwrap();
        assert_eq!(
            from_utf16le(&composed),
            "---\nname: my-id\ndescription: desc\n---\n\nstep 1\nstep 2\n"
        );

        assert_eq!(skill_source_of_u16(&u16s("  DOWNLOADED ")), Ok(1));
        assert_eq!(skill_source_of_u16(&u16s("builtin")), Ok(2));
        assert_eq!(skill_source_of_u16(&u16s("user")), Ok(0));
        assert_eq!(skill_source_of_u16(&u16s("unknown")), Ok(0));
        assert_eq!(
            skill_source_of_u16(&u16s("user\u{00a0}")),
            Err(STATUS_COMPATIBILITY)
        );

        assert_eq!(sx_skill_admission_policy(true, 1), 3);
        assert_eq!(sx_skill_admission_policy(false, 1), 0);

        let mut req = Vec::new();
        req.extend_from_slice(&MAGIC_PRUNE.to_le_bytes());
        req.extend_from_slice(&2u32.to_le_bytes()); // disabled: gone, live
        req.extend_from_slice(&2u32.to_le_bytes()); // origins: live, gone
        req.extend_from_slice(&1u32.to_le_bytes()); // live: live
        for item in ["gone", "live", "live", "gone", "live"] {
            let bytes = utf16_bytes(&u16s(item)).unwrap();
            req.extend_from_slice(&((bytes.len() / 2) as u32).to_le_bytes());
            req.extend_from_slice(&bytes);
        }
        assert_eq!(prune_state_wire(&req).unwrap(), vec![1, 1, 1, 0]);
    }

    #[test]
    fn skill_sanitize_id_and_url_derivation_match_kotlin() {
        let pack_url = |url: &str, taken: &[&str]| -> Vec<u8> {
            let mut req = Vec::new();
            req.extend_from_slice(&MAGIC_URL_ID.to_le_bytes());
            let u = u16s(url);
            req.extend_from_slice(&(u.len() as u32).to_le_bytes());
            req.extend_from_slice(&encode_skill_u16_le(&u).unwrap());
            req.extend_from_slice(&(taken.len() as u32).to_le_bytes());
            for t in taken {
                let tu = u16s(t);
                req.extend_from_slice(&(tu.len() as u32).to_le_bytes());
                req.extend_from_slice(&encode_skill_u16_le(&tu).unwrap());
            }
            req
        };

        assert_eq!(
            from_utf16le(
                &encode_skill_u16_le(&sanitize_skill_id_units(&u16s("..a/b\\c--")).unwrap())
                    .unwrap()
            ),
            "a-b-c"
        );
        assert_eq!(
            from_utf16le(
                &encode_skill_u16_le(&sanitize_skill_id_units(&u16s("///")).unwrap()).unwrap()
            ),
            "skill"
        );
        assert_eq!(
            from_utf16le(
                &encode_skill_u16_le(&sanitize_skill_id_units(&u16s("  中文/id.. ")).unwrap())
                    .unwrap()
            ),
            "中文-id"
        );
        // Surrogates map to '-', matching Java Character.isLetterOrDigit(char) == false.
        assert_eq!(
            from_utf16le(
                &encode_skill_u16_le(&sanitize_skill_id_units(&u16s("a😀b")).unwrap()).unwrap()
            ),
            "a--b"
        );
        assert_eq!(
            from_utf16le(
                &skill_id_from_url_wire(&pack_url(
                    "https://example.com/skills/daily-checkin.md?v=2#top",
                    &[]
                ))
                .unwrap()
            ),
            "daily-checkin"
        );
        assert_eq!(
            from_utf16le(
                &skill_id_from_url_wire(&pack_url("https://example.com:8443/skills/SKILL.md", &[]))
                    .unwrap()
            ),
            "example.com"
        );
        assert_eq!(
            from_utf16le(
                &skill_id_from_url_wire(&pack_url("https://e.com/a.md", &["a", "a-2"])).unwrap()
            ),
            "a-3"
        );
        assert_eq!(
            from_utf16le(&skill_id_from_url_wire(&pack_url("", &[])).unwrap()),
            "skill"
        );
    }
}
