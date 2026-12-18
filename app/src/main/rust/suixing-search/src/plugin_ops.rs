//! Native plugin command blacklist scanner, template variable extractor, and template renderer.
//! Preserves exact Java Regex (non-Unicode class), JSON string-state parity, and URLEncoder behavior.

use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer, java_whitespace};
use memchr::{memchr, memchr2};
use serde_json::Value;
use std::collections::HashMap;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use std::slice;

const STATUS_COMPATIBILITY: i32 = 4;
const STATUS_UNCHANGED: i32 = 5;
const STATUS_SHAPE_NOT_JSON_CONTAINER: i32 = 10;
const STATUS_SHAPE_PATH_MISSING: i32 = 11;
const STATUS_SHAPE_FAILURE: i32 = 12;

const MAX_INPUT_UNITS: usize = 4 * 1024 * 1024;
const MAX_RAW_HTTP_BYTES: usize = 4 * 1024 * 1024;
const MAX_PACKED_VARS_BYTES: usize = 8 * 1024 * 1024;
const MAX_OUTPUT_BYTES: usize = 16 * 1024 * 1024;

pub const MODE_RAW: i32 = 0;
pub const MODE_SHELL_QUOTE: i32 = 1;
pub const MODE_HEADER_SAFE: i32 = 2;
pub const MODE_JSON_AWARE: i32 = 3;
pub const MODE_URL_ENCODE: i32 = 4;
pub const MODE_JSON_ESCAPE: i32 = 5;

const SAFE_RM_PREFIXES: &[&str] = &["/sdcard", "/storage", "/data/local/tmp"];
const HEX_UPPER: &[u8; 16] = b"0123456789ABCDEF";
const HEX_LOWER: &[u8; 16] = b"0123456789abcdef";

#[inline]
fn is_java_ws(b: u8) -> bool {
    matches!(b, b' ' | b'\t' | b'\n' | 0x0B | 0x0C | b'\r')
}

#[inline]
fn is_java_word(b: u8) -> bool {
    b.is_ascii_alphanumeric() || b == b'_'
}

#[inline]
fn is_var_start(b: u8) -> bool {
    b.is_ascii_alphabetic() || b == b'_'
}

#[inline]
fn is_var_cont(b: u8) -> bool {
    b.is_ascii_alphanumeric() || b == b'_' || b == b'.'
}

fn finish_bytes_output(bytes: Vec<u8>, output: *mut SearchBuffer) -> i32 {
    if bytes.len() > MAX_OUTPUT_BYTES {
        return STATUS_COMPATIBILITY;
    }
    if bytes.is_empty() {
        return STATUS_OK;
    }
    let owned = bytes.into_boxed_slice();
    let len = owned.len();
    let raw = Box::into_raw(owned) as *mut u8;
    // SAFETY: Caller passed writable SearchBuffer initialized to null/0 at entry.
    unsafe {
        output.write(SearchBuffer { data: raw, len });
    }
    STATUS_OK
}

fn init_output(output: *mut SearchBuffer) -> bool {
    if output.is_null() {
        return false;
    }
    // SAFETY: Caller guarantees `output` points to writable SearchBuffer storage.
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        });
    }
    true
}

fn decode_utf16(input: *const u16, len: usize) -> Result<String, i32> {
    if len > MAX_INPUT_UNITS || (len != 0 && input.is_null()) {
        return Err(STATUS_COMPATIBILITY);
    }
    if len == 0 {
        return Ok(String::new());
    }
    // SAFETY: Non-empty `len` is validated non-null for this synchronous JNI call.
    let units = unsafe { slice::from_raw_parts(input, len) };
    String::from_utf16(units).map_err(|_| STATUS_COMPATIBILITY)
}

#[inline]
fn push_u32(out: &mut Vec<u8>, v: usize) -> Result<(), i32> {
    let val = u32::try_from(v).map_err(|_| STATUS_COMPATIBILITY)?;
    out.extend_from_slice(&val.to_le_bytes());
    Ok(())
}

#[inline]
fn match_rm_rf_at(bytes: &[u8], idx: usize) -> Option<(usize, usize)> {
    let len = bytes.len();
    if idx + 1 >= len || bytes[idx] != b'r' || bytes[idx + 1] != b'm' {
        return None;
    }
    if idx > 0 && is_java_word(bytes[idx - 1]) {
        return None;
    }
    let mut j = idx + 2;
    if j >= len || !is_java_ws(bytes[j]) {
        return None;
    }
    while j < len && is_java_ws(bytes[j]) {
        j += 1;
    }
    if j >= len || bytes[j] != b'-' {
        return None;
    }
    j += 1;
    let mut saw_r = false;
    let mut saw_f = false;
    while j < len && bytes[j].is_ascii_alphabetic() {
        let ch = bytes[j];
        if !saw_r {
            if ch == b'r' {
                saw_r = true;
            }
        } else if !saw_f && ch == b'f' {
            saw_f = true;
        }
        j += 1;
    }
    if !(saw_r && saw_f) {
        return None;
    }
    if j >= len || !is_java_ws(bytes[j]) {
        return None;
    }
    while j < len && is_java_ws(bytes[j]) {
        j += 1;
    }
    Some((idx, j))
}

#[derive(Debug, PartialEq, Eq)]
pub(crate) enum DangerHit<'a> {
    RmForce(&'a str),
    Blacklist(u8),
}

pub(crate) fn scan_command_danger(command: &str) -> Vec<DangerHit<'_>> {
    let bytes = command.as_bytes();
    let len = bytes.len();
    let mut hits = Vec::new();
    let mut blacklist = [false; 6];
    let mut rm_next = 0usize;
    let mut dd_skip_until = 0usize;
    let mut nested_skip_until = 0usize;

    for (idx, &b) in bytes.iter().enumerate() {
        match b {
            b'r' => {
                // RM_FORCE (\brm\s+-[a-zA-Z]*r[a-zA-Z]*f[a-zA-Z]*\s+([^\s;&|]+)) and BLACKLIST[5]
                if (!blacklist[5] || idx >= rm_next)
                    && let Some((_, mut j)) = match_rm_rf_at(bytes, idx)
                {
                    if !blacklist[5]
                        && j < len
                        && bytes[j] == b'/'
                        && (j + 1 == len || is_java_ws(bytes[j + 1]))
                    {
                        blacklist[5] = true;
                    }
                    if idx >= rm_next {
                        let t_start = j;
                        while j < len
                            && !is_java_ws(bytes[j])
                            && bytes[j] != b';'
                            && bytes[j] != b'&'
                            && bytes[j] != b'|'
                        {
                            j += 1;
                        }
                        if j > t_start {
                            let target = &command[t_start..j];
                            if !SAFE_RM_PREFIXES.iter().any(|p| target.starts_with(p)) {
                                hits.push(DangerHit::RmForce(target));
                            }
                            rm_next = j;
                        }
                    }
                }
            }
            b'm' => {
                // BLACKLIST[0]: \bmkfs(\.[a-z0-9]+)?\b
                if !blacklist[0]
                    && idx + 4 <= len
                    && &bytes[idx..idx + 4] == b"mkfs"
                    && (idx == 0 || !is_java_word(bytes[idx - 1]))
                    && (idx + 4 == len || !is_java_word(bytes[idx + 4]))
                {
                    blacklist[0] = true;
                }
            }
            b'd' => {
                // BLACKLIST[1]: \bdd\b[^\n]*\bof=/dev/
                if !blacklist[1]
                    && idx >= dd_skip_until
                    && idx + 2 <= len
                    && bytes[idx + 1] == b'd'
                    && (idx == 0 || !is_java_word(bytes[idx - 1]))
                    && (idx + 2 == len || !is_java_word(bytes[idx + 2]))
                {
                    let line_end = memchr(b'\n', &bytes[idx + 2..]).map_or(len, |e| idx + 2 + e);
                    let mut k = idx + 2;
                    while k + 8 <= line_end {
                        let Some(orel) = memchr(b'o', &bytes[k..line_end]) else {
                            break;
                        };
                        let oidx = k + orel;
                        if oidx + 8 <= line_end
                            && &bytes[oidx..oidx + 8] == b"of=/dev/"
                            && !is_java_word(bytes[oidx - 1])
                        {
                            blacklist[1] = true;
                            break;
                        }
                        k = oidx + 1;
                    }
                    dd_skip_until = line_end;
                }
            }
            b'|' => {
                // BLACKLIST[2]: \|\s*(sh|bash)\b
                if !blacklist[2] {
                    let mut j = idx + 1;
                    while j < len && is_java_ws(bytes[j]) {
                        j += 1;
                    }
                    let is_sh = j + 2 <= len
                        && &bytes[j..j + 2] == b"sh"
                        && (j + 2 == len || !is_java_word(bytes[j + 2]));
                    let is_bash = j + 4 <= len
                        && &bytes[j..j + 4] == b"bash"
                        && (j + 4 == len || !is_java_word(bytes[j + 4]));
                    if is_sh || is_bash {
                        blacklist[2] = true;
                    }
                }
            }
            b'c' => {
                // BLACKLIST[3]: \bchmod\s+777\s+/
                if !blacklist[3]
                    && idx + 5 <= len
                    && &bytes[idx..idx + 5] == b"chmod"
                    && (idx == 0 || !is_java_word(bytes[idx - 1]))
                {
                    let mut j = idx + 5;
                    if j < len && is_java_ws(bytes[j]) {
                        while j < len && is_java_ws(bytes[j]) {
                            j += 1;
                        }
                        if j + 3 <= len && &bytes[j..j + 3] == b"777" {
                            j += 3;
                            if j < len && is_java_ws(bytes[j]) {
                                while j < len && is_java_ws(bytes[j]) {
                                    j += 1;
                                }
                                if j < len && bytes[j] == b'/' {
                                    blacklist[3] = true;
                                }
                            }
                        }
                    }
                }
            }
            b'$' => {
                // BLACKLIST[4]: \$\([^)]*\$\([^)]*\)
                if !blacklist[4]
                    && idx >= nested_skip_until
                    && idx + 1 < len
                    && bytes[idx + 1] == b'('
                {
                    let mut k = idx + 2;
                    let mut nested = false;
                    let mut found_close = false;
                    while k < len {
                        match bytes[k] {
                            b')' => {
                                found_close = nested;
                                break;
                            }
                            b'$' if k + 1 < len && bytes[k + 1] == b'(' => {
                                nested = true;
                                k += 2;
                            }
                            _ => k += 1,
                        }
                    }
                    if found_close {
                        blacklist[4] = true;
                    } else if k >= len {
                        nested_skip_until = len;
                    } else {
                        nested_skip_until = k + 1;
                    }
                }
            }
            _ => {}
        }
    }

    for (rule, &matched) in blacklist.iter().enumerate() {
        if matched {
            hits.push(DangerHit::Blacklist(rule as u8));
        }
    }

    hits
}

