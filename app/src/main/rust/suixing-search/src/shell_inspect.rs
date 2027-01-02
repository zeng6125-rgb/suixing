//! Zero-backtracking UTF-16 shell command inspection behind the shared C ABI.
//!
//! Covers three hot per-command scanners without JVM Regex backtracking:
//! 1. `sx_shell_drives_ui` (TouchFx episode gating for `input`, `am start`, `monkey`)
//! 2. `sx_shell_inspect_input_fx` (`drawInputFx` overlay event extraction + coordinates)
//! 3. `sx_shell_parse_setting_write` (`settings put <system|secure|global> <key> <value>` spans)

use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR};
use std::borrow::Cow;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::slice;

const MAX_COMMAND_UNITS: usize = 1024 * 1024;
const STATUS_COMPATIBILITY: i32 = 4;

const FX_FLAG_TAP: u32 = 1 << 0;
const FX_FLAG_LONG_PRESS: u32 = 1 << 1;
const FX_FLAG_SWIPE_HOLD: u32 = 1 << 2;
const FX_FLAG_SWIPE: u32 = 1 << 3;
const FX_FLAG_HANDOFF: u32 = 1 << 4;
const FX_FLAG_TEXT_OR_KEY: u32 = 1 << 5;
const PRE_FLAG_DRIVES_UI: u32 = 1 << 6;
const PRE_FLAG_READ_ONLY: u32 = 1 << 7;
const PRE_FLAG_NEEDS_BASH: u32 = 1 << 8;
const PRE_FLAG_SETTING_PUT: u32 = 1 << 9;

const SETTING_NS_SYSTEM: u32 = 0;
const SETTING_NS_SECURE: u32 = 1;
const SETTING_NS_GLOBAL: u32 = 2;

/// # Safety
/// `cmd` must point to `len` readable UTF-16 units when `len > 0`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_shell_drives_ui(cmd: *const u16, len: usize) -> i32 {
    if len > MAX_COMMAND_UNITS {
        return STATUS_COMPATIBILITY;
    }
    if len != 0 && cmd.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let units = if len == 0 {
            &[]
        } else {
            // SAFETY: Caller guarantees `len` readable UTF-16 units for this synchronous call.
            unsafe { slice::from_raw_parts(cmd, len) }
        };
        if shell_drives_ui(units) { 1 } else { 0 }
    }));
    result.unwrap_or(STATUS_PANIC)
}

/// # Safety
/// `cmd` must be valid for `len` UTF-16 units when `len > 0`, and `out_words` must point to 9
/// writable `u32` slots (`flags`, `tap_x`, `tap_y`, `lp_x`, `lp_y`, `sx1`, `sy1`, `sx2`, `sy2`).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_shell_inspect_input_fx(
    cmd: *const u16,
    len: usize,
    out_words: *mut u32,
) -> i32 {
    if out_words.is_null() || (len != 0 && cmd.is_null()) {
        return STATUS_REQUEST_ERROR;
    }
    if len > MAX_COMMAND_UNITS {
        return STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let units = if len == 0 {
            &[]
        } else {
            // SAFETY: Caller guarantees `len` readable UTF-16 units for this synchronous call.
            unsafe { slice::from_raw_parts(cmd, len) }
        };
        // SAFETY: Caller provides writable 9-element `[u32; 9]` storage.
        let words = unsafe { slice::from_raw_parts_mut(out_words, 9) };
        words.fill(0);
        inspect_input_fx(units, words);
    }));
    match result {
        Ok(()) => STATUS_OK,
        Err(_) => STATUS_PANIC,
    }
}

/// Fused single-JNI pre-execution scanner for `run_shell` / `bash`.
///
/// Writes 9 `u32` words: `words[0]` combines the 6 FX flags (bits 0..5) with
/// `PRE_FLAG_DRIVES_UI` (bit 6), `PRE_FLAG_READ_ONLY` (bit 7), and `PRE_FLAG_NEEDS_BASH` (bit 8);
/// `words[1..9]` hold the FX coordinates when `(words[0] & 0x3F) != 0`.
///
/// # Safety
/// `cmd` must be valid for `len` UTF-16 units when `len > 0`, and `out_words` must point to 9
/// writable `u32` slots.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_shell_pre_inspect(
    cmd: *const u16,
    len: usize,
    out_words: *mut u32,
) -> i32 {
    if out_words.is_null() || (len != 0 && cmd.is_null()) {
        return STATUS_REQUEST_ERROR;
    }
    if len > MAX_COMMAND_UNITS {
        return STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let units = if len == 0 {
            &[]
        } else {
            // SAFETY: Caller guarantees `len` readable UTF-16 units for this synchronous call.
            unsafe { slice::from_raw_parts(cmd, len) }
        };
        // SAFETY: Caller provides writable 9-element `[u32; 9]` storage.
        let words = unsafe { slice::from_raw_parts_mut(out_words, 9) };
        words.fill(0);
        pre_inspect_shell(units, words);
    }));
    match result {
        Ok(()) => STATUS_OK,
        Err(_) => STATUS_PANIC,
    }
}

/// # Safety
/// `cmd` must be valid for `len` UTF-16 units when `len > 0`, and `out_fields` must point to 5
/// writable `u32` slots (`ns_code`, `key_start`, `key_end`, `raw_start`, `raw_end`).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_shell_parse_setting_write(
    cmd: *const u16,
    len: usize,
    out_fields: *mut u32,
) -> i32 {
    if out_fields.is_null() || (len != 0 && cmd.is_null()) {
        return STATUS_REQUEST_ERROR;
    }
    if len > MAX_COMMAND_UNITS {
        return STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let units = if len == 0 {
            &[]
        } else {
            // SAFETY: Caller guarantees `len` readable UTF-16 units for this synchronous call.
            unsafe { slice::from_raw_parts(cmd, len) }
        };
        // SAFETY: Caller provides writable 5-element `[u32; 5]` storage.
        let fields = unsafe { slice::from_raw_parts_mut(out_fields, 5) };
        fields.fill(0);
        match parse_setting_write(units) {
            Some(parsed) => {
                fields[0] = parsed.ns;
                fields[1] = parsed.key_start as u32;
                fields[2] = parsed.key_end as u32;
                fields[3] = parsed.raw_start as u32;
                fields[4] = parsed.raw_end as u32;
                1
            }
            None => 0,
        }
    }));
    result.unwrap_or(STATUS_PANIC)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct SettingWriteSpans {
    ns: u32,
    key_start: usize,
    key_end: usize,
    raw_start: usize,
    raw_end: usize,
}

