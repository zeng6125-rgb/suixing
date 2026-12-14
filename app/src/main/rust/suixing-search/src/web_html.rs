//! Bounded HTML-to-text stripper and entity decoder matching `WebTools.kt`.

use crate::{
    STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer, Utf16Buffer, java_whitespace,
};
use memchr::memchr;
use std::borrow::Cow;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use std::slice;

const COMPATIBILITY: i32 = 4;
const MAX_INPUT_UNITS: usize = 4 * 1024 * 1024;
const MAX_FETCH_INPUT_BYTES: usize = 4 * 1024 * 1024;
const MAX_OUTPUT_BYTES: usize = 16 * 1024 * 1024;

/// # Safety
/// `input` must point to `len` readable UTF-16 units and `output` must be writable for this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_web_html_to_text(
    input: *const u16,
    len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_utf16_op(input, len, output, html_to_text)
}

/// # Safety
/// `input` must point to `len` readable UTF-16 units and `output` must be writable for this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_web_decode_entities(
    input: *const u16,
    len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_utf16_op(input, len, output, decode_entities)
}

/// Aligned UTF-16 variant avoiding an extra C++ alignment copy before JNI `NewString`.
///
/// # Safety
/// `input` must point to `len` readable UTF-16 units and `output` must be writable for this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_web_html_to_text_u16(
    input: *const u16,
    len: usize,
    output: *mut Utf16Buffer,
) -> i32 {
    run_utf16_op_aligned(input, len, output, html_to_text)
}

/// Aligned UTF-16 variant avoiding an extra C++ alignment copy before JNI `NewString`.
///
/// # Safety
/// `input` must point to `len` readable UTF-16 units and `output` must be writable for this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_web_decode_entities_u16(
    input: *const u16,
    len: usize,
    output: *mut Utf16Buffer,
) -> i32 {
    run_utf16_op_aligned(input, len, output, decode_entities)
}

fn run_utf16_op_aligned(
    input: *const u16,
    len: usize,
    output: *mut Utf16Buffer,
    op: fn(&str) -> Result<String, i32>,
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
        let processed = op(&utf8)?;
        let out_units = encode_utf16_units(&processed, MAX_OUTPUT_BYTES / 2)?;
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

pub(crate) fn encode_utf16_units(text: &str, max_units: usize) -> Result<Vec<u16>, i32> {
    if text.is_empty() {
        return Ok(Vec::new());
    }
    if text.is_ascii() {
        let bytes = text.as_bytes();
        if bytes.len() > max_units {
            return Err(COMPATIBILITY);
        }
        let mut out = Vec::with_capacity(bytes.len());
        out.extend(bytes.iter().map(|&b| u16::from(b)));
        return Ok(out);
    }
    let mut out = Vec::with_capacity(text.len().min(max_units));
    for unit in text.encode_utf16() {
        if out.len() >= max_units {
            return Err(COMPATIBILITY);
        }
        out.push(unit);
    }
    Ok(out)
}

fn run_utf16_op(
    input: *const u16,
    len: usize,
    output: *mut SearchBuffer,
    op: fn(&str) -> Result<String, i32>,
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
        let processed = op(&utf8)?;
        let out_bytes = encode_utf16_le(&processed)?;
        if out_bytes.is_empty() {
            return Ok(());
        }
        let owned = out_bytes.into_boxed_slice();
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

pub(crate) fn encode_utf16_le(text: &str) -> Result<Vec<u8>, i32> {
    if text.is_empty() {
        return Ok(Vec::new());
    }
    if text.is_ascii() {
        let bytes = text.as_bytes();
        let out_len = bytes
            .len()
            .checked_mul(2)
            .filter(|&n| n <= MAX_OUTPUT_BYTES)
            .ok_or(COMPATIBILITY)?;
        let mut out = vec![0u8; out_len];
        for (pair, &b) in out.chunks_exact_mut(2).zip(bytes.iter()) {
            pair[0] = b;
        }
        return Ok(out);
    }
    let mut out = Vec::with_capacity((text.len() * 2).min(MAX_OUTPUT_BYTES));
    let mut buf = [0u8; 64];
    let mut buf_len = 0usize;
    for unit in text.encode_utf16() {
        if out.len() + buf_len + 2 > MAX_OUTPUT_BYTES {
            return Err(COMPATIBILITY);
        }
        let le = unit.to_le_bytes();
        buf[buf_len] = le[0];
        buf[buf_len + 1] = le[1];
        buf_len += 2;
        if buf_len == buf.len() {
            out.extend_from_slice(&buf);
            buf_len = 0;
        }
    }
    if buf_len > 0 {
        out.extend_from_slice(&buf[..buf_len]);
    }
    Ok(out)
}

pub fn html_to_text(html: &str) -> Result<String, i32> {
    if html.is_empty() {
        return Ok(String::new());
    }
    let bytes = html.as_bytes();
    if memchr(b'<', bytes).is_none() {
        let mut writer = CollapseWriter::with_capacity(bytes.len());
        decode_slice_to_writer(html, &mut writer)?;
        return writer.finish();
    }

    let stage: Cow<'_, [u8]> = strip_hidden_blocks(bytes);
    let mut writer = CollapseWriter::with_capacity(stage.len());
    strip_tags_and_decode_to_writer(stage.as_ref(), &mut writer)?;
    writer.finish()
}

fn contains_higher_rank_open(body: &[u8], rank: usize) -> bool {
    let mut pos = 0usize;
    while pos + 5 < body.len() {
        let Some(rel) = memchr(b'<', &body[pos..]) else {
            return false;
        };
        let open = pos + rel;
        let rest = &body[open + 1..];
        if rest.len() >= 6 && rest[..6].eq_ignore_ascii_case(b"script") {
            return true;
        }
        if rank >= 2 && rest.len() >= 5 && rest[..5].eq_ignore_ascii_case(b"style") {
            return true;
        }
        if rank >= 3 && rest.len() >= 8 && rest[..8].eq_ignore_ascii_case(b"noscript") {
            return true;
        }
        pos = open + 1;
    }
    false
}

fn strip_hidden_blocks(bytes: &[u8]) -> Cow<'_, [u8]> {
    let mut out: Option<Vec<u8>> = None;
    let mut copied = 0usize;
    let mut pos = 0usize;
    let mut unclosed = [false; 4];

    while pos + 4 <= bytes.len() {
        let Some(rel) = memchr(b'<', &bytes[pos..]) else {
            break;
        };
        let open = pos + rel;
        let Some(&next_b) = bytes.get(open + 1) else {
            break;
        };
        let rank_tag: Option<(usize, &[u8])> = match next_b.to_ascii_lowercase() {
            b's' => {
                if !unclosed[0]
                    && open + 7 < bytes.len()
                    && bytes[open + 1..open + 7].eq_ignore_ascii_case(b"script")
                {
                    Some((0, b"script"))
                } else if !unclosed[1]
                    && open + 6 < bytes.len()
                    && bytes[open + 1..open + 6].eq_ignore_ascii_case(b"style")
                {
                    Some((1, b"style"))
                } else {
                    None
                }
            }
            b'n' if !unclosed[2]
                && open + 9 < bytes.len()
                && bytes[open + 1..open + 9].eq_ignore_ascii_case(b"noscript") =>
            {
                Some((2, b"noscript"))
            }
            b'!' if !unclosed[3] && bytes[open + 1..].starts_with(b"!--") => Some((3, b"!--")),
            _ => None,
        };

        let Some((rank, tag)) = rank_tag else {
            pos = open + 1;
            continue;
        };

        let (close_start, close_end, body_start) = if rank == 3 {
            let Some(end) = find_comment_end(bytes, open + 4) else {
                unclosed[3] = true;
                pos = open + 1;
                continue;
            };
            (end - 3, end, open + 4)
        } else {
            let open_prefix_len = 1 + tag.len();
            let Some(gt_rel) = memchr(b'>', &bytes[open + open_prefix_len..]) else {
                unclosed[rank] = true;
                pos = open + 1;
                continue;
            };
            let after_open = open + open_prefix_len + gt_rel + 1;
            let Some(end) = find_close_tag_ci(bytes, after_open, tag) else {
                unclosed[rank] = true;
                pos = open + 1;
                continue;
            };
            (end - (3 + tag.len()), end, after_open)
        };

        if rank > 0
            && memchr(b'<', &bytes[body_start..close_start]).is_some()
            && contains_higher_rank_open(&bytes[body_start..close_start], rank)
        {
            return strip_hidden_sequential(bytes);
        }

        let buf = out.get_or_insert_with(|| Vec::with_capacity(bytes.len()));
        buf.extend_from_slice(&bytes[copied..open]);
        buf.push(b' ');
        copied = close_end;
        pos = close_end;
    }

    match out {
        None => Cow::Borrowed(bytes),
        Some(mut buf) => {
            buf.extend_from_slice(&bytes[copied..]);
            Cow::Owned(buf)
        }
    }
}

fn strip_hidden_sequential(bytes: &[u8]) -> Cow<'_, [u8]> {
    let mut stage: Cow<'_, [u8]> = Cow::Borrowed(bytes);
    if let Some(next) = strip_paired_ci(stage.as_ref(), b"script") {
        stage = Cow::Owned(next);
    }
    if let Some(next) = strip_paired_ci(stage.as_ref(), b"style") {
        stage = Cow::Owned(next);
    }
    if let Some(next) = strip_paired_ci(stage.as_ref(), b"noscript") {
        stage = Cow::Owned(next);
    }
    if let Some(next) = strip_comments(stage.as_ref()) {
        stage = Cow::Owned(next);
    }
    stage
}

