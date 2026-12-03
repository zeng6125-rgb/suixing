//! Pure release version comparison and transcript redaction classification rules.
use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, java_whitespace};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::slice;

const STATUS_COMPATIBILITY: i32 = 4;
const MAX_VERSION_UNITS: usize = 65_536;
const MAX_HOST_UNITS: usize = 65_536;
const MAX_TEXT_UNITS: usize = 4 * 1024 * 1024;

pub const RELATION_UPDATE_AVAILABLE: i32 = 0;
pub const RELATION_CURRENT: i32 = 1;
pub const RELATION_LOCAL_AHEAD: i32 = 2;

pub const ERR_CURRENT_PARSE: i32 = 10;
pub const ERR_CURRENT_COUNT: i32 = 11;
pub const ERR_PUBLISHED_PARSE: i32 = 12;
pub const ERR_PUBLISHED_COUNT: i32 = 13;

pub const REDACT_NONE: i32 = 0;
pub const REDACT_ARGUMENTS: i32 = 1;
pub const REDACT_OUTPUT: i32 = 2;

pub const HOST_PUBLIC: i32 = 0;
pub const HOST_PRIVATE: i32 = 1;
pub const HOST_IPV6_CHECK: i32 = 2;

#[inline]
fn eq_ascii_u16(units: &[u16], lit: &[u8]) -> bool {
    units.len() == lit.len()
        && units
            .iter()
            .zip(lit.iter())
            .all(|(&u, &b)| u == u16::from(b))
}

#[inline]
fn eq_ascii_icase_u16(units: &[u16], lower_ascii: &[u8]) -> bool {
    units.len() == lower_ascii.len()
        && units.iter().zip(lower_ascii.iter()).all(|(&u, &b)| {
            if b.is_ascii_lowercase() {
                u < 0x80 && (u as u8).to_ascii_lowercase() == b
            } else {
                u == u16::from(b)
            }
        })
}

#[inline]
fn is_java_char_ws(unit: u16) -> bool {
    if unit < 0x80 {
        return matches!(unit, 0x0009..=0x000D | 0x001C..=0x0020);
    }
    matches!(
        unit,
        0x1680 | 0x2000..=0x2006 | 0x2008..=0x200A | 0x2028 | 0x2029 | 0x205F | 0x3000
    )
}

#[inline]
fn starts_with_ascii_icase_u16(units: &[u16], ascii: &[u8]) -> bool {
    units.len() >= ascii.len() && eq_ascii_icase_u16(&units[..ascii.len()], ascii)
}

#[inline]
fn trim_java_ws_range_u16(units: &[u16]) -> (usize, usize) {
    let mut start = 0usize;
    let mut end = units.len();
    while start < end && is_java_char_ws(units[start]) {
        start += 1;
    }
    while end > start && is_java_char_ws(units[end - 1]) {
        end -= 1;
    }
    (start, end)
}

#[inline]
fn trim_java_ws_u16(units: &[u16]) -> &[u16] {
    let (start, end) = trim_java_ws_range_u16(units);
    &units[start..end]
}

fn parse_ipv4_first_two_octets_bounded_u16(
    units: &[u16],
    max_digits_per_octet: usize,
) -> Option<(u8, u8)> {
    let mut octet = 0u16;
    let mut digits = 0usize;
    let mut part = 0u8;
    let mut a = 0u8;
    let mut b = 0u8;
    for &ch in units {
        if (u16::from(b'0')..=u16::from(b'9')).contains(&ch) {
            if digits >= max_digits_per_octet {
                return None;
            }
            octet = octet * 10 + (ch - u16::from(b'0'));
            if octet > 255 {
                return None;
            }
            digits += 1;
        } else if ch == u16::from(b'.') {
            if digits == 0 || part == 3 {
                return None;
            }
            if part == 0 {
                a = octet as u8;
            } else if part == 1 {
                b = octet as u8;
            }
            octet = 0;
            digits = 0;
            part += 1;
        } else {
            return None;
        }
    }
    if digits == 0 || part != 3 {
        return None;
    }
    Some((a, b))
}

pub(crate) fn classify_private_host_u16(host: &[u16]) -> i32 {
    let mut h = trim_java_ws_u16(host);
    if h.len() >= 2 && h[0] == u16::from(b'[') && h[h.len() - 1] == u16::from(b']') {
        h = &h[1..h.len() - 1];
    }
    if eq_ascii_icase_u16(h, b"localhost")
        || (h.len() > 6 && eq_ascii_icase_u16(&h[h.len() - 6..], b".local"))
    {
        return HOST_PRIVATE;
    }
    if h.contains(&u16::from(b':')) {
        return HOST_IPV6_CHECK;
    }
    let Some((a, b)) = parse_ipv4_first_two_octets_bounded_u16(h, usize::MAX) else {
        return HOST_PUBLIC;
    };
    let private_v4 = a == 127
        || a == 10
        || (a == 192 && b == 168)
        || (a == 169 && b == 254)
        || (a == 172 && (16..=31).contains(&b));
    if private_v4 {
        HOST_PRIVATE
    } else {
        HOST_PUBLIC
    }
}

pub(crate) fn is_sensitive_header_name_u16(name: &[u16]) -> Result<i32, i32> {
    if name.len() < 5 {
        return Ok(0);
    }
    if (name.len() == 6 && eq_ascii_icase_u16(name, b"cookie"))
        || (name.len() == 13 && eq_ascii_icase_u16(name, b"authorization"))
    {
        return Ok(1);
    }
    for (idx, &u) in name.iter().enumerate() {
        if u >= 0x80 {
            return Err(STATUS_COMPATIBILITY);
        }
        let lower = (u as u8).to_ascii_lowercase();
        let rem = &name[idx..];
        if lower == b't' && rem.len() >= 5 && eq_ascii_icase_u16(&rem[..5], b"token") {
            return Ok(1);
        }
        if lower == b'a'
            && ((rem.len() >= 6 && eq_ascii_icase_u16(&rem[..6], b"apikey"))
                || (rem.len() >= 7 && eq_ascii_icase_u16(&rem[..7], b"api-key")))
        {
            return Ok(1);
        }
    }
    Ok(0)
}

fn parse_version_parts_u16(units: &[u16]) -> Result<[i32; 4], i32> {
    let mut start = 0usize;
    let mut end = units.len();
    while start < end && units[start] <= 0x0020 {
        start += 1;
    }
    while end > start && units[end - 1] <= 0x0020 {
        end -= 1;
    }
    if start < end && (units[start] == u16::from(b'v') || units[start] == u16::from(b'V')) {
        start += 1;
    }
    if let Some(rel) = units[start..end].iter().position(|&u| u == u16::from(b'+')) {
        end = start + rel;
    }
    if let Some(rel) = units[start..end].iter().position(|&u| u == u16::from(b'-')) {
        end = start + rel;
    }

    let mut out = [0i32; 4];
    let mut count = 0usize;
    let mut current = 0i32;
    let mut has_digit = false;
    for i in start..=end {
        let u = if i < end { units[i] } else { u16::from(b'.') };
        if u == u16::from(b'.') {
            if !has_digit || count == 4 {
                return Err(ERR_CURRENT_PARSE);
            }
            out[count] = current;
            count += 1;
            current = 0;
            has_digit = false;
        } else {
            if !(u16::from(b'0')..=u16::from(b'9')).contains(&u) {
                return Err(ERR_CURRENT_PARSE);
            }
            let digit = i32::from((u - u16::from(b'0')) as u8);
            if current > (i32::MAX - digit) / 10 {
                return Err(ERR_CURRENT_PARSE);
            }
            current = current * 10 + digit;
            has_digit = true;
        }
    }
    if !(2..=4).contains(&count) {
        return Err(ERR_CURRENT_COUNT);
    }
    Ok(out)
}

