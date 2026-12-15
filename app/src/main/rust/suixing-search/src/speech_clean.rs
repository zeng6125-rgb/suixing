//! Single-pass multi-stage Markdown cleanup for `Speaker.cleanForSpeech`, preserving exact
//! Java regex precedence over standard LF-normalized UTF-8 strings.

use crate::{
    STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer, Utf16Buffer, java_whitespace,
};
use std::borrow::Cow;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use std::slice;

const COMPATIBILITY: i32 = 4;
const MAX_INPUT_BYTES: usize = 8 * 1024 * 1024;
const MAX_INPUT_UNITS: usize = 4 * 1024 * 1024;
const MAX_OUTPUT_BYTES: usize = 8 * 1024 * 1024;
const MAX_SPEECH_CHARS: usize = 4000;

/// # Safety
/// `input` must point to `len` readable UTF-16 units and `output` must be writable for this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_speech_clean_utf16(
    input: *const u16,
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
        });
    }
    if len > MAX_INPUT_UNITS || (len != 0 && input.is_null()) {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let units = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(input, len) }
        };
        let utf8 = String::from_utf16(units).map_err(|_| COMPATIBILITY)?;
        let cleaned = clean_for_speech_str(&utf8)?;
        if cleaned.is_empty() {
            return Ok(());
        }
        let encoded = if cleaned.is_ascii() {
            let bytes = cleaned.as_bytes();
            let out_len = bytes
                .len()
                .checked_mul(2)
                .filter(|&n| n <= MAX_OUTPUT_BYTES)
                .ok_or(COMPATIBILITY)?;
            let mut out = vec![0u8; out_len];
            for (dst, &b) in out.chunks_exact_mut(2).zip(bytes) {
                dst[0] = b;
            }
            out
        } else {
            let max_possible = cleaned.len().checked_mul(2).ok_or(COMPATIBILITY)?;
            if max_possible <= MAX_OUTPUT_BYTES {
                let mut out = Vec::with_capacity(max_possible);
                for unit in cleaned.encode_utf16() {
                    out.extend_from_slice(&unit.to_le_bytes());
                }
                out
            } else {
                let mut out = Vec::with_capacity(MAX_OUTPUT_BYTES);
                for unit in cleaned.encode_utf16() {
                    if out.len() + 2 > MAX_OUTPUT_BYTES {
                        return Err(COMPATIBILITY);
                    }
                    out.extend_from_slice(&unit.to_le_bytes());
                }
                out
            }
        };
        let owned = encoded.into_boxed_slice();
        let out_len = owned.len();
        let data = Box::into_raw(owned) as *mut u8;
        unsafe { output.write(SearchBuffer { data, len: out_len }) };
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

/// Aligned UTF-16 variant avoiding an extra C++ alignment copy before JNI `NewString`.
///
/// # Safety
/// `input` must point to `len` readable UTF-16 units and `output` must be writable for this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_speech_clean_u16(
    input: *const u16,
    len: usize,
    output: *mut Utf16Buffer,
) -> i32 {
    if output.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    unsafe {
        output.write(Utf16Buffer {
            data: ptr::null_mut(),
            len: 0,
        });
    }
    if len > MAX_INPUT_UNITS || (len != 0 && input.is_null()) {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let units = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(input, len) }
        };
        let utf8 = String::from_utf16(units).map_err(|_| COMPATIBILITY)?;
        let cleaned = clean_for_speech_str(&utf8)?;
        let out_units = crate::web_html::encode_utf16_units(&cleaned, MAX_OUTPUT_BYTES / 2)?;
        if out_units.is_empty() {
            return Ok(());
        }
        let owned = out_units.into_boxed_slice();
        let out_len = owned.len();
        let data = Box::into_raw(owned) as *mut u16;
        unsafe { output.write(Utf16Buffer { data, len: out_len }) };
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

/// # Safety
/// `input_utf8` must stay readable for `len` bytes and `output` writable for this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_speech_clean(
    input_utf8: *const u8,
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
        });
    }
    if len > MAX_INPUT_BYTES || (len != 0 && input_utf8.is_null()) {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let bytes = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(input_utf8, len) }
        };
        let text = std::str::from_utf8(bytes).map_err(|_| STATUS_REQUEST_ERROR)?;
        let cleaned = clean_for_speech_str(text)?;
        let owned = cleaned.into_owned().into_bytes().into_boxed_slice();
        let out_len = owned.len();
        let data = Box::into_raw(owned) as *mut u8;
        unsafe { output.write(SearchBuffer { data, len: out_len }) };
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[inline]
fn is_ascii_ws(b: u8) -> bool {
    matches!(b, b' ' | b'\t' | b'\n')
}

