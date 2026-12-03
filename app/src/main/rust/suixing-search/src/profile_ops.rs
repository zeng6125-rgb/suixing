//! Pure UTF-16 user-profile delta parsing, section merge, validation, and rendering.

use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use std::slice;

const MAGIC: u32 = 0x314F_5053;
const OP_PARSE: u32 = 1;
const OP_APPLY: u32 = 2;
const STATUS_COMPATIBILITY: i32 = 4;

const MAX_REQUEST_BYTES: usize = 4 * 1024 * 1024;
const MAX_RESPONSE_BYTES: usize = 4 * 1024 * 1024;
const MAX_OPS: usize = 16_384;
const MAX_BULLET_LOSS_UNITS: usize = 4 * 1024 * 1024;

const KIND_ADD: u8 = 1;
const KIND_REMOVE: u8 = 2;
const KIND_REPLACE: u8 = 3;

const PREFIX_ADD: [u16; 2] = [b'+' as u16, b' ' as u16];
const PREFIX_TILDE: [u16; 2] = [b'~' as u16, b' ' as u16];
const PREFIX_MINUS: [u16; 2] = [b'-' as u16, b' ' as u16];
const PREFIX_SECTION: [u16; 4] = [b'#' as u16, b'#' as u16, b'#' as u16, b' ' as u16];
const ARROW_U16: [u16; 2] = [b'=' as u16, b'>' as u16];

/// # Safety
/// Request bytes stay immutable/readable and output stays writable/aligned for this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_profile_ops(
    request: *const u8,
    len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if output.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    // SAFETY: Caller passes writable SearchBuffer storage under the ABI contract.
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        })
    };
    if len > MAX_REQUEST_BYTES {
        return STATUS_COMPATIBILITY;
    }
    if request.is_null() || len < 8 {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: Request slice is valid and immutable for this synchronous call.
        let bytes = unsafe { slice::from_raw_parts(request, len) };
        let response = dispatch(bytes)?;
        if response.len() > MAX_RESPONSE_BYTES {
            return Err(STATUS_COMPATIBILITY);
        }
        let owned = response.into_boxed_slice();
        let out_len = owned.len();
        let data = Box::into_raw(owned) as *mut u8;
        // SAFETY: output pointer remains valid and owned by caller.
        unsafe { output.write(SearchBuffer { data, len: out_len }) };
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

/// # Safety
/// `old_text` (`old_len` units) and `next_text` (`next_len` units) stay readable, and
/// `out_words` points to `out_len` (`2`) writable `i32` slots (`[total, lost]`).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_profile_bullet_loss(
    old_text: *const u16,
    old_len: usize,
    next_text: *const u16,
    next_len: usize,
    out_words: *mut i32,
    out_len: usize,
) -> i32 {
    if out_words.is_null()
        || out_len != 2
        || (old_len != 0 && old_text.is_null())
        || (next_len != 0 && next_text.is_null())
    {
        return STATUS_REQUEST_ERROR;
    }
    // SAFETY: Caller passes writable `out_words` storage with `out_len == 2`.
    unsafe { slice::from_raw_parts_mut(out_words, 2).fill(0) };
    if old_len > MAX_BULLET_LOSS_UNITS || next_len > MAX_BULLET_LOSS_UNITS {
        return STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let old_slice = if old_len == 0 {
            &[]
        } else {
            // SAFETY: Request slice is valid and immutable for this synchronous call.
            unsafe { slice::from_raw_parts(old_text, old_len) }
        };
        let next_slice = if next_len == 0 {
            &[]
        } else {
            // SAFETY: Request slice is valid and immutable for this synchronous call.
            unsafe { slice::from_raw_parts(next_text, next_len) }
        };
        let (total, lost) = profile_bullet_loss(old_slice, next_slice);
        // SAFETY: `out_words` points to 2 writable `i32` slots for this synchronous call.
        unsafe { slice::from_raw_parts_mut(out_words, 2).copy_from_slice(&[total, lost]) };
    }));
    match result {
        Ok(()) => STATUS_OK,
        Err(_) => STATUS_PANIC,
    }
}