fn strip_paired_ci(bytes: &[u8], tag: &[u8]) -> Option<Vec<u8>> {
    let mut out: Option<Vec<u8>> = None;
    let mut copied = 0usize;
    let mut pos = 0usize;
    let open_prefix_len = 1 + tag.len();

    while pos + open_prefix_len < bytes.len() {
        let Some(rel) = memchr(b'<', &bytes[pos..]) else {
            break;
        };
        let open = pos + rel;
        if open + open_prefix_len < bytes.len()
            && bytes[open + 1..open + open_prefix_len].eq_ignore_ascii_case(tag)
        {
            let Some(gt_rel) = memchr(b'>', &bytes[open + open_prefix_len..]) else {
                break;
            };
            let after_open = open + open_prefix_len + gt_rel + 1;
            if let Some(close_end) = find_close_tag_ci(bytes, after_open, tag) {
                let buf = out.get_or_insert_with(|| Vec::with_capacity(bytes.len()));
                buf.extend_from_slice(&bytes[copied..open]);
                buf.push(b' ');
                copied = close_end;
                pos = close_end;
                continue;
            } else {
                // No closing tag exists anywhere after `after_open`, so later `<tag>` cannot close either.
                break;
            }
        }
        pos = open + 1;
    }

    out.map(|mut buf| {
        buf.extend_from_slice(&bytes[copied..]);
        buf
    })
}

fn find_close_tag_ci(bytes: &[u8], mut from: usize, tag: &[u8]) -> Option<usize> {
    let needed = 2 + tag.len() + 1;
    while from + needed <= bytes.len() {
        let rel = memchr(b'<', &bytes[from..bytes.len() - needed + 1])?;
        let at = from + rel;
        if bytes[at + 1] == b'/'
            && bytes[at + 2..at + 2 + tag.len()].eq_ignore_ascii_case(tag)
            && bytes[at + 2 + tag.len()] == b'>'
        {
            return Some(at + needed);
        }
        from = at + 1;
    }
    None
}

fn strip_comments(bytes: &[u8]) -> Option<Vec<u8>> {
    let mut out: Option<Vec<u8>> = None;
    let mut copied = 0usize;
    let mut pos = 0usize;
    while pos + 4 <= bytes.len() {
        let Some(rel) = memchr(b'<', &bytes[pos..bytes.len() - 3]) else {
            break;
        };
        let open = pos + rel;
        if bytes[open + 1..].starts_with(b"!--") {
            if let Some(close_end) = find_comment_end(bytes, open + 4) {
                let buf = out.get_or_insert_with(|| Vec::with_capacity(bytes.len()));
                buf.extend_from_slice(&bytes[copied..open]);
                buf.push(b' ');
                copied = close_end;
                pos = close_end;
                continue;
            } else {
                break;
            }
        }
        pos = open + 1;
    }
    out.map(|mut buf| {
        buf.extend_from_slice(&bytes[copied..]);
        buf
    })
}

fn find_comment_end(bytes: &[u8], mut from: usize) -> Option<usize> {
    while from + 3 <= bytes.len() {
        let rel = memchr(b'-', &bytes[from..bytes.len() - 2])?;
        let at = from + rel;
        if bytes[at + 1] == b'-' && bytes[at + 2] == b'>' {
            return Some(at + 3);
        }
        from = at + 1;
    }
    None
}

#[inline]
fn is_block_end_tag(inner: &[u8]) -> bool {
    if inner.len() < 2 {
        return false;
    }
    if inner.len() >= 2 && inner[..2].eq_ignore_ascii_case(b"br") {
        return true;
    }
    if inner[0] != b'/' {
        return false;
    }
    let rest = &inner[1..];
    match rest.first().map(u8::to_ascii_lowercase) {
        Some(b'p') => true,
        Some(b'd') => rest.len() >= 3 && rest[..3].eq_ignore_ascii_case(b"div"),
        Some(b'l') => rest.len() >= 2 && rest[..2].eq_ignore_ascii_case(b"li"),
        Some(b't') => {
            (rest.len() >= 2 && rest[..2].eq_ignore_ascii_case(b"tr"))
                || (rest.len() >= 5 && rest[..5].eq_ignore_ascii_case(b"table"))
        }
        Some(b'h') => {
            rest.len() >= 2 && matches!(rest[1], b'1'..=b'6')
                || (rest.len() >= 6 && rest[..6].eq_ignore_ascii_case(b"header"))
        }
        Some(b's') => rest.len() >= 7 && rest[..7].eq_ignore_ascii_case(b"section"),
        Some(b'a') => rest.len() >= 7 && rest[..7].eq_ignore_ascii_case(b"article"),
        Some(b'f') => rest.len() >= 6 && rest[..6].eq_ignore_ascii_case(b"footer"),
        _ => false,
    }
}

#[derive(Copy, Clone)]
enum TagKind {
    Li,
    BlockEnd,
    Generic,
}

fn strip_tags_and_decode_to_writer(bytes: &[u8], writer: &mut CollapseWriter) -> Result<(), i32> {
    let Some(first_lt) = memchr(b'<', bytes) else {
        let plain = unsafe { std::str::from_utf8_unchecked(bytes) };
        return decode_slice_to_writer(plain, writer);
    };
    let head = unsafe { std::str::from_utf8_unchecked(&bytes[..first_lt]) };
    decode_slice_to_writer(head, writer)?;
    let mut pos = first_lt;
    let mut nested_lt = false;

    while pos < bytes.len() {
        let Some(rel) = memchr(b'<', &bytes[pos..]) else {
            let tail = unsafe { std::str::from_utf8_unchecked(&bytes[pos..]) };
            decode_slice_to_writer(tail, writer)?;
            break;
        };
        let open = pos + rel;
        if open > pos {
            let text_chunk = unsafe { std::str::from_utf8_unchecked(&bytes[pos..open]) };
            decode_slice_to_writer(text_chunk, writer)?;
        }
        let Some(gt_rel) = memchr(b'>', &bytes[open + 1..]) else {
            let tail = unsafe { std::str::from_utf8_unchecked(&bytes[open..]) };
            decode_slice_to_writer(tail, writer)?;
            break;
        };
        if gt_rel == 0 {
            writer.push_ascii_byte(b'<');
            pos = open + 1;
            continue;
        }
        let inner = &bytes[open + 1..open + 1 + gt_rel];
        if memchr(b'<', inner).is_some() {
            nested_lt = true;
            break;
        }
        if inner.len() >= 2 && inner[..2].eq_ignore_ascii_case(b"li") {
            writer.push_str("\n- ")?;
        } else if is_block_end_tag(inner) {
            writer.push_ascii_byte(b'\n');
        } else {
            writer.push_ascii_byte(b' ');
        }
        pos = open + 1 + gt_rel + 1;
    }

    if nested_lt {
        // Fallback inside Rust: preserve exact sequential order of RE_LI -> RE_BLOCK_END -> RE_TAG
        // when unclosed `<` precedes a later closing `>` on the remaining tail.
        let mut w = CollapseWriter::with_capacity(bytes.len());
        let p5 = replace_tag_pass(bytes, TagKind::Li);
        let p6 = replace_tag_pass(&p5, TagKind::BlockEnd);
        let p7 = replace_tag_pass(&p6, TagKind::Generic);
        let text = unsafe { std::str::from_utf8_unchecked(&p7) };
        decode_slice_to_writer(text, &mut w)?;
        *writer = w;
    }
    Ok(())
}