fn check_supported_whitespace(text: &str) -> Result<(), i32> {
    if text.bytes().any(|b| matches!(b, b'\r' | 0x0b | 0x0c)) {
        return Err(COMPATIBILITY);
    }
    if !text.is_ascii() {
        for ch in text.chars() {
            if !ch.is_ascii()
                && (ch.is_whitespace()
                    || java_whitespace(ch)
                    || ch == '\u{0085}'
                    || ch == '\u{180e}'
                    || ch == '\u{2028}'
                    || ch == '\u{2029}')
            {
                return Err(COMPATIBILITY);
            }
        }
    }
    Ok(())
}

/// 1. `Regex("```[\\s\\S]*?```") -> " 代码块省略 "`
fn pass_fenced_code(src: &str, out: &mut String) {
    out.clear();
    let finder = memchr::memmem::Finder::new(b"```");
    let bytes = src.as_bytes();
    let mut at = 0usize;
    while let Some(open_rel) = finder.find(&bytes[at..]) {
        let open = at + open_rel;
        if let Some(close_rel) = finder.find(&bytes[open + 3..]) {
            out.push_str(&src[at..open]);
            out.push_str(" 代码块省略 ");
            at = open + 3 + close_rel + 3;
        } else {
            break;
        }
    }
    out.push_str(&src[at..]);
}

/// 2. `Regex("`([^`]*)`") -> "$1"`
fn pass_inline_code(src: &str, out: &mut String) {
    out.clear();
    let bytes = src.as_bytes();
    let mut at = 0usize;
    while let Some(open_rel) = memchr::memchr(b'`', &bytes[at..]) {
        let open = at + open_rel;
        if let Some(close_rel) = memchr::memchr(b'`', &bytes[open + 1..]) {
            let close = open + 1 + close_rel;
            out.push_str(&src[at..open]);
            out.push_str(&src[open + 1..close]);
            at = close + 1;
        } else {
            break;
        }
    }
    out.push_str(&src[at..]);
}

/// 3. `Regex("!\\[[^\\]]*\\]\\([^)]*\\)") -> " "`
fn pass_images(src: &str, out: &mut String) {
    out.clear();
    let finder = memchr::memmem::Finder::new(b"![");
    let bytes = src.as_bytes();
    let mut at = 0usize;
    let mut search_from = 0usize;
    while let Some(rel) = finder.find(&bytes[search_from..]) {
        let open = search_from + rel;
        let Some(rbr_rel) = memchr::memchr(b']', &bytes[open + 2..]) else {
            break;
        };
        let rbr = open + 2 + rbr_rel;
        if bytes.get(rbr + 1) != Some(&b'(') {
            search_from = rbr + 1;
            continue;
        }
        let Some(rparen_rel) = memchr::memchr(b')', &bytes[rbr + 2..]) else {
            search_from = rbr + 2;
            continue;
        };
        let end = rbr + 2 + rparen_rel + 1;
        out.push_str(&src[at..open]);
        out.push(' ');
        at = end;
        search_from = end;
    }
    out.push_str(&src[at..]);
}

/// 4. `Regex("\\[([^\\]]*)\\]\\([^)]*\\)") -> "$1"`
fn pass_links(src: &str, out: &mut String) {
    out.clear();
    let bytes = src.as_bytes();
    let mut at = 0usize;
    let mut search_from = 0usize;
    while let Some(rel) = memchr::memchr(b'[', &bytes[search_from..]) {
        let open = search_from + rel;
        let Some(rbr_rel) = memchr::memchr(b']', &bytes[open + 1..]) else {
            break;
        };
        let rbr = open + 1 + rbr_rel;
        if bytes.get(rbr + 1) != Some(&b'(') {
            search_from = rbr + 1;
            continue;
        }
        let Some(rparen_rel) = memchr::memchr(b')', &bytes[rbr + 2..]) else {
            search_from = rbr + 2;
            continue;
        };
        let end = rbr + 2 + rparen_rel + 1;
        out.push_str(&src[at..open]);
        out.push_str(&src[open + 1..rbr]);
        at = end;
        search_from = end;
    }
    out.push_str(&src[at..]);
}

