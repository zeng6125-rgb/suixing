//! Zero-allocation wildcard matching shared by file enumeration and Kotlin Glob parity.

use crate::{STATUS_PANIC, STATUS_REQUEST_ERROR};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::slice;

const STATUS_COMPATIBILITY: i32 = 4;
const MAX_PATTERN_UNITS: usize = 4096;
const MAX_TEXT_UNITS: usize = 65_536;

#[derive(Clone, Copy)]
pub(crate) enum GlobToken {
    Literal(u8),
    LiteralChar(char),
    One(bool),
    Star(bool),
}

#[inline(always)]
pub(crate) fn is_caseless_non_ascii_u16(unit: u16) -> bool {
    matches!(
        unit,
        0x2000..=0x206F
            | 0x2190..=0x24B5
            | 0x2500..=0x27BF
            | 0x3000..=0x31EF
            | 0x3400..=0x4DBF
            | 0x4E00..=0x9FFF
            | 0xAC00..=0xD7AF
            | 0xF900..=0xFAFF
            | 0xFE10..=0xFE6F
            | 0xFF01..=0xFF20
            | 0xFF3B..=0xFF40
            | 0xFF5B..=0xFF9F
    )
}

#[inline(always)]
fn is_native_glob_unit_u16(unit: u16) -> bool {
    unit < 0x80 || is_caseless_non_ascii_u16(unit)
}

#[inline(always)]
fn is_native_simple_glob_u16(pattern: &[u16]) -> bool {
    !pattern.iter().any(|&u| {
        !is_native_glob_unit_u16(u) || matches!(u, 0x005C | 0x007B | 0x007D | 0x000D | 0x000A) // '\', '{', '}', '\r', '\n'
    })
}

#[inline(always)]
fn is_plain_native_line_u16(units: &[u16]) -> bool {
    !units
        .iter()
        .any(|&u| !is_native_glob_unit_u16(u) || u == 0x000D || u == 0x000A)
}

#[inline(always)]
pub(crate) fn eq_glob_icase_u16(a: u16, b: u16) -> bool {
    if a == b {
        return true;
    }
    if a >= 0x80 || b >= 0x80 {
        return false;
    }
    let la = if (0x0041..=0x005A).contains(&a) {
        a + 32
    } else {
        a
    };
    let lb = if (0x0041..=0x005A).contains(&b) {
        b + 32
    } else {
        b
    };
    la == lb
}

pub(crate) trait GlobItem: Copy {
    fn is_crlf(self) -> bool;
    fn is_slash(self, norm_slash: bool) -> bool;
    fn eq_literal_byte(self, lower: u8, norm_slash: bool) -> bool;
    fn eq_literal_char(self, ch: char) -> bool;
    fn eq_literal_u16(self, lower_u16: u16, norm_slash: bool) -> bool;
}

impl GlobItem for u8 {
    #[inline(always)]
    fn is_crlf(self) -> bool {
        self == b'\r' || self == b'\n'
    }

    #[inline(always)]
    fn is_slash(self, _norm_slash: bool) -> bool {
        self == b'/'
    }

    #[inline(always)]
    fn eq_literal_byte(self, lower: u8, _norm_slash: bool) -> bool {
        self.to_ascii_lowercase() == lower
    }

    #[inline(always)]
    fn eq_literal_char(self, _ch: char) -> bool {
        false
    }

    #[inline(always)]
    fn eq_literal_u16(self, _lower_u16: u16, _norm_slash: bool) -> bool {
        false
    }
}

impl GlobItem for char {
    #[inline(always)]
    fn is_crlf(self) -> bool {
        self == '\r' || self == '\n'
    }

    #[inline(always)]
    fn is_slash(self, _norm_slash: bool) -> bool {
        self == '/'
    }

    #[inline(always)]
    fn eq_literal_byte(self, lower: u8, _norm_slash: bool) -> bool {
        self.is_ascii() && (self as u8).to_ascii_lowercase() == lower
    }

    #[inline(always)]
    fn eq_literal_char(self, ch: char) -> bool {
        self == ch
    }

    #[inline(always)]
    fn eq_literal_u16(self, _lower_u16: u16, _norm_slash: bool) -> bool {
        false
    }
}

impl GlobItem for u16 {
    #[inline(always)]
    fn is_crlf(self) -> bool {
        self == 0x000D || self == 0x000A
    }