fn replace_tag_pass(bytes: &[u8], kind: TagKind) -> Vec<u8> {
    let mut out = Vec::with_capacity(bytes.len());
    let mut pos = 0usize;
    while pos < bytes.len() {
        let Some(rel) = memchr(b'<', &bytes[pos..]) else {
            out.extend_from_slice(&bytes[pos..]);
            break;
        };
        let open = pos + rel;
        out.extend_from_slice(&bytes[pos..open]);
        let Some(gt_rel) = memchr(b'>', &bytes[open + 1..]) else {
            out.extend_from_slice(&bytes[open..]);
            break;
        };
        let inner = &bytes[open + 1..open + 1 + gt_rel];
        match kind {
            TagKind::Li if inner.len() >= 2 && inner[..2].eq_ignore_ascii_case(b"li") => {
                out.extend_from_slice(b"\n- ");
                pos = open + 1 + gt_rel + 1;
            }
            TagKind::BlockEnd if is_block_end_tag(inner) => {
                out.push(b'\n');
                pos = open + 1 + gt_rel + 1;
            }
            TagKind::Generic if !inner.is_empty() => {
                out.push(b' ');
                pos = open + 1 + gt_rel + 1;
            }
            _ => {
                out.push(b'<');
                pos = open + 1;
            }
        }
    }
    out
}

#[inline]
fn decode_slice_to_writer(text: &str, writer: &mut CollapseWriter) -> Result<(), i32> {
    let bytes = text.as_bytes();
    if memchr(b'&', bytes).is_none() {
        return writer.push_str(text);
    }
    let mut pos = 0usize;
    while pos < bytes.len() {
        let Some(rel) = memchr(b'&', &bytes[pos..]) else {
            return writer.push_str(unsafe { std::str::from_utf8_unchecked(&bytes[pos..]) });
        };
        let amp = pos + rel;
        if amp > pos {
            writer.push_str(unsafe { std::str::from_utf8_unchecked(&bytes[pos..amp]) })?;
        }
        if let Some((end, replacement)) = parse_entity_at(bytes, amp)? {
            writer.push_str(unsafe { std::str::from_utf8_unchecked(replacement.as_bytes()) })?;
            pos = end;
        } else {
            writer.push_ascii_byte(b'&');
            pos = amp + 1;
        }
    }
    Ok(())
}

pub fn decode_entities(text: &str) -> Result<String, i32> {
    let bytes = text.as_bytes();
    let Some(first_amp) = memchr(b'&', bytes) else {
        return Ok(text.to_owned());
    };
    let mut out = Vec::with_capacity(bytes.len());
    out.extend_from_slice(&bytes[..first_amp]);
    let mut pos = first_amp;

    while pos < bytes.len() {
        let Some(rel) = memchr(b'&', &bytes[pos..]) else {
            out.extend_from_slice(&bytes[pos..]);
            break;
        };
        let amp = pos + rel;
        out.extend_from_slice(&bytes[pos..amp]);
        if let Some((end, replacement)) = parse_entity_at(bytes, amp)? {
            out.extend_from_slice(replacement.as_bytes());
            pos = end;
        } else {
            out.push(b'&');
            pos = amp + 1;
        }
    }
    Ok(unsafe { String::from_utf8_unchecked(out) })
}

enum EntityValue<'a> {
    Static(&'a str),
    Inline([u8; 4], usize),
}

impl EntityValue<'_> {
    fn as_bytes(&self) -> &[u8] {
        match self {
            EntityValue::Static(s) => s.as_bytes(),
            EntityValue::Inline(buf, len) => &buf[..*len],
        }
    }
}

fn parse_entity_at(bytes: &[u8], amp: usize) -> Result<Option<(usize, EntityValue<'static>)>, i32> {
    let start = amp + 1;
    if start >= bytes.len() {
        return Ok(None);
    }
    if bytes[start] == b'#' {
        let hex = start + 1 < bytes.len() && (bytes[start + 1] == b'x' || bytes[start + 1] == b'X');
        let num_start = if hex { start + 2 } else { start + 1 };
        let mut cur = num_start;
        if hex {
            while cur < bytes.len() && bytes[cur].is_ascii_hexdigit() {
                cur += 1;
            }
        } else {
            while cur < bytes.len() && bytes[cur].is_ascii_digit() {
                cur += 1;
            }
        }
        if cur == num_start || cur >= bytes.len() || bytes[cur] != b';' {
            return Ok(None);
        }
        let digits = unsafe { std::str::from_utf8_unchecked(&bytes[num_start..cur]) };
        let parsed = if hex {
            u32::from_str_radix(digits, 16).ok()
        } else {
            digits.parse::<u32>().ok()
        };
        let Some(cp) = parsed.filter(|&v| v <= i32::MAX as u32) else {
            return Ok(None);
        };
        if (0xD800..=0xDFFF).contains(&cp) {
            return Err(COMPATIBILITY);
        }
        let mut buf = [0u8; 4];
        let len = char::from_u32(cp).map_or(0, |ch| ch.encode_utf8(&mut buf).len());
        return Ok(Some((cur + 1, EntityValue::Inline(buf, len))));
    }

    if !bytes[start].is_ascii_alphabetic() {
        return Ok(None);
    }
    let mut cur = start + 1;
    while cur < bytes.len() && bytes[cur].is_ascii_alphanumeric() {
        cur += 1;
    }
    if cur >= bytes.len() || bytes[cur] != b';' {
        return Ok(None);
    }
    let name = &bytes[start..cur];
    if let Some(mapped) = lookup_named_entity(name) {
        Ok(Some((cur + 1, EntityValue::Static(mapped))))
    } else {
        Ok(None)
    }
}

fn lookup_named_entity(name: &[u8]) -> Option<&'static str> {
    if name.len() > 6 || name.len() < 2 {
        return None;
    }
    let mut lower = [0u8; 6];
    for (dst, &src) in lower.iter_mut().zip(name.iter()) {
        *dst = src.to_ascii_lowercase();
    }
    match &lower[..name.len()] {
        b"amp" => Some("&"),
        b"lt" => Some("<"),
        b"gt" => Some(">"),
        b"quot" => Some("\""),
        b"apos" => Some("'"),
        b"nbsp" => Some(" "),
        b"mdash" => Some("—"),
        b"ndash" => Some("–"),
        b"hellip" => Some("…"),
        b"ldquo" => Some("“"),
        b"rdquo" => Some("”"),
        b"lsquo" => Some("‘"),
        b"rsquo" => Some("’"),
        b"middot" => Some("·"),
        b"times" => Some("×"),
        b"divide" => Some("÷"),
        b"copy" => Some("©"),
        b"reg" => Some("®"),
        b"trade" => Some("™"),
        b"yen" => Some("¥"),
        b"euro" => Some("€"),
        b"pound" => Some("£"),
        b"deg" => Some("°"),
        b"plusmn" => Some("±"),
        b"laquo" => Some("«"),
        b"raquo" => Some("»"),
        b"bull" => Some("•"),
        b"dagger" => Some("†"),
        b"sect" => Some("§"),
        b"para" => Some("¶"),
        b"micro" => Some("µ"),
        b"prime" => Some("′"),
        _ => None,
    }
}