#[inline]
fn at_line_start(bytes: &[u8], i: usize) -> bool {
    // Java (?m)^ matches index 0 and right after '\n' except at EOF after trailing '\n'.
    i < bytes.len() && (i == 0 || bytes[i - 1] == b'\n')
}

/// 5. `Regex("(?m)^\\s{0,3}#{1,6}\\s*") -> ""`
fn pass_headings(src: &str, out: &mut String) {
    out.clear();
    let bytes = src.as_bytes();
    let mut copied = 0usize;
    let mut i = 0usize;
    while i < bytes.len() {
        if !at_line_start(bytes, i) {
            i = memchr::memchr(b'\n', &bytes[i..]).map_or(bytes.len(), |rel| i + rel + 1);
            continue;
        }
        let mut ws = 0usize;
        while ws < 3 && i + ws < bytes.len() && is_ascii_ws(bytes[i + ws]) {
            if bytes[i + ws] == b'#' {
                break;
            }
            ws += 1;
        }
        let mut matched_end = None;
        // Greedy \s{0,3}: test k from 3 down to 0 so behavior matches Java NFA cleanly.
        for k in (0..=ws).rev() {
            let p = i + k;
            if p < bytes.len() && bytes[p] == b'#' {
                let mut hashes = 1usize;
                while hashes < 6 && p + hashes < bytes.len() && bytes[p + hashes] == b'#' {
                    hashes += 1;
                }
                let mut tail = p + hashes;
                while tail < bytes.len() && is_ascii_ws(bytes[tail]) {
                    tail += 1;
                }
                matched_end = Some(tail);
                break;
            }
        }
        if let Some(end) = matched_end {
            out.push_str(&src[copied..i]);
            copied = end;
            i = end;
        } else {
            i = memchr::memchr(b'\n', &bytes[i..]).map_or(bytes.len(), |rel| i + rel + 1);
        }
    }
    out.push_str(&src[copied..]);
}

/// 6 & 7 & 12: line-start prefixes with leading `\s*`:
/// - `(?m)^\s*[-*+]\s+` -> ""
/// - `(?m)^\s*\d+\.\s+` -> ""
/// - `(?m)^\s*>\s?` -> ""
fn pass_line_prefix(src: &str, out: &mut String, kind: u8) {
    out.clear();
    let bytes = src.as_bytes();
    let mut copied = 0usize;
    let mut i = 0usize;
    while i < bytes.len() {
        if !at_line_start(bytes, i) {
            i = memchr::memchr(b'\n', &bytes[i..]).map_or(bytes.len(), |rel| i + rel + 1);
            continue;
        }
        let mut p = i;
        while p < bytes.len() && is_ascii_ws(bytes[p]) {
            p += 1;
        }
        let matched_end = match kind {
            0 => {
                if p < bytes.len()
                    && matches!(bytes[p], b'-' | b'*' | b'+')
                    && p + 1 < bytes.len()
                    && is_ascii_ws(bytes[p + 1])
                {
                    let mut q = p + 1;
                    while q < bytes.len() && is_ascii_ws(bytes[q]) {
                        q += 1;
                    }
                    Some(q)
                } else {
                    None
                }
            }
            1 => {
                let mut q = p;
                while q < bytes.len() && bytes[q].is_ascii_digit() {
                    q += 1;
                }
                if q > p
                    && q < bytes.len()
                    && bytes[q] == b'.'
                    && q + 1 < bytes.len()
                    && is_ascii_ws(bytes[q + 1])
                {
                    let mut r = q + 1;
                    while r < bytes.len() && is_ascii_ws(bytes[r]) {
                        r += 1;
                    }
                    Some(r)
                } else {
                    None
                }
            }
            _ => {
                if p < bytes.len() && bytes[p] == b'>' {
                    let mut q = p + 1;
                    if q < bytes.len() && is_ascii_ws(bytes[q]) {
                        q += 1;
                    }
                    Some(q)
                } else {
                    None
                }
            }
        };
        if let Some(end) = matched_end {
            out.push_str(&src[copied..i]);
            copied = end;
            i = end;
        } else {
            i = memchr::memchr(b'\n', &bytes[i..]).map_or(bytes.len(), |rel| i + rel + 1);
        }
    }
    out.push_str(&src[copied..]);
}