    #[inline(always)]
    fn is_slash(self, norm_slash: bool) -> bool {
        self == 0x002F || (norm_slash && self == 0x005C)
    }

    #[inline(always)]
    fn eq_literal_byte(self, lower: u8, norm_slash: bool) -> bool {
        let ch = if norm_slash && self == 0x005C {
            0x002F
        } else {
            self
        };
        ch < 0x80 && (ch as u8).to_ascii_lowercase() == lower
    }

    #[inline(always)]
    fn eq_literal_char(self, _ch: char) -> bool {
        false
    }

    #[inline(always)]
    fn eq_literal_u16(self, lower_u16: u16, norm_slash: bool) -> bool {
        let ch = if norm_slash && self == 0x005C {
            0x002F
        } else {
            self
        };
        eq_glob_icase_u16(ch, lower_u16)
    }
}

#[inline(always)]
fn allowed_item<T: GlobItem>(item: T, dot: bool, norm_slash: bool) -> bool {
    if dot {
        !item.is_crlf()
    } else {
        !item.is_slash(norm_slash)
    }
}

#[inline(always)]
fn token_matches_item<T: GlobItem>(token: GlobToken, item: T, norm_slash: bool) -> bool {
    match token {
        GlobToken::Literal(lower) => item.eq_literal_byte(lower, norm_slash),
        GlobToken::LiteralChar(ch) => item.eq_literal_char(ch),
        GlobToken::One(dot) => allowed_item(item, dot, norm_slash),
        GlobToken::Star(_) => false,
    }
}

fn match_segment_anchored<T: GlobItem>(
    seg: &[GlobToken],
    text: &[T],
    t_start: usize,
    norm_slash: bool,
) -> bool {
    let mut pi = 0usize;
    let mut ti = t_start;
    let mut star_pi: Option<usize> = None;
    let mut star_ti = 0usize;
    while ti < text.len() {
        if pi < seg.len() {
            match seg[pi] {
                GlobToken::Star(_) => {
                    pi += 1;
                    star_pi = Some(pi);
                    star_ti = ti;
                    continue;
                }
                token if token_matches_item(token, text[ti], norm_slash) => {
                    pi += 1;
                    ti += 1;
                    continue;
                }
                _ => {}
            }
        }
        if let Some(s_pi) = star_pi {
            let dot = matches!(seg[s_pi - 1], GlobToken::Star(true));
            if star_ti < text.len() && allowed_item(text[star_ti], dot, norm_slash) {
                star_ti += 1;
                ti = star_ti;
                pi = s_pi;
                continue;
            }
        }
        return false;
    }
    while pi < seg.len() && matches!(seg[pi], GlobToken::Star(_)) {
        pi += 1;
    }
    pi == seg.len()
}

fn match_segment_prefix<T: GlobItem>(
    seg: &[GlobToken],
    text: &[T],
    t_start: usize,
    norm_slash: bool,
) -> Option<usize> {
    let mut pi = 0usize;
    let mut ti = t_start;
    let mut star_pi: Option<usize> = None;
    let mut star_ti = 0usize;
    while pi < seg.len() {
        match seg[pi] {
            GlobToken::Star(_) => {
                pi += 1;
                star_pi = Some(pi);
                star_ti = ti;
            }
            token if ti < text.len() && token_matches_item(token, text[ti], norm_slash) => {
                pi += 1;
                ti += 1;
            }
            _ => {
                let s_pi = star_pi?;
                let dot = matches!(seg[s_pi - 1], GlobToken::Star(true));
                if star_ti < text.len() && allowed_item(text[star_ti], dot, norm_slash) {
                    star_ti += 1;
                    ti = star_ti;
                    pi = s_pi;
                } else {
                    return None;
                }
            }
        }
    }
    Some(ti)
}

fn match_dp_fallback<T: GlobItem>(tokens: &[GlobToken], text: &[T], norm_slash: bool) -> bool {
    let needed = text.len() + 1;
    let mut current = vec![false; needed];
    let mut next = vec![false; needed];
    current[0] = true;
    for &token in tokens {
        next.fill(false);
        match token {
            GlobToken::Star(dot) => {
                let mut active = false;
                for at in 0..needed {
                    if current[at] {
                        active = true;
                    }
                    if active {
                        next[at] = true;
                        if at < text.len() && !allowed_item(text[at], dot, norm_slash) {
                            active = false;
                        }
                    }
                }
            }
            other => {
                for (at, &item) in text.iter().enumerate() {
                    if current[at] && token_matches_item(other, item, norm_slash) {
                        next[at + 1] = true;
                    }
                }
            }
        }
        std::mem::swap(&mut current, &mut next);
    }
    current[text.len()]
}