#[inline]
fn is_ascii_ws(u: u16) -> bool {
    matches!(u, 0x0020 | 0x0009 | 0x000A | 0x000B | 0x000C | 0x000D)
}

#[inline]
fn is_ascii_digit(u: u16) -> bool {
    matches!(u, 0x0030..=0x0039)
}

#[inline]
fn is_ascii_word(u: u16) -> bool {
    matches!(u, 0x0030..=0x0039 | 0x0041..=0x005A | 0x005F | 0x0061..=0x007A)
}

#[inline]
fn is_word_boundary(u: &[u16], idx: usize) -> bool {
    let before = idx > 0 && is_ascii_word(u[idx - 1]);
    let after = idx < u.len() && is_ascii_word(u[idx]);
    before != after
}

#[inline]
fn is_line_terminator(u: u16) -> bool {
    matches!(u, 0x000A | 0x000D | 0x0085 | 0x2028 | 0x2029)
}

#[inline]
fn starts_with_ascii(u: &[u16], at: usize, lit: &[u8]) -> bool {
    let Some(slice) = u.get(at..at + lit.len()) else {
        return false;
    };
    slice
        .iter()
        .zip(lit.iter())
        .all(|(&unit, &byte)| unit == byte as u16)
}

#[inline]
fn skip_ws(u: &[u16], mut pos: usize) -> usize {
    while pos < u.len() && is_ascii_ws(u[pos]) {
        pos += 1;
    }
    pos
}

#[inline]
fn skip_non_ws(u: &[u16], mut pos: usize) -> usize {
    while pos < u.len() && !is_ascii_ws(u[pos]) {
        pos += 1;
    }
    pos
}

fn scan_digits(u: &[u16], pos: usize) -> Option<(usize, usize)> {
    let mut end = pos;
    while end < u.len() && is_ascii_digit(u[end]) {
        end += 1;
    }
    if end > pos { Some((pos, end)) } else { None }
}

fn parse_digits_f32(digits: &[u16]) -> f32 {
    let mut first_nz = 0;
    while first_nz < digits.len() && digits[first_nz] == b'0' as u16 {
        first_nz += 1;
    }
    if first_nz == digits.len() {
        return 0.0;
    }
    let trimmed = &digits[first_nz..];
    if trimmed.len() > 48 {
        return f32::INFINITY;
    }
    let mut buf = [0u8; 48];
    for (dst, &src) in buf[..trimmed.len()].iter_mut().zip(trimmed.iter()) {
        *dst = src as u8;
    }
    std::str::from_utf8(&buf[..trimmed.len()])
        .ok()
        .and_then(|s| s.parse::<f32>().ok())
        .unwrap_or(f32::INFINITY)
}

// Android accepts an optional input source before the display flag and verb.
fn input_args_start(u: &[u16], after_input: usize) -> usize {
    const SOURCES: &[&[u8]] = &[
        b"keyboard",
        b"dpad",
        b"gamepad",
        b"touchscreen",
        b"mouse",
        b"stylus",
        b"trackball",
        b"touchpad",
        b"touchnavigation",
        b"joystick",
        b"rotaryencoder",
    ];
    let start = skip_ws(u, after_input);
    let end = skip_non_ws(u, start);
    if SOURCES
        .iter()
        .any(|source| eq_ascii(&u[start..end], source))
    {
        skip_ws(u, end)
    } else {
        start
    }
}

fn shell_drives_ui(u: &[u16]) -> bool {
    const INPUT_VERBS: [&[u8]; 8] = [
        b"longpress",
        b"draganddrop",
        b"keyevent",
        b"swipe",
        b"text",
        b"drag",
        b"roll",
        b"tap",
    ];
    let mut i = 0;
    while let Some(rel) = u[i..].iter().position(|&c| matches!(c, 0x69 | 0x61 | 0x6d)) {
        i += rel;
        if !is_word_boundary(u, i) {
            i += 1;
            continue;
        }
        if starts_with_ascii(u, i, b"input") && i + 5 < u.len() && is_ascii_ws(u[i + 5]) {
            let p0 = input_args_start(u, i + 5);
            // Try optional `-d <(-?\d+)>` before `\s+<verb>\b`, else match `<verb>\b` directly.
            let mut matched_end = None;
            let mut explicit_display: Option<&[u16]> = None;

            if starts_with_ascii(u, p0, b"-d") && p0 + 2 < u.len() && is_ascii_ws(u[p0 + 2]) {
                let d_start = skip_ws(u, p0 + 2);
                let mut d_cursor = d_start;
                if d_cursor < u.len() && u[d_cursor] == b'-' as u16 {
                    d_cursor += 1;
                }
                if let Some((_, d_end)) = scan_digits(u, d_cursor) {
                    if d_end < u.len() && is_ascii_ws(u[d_end]) {
                        let v_start = skip_ws(u, d_end);
                        for verb in INPUT_VERBS {
                            if starts_with_ascii(u, v_start, verb)
                                && is_word_boundary(u, v_start + verb.len())
                            {
                                matched_end = Some(v_start + verb.len());
                                explicit_display = Some(&u[d_start..d_end]);
                                break;
                            }
                        }
                    }
                }
            }
            if matched_end.is_none() {
                for verb in INPUT_VERBS {
                    if starts_with_ascii(u, p0, verb) && is_word_boundary(u, p0 + verb.len()) {
                        matched_end = Some(p0 + verb.len());
                        break;
                    }
                }
            }
            if let Some(end) = matched_end {
                if display_is_main(explicit_display) {
                    return true;
                }
                i = end;
                continue;
            }
        } else if starts_with_ascii(u, i, b"am") && i + 2 < u.len() && is_ascii_ws(u[i + 2]) {
            let s = skip_ws(u, i + 2);
            if starts_with_ascii(u, s, b"start") && is_word_boundary(u, s + 5) {
                let args_start = s + 5;
                let args_end = scan_command_tail(u, args_start);
                let args = &u[args_start..args_end];
                if display_is_main(find_flag_int(args, b"--display")) {
                    return true;
                }
                i = args_end;
                continue;
            }
        } else if starts_with_ascii(u, i, b"monkey") && is_word_boundary(u, i + 6) {
            let args_start = i + 6;
            let args_end = scan_command_tail(u, args_start);
            let args = &u[args_start..args_end];
            if has_monkey_package(args) && display_is_main(find_flag_int(args, b"--display-id")) {
                return true;
            }
            i = args_end;
            continue;
        }
        i += 1;
    }
    false
}

