//! Bounded single-pass parser for `uiautomator dump` XML and `dumpsys window` focus lines.

use crate::{
    STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer, Utf16Buffer, java_whitespace,
};
use std::borrow::Cow;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use std::slice;

const MAGIC: u32 = 0x3155_5853; // "SXU1"
const STATUS_EMPTY: i32 = 1;
const COMPATIBILITY: i32 = 4;
const MAX_UNITS: usize = 4 * 1024 * 1024;
const MAX_PATH_BYTES: usize = 16 * 1024;
const MAX_OUTPUT_BYTES: usize = 16 * 1024 * 1024;

#[derive(Debug, PartialEq, Eq)]
pub struct UiNode<'a> {
    pub cls: &'a [u16],
    pub text: Cow<'a, [u16]>,
    pub desc: Cow<'a, [u16]>,
    pub left: i32,
    pub top: i32,
    pub right: i32,
    pub bottom: i32,
    pub clickable: bool,
    pub scrollable: bool,
    pub editable: bool,
    pub id: &'a [u16],
}

/// # Safety
/// `xml` must reference `len` readable UTF-16 units and `output` must be writable for this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_ui_dump_parse(
    xml: *const u16,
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
    if len > MAX_UNITS || (len != 0 && xml.is_null()) {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let units = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(xml, len) }
        };
        let bytes = parse_ui_dump_encoded(units)?;
        let owned = bytes.into_boxed_slice();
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

/// # Safety
/// `dump` must reference `len` readable UTF-16 units and `output` must be writable for this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_ui_focused_package(
    dump: *const u16,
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
    if len > MAX_UNITS || (len != 0 && dump.is_null()) {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let units = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(dump, len) }
        };
        let bytes = focused_package_encoded(units)?;
        let owned = bytes.into_boxed_slice();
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
fn is_java_word(unit: u16) -> bool {
    matches!(unit, 0x30..=0x39 | 0x41..=0x5a | 0x5f | 0x61..=0x7a)
}

#[inline]
fn starts_ascii(haystack: &[u16], at: usize, needle: &[u8]) -> bool {
    let Some(slice) = haystack.get(at..at + needle.len()) else {
        return false;
    };
    slice
        .iter()
        .zip(needle.iter())
        .all(|(&unit, &byte)| unit == u16::from(byte))
}

#[inline]
fn find_ascii(haystack: &[u16], mut at: usize, needle: &[u8]) -> Option<usize> {
    if needle.is_empty() {
        return Some(at);
    }
    let first = u16::from(needle[0]);
    if needle.len() == 1 {
        let rel = haystack.get(at..)?.iter().position(|&unit| unit == first)?;
        return Some(at + rel);
    }
    let limit = haystack.len().checked_sub(needle.len())?;
    while at <= limit {
        let rel = haystack[at..=limit]
            .iter()
            .position(|&unit| unit == first)?;
        let idx = at + rel;
        if starts_ascii(haystack, idx, needle) {
            return Some(idx);
        }
        at = idx + 1;
    }
    None
}

#[inline]
fn quoted_value_at<'a>(tag: &'a [u16], pos: usize, prefix_len: usize) -> Option<&'a [u16]> {
    let start = pos + prefix_len;
    let rel_end = tag[start..]
        .iter()
        .position(|&unit| unit == u16::from(b'"'))?;
    Some(&tag[start..start + rel_end])
}

#[inline]
fn parse_bounds_at(tag: &[u16], pos: usize) -> Option<Option<[i32; 4]>> {
    let mut cursor = pos + 9; // bounds="[
    let (_, s1, e1) = parse_signed_digits(tag, &mut cursor)?;
    if tag.get(cursor) != Some(&u16::from(b',')) {
        return None;
    }
    cursor += 1;
    let (_, s2, e2) = parse_signed_digits(tag, &mut cursor)?;
    if !starts_ascii(tag, cursor, b"][") {
        return None;
    }
    cursor += 2;
    let (_, s3, e3) = parse_signed_digits(tag, &mut cursor)?;
    if tag.get(cursor) != Some(&u16::from(b',')) {
        return None;
    }
    cursor += 1;
    let (_, s4, e4) = parse_signed_digits(tag, &mut cursor)?;
    if !starts_ascii(tag, cursor, b"]\"") {
        return None;
    }
    // First syntactically valid bounds="[..][..]" owns the parse; overflowing digits reject the node.
    let parsed = (|| {
        Some([
            parse_i32_token(&tag[s1..e1])?,
            parse_i32_token(&tag[s2..e2])?,
            parse_i32_token(&tag[s3..e3])?,
            parse_i32_token(&tag[s4..e4])?,
        ])
    })();
    Some(parsed)
}

fn parse_signed_digits(slice: &[u16], at: &mut usize) -> Option<(bool, usize, usize)> {
    let mut idx = *at;
    if idx < slice.len() && slice[idx] == u16::from(b'-') {
        idx += 1;
    }
    let digit_start = idx;
    while idx < slice.len() && (u16::from(b'0')..=u16::from(b'9')).contains(&slice[idx]) {
        idx += 1;
    }
    if idx == digit_start {
        return None;
    }
    let end = idx;
    let start = *at;
    *at = idx;
    Some((true, start, end))
}