/// 8 & 10: paired `**([^*]*)**` / `~~([^~]*)~~`
fn pass_paired_double(src: &str, out: &mut String, marker: u8) {
    out.clear();
    let bytes = src.as_bytes();
    let mut copied = 0usize;
    let mut i = 0usize;
    while i + 3 < bytes.len() {
        let Some(rel) = memchr::memchr(marker, &bytes[i..bytes.len() - 3]) else {
            break;
        };
        let pos = i + rel;
        if bytes[pos + 1] == marker {
            if let Some(close_rel) = memchr::memchr(marker, &bytes[pos + 2..]) {
                let close = pos + 2 + close_rel;
                if bytes.get(close + 1) == Some(&marker) {
                    out.push_str(&src[copied..pos]);
                    out.push_str(&src[pos + 2..close]);
                    copied = close + 2;
                    i = copied;
                    continue;
                }
            } else {
                break;
            }
        }
        i = pos + 1;
    }
    out.push_str(&src[copied..]);
}

/// 9: `(?<!\*)\*([^* \n]+)\*(?!\*)`
fn pass_single_italic(src: &str, out: &mut String) {
    out.clear();
    let bytes = src.as_bytes();
    let mut copied = 0usize;
    let mut i = 0usize;
    while let Some(rel) = memchr::memchr(b'*', &bytes[i..]) {
        let pos = i + rel;
        if pos > 0 && bytes[pos - 1] == b'*' {
            i = pos + 1;
            continue;
        }
        let j = memchr::memchr2(b'*', b'\n', &bytes[pos + 1..])
            .map_or(bytes.len(), |end_rel| pos + 1 + end_rel);
        if j > pos + 1 && j < bytes.len() && bytes[j] == b'*' && bytes.get(j + 1) != Some(&b'*') {
            out.push_str(&src[copied..pos]);
            out.push_str(&src[pos + 1..j]);
            copied = j + 1;
            i = copied;
        } else {
            i = (j + 1).min(bytes.len());
            if j == bytes.len() {
                break;
            }
        }
    }
    out.push_str(&src[copied..]);
}

/// 11. `Regex("(?m)^\\s*\\|.*\\|\\s*$") -> " 表格省略 "`
fn pass_tables(src: &str, out: &mut String) {
    out.clear();
    let bytes = src.as_bytes();
    let mut copied = 0usize;
    let mut i = 0usize;
    while i < bytes.len() {
        if !at_line_start(bytes, i) {
            i = memchr::memchr(b'\n', &bytes[i..]).map_or(bytes.len(), |rel| i + rel + 1);
            continue;
        }
        let mut p = i;
        while p < bytes.len() && is_ascii_ws(bytes[p]) {
            p += 1;
        }
        if p < bytes.len() && bytes[p] == b'|' {
            let line_end =
                memchr::memchr(b'\n', &bytes[p + 1..]).map_or(bytes.len(), |rel| p + 1 + rel);
            if let Some(last_pipe_rel) = memchr::memrchr(b'|', &bytes[p + 1..line_end]) {
                let mut end = p + 1 + last_pipe_rel + 1;
                let mut scan = end;
                // Greedy `\s*$`: can extend through blank `\n` lines up to the latest `(?m)$` boundary.
                while scan < bytes.len() && is_ascii_ws(bytes[scan]) {
                    scan += 1;
                }
                if scan == bytes.len() {
                    end = scan;
                } else {
                    while scan > end && bytes[scan] != b'\n' {
                        scan -= 1;
                    }
                    if scan >= end && bytes.get(scan) == Some(&b'\n') {
                        end = scan;
                    } else {
                        end = line_end;
                    }
                }
                out.push_str(&src[copied..i]);
                out.push_str(" 表格省略 ");
                copied = end;
                i = end;
                continue;
            }
        }
        i = memchr::memchr(b'\n', &bytes[i..]).map_or(bytes.len(), |rel| i + rel + 1);
    }
    out.push_str(&src[copied..]);
}

/// 13. `Regex("https?://\\S+") -> " 链接 "`
fn pass_urls(src: &str, out: &mut String) {
    out.clear();
    let finder = memchr::memmem::Finder::new(b"http");
    let bytes = src.as_bytes();
    let mut copied = 0usize;
    let mut i = 0usize;
    while i + 7 < bytes.len() {
        let Some(rel) = finder.find(&bytes[i..bytes.len() - 4]) else {
            break;
        };
        let pos = i + rel;
        let scheme_len = if bytes[pos..].starts_with(b"https://") {
            8usize
        } else if bytes[pos..].starts_with(b"http://") {
            7usize
        } else {
            i = pos + 4;
            continue;
        };
        if pos + scheme_len < bytes.len() && !is_ascii_ws(bytes[pos + scheme_len]) {
            let mut end = pos + scheme_len + 1;
            while end < bytes.len() && !is_ascii_ws(bytes[end]) {
                end += 1;
            }
            out.push_str(&src[copied..pos]);
            out.push_str(" 链接 ");
            copied = end;
            i = end;
        } else {
            i = pos + 4;
        }
    }
    out.push_str(&src[copied..]);
}