pub(crate) fn match_tokens<T: GlobItem>(
    tokens: &[GlobToken],
    text: &[T],
    path_mode: bool,
    norm_slash: bool,
) -> bool {
    if !path_mode {
        return match_segment_anchored(tokens, text, 0, norm_slash);
    }
    let Some(first_dbl) = tokens
        .iter()
        .position(|tok| matches!(tok, GlobToken::Star(true)))
    else {
        return match_segment_anchored(tokens, text, 0, norm_slash);
    };
    if text.iter().any(|item| item.is_crlf()) {
        return match_dp_fallback(tokens, text, norm_slash);
    }
    let mut cursor = if first_dbl == 0 {
        0
    } else {
        let Some(end) = match_segment_prefix(&tokens[..first_dbl], text, 0, norm_slash) else {
            return false;
        };
        end
    };
    let mut chunk_start = first_dbl + 1;
    while let Some(rel) = tokens[chunk_start..]
        .iter()
        .position(|tok| matches!(tok, GlobToken::Star(true)))
    {
        let next_dbl = chunk_start + rel;
        if next_dbl > chunk_start {
            let seg = &tokens[chunk_start..next_dbl];
            let mut matched = None;
            for try_start in cursor..=text.len() {
                if !matches!(seg[0], GlobToken::Star(_) | GlobToken::One(_))
                    && (try_start == text.len()
                        || !token_matches_item(seg[0], text[try_start], norm_slash))
                {
                    continue;
                }
                if let Some(end) = match_segment_prefix(seg, text, try_start, norm_slash) {
                    matched = Some(end);
                    break;
                }
            }
            let Some(end) = matched else {
                return false;
            };
            cursor = end;
        }
        chunk_start = next_dbl + 1;
    }
    let tail = &tokens[chunk_start..];
    if tail.is_empty() {
        return true;
    }
    for try_start in cursor..=text.len() {
        if !matches!(tail[0], GlobToken::Star(_) | GlobToken::One(_))
            && (try_start == text.len()
                || !token_matches_item(tail[0], text[try_start], norm_slash))
        {
            continue;
        }
        if match_segment_anchored(tail, text, try_start, norm_slash) {
            return true;
        }
    }
    false
}

pub(crate) fn name_matches_u16(pattern: &[u16], name: &[u16]) -> Result<bool, i32> {
    if pattern.len() > MAX_PATTERN_UNITS
        || name.len() > MAX_TEXT_UNITS
        || !is_native_simple_glob_u16(pattern)
        || !is_plain_native_line_u16(name)
    {
        return Err(STATUS_COMPATIBILITY);
    }
    let mut pi = 0usize;
    let mut si = 0usize;
    let mut star_pi: Option<usize> = None;
    let mut match_si = 0usize;
    while si < name.len() {
        if pi < pattern.len() && pattern[pi] == b'*' as u16 {
            pi += 1;
            star_pi = Some(pi);
            match_si = si;
        } else if pi < pattern.len()
            && (pattern[pi] == b'?' as u16 || eq_glob_icase_u16(pattern[pi], name[si]))
        {
            pi += 1;
            si += 1;
        } else if let Some(s_pi) = star_pi {
            match_si += 1;
            si = match_si;
            pi = s_pi;
        } else {
            return Ok(false);
        }
    }
    while pi < pattern.len() && pattern[pi] == b'*' as u16 {
        pi += 1;
    }
    Ok(pi == pattern.len())
}

#[inline]
fn relative_start_after_base_u16(raw_path: &[u16], base: &[u16]) -> usize {
    if raw_path.len() < base.len() {
        return 0;
    }
    for i in 0..base.len() {
        let rc = raw_path[i];
        let normalized = if rc == b'\\' as u16 { b'/' as u16 } else { rc };
        if normalized != base[i] {
            return 0;
        }
    }
    base.len()
}