const OTHER_U16: [u16; 2] = [0x5176, 0x5b83]; // 其它

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Op<'a> {
    Add {
        text: &'a [u16],
        section: Option<&'a [u16]>,
    },
    Remove {
        text: &'a [u16],
    },
    Replace {
        from: &'a [u16],
        to: &'a [u16],
    },
}

#[derive(Debug, Clone, Copy)]
enum RawOp {
    Add {
        text: (usize, usize),
        section: Option<(usize, usize)>,
    },
    Remove {
        text: (usize, usize),
    },
    Replace {
        from: (usize, usize),
        to: (usize, usize),
    },
}

enum ApplyOutcome {
    Ok(Vec<u16>),
    Rejected(Vec<u16>),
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

    fn u8(&mut self) -> Result<u8, i32> {
        Ok(self.take(1)?[0])
    }

    fn u32(&mut self) -> Result<u32, i32> {
        let b = self.take(4)?;
        Ok(u32::from_le_bytes([b[0], b[1], b[2], b[3]]))
    }

    fn i32(&mut self) -> Result<i32, i32> {
        Ok(self.u32()? as i32)
    }

    fn push_utf16_into(&mut self, arena: &mut Vec<u16>) -> Result<(usize, usize), i32> {
        let units = self.u32()? as usize;
        let byte_len = units.checked_mul(2).ok_or(STATUS_REQUEST_ERROR)?;
        let raw = self.take(byte_len)?;
        let start = arena.len();
        arena.reserve(units);
        for chunk in raw.chunks_exact(2) {
            arena.push(u16::from_le_bytes([chunk[0], chunk[1]]));
        }
        Ok((start, arena.len()))
    }

    fn done(&self) -> Result<(), i32> {
        if self.at == self.bytes.len() {
            Ok(())
        } else {
            Err(STATUS_REQUEST_ERROR)
        }
    }
}

struct Output {
    bytes: Vec<u8>,
}

impl Output {
    fn new(op: u32) -> Self {
        let mut out = Self {
            bytes: Vec::with_capacity(64),
        };
        out.u32(MAGIC);
        out.u32(op);
        out
    }

    fn u8(&mut self, value: u8) {
        self.bytes.push(value);
    }

    fn u32(&mut self, value: u32) {
        self.bytes.extend_from_slice(&value.to_le_bytes());
    }

    fn utf16_slice(&mut self, units: &[u16]) -> Result<(), i32> {
        let projected = self
            .bytes
            .len()
            .checked_add(4)
            .and_then(|n| n.checked_add(units.len().saturating_mul(2)))
            .ok_or(STATUS_COMPATIBILITY)?;
        if projected > MAX_RESPONSE_BYTES {
            return Err(STATUS_COMPATIBILITY);
        }
        self.u32(units.len() as u32);
        let mut buf = [0u8; 64];
        for chunk in units.chunks(32) {
            for (i, &unit) in chunk.iter().enumerate() {
                let le = unit.to_le_bytes();
                buf[i * 2] = le[0];
                buf[i * 2 + 1] = le[1];
            }
            self.bytes.extend_from_slice(&buf[..chunk.len() * 2]);
        }
        Ok(())
    }
}