fn parse_i32_token(slice: &[u16]) -> Option<i32> {
    if slice.is_empty() {
        return None;
    }
    let (negative, digits) = if slice[0] == u16::from(b'-') {
        if slice.len() == 1 {
            return None;
        }
        (true, &slice[1..])
    } else {
        (false, slice)
    };
    let mut acc: i64 = 0;
    for &unit in digits {
        if !(u16::from(b'0')..=u16::from(b'9')).contains(&unit) {
            return None;
        }
        acc = acc * 10 + i64::from(unit - u16::from(b'0'));
        if !negative && acc > i32::MAX as i64 {
            return None;
        }
        if negative && -acc < i32::MIN as i64 {
            return None;
        }
    }
    if negative {
        Some((-acc) as i32)
    } else {
        Some(acc as i32)
    }
}

#[inline]
fn is_kotlin_whitespace_ascii(unit: u16) -> bool {
    matches!(unit, 0x09..=0x0d | 0x1c..=0x20)
}

fn check_trim_end_unit(unit: u16) -> Result<bool, i32> {
    if unit < 0x80 {
        return Ok(is_kotlin_whitespace_ascii(unit));
    }
    if unit == 0x0085 || unit == 0x180e || (0xd800..=0xdfff).contains(&unit) {
        return Err(COMPATIBILITY);
    }
    if let Some(ch) = char::from_u32(u32::from(unit)) {
        if java_whitespace(ch) || ch.is_whitespace() {
            return Ok(true);
        }
    }
    Ok(false)
}

fn trim_units(slice: &[u16]) -> Result<&[u16], i32> {
    let mut start = 0usize;
    let mut end = slice.len();
    while start < end && check_trim_end_unit(slice[start])? {
        start += 1;
    }
    while end > start && check_trim_end_unit(slice[end - 1])? {
        end -= 1;
    }
    Ok(&slice[start..end])
}

fn unescape_and_trim<'a>(raw: &'a [u16]) -> Result<Cow<'a, [u16]>, i32> {
    let amp = u16::from(b'&');
    if !raw.contains(&amp) {
        return Ok(Cow::Borrowed(trim_units(raw)?));
    }
    let mut out = Vec::with_capacity(raw.len());
    let mut i = 0usize;
    while i < raw.len() {
        let unit = raw[i];
        if unit != amp {
            out.push(unit);
            i += 1;
            continue;
        }
        if starts_ascii(raw, i, b"&lt;") {
            out.push(u16::from(b'<'));
            i += 4;
        } else if starts_ascii(raw, i, b"&gt;") {
            out.push(u16::from(b'>'));
            i += 4;
        } else if starts_ascii(raw, i, b"&quot;") {
            out.push(u16::from(b'"'));
            i += 6;
        } else if starts_ascii(raw, i, b"&apos;") {
            out.push(u16::from(b'\''));
            i += 6;
        } else if starts_ascii(raw, i, b"&#10;") {
            out.push(u16::from(b'\n'));
            i += 5;
        } else if starts_ascii(raw, i, b"&amp;") {
            out.push(u16::from(b'&'));
            i += 5;
        } else {
            out.push(unit);
            i += 1;
        }
    }
    let trimmed = trim_units(&out)?;
    if trimmed.is_empty() {
        return Ok(Cow::Borrowed(&[]));
    }
    let start = (trimmed.as_ptr() as usize - out.as_ptr() as usize) / std::mem::size_of::<u16>();
    let len = trimmed.len();
    if start > 0 {
        out.copy_within(start..start + len, 0);
    }
    out.truncate(len);
    Ok(Cow::Owned(out))
}

fn after_last(slice: &[u16], sep: u8) -> &[u16] {
    let target = u16::from(sep);
    match slice.iter().rposition(|&unit| unit == target) {
        Some(pos) => &slice[pos + 1..],
        None => slice,
    }
}