#[inline]
fn is_kotlin_ascii_ws(b: u8) -> bool {
    matches!(b, 0x09..=0x0d | 0x1c..=0x20)
}

#[inline]
fn is_kotlin_non_ascii_ws(ch: char) -> bool {
    !ch.is_ascii() && (java_whitespace(ch) || ch.is_whitespace() || ch == '\u{180e}')
}

struct CollapseWriter {
    out: String,
    started: bool,
    pending_space: bool,
    newlines: usize,
    last_non_ws_len: usize,
    trailing_non_ws_checked: bool,
    trailing_non_ascii_ws: bool,
}

impl CollapseWriter {
    #[inline]
    fn with_capacity(cap: usize) -> Self {
        Self {
            out: String::with_capacity(cap),
            started: false,
            pending_space: false,
            newlines: 0,
            last_non_ws_len: 0,
            trailing_non_ws_checked: true,
            trailing_non_ascii_ws: false,
        }
    }

    #[inline]
    fn flush_pending(&mut self) {
        if self.newlines > 0 {
            for _ in 0..self.newlines {
                self.out.push('\n');
            }
            self.newlines = 0;
        } else if self.pending_space {
            self.out.push(' ');
            self.pending_space = false;
        }
    }

    #[inline]
    fn push_ascii_byte(&mut self, b: u8) {
        if b == b' ' || b == b'\t' {
            if self.started && self.newlines == 0 {
                self.pending_space = true;
            }
            return;
        }
        if b == b'\n' {
            self.pending_space = false;
            if self.started && self.newlines < 2 {
                self.newlines += 1;
            }
            return;
        }
        if is_kotlin_ascii_ws(b) {
            if !self.started {
                self.pending_space = false;
                self.newlines = 0;
                return;
            }
            self.flush_pending();
            self.out.push(b as char);
            return;
        }
        if !self.started {
            self.started = true;
            self.pending_space = false;
            self.newlines = 0;
        } else {
            self.flush_pending();
        }
        self.trailing_non_ascii_ws = false;
        self.trailing_non_ws_checked = true;
        self.out.push(b as char);
        self.last_non_ws_len = self.out.len();
    }

    fn push_str(&mut self, text: &str) -> Result<(), i32> {
        let bytes = text.as_bytes();
        let mut i = 0usize;
        while i < bytes.len() {
            let b = bytes[i];
            if b < 0x80 {
                if b == b' ' || b == b'\t' {
                    if self.started && self.newlines == 0 {
                        self.pending_space = true;
                    }
                    i += 1;
                    continue;
                }
                if b == b'\n' {
                    self.pending_space = false;
                    if self.started && self.newlines < 2 {
                        self.newlines += 1;
                    }
                    i += 1;
                    continue;
                }
                if is_kotlin_ascii_ws(b) {
                    if !self.started {
                        self.pending_space = false;
                        self.newlines = 0;
                        i += 1;
                        continue;
                    }
                    self.flush_pending();
                    self.out.push(b as char);
                    i += 1;
                    continue;
                }
                if !self.started {
                    self.started = true;
                    self.pending_space = false;
                    self.newlines = 0;
                } else {
                    self.flush_pending();
                }
                self.trailing_non_ascii_ws = false;
                self.trailing_non_ws_checked = true;
                let run_start = i;
                i += 1;
                while i < bytes.len() {
                    let nb = bytes[i];
                    if nb >= 0x80 || is_kotlin_ascii_ws(nb) {
                        break;
                    }
                    i += 1;
                }
                self.out
                    .push_str(unsafe { std::str::from_utf8_unchecked(&bytes[run_start..i]) });
                self.last_non_ws_len = self.out.len();
                continue;
            }

            let ch = text[i..].chars().next().unwrap();
            let ch_len = ch.len_utf8();
            i += ch_len;
            if ch == '\u{00A0}' || ch == '\u{3000}' {
                if self.started && self.newlines == 0 {
                    self.pending_space = true;
                }
                continue;
            }
            if is_kotlin_non_ascii_ws(ch) {
                if !self.started {
                    return Err(COMPATIBILITY);
                }
                self.trailing_non_ascii_ws = true;
                self.trailing_non_ws_checked = false;
                self.flush_pending();
                self.out.push(ch);
                continue;
            }
            if !self.started {
                self.started = true;
                self.pending_space = false;
                self.newlines = 0;
            } else {
                self.flush_pending();
            }
            self.trailing_non_ascii_ws = false;
            self.trailing_non_ws_checked = true;
            self.out.push(ch);
            self.last_non_ws_len = self.out.len();
        }
        Ok(())
    }

    fn finish(mut self) -> Result<String, i32> {
        if !self.started {
            return Ok(String::new());
        }
        if self.trailing_non_ascii_ws && !self.trailing_non_ws_checked {
            return Err(COMPATIBILITY);
        }
        self.out.truncate(self.last_non_ws_len);
        Ok(self.out)
    }
}