#[inline]
fn display_is_main(display: Option<&[u16]>) -> bool {
    match display {
        None => true,
        Some(slice) => slice.len() == 1 && slice[0] == b'0' as u16,
    }
}

#[inline]
fn scan_command_tail(u: &[u16], mut pos: usize) -> usize {
    while pos < u.len() {
        let ch = u[pos];
        if ch == b';' as u16 || ch == b'&' as u16 || ch == b'|' as u16 || ch == b'\n' as u16 {
            break;
        }
        pos += 1;
    }
    pos
}

/// Match `(?:^|\s)<flag>\s+(-?\d+)\b` left-to-right and return the first captured integer slice.
fn find_flag_int<'a>(args: &'a [u16], flag: &[u8]) -> Option<&'a [u16]> {
    let mut k = 0;
    while k < args.len() {
        let after_ws = if k == 0 || is_ascii_ws(args[k - 1]) {
            if is_ascii_ws(args[k]) { k + 1 } else { k }
        } else {
            k += 1;
            continue;
        };
        if starts_with_ascii(args, after_ws, flag)
            && after_ws + flag.len() < args.len()
            && is_ascii_ws(args[after_ws + flag.len()])
        {
            let num_start = skip_ws(args, after_ws + flag.len());
            let mut cursor = num_start;
            if cursor < args.len() && args[cursor] == b'-' as u16 {
                cursor += 1;
            }
            if let Some((_, num_end)) = scan_digits(args, cursor) {
                if is_word_boundary(args, num_end) {
                    return Some(&args[num_start..num_end]);
                }
            }
        }
        k += 1;
    }
    None
}

/// Match `(?:^|\s)-p\s+\S+` inside monkey arguments.
fn has_monkey_package(args: &[u16]) -> bool {
    let mut k = 0;
    while k < args.len() {
        let at_start = k == 0 || is_ascii_ws(args[k]);
        if !at_start {
            k += 1;
            continue;
        }
        let p_pos = if is_ascii_ws(args[k]) { k + 1 } else { k };
        if starts_with_ascii(args, p_pos, b"-p")
            && p_pos + 2 < args.len()
            && is_ascii_ws(args[p_pos + 2])
        {
            let pkg_start = skip_ws(args, p_pos + 2);
            if pkg_start < args.len() && !is_ascii_ws(args[pkg_start]) {
                return true;
            }
        }
        k += 1;
    }
    false
}

fn inspect_input_fx(u: &[u16], words: &mut [u32]) {
    let mut flags = 0u32;
    let may_have_input = u.windows(5).any(|w| w == [105, 110, 112, 117, 116]);

    // Check `FX_HANDOFF` (`\b(?:am\s+start(?:-activity)?|monkey)\b`) independently first so we
    // also know whether `text-or-key` is suppressed.
    if scan_handoff_cmd(u) {
        flags |= FX_FLAG_HANDOFF;
    }

    if may_have_input {
        let mut checkpoints = Vec::new();
        let mut i = 0;
        while i + 5 < u.len() {
            if !is_word_boundary(u, i) || !starts_with_ascii(u, i, b"input") {
                i += 1;
                continue;
            }
            if !is_ascii_ws(u[i + 5]) {
                i += 1;
                continue;
            }
            checkpoints.clear();
            let first = input_args_start(u, i + 5);
            let mut pos = first;
            while pos < u.len() && u[pos] == b'-' as u16 {
                let after_flag = skip_non_ws(u, pos);
                if after_flag == pos || after_flag >= u.len() || !is_ascii_ws(u[after_flag]) {
                    break;
                }
                let val_start = skip_ws(u, after_flag);
                let after_val = skip_non_ws(u, val_start);
                if after_val == val_start || after_val >= u.len() || !is_ascii_ws(u[after_val]) {
                    break;
                }
                pos = skip_ws(u, after_val);
                checkpoints.push(pos);
            }

            // Greedy `*` tries longer option chains before shorter ones (`FX_INPUT`).
            for action_at in checkpoints.iter().rev().copied().chain([first]) {
                if (flags & FX_FLAG_TAP) == 0 {
                    if let Some((x, y)) = match_two_coord_action(u, action_at, b"tap") {
                        flags |= FX_FLAG_TAP;
                        words[1] = x.to_bits();
                        words[2] = y.to_bits();
                    }
                }
                if (flags & FX_FLAG_LONG_PRESS) == 0 {
                    if let Some((x, y)) = match_two_coord_action(u, action_at, b"longpress")
                        .or_else(|| match_two_coord_action(u, action_at, b"draganddrop"))
                    {
                        flags |= FX_FLAG_LONG_PRESS;
                        words[3] = x.to_bits();
                        words[4] = y.to_bits();
                    }
                }
                if (flags & FX_FLAG_SWIPE_HOLD) == 0 {
                    if let Some((x, y)) = match_swipe_hold(u, action_at) {
                        flags |= FX_FLAG_SWIPE_HOLD;
                        flags &= !FX_FLAG_SWIPE;
                        words[5] = x.to_bits();
                        words[6] = y.to_bits();
                        words[7] = 0;
                        words[8] = 0;
                    }
                }
                if (flags & (FX_FLAG_SWIPE_HOLD | FX_FLAG_SWIPE)) == 0 {
                    if let Some((x1, y1, x2, y2)) = match_swipe(u, action_at) {
                        flags |= FX_FLAG_SWIPE;
                        words[5] = x1.to_bits();
                        words[6] = y1.to_bits();
                        words[7] = x2.to_bits();
                        words[8] = y2.to_bits();
                    }
                }
                if (flags & FX_FLAG_HANDOFF) == 0 && match_handoff_key(u, action_at) {
                    flags |= FX_FLAG_HANDOFF;
                    flags &= !FX_FLAG_TEXT_OR_KEY;
                }
                if (flags & (FX_FLAG_HANDOFF | FX_FLAG_TEXT_OR_KEY)) == 0
                    && match_text_or_key(u, action_at)
                {
                    flags |= FX_FLAG_TEXT_OR_KEY;
                }
            }
            i += 5;
        }
    }

    if (flags & FX_FLAG_HANDOFF) != 0 {
        flags &= !FX_FLAG_TEXT_OR_KEY;
        words[0] = flags;
    } else {
        words[0] = flags;
    }
}