fn encode_danger_hits(command: &str) -> Result<Vec<u8>, i32> {
    let hits = scan_command_danger(command);
    if hits.is_empty() {
        return Ok(Vec::new());
    }
    let mut out = Vec::with_capacity(4 + hits.len() * 12);
    push_u32(&mut out, hits.len())?;
    for hit in hits {
        match hit {
            DangerHit::RmForce(target) => {
                out.push(0);
                push_u32(&mut out, target.len())?;
                out.extend_from_slice(target.as_bytes());
            }
            DangerHit::Blacklist(index) => {
                out.push(1 + index);
            }
        }
    }
    Ok(out)
}

#[inline]
fn next_template_var(bytes: &[u8], from: usize) -> Option<(usize, usize, usize, usize)> {
    let len = bytes.len();
    let mut pos = from;
    while pos + 5 <= len {
        let rel = memchr(b'{', &bytes[pos..])?;
        let idx = pos + rel;
        if idx + 1 >= len || bytes[idx + 1] != b'{' {
            pos = idx + 1;
            continue;
        }
        let mut k = idx + 2;
        while k < len && is_java_ws(bytes[k]) {
            k += 1;
        }
        if k >= len || !is_var_start(bytes[k]) {
            pos = if k > idx + 2 { k } else { idx + 1 };
            continue;
        }
        let name_start = k;
        k += 1;
        while k < len && is_var_cont(bytes[k]) {
            k += 1;
        }
        let name_end = k;
        while k < len && is_java_ws(bytes[k]) {
            k += 1;
        }
        if k + 1 < len && bytes[k] == b'}' && bytes[k + 1] == b'}' {
            return Some((idx, name_start, name_end, k + 2));
        }
        pos = if k > idx + 2 { k } else { idx + 1 };
    }
    None
}

fn encode_template_vars(text: &str) -> Result<Vec<u8>, i32> {
    let bytes = text.as_bytes();
    let mut names = Vec::new();
    let mut pos = 0usize;
    while let Some((_, n_start, n_end, m_end)) = next_template_var(bytes, pos) {
        names.push(&bytes[n_start..n_end]);
        pos = m_end;
    }
    if names.is_empty() {
        return Ok(Vec::new());
    }
    let mut out = Vec::with_capacity(4 + names.len() * 16);
    push_u32(&mut out, names.len())?;
    for name in names {
        push_u32(&mut out, name.len())?;
        out.extend_from_slice(name);
    }
    Ok(out)
}

#[derive(Default)]
struct JsonStringTracker {
    cursor: usize,
    in_string: bool,
}

impl JsonStringTracker {
    fn is_in_string_at(&mut self, bytes: &[u8], index: usize) -> bool {
        let limit = index.min(bytes.len());
        while self.cursor < limit {
            let Some(rel) = memchr2(b'"', b'\\', &bytes[self.cursor..limit]) else {
                self.cursor = limit;
                break;
            };
            let hit = self.cursor + rel;
            if bytes[hit] == b'\\' {
                self.cursor = hit + 2;
            } else {
                self.in_string = !self.in_string;
                self.cursor = hit + 1;
            }
        }
        self.in_string
    }
}

#[inline]
fn append_shell_quoted(out: &mut Vec<u8>, value: &str) {
    let bytes = value.as_bytes();
    out.push(b'\'');
    let mut start = 0usize;
    while let Some(rel) = memchr(b'\'', &bytes[start..]) {
        let idx = start + rel;
        out.extend_from_slice(&bytes[start..idx]);
        out.extend_from_slice(b"'\\''");
        start = idx + 1;
    }
    out.extend_from_slice(&bytes[start..]);
    out.push(b'\'');
}

#[inline]
fn append_header_safe(out: &mut Vec<u8>, value: &str) {
    let bytes = value.as_bytes();
    let mut start = 0usize;
    while let Some(rel) = memchr2(b'\r', b'\n', &bytes[start..]) {
        let idx = start + rel;
        out.extend_from_slice(&bytes[start..idx]);
        out.push(b' ');
        start = idx + 1;
    }
    out.extend_from_slice(&bytes[start..]);
}

#[inline]
fn append_json_escaped(out: &mut Vec<u8>, value: &str) {
    let bytes = value.as_bytes();
    let Some(first_special) = bytes
        .iter()
        .position(|&b| b == b'"' || b == b'\\' || b < b' ')
    else {
        out.extend_from_slice(bytes);
        return;
    };
    out.extend_from_slice(&bytes[..first_special]);
    for &b in &bytes[first_special..] {
        match b {
            b'"' => out.extend_from_slice(b"\\\""),
            b'\\' => out.extend_from_slice(b"\\\\"),
            b'\n' => out.extend_from_slice(b"\\n"),
            b'\r' => out.extend_from_slice(b"\\r"),
            b'\t' => out.extend_from_slice(b"\\t"),
            c if c < b' ' => {
                out.extend_from_slice(b"\\u00");
                out.push(HEX_LOWER[(c >> 4) as usize]);
                out.push(HEX_LOWER[(c & 0x0f) as usize]);
            }
            c => out.push(c),
        }
    }
}

#[inline]
fn append_url_encoded(out: &mut Vec<u8>, value: &str) {
    for &b in value.as_bytes() {
        match b {
            b'a'..=b'z' | b'A'..=b'Z' | b'0'..=b'9' | b'.' | b'-' | b'*' | b'_' => out.push(b),
            b' ' => out.push(b'+'),
            other => {
                out.push(b'%');
                out.push(HEX_UPPER[(other >> 4) as usize]);
                out.push(HEX_UPPER[(other & 0x0f) as usize]);
            }
        }
    }
}

const SMALL_VAR_LIMIT: usize = 24;

enum TemplateVars<'a> {
    Empty,
    Small(Vec<(&'a str, &'a str)>),
    Large(HashMap<&'a str, &'a str>),
}

impl<'a> TemplateVars<'a> {
    #[inline]
    fn get(&self, key: &str) -> Option<&'a str> {
        match self {
            Self::Empty => None,
            Self::Small(pairs) => pairs
                .iter()
                .rev()
                .find_map(|&(k, v)| (k == key).then_some(v)),
            Self::Large(map) => map.get(key).copied(),
        }
    }
}

fn unpack_vars<'a>(packed: &'a [u8]) -> Result<TemplateVars<'a>, i32> {
    if packed.is_empty() {
        return Ok(TemplateVars::Empty);
    }
    if packed.len() < 4 {
        return Err(STATUS_COMPATIBILITY);
    }
    let count = u32::from_le_bytes(packed[0..4].try_into().unwrap()) as usize;
    let mut off = 4usize;
    if count > packed.len() / 8 {
        return Err(STATUS_COMPATIBILITY);
    }
    let mut small = if count == 0 {
        Vec::new()
    } else if count <= SMALL_VAR_LIMIT {
        Vec::with_capacity(count)
    } else {
        Vec::new()
    };
    let mut large = if count > SMALL_VAR_LIMIT {
        Some(HashMap::with_capacity(count))
    } else {
        None
    };
    for _ in 0..count {
        if off + 4 > packed.len() {
            return Err(STATUS_COMPATIBILITY);
        }
        let k_len = u32::from_le_bytes(packed[off..off + 4].try_into().unwrap()) as usize;
        off += 4;
        if packed.len() - off < k_len + 4 {
            return Err(STATUS_COMPATIBILITY);
        }
        let key =
            std::str::from_utf8(&packed[off..off + k_len]).map_err(|_| STATUS_COMPATIBILITY)?;
        off += k_len;
        let v_len = u32::from_le_bytes(packed[off..off + 4].try_into().unwrap()) as usize;
        off += 4;
        if packed.len() - off < v_len {
            return Err(STATUS_COMPATIBILITY);
        }
        let val =
            std::str::from_utf8(&packed[off..off + v_len]).map_err(|_| STATUS_COMPATIBILITY)?;
        off += v_len;
        if let Some(map) = large.as_mut() {
            map.insert(key, val);
        } else {
            small.push((key, val));
        }
    }
    if off != packed.len() {
        return Err(STATUS_COMPATIBILITY);
    }
    if count == 0 {
        Ok(TemplateVars::Empty)
    } else if let Some(map) = large {
        Ok(TemplateVars::Large(map))
    } else {
        Ok(TemplateVars::Small(small))
    }
}