fn match_single_star_prefix_u16(
    pattern: &[u16],
    p_start: usize,
    p_end: usize,
    raw_path: &[u16],
    t_start: usize,
) -> Option<usize> {
    let mut pi = p_start;
    let mut ti = t_start;
    let mut star_pi: Option<usize> = None;
    let mut star_ti = 0usize;
    while pi < p_end {
        let pc = pattern[pi];
        if pc == b'*' as u16 {
            pi += 1;
            star_pi = Some(pi);
            star_ti = ti;
        } else if ti < raw_path.len() {
            let tc = if raw_path[ti] == b'\\' as u16 {
                b'/' as u16
            } else {
                raw_path[ti]
            };
            let matches = if pc == b'?' as u16 {
                tc != b'/' as u16
            } else {
                eq_glob_icase_u16(pc, tc)
            };
            if matches {
                pi += 1;
                ti += 1;
            } else if let Some(s_pi) = star_pi
                && star_ti < raw_path.len()
                && !raw_path[star_ti].is_slash(true)
            {
                star_ti += 1;
                ti = star_ti;
                pi = s_pi;
            } else {
                return None;
            }
        } else {
            return None;
        }
    }
    Some(ti)
}

fn match_single_star_anchored_u16(
    pattern: &[u16],
    p_start: usize,
    p_end: usize,
    raw_path: &[u16],
    t_start: usize,
) -> bool {
    let mut pi = p_start;
    let mut ti = t_start;
    let mut star_pi: Option<usize> = None;
    let mut star_ti = 0usize;
    while ti < raw_path.len() {
        if pi < p_end && pattern[pi] == b'*' as u16 {
            pi += 1;
            star_pi = Some(pi);
            star_ti = ti;
        } else if pi < p_end {
            let pc = pattern[pi];
            let tc = if raw_path[ti] == b'\\' as u16 {
                b'/' as u16
            } else {
                raw_path[ti]
            };
            let matches = if pc == b'?' as u16 {
                tc != b'/' as u16
            } else {
                eq_glob_icase_u16(pc, tc)
            };
            if matches {
                pi += 1;
                ti += 1;
            } else if let Some(s_pi) = star_pi
                && star_ti < raw_path.len()
                && !raw_path[star_ti].is_slash(true)
            {
                star_ti += 1;
                ti = star_ti;
                pi = s_pi;
            } else {
                return false;
            }
        } else if let Some(s_pi) = star_pi
            && star_ti < raw_path.len()
            && !raw_path[star_ti].is_slash(true)
        {
            star_ti += 1;
            ti = star_ti;
            pi = s_pi;
        } else {
            return false;
        }
    }
    while pi < p_end && pattern[pi] == b'*' as u16 {
        pi += 1;
    }
    pi == p_end
}

#[inline]
fn find_double_star_u16(pattern: &[u16], from: usize) -> Option<usize> {
    if pattern.len() < from + 2 {
        return None;
    }
    pattern[from..]
        .windows(2)
        .position(|w| w[0] == b'*' as u16 && w[1] == b'*' as u16)
        .map(|rel| from + rel)
}

pub(crate) fn path_matches_u16(
    pattern: &[u16],
    raw_path: &[u16],
    base: &[u16],
) -> Result<bool, i32> {
    let mut trimmed = pattern;
    while trimmed.first() == Some(&(b'/' as u16)) {
        trimmed = &trimmed[1..];
    }
    let start = relative_start_after_base_u16(raw_path, base);
    if trimmed.len() > MAX_PATTERN_UNITS
        || raw_path.len() > MAX_TEXT_UNITS
        || !is_native_simple_glob_u16(trimmed)
        || !is_plain_native_line_u16(&raw_path[start..])
    {
        return Err(STATUS_COMPATIBILITY);
    }
    let Some(first_dbl) = find_double_star_u16(trimmed, 0) else {
        return Ok(match_single_star_anchored_u16(
            trimmed,
            0,
            trimmed.len(),
            raw_path,
            start,
        ));
    };
    let mut t_cursor = if first_dbl == 0 {
        start
    } else {
        let Some(next) = match_single_star_prefix_u16(trimmed, 0, first_dbl, raw_path, start)
        else {
            return Ok(false);
        };
        next
    };
    let mut chunk_start = first_dbl + 2;
    while let Some(next_dbl) = find_double_star_u16(trimmed, chunk_start) {
        if next_dbl > chunk_start {
            let mut matched_end = None;
            let first_pat = trimmed[chunk_start];
            for try_start in t_cursor..=raw_path.len() {
                if first_pat != b'*' as u16
                    && first_pat != b'?' as u16
                    && (try_start == raw_path.len()
                        || !raw_path[try_start].eq_literal_u16(first_pat, true))
                {
                    continue;
                }
                if let Some(end) = match_single_star_prefix_u16(
                    trimmed,
                    chunk_start,
                    next_dbl,
                    raw_path,
                    try_start,
                ) {
                    matched_end = Some(end);
                    break;
                }
            }
            let Some(end) = matched_end else {
                return Ok(false);
            };
            t_cursor = end;
        }
        chunk_start = next_dbl + 2;
    }
    if chunk_start == trimmed.len() {
        return Ok(true);
    }
    let first_pat = trimmed[chunk_start];
    for try_start in t_cursor..=raw_path.len() {
        if first_pat != b'*' as u16
            && first_pat != b'?' as u16
            && (try_start == raw_path.len() || !raw_path[try_start].eq_literal_u16(first_pat, true))
        {
            continue;
        }
        if match_single_star_anchored_u16(trimmed, chunk_start, trimmed.len(), raw_path, try_start)
        {
            return Ok(true);
        }
    }
    Ok(false)
}