fn scan_handoff_cmd(u: &[u16]) -> bool {
    let mut i = 0;
    while let Some(rel) = u[i..].iter().position(|&c| matches!(c, 0x61 | 0x6d)) {
        i += rel;
        if !is_word_boundary(u, i) {
            i += 1;
            continue;
        }
        if starts_with_ascii(u, i, b"am") && i + 2 < u.len() && is_ascii_ws(u[i + 2]) {
            let s = skip_ws(u, i + 2);
            if starts_with_ascii(u, s, b"start") {
                if starts_with_ascii(u, s + 5, b"-activity") && is_word_boundary(u, s + 14) {
                    return true;
                }
                if is_word_boundary(u, s + 5) {
                    return true;
                }
            }
        } else if starts_with_ascii(u, i, b"monkey") && is_word_boundary(u, i + 6) {
            return true;
        }
        i += 1;
    }
    false
}

fn match_two_coord_action(u: &[u16], at: usize, verb: &[u8]) -> Option<(f32, f32)> {
    if !starts_with_ascii(u, at, verb) {
        return None;
    }
    let after_verb = at + verb.len();
    if after_verb >= u.len() || !is_ascii_ws(u[after_verb]) {
        return None;
    }
    let x_start = skip_ws(u, after_verb);
    let (xs, xe) = scan_digits(u, x_start)?;
    if xe >= u.len() || !is_ascii_ws(u[xe]) {
        return None;
    }
    let y_start = skip_ws(u, xe);
    let (ys, ye) = scan_digits(u, y_start)?;
    Some((parse_digits_f32(&u[xs..xe]), parse_digits_f32(&u[ys..ye])))
}

fn match_swipe_hold(u: &[u16], at: usize) -> Option<(f32, f32)> {
    if !starts_with_ascii(u, at, b"swipe") {
        return None;
    }
    let after_verb = at + 5;
    if after_verb >= u.len() || !is_ascii_ws(u[after_verb]) {
        return None;
    }
    let x1_start = skip_ws(u, after_verb);
    let (x1s, x1e) = scan_digits(u, x1_start)?;
    if x1e >= u.len() || !is_ascii_ws(u[x1e]) {
        return None;
    }
    let y1_start = skip_ws(u, x1e);
    let (y1s, y1e) = scan_digits(u, y1_start)?;
    if y1e >= u.len() || !is_ascii_ws(u[y1e]) {
        return None;
    }
    let x2_start = skip_ws(u, y1e);
    let x1 = &u[x1s..x1e];
    let x2e = x2_start + x1.len();
    if u.get(x2_start..x2e) != Some(x1) || x2e >= u.len() || !is_ascii_ws(u[x2e]) {
        return None;
    }
    let y2_start = skip_ws(u, x2e);
    let y1 = &u[y1s..y1e];
    let y2e = y2_start + y1.len();
    if u.get(y2_start..y2e) != Some(y1) {
        return None;
    }
    if y2e < u.len() && !is_ascii_ws(u[y2e]) {
        return None;
    }
    Some((parse_digits_f32(x1), parse_digits_f32(y1)))
}

fn match_swipe(u: &[u16], at: usize) -> Option<(f32, f32, f32, f32)> {
    if !starts_with_ascii(u, at, b"swipe") {
        return None;
    }
    let after_verb = at + 5;
    if after_verb >= u.len() || !is_ascii_ws(u[after_verb]) {
        return None;
    }
    let x1_start = skip_ws(u, after_verb);
    let (x1s, x1e) = scan_digits(u, x1_start)?;
    if x1e >= u.len() || !is_ascii_ws(u[x1e]) {
        return None;
    }
    let y1_start = skip_ws(u, x1e);
    let (y1s, y1e) = scan_digits(u, y1_start)?;
    if y1e >= u.len() || !is_ascii_ws(u[y1e]) {
        return None;
    }
    let x2_start = skip_ws(u, y1e);
    let (x2s, x2e) = scan_digits(u, x2_start)?;
    if x2e >= u.len() || !is_ascii_ws(u[x2e]) {
        return None;
    }
    let y2_start = skip_ws(u, x2e);
    let (y2s, y2e) = scan_digits(u, y2_start)?;
    Some((
        parse_digits_f32(&u[x1s..x1e]),
        parse_digits_f32(&u[y1s..y1e]),
        parse_digits_f32(&u[x2s..x2e]),
        parse_digits_f32(&u[y2s..y2e]),
    ))
}