pub(crate) fn eval_release_relation(current: &[u16], published: &[u16]) -> Result<i32, i32> {
    let mine = parse_version_parts_u16(current)?;
    let theirs = parse_version_parts_u16(published).map_err(|code| {
        if code == ERR_CURRENT_PARSE {
            ERR_PUBLISHED_PARSE
        } else {
            ERR_PUBLISHED_COUNT
        }
    })?;
    for idx in 0..4 {
        if mine[idx] < theirs[idx] {
            return Ok(RELATION_UPDATE_AVAILABLE);
        }
        if mine[idx] > theirs[idx] {
            return Ok(RELATION_LOCAL_AHEAD);
        }
    }
    Ok(RELATION_CURRENT)
}

#[inline]
pub(crate) fn classify_redaction_u16(tool_name: &[u16]) -> i32 {
    match tool_name.len() {
        7 if eq_ascii_u16(tool_name, b"ui_type") => REDACT_ARGUMENTS,
        12 if eq_ascii_u16(tool_name, b"ui_type_into") => REDACT_ARGUMENTS,
        15 if eq_ascii_u16(tool_name, b"clipboard_write") => REDACT_ARGUMENTS,
        14 if eq_ascii_u16(tool_name, b"clipboard_read") => REDACT_OUTPUT,
        _ => REDACT_NONE,
    }
}

#[inline]
fn is_kotlin_ws_unit(unit: u16) -> Result<bool, i32> {
    if unit < 0x80 {
        return Ok(matches!(unit, 0x09..=0x0d | 0x1c..=0x20));
    }
    if unit == 0x0085 || unit == 0x180e || (0xd800..=0xdfff).contains(&unit) {
        return Err(STATUS_COMPATIBILITY);
    }
    if let Some(ch) = char::from_u32(u32::from(unit))
        && (java_whitespace(ch) || ch.is_whitespace())
    {
        return Ok(true);
    }
    Ok(false)
}

pub(crate) fn command_prefix_end_u16(text: &[u16]) -> Result<usize, i32> {
    for (idx, &unit) in text.iter().enumerate() {
        if is_kotlin_ws_unit(unit)? {
            return Ok(idx);
        }
    }
    Ok(text.len())
}

/// # Safety
/// `current` (`current_len` units) and `published` (`published_len` units) stay readable, and
/// `out_words` points to `out_len` (`2`) writable `i32` slots (`[eval_status, relation]`).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_release_relation(
    current: *const u16,
    current_len: usize,
    published: *const u16,
    published_len: usize,
    out_words: *mut i32,
    out_len: usize,
) -> i32 {
    if out_words.is_null()
        || out_len != 2
        || (current_len != 0 && current.is_null())
        || (published_len != 0 && published.is_null())
    {
        return STATUS_REQUEST_ERROR;
    }
    unsafe { slice::from_raw_parts_mut(out_words, 2).fill(0) };
    if current_len > MAX_VERSION_UNITS || published_len > MAX_VERSION_UNITS {
        return STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let cur = if current_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(current, current_len) }
        };
        let pub_u = if published_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(published, published_len) }
        };
        let words = match eval_release_relation(cur, pub_u) {
            Ok(relation) => [0, relation],
            Err(err_code) => [err_code, 0],
        };
        unsafe { slice::from_raw_parts_mut(out_words, 2).copy_from_slice(&words) };
    }));
    match result {
        Ok(()) => STATUS_OK,
        Err(_) => STATUS_PANIC,
    }
}

/// # Safety
/// `tool_name` (`tool_len` units) stays readable for this call. Returns `0` (none), `1` (args),
/// `2` (output), or negative ABI error status.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_transcript_redaction_kind(
    tool_name: *const u16,
    tool_len: usize,
) -> i32 {
    if tool_len != 0 && tool_name.is_null() {
        return -STATUS_REQUEST_ERROR;
    }
    if tool_len > MAX_TEXT_UNITS {
        return -STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let slice = if tool_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(tool_name, tool_len) }
        };
        classify_redaction_u16(slice)
    }));
    result.unwrap_or(-STATUS_PANIC)
}

/// # Safety
/// `text` (`text_len` units) stays readable when `kind == REDACT_ARGUMENTS` (`1`).
/// `out_words` points to `out_len` (`2`) writable `i32` slots (`[kind, prefix_end]`).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_transcript_command_plan(
    text: *const u16,
    text_len: usize,
    tool_name: *const u16,
    tool_len: usize,
    out_words: *mut i32,
    out_len: usize,
) -> i32 {
    if out_words.is_null()
        || out_len != 2
        || (tool_len != 0 && tool_name.is_null())
        || (text_len != 0 && text.is_null())
    {
        return STATUS_REQUEST_ERROR;
    }
    unsafe { slice::from_raw_parts_mut(out_words, 2).fill(0) };
    if tool_len > MAX_TEXT_UNITS || text_len > MAX_TEXT_UNITS {
        return STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let tool_slice = if tool_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(tool_name, tool_len) }
        };
        let kind = classify_redaction_u16(tool_slice);
        let prefix_end = if kind == REDACT_ARGUMENTS {
            let text_slice = if text_len == 0 {
                &[]
            } else {
                unsafe { slice::from_raw_parts(text, text_len) }
            };
            command_prefix_end_u16(text_slice)? as i32
        } else {
            0
        };
        unsafe { slice::from_raw_parts_mut(out_words, 2).copy_from_slice(&[kind, prefix_end]) };
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

/// # Safety
/// `host` (`host_len` units) stays readable for this call. Returns `0` (public), `1` (private),
/// `2` (IPv6 lookup needed), or negative ABI status (`-4` for compatibility fallback).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_is_private_host(host: *const u16, host_len: usize) -> i32 {
    if host_len != 0 && host.is_null() {
        return -STATUS_REQUEST_ERROR;
    }
    if host_len > MAX_HOST_UNITS {
        return -STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let slice = if host_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(host, host_len) }
        };
        classify_private_host_u16(slice)
    }));
    result.unwrap_or(-STATUS_PANIC)
}

/// # Safety
/// `name` (`name_len` units) stays readable for this call. Returns `0` (non-sensitive), `1`
/// (sensitive), or negative ABI status (`-4` for non-ASCII/over-limit compatibility fallback).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_is_sensitive_header_name(name: *const u16, name_len: usize) -> i32 {
    if name_len != 0 && name.is_null() {
        return -STATUS_REQUEST_ERROR;
    }
    if name_len > MAX_TEXT_UNITS {
        return -STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let slice = if name_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(name, name_len) }
        };
        is_sensitive_header_name_u16(slice)
    }));
    match result {
        Ok(Ok(value)) => value,
        Ok(Err(status)) => -status,
        Err(_) => -STATUS_PANIC,
    }
}

#[inline]
fn is_local_ipv4_octets(a: u8, b: u8) -> bool {
    a == 0
        || a == 10
        || a == 127
        || (a == 192 && b == 168)
        || (a == 172 && (16..=31).contains(&b))
        || (a == 169 && b == 254)
}