/// 14 & 15 + trim + take(4000 utf16 units)
fn pass_collapse_and_finish(src: &str, out: &mut String) {
    out.clear();
    let bytes = src.as_bytes();
    let mut i = 0usize;
    while i < bytes.len() {
        let b = bytes[i];
        if b == b' ' || b == b'\t' {
            while i < bytes.len() && (bytes[i] == b' ' || bytes[i] == b'\t') {
                i += 1;
            }
            out.push(' ');
        } else if b == b'\n' {
            while i < bytes.len() && bytes[i] == b'\n' {
                i += 1;
            }
            out.push('\n');
        } else {
            let next =
                memchr::memchr3(b' ', b'\t', b'\n', &bytes[i..]).map_or(bytes.len(), |rel| i + rel);
            out.push_str(&src[i..next]);
            i = next;
        }
    }
    let start = out
        .bytes()
        .position(|b| !is_ascii_ws(b))
        .unwrap_or(out.len());
    let end = out
        .bytes()
        .rposition(|b| !is_ascii_ws(b))
        .map_or(start, |idx| idx + 1);
    if start == end {
        out.clear();
        return;
    }
    if end < out.len() {
        out.truncate(end);
    }
    if start > 0 {
        out.drain(..start);
    }
    out.truncate(speech_prefix(out).len());
}

fn speech_prefix(text: &str) -> &str {
    if text.len() <= MAX_SPEECH_CHARS {
        return text;
    }
    if text.as_bytes()[..MAX_SPEECH_CHARS].is_ascii() {
        return &text[..MAX_SPEECH_CHARS];
    }
    let mut units = 0;
    for (idx, ch) in text.char_indices() {
        units += ch.len_utf16();
        if units > MAX_SPEECH_CHARS {
            return &text[..idx];
        }
    }
    text
}

#[inline]
fn run_stage(
    text: &str,
    a: &mut String,
    b: &mut String,
    has_owned: &mut bool,
    current_in_a: &mut bool,
    trigger: impl FnOnce(&[u8]) -> bool,
    pass: impl FnOnce(&str, &mut String),
) {
    let cur = if !*has_owned {
        text
    } else if *current_in_a {
        a.as_str()
    } else {
        b.as_str()
    };
    if !trigger(cur.as_bytes()) {
        return;
    }
    if !*has_owned {
        a.reserve(text.len());
        pass(text, a);
        *has_owned = true;
        *current_in_a = true;
    } else if *current_in_a {
        if b.capacity() < a.len() {
            b.reserve(a.len() - b.len());
        }
        pass(a, b);
        *current_in_a = false;
    } else {
        if a.capacity() < b.len() {
            a.reserve(b.len() - a.len());
        }
        pass(b, a);
        *current_in_a = true;
    }
}