fn match_handoff_key(u: &[u16], at: usize) -> bool {
    if !starts_with_ascii(u, at, b"keyevent") {
        return false;
    }
    let after_verb = at + 8;
    if after_verb >= u.len() || !is_ascii_ws(u[after_verb]) {
        return false;
    }
    let key_start = skip_ws(u, after_verb);
    for key in [
        b"3".as_slice(),
        b"187".as_slice(),
        b"KEYCODE_HOME".as_slice(),
        b"KEYCODE_APP_SWITCH".as_slice(),
    ] {
        if starts_with_ascii(u, key_start, key) && is_word_boundary(u, key_start + key.len()) {
            return true;
        }
    }
    false
}

fn match_text_or_key(u: &[u16], at: usize) -> bool {
    let verb_len = if starts_with_ascii(u, at, b"text") {
        4
    } else if starts_with_ascii(u, at, b"keyevent") {
        8
    } else {
        return false;
    };
    let after_verb = at + verb_len;
    if after_verb >= u.len() || !is_ascii_ws(u[after_verb]) {
        return false;
    }
    let arg_start = skip_ws(u, after_verb);
    arg_start < u.len() && !is_ascii_ws(u[arg_start])
}

/// Match Java `Regex("""^\s*settings\s+put\s+(system|secure|global)\s+(\S+)\s+(.+)$""")`.
fn parse_setting_write(u: &[u16]) -> Option<SettingWriteSpans> {
    // Java `$` without MULTILINE allows at most one optional final line terminator (`\r\n` or single
    // terminator). Strip it to compute `effective_end`, then require non-empty value with no line
    // terminators before `effective_end`.
    let effective_end = if u.len() >= 2 && u[u.len() - 2] == 0x000D && u[u.len() - 1] == 0x000A {
        u.len() - 2
    } else if let Some(&last) = u.last() {
        if is_line_terminator(last) {
            u.len() - 1
        } else {
            u.len()
        }
    } else {
        return None;
    };

    let head = &u[..effective_end];
    let mut pos = skip_ws(head, 0);
    if !starts_with_ascii(head, pos, b"settings") {
        return None;
    }
    pos += 8;
    if pos >= head.len() || !is_ascii_ws(head[pos]) {
        return None;
    }
    pos = skip_ws(head, pos);
    if !starts_with_ascii(head, pos, b"put") {
        return None;
    }
    pos += 3;
    if pos >= head.len() || !is_ascii_ws(head[pos]) {
        return None;
    }
    pos = skip_ws(head, pos);

    let (ns, ns_len) = if starts_with_ascii(head, pos, b"system") {
        (SETTING_NS_SYSTEM, 6)
    } else if starts_with_ascii(head, pos, b"secure") {
        (SETTING_NS_SECURE, 6)
    } else if starts_with_ascii(head, pos, b"global") {
        (SETTING_NS_GLOBAL, 6)
    } else {
        return None;
    };
    pos += ns_len;
    if pos >= head.len() || !is_ascii_ws(head[pos]) {
        return None;
    }
    let key_start = skip_ws(head, pos);
    let key_end = skip_non_ws(head, key_start);
    if key_end == key_start || key_end >= head.len() || !is_ascii_ws(head[key_end]) {
        return None;
    }
    // `\s+` is greedy, so if everything remaining in `head` is whitespace, the last unit stays in
    // `(.+)` (meaning at least 2 units are needed after `key_end` when all are whitespace).
    let after_ws = skip_ws(head, key_end);
    let raw_start = if after_ws == head.len() {
        if after_ws - key_end < 2 {
            return None;
        }
        after_ws - 1
    } else {
        after_ws
    };
    if head[raw_start..].iter().any(|&c| is_line_terminator(c)) {
        return None;
    }
    Some(SettingWriteSpans {
        ns,
        key_start,
        key_end,
        raw_start,
        raw_end: effective_end,
    })
}

fn pre_inspect_shell(u: &[u16], words: &mut [u32]) {
    inspect_input_fx(u, words);
    if shell_drives_ui(u) {
        words[0] |= PRE_FLAG_DRIVES_UI;
    }
    if is_likely_read_only_shell_command(u) {
        words[0] |= PRE_FLAG_READ_ONLY;
    }
    if shell_needs_bash(u) {
        words[0] |= PRE_FLAG_NEEDS_BASH;
    }
    if parse_setting_write(u).is_some() {
        words[0] |= PRE_FLAG_SETTING_PUT;
    }
}

#[inline]
fn eq_ascii(u: &[u16], lit: &[u8]) -> bool {
    u.len() == lit.len()
        && u.iter()
            .zip(lit.iter())
            .all(|(&unit, &byte)| unit == byte as u16)
}

#[inline]
fn ends_with_ascii(u: &[u16], lit: &[u8]) -> bool {
    u.len() >= lit.len() && eq_ascii(&u[u.len() - lit.len()..], lit)
}

fn is_env_assignment(token: &[u16]) -> bool {
    let Some(eq) = token.iter().position(|&c| c == b'=' as u16) else {
        return false;
    };
    if eq == 0 {
        return false;
    }
    let first = token[0];
    if !matches!(first, 0x5F | 0x41..=0x5A | 0x61..=0x7A) {
        return false;
    }
    token[1..eq].iter().all(|&c| is_ascii_word(c))
}

fn is_strict_readonly_cmd(cmd: &[u16]) -> bool {
    const CMDS: &[&[u8]] = &[
        b"ls", b"ll", b"cat", b"head", b"tail", b"pwd", b"id", b"whoami", b"uname", b"date",
        b"getprop", b"ps", b"df", b"du", b"free", b"stat", b"wc", b"grep", b"egrep", b"fgrep",
        b"rg", b"which", b"type", b"echo", b"printf", b"env", b"printenv", b"dumpsys", b"wm",
        b"logcat", b"uptime", b"hostname", b"realpath", b"readlink", b"dirname", b"basename",
        b"file", b"md5sum", b"sha256sum", b"sha1sum", b"cksum", b"tr", b"cut", b"sort", b"uniq",
        b"nl", b"rev", b"fold", b"diff", b"cmp", b"comm", b"input", b"am", b"monkey", b"ip",
        b"ifconfig", b"ss", b"netstat", b"ping", b"true", b"false", b"test", b"[", b"[[", b"expr",
        b"seq", b"lsmod", b"lscpu",
    ];
    CMDS.iter().any(|&lit| eq_ascii(cmd, lit))
}