fn is_local_ipv6_u16(host: &[u16]) -> bool {
    if eq_ascii_icase_u16(host, b"::1") || eq_ascii_icase_u16(host, b"::") {
        return true;
    }
    let mapped = if starts_with_ascii_icase_u16(host, b"::ffff:") {
        &host[7..]
    } else {
        host
    };
    if mapped.contains(&u16::from(b'.')) {
        let tail = match mapped.iter().rposition(|&c| c == u16::from(b':')) {
            Some(pos) => &mapped[pos + 1..],
            None => mapped,
        };
        return parse_ipv4_first_two_octets_bounded_u16(tail, 3)
            .is_some_and(|(a, b)| is_local_ipv4_octets(a, b));
    }
    starts_with_ascii_icase_u16(mapped, b"fe80")
        || starts_with_ascii_icase_u16(mapped, b"fc")
        || starts_with_ascii_icase_u16(mapped, b"fd")
}

pub(crate) fn is_local_host_u16(raw: &[u16]) -> Result<i32, i32> {
    if raw.iter().any(|&u| u >= 0x80) {
        return Err(STATUS_COMPATIBILITY);
    }
    let mut h = trim_java_ws_u16(raw);
    if h.first() == Some(&u16::from(b'[')) {
        h = &h[1..];
    }
    if h.last() == Some(&u16::from(b']')) {
        h = &h[..h.len() - 1];
    }
    if h.last() == Some(&u16::from(b'.')) {
        h = &h[..h.len() - 1];
    }
    if h.is_empty() {
        return Ok(0);
    }
    if eq_ascii_icase_u16(h, b"localhost")
        || (h.len() >= 6 && eq_ascii_icase_u16(&h[h.len() - 6..], b".local"))
        || (h.len() >= 10 && eq_ascii_icase_u16(&h[h.len() - 10..], b".localhost"))
    {
        return Ok(1);
    }
    if h.contains(&u16::from(b':')) {
        return Ok(i32::from(is_local_ipv6_u16(h)));
    }
    if let Some((a, b)) = parse_ipv4_first_two_octets_bounded_u16(h, 3) {
        return Ok(i32::from(is_local_ipv4_octets(a, b)));
    }
    Ok(i32::from(!h.contains(&u16::from(b'.'))))
}

#[inline]
fn is_uri_userinfo_unit(u: u16) -> bool {
    let Ok(b) = u8::try_from(u) else {
        return false;
    };
    matches!(
        b,
        b'A'..=b'Z'
            | b'a'..=b'z'
            | b'0'..=b'9'
            | b'-'
            | b'.'
            | b'_'
            | b'~'
            | b'!'
            | b'$'
            | b'&'
            | b'\''
            | b'('
            | b')'
            | b'*'
            | b'+'
            | b','
            | b';'
            | b'='
            | b':'
    )
}

#[inline]
fn is_uri_path_query_unit(u: u16) -> bool {
    let Ok(b) = u8::try_from(u) else {
        return false;
    };
    is_uri_userinfo_unit(u) || matches!(b, b'/' | b'?' | b'@')
}

fn is_valid_rfc2396_hostname_u16(host: &[u16]) -> bool {
    if host.is_empty() {
        return false;
    }
    if parse_ipv4_first_two_octets_bounded_u16(host, 3).is_some() {
        return true;
    }
    let body = if host.last() == Some(&u16::from(b'.')) {
        if host.len() == 1 {
            return false;
        }
        &host[..host.len() - 1]
    } else {
        host
    };
    let mut last_label_start = 0usize;
    let mut label_start = 0usize;
    for (idx, &ch) in body.iter().enumerate() {
        if ch == u16::from(b'.') {
            if !is_valid_rfc2396_label(&body[label_start..idx]) {
                return false;
            }
            label_start = idx + 1;
            last_label_start = label_start;
        }
    }
    let last_label = &body[last_label_start..];
    is_valid_rfc2396_label(last_label)
        && last_label[0] <= 0x7f
        && (last_label[0] as u8).is_ascii_alphabetic()
}

#[inline]
fn is_valid_rfc2396_label(label: &[u16]) -> bool {
    if label.is_empty() {
        return false;
    }
    let is_alnum = |u: u16| u <= 0x7f && (u as u8).is_ascii_alphanumeric();
    if !is_alnum(label[0]) || !is_alnum(label[label.len() - 1]) {
        return false;
    }
    label.iter().all(|&u| is_alnum(u) || u == u16::from(b'-'))
}

fn is_valid_port_digits_u16(port: &[u16]) -> bool {
    !port.is_empty()
        && port.len() <= 5
        && port
            .iter()
            .all(|&u| (u16::from(b'0')..=u16::from(b'9')).contains(&u))
}

#[inline]
fn scheme_prefix_len_u16(trimmed: &[u16]) -> Option<usize> {
    for (prefix, len) in [
        (&b"https://"[..], 8usize),
        (&b"http://"[..], 7usize),
        (&b"wss://"[..], 6usize),
        (&b"ws://"[..], 5usize),
    ] {
        if starts_with_ascii_icase_u16(trimmed, prefix) {
            return Some(len);
        }
    }
    None
}