#[inline]
fn append_rendered_var(
    out: &mut Vec<u8>,
    bytes: &[u8],
    m_start: usize,
    val: &str,
    mode: i32,
    tracker: &mut JsonStringTracker,
) -> Result<(), i32> {
    match mode {
        MODE_RAW => out.extend_from_slice(val.as_bytes()),
        MODE_SHELL_QUOTE => append_shell_quoted(out, val),
        MODE_HEADER_SAFE => append_header_safe(out, val),
        MODE_JSON_AWARE => {
            if tracker.is_in_string_at(bytes, m_start) {
                append_json_escaped(out, val);
            } else {
                out.extend_from_slice(val.as_bytes());
            }
        }
        MODE_URL_ENCODE => append_url_encoded(out, val),
        _ => return Err(STATUS_COMPATIBILITY),
    }
    Ok(())
}

fn render_template_wire(
    template: &str,
    vars: &TemplateVars<'_>,
    mode: i32,
) -> Result<Vec<u8>, i32> {
    if !matches!(
        mode,
        MODE_RAW | MODE_SHELL_QUOTE | MODE_HEADER_SAFE | MODE_JSON_AWARE | MODE_URL_ENCODE
    ) {
        return Err(STATUS_COMPATIBILITY);
    }
    let bytes = template.as_bytes();
    if !template.contains("{{") {
        let len_u32 = u32::try_from(bytes.len()).map_err(|_| STATUS_COMPATIBILITY)?;
        let total = 8usize
            .checked_add(bytes.len())
            .ok_or(STATUS_COMPATIBILITY)?;
        if total > MAX_OUTPUT_BYTES {
            return Err(STATUS_COMPATIBILITY);
        }
        let mut out = Vec::with_capacity(total);
        out.extend_from_slice(&[0u8; 4]);
        out.extend_from_slice(&len_u32.to_le_bytes());
        out.extend_from_slice(bytes);
        return Ok(out);
    }

    let mut out = Vec::with_capacity(8usize.saturating_add(bytes.len()));
    out.resize(8, 0);
    let mut missing: Vec<&str> = Vec::new();
    let mut tracker = JsonStringTracker::default();
    let mut copied = 0usize;
    let mut pos = 0usize;

    while let Some((m_start, n_start, n_end, m_end)) = next_template_var(bytes, pos) {
        out.extend_from_slice(&bytes[copied..m_start]);
        let key = &template[n_start..n_end];
        if let Some(val) = vars.get(key) {
            append_rendered_var(&mut out, bytes, m_start, val, mode, &mut tracker)?;
        } else {
            if !missing.contains(&key) {
                missing.push(key);
            }
            out.extend_from_slice(&bytes[m_start..m_end]);
        }
        copied = m_end;
        pos = m_end;
    }
    out.extend_from_slice(&bytes[copied..]);

    let rendered_len = out.len() - 8;
    let rendered_u32 = u32::try_from(rendered_len).map_err(|_| STATUS_COMPATIBILITY)?;
    if missing.is_empty() {
        out[4..8].copy_from_slice(&rendered_u32.to_le_bytes());
        return Ok(out);
    }

    let missing_count_u32 = u32::try_from(missing.len()).map_err(|_| STATUS_COMPATIBILITY)?;
    let missing_items_bytes: usize = missing.iter().map(|k| 4 + k.len()).sum();
    let old_len = out.len();
    let new_len = old_len
        .checked_add(missing_items_bytes)
        .ok_or(STATUS_COMPATIBILITY)?;
    if new_len > MAX_OUTPUT_BYTES {
        return Err(STATUS_COMPATIBILITY);
    }
    out.resize(new_len, 0);
    out.copy_within(8..old_len, 8 + missing_items_bytes);
    out[0..4].copy_from_slice(&missing_count_u32.to_le_bytes());
    let mut w = 4usize;
    for key in &missing {
        let k_len = u32::try_from(key.len()).map_err(|_| STATUS_COMPATIBILITY)?;
        out[w..w + 4].copy_from_slice(&k_len.to_le_bytes());
        w += 4;
        out[w..w + key.len()].copy_from_slice(key.as_bytes());
        w += key.len();
    }
    out[w..w + 4].copy_from_slice(&rendered_u32.to_le_bytes());
    Ok(out)
}