fn dispatch(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    let mut input = Input { bytes, at: 0 };
    if input.u32()? != MAGIC {
        return Err(STATUS_REQUEST_ERROR);
    }
    let op = input.u32()?;
    let mut output = Output::new(op);
    match op {
        OP_PARSE => {
            let mut arena = Vec::with_capacity(bytes.len() / 2);
            let raw_range = input.push_utf16_into(&mut arena)?;
            input.done()?;
            let ops = parse_ops(&arena[raw_range.0..raw_range.1])?;
            output.u32(ops.len() as u32);
            for item in &ops {
                match item {
                    Op::Add { text, section } => {
                        output.u8(KIND_ADD);
                        output.utf16_slice(text)?;
                        match section {
                            Some(sec) => {
                                output.u8(1);
                                output.utf16_slice(sec)?;
                            }
                            None => output.u8(0),
                        }
                    }
                    Op::Remove { text } => {
                        output.u8(KIND_REMOVE);
                        output.utf16_slice(text)?;
                    }
                    Op::Replace { from, to } => {
                        output.u8(KIND_REPLACE);
                        output.utf16_slice(from)?;
                        output.utf16_slice(to)?;
                    }
                }
            }
        }
        OP_APPLY => {
            let max_length = input.i32()?;
            let mut arena = Vec::with_capacity(bytes.len() / 2);
            let old_range = input.push_utf16_into(&mut arena)?;
            let op_count = input.u32()? as usize;
            if op_count > MAX_OPS || op_count > (input.bytes.len() - input.at) / 5 {
                return Err(if op_count > MAX_OPS {
                    STATUS_COMPATIBILITY
                } else {
                    STATUS_REQUEST_ERROR
                });
            }
            let mut raw_ops = Vec::with_capacity(op_count);
            for _ in 0..op_count {
                match input.u8()? {
                    KIND_ADD => {
                        let text = input.push_utf16_into(&mut arena)?;
                        let section = match input.u8()? {
                            0 => None,
                            1 => Some(input.push_utf16_into(&mut arena)?),
                            _ => return Err(STATUS_REQUEST_ERROR),
                        };
                        raw_ops.push(RawOp::Add { text, section });
                    }
                    KIND_REMOVE => {
                        raw_ops.push(RawOp::Remove {
                            text: input.push_utf16_into(&mut arena)?,
                        });
                    }
                    KIND_REPLACE => {
                        let from = input.push_utf16_into(&mut arena)?;
                        let to = input.push_utf16_into(&mut arena)?;
                        raw_ops.push(RawOp::Replace { from, to });
                    }
                    _ => return Err(STATUS_REQUEST_ERROR),
                }
            }
            input.done()?;
            let ops: Vec<Op<'_>> = raw_ops
                .iter()
                .map(|raw| match *raw {
                    RawOp::Add { text, section } => Op::Add {
                        text: &arena[text.0..text.1],
                        section: section.map(|r| &arena[r.0..r.1]),
                    },
                    RawOp::Remove { text } => Op::Remove {
                        text: &arena[text.0..text.1],
                    },
                    RawOp::Replace { from, to } => Op::Replace {
                        from: &arena[from.0..from.1],
                        to: &arena[to.0..to.1],
                    },
                })
                .collect();
            match apply_ops(&arena[old_range.0..old_range.1], &ops, max_length) {
                ApplyOutcome::Ok(text) => {
                    output.u8(1);
                    output.utf16_slice(&text)?;
                }
                ApplyOutcome::Rejected(reason) => {
                    output.u8(0);
                    output.utf16_slice(&reason)?;
                }
            }
        }
        _ => return Err(STATUS_REQUEST_ERROR),
    }
    Ok(output.bytes)
}

#[inline]
fn trim_u16(mut s: &[u16]) -> &[u16] {
    while let Some(&first) = s.first() {
        if first <= 0x0020 {
            s = &s[1..];
        } else {
            break;
        }
    }
    while let Some(&last) = s.last() {
        if last <= 0x0020 {
            s = &s[..s.len() - 1];
        } else {
            break;
        }
    }
    s
}

#[inline]
fn is_java_char_whitespace(unit: u16) -> bool {
    if unit < 0x80 {
        return matches!(unit, 0x0009..=0x000D | 0x001C..=0x0020);
    }
    matches!(
        unit,
        0x1680 | 0x2000..=0x2006 | 0x2008..=0x200A | 0x2028 | 0x2029 | 0x205F | 0x3000
    )
}