pub(crate) fn local_host_span_u16(url: &[u16]) -> Result<(usize, usize), i32> {
    if url.iter().any(|&u| u >= 0x80) {
        return Err(STATUS_COMPATIBILITY);
    }
    let (trim_start, trim_end) = trim_java_ws_range_u16(url);
    if trim_start == trim_end {
        return Ok((0, 0));
    }
    let trimmed = &url[trim_start..trim_end];
    if let Some(scheme_len) = scheme_prefix_len_u16(trimmed) {
        let rest = &trimmed[scheme_len..];
        let auth_end = rest
            .iter()
            .position(|&c| c == u16::from(b'/'))
            .unwrap_or(rest.len());
        let auth = &rest[..auth_end];
        if auth.is_empty()
            || auth
                .iter()
                .any(|&c| c <= 0x20 || matches!(c as u8, b'%' | b'\\' | b'?' | b'#'))
        {
            return Err(STATUS_COMPATIBILITY);
        }
        if !rest[auth_end..].iter().all(|&c| is_uri_path_query_unit(c)) {
            return Err(STATUS_COMPATIBILITY);
        }
        let mut at_pos = None;
        for (idx, &c) in auth.iter().enumerate() {
            if c == u16::from(b'@') {
                if at_pos.is_some() {
                    return Err(STATUS_COMPATIBILITY);
                }
                at_pos = Some(idx);
            }
        }
        let hp_rel_auth = match at_pos {
            Some(at) => {
                if !auth[..at].iter().all(|&c| is_uri_userinfo_unit(c)) {
                    return Err(STATUS_COMPATIBILITY);
                }
                at + 1
            }
            None => 0,
        };
        let hp = &auth[hp_rel_auth..];
        if hp.is_empty() {
            return Err(STATUS_COMPATIBILITY);
        }
        let hp_abs = trim_start + scheme_len + hp_rel_auth;
        if hp[0] == u16::from(b'[') {
            let Some(close_rel) = hp[1..]
                .iter()
                .position(|&c| c == u16::from(b']'))
                .map(|p| p + 1)
            else {
                return Err(STATUS_COMPATIBILITY);
            };
            let inside = &hp[1..close_rel];
            if inside.is_empty() || !inside.contains(&u16::from(b':')) {
                return Err(STATUS_COMPATIBILITY);
            }
            if !inside.iter().all(|&c| {
                c <= 0x7f && ((c as u8).is_ascii_hexdigit() || matches!(c as u8, b':' | b'.'))
            }) {
                return Err(STATUS_COMPATIBILITY);
            }
            let after_bracket = &hp[close_rel + 1..];
            if !after_bracket.is_empty()
                && !(after_bracket[0] == u16::from(b':')
                    && is_valid_port_digits_u16(&after_bracket[1..]))
            {
                return Err(STATUS_COMPATIBILITY);
            }
            return Ok((hp_abs, hp_abs + close_rel + 1));
        }
        let mut colon_pos = None;
        for (idx, &c) in hp.iter().enumerate() {
            if c == u16::from(b':') {
                if colon_pos.is_some() {
                    return Err(STATUS_COMPATIBILITY);
                }
                colon_pos = Some(idx);
            }
        }
        let host_len = match colon_pos {
            Some(pos) => {
                if !is_valid_port_digits_u16(&hp[pos + 1..]) {
                    return Err(STATUS_COMPATIBILITY);
                }
                pos
            }
            None => hp.len(),
        };
        if !is_valid_rfc2396_hostname_u16(&hp[..host_len]) {
            return Err(STATUS_COMPATIBILITY);
        }
        return Ok((hp_abs, hp_abs + host_len));
    }

    // Without "//", java.net.URI(trimmed).host is always null/invalid, so Kotlin uses its string fallback.
    if trimmed
        .windows(2)
        .any(|w| w == [u16::from(b'/'), u16::from(b'/')])
    {
        return Err(STATUS_COMPATIBILITY);
    }
    let auth_end = trimmed
        .iter()
        .position(|&c| c == u16::from(b'/'))
        .unwrap_or(trimmed.len());
    let auth_start = trimmed[..auth_end]
        .iter()
        .rposition(|&c| c == u16::from(b'@'))
        .map_or(0, |pos| pos + 1);
    let auth = &trimmed[auth_start..auth_end];
    let (span_start, span_end) = if auth.first() == Some(&u16::from(b'[')) {
        let close = auth[1..]
            .iter()
            .position(|&c| c == u16::from(b']'))
            .map_or(auth.len(), |pos| pos + 1);
        (auth_start + 1, auth_start + close)
    } else {
        let colon = auth
            .iter()
            .position(|&c| c == u16::from(b':'))
            .unwrap_or(auth.len());
        (auth_start, auth_start + colon)
    };
    Ok((trim_start + span_start, trim_start + span_end))
}

pub(crate) fn is_local_target_u16(url: &[u16]) -> Result<i32, i32> {
    let (start, end) = local_host_span_u16(url)?;
    is_local_host_u16(&url[start..end])
}

/// # Safety
/// `url` (`url_len` units) stays readable for this call. Returns packed `(start << 32) | end`
/// (`>= 0`) on success, or negative ABI status (`-4` for compatibility fallback).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_local_host_span(url: *const u16, url_len: usize) -> i64 {
    if url_len != 0 && url.is_null() {
        return -(STATUS_REQUEST_ERROR as i64);
    }
    if url_len > MAX_TEXT_UNITS {
        return -(STATUS_COMPATIBILITY as i64);
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let slice = if url_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(url, url_len) }
        };
        local_host_span_u16(slice)
    }));
    match result {
        Ok(Ok((start, end))) => ((start as i64) << 32) | (end as u32 as i64),
        Ok(Err(status)) => -(status as i64),
        Err(_) => -(STATUS_PANIC as i64),
    }
}

/// # Safety
/// `host` (`host_len` units) stays readable for this call. Returns `0` (remote), `1` (local),
/// or negative ABI status (`-4` for non-ASCII/over-limit compatibility fallback).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_is_local_host(host: *const u16, host_len: usize) -> i32 {
    if host_len != 0 && host.is_null() {
        return -STATUS_REQUEST_ERROR;
    }
    if host_len > MAX_HOST_UNITS {
        return -STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let slice = if host_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(host, host_len) }
        };
        is_local_host_u16(slice)
    }));
    match result {
        Ok(Ok(value)) => value,
        Ok(Err(status)) => -status,
        Err(_) => -STATUS_PANIC,
    }
}

/// # Safety
/// `url` (`url_len` units) stays readable for this call. Returns `0` (remote), `1` (local),
/// or negative ABI status (`-4` for compatibility fallback).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_is_local_target(url: *const u16, url_len: usize) -> i32 {
    if url_len != 0 && url.is_null() {
        return -STATUS_REQUEST_ERROR;
    }
    if url_len > MAX_TEXT_UNITS {
        return -STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let slice = if url_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(url, url_len) }
        };
        is_local_target_u16(slice)
    }));
    match result {
        Ok(Ok(value)) => value,
        Ok(Err(status)) => -status,
        Err(_) => -STATUS_PANIC,
    }
}

#[inline]
fn contains_ascii_icase_at_u16(units: &[u16], at: usize, needle: &[u8]) -> bool {
    at + needle.len() <= units.len() && eq_ascii_icase_u16(&units[at..at + needle.len()], needle)
}

#[inline]
fn parse_digits2_u16(units: &[u16], start: usize) -> i32 {
    let u0 = units[start];
    let u1 = units[start + 1];
    if (u16::from(b'0')..=u16::from(b'9')).contains(&u0)
        && (u16::from(b'0')..=u16::from(b'9')).contains(&u1)
    {
        i32::from(u0 - u16::from(b'0')) * 10 + i32::from(u1 - u16::from(b'0'))
    } else {
        -1
    }
}

#[inline]
fn parse_digits4_u16(units: &[u16], start: usize) -> i32 {
    let hi = parse_digits2_u16(units, start);
    let lo = parse_digits2_u16(units, start + 2);
    if hi >= 0 && lo >= 0 {
        hi * 100 + lo
    } else {
        -1
    }
}

pub(crate) fn parse_schedule_hms_u16(text: &[u16]) -> Result<i32, i32> {
    if text.iter().any(|&u| u >= 0x80) {
        return Err(STATUS_COMPATIBILITY);
    }
    let trimmed = trim_java_ws_u16(text);
    let len = trimmed.len();
    if (len != 5 && len != 8) || trimmed[2] != u16::from(b':') {
        return Ok(-1);
    }
    let hour = parse_digits2_u16(trimmed, 0);
    let minute = parse_digits2_u16(trimmed, 3);
    let second = if len == 8 {
        if trimmed[5] != u16::from(b':') {
            return Ok(-1);
        }
        parse_digits2_u16(trimmed, 6)
    } else {
        0
    };
    if !(0..=23).contains(&hour) || !(0..=59).contains(&minute) || !(0..=59).contains(&second) {
        return Ok(-1);
    }
    Ok((hour << 16) | (minute << 8) | second)
}