pub(crate) fn dir_prefix_matches_u16(
    pattern: &[u16],
    raw_path: &[u16],
    base: &[u16],
) -> Result<bool, i32> {
    if pattern.len() > MAX_PATTERN_UNITS || raw_path.len() > MAX_TEXT_UNITS {
        return Err(STATUS_COMPATIBILITY);
    }
    let mut pat_pos = 0usize;
    while pat_pos < pattern.len() && pattern[pat_pos] == b'/' as u16 {
        pat_pos += 1;
    }
    let Some(last_slash) = pattern.iter().rposition(|&u| u == b'/' as u16) else {
        return Ok(true);
    };
    if last_slash < pat_pos {
        return Ok(true);
    }

    let mut path_pos = relative_start_after_base_u16(raw_path, base);
    while pat_pos < last_slash {
        let end = pattern[pat_pos..last_slash]
            .iter()
            .position(|&u| u == b'/' as u16)
            .map_or(last_slash, |rel| pat_pos + rel);
        if end == pat_pos {
            break;
        }
        let expected = &pattern[pat_pos..end];
        if expected
            .iter()
            .any(|&u| u == b'*' as u16 || u == b'?' as u16)
        {
            break;
        }
        if !expected.iter().all(|&u| is_native_glob_unit_u16(u)) {
            return Err(STATUS_COMPATIBILITY);
        }
        if path_pos > raw_path.len() {
            return Ok(true);
        }
        let slash_rel = raw_path[path_pos..]
            .iter()
            .position(|&u| u == b'/' as u16 || u == b'\\' as u16);
        let seg_end = slash_rel.map_or(raw_path.len(), |rel| path_pos + rel);
        let actual = &raw_path[path_pos..seg_end];
        if !actual.iter().all(|&u| is_native_glob_unit_u16(u)) {
            return Err(STATUS_COMPATIBILITY);
        }
        if actual.len() != expected.len()
            || !actual
                .iter()
                .zip(expected.iter())
                .all(|(&a, &b)| eq_glob_icase_u16(a, b))
        {
            return Ok(false);
        }
        if slash_rel.is_none() {
            return Ok(true);
        }
        path_pos = seg_end + 1;
        if end >= last_slash {
            break;
        }
        pat_pos = end + 1;
    }
    Ok(true)
}

/// # Safety
/// `pattern` (`pattern_len` units) and `name` (`name_len` units) stay readable for this call.
/// Returns `1` (match), `0` (no match), or negative ABI error (`-4` for compatibility fallback).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_glob_name_matches(
    pattern: *const u16,
    pattern_len: usize,
    name: *const u16,
    name_len: usize,
) -> i32 {
    if (pattern_len != 0 && pattern.is_null()) || (name_len != 0 && name.is_null()) {
        return -STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let pat_slice = if pattern_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(pattern, pattern_len) }
        };
        let name_slice = if name_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(name, name_len) }
        };
        name_matches_u16(pat_slice, name_slice).map(i32::from)
    }));
    match result {
        Ok(Ok(v)) => v,
        Ok(Err(status)) => -status,
        Err(_) => -STATUS_PANIC,
    }
}