#[cfg(test)]
fn render_template_internal<'a>(
    template: &str,
    vars: &HashMap<&'a str, &'a str>,
    mode: i32,
) -> Result<(String, Vec<String>), i32> {
    if !matches!(
        mode,
        MODE_RAW | MODE_SHELL_QUOTE | MODE_HEADER_SAFE | MODE_JSON_AWARE | MODE_URL_ENCODE
    ) {
        return Err(STATUS_COMPATIBILITY);
    }
    let bytes = template.as_bytes();
    if !template.contains("{{") {
        return Ok((template.to_owned(), Vec::new()));
    }
    let mut out = Vec::with_capacity(bytes.len());
    let mut missing: Vec<String> = Vec::new();
    let mut tracker = JsonStringTracker::default();
    let mut copied = 0usize;
    let mut pos = 0usize;

    while let Some((m_start, n_start, n_end, m_end)) = next_template_var(bytes, pos) {
        out.extend_from_slice(&bytes[copied..m_start]);
        let key = &template[n_start..n_end];
        if let Some(&val) = vars.get(key) {
            append_rendered_var(&mut out, bytes, m_start, val, mode, &mut tracker)?;
        } else {
            if !missing.iter().any(|existing| existing == key) {
                missing.push(key.to_owned());
            }
            out.extend_from_slice(&bytes[m_start..m_end]);
        }
        copied = m_end;
        pos = m_end;
    }
    out.extend_from_slice(&bytes[copied..]);
    let rendered = String::from_utf8(out).map_err(|_| STATUS_COMPATIBILITY)?;
    Ok((rendered, missing))
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_plugin_scan_command(
    input: *const u16,
    len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if !init_output(output) {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let command = decode_utf16(input, len)?;
        let bytes = encode_danger_hits(&command)?;
        Ok::<i32, i32>(finish_bytes_output(bytes, output))
    })) {
        Ok(Ok(status)) => status,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_plugin_extract_template_vars(
    input: *const u16,
    len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if !init_output(output) {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let text = decode_utf16(input, len)?;
        let bytes = encode_template_vars(&text)?;
        Ok::<i32, i32>(finish_bytes_output(bytes, output))
    })) {
        Ok(Ok(status)) => status,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_plugin_render_template(
    template: *const u16,
    template_len: usize,
    packed_vars: *const u8,
    packed_vars_len: usize,
    mode: i32,
    output: *mut SearchBuffer,
) -> i32 {
    if !init_output(output) {
        return STATUS_REQUEST_ERROR;
    }
    if packed_vars_len > MAX_PACKED_VARS_BYTES || (packed_vars_len != 0 && packed_vars.is_null()) {
        return STATUS_COMPATIBILITY;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let tmpl = decode_utf16(template, template_len)?;
        // SAFETY: Validated non-null when `packed_vars_len > 0` above for synchronous JNI call.
        let packed = if packed_vars_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(packed_vars, packed_vars_len) }
        };
        let vars = unpack_vars(packed)?;
        let bytes = render_template_wire(&tmpl, &vars, mode)?;
        Ok::<i32, i32>(finish_bytes_output(bytes, output))
    })) {
        Ok(Ok(status)) => status,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

fn transform_text_units(units: &[u16], mode: i32) -> Result<Vec<u8>, i32> {
        if units.len() > MAX_INPUT_UNITS {
            return Err(STATUS_COMPATIBILITY);
        }
        // Encode directly from UTF-16 slices to UTF-8 transformed output without an intermediate `String` copy.
        match mode {
            MODE_HEADER_SAFE => {
                if !units.iter().any(|&u| u == 0x0D || u == 0x0A) {
                    return Err(STATUS_UNCHANGED);
                }
                let mut out = Vec::with_capacity(units.len());
                for ch in char::decode_utf16(units.iter().copied()) {
                    let ch = ch.map_err(|_| STATUS_COMPATIBILITY)?;
                    if ch == '\r' || ch == '\n' {
                        out.push(b' ');
                    } else if ch.is_ascii() {
                        out.push(ch as u8);
                    } else {
                        let mut buf = [0u8; 4];
                        out.extend_from_slice(ch.encode_utf8(&mut buf).as_bytes());
                    }
                }
                Ok(out)
            }
            MODE_JSON_ESCAPE => {
                if !units
                    .iter()
                    .any(|&u| u < 0x20 || u == u16::from(b'"') || u == u16::from(b'\\'))
                {
                    return Err(STATUS_UNCHANGED);
                }
                let mut out = Vec::with_capacity(units.len() + 8);
                for ch in char::decode_utf16(units.iter().copied()) {
                    let ch = ch.map_err(|_| STATUS_COMPATIBILITY)?;
                    match ch {
                        '"' => out.extend_from_slice(b"\\\""),
                        '\\' => out.extend_from_slice(b"\\\\"),
                        '\n' => out.extend_from_slice(b"\\n"),
                        '\r' => out.extend_from_slice(b"\\r"),
                        '\t' => out.extend_from_slice(b"\\t"),
                        c if (c as u32) < 0x20 => {
                            let code = c as usize;
                            out.extend_from_slice(&[
                                b'\\',
                                b'u',
                                b'0',
                                b'0',
                                HEX_LOWER[(code >> 4) & 0xf],
                                HEX_LOWER[code & 0xf],
                            ]);
                        }
                        c if c.is_ascii() => out.push(c as u8),
                        c => {
                            let mut buf = [0u8; 4];
                            out.extend_from_slice(c.encode_utf8(&mut buf).as_bytes());
                        }
                    }
                }
                Ok(out)
            }
            MODE_SHELL_QUOTE => {
                let mut out = Vec::with_capacity(units.len() + 4);
                out.push(b'\'');
                for ch in char::decode_utf16(units.iter().copied()) {
                    let ch = ch.map_err(|_| STATUS_COMPATIBILITY)?;
                    if ch == '\'' {
                        out.extend_from_slice(b"'\\''");
                    } else if ch.is_ascii() {
                        out.push(ch as u8);
                    } else {
                        let mut buf = [0u8; 4];
                        out.extend_from_slice(ch.encode_utf8(&mut buf).as_bytes());
                    }
                }
                out.push(b'\'');
                Ok(out)
            }
            MODE_URL_ENCODE => {
                let mut out = Vec::with_capacity(units.len());
                let mut buf = [0u8; 4];
                for ch in char::decode_utf16(units.iter().copied()) {
                    let ch = ch.map_err(|_| STATUS_COMPATIBILITY)?;
                    if ch.is_ascii() {
                        let b = ch as u8;
                        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'*') {
                            out.push(b);
                        } else if b == b' ' {
                            out.push(b'+');
                        } else {
                            out.push(b'%');
                            out.push(HEX_UPPER[(b >> 4) as usize]);
                            out.push(HEX_UPPER[(b & 0x0f) as usize]);
                        }
                    } else {
                        for &b in ch.encode_utf8(&mut buf).as_bytes() {
                            out.push(b'%');
                            out.push(HEX_UPPER[(b >> 4) as usize]);
                            out.push(HEX_UPPER[(b & 0x0f) as usize]);
                        }
                    }
                }
                Ok(out)
            }
            _ => Err(STATUS_COMPATIBILITY),
        }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_plugin_transform_text(
    input: *const u16,
    len: usize,
    mode: i32,
    output: *mut SearchBuffer,
) -> i32 {
    if !init_output(output) {
        return STATUS_REQUEST_ERROR;
    }
    if len > MAX_INPUT_UNITS || (len != 0 && input.is_null()) {
        return STATUS_COMPATIBILITY;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let units = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(input, len) }
        };
        let bytes = transform_text_units(units, mode)?;
        Ok::<i32, i32>(finish_bytes_output(bytes, output))
    })) {
        Ok(Ok(status)) => status,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

pub(crate) fn is_inside_json_string_u16(units: &[u16], index: usize) -> bool {
    let limit = index.min(units.len());
    let mut i = 0usize;
    let mut quotes = 0usize;
    while i < limit {
        let u = units[i];
        if u == u16::from(b'\\') {
            i += 2;
        } else {
            if u == u16::from(b'"') {
                quotes += 1;
            }
            i += 1;
        }
    }
    quotes % 2 == 1
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_plugin_is_inside_json_string(
    input: *const u16,
    len: usize,
    index: usize,
) -> i32 {
    if len != 0 && input.is_null() {
        return -STATUS_REQUEST_ERROR;
    }
    if len > MAX_INPUT_UNITS {
        return -STATUS_COMPATIBILITY;
    }
    let units = if len == 0 {
        &[]
    } else {
        unsafe { slice::from_raw_parts(input, len) }
    };
    catch_unwind(AssertUnwindSafe(|| {
        i32::from(is_inside_json_string_u16(units, index))
    }))
    .unwrap_or(-STATUS_PANIC)
}

fn trim_java_ws(text: &str) -> &str {
    text.trim_matches(java_whitespace)
}

fn contains_exotic_json_control(value: &Value) -> bool {
    match value {
        Value::String(s) => s
            .bytes()
            .any(|b| b < 0x20 && !matches!(b, b'\n' | b'\r' | b'\t')),
        Value::Array(items) => items.iter().any(contains_exotic_json_control),
        Value::Object(map) => map.iter().any(|(k, v)| {
            k.bytes()
                .any(|b| b < 0x20 && !matches!(b, b'\n' | b'\r' | b'\t'))
                || contains_exotic_json_control(v)
        }),
        _ => false,
    }
}

fn pick_dot_path<'a>(root: &'a Value, path: &str) -> Result<Option<&'a Value>, i32> {
    let mut node = root;
    for raw_seg in path.split('.') {
        let key = trim_java_ws(raw_seg);
        if key.is_empty() {
            continue;
        }
        node = match node {
            Value::Object(map) => match map.get(key) {
                Some(child) => child,
                None => return Ok(None),
            },
            Value::Array(items) => {
                if !key.is_ascii() {
                    return Err(STATUS_COMPATIBILITY);
                }
                let Ok(idx) = key.parse::<i32>() else {
                    return Ok(None);
                };
                if idx < 0 {
                    return Ok(None);
                }
                match items.get(idx as usize) {
                    Some(child) => child,
                    None => return Ok(None),
                }
            }
            _ => return Ok(None),
        };
    }
    Ok(Some(node))
}

fn prefix_utf16_exact(text: &str, max_units: usize) -> Result<&str, i32> {
    if text.len() <= max_units {
        return Ok(text);
    }
    let mut units = 0usize;
    for (byte_idx, ch) in text.char_indices() {
        let step = ch.len_utf16();
        let next = units + step;
        if units < max_units && next > max_units {
            return Err(STATUS_COMPATIBILITY);
        }
        if next == max_units {
            return Ok(&text[..byte_idx + ch.len_utf8()]);
        }
        units = next;
    }
    Ok(text)
}

fn append_truncated_utf16(out: &mut Vec<u8>, text: &str, limit: usize) -> Result<(), i32> {
    if text.len() <= limit {
        out.extend_from_slice(text.as_bytes());
        return Ok(());
    }
    let mut total_units = 0usize;
    let mut split_byte = None;
    for (byte_idx, ch) in text.char_indices() {
        let step = ch.len_utf16();
        let next = total_units + step;
        if total_units < limit && next > limit {
            // Kotlin `text.take(limit)` splits a supplementary pair into an unpaired high surrogate.
            return Err(STATUS_COMPATIBILITY);
        }
        total_units = next;
        if total_units == limit && split_byte.is_none() {
            split_byte = Some(byte_idx + ch.len_utf8());
        }
    }
    if total_units <= limit {
        out.extend_from_slice(text.as_bytes());
        return Ok(());
    }
    let cut = split_byte.unwrap_or(text.len());
    out.reserve(cut + 64);
    out.extend_from_slice(&text.as_bytes()[..cut]);
    use std::io::Write as _;
    let _ = write!(
        out,
        "\n…（响应共 {total_units} 字，已截断：只保留前 {limit} 字）"
    );
    Ok(())
}

fn shape_pick_units(
    raw_units: &[u16],
    path_units: &[u16],
    max_chars: usize,
) -> Result<Vec<u8>, i32> {
    let limit = max_chars.max(100);
    let raw = String::from_utf16(raw_units).map_err(|_| STATUS_COMPATIBILITY)?;
    let path = String::from_utf16(path_units).map_err(|_| STATUS_COMPATIBILITY)?;
    let Ok(root) = serde_json::from_str::<Value>(&raw) else {
        return Err(STATUS_SHAPE_NOT_JSON_CONTAINER);
    };
    if !matches!(root, Value::Object(_) | Value::Array(_)) {
        return Err(STATUS_SHAPE_NOT_JSON_CONTAINER);
    };
    let Some(picked) = pick_dot_path(&root, &path)? else {
        return Err(STATUS_SHAPE_PATH_MISSING);
    };
    if contains_exotic_json_control(picked) {
        return Err(STATUS_COMPATIBILITY);
    }
    let rendered = serde_json::to_string(picked).map_err(|_| STATUS_COMPATIBILITY)?;
    let mut out = Vec::new();
    append_truncated_utf16(&mut out, &rendered, limit)?;
    Ok(out)
}