pub(crate) fn parse_local_moment_u16(text: &[u16]) -> Result<i64, i32> {
    if text.iter().any(|&u| u >= 0x80) {
        return Err(STATUS_COMPATIBILITY);
    }
    let trimmed = trim_java_ws_u16(text);
    let len = trimmed.len();
    if (len != 16 && len != 19)
        || trimmed[4] != u16::from(b'-')
        || trimmed[7] != u16::from(b'-')
        || trimmed[10] != u16::from(b' ')
        || trimmed[13] != u16::from(b':')
    {
        return Ok(-1);
    }
    let year = parse_digits4_u16(trimmed, 0);
    let month = parse_digits2_u16(trimmed, 5);
    let day = parse_digits2_u16(trimmed, 8);
    let hour = parse_digits2_u16(trimmed, 11);
    let minute = parse_digits2_u16(trimmed, 14);
    let second = if len == 19 {
        if trimmed[16] != u16::from(b':') {
            return Ok(-1);
        }
        parse_digits2_u16(trimmed, 17)
    } else {
        0
    };
    if year < 0
        || !(1..=12).contains(&month)
        || !(1..=31).contains(&day)
        || !(0..=23).contains(&hour)
        || !(0..=59).contains(&minute)
        || !(0..=59).contains(&second)
    {
        return Ok(-1);
    }
    let max_day = match month {
        2 => {
            if (year % 4 == 0 && year % 100 != 0) || year % 400 == 0 {
                29
            } else {
                28
            }
        }
        4 | 6 | 9 | 11 => 30,
        _ => 31,
    };
    if day > max_day {
        return Ok(-1);
    }
    Ok(((year as i64) << 26)
        | ((month as i64) << 22)
        | ((day as i64) << 17)
        | ((hour as i64) << 12)
        | ((minute as i64) << 6)
        | (second as i64))
}

pub(crate) fn parse_window_tokens_u16(text: &[u16]) -> Result<i32, i32> {
    if text.iter().any(|&u| u >= 0x80) {
        return Err(STATUS_COMPATIBILITY);
    }
    let trimmed = trim_java_ws_u16(text);
    if trimmed.is_empty() {
        return Ok(-1);
    }
    let last = trimmed[trimmed.len() - 1] as u8;
    let (mult, num_raw) = match last {
        b'k' | b'K' => {
            let mut slice = &trimmed[..trimmed.len() - 1];
            while slice.last().is_some_and(|&u| is_java_char_ws(u)) {
                slice = &slice[..slice.len() - 1];
            }
            (1_000.0f64, slice)
        }
        b'm' | b'M' => {
            let mut slice = &trimmed[..trimmed.len() - 1];
            while slice.last().is_some_and(|&u| is_java_char_ws(u)) {
                slice = &slice[..slice.len() - 1];
            }
            (1_000_000.0f64, slice)
        }
        b'0'..=b'9' => (1.0f64, trimmed),
        _ => return Ok(-1),
    };
    if num_raw.is_empty() {
        return Ok(-1);
    }
    let mut digits = 0usize;
    let mut dots = 0usize;
    let mut ascii_buf = [0u8; 64];
    if num_raw.len() > ascii_buf.len() {
        return Err(STATUS_COMPATIBILITY);
    }
    for (idx, &u) in num_raw.iter().enumerate() {
        let b = u as u8;
        ascii_buf[idx] = b;
        if b <= 0x20 {
            return Err(STATUS_COMPATIBILITY);
        }
        match b {
            b'0'..=b'9' => digits += 1,
            b'.' => dots += 1,
            b'+' | b'-' if idx == 0 => {}
            b'e' | b'E' | b'd' | b'D' | b'f' | b'F' | b'x' | b'X' | b'p' | b'P' | b'I' | b'N'
            | b'n' | b'y' => {
                return Err(STATUS_COMPATIBILITY);
            }
            _ => return Ok(-1),
        }
    }
    if digits == 0 || dots > 1 {
        return Ok(-1);
    }
    let Ok(num_str) = std::str::from_utf8(&ascii_buf[..num_raw.len()]) else {
        return Err(STATUS_COMPATIBILITY);
    };
    let Ok(value) = num_str.parse::<f64>() else {
        return Ok(-1);
    };
    if value < 0.0 {
        return Ok(-1);
    }
    let tokens = value * mult;
    if !tokens.is_finite() || tokens > 9_999_000.0 {
        return Ok(-1);
    }
    Ok(tokens.round() as i32)
}

pub(crate) fn suggested_context_window_u16(model: &[u16]) -> Result<i32, i32> {
    if model.iter().any(|&u| u >= 0x80) {
        return Err(STATUS_COMPATIBILITY);
    }
    if model.iter().all(|&u| is_java_char_ws(u)) {
        return Ok(-1);
    }
    let mut gemini = false;
    let mut deepseek = false;
    let mut openai_128 = false;
    let mut qwen = false;
    let mut other_128 = false;
    let mut mistral = false;

    for (i, &u) in model.iter().enumerate() {
        let lower = (u as u8).to_ascii_lowercase();
        match lower {
            b'c' if contains_ascii_icase_at_u16(model, i, b"claude") => return Ok(200_000),
            b'g' => {
                if contains_ascii_icase_at_u16(model, i, b"gemini") {
                    gemini = true;
                } else if contains_ascii_icase_at_u16(model, i, b"gpt-4")
                    || contains_ascii_icase_at_u16(model, i, b"gpt-5")
                {
                    openai_128 = true;
                } else if contains_ascii_icase_at_u16(model, i, b"glm") {
                    other_128 = true;
                }
            }
            b'd' if contains_ascii_icase_at_u16(model, i, b"deepseek") => deepseek = true,
            b'o' if contains_ascii_icase_at_u16(model, i, b"o1")
                || contains_ascii_icase_at_u16(model, i, b"o3")
                || contains_ascii_icase_at_u16(model, i, b"o4") =>
            {
                openai_128 = true;
            }
            b'q' if contains_ascii_icase_at_u16(model, i, b"qwen") => qwen = true,
            b'k' if contains_ascii_icase_at_u16(model, i, b"kimi") => other_128 = true,
            b'm' => {
                if contains_ascii_icase_at_u16(model, i, b"moonshot") {
                    other_128 = true;
                } else if contains_ascii_icase_at_u16(model, i, b"mistral") {
                    mistral = true;
                }
            }
            b'l' if contains_ascii_icase_at_u16(model, i, b"llama") => other_128 = true,
            _ => {}
        }
    }

    Ok(if gemini {
        1_000_000
    } else if deepseek {
        64_000
    } else if openai_128 {
        128_000
    } else if qwen {
        32_000
    } else if other_128 {
        128_000
    } else if mistral {
        32_000
    } else {
        -1
    })
}

/// # Safety
/// `text` (`text_len` units) stays readable for this call. Returns packed `(h<<16)|(m<<8)|s` (`>= 0`),
/// `-1` on invalid format, or `-4` for compatibility fallback.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_parse_schedule_hms(text: *const u16, text_len: usize) -> i32 {
    if text_len != 0 && text.is_null() {
        return -STATUS_REQUEST_ERROR;
    }
    if text_len > MAX_HOST_UNITS {
        return -STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let slice = if text_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(text, text_len) }
        };
        parse_schedule_hms_u16(slice)
    }));
    match result {
        Ok(Ok(value)) => value,
        Ok(Err(status)) => -status,
        Err(_) => -STATUS_PANIC,
    }
}

/// # Safety
/// `text` (`text_len` units) stays readable for this call. Returns 40-bit packed date-time (`>= 0`),
/// `-1` on invalid calendar/format, or `-4` for compatibility fallback.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_parse_local_moment(text: *const u16, text_len: usize) -> i64 {
    if text_len != 0 && text.is_null() {
        return -(STATUS_REQUEST_ERROR as i64);
    }
    if text_len > MAX_HOST_UNITS {
        return -(STATUS_COMPATIBILITY as i64);
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let slice = if text_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(text, text_len) }
        };
        parse_local_moment_u16(slice)
    }));
    match result {
        Ok(Ok(value)) => value,
        Ok(Err(status)) => -(status as i64),
        Err(_) => -(STATUS_PANIC as i64),
    }
}