/// # Safety
/// `pattern`, `raw_path`, and `base` slices stay readable for this synchronous call.
/// Returns `1` (match), `0` (no match), or negative ABI error (`-4` for compatibility fallback).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_glob_path_matches(
    pattern: *const u16,
    pattern_len: usize,
    raw_path: *const u16,
    raw_path_len: usize,
    base: *const u16,
    base_len: usize,
) -> i32 {
    if (pattern_len != 0 && pattern.is_null())
        || (raw_path_len != 0 && raw_path.is_null())
        || (base_len != 0 && base.is_null())
    {
        return -STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let pat_slice = if pattern_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(pattern, pattern_len) }
        };
        let path_slice = if raw_path_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(raw_path, raw_path_len) }
        };
        let base_slice = if base_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(base, base_len) }
        };
        path_matches_u16(pat_slice, path_slice, base_slice).map(i32::from)
    }));
    match result {
        Ok(Ok(v)) => v,
        Ok(Err(status)) => -status,
        Err(_) => -STATUS_PANIC,
    }
}

/// # Safety
/// `pattern`, `raw_path`, and `base` slices stay readable for this synchronous call.
/// Returns `1` (descend), `0` (prune), or negative ABI error (`-4` for compatibility fallback).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_glob_dir_prefix_matches(
    pattern: *const u16,
    pattern_len: usize,
    raw_path: *const u16,
    raw_path_len: usize,
    base: *const u16,
    base_len: usize,
) -> i32 {
    if (pattern_len != 0 && pattern.is_null())
        || (raw_path_len != 0 && raw_path.is_null())
        || (base_len != 0 && base.is_null())
    {
        return -STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let pat_slice = if pattern_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(pattern, pattern_len) }
        };
        let path_slice = if raw_path_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(raw_path, raw_path_len) }
        };
        let base_slice = if base_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(base, base_len) }
        };
        dir_prefix_matches_u16(pat_slice, path_slice, base_slice).map(i32::from)
    }));
    match result {
        Ok(Ok(v)) => v,
        Ok(Err(status)) => -status,
        Err(_) => -STATUS_PANIC,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn u16s(s: &str) -> Vec<u16> {
        s.encode_utf16().collect()
    }

    #[test]
    fn name_path_and_dir_prefix_matching_match_kotlin_glob_contract() {
        assert_eq!(name_matches_u16(&u16s("*.KT"), &u16s("main.kt")), Ok(true));
        assert_eq!(
            name_matches_u16(&u16s("a?c.kt"), &u16s("abbc.kt")),
            Ok(false)
        );
        assert_eq!(
            name_matches_u16(&u16s("foo[1]+(bar).kt"), &u16s("FOO[1]+(bar).KT")),
            Ok(true)
        );
        assert_eq!(name_matches_u16(&u16s("文档/*.md"), &u16s("x")), Ok(false));
        assert_eq!(
            name_matches_u16(&u16s("a*b"), &u16s("a\nb")),
            Err(STATUS_COMPATIBILITY)
        );
        assert_eq!(
            name_matches_u16(&u16s("a\\b"), &u16s("a\\b")),
            Err(STATUS_COMPATIBILITY)
        );

        let base = u16s("C:/root/");
        assert_eq!(
            path_matches_u16(
                &u16s("**/test/*.kt"),
                &u16s("C:\\root\\a\\b\\test\\x.kt"),
                &base
            ),
            Ok(true)
        );
        assert_eq!(
            path_matches_u16(&u16s("**/test/*.kt"), &u16s("C:\\root\\test\\x.kt"), &base),
            Ok(false)
        );
        assert_eq!(
            path_matches_u16(&u16s("src/*.kt"), &u16s("C:/root/src/main/a.kt"), &base),
            Ok(false)
        );
        assert_eq!(
            path_matches_u16(
                &u16s("文档/**/说明?.txt"),
                &u16s("C:/root/文档/子目录/说明1.TXT"),
                &base
            ),
            Ok(true)
        );
        assert_eq!(
            path_matches_u16(&u16s("/文档//**/*.txt"), &u16s("C:/root/文档/a.txt"), &base),
            Ok(false)
        );

        assert_eq!(
            dir_prefix_matches_u16(&u16s("SRC/main/*.kt"), &u16s("C:/root/src"), &base),
            Ok(true)
        );
        assert_eq!(
            dir_prefix_matches_u16(&u16s("SRC/main/*.kt"), &u16s("C:\\root\\src\\test"), &base),
            Ok(false)
        );
        assert_eq!(
            dir_prefix_matches_u16(&u16s("/src//main/*.kt"), &u16s("C:/root/src/other"), &base),
            Ok(true)
        );
    }
}