#[cfg(test)]
fn collapse_and_trim(text: &str) -> Result<String, i32> {
    let mut writer = CollapseWriter::with_capacity(text.len());
    writer.push_str(text)?;
    writer.finish()
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_web_parse_ddg(
    input: *const u16,
    len: usize,
    count: i32,
    output: *mut SearchBuffer,
) -> i32 {
    if output.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    // SAFETY: Caller passed writable SearchBuffer out-parameter.
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        });
    }
    if count < 0 || (len != 0 && input.is_null()) || len > MAX_INPUT_UNITS {
        return COMPATIBILITY;
    }
    if count == 0 || len == 0 {
        return match encode_ddg_hits(&[]) {
            Ok(bytes) => write_search_buffer(output, bytes),
            Err(status) => status,
        };
    }
    match catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: Validated non-null `len` UTF-16 code units pinned for this synchronous call.
        let units = unsafe { slice::from_raw_parts(input, len) };
        let Ok(html) = String::from_utf16(units) else {
            return Err(COMPATIBILITY);
        };
        let hits = parse_duckduckgo(&html, count as usize)?;
        encode_ddg_hits(&hits)
    })) {
        Ok(Ok(bytes)) => write_search_buffer(output, bytes),
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

fn write_utf16_buffer(output: *mut Utf16Buffer, units: Vec<u16>) -> i32 {
    if units.len() > MAX_OUTPUT_BYTES / 2 {
        return COMPATIBILITY;
    }
    if units.is_empty() {
        return STATUS_OK;
    }
    let owned = units.into_boxed_slice();
    let len = owned.len();
    let data = Box::into_raw(owned) as *mut u16;
    // SAFETY: Caller initialized `output` and releases `data` with `sx_utf16_free`.
    unsafe { output.write(Utf16Buffer { data, len }) };
    STATUS_OK
}

fn is_charset_token_byte(b: u8) -> bool {
    b.is_ascii_alphanumeric() || b == b'_' || b == b'-'
}

fn extract_charset_token(haystack: &[u8]) -> Option<&[u8]> {
    let mut pos = 0usize;
    while pos + 8 < haystack.len() {
        let rel = find_ci(&haystack[pos..], b"charset=")?;
        let at = pos + rel;
        let mut idx = at + 8;
        if idx < haystack.len() && (haystack[idx] == b'"' || haystack[idx] == b'\'') {
            idx += 1;
        }
        let start = idx;
        while idx < haystack.len() && is_charset_token_byte(haystack[idx]) {
            idx += 1;
        }
        if idx > start {
            return Some(&haystack[start..idx]);
        }
        pos = at + 1;
    }
    None
}

fn extract_meta_charset_token(head: &[u8]) -> Option<&[u8]> {
    let window = &head[..head.len().min(4096)];
    let mut pos = 0usize;
    while pos + 14 <= window.len() {
        let rel = find_ci(&window[pos..], b"<meta")?;
        let open = pos + rel;
        let after_meta = open + 5;
        let end = memchr(b'>', &window[after_meta..])
            .map(|gt| after_meta + gt)
            .unwrap_or(window.len());
        let inner = &window[after_meta..end];
        // `<meta[^>]+charset=` requires at least 1 non-`>` byte between `<meta` and `charset=`.
        if inner.len() > 8 {
            if let Some(tok) = extract_charset_token(&inner[1..]) {
                return Some(tok);
            }
        }
        pos = after_meta;
    }
    None
}

fn sniff_is_utf8_charset(content_type: &[u8], head: &[u8]) -> bool {
    let token = extract_charset_token(content_type)
        .or_else(|| extract_meta_charset_token(head))
        .unwrap_or(b"utf-8");
    token.eq_ignore_ascii_case(b"utf-8")
        || token.eq_ignore_ascii_case(b"utf8")
        || token.eq_ignore_ascii_case(b"us-ascii")
        || token.eq_ignore_ascii_case(b"ascii")
}

pub fn fetch_bytes_to_truncated_u16(
    bytes: &[u8],
    content_type: &str,
    truncated_notice: &str,
    raw: bool,
    max_chars: usize,
) -> Result<Vec<u16>, i32> {
    if bytes.is_empty() {
        return Ok(Vec::new());
    }
    if bytes.len() > MAX_FETCH_INPUT_BYTES || !sniff_is_utf8_charset(content_type.as_bytes(), bytes)
    {
        return Err(COMPATIBILITY);
    }
    let Ok(body_str) = std::str::from_utf8(bytes) else {
        return Err(COMPATIBILITY);
    };
    let full_body: Cow<'_, str> = if truncated_notice.is_empty() {
        Cow::Borrowed(body_str)
    } else {
        let mut combined = String::with_capacity(body_str.len() + truncated_notice.len());
        combined.push_str(body_str);
        combined.push_str(truncated_notice);
        Cow::Owned(combined)
    };
    let processed: Cow<'_, str> = if raw {
        full_body
    } else {
        Cow::Owned(html_to_text(&full_body)?)
    };
    if processed.is_empty() {
        return Ok(Vec::new());
    }
    if processed.is_ascii() {
        let total = processed.len();
        if total <= max_chars {
            return encode_utf16_units(&processed, MAX_OUTPUT_BYTES / 2);
        }
        let suffix = format!("\n\u{2026} ({total} characters in total, truncated)");
        let suffix_units = suffix.encode_utf16().count();
        let needed = max_chars
            .checked_add(suffix_units)
            .filter(|&n| n <= MAX_OUTPUT_BYTES / 2)
            .ok_or(COMPATIBILITY)?;
        let mut out = Vec::with_capacity(needed);
        out.extend(processed.as_bytes()[..max_chars].iter().map(|&b| u16::from(b)));
        out.extend(suffix.encode_utf16());
        return Ok(out);
    }
    let mut out = Vec::with_capacity(processed.len().min(max_chars).saturating_add(64));
    let mut total_units = 0usize;
    for unit in processed.encode_utf16() {
        if total_units < max_chars {
            if out.len() >= MAX_OUTPUT_BYTES / 2 {
                return Err(COMPATIBILITY);
            }
            out.push(unit);
        }
        total_units += 1;
    }
    if total_units > max_chars {
        let suffix = format!("\n\u{2026} ({total_units} characters in total, truncated)");
        for unit in suffix.encode_utf16() {
            if out.len() >= MAX_OUTPUT_BYTES / 2 {
                return Err(COMPATIBILITY);
            }
            out.push(unit);
        }
    }
    Ok(out)
}

pub fn format_tavily_bytes_u16(bytes: &[u8], count: usize) -> Result<Vec<u16>, i32> {
    if bytes.len() > MAX_FETCH_INPUT_BYTES {
        return Err(COMPATIBILITY);
    }
    let Ok(body) = std::str::from_utf8(bytes) else {
        return Err(COMPATIBILITY);
    };
    let results_opt = serde_json::from_str::<serde_json::Value>(body)
        .ok()
        .and_then(|v| match v {
            serde_json::Value::Object(mut map) => match map.remove("results") {
                Some(serde_json::Value::Array(arr)) => Some(arr),
                Some(serde_json::Value::Null) | None => Some(Vec::new()),
                _ => None,
            },
            _ => None,
        });
    let results = results_opt.unwrap_or_default();
    if results.is_empty() || count == 0 {
        return Ok("No results found.".encode_utf16().collect());
    }
    fn primitive_str(val: Option<&serde_json::Value>) -> Result<Cow<'_, str>, i32> {
        match val {
            None => Ok(Cow::Borrowed("")),
            Some(serde_json::Value::String(s)) => Ok(Cow::Borrowed(s.as_str())),
            Some(serde_json::Value::Bool(b)) => {
                Ok(Cow::Borrowed(if *b { "true" } else { "false" }))
            }
            Some(serde_json::Value::Number(n)) => Ok(Cow::Owned(n.to_string())),
            Some(serde_json::Value::Null) => Ok(Cow::Borrowed("null")),
            Some(serde_json::Value::Array(_) | serde_json::Value::Object(_)) => Err(COMPATIBILITY),
        }
    }
    let mut out: Vec<u16> = Vec::with_capacity(results.len().min(count) * 256);
    for (idx, item) in results.iter().take(count).enumerate() {
        let Some(obj) = item.as_object() else {
            return Err(COMPATIBILITY);
        };
        if idx > 0 {
            out.push(u16::from(b'\n'));
            out.push(u16::from(b'\n'));
        }
        let title = primitive_str(obj.get("title"))?;
        let link = primitive_str(obj.get("url"))?;
        let snippet = primitive_str(obj.get("content"))?;
        out.push(u16::from(b'['));
        out.extend(title.encode_utf16());
        out.push(u16::from(b']'));
        out.push(u16::from(b'\n'));
        out.extend(link.encode_utf16());
        out.push(u16::from(b'\n'));
        out.extend(snippet.encode_utf16().take(400));
        if out.len() > MAX_OUTPUT_BYTES / 2 {
            return Err(COMPATIBILITY);
        }
    }
    Ok(out)
}