/// # Safety
/// `text` (`text_len` units) stays readable for this call. Returns token count (`0..=9_999_000`),
/// `-1` on invalid value, or `-4` for compatibility fallback.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_parse_window_tokens(text: *const u16, text_len: usize) -> i32 {
    if text_len != 0 && text.is_null() {
        return -STATUS_REQUEST_ERROR;
    }
    if text_len > MAX_HOST_UNITS {
        return -STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let slice = if text_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(text, text_len) }
        };
        parse_window_tokens_u16(slice)
    }));
    match result {
        Ok(Ok(value)) => value,
        Ok(Err(status)) => -status,
        Err(_) => -STATUS_PANIC,
    }
}

/// # Safety
/// `model` (`model_len` units) stays readable for this call. Returns suggested window (`> 0`),
/// `-1` when unrecognised/blank, or `-4` for compatibility fallback.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_suggested_context_window(model: *const u16, model_len: usize) -> i32 {
    if model_len != 0 && model.is_null() {
        return -STATUS_REQUEST_ERROR;
    }
    if model_len > MAX_HOST_UNITS {
        return -STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let slice = if model_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(model, model_len) }
        };
        suggested_context_window_u16(slice)
    }));
    match result {
        Ok(Ok(value)) => value,
        Ok(Err(status)) => -status,
        Err(_) => -STATUS_PANIC,
    }
}

pub(crate) const DIAGNOSTIC_FILE_TTL_MS: i64 = 15 * 60_000;

pub(crate) fn parse_retry_after_u16(
    header: &[u16],
    min_seconds: i32,
    max_seconds: i32,
) -> Result<i32, i32> {
    if header.iter().any(|&u| u >= 0x80) {
        return Err(STATUS_COMPATIBILITY);
    }
    let trimmed = trim_java_ws_u16(header);
    if trimmed.is_empty() {
        return Ok(-1);
    }
    let (negative, digits) = match trimmed[0] as u8 {
        b'-' => (true, &trimmed[1..]),
        b'+' => (false, &trimmed[1..]),
        _ => (false, trimmed),
    };
    if digits.is_empty() {
        return Ok(-1);
    }
    let mut acc = 0i64;
    for &u in digits {
        let b = u as u8;
        if !(b'0'..=b'9').contains(&b) {
            return Ok(-1);
        }
        acc = acc * 10 + i64::from(b - b'0');
        let limit = if negative {
            i64::from(i32::MAX) + 1
        } else {
            i64::from(i32::MAX)
        };
        if acc > limit {
            return Ok(-1);
        }
    }
    let parsed = if negative { -acc } else { acc } as i32;
    if parsed < 0 {
        return Ok(-1);
    }
    Ok(parsed.clamp(min_seconds, max_seconds))
}

#[inline]
pub(crate) fn full_diagnostic_allowed(marker_modified_at: i64, now: i64) -> bool {
    marker_modified_at > 0
        && now >= marker_modified_at
        && (now - marker_modified_at) <= DIAGNOSTIC_FILE_TTL_MS
}

#[inline]
pub(crate) fn stale_diagnostic_file(modified_at: i64, now: i64) -> bool {
    modified_at > 0 && now >= modified_at && (now - modified_at) > DIAGNOSTIC_FILE_TTL_MS
}