pub fn parse_ui_dump_units<'a>(units: &'a [u16]) -> Result<Vec<UiNode<'a>>, i32> {
    enum BoundsMatch {
        Unseen,
        Valid([i32; 4]),
        Overflow,
    }
    let mut nodes = Vec::with_capacity(64);
    let mut cursor = 0usize;
    let node_prefix = b"<node";
    let close_angle = u16::from(b'>');
    while let Some(pos) = find_ascii(units, cursor, node_prefix) {
        let after_name = pos + node_prefix.len();
        if after_name < units.len() && is_java_word(units[after_name]) {
            cursor = after_name;
            continue;
        }
        let Some(rel_end) = units[after_name..]
            .iter()
            .position(|&unit| unit == close_angle)
        else {
            break;
        };
        let tag_end = after_name + rel_end + 1;
        let tag = &units[pos..tag_end];
        cursor = tag_end;

        let mut bounds = BoundsMatch::Unseen;
        let mut raw_text: Option<&[u16]> = None;
        let mut raw_desc: Option<&[u16]> = None;
        let mut raw_class: Option<&[u16]> = None;
        let mut raw_id: Option<&[u16]> = None;
        let mut clickable = false;
        let mut scrollable = false;
        let mut editable = false;

        // Scan each `<node ...>` tag once rather than 8 separate attribute passes.
        for attr_at in node_prefix.len()..tag.len() {
            if is_java_word(tag[attr_at - 1]) {
                continue;
            }
            match tag[attr_at] {
                0x62 => {
                    // 'b' -> bounds="[..."
                    if matches!(bounds, BoundsMatch::Unseen)
                        && starts_ascii(tag, attr_at, b"bounds=\"[")
                        && let Some(parsed) = parse_bounds_at(tag, attr_at)
                    {
                        bounds = match parsed {
                            Some(coords) => BoundsMatch::Valid(coords),
                            None => {
                                bounds = BoundsMatch::Overflow;
                                break;
                            }
                        };
                    }
                }
                0x74 => {
                    // 't' -> text="..."
                    if raw_text.is_none() && starts_ascii(tag, attr_at, b"text=\"") {
                        raw_text = quoted_value_at(tag, attr_at, 6);
                    }
                }
                0x63 => {
                    // 'c' -> content-desc="..." | clickable="true" | class="..."
                    if raw_desc.is_none() && starts_ascii(tag, attr_at, b"content-desc=\"") {
                        raw_desc = quoted_value_at(tag, attr_at, 14);
                    } else if !clickable && starts_ascii(tag, attr_at, b"clickable=\"true\"") {
                        clickable = true;
                    } else if (!editable || raw_class.is_none())
                        && starts_ascii(tag, attr_at, b"class=\"")
                        && let Some(value) = quoted_value_at(tag, attr_at, 7)
                    {
                        if raw_class.is_none() {
                            raw_class = Some(value);
                        }
                        if !editable
                            && (find_ascii(value, 0, b"EditText").is_some()
                                || find_ascii(value, 0, b"AutoCompleteTextView").is_some())
                        {
                            editable = true;
                        }
                    }
                }
                0x73 => {
                    // 's' -> scrollable="true"
                    if !scrollable && starts_ascii(tag, attr_at, b"scrollable=\"true\"") {
                        scrollable = true;
                    }
                }
                0x72 => {
                    // 'r' -> resource-id="..."
                    if raw_id.is_none() && starts_ascii(tag, attr_at, b"resource-id=\"") {
                        raw_id = quoted_value_at(tag, attr_at, 13);
                    }
                }
                _ => {}
            }
        }

        let BoundsMatch::Valid([left, top, right, bottom]) = bounds else {
            continue;
        };
        if right <= left || bottom <= top {
            continue;
        }
        let text = match raw_text {
            Some(raw) => unescape_and_trim(raw)?,
            None => Cow::Borrowed(&[][..]),
        };
        let desc = match raw_desc {
            Some(raw) => unescape_and_trim(raw)?,
            None => Cow::Borrowed(&[][..]),
        };
        if text.is_empty() && desc.is_empty() && !clickable && !scrollable && !editable {
            continue;
        }
        let cls = raw_class.map(|raw| after_last(raw, b'.')).unwrap_or(&[]);
        let id = raw_id.map(|raw| after_last(raw, b'/')).unwrap_or(&[]);

        nodes.push(UiNode {
            cls,
            text,
            desc,
            left,
            top,
            right,
            bottom,
            clickable,
            scrollable,
            editable,
            id,
        });
    }
    Ok(nodes)
}

fn push_u32(out: &mut Vec<u8>, value: u32) -> Result<(), i32> {
    if out.len() + 4 > MAX_OUTPUT_BYTES {
        return Err(COMPATIBILITY);
    }
    out.extend_from_slice(&value.to_le_bytes());
    Ok(())
}

fn push_u16_slice(out: &mut Vec<u8>, slice: &[u16]) -> Result<(), i32> {
    let needed = 4 + slice.len().saturating_mul(2);
    if out.len() + needed > MAX_OUTPUT_BYTES {
        return Err(COMPATIBILITY);
    }
    out.reserve(needed);
    out.extend_from_slice(&(slice.len() as u32).to_le_bytes());
    if slice.is_empty() {
        return Ok(());
    }
    let mut buf = [0u8; 64];
    for chunk in slice.chunks(32) {
        for (idx, &unit) in chunk.iter().enumerate() {
            let le = unit.to_le_bytes();
            buf[idx * 2] = le[0];
            buf[idx * 2 + 1] = le[1];
        }
        out.extend_from_slice(&buf[..chunk.len() * 2]);
    }
    Ok(())
}

pub fn parse_ui_dump_encoded(units: &[u16]) -> Result<Vec<u8>, i32> {
    let nodes = parse_ui_dump_units(units)?;
    let approx = 8 + nodes
        .iter()
        .map(|node| 36 + (node.cls.len() + node.text.len() + node.desc.len() + node.id.len()) * 2)
        .sum::<usize>();
    if approx > MAX_OUTPUT_BYTES {
        return Err(COMPATIBILITY);
    }
    let mut out = Vec::with_capacity(approx);
    push_u32(&mut out, MAGIC)?;
    push_u32(&mut out, nodes.len() as u32)?;
    for node in nodes {
        push_u32(&mut out, node.left as u32)?;
        push_u32(&mut out, node.top as u32)?;
        push_u32(&mut out, node.right as u32)?;
        push_u32(&mut out, node.bottom as u32)?;
        let flags = (u32::from(node.clickable))
            | (u32::from(node.scrollable) << 1)
            | (u32::from(node.editable) << 2);
        push_u32(&mut out, flags)?;
        push_u16_slice(&mut out, node.cls)?;
        push_u16_slice(&mut out, &node.text)?;
        push_u16_slice(&mut out, &node.desc)?;
        push_u16_slice(&mut out, node.id)?;
    }
    Ok(out)
}

#[inline]
fn is_pkg_char(unit: u16) -> bool {
    matches!(
        unit,
        0x30..=0x39 | 0x41..=0x5a | 0x61..=0x7a | 0x5f | 0x2e
    )
}

#[inline]
fn is_component_char(unit: u16) -> bool {
    is_pkg_char(unit) || unit == u16::from(b'$')
}