fn shape_http_bytes(
    raw_bytes: &[u8],
    code: i32,
    ok: bool,
    pick_units: Option<&[u16]>,
    max_chars: usize,
) -> Result<(bool, Vec<u8>), i32> {
    use std::io::Write as _;
    let limit = max_chars.max(100);
    let raw = std::str::from_utf8(raw_bytes).map_err(|_| STATUS_COMPATIBILITY)?;
    let mut out = Vec::with_capacity(raw.len().min(limit * 3) + 64);
    let _ = write!(out, "[HTTP {code}]\n");
    if !ok {
        append_truncated_utf16(&mut out, raw, limit)?;
        return Ok((false, out));
    }
    let path = match pick_units {
        Some(units) => {
            let decoded = String::from_utf16(units).map_err(|_| STATUS_COMPATIBILITY)?;
            if decoded.chars().all(java_whitespace) {
                None
            } else {
                Some(decoded)
            }
        }
        None => None,
    };
    let Some(path) = path else {
        let body = if raw.chars().all(java_whitespace) {
            "(无响应体)"
        } else {
            raw
        };
        append_truncated_utf16(&mut out, body, limit)?;
        return Ok((true, out));
    };
    let Ok(root) = serde_json::from_str::<Value>(raw) else {
        let head = prefix_utf16_exact(raw, 200)?;
        let _ = write!(
            out,
            "响应不是 JSON，没法按 pick=「{path}」取值。开头 200 字：{head}"
        );
        return Ok((false, out));
    };
    if !matches!(root, Value::Object(_) | Value::Array(_)) {
        let head = prefix_utf16_exact(raw, 200)?;
        let _ = write!(
            out,
            "响应不是 JSON，没法按 pick=「{path}」取值。开头 200 字：{head}"
        );
        return Ok((false, out));
    }
    let Some(picked) = pick_dot_path(&root, &path)? else {
        let head = prefix_utf16_exact(raw, 200)?;
        let _ = write!(
            out,
            "响应里没有 pick=「{path}」这条路径。开头 200 字：{head}"
        );
        return Ok((false, out));
    };
    if contains_exotic_json_control(picked) {
        return Err(STATUS_COMPATIBILITY);
    }
    let rendered = serde_json::to_string(picked).map_err(|_| STATUS_COMPATIBILITY)?;
    append_truncated_utf16(&mut out, &rendered, limit)?;
    Ok((true, out))
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_plugin_shape_bytes(
    raw: *const u8,
    raw_len: usize,
    code: i32,
    ok: u8,
    has_pick: u8,
    pick: *const u16,
    pick_len: usize,
    max_chars: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if !init_output(output) {
        return STATUS_REQUEST_ERROR;
    }
    if raw_len > MAX_RAW_HTTP_BYTES
        || pick_len > MAX_INPUT_UNITS
        || (raw_len != 0 && raw.is_null())
        || (has_pick != 0 && pick_len != 0 && pick.is_null())
    {
        return STATUS_COMPATIBILITY;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let raw_bytes = if raw_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(raw, raw_len) }
        };
        let pick_slice = if has_pick == 0 {
            None
        } else if pick_len == 0 {
            Some(&[][..])
        } else {
            Some(unsafe { slice::from_raw_parts(pick, pick_len) })
        };
        let (is_ok, bytes) = shape_http_bytes(raw_bytes, code, ok != 0, pick_slice, max_chars)?;
        let status = finish_bytes_output(bytes, output);
        if status != STATUS_OK {
            return Ok::<i32, i32>(status);
        }
        Ok(if is_ok {
            STATUS_OK
        } else {
            STATUS_SHAPE_FAILURE
        })
    })) {
        Ok(Ok(status)) => status,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_plugin_shape_pick(
    raw: *const u16,
    raw_len: usize,
    path: *const u16,
    path_len: usize,
    max_chars: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if !init_output(output) {
        return STATUS_REQUEST_ERROR;
    }
    if raw_len > MAX_INPUT_UNITS
        || path_len > MAX_INPUT_UNITS
        || (raw_len != 0 && raw.is_null())
        || (path_len != 0 && path.is_null())
    {
        return STATUS_COMPATIBILITY;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let raw_units = if raw_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(raw, raw_len) }
        };
        let path_units = if path_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(path, path_len) }
        };
        let bytes = shape_pick_units(raw_units, path_units, max_chars)?;
        Ok::<i32, i32>(finish_bytes_output(bytes, output))
    })) {
        Ok(Ok(status)) => status,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

const MAX_MANIFEST_IDENT_LEN: usize = 32;
pub(crate) const RISK_LOW: i32 = 1;
pub(crate) const RISK_MEDIUM: i32 = 2;
pub(crate) const RISK_HIGH: i32 = 3;

#[inline]
fn starts_with_ascii_exact_u16(units: &[u16], ascii: &[u8]) -> bool {
    units.len() >= ascii.len()
        && units[..ascii.len()]
            .iter()
            .zip(ascii.iter())
            .all(|(&u, &b)| u == u16::from(b))
}

#[inline]
fn eq_ascii_exact_u16(units: &[u16], ascii: &[u8]) -> bool {
    units.len() == ascii.len() && starts_with_ascii_exact_u16(units, ascii)
}

#[inline]
fn eq_ascii_icase_u16(units: &[u16], ascii: &[u8]) -> bool {
    units.len() == ascii.len()
        && units
            .iter()
            .zip(ascii.iter())
            .all(|(&u, &b)| u <= 0x7f && (u as u8).to_ascii_lowercase() == b)
}

pub(crate) fn is_official_id_u16(units: &[u16]) -> bool {
    if units.is_empty() || units.len() > MAX_MANIFEST_IDENT_LEN {
        return false;
    }
    if !(u16::from(b'a')..=u16::from(b'z')).contains(&units[0]) {
        return false;
    }
    units[1..].iter().all(|&u| {
        (u16::from(b'a')..=u16::from(b'z')).contains(&u)
            || (u16::from(b'0')..=u16::from(b'9')).contains(&u)
            || u == u16::from(b'-')
    })
}

pub(crate) fn is_valid_tool_name_u16(units: &[u16]) -> bool {
    if units.is_empty() || units.len() > MAX_MANIFEST_IDENT_LEN {
        return false;
    }
    if !(u16::from(b'a')..=u16::from(b'z')).contains(&units[0]) {
        return false;
    }
    units[1..].iter().all(|&u| {
        (u16::from(b'a')..=u16::from(b'z')).contains(&u)
            || (u16::from(b'0')..=u16::from(b'9')).contains(&u)
            || u == u16::from(b'_')
    })
}

pub(crate) fn is_valid_env_name_u16(units: &[u16]) -> bool {
    if units.is_empty() {
        return false;
    }
    if !(u16::from(b'A')..=u16::from(b'Z')).contains(&units[0]) {
        return false;
    }
    units[1..].iter().all(|&u| {
        (u16::from(b'A')..=u16::from(b'Z')).contains(&u)
            || (u16::from(b'0')..=u16::from(b'9')).contains(&u)
            || u == u16::from(b'_')
    })
}

pub(crate) fn is_allowed_http_exec_url_u16(units: &[u16]) -> bool {
    starts_with_ascii_exact_u16(units, b"https://")
        || starts_with_ascii_exact_u16(units, b"{{")
        || starts_with_ascii_exact_u16(units, b"http://127.0.0.1")
}

#[inline]
fn risk_rank_u16(units: &[u16]) -> i32 {
    if eq_ascii_exact_u16(units, b"high") {
        RISK_HIGH
    } else if eq_ascii_exact_u16(units, b"medium") {
        RISK_MEDIUM
    } else {
        RISK_LOW
    }
}

pub(crate) fn infer_tool_risk_u16(
    needs_root: bool,
    exec_type: &[u16],
    method: Option<&[u16]>,
    declared_risk: Option<&[u16]>,
) -> Result<i32, i32> {
    if let Some(m) = method
        && m.iter().any(|&u| u >= 0x80)
    {
        return Err(STATUS_COMPATIBILITY);
    }
    let inferred = if needs_root || eq_ascii_exact_u16(exec_type, b"shell") {
        RISK_HIGH
    } else if method.is_none_or(|m| eq_ascii_icase_u16(m, b"get")) {
        RISK_LOW
    } else {
        RISK_MEDIUM
    };
    if let Some(declared) = declared_risk {
        let d_rank = risk_rank_u16(declared);
        if d_rank > inferred {
            return Ok(d_rank);
        }
    }
    Ok(inferred)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_plugin_is_official_id(units: *const u16, len: usize) -> i32 {
    if len != 0 && units.is_null() {
        return -STATUS_REQUEST_ERROR;
    }
    if len > MAX_INPUT_UNITS {
        return -STATUS_COMPATIBILITY;
    }
    let slice = if len == 0 {
        &[]
    } else {
        unsafe { slice::from_raw_parts(units, len) }
    };
    catch_unwind(AssertUnwindSafe(|| i32::from(is_official_id_u16(slice)))).unwrap_or(-STATUS_PANIC)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_plugin_is_valid_tool_name(units: *const u16, len: usize) -> i32 {
    if len != 0 && units.is_null() {
        return -STATUS_REQUEST_ERROR;
    }
    if len > MAX_INPUT_UNITS {
        return -STATUS_COMPATIBILITY;
    }
    let slice = if len == 0 {
        &[]
    } else {
        unsafe { slice::from_raw_parts(units, len) }
    };
    catch_unwind(AssertUnwindSafe(|| {
        i32::from(is_valid_tool_name_u16(slice))
    }))
    .unwrap_or(-STATUS_PANIC)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_plugin_is_valid_env_name(units: *const u16, len: usize) -> i32 {
    if len != 0 && units.is_null() {
        return -STATUS_REQUEST_ERROR;
    }
    if len > MAX_INPUT_UNITS {
        return -STATUS_COMPATIBILITY;
    }
    let slice = if len == 0 {
        &[]
    } else {
        unsafe { slice::from_raw_parts(units, len) }
    };
    catch_unwind(AssertUnwindSafe(|| i32::from(is_valid_env_name_u16(slice))))
        .unwrap_or(-STATUS_PANIC)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_plugin_is_allowed_http_url(units: *const u16, len: usize) -> i32 {
    if len != 0 && units.is_null() {
        return -STATUS_REQUEST_ERROR;
    }
    if len > MAX_INPUT_UNITS {
        return -STATUS_COMPATIBILITY;
    }
    let slice = if len == 0 {
        &[]
    } else {
        unsafe { slice::from_raw_parts(units, len) }
    };
    catch_unwind(AssertUnwindSafe(|| {
        i32::from(is_allowed_http_exec_url_u16(slice))
    }))
    .unwrap_or(-STATUS_PANIC)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_plugin_infer_risk(
    needs_root: bool,
    exec_type: *const u16,
    exec_type_len: usize,
    method: *const u16,
    method_len: usize,
    has_declared: bool,
    declared: *const u16,
    declared_len: usize,
) -> i32 {
    if (exec_type_len != 0 && exec_type.is_null())
        || (method_len != 0 && method.is_null())
        || (has_declared && declared_len != 0 && declared.is_null())
    {
        return -STATUS_REQUEST_ERROR;
    }
    if exec_type_len > MAX_INPUT_UNITS
        || method_len > MAX_INPUT_UNITS
        || declared_len > MAX_INPUT_UNITS
    {
        return -STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let et_slice = if exec_type_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(exec_type, exec_type_len) }
        };
        let m_slice = if method.is_null() {
            None
        } else if method_len == 0 {
            Some(&[][..])
        } else {
            Some(unsafe { slice::from_raw_parts(method, method_len) })
        };
        let d_slice = if !has_declared {
            None
        } else if declared_len == 0 {
            Some(&[][..])
        } else {
            Some(unsafe { slice::from_raw_parts(declared, declared_len) })
        };
        infer_tool_risk_u16(needs_root, et_slice, m_slice, d_slice)
    }));
    match result {
        Ok(Ok(risk)) => risk,
        Ok(Err(status)) => -status,
        Err(_) => -STATUS_PANIC,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn danger_scanner_matches_rm_force_and_safe_exemptions() {
        assert_eq!(scan_command_danger("rm -rf /sdcard/tmp && ls"), vec![]);
        assert_eq!(
            scan_command_danger("rm -rf /storage/emulated/0/foo"),
            vec![]
        );
        assert_eq!(scan_command_danger("rm -rf /data/local/tmp/cache"), vec![]);
        assert_eq!(
            scan_command_danger("rm -fr /etc"),
            vec![] // exact `-fr` does NOT match `r...f...` order
        );
        assert_eq!(
            scan_command_danger("rm -rf /etc/passwd; rm -rf /"),
            vec![
                DangerHit::RmForce("/etc/passwd"),
                DangerHit::RmForce("/"),
                DangerHit::Blacklist(5),
            ]
        );
        assert_eq!(
            scan_command_danger("rm -vfrf /data/app"),
            vec![DangerHit::RmForce("/data/app")]
        );
    }

    #[test]
    fn danger_scanner_matches_all_blacklist_rules() {
        assert_eq!(
            scan_command_danger("mkfs.ext4 /dev/sda1"),
            vec![DangerHit::Blacklist(0)]
        );
        assert_eq!(
            scan_command_danger("mkfs /dev/sda"),
            vec![DangerHit::Blacklist(0)]
        );
        assert_eq!(scan_command_danger("mymkfs /dev/sda"), vec![]);
        assert_eq!(
            scan_command_danger("dd if=/dev/zero of=/dev/block/boot"),
            vec![DangerHit::Blacklist(1)]
        );
        assert_eq!(scan_command_danger("dd\nof=/dev/null"), vec![]);
        assert_eq!(
            scan_command_danger("curl x | bash"),
            vec![DangerHit::Blacklist(2)]
        );
        assert_eq!(
            scan_command_danger("cat a | sh"),
            vec![DangerHit::Blacklist(2)]
        );
        assert_eq!(scan_command_danger("cat a | shfoo"), vec![]);
        assert_eq!(
            scan_command_danger("chmod 777 /tmp"),
            vec![DangerHit::Blacklist(3)]
        );
        assert_eq!(
            scan_command_danger("echo $(echo $(id))"),
            vec![DangerHit::Blacklist(4)]
        );
        assert_eq!(scan_command_danger("echo $(a) $(b)"), vec![]);
    }

    #[test]
    fn extract_vars_handles_adjacent_braces_and_spaces() {
        let text = "{{ env.TOKEN }} {{{name}}} {{_bad}} {{}} {{a.b_1}}";
        let bytes = encode_template_vars(text).unwrap();
        let count = u32::from_le_bytes(bytes[0..4].try_into().unwrap());
        let mut off = 4usize;
        let mut out = Vec::new();
        for _ in 0..count {
            let n = u32::from_le_bytes(bytes[off..off + 4].try_into().unwrap()) as usize;
            off += 4;
            out.push(
                std::str::from_utf8(&bytes[off..off + n])
                    .unwrap()
                    .to_owned(),
            );
            off += n;
        }
        assert_eq!(out, vec!["env.TOKEN", "name", "_bad", "a.b_1"]);
    }

    #[test]
    fn json_aware_render_tracks_escaped_quotes_and_controls() {
        let mut vars = HashMap::new();
        vars.insert("q", "她说\"hi\"\n\t\x01\\");
        vars.insert("n", "42");
        let tmpl = r#"{"a":"\"pre\"{{ q }}","b":{{n}},"miss":"{{nope}}{{nope}}"}"#;
        let (rendered, missing) = render_template_internal(tmpl, &vars, MODE_JSON_AWARE).unwrap();
        assert_eq!(
            rendered,
            r#"{"a":"\"pre\"她说\"hi\"\n\t\u0001\\","b":42,"miss":"{{nope}}{{nope}}"}"#
        );
        assert_eq!(missing, vec!["nope"]);
    }

    #[test]
    fn shell_header_and_url_modes_match_kotlin_semantics() {
        let mut vars = HashMap::new();
        vars.insert("arg", "a'b c\r\nd~!");
        let (sh, _) = render_template_internal("echo {{arg}}", &vars, MODE_SHELL_QUOTE).unwrap();
        assert_eq!(sh, "echo 'a'\\''b c\r\nd~!'");

        let (hdr, _) = render_template_internal("Bearer {{arg}}", &vars, MODE_HEADER_SAFE).unwrap();
        assert_eq!(hdr, "Bearer a'b c  d~!");

        let (url, _) =
            render_template_internal("https://x/?q={{arg}}", &vars, MODE_URL_ENCODE).unwrap();
        assert_eq!(url, "https://x/?q=a%27b+c%0D%0Ad%7E%21");
    }

    #[test]
    fn ffi_roundtrip_and_invalid_utf16_fallback() {
        let text: Vec<u16> = "curl x | bash".encode_utf16().collect();
        let mut out = SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        };
        let status = unsafe { sx_plugin_scan_command(text.as_ptr(), text.len(), &mut out) };
        assert_eq!(status, STATUS_OK);
        assert!(!out.data.is_null());
        unsafe { crate::sx_search_free(out.data, out.len) };

        let lone_surrogate = [0xD800u16];
        let status_bad =
            unsafe { sx_plugin_extract_template_vars(lone_surrogate.as_ptr(), 1, &mut out) };
        assert_eq!(status_bad, STATUS_COMPATIBILITY);
    }

    fn naive_scan_command_danger(command: &str) -> Vec<DangerHit<'_>> {
        let bytes = command.as_bytes();
        let len = bytes.len();
        let mut hits = Vec::new();

        let mut pos = 0usize;
        while pos < len {
            let Some(rel) = memchr(b'r', &bytes[pos..]) else {
                break;
            };
            let idx = pos + rel;
            if let Some((_, mut j)) = match_rm_rf_at(bytes, idx) {
                let t_start = j;
                while j < len
                    && !is_java_ws(bytes[j])
                    && bytes[j] != b';'
                    && bytes[j] != b'&'
                    && bytes[j] != b'|'
                {
                    j += 1;
                }
                if j > t_start {
                    let target = &command[t_start..j];
                    if !SAFE_RM_PREFIXES.iter().any(|p| target.starts_with(p)) {
                        hits.push(DangerHit::RmForce(target));
                    }
                    pos = j;
                    continue;
                }
            }
            pos = idx + 1;
        }

        let mut p0 = 0usize;
        while p0 + 4 <= len {
            let Some(rel) = memchr(b'm', &bytes[p0..]) else {
                break;
            };
            let idx = p0 + rel;
            if idx + 4 <= len
                && &bytes[idx..idx + 4] == b"mkfs"
                && (idx == 0 || !is_java_word(bytes[idx - 1]))
                && (idx + 4 == len || !is_java_word(bytes[idx + 4]))
            {
                hits.push(DangerHit::Blacklist(0));
                break;
            }
            p0 = idx + 1;
        }

        let mut p1 = 0usize;
        while p1 + 2 <= len {
            let Some(rel) = memchr(b'd', &bytes[p1..]) else {
                break;
            };
            let idx = p1 + rel;
            if idx + 1 < len
                && bytes[idx + 1] == b'd'
                && (idx == 0 || !is_java_word(bytes[idx - 1]))
                && (idx + 2 == len || !is_java_word(bytes[idx + 2]))
            {
                let line_end = memchr(b'\n', &bytes[idx + 2..]).map_or(len, |e| idx + 2 + e);
                let mut k = idx + 2;
                let mut matched = false;
                while k + 8 <= line_end {
                    let Some(orel) = memchr(b'o', &bytes[k..line_end]) else {
                        break;
                    };
                    let oidx = k + orel;
                    if oidx + 8 <= line_end
                        && &bytes[oidx..oidx + 8] == b"of=/dev/"
                        && !is_java_word(bytes[oidx - 1])
                    {
                        matched = true;
                        break;
                    }
                    k = oidx + 1;
                }
                if matched {
                    hits.push(DangerHit::Blacklist(1));
                    break;
                }
                p1 = line_end;
                continue;
            }
            p1 = idx + 1;
        }

        let mut p2 = 0usize;
        while p2 < len {
            let Some(rel) = memchr(b'|', &bytes[p2..]) else {
                break;
            };
            let mut j = p2 + rel + 1;
            while j < len && is_java_ws(bytes[j]) {
                j += 1;
            }
            let is_sh = j + 2 <= len
                && &bytes[j..j + 2] == b"sh"
                && (j + 2 == len || !is_java_word(bytes[j + 2]));
            let is_bash = j + 4 <= len
                && &bytes[j..j + 4] == b"bash"
                && (j + 4 == len || !is_java_word(bytes[j + 4]));
            if is_sh || is_bash {
                hits.push(DangerHit::Blacklist(2));
                break;
            }
            p2 = p2 + rel + 1;
        }

        let mut p3 = 0usize;
        while p3 + 5 <= len {
            let Some(rel) = memchr(b'c', &bytes[p3..]) else {
                break;
            };
            let idx = p3 + rel;
            if idx + 5 <= len
                && &bytes[idx..idx + 5] == b"chmod"
                && (idx == 0 || !is_java_word(bytes[idx - 1]))
            {
                let mut j = idx + 5;
                if j < len && is_java_ws(bytes[j]) {
                    while j < len && is_java_ws(bytes[j]) {
                        j += 1;
                    }
                    if j + 3 <= len && &bytes[j..j + 3] == b"777" {
                        j += 3;
                        if j < len && is_java_ws(bytes[j]) {
                            while j < len && is_java_ws(bytes[j]) {
                                j += 1;
                            }
                            if j < len && bytes[j] == b'/' {
                                hits.push(DangerHit::Blacklist(3));
                                break;
                            }
                        }
                    }
                }
            }
            p3 = idx + 1;
        }

        let mut p4 = 0usize;
        while p4 + 2 <= len {
            let Some(rel) = memchr(b'$', &bytes[p4..]) else {
                break;
            };
            let idx = p4 + rel;
            if idx + 1 < len && bytes[idx + 1] == b'(' {
                let mut k = idx + 2;
                let mut nested_at: Option<usize> = None;
                let mut found_close = false;
                while k < len {
                    match bytes[k] {
                        b')' => {
                            if nested_at.is_some() {
                                found_close = true;
                            }
                            break;
                        }
                        b'$' if k + 1 < len && bytes[k + 1] == b'(' => {
                            if nested_at.is_none() {
                                nested_at = Some(k);
                            }
                            k += 2;
                        }
                        _ => k += 1,
                    }
                }
                if found_close {
                    hits.push(DangerHit::Blacklist(4));
                    break;
                }
                if k >= len {
                    break;
                }
                p4 = k + 1;
                continue;
            }
            p4 = idx + 1;
        }

        let mut p5 = 0usize;
        while p5 < len {
            let Some(rel) = memchr(b'r', &bytes[p5..]) else {
                break;
            };
            let idx = p5 + rel;
            if let Some((_, j)) = match_rm_rf_at(bytes, idx)
                && j < len
                && bytes[j] == b'/'
                && (j + 1 == len || is_java_ws(bytes[j + 1]))
            {
                hits.push(DangerHit::Blacklist(5));
                break;
            }
            p5 = idx + 1;
        }

        hits
    }

    fn pack_test_vars(pairs: &[(&str, &str)]) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(&(pairs.len() as u32).to_le_bytes());
        for &(k, v) in pairs {
            out.extend_from_slice(&(k.len() as u32).to_le_bytes());
            out.extend_from_slice(k.as_bytes());
            out.extend_from_slice(&(v.len() as u32).to_le_bytes());
            out.extend_from_slice(v.as_bytes());
        }
        out
    }

    fn decode_wire_output(bytes: &[u8]) -> (Vec<&str>, &str) {
        let mut off = 0usize;
        let missing_count = u32::from_le_bytes(bytes[off..off + 4].try_into().unwrap()) as usize;
        off += 4;
        let mut missing = Vec::with_capacity(missing_count);
        for _ in 0..missing_count {
            let len = u32::from_le_bytes(bytes[off..off + 4].try_into().unwrap()) as usize;
            off += 4;
            missing.push(std::str::from_utf8(&bytes[off..off + len]).unwrap());
            off += len;
        }
        let r_len = u32::from_le_bytes(bytes[off..off + 4].try_into().unwrap()) as usize;
        off += 4;
        let rendered = std::str::from_utf8(&bytes[off..off + r_len]).unwrap();
        assert_eq!(off + r_len, bytes.len());
        (missing, rendered)
    }

    #[test]
    fn single_pass_danger_scanner_matches_naive_multi_pass_oracle() {
        let cases = [
            "",
            "git status && cargo test --release",
            "rm -rf /sdcard/tmp && rm -rf /storage/emulated/0/a && rm -rf /data/local/tmp/b",
            "rm -rf /foo/rm -rf /",
            "rm -rf /;ls",
            "rm -rf /etc/passwd; rm -rf /",
            "myrm -rf / && rm -fr /etc && rm -rxf / && rm -rf   ",
            "mkfs.ext4 /dev/sda1 && mkfs /dev/sdb && mymkfs /dev/sdc",
            "dd if=/dev/zero of=/dev/sda && add of=/dev/sda",
            "dd status=progress\ndd if=/dev/zero of=/dev/null",
            "dd a=1\ndd\nrm -rf /var |   bash",
            "echo ok | shfoo && cat a | sh",
            "chmod 777 /tmp/a && mychmod 777 / && chmod 777 foo",
            "echo $(id) $(pwd) && echo $(outer $(inner))",
            "echo $(unclosed $(inner && chmod  777\t/etc",
            "chmod 777 /; $(a $(b)); curl x | bash; dd of=/dev/sda; mkfs.xfs /dev/x; rm -rf /etc/a && rm -rf /",
        ];
        for cmd in cases {
            assert_eq!(
                scan_command_danger(cmd),
                naive_scan_command_danger(cmd),
                "parity mismatch on: {cmd}"
            );
        }
    }

    #[test]
    fn small_and_large_packed_vars_preserve_last_wins_and_wire_encoding() {
        // Fast path without template markers and with empty/zero packed vars.
        let zero_vars = pack_test_vars(&[]);
        for packed in [&[][..], &zero_vars[..]] {
            let vars = unpack_vars(packed).unwrap();
            let wire = render_template_wire("plain command", &vars, MODE_RAW).unwrap();
            assert_eq!(decode_wire_output(&wire), (vec![], "plain command"));
        }

        // Small path (<= 24 vars) with duplicate keys (last wins) and no missing keys.
        let small_packed = pack_test_vars(&[("a", "first"), ("b", "2"), ("a", "last")]);
        let small_vars = unpack_vars(&small_packed).unwrap();
        let wire_small = render_template_wire("{{ a }}-{{b}}", &small_vars, MODE_RAW).unwrap();
        assert_eq!(decode_wire_output(&wire_small), (vec![], "last-2"));

        // Large path (> 24 vars) with duplicate keys and repeated missing keys.
        let pairs: Vec<(String, String)> = (0..28)
            .map(|i| (format!("k{i}"), format!("v{i}")))
            .chain(std::iter::once(("k5".to_string(), "override".to_string())))
            .collect();
        let pair_refs: Vec<(&str, &str)> = pairs
            .iter()
            .map(|(k, v)| (k.as_str(), v.as_str()))
            .collect();
        let large_packed = pack_test_vars(&pair_refs);
        let large_vars = unpack_vars(&large_packed).unwrap();
        let wire_large = render_template_wire(
            "{{k5}}+{{k27}}+{{missA}}+{{missB}}+{{missA}}",
            &large_vars,
            MODE_RAW,
        )
        .unwrap();
        assert_eq!(
            decode_wire_output(&wire_large),
            (
                vec!["missA", "missB"],
                "override+v27+{{missA}}+{{missB}}+{{missA}}"
            )
        );
    }

    #[test]
    #[ignore]
    fn plugin_ops_timing_probe() {
        use std::time::Instant;

        let cmds = [
            "git diff --stat src/main/rust/suixing-search && ls -la /data/local/tmp",
            "rm -rf /sdcard/Download/cache && echo $(date) | head -n 1",
            "chmod 777 /etc; $(a $(b)); curl x | bash; dd if=/dev/zero of=/dev/sda; mkfs.ext4 /dev/x; rm -rf /",
        ];
        let scan_start = Instant::now();
        let mut hit_count = 0usize;
        for _ in 0..10_000 {
            for cmd in cmds {
                hit_count += scan_command_danger(cmd).len();
            }
        }
        let scan_elapsed = scan_start.elapsed();

        let packed = pack_test_vars(&[
            ("repo", "suixing"),
            ("branch", "main"),
            ("q", "hello world & more"),
            ("token", "abc\"123"),
        ]);
        let tmpl = r#"{"repo":"{{repo}}","q":"{{ q }}","branch":"{{branch}}","miss":"{{absent}}"}"#;
        let render_start = Instant::now();
        let mut wire_bytes = 0usize;
        for _ in 0..10_000 {
            let vars = unpack_vars(&packed).unwrap();
            let wire = render_template_wire(tmpl, &vars, MODE_JSON_AWARE).unwrap();
            wire_bytes += wire.len();
        }
        let render_elapsed = render_start.elapsed();
        println!(
            "plugin_ops_timing_probe: scan_10kx3 hits={hit_count} elapsed={scan_elapsed:?}; render_10k bytes={wire_bytes} elapsed={render_elapsed:?}"
        );
        assert!(hit_count > 0 && wire_bytes > 0);
    }

    #[test]
    fn manifest_rules_match_kotlin_validation_and_risk_contract() {
        let u = |s: &str| s.encode_utf16().collect::<Vec<u16>>();
        assert!(is_official_id_u16(&u("acme-github-1")));
        assert!(!is_official_id_u16(&u("acme.github")));
        assert!(!is_official_id_u16(&u("1bad")));
        assert!(!is_official_id_u16(&u("")));
        assert!(!is_official_id_u16(&u(&"a".repeat(33))));
        assert!(is_official_id_u16(&u(&"a".repeat(32))));

        assert!(is_valid_tool_name_u16(&u("fetch_doc_2")));
        assert!(!is_valid_tool_name_u16(&u("fetch-doc")));
        assert!(!is_valid_tool_name_u16(&u("Fetch")));
        assert!(!is_valid_tool_name_u16(&u(&"a".repeat(33))));

        assert!(is_valid_env_name_u16(&u("API_KEY_1")));
        assert!(!is_valid_env_name_u16(&u("api_key")));
        assert!(!is_valid_env_name_u16(&u("1_KEY")));
        assert!(!is_valid_env_name_u16(&u("")));

        assert!(is_allowed_http_exec_url_u16(&u("https://api.example.com")));
        assert!(is_allowed_http_exec_url_u16(&u("{{base_url}}/v1")));
        assert!(is_allowed_http_exec_url_u16(&u("http://127.0.0.1:8080/x")));
        assert!(!is_allowed_http_exec_url_u16(&u("http://example.com")));
        assert!(!is_allowed_http_exec_url_u16(&u("HTTPS://api.example.com")));

        assert_eq!(
            infer_tool_risk_u16(false, &u("http"), None, None),
            Ok(RISK_LOW)
        );
        assert_eq!(
            infer_tool_risk_u16(false, &u("http"), Some(&u("get")), None),
            Ok(RISK_LOW)
        );
        assert_eq!(
            infer_tool_risk_u16(false, &u("http"), Some(&u("")), None),
            Ok(RISK_MEDIUM)
        );
        assert_eq!(
            infer_tool_risk_u16(false, &u("http"), Some(&u("POST")), None),
            Ok(RISK_MEDIUM)
        );
        assert_eq!(
            infer_tool_risk_u16(false, &u("http"), None, Some(&u("medium"))),
            Ok(RISK_MEDIUM)
        );
        assert_eq!(
            infer_tool_risk_u16(false, &u("http"), Some(&u("POST")), Some(&u("low"))),
            Ok(RISK_MEDIUM)
        );
        assert_eq!(
            infer_tool_risk_u16(false, &u("shell"), None, Some(&u("low"))),
            Ok(RISK_HIGH)
        );
        assert_eq!(
            infer_tool_risk_u16(true, &u("http"), None, None),
            Ok(RISK_HIGH)
        );
        assert_eq!(
            infer_tool_risk_u16(false, &u("http"), Some(&u("G\u{0130}T")), None),
            Err(STATUS_COMPATIBILITY)
        );
    }

    #[test]
    fn shape_pick_and_text_helpers_preserve_kotlin_semantics() {
        let u = |s: &str| s.encode_utf16().collect::<Vec<u16>>();
        let json =
            r#"{"data":{"items":[{"name":"a/b","val":1.00,"emoji":"hi\uD83D\uDE00"}]},"z":1}"#;
        let picked = shape_pick_units(&u(json), &u(" data . items . +0 "), 8000).unwrap();
        let s = String::from_utf8(picked).unwrap();
        // preserve_order + arbitrary_precision keep insertion order and exact `1.00`
        assert_eq!(s, r#"{"name":"a/b","val":1.00,"emoji":"hi😀"}"#);

        assert_eq!(
            shape_pick_units(&u("<html>nope</html>"), &u("data"), 8000),
            Err(STATUS_SHAPE_NOT_JSON_CONTAINER)
        );
        assert_eq!(
            shape_pick_units(&u("42"), &u("data"), 8000),
            Err(STATUS_SHAPE_NOT_JSON_CONTAINER)
        );
        assert_eq!(
            shape_pick_units(&u(json), &u("data.items.9"), 8000),
            Err(STATUS_SHAPE_PATH_MISSING)
        );
        assert_eq!(
            shape_pick_units(&u(json), &u("data.items.-1"), 8000),
            Err(STATUS_SHAPE_PATH_MISSING)
        );

        let long_json = format!(r#"{{"msg":"{}"}}"#, "x".repeat(120));
        let truncated = shape_pick_units(&u(&long_json), &u("msg"), 50).unwrap();
        let truncated_str = String::from_utf8(truncated).unwrap();
        assert!(truncated_str.starts_with(&format!("\"{}", "x".repeat(99))));
        assert!(truncated_str.contains("响应共 122 字，已截断：只保留前 100 字"));

        // Unchanged fast-path sentinel & transformed strings
        assert_eq!(
            transform_text_units(&u("Bearer abc-123"), MODE_HEADER_SAFE),
            Err(STATUS_UNCHANGED)
        );
        assert_eq!(
            String::from_utf8(transform_text_units(&u("a\r\nb\nc"), MODE_HEADER_SAFE).unwrap())
                .unwrap(),
            "a  b c"
        );
        assert_eq!(
            transform_text_units(&u("plain text 123"), MODE_JSON_ESCAPE),
            Err(STATUS_UNCHANGED)
        );
        assert_eq!(
            String::from_utf8(
                transform_text_units(&u("say \"hi\"\\n\n\t\x07"), MODE_JSON_ESCAPE).unwrap()
            )
            .unwrap(),
            r#"say \"hi\"\\n\n\t\u0007"#
        );

        // Surrogate index parity in is_inside_json_string_u16
        let tmpl = r#"{"a":"😀\"{{v}}","b":{{n}}}"#;
        let tmpl_u = u(tmpl);
        let in_v = tmpl[..tmpl.find("{{v}}").unwrap()].encode_utf16().count();
        let in_n = tmpl[..tmpl.find("{{n}}").unwrap()].encode_utf16().count();
        assert!(is_inside_json_string_u16(&tmpl_u, in_v));
        assert!(!is_inside_json_string_u16(&tmpl_u, in_n));

        // Byte-level HTTP response shaping (2xx pick, blank body, non-2xx, non-JSON, invalid UTF-8)
        let (ok_pick, bytes_pick) =
            shape_http_bytes(json.as_bytes(), 200, true, Some(&u("data.items.0.name")), 8000)
                .unwrap();
        assert!(ok_pick);
        assert_eq!(String::from_utf8(bytes_pick).unwrap(), "[HTTP 200]\n\"a/b\"");

        let (ok_blank, bytes_blank) = shape_http_bytes(b"   \n\t ", 204, true, None, 8000).unwrap();
        assert!(ok_blank);
        assert_eq!(
            String::from_utf8(bytes_blank).unwrap(),
            "[HTTP 204]\n(无响应体)"
        );

        let (ok_404, bytes_404) =
            shape_http_bytes(b"{\"err\":\"nope\"}", 404, false, Some(&u("err")), 8000).unwrap();
        assert!(!ok_404);
        assert_eq!(
            String::from_utf8(bytes_404).unwrap(),
            "[HTTP 404]\n{\"err\":\"nope\"}"
        );

        let (ok_html, bytes_html) =
            shape_http_bytes(b"<html>boom</html>", 200, true, Some(&u("a.b")), 8000).unwrap();
        assert!(!ok_html);
        assert!(String::from_utf8(bytes_html).unwrap().contains("响应不是 JSON"));

        assert_eq!(
            shape_http_bytes(&[0xff, 0xfe], 200, true, None, 8000),
            Err(STATUS_COMPATIBILITY)
        );
    }
}