#[inline]
fn trim_ws_u16(mut s: &[u16]) -> &[u16] {
    while let Some(&first) = s.first() {
        if is_java_char_whitespace(first) {
            s = &s[1..];
        } else {
            break;
        }
    }
    while let Some(&last) = s.last() {
        if is_java_char_whitespace(last) {
            s = &s[..s.len() - 1];
        } else {
            break;
        }
    }
    s
}

struct LinesU16Iter<'a> {
    rest: &'a [u16],
    done: bool,
}

impl<'a> Iterator for LinesU16Iter<'a> {
    type Item = &'a [u16];

    fn next(&mut self) -> Option<Self::Item> {
        if self.done {
            return None;
        }
        if let Some(pos) = self
            .rest
            .iter()
            .position(|&u| u == b'\n' as u16 || u == b'\r' as u16)
        {
            let line = &self.rest[..pos];
            let sep = self.rest[pos];
            let advance = if sep == b'\r' as u16 && self.rest.get(pos + 1) == Some(&(b'\n' as u16))
            {
                2
            } else {
                1
            };
            self.rest = &self.rest[pos + advance..];
            Some(line)
        } else {
            self.done = true;
            Some(self.rest)
        }
    }
}

#[inline]
fn is_ignored_profile_space(unit: u16) -> bool {
    unit == 0x0020 || unit == 0x3000
}

fn strip_ignored_spaces_into(src: &[u16], dst: &mut Vec<u16>) {
    dst.clear();
    for &u in src {
        if !is_ignored_profile_space(u) {
            dst.push(u);
        }
    }
}

pub(crate) fn profile_bullet_loss(old: &[u16], next: &[u16]) -> (i32, i32) {
    let mut total = 0i32;
    let mut lost = 0i32;
    let mut haystack: Option<Vec<u16>> = None;
    let mut needle_buf = Vec::new();

    for line in (LinesU16Iter {
        rest: old,
        done: false,
    }) {
        let trimmed = trim_ws_u16(line);
        let Some(after_prefix) = trimmed.strip_prefix(&PREFIX_MINUS) else {
            continue;
        };
        let bullet = trim_ws_u16(after_prefix);
        if bullet.is_empty() {
            continue;
        }
        total += 1;

        let normalized_next = haystack.get_or_insert_with(|| {
            let mut buf = Vec::with_capacity(next.len());
            strip_ignored_spaces_into(next, &mut buf);
            buf
        });

        let needle: &[u16] = if bullet.iter().any(|&u| is_ignored_profile_space(u)) {
            strip_ignored_spaces_into(bullet, &mut needle_buf);
            &needle_buf
        } else {
            bullet
        };

        if find_u16_subslice(normalized_next, needle).is_none() {
            lost += 1;
        }
    }

    (total, lost)
}

#[inline]
fn is_blank_u16(s: &[u16]) -> bool {
    s.iter().copied().all(is_java_char_whitespace)
}

fn find_u16_subslice(haystack: &[u16], needle: &[u16]) -> Option<usize> {
    if needle.is_empty() {
        return Some(0);
    }
    let first = needle[0];
    let limit = haystack.len().checked_sub(needle.len())?;
    let mut pos = 0usize;
    while pos <= limit {
        let rel = haystack[pos..=limit].iter().position(|&u| u == first)?;
        let idx = pos + rel;
        if &haystack[idx..idx + needle.len()] == needle {
            return Some(idx);
        }
        pos = idx + 1;
    }
    None
}

fn find_u16_char(haystack: &[u16], ch: u16) -> Option<usize> {
    haystack.iter().position(|&u| u == ch)
}

fn push_str_u16(dst: &mut Vec<u16>, s: &str) {
    dst.extend(s.encode_utf16());
}

fn iter_lines_u16(units: &[u16]) -> impl Iterator<Item = &[u16]> {
    LinesU16Iter {
        rest: units,
        done: false,
    }
}