pub fn focused_package_units(units: &[u16]) -> Option<&[u16]> {
    let cr = u16::from(b'\r');
    let lf = u16::from(b'\n');
    let slash = u16::from(b'/');
    let mut line_start = 0usize;
    let n = units.len();
    loop {
        let mut line_end = line_start;
        while line_end < n && units[line_end] != lf && units[line_end] != cr {
            line_end += 1;
        }
        let line = &units[line_start..line_end];
        if find_ascii(line, 0, b"mCurrentFocus").is_some()
            || find_ascii(line, 0, b"mFocusedApp").is_some()
        {
            let mut i = 0usize;
            while i < line.len() {
                if !is_pkg_char(line[i]) {
                    i += 1;
                    continue;
                }
                let pkg_start = i;
                while i < line.len() && is_pkg_char(line[i]) {
                    i += 1;
                }
                if i < line.len()
                    && line[i] == slash
                    && i + 1 < line.len()
                    && is_component_char(line[i + 1])
                {
                    return Some(&line[pkg_start..i]);
                }
            }
            return None;
        }
        if line_end >= n {
            break;
        }
        if units[line_end] == cr && line_end + 1 < n && units[line_end + 1] == lf {
            line_start = line_end + 2;
        } else {
            line_start = line_end + 1;
        }
        if line_start > n {
            break;
        }
    }
    None
}

pub fn focused_package_encoded(units: &[u16]) -> Result<Vec<u8>, i32> {
    let mut out = Vec::with_capacity(64);
    push_u32(&mut out, MAGIC)?;
    match focused_package_units(units) {
        Some(pkg) => {
            push_u32(&mut out, 1)?;
            push_u16_slice(&mut out, pkg)?;
        }
        None => {
            push_u32(&mut out, 0)?;
        }
    }
    Ok(out)
}

fn push_ascii_u16(out: &mut Vec<u16>, text: &[u8]) {
    out.extend(text.iter().map(|&b| u16::from(b)));
}

fn push_i32_u16(out: &mut Vec<u16>, value: i32) {
    let mut buf = [0u8; 16];
    let neg = value < 0;
    let mut mag = value.unsigned_abs();
    let mut idx = buf.len();
    loop {
        idx -= 1;
        buf[idx] = b'0' + (mag % 10) as u8;
        mag /= 10;
        if mag == 0 {
            break;
        }
    }
    if neg {
        idx -= 1;
        buf[idx] = b'-';
    }
    push_ascii_u16(out, &buf[idx..]);
}