/// # Safety
/// `header` (`header_len` units) stays readable for this call. Returns clamped delay seconds
/// (`>= 0`), `-1` when unreadable/negative, or `-4` for compatibility fallback.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_parse_retry_after(
    header: *const u16,
    header_len: usize,
    min_seconds: i32,
    max_seconds: i32,
) -> i32 {
    if header_len != 0 && header.is_null() {
        return -STATUS_REQUEST_ERROR;
    }
    if header_len > MAX_HOST_UNITS || min_seconds < 0 || min_seconds > max_seconds {
        return -STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let slice = if header_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(header, header_len) }
        };
        parse_retry_after_u16(slice, min_seconds, max_seconds)
    }));
    match result {
        Ok(Ok(value)) => value,
        Ok(Err(status)) => -status,
        Err(_) => -STATUS_PANIC,
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn sx_full_diagnostic_allowed(marker_modified_at: i64, now: i64) -> i32 {
    i32::from(full_diagnostic_allowed(marker_modified_at, now))
}

#[unsafe(no_mangle)]
pub extern "C" fn sx_stale_diagnostic_file(modified_at: i64, now: i64) -> i32 {
    i32::from(stale_diagnostic_file(modified_at, now))
}

const UNNAMED_ZH_SHORT: [u16; 3] = [0x672A, 0x547D, 0x540D];
const UNNAMED_ZH_LONG: [u16; 6] = [0x672A, 0x547D, 0x540D, 0x4F9B, 0x5E94, 0x5546];

#[inline]
fn is_kotlin_ws_u16(unit: u16) -> bool {
    char::from_u32(u32::from(unit)).is_some_and(java_whitespace)
}

#[inline]
fn trim_kotlin_ws_u16(mut units: &[u16]) -> &[u16] {
    while let Some(&first) = units.first()
        && is_kotlin_ws_u16(first)
    {
        units = &units[1..];
    }
    while let Some(&last) = units.last()
        && is_kotlin_ws_u16(last)
    {
        units = &units[..units.len() - 1];
    }
    units
}

#[inline]
pub(crate) fn has_provider_details_u16(id: &[u16], name: &[u16], base_url: &[u16]) -> bool {
    if trim_kotlin_ws_u16(id).is_empty() {
        return false;
    }
    let name_trimmed = trim_kotlin_ws_u16(name);
    if name_trimmed.is_empty()
        || name_trimmed == UNNAMED_ZH_SHORT
        || name_trimmed == UNNAMED_ZH_LONG
    {
        return false;
    }
    !trim_kotlin_ws_u16(base_url).is_empty()
}

/// # Safety
/// `id`, `name`, and `base_url` remain readable for their supplied UTF-16 lengths during this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_has_provider_details(
    id: *const u16,
    id_len: usize,
    name: *const u16,
    name_len: usize,
    base_url: *const u16,
    base_url_len: usize,
) -> i32 {
    if (id_len != 0 && id.is_null())
        || (name_len != 0 && name.is_null())
        || (base_url_len != 0 && base_url.is_null())
    {
        return -STATUS_REQUEST_ERROR;
    }
    if id_len > MAX_HOST_UNITS || name_len > MAX_HOST_UNITS || base_url_len > MAX_HOST_UNITS {
        return -STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let id_slice = if id_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(id, id_len) }
        };
        let name_slice = if name_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(name, name_len) }
        };
        let base_slice = if base_url_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(base_url, base_url_len) }
        };
        i32::from(has_provider_details_u16(id_slice, name_slice, base_slice))
    }));
    result.unwrap_or(-STATUS_PANIC)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn u16s(s: &str) -> Vec<u16> {
        s.encode_utf16().collect()
    }

    #[test]
    fn release_relation_matches_numeric_and_error_classification_rules() {
        assert_eq!(
            eval_release_relation(&u16s("0.8.99"), &u16s("v0.8.545")),
            Ok(RELATION_UPDATE_AVAILABLE)
        );
        assert_eq!(
            eval_release_relation(&u16s("0.8.545"), &u16s("v0.8.532")),
            Ok(RELATION_LOCAL_AHEAD)
        );
        assert_eq!(
            eval_release_relation(&u16s(" 0.8.545 "), &u16s("V0.8.545.0-rc1+9")),
            Ok(RELATION_CURRENT)
        );
        assert_eq!(
            eval_release_relation(&u16s("0.8.545"), &u16s("")),
            Err(ERR_PUBLISHED_PARSE)
        );
        assert_eq!(
            eval_release_relation(&u16s("0.8.545"), &u16s("0..1")),
            Err(ERR_PUBLISHED_PARSE)
        );
        assert_eq!(
            eval_release_relation(&u16s("0.8.545"), &u16s("0.8.-1")),
            Err(ERR_PUBLISHED_PARSE)
        );
        assert_eq!(
            eval_release_relation(&u16s("0.8.545"), &u16s("999999999999.0.0")),
            Err(ERR_PUBLISHED_PARSE)
        );
        assert_eq!(
            eval_release_relation(&u16s("1"), &u16s("1.0")),
            Err(ERR_CURRENT_COUNT)
        );
        assert_eq!(
            eval_release_relation(&u16s("bad"), &u16s("also-bad")),
            Err(ERR_CURRENT_PARSE)
        );
    }

    #[test]
    fn transcript_redaction_classification_and_prefix_scan_match_kotlin() {
        for name in ["ui_type", "ui_type_into", "clipboard_write"] {
            assert_eq!(classify_redaction_u16(&u16s(name)), REDACT_ARGUMENTS);
        }
        assert_eq!(
            classify_redaction_u16(&u16s("clipboard_read")),
            REDACT_OUTPUT
        );
        for name in ["read_file", "run_shell", "ui_tap", ""] {
            assert_eq!(classify_redaction_u16(&u16s(name)), REDACT_NONE);
        }
        assert_eq!(command_prefix_end_u16(&u16s("/ui_type hunter2")), Ok(8));
        assert_eq!(command_prefix_end_u16(&u16s("/ui_type")), Ok(8));
        assert_eq!(
            command_prefix_end_u16(&u16s("/ui_type\u{0085}x")),
            Err(STATUS_COMPATIBILITY)
        );
    }

    #[test]
    fn endpoint_host_and_sensitive_header_rules_match_kotlin() {
        for host in [
            "localhost",
            "  LOCALHOST ",
            "[localhost]",
            "proxy.local",
            "node.LOCAL",
            "[a.local]",
            "foo:bar.local",
            "10.1.2.3",
            "000010.0.0.1",
            "127.0.0.1",
            "192.168.1.2",
            "[192.168.1.2]",
            "169.254.1.2",
            "172.16.0.1",
            "172.31.255.255",
        ] {
            let u = u16s(host);
            assert_eq!(classify_private_host_u16(&u), HOST_PRIVATE, "host={host}");
            assert_eq!(
                unsafe { sx_is_private_host(u.as_ptr(), u.len()) },
                HOST_PRIVATE
            );
        }

        for host in [
            "",
            ".local",
            "[.local]",
            "[ localhost ]",
            "10.attacker.com",
            "127.evil.org",
            "192.168.evil.org",
            "10.999.0.1",
            "172.16.1",
            "172.15.255.255",
            "172.32.0.1",
            "192.169.1.1",
            "10.0.0.1.2",
            "10.0.0.",
            ".10.0.0.1",
            "example.com",
        ] {
            let u = u16s(host);
            assert_eq!(classify_private_host_u16(&u), HOST_PUBLIC, "host={host}");
        }

        for host in ["::1", "[::1]", "fd00::1", "2001:db8::1"] {
            let u = u16s(host);
            assert_eq!(
                classify_private_host_u16(&u),
                HOST_IPV6_CHECK,
                "host={host}"
            );
        }
        assert_eq!(
            unsafe { sx_is_private_host(std::ptr::null(), 1) },
            -STATUS_REQUEST_ERROR
        );
        assert_eq!(
            unsafe { sx_is_private_host(u16s("a").as_ptr(), MAX_HOST_UNITS + 1) },
            -STATUS_COMPATIBILITY
        );

        for name in [
            "authorization",
            "Authorization",
            "cookie",
            "Cookie",
            "x-auth-token",
            "TOKEN",
            "x-api-key",
            "X-API-KEY",
            "x-apikey",
            "ApIkEy",
        ] {
            let u = u16s(name);
            assert_eq!(is_sensitive_header_name_u16(&u), Ok(1), "name={name}");
            assert_eq!(
                unsafe { sx_is_sensitive_header_name(u.as_ptr(), u.len()) },
                1
            );
        }

        for name in [
            "",
            "host",
            "x-authorization",
            "set-cookie",
            "content-type",
            "user-agent",
        ] {
            let u = u16s(name);
            assert_eq!(is_sensitive_header_name_u16(&u), Ok(0), "name={name}");
        }

        let non_ascii = u16s("x-to\u{212A}en");
        assert_eq!(
            is_sensitive_header_name_u16(&non_ascii),
            Err(STATUS_COMPATIBILITY)
        );
        assert_eq!(
            unsafe { sx_is_sensitive_header_name(non_ascii.as_ptr(), non_ascii.len()) },
            -STATUS_COMPATIBILITY
        );
    }

    #[test]
    fn local_network_access_host_and_target_rules_match_kotlin() {
        for (url, expected_host, expected_local) in [
            ("http://127.0.0.1:8080/v1", "127.0.0.1", true),
            ("https://[::1]:11434/api/chat", "[::1]", true),
            ("[::1]:8080/v1", "::1", true),
            ("  192.168.1.25:8080/v1  ", "192.168.1.25", true),
            ("http://172.16.0.1/x", "172.16.0.1", true),
            ("http://172.32.0.1/x", "172.32.0.1", false),
            ("http://10.0.0.1/x", "10.0.0.1", true),
            ("http://169.254.1.2/x", "169.254.1.2", true),
            ("http://0.0.0.0:8000/", "0.0.0.0", true),
            (
                "https://api.openai.com/v1/chat?model=gpt",
                "api.openai.com",
                false,
            ),
            ("http://my-nas/api", "my-nas", true),
            ("nas.local:8080", "nas.local", true),
            ("app.localhost:3000", "app.localhost", true),
            ("  ", "", false),
            ("http://[fe80::1]:8080/x", "[fe80::1]", true),
            (
                "http://[::ffff:192.168.1.10]:80/x",
                "[::ffff:192.168.1.10]",
                true,
            ),
            ("http://[::ffff:8.8.8.8]:80/x", "[::ffff:8.8.8.8]", false),
        ] {
            let u = u16s(url);
            let packed = unsafe { sx_local_host_span(u.as_ptr(), u.len()) };
            assert!(packed >= 0, "url={url} packed={packed}");
            let start = (packed >> 32) as usize;
            let end = (packed as u32) as usize;
            let host = String::from_utf16_lossy(&u[start..end]);
            assert_eq!(host, expected_host, "url={url}");
            assert_eq!(
                unsafe { sx_is_local_target(u.as_ptr(), u.len()) },
                i32::from(expected_local),
                "url={url}"
            );
        }

        for (raw, expected) in [
            ("0001.2.3.4", false),
            ("001.2.3.4", false),
            ("010.0.0.1", true),
            ("[localhost", true),
            (".local", true),
            ("[::1.]", true),
            ("[::1].", false),
        ] {
            let u = u16s(raw);
            assert_eq!(is_local_host_u16(&u), Ok(i32::from(expected)), "raw={raw}");
        }

        let compat_url = u16s("http://my_host:8080/v1");
        assert_eq!(
            unsafe { sx_local_host_span(compat_url.as_ptr(), compat_url.len()) },
            -(STATUS_COMPATIBILITY as i64)
        );
        let non_ascii_host = u16s("loc\u{00E1}lhost");
        assert_eq!(
            unsafe { sx_is_local_host(non_ascii_host.as_ptr(), non_ascii_host.len()) },
            -STATUS_COMPATIBILITY
        );
    }

    #[test]
    fn schedule_parsers_and_model_window_rules_match_kotlin() {
        for (raw, expected) in [
            ("07:30", (7 << 16) | (30 << 8)),
            (" 23:59:59 ", (23 << 16) | (59 << 8) | 59),
            ("00:00:00", 0),
            ("24:00", -1),
            ("07:60", -1),
            ("7:30", -1),
            ("07-30", -1),
            ("", -1),
        ] {
            let u = u16s(raw);
            assert_eq!(
                unsafe { sx_parse_schedule_hms(u.as_ptr(), u.len()) },
                expected,
                "raw={raw}"
            );
        }
        let non_ascii_time = u16s("\u{3000}07:30");
        assert_eq!(
            unsafe { sx_parse_schedule_hms(non_ascii_time.as_ptr(), non_ascii_time.len()) },
            -STATUS_COMPATIBILITY
        );

        let pack_dt = |y: i64, mo: i64, d: i64, h: i64, mi: i64, s: i64| {
            (y << 26) | (mo << 22) | (d << 17) | (h << 12) | (mi << 6) | s
        };
        for (raw, expected) in [
            ("2026-10-09 07:30", pack_dt(2026, 10, 9, 7, 30, 0)),
            (" 2026-10-09 07:30:05 ", pack_dt(2026, 10, 9, 7, 30, 5)),
            ("2024-02-29 12:00", pack_dt(2024, 2, 29, 12, 0, 0)),
            ("2000-02-29 23:59:59", pack_dt(2000, 2, 29, 23, 59, 59)),
            ("2025-02-29 12:00", -1),
            ("1900-02-29 12:00", -1),
            ("2026-02-30 12:00", -1),
            ("2026-04-31 12:00", -1),
            ("2026-10-09T07:30", -1),
        ] {
            let u = u16s(raw);
            assert_eq!(
                unsafe { sx_parse_local_moment(u.as_ptr(), u.len()) },
                expected,
                "raw={raw}"
            );
        }

        for (raw, expected) in [
            ("1m", 1_000_000),
            ("1M", 1_000_000),
            (" 1.5 m ", 1_500_000),
            ("128k", 128_000),
            ("128K", 128_000),
            ("1.001k", 1001),
            ("131.072k", 131_072),
            ("128000", 128_000),
            ("0", 0),
            ("-0", 0),
            ("9999k", 9_999_000),
            ("9999.001k", -1),
            ("10m", -1),
            ("-1", -1),
            ("abc", -1),
            ("k", -1),
            ("", -1),
        ] {
            let u = u16s(raw);
            assert_eq!(
                unsafe { sx_parse_window_tokens(u.as_ptr(), u.len()) },
                expected,
                "raw={raw}"
            );
        }
        let sci_tokens = u16s("1e3");
        assert_eq!(
            unsafe { sx_parse_window_tokens(sci_tokens.as_ptr(), sci_tokens.len()) },
            -STATUS_COMPATIBILITY
        );

        for (model, expected) in [
            ("claude-sonnet-4", 200_000),
            ("Gemini-2.5-Pro", 1_000_000),
            ("deepseek-reasoner", 64_000),
            ("gpt-4o", 128_000),
            ("gpt-5", 128_000),
            ("o3-mini", 128_000),
            ("Qwen3.8-Flash", 32_000),
            ("GLM-4.5", 128_000),
            ("kimi-k2", 128_000),
            ("moonshot-v1", 128_000),
            ("llama-3.3", 128_000),
            ("mistral-large", 32_000),
            ("claude-gemini", 200_000),
            ("whatever-unknown", -1),
            ("   ", -1),
        ] {
            let u = u16s(model);
            assert_eq!(
                unsafe { sx_suggested_context_window(u.as_ptr(), u.len()) },
                expected,
                "model={model}"
            );
        }
    }

    #[test]
    fn retry_after_and_diagnostic_policy_match_kotlin_rules() {
        for (header, expected) in [
            ("7", 7),
            (" 30 ", 30),
            ("+7", 7),
            ("0", 1),
            ("-0", 1),
            ("3600", 60),
            ("-5", -1),
            ("", -1),
            ("   ", -1),
            ("soon", -1),
            ("Wed, 21 Oct 2026 07:28:00 GMT", -1),
            ("2147483648", -1),
        ] {
            let u = u16s(header);
            assert_eq!(
                unsafe { sx_parse_retry_after(u.as_ptr(), u.len(), 1, 60) },
                expected,
                "header={header}"
            );
        }
        let non_ascii = u16s("\u{3000}7");
        assert_eq!(
            unsafe { sx_parse_retry_after(non_ascii.as_ptr(), non_ascii.len(), 1, 60) },
            -STATUS_COMPATIBILITY
        );

        let ttl = DIAGNOSTIC_FILE_TTL_MS;
        assert_eq!(sx_full_diagnostic_allowed(0, 1_000), 0);
        assert_eq!(sx_full_diagnostic_allowed(1_000, 999), 0);
        assert_eq!(sx_full_diagnostic_allowed(1_000, 1_000), 1);
        assert_eq!(sx_full_diagnostic_allowed(1_000, 1_000 + ttl), 1);
        assert_eq!(sx_full_diagnostic_allowed(1_000, 1_001 + ttl), 0);

        assert_eq!(sx_stale_diagnostic_file(0, 1_000), 0);
        assert_eq!(sx_stale_diagnostic_file(1_000, 999), 0);
        assert_eq!(sx_stale_diagnostic_file(1_000, 1_000 + ttl), 0);
        assert_eq!(sx_stale_diagnostic_file(1_000, 1_001 + ttl), 1);
    }

    #[test]
    fn provider_details_matches_kotlin_rules() {
        for (id, name, url, expected) in [
            ("p", "本地服务", "http://lan:8000/v1", true),
            ("  ", "本地服务", "http://lan:8000/v1", false),
            ("p", " \u{3000} ", "http://lan:8000/v1", false),
            ("p", "  未命名  ", "http://lan:8000/v1", false),
            ("p", "未命名供应商", "http://lan:8000/v1", false),
            ("p", "\u{00a0}", "http://lan:8000/v1", false),
            ("p", "OpenAI", "\t \n", false),
        ] {
            let iu = u16s(id);
            let nu = u16s(name);
            let bu = u16s(url);
            assert_eq!(
                unsafe {
                    sx_has_provider_details(
                        iu.as_ptr(),
                        iu.len(),
                        nu.as_ptr(),
                        nu.len(),
                        bu.as_ptr(),
                        bu.len(),
                    )
                },
                i32::from(expected),
                "id={id} name={name} url={url}"
            );
        }
    }
}