fn parse_ops<'a>(raw: &'a [u16]) -> Result<Vec<Op<'a>>, i32> {
    let mut ops = Vec::new();
    for line in iter_lines_u16(raw) {
        let t = trim_u16(line);
        if t.starts_with(&PREFIX_ADD) {
            let mut body = trim_u16(&t[PREFIX_ADD.len()..]);
            let mut section: Option<&'a [u16]> = None;
            if body.first() == Some(&(b'[' as u16))
                && let Some(close) = find_u16_char(body, b']' as u16)
                && close > 1
            {
                let candidate = trim_u16(&body[1..close]);
                section = if is_blank_u16(candidate) {
                    None
                } else {
                    Some(candidate)
                };
                body = trim_u16(&body[close + 1..]);
            }
            if !body.is_empty() {
                if ops.len() >= MAX_OPS {
                    return Err(STATUS_COMPATIBILITY);
                }
                ops.push(Op::Add {
                    text: body,
                    section,
                });
            }
        } else if t.starts_with(&PREFIX_TILDE) {
            let body = trim_u16(&t[PREFIX_TILDE.len()..]);
            if let Some(arrow) = find_u16_subslice(body, &ARROW_U16)
                && arrow > 0
            {
                let from = trim_u16(&body[..arrow]);
                let to = trim_u16(&body[arrow + 2..]);
                if !from.is_empty() && !to.is_empty() {
                    if ops.len() >= MAX_OPS {
                        return Err(STATUS_COMPATIBILITY);
                    }
                    ops.push(Op::Replace { from, to });
                }
            }
        } else if t.starts_with(&PREFIX_MINUS) {
            let body = trim_u16(&t[PREFIX_MINUS.len()..]);
            if !body.is_empty() {
                if ops.len() >= MAX_OPS {
                    return Err(STATUS_COMPATIBILITY);
                }
                ops.push(Op::Remove { text: body });
            }
        }
    }
    Ok(ops)
}

fn section_index(sections: &[(&[u16], Vec<&[u16]>)], key: &[u16]) -> Option<usize> {
    sections.iter().position(|(name, _)| *name == key)
}

fn get_or_put_section<'a, 'b>(
    sections: &'b mut Vec<(&'a [u16], Vec<&'a [u16]>)>,
    key: &'a [u16],
) -> &'b mut Vec<&'a [u16]> {
    if let Some(idx) = section_index(sections, key) {
        return &mut sections[idx].1;
    }
    sections.push((key, Vec::new()));
    let last = sections.len() - 1;
    &mut sections[last].1
}

fn parse_sections<'a>(old: &'a [u16], other: &'a [u16]) -> Vec<(&'a [u16], Vec<&'a [u16]>)> {
    let mut sections: Vec<(&'a [u16], Vec<&'a [u16]>)> = vec![(other, Vec::new())];
    let mut current: &'a [u16] = other;
    for line in iter_lines_u16(old) {
        let t = trim_u16(line);
        if t.starts_with(&PREFIX_SECTION) {
            let heading = trim_u16(&t[PREFIX_SECTION.len()..]);
            current = if is_blank_u16(heading) {
                other
            } else {
                heading
            };
            let _ = get_or_put_section(&mut sections, current);
        } else if t.starts_with(&PREFIX_MINUS) {
            let body = trim_u16(&t[PREFIX_MINUS.len()..]);
            if !body.is_empty() {
                get_or_put_section(&mut sections, current).push(body);
            }
        }
    }
    sections.retain(|(name, bullets)| !(bullets.is_empty() && *name == other));
    sections
}

fn add_bullet<'a>(
    sections: &mut Vec<(&'a [u16], Vec<&'a [u16]>)>,
    other: &'a [u16],
    text: &'a [u16],
    section: Option<&'a [u16]>,
) {
    let key: &'a [u16] = match section {
        Some(sec) if !is_blank_u16(sec) => sec,
        _ => sections
            .iter()
            .find(|(name, _)| *name != other)
            .map(|&(name, _)| name)
            .unwrap_or(other),
    };
    let list = get_or_put_section(sections, key);
    if !list.iter().any(|&existing| existing == text) {
        list.push(text);
    }
}

