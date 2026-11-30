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

#[derive(Debug, Clone, PartialEq, Eq)]
enum Op {
    Add {
        text: Vec<u16>,
        section: Option<Vec<u16>>,
    },
    Remove {
        text: Vec<u16>,
    },
    Replace {
        from: Vec<u16>,
        to: Vec<u16>,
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

    fn utf16_vec(&mut self) -> Result<Vec<u16>, i32> {
        let units = self.u32()? as usize;
        let byte_len = units.checked_mul(2).ok_or(STATUS_REQUEST_ERROR)?;
        let raw = self.take(byte_len)?;
        let mut out = Vec::with_capacity(units);
        for chunk in raw.chunks_exact(2) {
            out.push(u16::from_le_bytes([chunk[0], chunk[1]]));
        }
        Ok(out)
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
        for &unit in units {
            self.bytes.extend_from_slice(&unit.to_le_bytes());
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
            let raw = input.utf16_vec()?;
            input.done()?;
            let ops = parse_ops(&raw)?;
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
            let old = input.utf16_vec()?;
            let op_count = input.u32()? as usize;
            if op_count > MAX_OPS || op_count > (input.bytes.len() - input.at) / 5 {
                return Err(if op_count > MAX_OPS {
                    STATUS_COMPATIBILITY
                } else {
                    STATUS_REQUEST_ERROR
                });
            }
            let mut ops = Vec::with_capacity(op_count);
            for _ in 0..op_count {
                match input.u8()? {
                    KIND_ADD => {
                        let text = input.utf16_vec()?;
                        let section = match input.u8()? {
                            0 => None,
                            1 => Some(input.utf16_vec()?),
                            _ => return Err(STATUS_REQUEST_ERROR),
                        };
                        ops.push(Op::Add { text, section });
                    }
                    KIND_REMOVE => {
                        ops.push(Op::Remove {
                            text: input.utf16_vec()?,
                        });
                    }
                    KIND_REPLACE => {
                        let from = input.utf16_vec()?;
                        let to = input.utf16_vec()?;
                        ops.push(Op::Replace { from, to });
                    }
                    _ => return Err(STATUS_REQUEST_ERROR),
                }
            }
            input.done()?;
            match apply_ops(&old, &ops, max_length) {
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
    matches!(
        unit,
        0x0009..=0x000D
            | 0x001C..=0x0020
            | 0x1680
            | 0x2000..=0x2006
            | 0x2008..=0x200A
            | 0x2028
            | 0x2029
            | 0x205F
            | 0x3000
    )
}

#[inline]
fn is_blank_u16(s: &[u16]) -> bool {
    s.iter().copied().all(is_java_char_whitespace)
}

fn find_u16_subslice(haystack: &[u16], needle: &[u16]) -> Option<usize> {
    if needle.is_empty() {
        return Some(0);
    }
    haystack.windows(needle.len()).position(|w| w == needle)
}

fn find_u16_char(haystack: &[u16], ch: u16) -> Option<usize> {
    haystack.iter().position(|&u| u == ch)
}

fn push_str_u16(dst: &mut Vec<u16>, s: &str) {
    dst.extend(s.encode_utf16());
}

fn str_to_u16(s: &str) -> Vec<u16> {
    s.encode_utf16().collect()
}

fn lines_u16(units: &[u16]) -> Vec<&[u16]> {
    let mut lines = Vec::new();
    let mut start = 0usize;
    let mut i = 0usize;
    while i < units.len() {
        let u = units[i];
        if u == b'\n' as u16 {
            lines.push(&units[start..i]);
            i += 1;
            start = i;
        } else if u == b'\r' as u16 {
            lines.push(&units[start..i]);
            if i + 1 < units.len() && units[i + 1] == b'\n' as u16 {
                i += 2;
            } else {
                i += 1;
            }
            start = i;
        } else {
            i += 1;
        }
    }
    if start < units.len() || units.is_empty() {
        lines.push(&units[start..]);
    } else if matches!(units.last(), Some(&u) if u == b'\n' as u16 || u == b'\r' as u16) {
        lines.push(&[]);
    }
    lines
}

fn parse_ops(raw: &[u16]) -> Result<Vec<Op>, i32> {
    let mut ops = Vec::new();
    for line in lines_u16(raw) {
        let t = trim_u16(line);
        if t.starts_with(&PREFIX_ADD) {
            let mut body = trim_u16(&t[PREFIX_ADD.len()..]);
            let mut section: Option<Vec<u16>> = None;
            if body.first() == Some(&(b'[' as u16))
                && let Some(close) = find_u16_char(body, b']' as u16)
                && close > 1
            {
                let candidate = trim_u16(&body[1..close]);
                section = if is_blank_u16(candidate) {
                    None
                } else {
                    Some(candidate.to_vec())
                };
                body = trim_u16(&body[close + 1..]);
            }
            if !body.is_empty() {
                if ops.len() >= MAX_OPS {
                    return Err(STATUS_COMPATIBILITY);
                }
                ops.push(Op::Add {
                    text: body.to_vec(),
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
                    ops.push(Op::Replace {
                        from: from.to_vec(),
                        to: to.to_vec(),
                    });
                }
            }
        } else if t.starts_with(&PREFIX_MINUS) {
            let body = trim_u16(&t[PREFIX_MINUS.len()..]);
            if !body.is_empty() {
                if ops.len() >= MAX_OPS {
                    return Err(STATUS_COMPATIBILITY);
                }
                ops.push(Op::Remove {
                    text: body.to_vec(),
                });
            }
        }
    }
    Ok(ops)
}

fn section_index(sections: &[(Vec<u16>, Vec<Vec<u16>>)], key: &[u16]) -> Option<usize> {
    sections.iter().position(|(name, _)| name.as_slice() == key)
}

fn get_or_put_section<'a>(
    sections: &'a mut Vec<(Vec<u16>, Vec<Vec<u16>>)>,
    key: &[u16],
) -> &'a mut Vec<Vec<u16>> {
    if let Some(idx) = section_index(sections, key) {
        return &mut sections[idx].1;
    }
    sections.push((key.to_vec(), Vec::new()));
    let last = sections.len() - 1;
    &mut sections[last].1
}

fn parse_sections(old: &[u16], other: &[u16]) -> Vec<(Vec<u16>, Vec<Vec<u16>>)> {
    let mut sections: Vec<(Vec<u16>, Vec<Vec<u16>>)> = vec![(other.to_vec(), Vec::new())];
    let mut current: Vec<u16> = other.to_vec();
    for line in lines_u16(old) {
        let t = trim_u16(line);
        if t.starts_with(&PREFIX_SECTION) {
            let heading = trim_u16(&t[PREFIX_SECTION.len()..]);
            current = if is_blank_u16(heading) {
                other.to_vec()
            } else {
                heading.to_vec()
            };
            let _ = get_or_put_section(&mut sections, &current);
        } else if t.starts_with(&PREFIX_MINUS) {
            let body = trim_u16(&t[PREFIX_MINUS.len()..]);
            if !body.is_empty() {
                get_or_put_section(&mut sections, &current).push(body.to_vec());
            }
        }
    }
    sections.retain(|(name, bullets)| !(bullets.is_empty() && name.as_slice() == other));
    sections
}

fn add_bullet(
    sections: &mut Vec<(Vec<u16>, Vec<Vec<u16>>)>,
    other: &[u16],
    text: &[u16],
    section: Option<&[u16]>,
) {
    let key: Vec<u16> = match section {
        Some(sec) if !is_blank_u16(sec) => sec.to_vec(),
        _ => sections
            .iter()
            .find(|(name, _)| name.as_slice() != other)
            .map(|(name, _)| name.clone())
            .unwrap_or_else(|| other.to_vec()),
    };
    let list = get_or_put_section(sections, &key);
    if !list.iter().any(|existing| existing.as_slice() == text) {
        list.push(text.to_vec());
    }
}

fn remove_bullet(sections: &mut [(Vec<u16>, Vec<Vec<u16>>)], text: &[u16]) -> bool {
    let mut matched_idx: Option<usize> = None;
    let mut hit_count = 0usize;
    for (idx, (_, bullets)) in sections.iter().enumerate() {
        if bullets.iter().any(|b| b.as_slice() == text) {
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
    if let Some(pos) = sections[idx].1.iter().position(|b| b.as_slice() == text) {
        sections[idx].1.remove(pos);
        true
    } else {
        false
    }
}

fn replace_bullet(sections: &mut [(Vec<u16>, Vec<Vec<u16>>)], from: &[u16], to: &[u16]) -> bool {
    for (_, bullets) in sections.iter_mut() {
        if let Some(pos) = bullets.iter().position(|b| b.as_slice() == from) {
            bullets[pos] = to.to_vec();
            return true;
        }
    }
    false
}

fn render_sections(sections: &[(Vec<u16>, Vec<Vec<u16>>)], other: &[u16]) -> Vec<u16> {
    let mut out = Vec::new();
    for (name, bullets) in sections {
        if bullets.is_empty() {
            continue;
        }
        if !out.is_empty() {
            out.push(b'\n' as u16);
        }
        if name.as_slice() != other {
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
    trim_u16(&out).to_vec()
}

fn apply_ops(old: &[u16], ops: &[Op], max_length: i32) -> ApplyOutcome {
    let other = str_to_u16("其它");
    let mut sections = parse_sections(old, &other);
    let mut rejected: Vec<Vec<u16>> = Vec::new();
    for op in ops {
        match op {
            Op::Add { text, section } => {
                add_bullet(&mut sections, &other, text, section.as_deref());
            }
            Op::Remove { text } => {
                if !remove_bullet(&mut sections, text) {
                    let mut msg = str_to_u16("找不到要删的条目「");
                    msg.extend_from_slice(text);
                    push_str_u16(&mut msg, "」");
                    rejected.push(msg);
                }
            }
            Op::Replace { from, to } => {
                if !replace_bullet(&mut sections, from, to) {
                    let mut msg = str_to_u16("找不到要改的条目「");
                    msg.extend_from_slice(from);
                    push_str_u16(&mut msg, "」");
                    rejected.push(msg);
                }
            }
        }
    }
    if !rejected.is_empty() {
        let mut out = Vec::new();
        let sep = str_to_u16("；");
        for (idx, item) in rejected.iter().enumerate() {
            if idx > 0 {
                out.extend_from_slice(&sep);
            }
            out.extend_from_slice(item);
        }
        push_str_u16(
            &mut out,
            "。请让「-」与「~」里的旧条目与现有画像逐字一致（先 profile_read 看一眼）。",
        );
        return ApplyOutcome::Rejected(out);
    }
    let rendered = render_sections(&sections, &other);
    if max_length < 0 || rendered.len() > max_length as usize {
        let msg = format!("应用后超过 {max_length} 字，未保存");
        return ApplyOutcome::Rejected(str_to_u16(&msg));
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
                text: u16s("喜欢骑行"),
                section: Some(u16s("兴趣爱好")),
            }
        );
        assert_eq!(
            ops[1],
            Op::Add {
                text: u16s("说话简短"),
                section: None,
            }
        );
        assert_eq!(
            ops[2],
            Op::Remove {
                text: u16s("旧习惯"),
            }
        );
        assert_eq!(
            ops[3],
            Op::Replace {
                from: u16s("A"),
                to: u16s("B"),
            }
        );
        assert_eq!(
            ops[4],
            Op::Add {
                text: u16s("[] 空节"),
                section: None,
            }
        );
    }

    #[test]
    fn apply_rejects_whole_batch_on_duplicate_or_missing_remove() {
        let old = u16s("### 沟通风格与语气偏好\n- 说话简短\n### 兴趣爱好\n- 玩键盘\n- 说话简短");
        let ops = parse_ops(&u16s("+ 新增\n- 说话简短\n- 不存在")).unwrap();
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
        let ops = parse_ops(&u16s("~ 说话简短 => 说话非常简短\n+ [兴趣] 骑行")).unwrap();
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
}