/// Zero-UTF16-input pipeline for `web_fetch`: sniffs UTF-8 charset on raw HTTP bytes, strips HTML
/// (or preserves raw text), truncates to `max_chars` UTF-16 code units, and appends truncation note.
///
/// # Safety
/// Input pointers must reference readable buffers of their respective lengths; `output` must be writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_web_fetch_bytes_u16(
    bytes: *const u8,
    bytes_len: usize,
    content_type: *const u16,
    ct_len: usize,
    truncated_notice: *const u16,
    notice_len: usize,
    raw: i32,
    max_chars: i32,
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
    if max_chars <= 0
        || bytes_len > MAX_FETCH_INPUT_BYTES
        || ct_len > 8192
        || notice_len > 4096
        || (bytes_len != 0 && bytes.is_null())
        || (ct_len != 0 && content_type.is_null())
        || (notice_len != 0 && truncated_notice.is_null())
    {
        return COMPATIBILITY;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let raw_bytes = if bytes_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(bytes, bytes_len) }
        };
        let ct_str = if ct_len == 0 {
            String::new()
        } else {
            let ct_units = unsafe { slice::from_raw_parts(content_type, ct_len) };
            String::from_utf16(ct_units).map_err(|_| COMPATIBILITY)?
        };
        let notice_str = if notice_len == 0 {
            String::new()
        } else {
            let n_units = unsafe { slice::from_raw_parts(truncated_notice, notice_len) };
            String::from_utf16(n_units).map_err(|_| COMPATIBILITY)?
        };
        fetch_bytes_to_truncated_u16(
            raw_bytes,
            &ct_str,
            &notice_str,
            raw != 0,
            max_chars as usize,
        )
    })) {
        Ok(Ok(units)) => write_utf16_buffer(output, units),
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

/// Zero-UTF16-input DuckDuckGo HTML result parser operating directly on raw HTTP UTF-8 bytes.
///
/// # Safety
/// Input pointers must reference readable buffers of their respective lengths; `output` must be writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_web_parse_ddg_bytes(
    bytes: *const u8,
    bytes_len: usize,
    content_type: *const u16,
    ct_len: usize,
    truncated_notice: *const u16,
    notice_len: usize,
    count: i32,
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
    if count < 0
        || bytes_len > MAX_FETCH_INPUT_BYTES
        || ct_len > 8192
        || notice_len > 4096
        || (bytes_len != 0 && bytes.is_null())
        || (ct_len != 0 && content_type.is_null())
        || (notice_len != 0 && truncated_notice.is_null())
    {
        return COMPATIBILITY;
    }
    if count == 0 || bytes_len == 0 {
        return match encode_ddg_hits(&[]) {
            Ok(encoded) => write_search_buffer(output, encoded),
            Err(status) => status,
        };
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let raw_bytes = unsafe { slice::from_raw_parts(bytes, bytes_len) };
        let ct_str = if ct_len == 0 {
            String::new()
        } else {
            let ct_units = unsafe { slice::from_raw_parts(content_type, ct_len) };
            String::from_utf16(ct_units).map_err(|_| COMPATIBILITY)?
        };
        if !sniff_is_utf8_charset(ct_str.as_bytes(), raw_bytes) {
            return Err(COMPATIBILITY);
        }
        let Ok(body_str) = std::str::from_utf8(raw_bytes) else {
            return Err(COMPATIBILITY);
        };
        let html: Cow<'_, str> = if notice_len == 0 {
            Cow::Borrowed(body_str)
        } else {
            let n_units = unsafe { slice::from_raw_parts(truncated_notice, notice_len) };
            let notice_str = String::from_utf16(n_units).map_err(|_| COMPATIBILITY)?;
            let mut combined = String::with_capacity(body_str.len() + notice_str.len());
            combined.push_str(body_str);
            combined.push_str(&notice_str);
            Cow::Owned(combined)
        };
        let hits = parse_duckduckgo(&html, count as usize)?;
        encode_ddg_hits(&hits)
    })) {
        Ok(Ok(encoded)) => write_search_buffer(output, encoded),
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

/// Direct UTF-8 JSON formatter for Tavily search results without building a Kotlin JSON DOM.
///
/// # Safety
/// `bytes` must reference `bytes_len` readable bytes when `bytes_len > 0`; `output` must be writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_web_format_tavily_bytes_u16(
    bytes: *const u8,
    bytes_len: usize,
    count: i32,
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
    if count < 0 || bytes_len > MAX_FETCH_INPUT_BYTES || (bytes_len != 0 && bytes.is_null()) {
        return COMPATIBILITY;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let raw_bytes = if bytes_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(bytes, bytes_len) }
        };
        format_tavily_bytes_u16(raw_bytes, count as usize)
    })) {
        Ok(Ok(units)) => write_utf16_buffer(output, units),
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

fn write_search_buffer(output: *mut SearchBuffer, bytes: Vec<u8>) -> i32 {
    if bytes.len() > MAX_OUTPUT_BYTES {
        return COMPATIBILITY;
    }
    let owned = bytes.into_boxed_slice();
    let len = owned.len();
    let data = Box::into_raw(owned) as *mut u8;
    // SAFETY: Caller owns output storage and releases the buffer via `sx_search_free`.
    unsafe { output.write(SearchBuffer { data, len }) };
    STATUS_OK
}

fn encode_ddg_hits(hits: &[String]) -> Result<Vec<u8>, i32> {
    let total_units: usize = hits
        .iter()
        .map(|h| {
            if h.is_ascii() {
                h.len()
            } else {
                h.encode_utf16().count()
            }
        })
        .sum();
    let byte_len = 4usize
        .checked_add(hits.len().saturating_mul(4))
        .and_then(|n| n.checked_add(total_units.saturating_mul(2)))
        .ok_or(COMPATIBILITY)?;
    if byte_len > MAX_OUTPUT_BYTES {
        return Err(COMPATIBILITY);
    }
    let mut out = Vec::with_capacity(byte_len);
    out.extend_from_slice(&(hits.len() as u32).to_le_bytes());
    let mut buf = [0u8; 64];
    for hit in hits {
        if hit.is_ascii() {
            let bytes = hit.as_bytes();
            out.extend_from_slice(&(bytes.len() as u32).to_le_bytes());
            for chunk in bytes.chunks(32) {
                for (i, &b) in chunk.iter().enumerate() {
                    buf[i * 2] = b;
                    buf[i * 2 + 1] = 0;
                }
                out.extend_from_slice(&buf[..chunk.len() * 2]);
            }
        } else {
            let count = hit.encode_utf16().count() as u32;
            out.extend_from_slice(&count.to_le_bytes());
            let mut buf_len = 0usize;
            for unit in hit.encode_utf16() {
                let le = unit.to_le_bytes();
                buf[buf_len] = le[0];
                buf[buf_len + 1] = le[1];
                buf_len += 2;
                if buf_len == buf.len() {
                    out.extend_from_slice(&buf);
                    buf_len = 0;
                }
            }
            if buf_len > 0 {
                out.extend_from_slice(&buf[..buf_len]);
            }
        }
    }
    Ok(out)
}

fn contains_ci(haystack: &[u8], needle_lower: &[u8]) -> bool {
    find_ci(haystack, needle_lower).is_some()
}

fn find_ci(haystack: &[u8], needle_lower: &[u8]) -> Option<usize> {
    if needle_lower.is_empty() {
        return Some(0);
    }
    if haystack.len() < needle_lower.len() {
        return None;
    }
    let first = needle_lower[0];
    let first_upper = first.to_ascii_uppercase();
    let limit = haystack.len() - needle_lower.len();
    let mut pos = 0usize;
    while pos <= limit {
        let rel = if first != first_upper {
            memchr::memchr2(first, first_upper, &haystack[pos..=limit])?
        } else {
            memchr(first, &haystack[pos..=limit])?
        };
        let at = pos + rel;
        if haystack[at..at + needle_lower.len()].eq_ignore_ascii_case(needle_lower) {
            return Some(at);
        }
        pos = at + 1;
    }
    None
}

fn find_closing_a(bytes: &[u8], mut from: usize) -> Option<usize> {
    while from + 4 <= bytes.len() {
        let rel = memchr(b'<', &bytes[from..bytes.len() - 3])?;
        let at = from + rel;
        if bytes[at + 1] == b'/'
            && bytes[at + 2].eq_ignore_ascii_case(&b'a')
            && bytes[at + 3] == b'>'
        {
            return Some(at);
        }
        from = at + 1;
    }
    None
}

fn quoted_contains_balanced(tag_inner: &[u8]) -> bool {
    tag_inner.iter().filter(|&&b| b == b'"').count() % 2 == 0
}

fn parse_duckduckgo(html: &str, count: usize) -> Result<Vec<String>, i32> {
    if count == 0 || html.is_empty() {
        return Ok(Vec::new());
    }
    let bytes = html.as_bytes();
    let mut links: Vec<(&str, &str)> = Vec::with_capacity(count.min(16));
    let mut pos = 0usize;
    while pos + 4 < bytes.len() && links.len() < count {
        let Some(rel) = memchr(b'<', &bytes[pos..]) else {
            break;
        };
        let open = pos + rel;
        if open + 2 >= bytes.len() || !bytes[open + 1].eq_ignore_ascii_case(&b'a') {
            pos = open + 1;
            continue;
        }
        let Some(gt_rel) = memchr(b'>', &bytes[open + 2..]) else {
            break;
        };
        let gt = open + 2 + gt_rel;
        if gt == open + 2 {
            pos = gt + 1;
            continue;
        }
        let tag_body = &bytes[open + 2..gt];
        if !quoted_contains_balanced(tag_body) {
            return Err(COMPATIBILITY);
        }
        // Scan all `class="..."` occurrences with at least 1 byte before `class="`,
        // matching greedy `[^>]+class="..."[^>]+href="([^"]+)"`.
        let mut matched_href: Option<(usize, usize)> = None;
        let mut c_scan = 1usize;
        while c_scan < tag_body.len() {
            let Some(c_rel) = find_ci(&tag_body[c_scan..], b"class=\"") else {
                break;
            };
            let c_start = c_scan + c_rel + 7;
            let Some(c_end_rel) = memchr(b'"', &tag_body[c_start..]) else {
                return Err(COMPATIBILITY);
            };
            let c_end = c_start + c_end_rel;
            if contains_ci(&tag_body[c_start..c_end], b"result__a") && c_end + 2 < tag_body.len() {
                let mut h_scan = c_end + 2;
                while h_scan < tag_body.len() {
                    let Some(h_rel) = find_ci(&tag_body[h_scan..], b"href=\"") else {
                        break;
                    };
                    let h_start = h_scan + h_rel + 6;
                    let Some(h_end_rel) = memchr(b'"', &tag_body[h_start..]) else {
                        return Err(COMPATIBILITY);
                    };
                    let h_end = h_start + h_end_rel;
                    if h_end > h_start {
                        matched_href = Some((open + 2 + h_start, open + 2 + h_end));
                    }
                    h_scan = h_end + 1;
                }
            }
            c_scan = c_end + 1;
        }

        let Some((href_start, href_end)) = matched_href else {
            pos = open + 2;
            continue;
        };
        let Some(close_at) = find_closing_a(bytes, gt + 1) else {
            pos = open + 2;
            continue;
        };
        links.push((&html[href_start..href_end], &html[gt + 1..close_at]));
        pos = close_at + 4;
    }

    if links.is_empty() {
        return Ok(Vec::new());
    }

    let mut snippets: Vec<&str> = Vec::with_capacity(links.len());
    pos = 0;
    while pos + 4 < bytes.len() && snippets.len() < links.len() {
        let Some(rel) = memchr(b'<', &bytes[pos..]) else {
            break;
        };
        let open = pos + rel;
        if open + 2 >= bytes.len() || !bytes[open + 1].eq_ignore_ascii_case(&b'a') {
            pos = open + 1;
            continue;
        }
        let Some(gt_rel) = memchr(b'>', &bytes[open + 2..]) else {
            break;
        };
        let gt = open + 2 + gt_rel;
        if gt == open + 2 {
            pos = gt + 1;
            continue;
        }
        let tag_body = &bytes[open + 2..gt];
        if !quoted_contains_balanced(tag_body) {
            return Err(COMPATIBILITY);
        }
        let mut is_snippet = false;
        let mut c_scan = 1usize;
        while c_scan < tag_body.len() {
            let Some(c_rel) = find_ci(&tag_body[c_scan..], b"class=\"") else {
                break;
            };
            let c_start = c_scan + c_rel + 7;
            let Some(c_end_rel) = memchr(b'"', &tag_body[c_start..]) else {
                return Err(COMPATIBILITY);
            };
            let c_end = c_start + c_end_rel;
            if contains_ci(&tag_body[c_start..c_end], b"result__snippet") {
                is_snippet = true;
                break;
            }
            c_scan = c_end + 1;
        }
        if !is_snippet {
            pos = open + 2;
            continue;
        }
        let Some(close_at) = find_closing_a(bytes, gt + 1) else {
            pos = open + 2;
            continue;
        };
        snippets.push(&html[gt + 1..close_at]);
        pos = close_at + 4;
    }

    let mut hits = Vec::with_capacity(links.len());
    for (index, (raw_href, raw_title)) in links.into_iter().enumerate() {
        let href = if raw_href.contains('&') {
            decode_entities(raw_href)?
        } else {
            raw_href.to_owned()
        };
        let title = html_to_text(raw_title)?;
        let snippet = match snippets.get(index) {
            Some(raw) => html_to_text(raw)?,
            None => String::new(),
        };
        let clean = clean_ddg_link(&href);
        let snippet_prefix = utf16_take(&snippet, 300)?;
        hits.push(format!("[{title}]\n{clean}\n{snippet_prefix}"));
    }
    Ok(hits)
}

fn utf16_take(text: &str, max_units: usize) -> Result<String, i32> {
    if text.is_empty() || max_units == 0 {
        return Ok(String::new());
    }
    let units: Vec<u16> = text.encode_utf16().take(max_units).collect();
    // An unpaired trailing surrogate from cutting mid-codepoint differs from char boundary; fall back cleanly.
    String::from_utf16(&units).map_err(|_| COMPATIBILITY)
}

fn clean_ddg_link(href: &str) -> Cow<'_, str> {
    let Some(marker) = href.find("uddg=") else {
        return Cow::Borrowed(href);
    };
    let tail = &href[marker + 5..];
    let encoded = tail.split('&').next().unwrap_or(tail);
    let mut out = Vec::with_capacity(encoded.len());
    let bytes = encoded.as_bytes();
    let mut i = 0usize;
    while i < bytes.len() {
        match bytes[i] {
            b'+' => {
                out.push(b' ');
                i += 1;
            }
            b'%' => {
                if i + 2 >= bytes.len() {
                    return Cow::Borrowed(href);
                }
                let Some(hi) = (bytes[i + 1] as char).to_digit(16) else {
                    return Cow::Borrowed(href);
                };
                let Some(lo) = (bytes[i + 2] as char).to_digit(16) else {
                    return Cow::Borrowed(href);
                };
                out.push(((hi << 4) | lo) as u8);
                i += 3;
            }
            b => {
                out.push(b);
                i += 1;
            }
        }
    }
    Cow::Owned(String::from_utf8_lossy(&out).into_owned())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Instant;

    #[test]
    fn strips_scripts_styles_comments_and_keeps_list_and_blocks() {
        let html = r#"
            <html><head>
            <style>body { color: red; }</style>
            <script>var secret = "do not read me";</script>
            <noscript>enable js</noscript>
            <!-- secret comment -->
            </head><body><p>第一行</p><div>第二行</div><ul><li>甲</li><li>乙</li></ul></body></html>
        "#;
        assert_eq!(
            html_to_text(html).unwrap(),
            "第一行\n第二行\n\n- 甲\n\n- 乙"
        );
    }

    #[test]
    fn decodes_named_decimal_and_hex_entities() {
        assert_eq!(
            decode_entities("A &amp; B &lt; C &notarealentity; &#20013;&#x4E2D;&#9999999;")
                .unwrap(),
            "A & B < C &notarealentity; 中中"
        );
        assert_eq!(decode_entities("&#x80000000;").unwrap(), "&#x80000000;");
        assert_eq!(decode_entities("&#xD800;"), Err(COMPATIBILITY));
    }

    #[test]
    fn handles_nested_lt_and_empty_tags_like_kotlin_regex_order() {
        assert_eq!(
            html_to_text("<>plain<<br>tail</p>").unwrap(),
            "<>plain<\ntail"
        );
    }

    #[test]
    fn benchmark_html_to_text_100kb() {
        let chunk = "<div class=\"card\"><h2>Title &amp; Sub</h2><p>Paragraph with <b>bold</b>, <a href=\"https://example.com\">link</a>, &#x4E2D;&#x6587; &nbsp; spaces.</p><script>console.log(1)</script><ul><li>item one</li><li>item two</li></ul></div>\n";
        let big = chunk.repeat(480);
        let start = Instant::now();
        let mut total = 0usize;
        for _ in 0..20 {
            total += html_to_text(&big).unwrap().len();
        }
        let elapsed = start.elapsed();
        assert!(total > 0);
        assert!(elapsed.as_secs_f64() < 2.0, "took {:?}", elapsed);
    }

    #[test]
    fn parses_duckduckgo_links_snippets_entities_and_uddg_urls() {
        let html = r#"
            <div class="result">
              <a rel="nofollow" class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com%2Fa%3Fb%3Dc%2B1&amp;rut=123">Example &amp; <b>Title</b></a>
              <a class="result__snippet" href="//duckduckgo.com/l/?uddg=x">First <i>snippet</i> &nbsp; text.</a>
            </div>
            <div class="result">
              <A CLASS="other result__a" HREF="https://plain.test/p?x=1">Plain</A>
            </div>
        "#;
        let hits = parse_duckduckgo(html, 5).unwrap();
        assert_eq!(
            hits,
            vec![
                "[Example & Title]\nhttps://example.com/a?b=c+1\nFirst snippet text.".to_string(),
                "[Plain]\nhttps://plain.test/p?x=1\n".to_string(),
            ]
        );
    }

    fn sequential_html_to_text_oracle(html: &str) -> Result<String, i32> {
        if html.is_empty() {
            return Ok(String::new());
        }
        let stage = strip_hidden_sequential(html.as_bytes());
        let p5 = replace_tag_pass(stage.as_ref(), TagKind::Li);
        let p6 = replace_tag_pass(&p5, TagKind::BlockEnd);
        let p7 = replace_tag_pass(&p6, TagKind::Generic);
        let tags_stripped = String::from_utf8(p7).unwrap();
        let after_entities = decode_entities(&tags_stripped)?;
        collapse_and_trim(&after_entities)
    }

    #[test]
    fn fused_html_to_text_matches_sequential_oracle_on_overlaps_and_utf16_le() {
        let corpus = [
            "",
            "plain &amp; text &#x4E2D;\n\n\nline2",
            "<!-- comment <script>x</script> --> visible <script>hide</script>",
            "<!-- <script> --> middle </script> end",
            "<style>a <!-- b </style> c --> <noscript><p>no</p></noscript><p>ok</p>",
            "<script unclosed <style>body{}</style><p>after</p>",
            "<SCRIPT SRC=\"x\">alert(1)</SCRIPT><STYLE>.x{}</STYLE><noscript>off</noscript><p>hi</p>",
            "<div>&lt;escaped&gt; &nbsp;&nbsp; <li>first &mdash; one</li><li>second</li></div>",
            "<>a<<br><p>tail</p><&amp;>",
            "<a href=\"x\">中文 &amp; English &hellip;</a>\u{00a0}\u{3000}tail",
        ];
        for html in corpus {
            assert_eq!(
                html_to_text(html),
                sequential_html_to_text_oracle(html),
                "oracle mismatch on: {html}"
            );
        }
        assert_eq!(html_to_text("<p>\u{2003}bad</p>"), Err(COMPATIBILITY));
        assert_eq!(html_to_text("<p>bad\u{2003}</p>"), Err(COMPATIBILITY));

        // encode_utf16_le parity on ASCII and multi-byte UTF-8.
        for sample in ["", "hello world 123", "中文🔥 & title"] {
            let actual = encode_utf16_le(sample).unwrap();
            let expected: Vec<u8> = sample.encode_utf16().flat_map(u16::to_le_bytes).collect();
            assert_eq!(actual, expected);
            let aligned = encode_utf16_units(sample, MAX_OUTPUT_BYTES / 2).unwrap();
            let expected_units: Vec<u16> = sample.encode_utf16().collect();
            assert_eq!(aligned, expected_units);
        }

        // Aligned FFI roundtrip parity for HTML-to-text and entity decoding.
        let html_units: Vec<u16> = "<p>中文 &amp; <b>😀</b></p>".encode_utf16().collect();
        let mut out = Utf16Buffer {
            data: ptr::null_mut(),
            len: 0,
        };
        assert_eq!(
            unsafe { sx_web_html_to_text_u16(html_units.as_ptr(), html_units.len(), &mut out) },
            STATUS_OK
        );
        let decoded = String::from_utf16(unsafe { slice::from_raw_parts(out.data, out.len) })
            .expect("valid utf16");
        assert_eq!(decoded, "中文 & 😀");
        unsafe { crate::sx_utf16_free(out.data, out.len) };

        let ent_units: Vec<u16> = "a &lt; b &amp; &#x4E2D;".encode_utf16().collect();
        let mut ent_out = Utf16Buffer {
            data: ptr::null_mut(),
            len: 0,
        };
        assert_eq!(
            unsafe { sx_web_decode_entities_u16(ent_units.as_ptr(), ent_units.len(), &mut ent_out) },
            STATUS_OK
        );
        let decoded_ent =
            String::from_utf16(unsafe { slice::from_raw_parts(ent_out.data, ent_out.len) })
                .expect("valid utf16");
        assert_eq!(decoded_ent, "a < b & 中");
        unsafe { crate::sx_utf16_free(ent_out.data, ent_out.len) };
    }

    #[test]
    fn fetch_bytes_sniffs_charset_strips_html_and_truncates_utf16_units() {
        let html = "<html><head><meta charset=\"UTF-8\"></head><body><h1>Title</h1><p>中文 😀 body</p></body></html>";
        let units = fetch_bytes_to_truncated_u16(html.as_bytes(), "text/html", "", false, 100).unwrap();
        assert_eq!(String::from_utf16(&units).unwrap(), "Title\n中文 😀 body");

        let truncated = fetch_bytes_to_truncated_u16(html.as_bytes(), "", "", false, 8).unwrap();
        // "Title\n中文 😀 body" has 5 + 1 + 2 + 1 + 2 + 5 = 16 UTF-16 units; first 8 = "Title\n中文"
        assert_eq!(
            String::from_utf16(&truncated).unwrap(),
            "Title\n中文\n… (16 characters in total, truncated)"
        );

        // Non-UTF-8 declared in Content-Type or <meta charset> returns COMPATIBILITY fallback.
        assert_eq!(
            fetch_bytes_to_truncated_u16(html.as_bytes(), "text/html; charset=gbk", "", false, 100),
            Err(COMPATIBILITY)
        );
        let gbk_meta = b"<html><head><meta http-equiv='Content-Type' content='text/html; charset=gb2312'></head></html>";
        assert_eq!(
            fetch_bytes_to_truncated_u16(gbk_meta, "text/html", "", false, 100),
            Err(COMPATIBILITY)
        );
    }

    #[test]
    fn tavily_bytes_formatter_matches_kotlin_output_contract() {
        let payload = br#"{"results":[{"title":"Rust Lang","url":"https://rust-lang.org","content":"Fast & memory-safe"},{"title":"Kotlin","url":"https://kotlinlang.org"}]}"#;
        let formatted = String::from_utf16(&format_tavily_bytes_u16(payload, 5).unwrap()).unwrap();
        assert_eq!(
            formatted,
            "[Rust Lang]\nhttps://rust-lang.org\nFast & memory-safe\n\n[Kotlin]\nhttps://kotlinlang.org\n"
        );
        let empty = String::from_utf16(&format_tavily_bytes_u16(br#"{"results":[]}"#, 5).unwrap()).unwrap();
        assert_eq!(empty, "No results found.");
    }

    #[test]
    #[ignore]
    fn web_html_timing_probe() {
        let chunk = "<div class=\"card\"><h2>Title &amp; Sub</h2><p>Paragraph with <b>bold</b>, <a href=\"https://example.com\">link</a>, &#x4E2D;&#x6587; &nbsp; spaces.</p><!-- hidden comment --><script>console.log(1)</script><style>.x{color:red}</style><noscript>js</noscript><ul><li>item one</li><li>item two</li></ul></div>\n";
        let big = chunk.repeat(480);
        let start = Instant::now();
        let mut total = 0usize;
        for _ in 0..50 {
            let text = html_to_text(&big).unwrap();
            let le = encode_utf16_le(&text).unwrap();
            total += le.len();
        }
        let elapsed = start.elapsed();
        println!("web_html_timing_probe: 50x100kb bytes={total} elapsed={elapsed:?}");
        assert!(total > 0);
    }
}