fn remove_bullet(sections: &mut [(&[u16], Vec<&[u16]>)], text: &[u16]) -> bool {
    let mut matched_idx: Option<usize> = None;
    let mut hit_count = 0usize;
    for (idx, (_, bullets)) in sections.iter().enumerate() {
        if bullets.iter().any(|&b| b == text) {
            matched_idx = Some(idx);
            hit_count += 1;
            if hit_count > 1 {
                return false;
            }
        }
    }
    if hit_count != 1 {
        return false;
    }
    let idx = matched_idx.unwrap();
    if let Some(pos) = sections[idx].1.iter().position(|&b| b == text) {
        sections[idx].1.remove(pos);
        true
    } else {
        false
    }
}

fn replace_bullet<'a>(
    sections: &mut [(&'a [u16], Vec<&'a [u16]>)],
    from: &[u16],
    to: &'a [u16],
) -> bool {
    for (_, bullets) in sections.iter_mut() {
        if let Some(pos) = bullets.iter().position(|&b| b == from) {
            bullets[pos] = to;
            return true;
        }
    }
    false
}

fn render_sections(sections: &[(&[u16], Vec<&[u16]>)], other: &[u16]) -> Vec<u16> {
    let mut estimate = 0usize;
    for (name, bullets) in sections {
        if bullets.is_empty() {
            continue;
        }
        if estimate > 0 {
            estimate += 1;
        }
        if *name != other {
            estimate += PREFIX_SECTION.len() + name.len() + 1;
        }
        for bullet in bullets {
            estimate += PREFIX_MINUS.len() + bullet.len() + 1;
        }
    }
    let mut out = Vec::with_capacity(estimate);
    for (name, bullets) in sections {
        if bullets.is_empty() {
            continue;
        }
        if !out.is_empty() {
            out.push(b'\n' as u16);
        }
        if *name != other {
            out.extend_from_slice(&PREFIX_SECTION);
            out.extend_from_slice(name);
            out.push(b'\n' as u16);
        }
        for bullet in bullets {
            out.extend_from_slice(&PREFIX_MINUS);
            out.extend_from_slice(bullet);
            out.push(b'\n' as u16);
        }
    }
    let trimmed = trim_u16(&out);
    if trimmed.is_empty() {
        return Vec::new();
    }
    let start = (trimmed.as_ptr() as usize - out.as_ptr() as usize) / std::mem::size_of::<u16>();
    let len = trimmed.len();
    if start > 0 {
        out.copy_within(start..start + len, 0);
    }
    out.truncate(len);
    out
}