pub fn render_ui_nodes_u16(nodes: &[UiNode<'_>], max_nodes: usize) -> Result<Vec<u16>, i32> {
    let take_n = nodes.len().min(max_nodes);
    let truncated = nodes.len() > max_nodes;
    if take_n == 0 {
        return Ok("(界面上没有可交互元素)".encode_utf16().collect());
    }
    let mut out: Vec<u16> = Vec::with_capacity(take_n.saturating_mul(96));
    for (index, node) in nodes[..take_n].iter().enumerate() {
        out.push(u16::from(b'['));
        push_i32_u16(&mut out, index as i32);
        push_ascii_u16(&mut out, b"] ");
        if node.cls.is_empty() {
            push_ascii_u16(&mut out, b"View");
        } else {
            out.extend_from_slice(node.cls);
        }
        if !node.text.is_empty() {
            push_ascii_u16(&mut out, b" text=\"");
            out.extend_from_slice(&node.text[..node.text.len().min(120)]);
            out.push(u16::from(b'"'));
        }
        if !node.desc.is_empty() && node.desc.as_ref() != node.text.as_ref() {
            push_ascii_u16(&mut out, b" desc=\"");
            out.extend_from_slice(&node.desc[..node.desc.len().min(80)]);
            out.push(u16::from(b'"'));
        }
        let cx = node.left.wrapping_add(node.right) / 2;
        let cy = node.top.wrapping_add(node.bottom) / 2;
        push_ascii_u16(&mut out, b" center=(");
        push_i32_u16(&mut out, cx);
        out.push(u16::from(b','));
        push_i32_u16(&mut out, cy);
        push_ascii_u16(&mut out, b") bounds=(");
        push_i32_u16(&mut out, node.left);
        out.push(u16::from(b','));
        push_i32_u16(&mut out, node.top);
        out.push(u16::from(b','));
        push_i32_u16(&mut out, node.right);
        out.push(u16::from(b','));
        push_i32_u16(&mut out, node.bottom);
        out.push(u16::from(b')'));
        if node.clickable || node.scrollable || node.editable {
            out.push(u16::from(b' '));
            let mut wrote = false;
            if node.clickable {
                push_ascii_u16(&mut out, b"clickable");
                wrote = true;
            }
            if node.scrollable {
                if wrote {
                    out.push(u16::from(b','));
                }
                push_ascii_u16(&mut out, b"scrollable");
                wrote = true;
            }
            if node.editable {
                if wrote {
                    out.push(u16::from(b','));
                }
                push_ascii_u16(&mut out, b"editable");
            }
        }
        if !node.id.is_empty() {
            push_ascii_u16(&mut out, b" id=");
            out.extend_from_slice(node.id);
        }
        out.push(u16::from(b'\n'));
        if out.len() > MAX_OUTPUT_BYTES / 2 {
            return Err(COMPATIBILITY);
        }
    }
    if truncated {
        out.extend("…（节点过多，已截断）".encode_utf16());
    }
    while let Some(&last) = out.last() {
        if check_trim_end_unit(last)? {
            out.pop();
        } else {
            break;
        }
    }
    if out.len() > MAX_OUTPUT_BYTES / 2 {
        return Err(COMPATIBILITY);
    }
    Ok(out)
}

fn read_ui_xml_file_units(path_bytes: &[u8]) -> Result<Option<Vec<u16>>, i32> {
    if path_bytes.is_empty() || path_bytes.len() > MAX_PATH_BYTES {
        return Err(COMPATIBILITY);
    }
    let Ok(path_str) = std::str::from_utf8(path_bytes) else {
        return Err(COMPATIBILITY);
    };
    let Ok(meta) = std::fs::metadata(path_str) else {
        return Ok(None);
    };
    if !meta.is_file() {
        return Ok(None);
    }
    if meta.len() == 0 {
        return Ok(None);
    }
    if meta.len() > (MAX_UNITS * 3) as u64 {
        return Err(COMPATIBILITY);
    }
    let Ok(raw) = std::fs::read(path_str) else {
        return Ok(None);
    };
    if raw.is_empty() {
        return Ok(None);
    }
    if raw.len() > MAX_UNITS * 3 {
        return Err(COMPATIBILITY);
    }
    let Ok(xml) = std::str::from_utf8(&raw) else {
        return Err(COMPATIBILITY);
    };
    if xml
        .chars()
        .all(|c| c.is_whitespace() || java_whitespace(c))
    {
        return Ok(None);
    }
    let units: Vec<u16> = if xml.is_ascii() {
        xml.as_bytes().iter().map(|&b| u16::from(b)).collect()
    } else {
        xml.encode_utf16().collect()
    };
    if units.len() > MAX_UNITS {
        return Err(COMPATIBILITY);
    }
    Ok(Some(units))
}

/// Parse `uiautomator dump` XML directly from file path without allocating a Java `xml: String`.
/// Returns `STATUS_OK (0)`, `STATUS_EMPTY (1)` when missing/blank, or `COMPATIBILITY (4)`.
///
/// # Safety
/// `path` must reference `path_len` readable UTF-8 bytes and `output` must be writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_ui_dump_parse_file(
    path: *const u8,
    path_len: usize,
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
    if path_len == 0 || path_len > MAX_PATH_BYTES || path.is_null() {
        return COMPATIBILITY;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let path_bytes = unsafe { slice::from_raw_parts(path, path_len) };
        let Some(units) = read_ui_xml_file_units(path_bytes)? else {
            return Err(STATUS_EMPTY);
        };
        parse_ui_dump_encoded(&units)
    })) {
        Ok(Ok(bytes)) => {
            let owned = bytes.into_boxed_slice();
            let out_len = owned.len();
            let data = Box::into_raw(owned) as *mut u8;
            unsafe { output.write(SearchBuffer { data, len: out_len }) };
            STATUS_OK
        }
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

/// Parse and render `uiautomator dump` XML directly from file path into the formatted `ui_dump`
/// lines without allocating intermediate Java XML strings, byte buffers, or `UiNode` lists.
/// Returns `STATUS_OK (0)`, `STATUS_EMPTY (1)` when missing/blank, or `COMPATIBILITY (4)`.
///
/// # Safety
/// `path` must reference `path_len` readable UTF-8 bytes and `output` must be writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_ui_dump_render_file_u16(
    path: *const u8,
    path_len: usize,
    max_nodes: i32,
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
    if max_nodes <= 0 || path_len == 0 || path_len > MAX_PATH_BYTES || path.is_null() {
        return COMPATIBILITY;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let path_bytes = unsafe { slice::from_raw_parts(path, path_len) };
        let Some(units) = read_ui_xml_file_units(path_bytes)? else {
            return Err(STATUS_EMPTY);
        };
        let nodes = parse_ui_dump_units(&units)?;
        render_ui_nodes_u16(&nodes, max_nodes as usize)
    })) {
        Ok(Ok(units)) => {
            if units.is_empty() {
                return STATUS_OK;
            }
            let owned = units.into_boxed_slice();
            let out_len = owned.len();
            let data = Box::into_raw(owned) as *mut u16;
            unsafe { output.write(Utf16Buffer { data, len: out_len }) };
            STATUS_OK
        }
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Instant;

    fn utf16(s: &str) -> Vec<u16> {
        s.encode_utf16().collect()
    }

    fn str_from_u16(units: &[u16]) -> String {
        String::from_utf16_lossy(units)
    }

    #[test]
    fn parses_interactive_nodes_entities_bounds_and_skips_empty() {
        let xml = r#"<hierarchy rotation="0">
            <nodex text="ignored" clickable="true" bounds="[0,0][10,10]" />
            <node class="android.widget.Button" text=" 确定 " bounds="[10,20][110,80]" clickable="true" scrollable="false" />
            <node class="android.view.View" bounds="[0,0][100,100]" clickable="false" scrollable="false" />
            <node class="android.widget.EditText" bounds="[-10,0][90,50]" resource-id="com.x:id/input_box" />
            <node class="android.widget.TextView" text="a &lt;b&gt; &amp;lt; &quot;c&quot;&#10;line2" content-desc="  desc&#10;  " bounds="[50,50][50,50]" clickable="true" />
            <node class="android.widget.TextView" text="a &lt;b&gt; &amp; &quot;c&quot; &apos;d&apos;&#10;" content-desc="  hi  " bounds="[0,0][10,10]" clickable="true" />
        </hierarchy>"#;
        let xml_units = utf16(xml);
        let nodes = parse_ui_dump_units(&xml_units).unwrap();
        assert_eq!(nodes.len(), 3);
        assert_eq!(str_from_u16(nodes[0].cls), "Button");
        assert_eq!(str_from_u16(&nodes[0].text), "确定");
        assert!(nodes[0].clickable);
        assert!(!nodes[0].scrollable);
        assert!(!nodes[0].editable);
        assert_eq!(
            (nodes[0].left, nodes[0].top, nodes[0].right, nodes[0].bottom),
            (10, 20, 110, 80)
        );

        assert_eq!(str_from_u16(nodes[1].cls), "EditText");
        assert!(nodes[1].editable);
        assert_eq!(str_from_u16(nodes[1].id), "input_box");
        assert_eq!(nodes[1].left, -10);

        assert_eq!(str_from_u16(&nodes[2].text), "a <b> & \"c\" 'd'");
        assert_eq!(str_from_u16(&nodes[2].desc), "hi");
    }

    #[test]
    fn word_boundary_and_attribute_order_match_regex_contract() {
        let xml = r#"<node mytext="wrong" mybounds="[0,0][1,1]" foo-text="picked" class="x.AutoCompleteTextView" bounds="[1,2][3,4]" scrollable="true" />"#;
        let xml_units = utf16(xml);
        let nodes = parse_ui_dump_units(&xml_units).unwrap();
        assert_eq!(nodes.len(), 1);
        assert_eq!(str_from_u16(&nodes[0].text), "picked");
        assert!(nodes[0].scrollable);
        assert!(nodes[0].editable);

        // Overflowing bounds integer skips node even if another bounds appears later in tag.
        let overflow = r#"<node text="ok" bounds="[999999999999,0][10,10]" bounds="[0,0][10,10]" clickable="true" />"#;
        let overflow_units = utf16(overflow);
        assert!(parse_ui_dump_units(&overflow_units).unwrap().is_empty());
    }

    #[test]
    fn focused_package_matches_first_focus_or_app_line() {
        let dump = "WINDOW MANAGER WINDOWS\n  mCurrentFocus=Window{2f1a3b u0 com.bilibili.app/com.bilibili.ui.MainActivity}\n  mFocusedApp=AppWindowToken{abc}";
        let pkg = focused_package_units(&utf16(dump)).map(str_from_u16);
        assert_eq!(pkg.as_deref(), Some("com.bilibili.app"));

        let none = "WINDOW MANAGER WINDOWS\n  nothing here";
        assert!(focused_package_units(&utf16(none)).is_none());
    }

    #[test]
    fn benchmark_ui_dump_200_nodes() {
        let mut xml = String::from("<hierarchy rotation=\"0\">");
        for i in 0..200 {
            xml.push_str(&format!(
                "<node index=\"{}\" text=\"Item &amp; Label {}\" resource-id=\"com.demo:id/item_{}\" class=\"android.widget.TextView\" package=\"com.demo\" content-desc=\"desc {}\" checkable=\"false\" checked=\"false\" clickable=\"{}\" enabled=\"true\" focusable=\"true\" focused=\"false\" scrollable=\"{}\" bounds=\"[0,{}][1080,{}]\" />",
                i, i, i, i, i % 2 == 0, i % 5 == 0, i * 20, i * 20 + 18
            ));
        }
        xml.push_str("</hierarchy>");
        let units = utf16(&xml);
        let start = Instant::now();
        let mut total = 0usize;
        for _ in 0..100 {
            let encoded = parse_ui_dump_encoded(&units).unwrap();
            total += encoded.len();
        }
        let elapsed = start.elapsed();
        assert!(total > 0);
        assert!(elapsed.as_secs_f64() < 2.0, "took {:?}", elapsed);
    }

    #[derive(Debug, PartialEq, Eq)]
    struct OracleNode {
        cls: String,
        text: String,
        desc: String,
        left: i32,
        top: i32,
        right: i32,
        bottom: i32,
        clickable: bool,
        scrollable: bool,
        editable: bool,
        id: String,
    }

    fn oracle_find_attr<'a>(tag: &'a str, key: &str) -> Option<&'a str> {
        let pattern = format!("{key}=\"");
        let bytes = tag.as_bytes();
        let mut idx = 0usize;
        while idx + pattern.len() <= bytes.len() {
            let word_before =
                idx > 0 && (bytes[idx - 1].is_ascii_alphanumeric() || bytes[idx - 1] == b'_');
            if !word_before && tag[idx..].starts_with(&pattern) {
                let start = idx + pattern.len();
                if let Some(end_rel) = tag[start..].find('"') {
                    return Some(&tag[start..start + end_rel]);
                }
            }
            idx += 1;
            while idx < tag.len() && !tag.is_char_boundary(idx) {
                idx += 1;
            }
        }
        None
    }

    fn oracle_is_editable(tag: &str) -> bool {
        let pattern = "class=\"";
        let bytes = tag.as_bytes();
        let mut idx = 0usize;
        while idx + pattern.len() <= bytes.len() {
            let word_before =
                idx > 0 && (bytes[idx - 1].is_ascii_alphanumeric() || bytes[idx - 1] == b'_');
            if !word_before && tag[idx..].starts_with(pattern) {
                let start = idx + pattern.len();
                if let Some(end_rel) = tag[start..].find('"') {
                    let val = &tag[start..start + end_rel];
                    if val.contains("EditText") || val.contains("AutoCompleteTextView") {
                        return true;
                    }
                }
            }
            idx += 1;
            while idx < tag.len() && !tag.is_char_boundary(idx) {
                idx += 1;
            }
        }
        false
    }

    fn oracle_unescape(raw: &str) -> String {
        let mut out = String::with_capacity(raw.len());
        let mut rest = raw;
        while let Some(amp) = rest.find('&') {
            out.push_str(&rest[..amp]);
            rest = &rest[amp..];
            if let Some(after) = rest.strip_prefix("&lt;") {
                out.push('<');
                rest = after;
            } else if let Some(after) = rest.strip_prefix("&gt;") {
                out.push('>');
                rest = after;
            } else if let Some(after) = rest.strip_prefix("&quot;") {
                out.push('"');
                rest = after;
            } else if let Some(after) = rest.strip_prefix("&apos;") {
                out.push('\'');
                rest = after;
            } else if let Some(after) = rest.strip_prefix("&#10;") {
                out.push('\n');
                rest = after;
            } else if let Some(after) = rest.strip_prefix("&amp;") {
                out.push('&');
                rest = after;
            } else {
                out.push('&');
                rest = &rest[1..];
            }
        }
        out.push_str(rest);
        out
    }

    fn oracle_parse_bounds(tag: &str) -> Option<(i32, i32, i32, i32)> {
        let raw = oracle_find_attr(tag, "bounds")?;
        let mid = raw.find("][")?;
        if !raw.starts_with('[') || !raw.ends_with(']') {
            return None;
        }
        let first = &raw[1..mid];
        let second = &raw[mid + 2..raw.len() - 1];
        let (l, t) = first.split_once(',')?;
        let (r, b) = second.split_once(',')?;
        if l.contains(|c: char| !c.is_ascii_digit() && c != '-')
            || t.contains(|c: char| !c.is_ascii_digit() && c != '-')
            || r.contains(|c: char| !c.is_ascii_digit() && c != '-')
            || b.contains(|c: char| !c.is_ascii_digit() && c != '-')
        {
            return None;
        }
        Some((
            l.parse().ok()?,
            t.parse().ok()?,
            r.parse().ok()?,
            b.parse().ok()?,
        ))
    }

    fn oracle_parse_ui_dump(xml: &str) -> Vec<OracleNode> {
        let mut nodes = Vec::new();
        let mut pos = 0usize;
        while let Some(rel) = xml[pos..].find("<node") {
            let start = pos + rel;
            let after_kw = start + 5;
            let boundary_ok = xml[after_kw..]
                .chars()
                .next()
                .is_none_or(|c| !c.is_ascii_alphanumeric() && c != '_');
            let Some(gt_rel) = xml[after_kw..].find('>') else {
                pos = after_kw;
                continue;
            };
            pos = after_kw + gt_rel + 1;
            if !boundary_ok {
                continue;
            }
            let tag = &xml[after_kw..after_kw + gt_rel];
            let Some((left, top, right, bottom)) = oracle_parse_bounds(tag) else {
                continue;
            };
            if right <= left || bottom <= top {
                continue;
            }
            let text = oracle_find_attr(tag, "text")
                .map(oracle_unescape)
                .map(|s| s.trim().to_string())
                .unwrap_or_default();
            let desc = oracle_find_attr(tag, "content-desc")
                .map(oracle_unescape)
                .map(|s| s.trim().to_string())
                .unwrap_or_default();
            let clickable = oracle_find_attr(tag, "clickable") == Some("true");
            let scrollable = oracle_find_attr(tag, "scrollable") == Some("true");
            let editable = oracle_is_editable(tag);
            if text.is_empty() && desc.is_empty() && !clickable && !scrollable && !editable {
                continue;
            }
            let cls = oracle_find_attr(tag, "class")
                .map(|c| c.rsplit('.').next().unwrap_or(c).to_string())
                .unwrap_or_default();
            let id = oracle_find_attr(tag, "resource-id")
                .map(|r| r.rsplit('/').next().unwrap_or(r).to_string())
                .unwrap_or_default();
            nodes.push(OracleNode {
                cls,
                text,
                desc,
                left,
                top,
                right,
                bottom,
                clickable,
                scrollable,
                editable,
                id,
            });
        }
        nodes
    }

    #[test]
    fn differential_parity_and_edge_cases_match_oracle() {
        let corpus = [
            // Mixed valid, nested malformed tag, entities, interior emoji, NBSP preservation, zero-area bounds, inactive node
            concat!(
                "<hierarchy>",
                "<nodefoo text=\"skip\" bounds=\"[0,0][10,10]\" clickable=\"true\" />",
                "<node text=\"  \u{00a0}hello 🔥 &amp; &amp;lt; &apos;ok&apos;&#10;  \" content-desc=\" &lt;tag&gt; \" resource-id=\"pkg:id/btn_ok\" class=\"android.widget.Button\" clickable=\"true\" bounds=\"[0,0][100,40]\" />",
                "<node text=\"&#10;   \" content-desc=\"\" clickable=\"false\" scrollable=\"false\" class=\"android.view.View\" bounds=\"[0,0][10,10]\" />",
                "<node text=\"zero\" clickable=\"true\" bounds=\"[10,10][10,20]\" />",
                "<node text=\"inverted\" clickable=\"true\" bounds=\"[20,10][10,20]\" />",
                "<node text=\"EditText\" class=\"foo.View\" class=\"bar.EditText\" bounds=\"[1,2][3,4]\" />",
                "<node text=\"EditText\" class=\"android.view.View\" bounds=\"[1,2][3,4]\" />",
                "<node text=\"malformed&unknown;&#99999999;x\" resource-id=\"no_slash\" class=\"SimpleClass\" scrollable=\"true\" bounds=\"[-5,-6][7,8]\" />",
                "<node x=\"unclosed text=\"recovered\" clickable=\"true\" bounds=\"[0,0][5,5]\" />",
                "</hierarchy>"
            ),
            "<node text=\" \t\u{00a0}keep-nbsp\u{00a0} \" bounds=\"[0,0][10,10]\" /><node text=\"&#10;  \t\" bounds=\"[0,0][10,10]\" />",
        ];
        for xml in corpus {
            let units = utf16(xml);
            let actual: Vec<OracleNode> = parse_ui_dump_units(&units)
                .unwrap()
                .into_iter()
                .map(|n| OracleNode {
                    cls: str_from_u16(n.cls),
                    text: str_from_u16(&n.text),
                    desc: str_from_u16(&n.desc),
                    left: n.left,
                    top: n.top,
                    right: n.right,
                    bottom: n.bottom,
                    clickable: n.clickable,
                    scrollable: n.scrollable,
                    editable: n.editable,
                    id: str_from_u16(n.id),
                })
                .collect();
            let expected = oracle_parse_ui_dump(xml);
            assert_eq!(actual, expected, "mismatch on {xml}");
        }

        // Trim compatibility sentinels: 0x0085, 0x180e, and surrogates (including emoji) at trim edge trigger fallback.
        for bad_ws in [0x0085u16, 0x180e, 0xD800] {
            let mut u = utf16(r#"<node clickable="true" bounds="[0,0][10,10]" text=""#);
            u.push(bad_ws);
            u.extend(utf16(r#"hi" />"#));
            assert_eq!(parse_ui_dump_units(&u).err(), Some(COMPATIBILITY));
        }
        assert_eq!(
            parse_ui_dump_units(&utf16(
                r#"<node text="🔥 " clickable="true" bounds="[0,0][10,10]" />"#
            ))
            .err(),
            Some(COMPATIBILITY)
        );

        // Non-trim interior lone surrogate should not crash; entity/non-entity roundtrips stay valid.
        let mut with_mid_entity = utf16(r#"<node text=" &amp; " bounds="[0,0][5,5]" />"#);
        let parsed_mid = parse_ui_dump_units(&with_mid_entity).unwrap();
        assert_eq!(str_from_u16(&parsed_mid[0].text), "&");
        with_mid_entity.clear();
    }

    #[test]
    fn render_ui_nodes_and_file_entry_match_kotlin_format() {
        let xml = r#"<hierarchy rotation="0">
            <node class="android.widget.Button" text="确定" content-desc="确定" bounds="[10,20][110,80]" clickable="true" />
            <node class="android.widget.EditText" text="hello" content-desc="输入框" bounds="[-10,0][90,50]" clickable="true" scrollable="true" resource-id="com.x:id/input_box" />
            <node class="" text="多余" bounds="[0,0][10,10]" clickable="true" />
        </hierarchy>"#;
        let dir = std::env::temp_dir().join(format!("suixing_ui_dump_test_{}", std::process::id()));
        let _ = std::fs::create_dir_all(&dir);
        let file = dir.join("ui.xml");
        std::fs::write(&file, xml.as_bytes()).unwrap();
        let path_str = file.to_str().unwrap();

        let mut out = Utf16Buffer {
            data: ptr::null_mut(),
            len: 0,
        };
        let status = unsafe {
            sx_ui_dump_render_file_u16(path_str.as_ptr(), path_str.len(), 2, &mut out)
        };
        assert_eq!(status, STATUS_OK);
        let rendered =
            String::from_utf16(unsafe { slice::from_raw_parts(out.data, out.len) }).unwrap();
        unsafe { crate::sx_utf16_free(out.data, out.len) };
        assert_eq!(
            rendered,
            "[0] Button text=\"确定\" center=(60,50) bounds=(10,20,110,80) clickable\n\
             [1] EditText text=\"hello\" desc=\"输入框\" center=(40,25) bounds=(-10,0,90,50) clickable,scrollable,editable id=input_box\n\
             …（节点过多，已截断）"
        );

        let empty_xml = dir.join("empty_nodes.xml");
        std::fs::write(&empty_xml, b"<hierarchy />").unwrap();
        let empty_path = empty_xml.to_str().unwrap();
        let mut empty_out = Utf16Buffer {
            data: ptr::null_mut(),
            len: 0,
        };
        assert_eq!(
            unsafe {
                sx_ui_dump_render_file_u16(empty_path.as_ptr(), empty_path.len(), 140, &mut empty_out)
            },
            STATUS_OK
        );
        let rendered_empty = String::from_utf16(unsafe {
            slice::from_raw_parts(empty_out.data, empty_out.len)
        })
        .unwrap();
        unsafe { crate::sx_utf16_free(empty_out.data, empty_out.len) };
        assert_eq!(rendered_empty, "(界面上没有可交互元素)");

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    #[ignore]
    fn ui_dump_timing_probe() {
        let mut xml = String::from("<hierarchy rotation=\"0\">");
        for i in 0..250 {
            xml.push_str(&format!(
                "<node index=\"{}\" text=\"  Item &amp; Label {}  \" resource-id=\"com.demo:id/item_{}\" class=\"android.widget.TextView\" package=\"com.demo\" content-desc=\"desc &#32;{}\" checkable=\"false\" checked=\"false\" clickable=\"{}\" enabled=\"true\" focusable=\"true\" focused=\"false\" scrollable=\"{}\" bounds=\"[0,{}][1080,{}]\" />",
                i, i, i, i, i % 2 == 0, i % 5 == 0, i * 20, i * 20 + 18
            ));
        }
        xml.push_str("</hierarchy>");
        let units = utf16(&xml);
        let start = Instant::now();
        let mut total = 0usize;
        for _ in 0..500 {
            let encoded = parse_ui_dump_encoded(&units).unwrap();
            total += encoded.len();
        }
        let elapsed = start.elapsed();
        println!("ui_dump_timing_probe: 500x250 nodes bytes={total} elapsed={elapsed:?}");
        assert!(total > 0);
    }
}