fn is_find_mutation_flag(arg: &[u16]) -> bool {
    const FLAGS: &[&[u8]] = &[
        b"-delete", b"-exec", b"-execdir", b"-ok", b"-okdir", b"-fprint", b"-fprint0",
        b"-fprintf", b"-fls",
    ];
    FLAGS.iter().any(|&lit| eq_ascii(arg, lit))
}

fn is_git_readonly_subcmd(sub: &[u16]) -> bool {
    const SUBS: &[&[u8]] = &[
        b"status", b"log", b"diff", b"show", b"rev-parse", b"ls-files", b"describe", b"remote",
    ];
    SUBS.iter().any(|&lit| eq_ascii(sub, lit))
}

// The segment scanner has already validated quotes and substitutions. Borrow plain words
// and only unquote arguments the classifier actually needs to examine.
fn shell_words(mut segment: &[u16]) -> impl Iterator<Item = Cow<'_, [u16]>> {
    std::iter::from_fn(move || {
        segment = &segment[skip_ws(segment, 0)..];
        if segment.is_empty() {
            return None;
        }
        let mut quote = None;
        let mut i = 0;
        let mut start = 0;
        let mut decoded = Vec::new();
        while i < segment.len() {
            let c = segment[i];
            if quote.is_none() && is_ascii_ws(c) {
                break;
            }
            if c == b'\\' as u16 && quote != Some(b'\'' as u16) {
                decoded.extend_from_slice(&segment[start..i]);
                start = i + 1;
                i = (i + 2).min(segment.len());
                continue;
            }
            if quote == Some(c) || (quote.is_none() && matches!(c, 0x22 | 0x27)) {
                decoded.extend_from_slice(&segment[start..i]);
                start = i + 1;
                quote = if quote.is_some() { None } else { Some(c) };
            }
            i += 1;
        }
        let word = if start == 0 {
            Cow::Borrowed(&segment[..i])
        } else {
            decoded.extend_from_slice(&segment[start..i]);
            Cow::Owned(decoded)
        };
        segment = &segment[i..];
        Some(word)
    })
}

fn read_only_segment(segment: &[u16], saw_any: &mut bool) -> bool {
    let mut words = shell_words(segment);
    let Some(mut cmd) = words.next() else {
        return true;
    };
    *saw_any = true;
    while is_env_assignment(&cmd) {
        let Some(next) = words.next() else {
            return false;
        };
        cmd = next;
    }
    if eq_ascii(&cmd, b"$BB")
        || ends_with_ascii(&cmd, b"/libbusybox.so")
        || eq_ascii(&cmd, b"busybox")
    {
        let Some(next) = words.next() else {
            return false;
        };
        cmd = next;
    }
    let base = cmd.rsplit(|&c| c == b'/' as u16).next().unwrap();
    if is_strict_readonly_cmd(base) {
        true
    } else if eq_ascii(base, b"pm") {
        words.next().is_some_and(|a| {
            eq_ascii(&a, b"list") || eq_ascii(&a, b"path") || eq_ascii(&a, b"dump")
        })
    } else if eq_ascii(base, b"settings") {
        words
            .next()
            .is_some_and(|a| eq_ascii(&a, b"get") || eq_ascii(&a, b"list"))
    } else if eq_ascii(base, b"find") {
        !words.any(|a| is_find_mutation_flag(&a))
    } else if eq_ascii(base, b"git") {
        while let Some(arg) = words.next() {
            if !eq_ascii(&arg, b"-C")
                && !eq_ascii(&arg, b"--git-dir")
                && !eq_ascii(&arg, b"--work-tree")
            {
                return is_git_readonly_subcmd(&arg);
            }
            words.next();
        }
        false
    } else {
        false
    }
}

fn is_likely_read_only_shell_command(raw: &[u16]) -> bool {
    let mut start = 0;
    let mut end = raw.len();
    while start < end && is_ascii_ws(raw[start]) {
        start += 1;
    }
    while end > start && is_ascii_ws(raw[end - 1]) {
        end -= 1;
    }
    let u = &raw[start..end];
    if u.is_empty() || u.len() > 4_096 {
        return false;
    }
    let mut in_single = false;
    let mut in_double = false;
    let mut escaped = false;
    let mut saw_any = false;
    let mut seg_start = 0usize;
    let mut i = 0usize;
    while i < u.len() {
        let c = u[i];
        if escaped {
            escaped = false;
            i += 1;
            continue;
        }
        if c == b'\\' as u16 && !in_single {
            escaped = true;
            i += 1;
            continue;
        }
        if c == b'\'' as u16 && !in_double {
            in_single = !in_single;
            i += 1;
            continue;
        }
        if c == b'"' as u16 && !in_single {
            in_double = !in_double;
            i += 1;
            continue;
        }
        if !in_single && (c == b'`' as u16 || (c == b'$' as u16 && i + 1 < u.len() && u[i + 1] == b'(' as u16)) {
            return false;
        }
        if !in_single && !in_double {
            match c {
                0x3E | 0x28 | 0x29 | 0x7B | 0x7D => return false, // > ( ) { }
                0x7C | 0x3B | 0x0A | 0x26 => {
                    let doubled = matches!(c, 0x7C | 0x26) && u.get(i + 1) == Some(&c);
                    if (c == 0x26 && !doubled) || !read_only_segment(&u[seg_start..i], &mut saw_any) {
                        return false;
                    }
                    i += usize::from(doubled);
                    seg_start = i + 1;
                }
                _ => {}
            }
        }
        i += 1;
    }
    !in_single && !in_double && read_only_segment(&u[seg_start..], &mut saw_any) && saw_any
}