fn apply_ops<'a>(old: &'a [u16], ops: &[Op<'a>], max_length: i32) -> ApplyOutcome {
    let mut sections = parse_sections(old, &OTHER_U16);
    let mut rejected = Vec::new();
    let mut rejected_count = 0usize;
    for op in ops {
        match *op {
            Op::Add { text, section } => {
                add_bullet(&mut sections, &OTHER_U16, text, section);
            }
            Op::Remove { text } => {
                if !remove_bullet(&mut sections, text) {
                    if rejected_count > 0 {
                        rejected.push(0xff1b); // '；'
                    }
                    push_str_u16(&mut rejected, "找不到要删的条目「");
                    rejected.extend_from_slice(text);
                    rejected.push(0x300d); // '」'
                    rejected_count += 1;
                }
            }
            Op::Replace { from, to } => {
                if !replace_bullet(&mut sections, from, to) {
                    if rejected_count > 0 {
                        rejected.push(0xff1b); // '；'
                    }
                    push_str_u16(&mut rejected, "找不到要改的条目「");
                    rejected.extend_from_slice(from);
                    rejected.push(0x300d); // '」'
                    rejected_count += 1;
                }
            }
        }
    }
    if rejected_count > 0 {
        push_str_u16(
            &mut rejected,
            "。请让「-」与「~」里的旧条目与现有画像逐字一致（先 profile_read 看一眼）。",
        );
        return ApplyOutcome::Rejected(rejected);
    }
    let rendered = render_sections(&sections, &OTHER_U16);
    if max_length < 0 || rendered.len() > max_length as usize {
        let mut msg = Vec::with_capacity(24);
        push_str_u16(&mut msg, &format!("应用后超过 {max_length} 字，未保存"));
        return ApplyOutcome::Rejected(msg);
    }
    ApplyOutcome::Ok(rendered)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn u16s(s: &str) -> Vec<u16> {
        s.encode_utf16().collect()
    }

    fn from_u16(units: &[u16]) -> String {
        String::from_utf16(units).unwrap()
    }

    #[test]
    fn parse_handles_sections_replacements_removals_and_noise() {
        let raw = u16s(
            "好的，说明如下：\r\n+ [兴趣爱好] 喜欢骑行\r\n+ 说话简短\n- 旧习惯\n~ A => B\n+ [] 空节",
        );
        let ops = parse_ops(&raw).unwrap();
        assert_eq!(ops.len(), 5);
        assert_eq!(
            ops[0],
            Op::Add {
                text: &u16s("喜欢骑行"),
                section: Some(&u16s("兴趣爱好")),
            }
        );
        assert_eq!(
            ops[1],
            Op::Add {
                text: &u16s("说话简短"),
                section: None,
            }
        );
        assert_eq!(
            ops[2],
            Op::Remove {
                text: &u16s("旧习惯"),
            }
        );
        assert_eq!(
            ops[3],
            Op::Replace {
                from: &u16s("A"),
                to: &u16s("B"),
            }
        );
        assert_eq!(
            ops[4],
            Op::Add {
                text: &u16s("[] 空节"),
                section: None,
            }
        );
    }

    #[test]
    fn apply_rejects_whole_batch_on_duplicate_or_missing_remove() {
        let old = u16s("### 沟通风格与语气偏好\n- 说话简短\n### 兴趣爱好\n- 玩键盘\n- 说话简短");
        let ops_raw = u16s("+ 新增\n- 说话简短\n- 不存在");
        let ops = parse_ops(&ops_raw).unwrap();
        match apply_ops(&old, &ops, 8000) {
            ApplyOutcome::Rejected(reason) => {
                let text = from_u16(&reason);
                assert!(text.contains("找不到要删的条目「说话简短」；找不到要删的条目「不存在」"));
            }
            ApplyOutcome::Ok(_) => panic!("expected rejection"),
        }
    }

    #[test]
    fn apply_replaces_in_place_and_enforces_utf16_max_length() {
        let old = u16s("### 沟通风格\n- 说话简短\n- 先给结论");
        let ops_raw = u16s("~ 说话简短 => 说话非常简短\n+ [兴趣] 骑行");
        let ops = parse_ops(&ops_raw).unwrap();
        match apply_ops(&old, &ops, 8000) {
            ApplyOutcome::Ok(out) => {
                assert_eq!(
                    from_u16(&out),
                    "### 沟通风格\n- 说话非常简短\n- 先给结论\n\n### 兴趣\n- 骑行"
                );
            }
            ApplyOutcome::Rejected(r) => panic!("unexpected rejection: {}", from_u16(&r)),
        }
        assert!(matches!(
            apply_ops(&old, &ops, 10),
            ApplyOutcome::Rejected(_)
        ));
    }

    #[test]
    fn bullet_loss_matches_kotlin_trim_and_space_folding_rules() {
        let old = u16s(
            "### 沟通风格\r\n  -  喜欢\u{3000}先看 结论\t\n- 说话 简短\n- 说话 简短\n- \u{3000} \n- 保留\t制表符\n- 保留\u{00A0}空格\n- 带表情😀\n- 其它说明",
        );
        let next = u16s(
            "### 沟通风格\n- 喜欢先看结论\n- 说话　简短\n- 保留制表符\n- 保留空格\n- 带表情 😀",
        );
        assert_eq!(profile_bullet_loss(&old, &next), (7, 3));

        let old_arr = old;
        let next_arr = next;
        let mut out = [-1i32; 2];
        let status = unsafe {
            sx_profile_bullet_loss(
                old_arr.as_ptr(),
                old_arr.len(),
                next_arr.as_ptr(),
                next_arr.len(),
                out.as_mut_ptr(),
                out.len(),
            )
        };
        assert_eq!(status, STATUS_OK);
        assert_eq!(out, [7, 3]);

        let mut empty_out = [-1i32; 2];
        assert_eq!(
            unsafe {
                sx_profile_bullet_loss(
                    std::ptr::null(),
                    0,
                    next_arr.as_ptr(),
                    next_arr.len(),
                    empty_out.as_mut_ptr(),
                    empty_out.len(),
                )
            },
            STATUS_OK
        );
        assert_eq!(empty_out, [0, 0]);
        assert_eq!(
            unsafe {
                sx_profile_bullet_loss(
                    std::ptr::null(),
                    1,
                    next_arr.as_ptr(),
                    next_arr.len(),
                    empty_out.as_mut_ptr(),
                    empty_out.len(),
                )
            },
            STATUS_REQUEST_ERROR
        );
        assert_eq!(
            unsafe {
                sx_profile_bullet_loss(
                    old_arr.as_ptr(),
                    MAX_BULLET_LOSS_UNITS + 1,
                    next_arr.as_ptr(),
                    next_arr.len(),
                    empty_out.as_mut_ptr(),
                    empty_out.len(),
                )
            },
            STATUS_COMPATIBILITY
        );
    }

    #[test]
    fn arena_dispatch_matches_multi_section_ops_and_rejections() {
        let mut parse_req = Output::new(OP_PARSE);
        parse_req
            .utf16_slice(&u16s("+ 默认分组条目\n+ [习惯] 晚睡\n~ 旧 => 新\n- 删除\n"))
            .unwrap();
        let parse_resp = dispatch(&parse_req.bytes).unwrap();
        let mut out = Input {
            bytes: &parse_resp,
            at: 8,
        };
        assert_eq!(out.u32().unwrap(), 4);

        // Apply multi-op request via OP_APPLY single-arena wire path.
        let mut apply_req = Output::new(OP_APPLY);
        apply_req.u32(8000);
        apply_req
            .utf16_slice(&u16s("- 散落条\n### 沟通\n- 旧条目\n"))
            .unwrap();
        apply_req.u32(4); // 4 ops: + unsectioned, + new section, ~ replace, - missing
        apply_req.u8(KIND_ADD);
        apply_req.utf16_slice(&u16s("补充条")).unwrap();
        apply_req.u8(0);
        apply_req.u8(KIND_ADD);
        apply_req.utf16_slice(&u16s("新节条目")).unwrap();
        apply_req.u8(1);
        apply_req.utf16_slice(&u16s("偏好")).unwrap();
        apply_req.u8(KIND_REPLACE);
        apply_req.utf16_slice(&u16s("旧条目")).unwrap();
        apply_req.utf16_slice(&u16s("新条目")).unwrap();
        apply_req.u8(KIND_REMOVE);
        apply_req.utf16_slice(&u16s("散落条")).unwrap();

        let apply_resp = dispatch(&apply_req.bytes).unwrap();
        let mut aout = Input {
            bytes: &apply_resp,
            at: 8,
        };
        assert_eq!(aout.u8().unwrap(), 1);
        let mut arena = Vec::new();
        let text_range = aout.push_utf16_into(&mut arena).unwrap();
        assert!(aout.done().is_ok());
        assert_eq!(
            from_u16(&arena[text_range.0..text_range.1]),
            "### 沟通\n- 新条目\n- 补充条\n\n### 偏好\n- 新节条目"
        );
    }
}
