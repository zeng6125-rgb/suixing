//! Zero-backtracking UTF-16 shell command inspection behind the shared C ABI.
//!
//! Covers three hot per-command scanners without JVM Regex backtracking:
//! 1. `sx_shell_drives_ui` (TouchFx episode gating for `input`, `am start`, `monkey`)
//! 2. `sx_shell_inspect_input_fx` (`drawInputFx` overlay event extraction + coordinates)
//! 3. `sx_shell_parse_setting_write` (`settings put <system|secure|global> <key> <value>` spans)

use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR};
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
            let p0 = skip_ws(u, i + 5);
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
        let mut checkpoints = Vec::with_capacity(8);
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
            let mut pos = skip_ws(u, i + 5);
            checkpoints.push(pos);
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
            for &action_at in checkpoints.iter().rev() {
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
            unsafe { sx_shell_parse_setting_write(std::ptr::null(), 0, std::ptr::null_mut()) },
            STATUS_REQUEST_ERROR
        );
    }
}