/// Conservative detector for commands that rely on GNU Bash extensions or the bundled `$BB`
/// BusyBox variable. When false under `shell="auto"`, Android's lightweight `/system/bin/sh`
/// runs the POSIX command directly with ~2-3x lower startup overhead.
fn shell_needs_bash(u: &[u16]) -> bool {
    if u.is_empty() {
        return false;
    }
    let n = u.len();
    let mut i = 0usize;
    while i < n {
        let c = u[i];
        // $BB or ${...} (bash parameter expansions / arrays) or $'...' (ANSI-C quoting)
        if c == b'$' as u16 && i + 1 < n {
            let next = u[i + 1];
            if next == b'{' as u16 || next == b'\'' as u16 {
                return true;
            }
            if starts_with_ascii(u, i, b"$BB") && (i + 3 == n || !is_ascii_word(u[i + 3])) {
                return true;
            }
        }
        // [[, ((, <<<, <(, >( , =~, +=, &>
        if i + 1 < n {
            let next = u[i + 1];
            if (c == b'[' as u16 && next == b'[' as u16)
                || (c == b'(' as u16 && next == b'(' as u16)
                || (c == b'<' as u16 && next == b'(' as u16)
                || (c == b'>' as u16 && next == b'(' as u16)
                || (c == b'=' as u16 && next == b'~' as u16)
                || (c == b'+' as u16 && next == b'=' as u16)
                || (c == b'&' as u16 && next == b'>' as u16)
                || (c == b'.' as u16 && next == b'.' as u16)
            {
                return true;
            }
        }
        if c == b'<' as u16 && i + 2 < n && u[i + 1] == b'<' as u16 && u[i + 2] == b'<' as u16 {
            return true;
        }
        // Bash-specific keywords on word boundaries.
        if is_ascii_word(c) && (i == 0 || !is_ascii_word(u[i - 1])) {
            const BASH_WORDS: &[&[u8]] = &[
                b"declare", b"typeset", b"local", b"source", b"function", b"shopt", b"mapfile",
                b"readarray", b"pushd", b"popd", b"select", b"bash",
            ];
            for &kw in BASH_WORDS {
                if starts_with_ascii(u, i, kw) && is_word_boundary(u, i + kw.len()) {
                    return true;
                }
            }
        }
        i += 1;
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;

    fn u16s(s: &str) -> Vec<u16> {
        s.encode_utf16().collect()
    }

    fn inspect(s: &str) -> [u32; 9] {
        let mut out = [0u32; 9];
        inspect_input_fx(&u16s(s), &mut out);
        out
    }

    #[test]
    fn shell_drives_ui_matches_kotlin_rules() {
        for cmd in [
            "input tap 10 20",
            "input text example",
            "input -d 0 tap 10 20",
            "input -d 0 draganddrop 10 20 30 40 800",
            "am start -n example/.Main",
            "monkey -p example.app -c android.intent.category.LAUNCHER 1",
            "am start --display 4 -n example/.Main; input tap 10 20",
            "input roll 1 2",
        ] {
            assert!(shell_drives_ui(&u16s(cmd)), "{cmd}");
        }
        for cmd in [
            "ls -la",
            "cat report.txt",
            "dumpsys activity",
            "input -d 4 tap 10 20",
            "input -d 4 longpress 10 20",
            "am start --display 4 -n example/.Main",
            "am startservice -n example/.Svc",
            "monkey --display-id 4 -p example.app 1",
            "monkey --display-id 0 1",
            "am start --display 4 input tap 10 20",
        ] {
            assert!(!shell_drives_ui(&u16s(cmd)), "{cmd}");
        }
    }

    #[test]
    fn input_source_precedes_display_and_preserves_gestures() {
        let mut out = [0u32; 9];
        pre_inspect_shell(&u16s("input touchscreen tap 10 20"), &mut out);
        assert_ne!(out[0] & PRE_FLAG_DRIVES_UI, 0);
        assert_ne!(out[0] & FX_FLAG_TAP, 0);
        assert_eq!(f32::from_bits(out[1]), 10.0);
        assert_eq!(f32::from_bits(out[2]), 20.0);
        assert_eq!(inspect("input mouse -d 0 swipe 5 6 7 8")[0], FX_FLAG_SWIPE);
        assert_eq!(inspect("input keyboard keyevent 3")[0], FX_FLAG_HANDOFF);
        assert!(!shell_drives_ui(&u16s("input stylus -d 4 tap 1 2")));
        assert!(!shell_drives_ui(&u16s("input unknown tap 1 2")));
    }

    #[test]
    fn inspect_input_fx_extracts_gestures_and_precedence() {
        let tap = inspect("input -d 0 tap 12 34");
        assert_eq!(tap[0], FX_FLAG_TAP);
        assert_eq!(f32::from_bits(tap[1]), 12.0);
        assert_eq!(f32::from_bits(tap[2]), 34.0);

        let hold = inspect("input swipe 10 20 10 20 800");
        assert_eq!(hold[0], FX_FLAG_SWIPE_HOLD);
        assert_eq!(f32::from_bits(hold[5]), 10.0);
        assert_eq!(f32::from_bits(hold[6]), 20.0);

        let swipe = inspect("input swipe 10 20 30 40 200");
        assert_eq!(swipe[0], FX_FLAG_SWIPE);
        assert_eq!(
            (
                f32::from_bits(swipe[5]),
                f32::from_bits(swipe[6]),
                f32::from_bits(swipe[7]),
                f32::from_bits(swipe[8])
            ),
            (10.0, 20.0, 30.0, 40.0)
        );

        let handoff_suppressed_text = inspect("input keyevent KEYCODE_HOME");
        assert_eq!(handoff_suppressed_text[0], FX_FLAG_HANDOFF);

        let homescreen = inspect("input keyevent KEYCODE_HOMESCREEN");
        assert_eq!(homescreen[0], FX_FLAG_TEXT_OR_KEY);

        let am_start_service = inspect("am startservice -n a/.S");
        assert_eq!(am_start_service[0], 0);
        let am_start_activity = inspect("am start-activity -n a/.A");
        assert_eq!(am_start_activity[0], FX_FLAG_HANDOFF);

        let hold_beats_earlier_swipe = inspect("input swipe 10 20 30 40; input swipe 5 6 5 6 800");
        assert_eq!(hold_beats_earlier_swipe[0], FX_FLAG_SWIPE_HOLD);
        assert_eq!(f32::from_bits(hold_beats_earlier_swipe[5]), 5.0);
        assert_eq!(f32::from_bits(hold_beats_earlier_swipe[6]), 6.0);
    }

    #[test]
    fn inspect_handles_leading_zeros_and_giant_digit_overflow() {
        let huge = format!("input tap {} 20", "9".repeat(60));
        let out = inspect(&huge);
        assert_eq!(out[0], FX_FLAG_TAP);
        assert!(f32::from_bits(out[1]).is_infinite());
        assert_eq!(f32::from_bits(out[2]), 20.0);
    }

    #[test]
    fn parse_setting_write_matches_regex_boundaries() {
        let s = "settings put global adb_enabled \"1\"";
        let units = u16s(s);
        let parsed = parse_setting_write(&units).unwrap();
        assert_eq!(parsed.ns, SETTING_NS_GLOBAL);
        assert_eq!(
            String::from_utf16(&units[parsed.key_start..parsed.key_end]).unwrap(),
            "adb_enabled"
        );
        assert_eq!(
            String::from_utf16(&units[parsed.raw_start..parsed.raw_end]).unwrap(),
            "\"1\""
        );

        assert!(parse_setting_write(&u16s("settings put system a b\n")).is_some());
        assert!(parse_setting_write(&u16s("settings put secure a b\r\n")).is_some());
        assert!(parse_setting_write(&u16s("settings put vendor a b")).is_none());
        assert!(parse_setting_write(&u16s("settings put global k ")).is_none());
        assert!(parse_setting_write(&u16s("settings put global k  ")).is_some());
        assert!(parse_setting_write(&u16s("settings put global k 1\n2")).is_none());
        assert!(parse_setting_write(&u16s("settings put global k 1\n\n")).is_none());
    }

    #[test]
    fn readonly_pipeline_checks_each_program_and_quoted_flags() {
        for s in [
            "  id ; | pwd && uname -a  ",
            "A='a b' \"$BB\" grep -n 'foo > bar' file | head -n 10",
            "c\\at a\\ b | /system/bin/head -n 1",
            "git -C 'repo dir' --git-dir foo status --short",
            "find . -name 'a|b' | busybox sort",
            "settings 'get' system screen_brightness",
        ] {
            assert!(is_likely_read_only_shell_command(&u16s(s)), "{s}");
        }
        for s in [
            " ; ; ",
            "VAR=x",
            "id | A=x",
            "id; touch file",
            "id && echo a > file",
            "find . -name '*.tmp' -'del'ete",
            "find . -name x -exec",
            "echo \"$(id)\"",
            "echo 'unfinished",
            "git -C 'repo dir' commit",
            "pm clear example",
            "settings put system key value",
        ] {
            assert!(!is_likely_read_only_shell_command(&u16s(s)), "{s}");
        }
    }

    #[test]
    fn pre_inspect_combines_readonly_bash_and_ui_flags() {
        let mut out = [0u32; 9];
        pre_inspect_shell(&u16s("ls -la /sdcard/Download | head -n 10"), &mut out);
        assert_ne!(out[0] & PRE_FLAG_READ_ONLY, 0);
        assert_eq!(out[0] & PRE_FLAG_DRIVES_UI, 0);
        assert_eq!(out[0] & PRE_FLAG_NEEDS_BASH, 0);

        out.fill(0);
        pre_inspect_shell(&u16s("\"$BB\" grep -rn foo ."), &mut out);
        assert_ne!(out[0] & PRE_FLAG_READ_ONLY, 0);
        assert_ne!(out[0] & PRE_FLAG_NEEDS_BASH, 0);

        out.fill(0);
        pre_inspect_shell(&u16s("echo hi > out.txt"), &mut out);
        assert_eq!(out[0] & PRE_FLAG_READ_ONLY, 0);
        assert_eq!(out[0] & PRE_FLAG_NEEDS_BASH, 0);

        out.fill(0);
        pre_inspect_shell(&u16s("[[ -f foo ]] && echo ok"), &mut out);
        assert_ne!(out[0] & PRE_FLAG_NEEDS_BASH, 0);

        out.fill(0);
        pre_inspect_shell(&u16s("input tap 120 340"), &mut out);
        assert_ne!(out[0] & PRE_FLAG_READ_ONLY, 0);
        assert_ne!(out[0] & PRE_FLAG_DRIVES_UI, 0);
        assert_ne!(out[0] & FX_FLAG_TAP, 0);
        assert_eq!(out[0] & PRE_FLAG_SETTING_PUT, 0);
        assert_eq!(f32::from_bits(out[1]), 120.0);
        assert_eq!(f32::from_bits(out[2]), 340.0);

        out.fill(0);
        pre_inspect_shell(&u16s("settings put global adb_enabled 1"), &mut out);
        assert_eq!(out[0] & PRE_FLAG_READ_ONLY, 0);
        assert_ne!(out[0] & PRE_FLAG_SETTING_PUT, 0);
    }

    #[test]
    fn ffi_rejects_bad_pointers_cleanly() {
        assert_eq!(
            unsafe { sx_shell_drives_ui(std::ptr::null(), 1) },
            STATUS_REQUEST_ERROR
        );
        assert_eq!(
            unsafe { sx_shell_inspect_input_fx(std::ptr::null(), 0, std::ptr::null_mut()) },
            STATUS_REQUEST_ERROR
        );
        assert_eq!(
            unsafe { sx_shell_pre_inspect(std::ptr::null(), 0, std::ptr::null_mut()) },
            STATUS_REQUEST_ERROR
        );
        assert_eq!(
            unsafe { sx_shell_parse_setting_write(std::ptr::null(), 0, std::ptr::null_mut()) },
            STATUS_REQUEST_ERROR
        );
    }
}