fn clean_for_speech_str(text: &str) -> Result<Cow<'_, str>, i32> {
    check_supported_whitespace(text)?;
    let mut a = String::new();
    let mut b = String::new();
    let mut has_owned = false;
    let mut current_in_a = false;

    run_stage(
        text,
        &mut a,
        &mut b,
        &mut has_owned,
        &mut current_in_a,
        |s| memchr::memmem::find(s, b"```").is_some(),
        pass_fenced_code,
    );
    run_stage(
        text,
        &mut a,
        &mut b,
        &mut has_owned,
        &mut current_in_a,
        |s| memchr::memchr(b'`', s).is_some(),
        pass_inline_code,
    );
    run_stage(
        text,
        &mut a,
        &mut b,
        &mut has_owned,
        &mut current_in_a,
        |s| memchr::memmem::find(s, b"![").is_some(),
        pass_images,
    );
    run_stage(
        text,
        &mut a,
        &mut b,
        &mut has_owned,
        &mut current_in_a,
        |s| memchr::memchr(b'[', s).is_some(),
        pass_links,
    );
    run_stage(
        text,
        &mut a,
        &mut b,
        &mut has_owned,
        &mut current_in_a,
        |s| memchr::memchr(b'#', s).is_some(),
        pass_headings,
    );
    run_stage(
        text,
        &mut a,
        &mut b,
        &mut has_owned,
        &mut current_in_a,
        |s| memchr::memchr3(b'-', b'*', b'+', s).is_some(),
        |s, out| pass_line_prefix(s, out, 0),
    );
    run_stage(
        text,
        &mut a,
        &mut b,
        &mut has_owned,
        &mut current_in_a,
        |s| memchr::memchr(b'.', s).is_some(),
        |s, out| pass_line_prefix(s, out, 1),
    );
    run_stage(
        text,
        &mut a,
        &mut b,
        &mut has_owned,
        &mut current_in_a,
        |s| memchr::memmem::find(s, b"**").is_some(),
        |s, out| pass_paired_double(s, out, b'*'),
    );
    run_stage(
        text,
        &mut a,
        &mut b,
        &mut has_owned,
        &mut current_in_a,
        |s| memchr::memchr(b'*', s).is_some(),
        pass_single_italic,
    );
    run_stage(
        text,
        &mut a,
        &mut b,
        &mut has_owned,
        &mut current_in_a,
        |s| memchr::memmem::find(s, b"~~").is_some(),
        |s, out| pass_paired_double(s, out, b'~'),
    );
    run_stage(
        text,
        &mut a,
        &mut b,
        &mut has_owned,
        &mut current_in_a,
        |s| memchr::memchr(b'|', s).is_some(),
        pass_tables,
    );
    run_stage(
        text,
        &mut a,
        &mut b,
        &mut has_owned,
        &mut current_in_a,
        |s| memchr::memchr(b'>', s).is_some(),
        |s, out| pass_line_prefix(s, out, 2),
    );
    run_stage(
        text,
        &mut a,
        &mut b,
        &mut has_owned,
        &mut current_in_a,
        |s| memchr::memmem::find(s, b"://").is_some(),
        pass_urls,
    );

    if !has_owned {
        let trimmed = text.trim_matches(|c: char| matches!(c, ' ' | '\t' | '\n'));
        // With no Markdown pass, borrow text that already has normalized whitespace.
        if !trimmed.as_bytes().contains(&b'\t')
            && !trimmed
                .as_bytes()
                .windows(2)
                .any(|w| matches!(w, b"  " | b"\n\n"))
        {
            return Ok(Cow::Borrowed(speech_prefix(trimmed)));
        }
        b.reserve(trimmed.len());
        pass_collapse_and_finish(trimmed, &mut b);
        Ok(Cow::Owned(b))
    } else if current_in_a {
        b.reserve(a.len().saturating_sub(b.len()));
        pass_collapse_and_finish(&a, &mut b);
        Ok(Cow::Owned(b))
    } else {
        a.reserve(b.len().saturating_sub(a.len()));
        pass_collapse_and_finish(&b, &mut a);
        Ok(Cow::Owned(a))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Instant;

    #[test]
    fn cleans_all_markdown_constructs_cleanly() {
        let input = "### 标题\n\n- 列表 **粗体** 和 *斜体* 以及 ~~删除线~~\n1. 有序 `code`\n> 引用 ![图](a.png) [链接](https://x.com)\n```rust\nfn main() {}\n```\n| a | b |\n| - | - |\n| 1 | 2 |\n访问 https://example.com/foo  结束";
        let actual = clean_for_speech_str(input).unwrap();
        assert!(actual.contains("标题"));
        assert!(actual.contains("粗体"));
        assert!(actual.contains("斜体"));
        assert!(actual.contains("删除线"));
        assert!(actual.contains("代码块省略"));
        assert!(actual.contains("表格省略"));
        assert!(actual.contains("链接"));
        assert!(!actual.contains("https://"));
        assert!(!actual.contains("**"));
        assert!(!actual.contains("~~"));
    }

    #[test]
    fn normalized_plain_text_can_borrow_but_whitespace_changes_need_a_buffer() {
        let text = " \tHello, world!\n ";
        assert!(matches!(
            clean_for_speech_str(text),
            Ok(Cow::Borrowed("Hello, world!"))
        ));
        assert!(matches!(
            clean_for_speech_str("one  two\n\nthree"),
            Ok(Cow::Owned(s)) if s == "one two\nthree"
        ));
        let long = "a".repeat(MAX_SPEECH_CHARS + 1);
        assert!(matches!(
            clean_for_speech_str(&long),
            Ok(Cow::Borrowed(s)) if s.len() == MAX_SPEECH_CHARS
        ));
    }

    #[test]
    fn speech_limit_keeps_whole_utf16_pairs() {
        let prefix = "a".repeat(MAX_SPEECH_CHARS - 1);
        assert_eq!(
            clean_for_speech_str(&format!("{prefix}🚀")).unwrap(),
            prefix
        );
        let fits = format!("{}🚀", "a".repeat(MAX_SPEECH_CHARS - 2));
        assert_eq!(clean_for_speech_str(&format!("{fits}x")).unwrap(), fits);
    }

    #[test]
    fn falls_back_on_cr_or_non_ascii_whitespace() {
        assert_eq!(clean_for_speech_str("a\r\nb"), Err(COMPATIBILITY));
        assert_eq!(clean_for_speech_str("a\u{00a0}b"), Err(COMPATIBILITY));
    }

    #[test]
    fn optimized_passes_match_reference_on_tricky_and_random_inputs() {
        fn ref_clean(text: &str) -> Result<String, i32> {
            fn ref_fenced(src: &str, out: &mut String) {
                out.clear();
                let mut at = 0usize;
                while let Some(open_rel) = src[at..].find("```") {
                    let open = at + open_rel;
                    if let Some(close_rel) = src[open + 3..].find("```") {
                        out.push_str(&src[at..open]);
                        out.push_str(" 代码块省略 ");
                        at = open + 3 + close_rel + 3;
                    } else {
                        break;
                    }
                }
                out.push_str(&src[at..]);
            }
            fn ref_inline(src: &str, out: &mut String) {
                out.clear();
                let bytes = src.as_bytes();
                let mut at = 0usize;
                while let Some(open_rel) = bytes[at..].iter().position(|&b| b == b'`') {
                    let open = at + open_rel;
                    if let Some(close_rel) = bytes[open + 1..].iter().position(|&b| b == b'`') {
                        let close = open + 1 + close_rel;
                        out.push_str(&src[at..open]);
                        out.push_str(&src[open + 1..close]);
                        at = close + 1;
                    } else {
                        break;
                    }
                }
                out.push_str(&src[at..]);
            }
            fn ref_double(src: &str, out: &mut String, marker: u8) {
                out.clear();
                let bytes = src.as_bytes();
                let mut copied = 0usize;
                let mut i = 0usize;
                while i + 3 < bytes.len() {
                    if bytes[i] == marker && bytes[i + 1] == marker {
                        if let Some(rel) = bytes[i + 2..].iter().position(|&b| b == marker) {
                            let close = i + 2 + rel;
                            if bytes.get(close + 1) == Some(&marker) {
                                out.push_str(&src[copied..i]);
                                out.push_str(&src[i + 2..close]);
                                copied = close + 2;
                                i = copied;
                                continue;
                            }
                        } else {
                            break;
                        }
                    }
                    i += 1;
                }
                out.push_str(&src[copied..]);
            }
            fn ref_italic(src: &str, out: &mut String) {
                out.clear();
                let bytes = src.as_bytes();
                let mut copied = 0usize;
                let mut i = 0usize;
                while i < bytes.len() {
                    if bytes[i] == b'*' && (i == 0 || bytes[i - 1] != b'*') {
                        let mut j = i + 1;
                        while j < bytes.len() && bytes[j] != b'*' && bytes[j] != b'\n' {
                            j += 1;
                        }
                        if j > i + 1
                            && j < bytes.len()
                            && bytes[j] == b'*'
                            && bytes.get(j + 1) != Some(&b'*')
                        {
                            out.push_str(&src[copied..i]);
                            out.push_str(&src[i + 1..j]);
                            copied = j + 1;
                            i = copied;
                            continue;
                        }
                        i = j + 1;
                    } else {
                        i += 1;
                    }
                }
                out.push_str(&src[copied..]);
            }
            fn ref_urls(src: &str, out: &mut String) {
                out.clear();
                let bytes = src.as_bytes();
                let mut copied = 0usize;
                let mut i = 0usize;
                while i + 7 < bytes.len() {
                    let scheme_len = if bytes[i..].starts_with(b"https://") {
                        8usize
                    } else if bytes[i..].starts_with(b"http://") {
                        7usize
                    } else {
                        0usize
                    };
                    if scheme_len > 0
                        && i + scheme_len < bytes.len()
                        && !is_ascii_ws(bytes[i + scheme_len])
                    {
                        let mut end = i + scheme_len + 1;
                        while end < bytes.len() && !is_ascii_ws(bytes[end]) {
                            end += 1;
                        }
                        out.push_str(&src[copied..i]);
                        out.push_str(" 链接 ");
                        copied = end;
                        i = end;
                    } else {
                        i += 1;
                    }
                }
                out.push_str(&src[copied..]);
            }

            check_supported_whitespace(text)?;
            let mut a = String::new();
            let mut b = String::new();
            ref_fenced(text, &mut a);
            ref_inline(&a, &mut b);
            pass_images(&b, &mut a);
            pass_links(&a, &mut b);
            pass_headings(&b, &mut a);
            pass_line_prefix(&a, &mut b, 0);
            pass_line_prefix(&b, &mut a, 1);
            ref_double(&a, &mut b, b'*');
            ref_italic(&b, &mut a);
            ref_double(&a, &mut b, b'~');
            pass_tables(&b, &mut a);
            pass_line_prefix(&a, &mut b, 2);
            ref_urls(&b, &mut a);
            pass_collapse_and_finish(&a, &mut b);
            Ok(b)
        }

        let tricky = [
            "",
            "   \t\n  ",
            "纯中文自然语言没有Markdown标记，只有空格  和换行\n\n结束",
            "***triple*** and *a* and **b** and **** and ***",
            "unclosed ```fence and `backtick and ![img](no_close and [link](",
            "   ####Heading\n    #### NotHeading\n\t* bullet\n  12. ordered\n>quote",
            "| a | b |\n\n   \nNext line | c | d |\n| single_pipe",
            "http:// https:// http://x https://example.com/a?b=1&c=2 httphttps://y.z",
            &format!("{}😀", "a".repeat(3999)),
            &format!("{}x", "a".repeat(4005)),
        ];
        for sample in tricky {
            assert_eq!(
                clean_for_speech_str(sample).as_deref(),
                ref_clean(sample).as_deref(),
                "sample={sample:?}"
            );
        }

        let tokens = [
            "plain ",
            "中文",
            "`code`",
            "`",
            "```",
            "![alt]",
            "(u)",
            "[txt]",
            "(https://a.b/c)",
            "http://",
            "https://",
            "### ",
            "- ",
            "1. ",
            "> ",
            "**",
            "***",
            "*",
            "~~",
            "|",
            "\n",
            "\t",
            "  ",
            "😀",
            "a",
        ];
        let mut rng = 0x1234_5678_9ABC_DEF0u64;
        for _ in 0..800 {
            let mut s = String::new();
            for _ in 0..24 {
                rng ^= rng << 13;
                rng ^= rng >> 7;
                rng ^= rng << 17;
                let idx = (rng as usize) % tokens.len();
                s.push_str(tokens[idx]);
            }
            assert_eq!(
                clean_for_speech_str(&s).as_deref(),
                ref_clean(&s).as_deref()
            );
        }
    }

    #[test]
    fn benchmark_speech_clean() {
        let sample = "## Summary\n\n- Check **result** cleanly with `cargo test` and [docs](https://example.com).\n```kotlin\nprintln(1)\n```\n| col | val |\n| a | b |\n> Quoted *important* text ~~old~~\n".repeat(40);
        let start = Instant::now();
        let mut total = 0usize;
        for _ in 0..100 {
            let s = clean_for_speech_str(&sample).unwrap();
            total += s.len();
        }
        let elapsed = start.elapsed();
        assert!(total > 0);
        assert!(elapsed.as_secs_f64() < 2.0, "took {:?}", elapsed);
    }

    #[test]
    fn speech_clean_u16_ffi_matches_string_output() {
        let input: Vec<u16> = "## 标题\n\n- **重点** `code` [链接](https://example.com) 😀"
            .encode_utf16()
            .collect();
        let mut out = Utf16Buffer {
            data: ptr::null_mut(),
            len: 0,
        };
        assert_eq!(
            unsafe { sx_speech_clean_u16(input.as_ptr(), input.len(), &mut out) },
            STATUS_OK
        );
        let actual = String::from_utf16(unsafe { slice::from_raw_parts(out.data, out.len) })
            .expect("valid utf16");
        unsafe { crate::sx_utf16_free(out.data, out.len) };
        assert_eq!(
            actual,
            clean_for_speech_str("## 标题\n\n- **重点** `code` [链接](https://example.com) 😀")
                .unwrap()
        );
    }
}
