//! Literal edits over original UTF-16 units. Matching and output never normalize surrogates or
//! newlines. Only the first eight match line numbers cross JNI; no per-match index vector exists.
use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer, check_cancelled, task};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use std::slice;
use std::sync::atomic::AtomicBool;

const MAGIC: u32 = 0x3245_5853;
const MAX_UNITS: usize = 4 * 1024 * 1024;
const SUMMARY: usize = 8;
const POLL: usize = 8192;
const ACTIVITY_TEXT_LIMIT: usize = 128 * 1024;
const ACTIVITY_LINE_LIMIT: usize = 4_000;
const COMPATIBILITY: i32 = 4;
const SUMMARY_ONLY: u32 = 0;
const CHANGED: u32 = 1;
const TOO_LARGE: u32 = 2;

/// # Safety
/// All nonempty UTF-16 inputs remain readable throughout the synchronous call, and output is
/// writable aligned SearchBuffer storage. oversized_replacement permits an empty replacement
/// instead of pinning an input that already exceeds the output character bound.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_edit_apply(
    id: u64,
    text: *const u16,
    text_len: usize,
    old: *const u16,
    old_len: usize,
    replacement: *const u16,
    replacement_len: usize,
    replace_all: bool,
    oversized_replacement: bool,
    max_units: u32,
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
    if max_units == 0
        || max_units as usize > MAX_UNITS
        || old_len == 0
        || (text_len != 0 && text.is_null())
        || old.is_null()
        || (replacement_len != 0 && replacement.is_null())
        || (oversized_replacement && replacement_len != 0)
        || old_len > i32::MAX as usize
        || replacement_len > max_units as usize
    {
        return STATUS_REQUEST_ERROR;
    }
    if text_len > max_units as usize {
        return COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let cancelled = task(id).ok_or(STATUS_REQUEST_ERROR)?;
        check_cancelled(&cancelled)?;
        // Check the impossible needle before constructing its slice: on 32-bit targets a Java
        // string's declared length can otherwise exceed Rust's isize-sized u16 slice bound.
        let bytes = if old_len > text_len {
            response(SUMMARY_ONLY, 0, &[], &[], None, &cancelled)?
        } else {
            let text = if text_len == 0 {
                &[]
            } else {
                unsafe { slice::from_raw_parts(text, text_len) }
            };
            let old = unsafe { slice::from_raw_parts(old, old_len) };
            let replacement = if replacement_len == 0 {
                &[]
            } else {
                unsafe { slice::from_raw_parts(replacement, replacement_len) }
            };
            edit(
                text,
                old,
                replacement,
                replace_all,
                oversized_replacement,
                max_units as usize,
                &cancelled,
            )?
        };
        check_cancelled(&cancelled)?;
        let owned = bytes.into_boxed_slice();
        let len = owned.len();
        unsafe {
            output.write(SearchBuffer {
                data: Box::into_raw(owned) as *mut u8,
                len,
            });
        }
        Ok::<(), i32>(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

struct Needle<'a> {
    units: &'a [u16],
    prefix: Vec<u32>,
    newlines: u32,
}

fn poll(cancelled: &AtomicBool, work: &mut usize) -> Result<(), i32> {
    *work += 1;
    if *work % POLL == 0 {
        check_cancelled(cancelled)?;
    }
    Ok(())
}

#[inline]
fn count_lf(units: &[u16]) -> u32 {
    units.iter().filter(|&&u| u == 10).count() as u32
}

impl<'a> Needle<'a> {
    fn new(units: &'a [u16], cancelled: &AtomicBool) -> Result<Self, i32> {
        let mut prefix = vec![0u32; units.len()];
        let mut matched = 0;
        let mut work = 0;
        let mut newlines = u32::from(units[0] == 10);
        for at in 1..units.len() {
            poll(cancelled, &mut work)?;
            newlines += u32::from(units[at] == 10);
            while matched > 0 && units[at] != units[matched] {
                poll(cancelled, &mut work)?;
                matched = prefix[matched - 1] as usize;
            }
            if units[at] == units[matched] {
                matched += 1;
            }
            prefix[at] = matched as u32;
        }
        check_cancelled(cancelled)?;
        Ok(Self {
            units,
            prefix,
            newlines,
        })
    }

    fn scan(
        &self,
        text: &[u16],
        cancelled: &AtomicBool,
        mut hit: impl FnMut(usize, u32) -> Result<(), i32>,
    ) -> Result<(), i32> {
        let first = self.units[0];
        let n_len = self.units.len();
        let mut matched = 0usize;
        let mut line = 1u32;
        for (chunk_idx, chunk) in text.chunks(POLL).enumerate() {
            check_cancelled(cancelled)?;
            let base = chunk_idx * POLL;
            let mut i = 0usize;
            while i < chunk.len() {
                if matched == 0 {
                    let Some(rel) = chunk[i..].iter().position(|&u| u == first) else {
                        if first != 10 {
                            line += count_lf(&chunk[i..]);
                        }
                        break;
                    };
                    if first != 10 && rel > 0 {
                        line += count_lf(&chunk[i..i + rel]);
                    }
                    i += rel;
                }
                let unit = chunk[i];
                // This is intentionally LF-only, matching lineOf/lineNumbers in edit_file.
                line += u32::from(unit == 10);
                while matched > 0 && unit != self.units[matched] {
                    matched = self.prefix[matched - 1] as usize;
                }
                if unit == self.units[matched] {
                    matched += 1;
                    if matched == n_len {
                        let at = base + i;
                        hit(at + 1 - matched, line - self.newlines)?;
                        // A completed match cannot overlap the next one, as String.indexOf(start + len).
                        matched = 0;
                    }
                }
                i += 1;
            }
        }
        check_cancelled(cancelled)
    }
}

fn append_units(output: &mut Vec<u16>, units: &[u16], cancelled: &AtomicBool) -> Result<(), i32> {
    for chunk in units.chunks(POLL) {
        check_cancelled(cancelled)?;
        output.extend_from_slice(chunk);
    }
    Ok(())
}

/// String.toByteArray(UTF_8) emits '?' for each unpaired surrogate. Measure the final joined
/// units, because deleting/replacing half a pair may create a new pair at a replacement boundary.
fn fits_utf8(units: &[u16], max: usize, cancelled: &AtomicBool) -> Result<bool, i32> {
    check_cancelled(cancelled)?;
    if units.len().saturating_mul(3) <= max {
        return Ok(true);
    }
    let mut at = 0usize;
    let mut bytes = 0usize;
    while at < units.len() {
        check_cancelled(cancelled)?;
        let limit = (at + POLL).min(units.len());
        while at < limit {
            let unit = units[at];
            bytes += if unit < 0x80 {
                1
            } else if unit < 0x800 {
                2
            } else if (0xd800..=0xdbff).contains(&unit) {
                if units
                    .get(at + 1)
                    .is_some_and(|unit| (0xdc00..=0xdfff).contains(unit))
                {
                    at += 1;
                    4
                } else {
                    1
                }
            } else if (0xdc00..=0xdfff).contains(&unit) {
                1
            } else {
                3
            };
            if bytes > max {
                return Ok(false);
            }
            at += 1;
        }
    }
    check_cancelled(cancelled)?;
    Ok(true)
}

fn response(
    kind: u32,
    count: u32,
    lines: &[u32],
    changed: &[u16],
    activity_counts: Option<(u32, u32)>,
    cancelled: &AtomicBool,
) -> Result<Vec<u8>, i32> {
    let mut bytes = Vec::with_capacity(32 + lines.len() * 4 + changed.len() * 2);
    let (added, removed) = activity_counts.unwrap_or((u32::MAX, u32::MAX));
    for integer in [
        MAGIC,
        kind,
        count,
        lines.len() as u32,
        changed.len() as u32,
        0,
        added,
        removed,
    ] {
        bytes.extend_from_slice(&integer.to_le_bytes());
    }
    for line in lines {
        bytes.extend_from_slice(&line.to_le_bytes());
    }
        let mut hash = 0u32;
        for poll_chunk in changed.chunks(POLL) {
            check_cancelled(cancelled)?;
            for &unit in poll_chunk {
                hash = hash.wrapping_mul(31).wrapping_add(unit as u32);
            }
            #[cfg(target_endian = "little")]
            {
                let start = bytes.len();
                bytes.reserve(poll_chunk.len() * 2);
                // Safe little-endian bulk write via chunks_exact_mut without per-unit 64B temp copy.
                bytes.resize(start + poll_chunk.len() * 2, 0);
                for (dst, &unit) in bytes[start..].chunks_exact_mut(2).zip(poll_chunk) {
                    let le = unit.to_le_bytes();
                    dst[0] = le[0];
                    dst[1] = le[1];
                }
            }
            #[cfg(not(target_endian = "little"))]
            {
                for &unit in poll_chunk {
                    bytes.extend_from_slice(&unit.to_le_bytes());
                }
            }
        }
    bytes[20..24].copy_from_slice(&hash.to_le_bytes());
    check_cancelled(cancelled)?;
    Ok(bytes)
}

fn equal_units(before: &[u16], after: &[u16], cancelled: &AtomicBool) -> Result<bool, i32> {
    if before.len() != after.len() {
        return Ok(false);
    }
    for (old, new) in before.chunks(POLL).zip(after.chunks(POLL)) {
        check_cancelled(cancelled)?;
        if old != new {
            return Ok(false);
        }
    }
    Ok(true)
}

#[inline]
fn is_line_terminator_at(units: &[u16], boundary: usize) -> bool {
    if boundary == 0 {
        return true;
    }
    let prev = units[boundary - 1];
    prev == 10 || (prev == 13 && units.get(boundary) != Some(&10))
}

fn count_lines_bounded(
    units: &[u16],
    limit: usize,
    cancelled: &AtomicBool,
) -> Result<Option<usize>, i32> {
    if units.is_empty() {
        return Ok(Some(0));
    }
    let mut count = 0usize;
    let mut at = 0usize;
    while at < units.len() {
        check_cancelled(cancelled)?;
        let limit_chunk = (at + POLL).min(units.len());
        while at < limit_chunk {
            let Some(rel) = units[at..limit_chunk]
                .iter()
                .position(|&u| u == 13 || u == 10)
            else {
                at = limit_chunk;
                break;
            };
            at += rel;
            let sep = units[at];
            at += 1;
            if sep == 13 && units.get(at) == Some(&10) {
                at += 1;
            }
            count += 1;
            if count > limit {
                return Ok(None);
            }
        }
    }
    if !matches!(units[units.len() - 1], 10 | 13) {
        count += 1;
        if count > limit {
            return Ok(None);
        }
    }
    Ok(Some(count))
}

/// Count the replaced block after trimming equal whole lines, without heap-allocating line tables.
fn activity_counts(
    before: &[u16],
    after: &[u16],
    cancelled: &AtomicBool,
) -> Result<Option<(u32, u32)>, i32> {
    if before.len() > ACTIVITY_TEXT_LIMIT || after.len() > ACTIVITY_TEXT_LIMIT {
        return Ok(None);
    }
    for chunk in before.chunks(POLL).chain(after.chunks(POLL)) {
        check_cancelled(cancelled)?;
        if chunk.contains(&0) {
            return Ok(None);
        }
    }
    if equal_units(before, after, cancelled)? {
        return Ok(Some((0, 0)));
    }

    // Find common prefix boundary chunked by POLL.
    let min_len = before.len().min(after.len());
    let mut lcp = 0usize;
    while lcp < min_len {
        check_cancelled(cancelled)?;
        let chunk_end = (lcp + POLL).min(min_len);
        let b_slice = &before[lcp..chunk_end];
        let a_slice = &after[lcp..chunk_end];
        if b_slice == a_slice {
            lcp = chunk_end;
        } else {
            let rel = b_slice
                .iter()
                .zip(a_slice.iter())
                .position(|(&x, &y)| x != y)
                .unwrap_or(0);
            lcp += rel;
            break;
        }
    }

    // Do not split a `\r\n` vs bare `\r` boundary right at `lcp`.
    let mut safe_prefix = lcp;
    if safe_prefix > 0
        && before[safe_prefix - 1] == 13
        && (before.get(safe_prefix) == Some(&10) || after.get(safe_prefix) == Some(&10))
    {
        safe_prefix -= 1;
    }

    let prefix_end = match before[..safe_prefix]
        .iter()
        .rposition(|&u| u == 13 || u == 10)
    {
        Some(pos) => pos + 1,
        None => 0,
    };
    let Some(prefix_lines) =
        count_lines_bounded(&before[..prefix_end], ACTIVITY_LINE_LIMIT, cancelled)?
    else {
        return Ok(None);
    };

    let b_rem = &before[prefix_end..];
    let a_rem = &after[prefix_end..];
    let max_suf = b_rem.len().min(a_rem.len());
    let mut suf = 0usize;
    while suf < max_suf {
        check_cancelled(cancelled)?;
        let step = (max_suf - suf).min(POLL);
        let b_part = &b_rem[b_rem.len() - suf - step..b_rem.len() - suf];
        let a_part = &a_rem[a_rem.len() - suf - step..a_rem.len() - suf];
        if b_part == a_part {
            suf += step;
        } else {
            let mismatch_from_end = b_part
                .iter()
                .rev()
                .zip(a_part.iter().rev())
                .position(|(&x, &y)| x != y)
                .unwrap_or(0);
            suf += mismatch_from_end;
            break;
        }
    }

    let mut b_cut = b_rem.len() - suf;
    let mut a_cut = a_rem.len() - suf;
    if suf > 0
        && b_rem[b_cut] == 10
        && ((b_cut > 0 && b_rem[b_cut - 1] == 13) || (a_cut > 0 && a_rem[a_cut - 1] == 13))
    {
        suf -= 1;
        b_cut += 1;
        a_cut += 1;
    }

    let suffix_offset = if suf == 0 {
        0
    } else if is_line_terminator_at(b_rem, b_cut) && is_line_terminator_at(a_rem, a_cut) {
        0
    } else {
        let common = &b_rem[b_cut..];
        match common.iter().position(|&u| u == 13 || u == 10) {
            Some(pos) => {
                let mut next = pos + 1;
                if common[pos] == 13 && common.get(next) == Some(&10) {
                    next += 1;
                }
                next
            }
            None => suf,
        }
    };

    let old_mid_end = b_cut + suffix_offset;
    let new_mid_end = a_cut + suffix_offset;
    let suffix_slice = &b_rem[old_mid_end..];
    let remaining_limit = ACTIVITY_LINE_LIMIT - prefix_lines;
    let Some(suffix_lines) = count_lines_bounded(suffix_slice, remaining_limit, cancelled)? else {
        return Ok(None);
    };
    let mid_limit = remaining_limit - suffix_lines;
    let Some(mid_old_lines) = count_lines_bounded(&b_rem[..old_mid_end], mid_limit, cancelled)?
    else {
        return Ok(None);
    };
    let Some(mid_new_lines) = count_lines_bounded(&a_rem[..new_mid_end], mid_limit, cancelled)?
    else {
        return Ok(None);
    };
    check_cancelled(cancelled)?;
    Ok(Some((mid_new_lines as u32, mid_old_lines as u32)))
}

fn edit(
    text: &[u16],
    old: &[u16],
    replacement: &[u16],
    replace_all: bool,
    oversized_replacement: bool,
    max: usize,
    cancelled: &AtomicBool,
) -> Result<Vec<u8>, i32> {
    if old.len() > text.len() {
        return response(SUMMARY_ONLY, 0, &[], &[], None, cancelled);
    }
    let needle = Needle::new(old, cancelled)?;
    let mut count = 0u32;
    let mut first_start = 0usize;
    let mut lines = Vec::with_capacity(SUMMARY);
    needle.scan(text, cancelled, |start, line| {
        if count == 0 {
            first_start = start;
        }
        count += 1;
        if lines.len() < SUMMARY {
            lines.push(line);
        }
        Ok(())
    })?;
    if count == 0 || (!replace_all && count > 1) {
        return response(SUMMARY_ONLY, count, &lines, &[], None, cancelled);
    }
    if oversized_replacement {
        return response(TOO_LARGE, count, &lines, &[], None, cancelled);
    }
    let remaining = text.len() - count as usize * old.len();
    let Some(length) = (count as usize)
        .checked_mul(replacement.len())
        .and_then(|n| remaining.checked_add(n))
    else {
        return response(TOO_LARGE, count, &lines, &[], None, cancelled);
    };
    if length > max {
        return response(TOO_LARGE, count, &lines, &[], None, cancelled);
    }
    let mut changed = Vec::with_capacity(length);
    if count == 1 {
        append_units(&mut changed, &text[..first_start], cancelled)?;
        append_units(&mut changed, replacement, cancelled)?;
        append_units(&mut changed, &text[first_start + old.len()..], cancelled)?;
    } else {
        let mut copied = 0;
        needle.scan(text, cancelled, |start, _| {
            append_units(&mut changed, &text[copied..start], cancelled)?;
            append_units(&mut changed, replacement, cancelled)?;
            copied = start + old.len();
            Ok(())
        })?;
        append_units(&mut changed, &text[copied..], cancelled)?;
    }
    if !fits_utf8(&changed, max, cancelled)? {
        return response(TOO_LARGE, count, &lines, &[], None, cancelled);
    }
    let counts = activity_counts(text, &changed, cancelled)?;
    response(CHANGED, count, &lines, &changed, counts, cancelled)
}

/// Pure UTF-16 activity line counts, reusing `activity_counts` without handle or buffer churn.
///
/// # Safety
/// Nonempty UTF-16 slices remain readable throughout the call, and `out_added`/`out_removed` are
/// writable `i32` pointers.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_edit_activity_counts(
    before: *const u16,
    before_len: usize,
    after: *const u16,
    after_len: usize,
    out_added: *mut i32,
    out_removed: *mut i32,
) -> i32 {
    if out_added.is_null()
        || out_removed.is_null()
        || (before_len != 0 && before.is_null())
        || (after_len != 0 && after.is_null())
    {
        return STATUS_REQUEST_ERROR;
    }
    // SAFETY: Caller passes writable output pointers for the result pair.
    unsafe {
        out_added.write(-1);
        out_removed.write(-1);
    }
    if before_len > ACTIVITY_TEXT_LIMIT || after_len > ACTIVITY_TEXT_LIMIT {
        return STATUS_OK;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let before_slice = if before_len == 0 {
            &[]
        } else {
            // SAFETY: Nonempty length verified above and caller owns valid UTF-16 units for call.
            unsafe { slice::from_raw_parts(before, before_len) }
        };
        let after_slice = if after_len == 0 {
            &[]
        } else {
            // SAFETY: Nonempty length verified above and caller owns valid UTF-16 units for call.
            unsafe { slice::from_raw_parts(after, after_len) }
        };
        let never_cancel = AtomicBool::new(false);
        if let Some((added, removed)) = activity_counts(before_slice, after_slice, &never_cancel)? {
            // SAFETY: Output pointers remain valid throughout the synchronous call.
            unsafe {
                out_added.write(added as i32);
                out_removed.write(removed as i32);
            }
        }
        Ok::<(), i32>(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn counts(before: &str, after: &str) -> Option<(u32, u32)> {
        activity_counts(
            &before.encode_utf16().collect::<Vec<_>>(),
            &after.encode_utf16().collect::<Vec<_>>(),
            &AtomicBool::new(false),
        )
        .unwrap()
    }

    #[test]
    fn counts_preserve_whole_logical_lines() {
        for (before, after, expected) in [
            ("", "\n", (1, 0)),
            ("\n", "", (0, 1)),
            ("a", "a\n", (1, 1)),
            ("a\n", "a\r\n", (1, 1)),
            ("a\nb\nc\n", "a\nx\nc\n", (1, 1)),
            ("a\rb\rc\r", "a\rx\ry\rc\r", (2, 1)),
            ("a\r\nb\r\nc\r\n", "a\r\nc\r\n", (0, 1)),
            ("开头\n旧😀\n结尾", "开头\n新😀\n新增\n结尾", (2, 1)),
            ("same", "same", (0, 0)),
            ("", "", (0, 0)),
        ] {
            assert_eq!(
                counts(before, after),
                Some(expected),
                "{before:?} -> {after:?}"
            );
        }
        assert_eq!(
            activity_counts(
                &[0xd800, 10, 0xdc00],
                &[0xd800, 10, 0xdc01],
                &AtomicBool::new(false),
            )
            .unwrap(),
            Some((1, 1))
        );
    }

    #[test]
    fn unknown_limits_keep_equality_shortcut_order() {
        let lines = "a\n".repeat(ACTIVITY_LINE_LIMIT);
        assert_eq!(counts(&lines, &format!("b\n{}", &lines[2..])), Some((1, 1)));
        let extra_line = format!("{lines}a\n");
        assert_eq!(counts(&extra_line, &extra_line), Some((0, 0)));
        assert_eq!(counts(&extra_line, &lines), None);
        assert_eq!(counts(&lines, &extra_line), None);
        let text = "a".repeat(ACTIVITY_TEXT_LIMIT);
        assert_eq!(
            counts(&text, &"b".repeat(ACTIVITY_TEXT_LIMIT)),
            Some((1, 1))
        );
        let too_long = format!("{text}a");
        assert_eq!(counts(&too_long, &too_long), None);
        assert_eq!(counts(&text, &too_long), None);
        assert_eq!(counts("a\0b", "a\0b"), None);
        assert_eq!(counts("ab", "a\0b"), None);
    }

    #[test]
    fn counts_propagate_cancellation() {
        assert_eq!(
            activity_counts(&[97, 10], &[98, 10], &AtomicBool::new(true)),
            Err(crate::STATUS_CANCELLED)
        );
    }

    #[test]
    fn ffi_activity_counts_reuses_exact_rules() {
        let mut added = 99;
        let mut removed = 99;
        let before: Vec<u16> = "a\nb\nc\n".encode_utf16().collect();
        let after: Vec<u16> = "a\nx\ny\nc\n".encode_utf16().collect();
        assert_eq!(
            unsafe {
                sx_edit_activity_counts(
                    before.as_ptr(),
                    before.len(),
                    after.as_ptr(),
                    after.len(),
                    &mut added,
                    &mut removed,
                )
            },
            STATUS_OK
        );
        assert_eq!((added, removed), (2, 1));

        assert_eq!(
            unsafe {
                sx_edit_activity_counts(
                    std::ptr::null(),
                    0,
                    after.as_ptr(),
                    after.len(),
                    &mut added,
                    &mut removed,
                )
            },
            STATUS_OK
        );
        assert_eq!((added, removed), (4, 0));

        assert_eq!(
            unsafe {
                sx_edit_activity_counts(
                    std::ptr::null(),
                    ACTIVITY_TEXT_LIMIT + 1,
                    after.as_ptr(),
                    after.len(),
                    &mut added,
                    &mut removed,
                )
            },
            STATUS_REQUEST_ERROR
        );

        let too_long = vec![b'a' as u16; ACTIVITY_TEXT_LIMIT + 1];
        assert_eq!(
            unsafe {
                sx_edit_activity_counts(
                    too_long.as_ptr(),
                    too_long.len(),
                    after.as_ptr(),
                    after.len(),
                    &mut added,
                    &mut removed,
                )
            },
            STATUS_OK
        );
        assert_eq!((added, removed), (-1, -1));
    }

    #[test]
    fn edit_and_needle_scan_match_across_poll_boundaries_and_utf16_payloads() {
        let cancelled = AtomicBool::new(false);
        // Cross POLL=8192 boundary with multi-line KMP match + single-match fast path.
        let mut text = vec![b'a' as u16; POLL - 2];
        text.extend([b'x' as u16, b'\n' as u16, b'x' as u16, b'y' as u16]);
        text.extend([b'a' as u16; 100]);
        let old: Vec<u16> = "x\nxy".encode_utf16().collect();
        let rep: Vec<u16> = "DONE".encode_utf16().collect();
        let encoded = edit(&text, &old, &rep, false, false, 32_768, &cancelled).unwrap();
        assert_eq!(u32::from_le_bytes(encoded[0..4].try_into().unwrap()), MAGIC);
        assert_eq!(
            u32::from_le_bytes(encoded[4..8].try_into().unwrap()),
            CHANGED
        );
        assert_eq!(u32::from_le_bytes(encoded[8..12].try_into().unwrap()), 1);
        let lines_len = u32::from_le_bytes(encoded[12..16].try_into().unwrap()) as usize;
        assert_eq!(lines_len, 1);
        let out_units_len = u32::from_le_bytes(encoded[16..20].try_into().unwrap()) as usize;
        let expected_hash = {
            let mut h = 0u32;
            for &u in &vec![b'a' as u16; POLL - 2]
                .into_iter()
                .chain(rep.iter().copied())
                .chain(std::iter::repeat_n(b'a' as u16, 100))
                .collect::<Vec<_>>()
            {
                h = h.wrapping_mul(31).wrapping_add(u as u32);
            }
            h
        };
        assert_eq!(
            u32::from_le_bytes(encoded[20..24].try_into().unwrap()),
            expected_hash
        );
        // First match line = 1 (LF inside `x\nxy` does not advance line start past line 1).
        assert_eq!(u32::from_le_bytes(encoded[32..36].try_into().unwrap()), 1);
        assert_eq!(encoded.len(), 36 + out_units_len * 2);

        // Multiple matches with replace_all=false returns SUMMARY_ONLY and accurate line numbers.
        let multi: Vec<u16> = "ab\nabab\n\nabc".encode_utf16().collect();
        let ab: Vec<u16> = "ab".encode_utf16().collect();
        let summ = edit(&multi, &ab, &rep, false, false, 1024, &cancelled).unwrap();
        assert_eq!(
            u32::from_le_bytes(summ[4..8].try_into().unwrap()),
            SUMMARY_ONLY
        );
        assert_eq!(u32::from_le_bytes(summ[8..12].try_into().unwrap()), 4);
        assert_eq!(u32::from_le_bytes(summ[32..36].try_into().unwrap()), 1);
        assert_eq!(u32::from_le_bytes(summ[36..40].try_into().unwrap()), 2);
        assert_eq!(u32::from_le_bytes(summ[40..44].try_into().unwrap()), 2);
        assert_eq!(u32::from_le_bytes(summ[44..48].try_into().unwrap()), 4);

        // Paired vs unpaired surrogate sizing in fits_utf8 at replacement boundary.
        assert!(fits_utf8(&[0xD83D, 0xDE00], 4, &cancelled).unwrap());
        assert!(!fits_utf8(&[0xD83D, 0xDE00], 3, &cancelled).unwrap());
    }

    #[test]
    #[ignore]
    fn edit_ops_timing_probe() {
        use std::time::Instant;

        let cancelled = AtomicBool::new(false);
        let mut body = "val sampleLine = computeValue(alpha, beta, gamma)\n".repeat(2000);
        body.push_str("val targetHook = replaceTargetHere(1, 2)\n");
        body.push_str(&"val trailer = keepMe()\n".repeat(500));
        let text: Vec<u16> = body.encode_utf16().collect();
        let old: Vec<u16> = "replaceTargetHere(1, 2)".encode_utf16().collect();
        let rep: Vec<u16> = "updatedTarget(1, 2, 3)".encode_utf16().collect();

        let start = Instant::now();
        let mut total = 0usize;
        for _ in 0..200 {
            let out = edit(&text, &old, &rep, false, false, 262_144, &cancelled).unwrap();
            total += out.len();
        }
        let elapsed = start.elapsed();
        println!("edit_ops_timing_probe: 200x120k_units bytes={total} elapsed={elapsed:?}");
        assert!(total > 0);
    }

    fn reference_activity_line_ends(text: &[u16]) -> Option<Vec<usize>> {
        let mut ends = Vec::new();
        let mut at = 0;
        while at < text.len() {
            let unit = text[at];
            if unit == 13 || unit == 10 {
                at += 1;
                if unit == 13 && text.get(at) == Some(&10) {
                    at += 1;
                }
                ends.push(at);
                if ends.len() > ACTIVITY_LINE_LIMIT {
                    return None;
                }
            } else {
                at += 1;
            }
        }
        if ends.last().copied().unwrap_or(0) < text.len() {
            ends.push(text.len());
            if ends.len() > ACTIVITY_LINE_LIMIT {
                return None;
            }
        }
        Some(ends)
    }

    fn reference_activity_counts(before: &[u16], after: &[u16]) -> Option<(u32, u32)> {
        if before == after {
            return Some((0, 0));
        }
        let old_ends = reference_activity_line_ends(before)?;
        let new_ends = reference_activity_line_ends(after)?;
        let start = |ends: &[usize], idx: usize| if idx == 0 { 0 } else { ends[idx - 1] };
        let mut first = 0;
        while first < old_ends.len()
            && first < new_ends.len()
            && before[start(&old_ends, first)..old_ends[first]]
                == after[start(&new_ends, first)..new_ends[first]]
        {
            first += 1;
        }
        let mut old_last = old_ends.len();
        let mut new_last = new_ends.len();
        while old_last > first
            && new_last > first
            && before[start(&old_ends, old_last - 1)..old_ends[old_last - 1]]
                == after[start(&new_ends, new_last - 1)..new_ends[new_last - 1]]
        {
            old_last -= 1;
            new_last -= 1;
        }
        Some(((new_last - first) as u32, (old_last - first) as u32))
    }

    #[test]
    fn activity_counts_zero_alloc_matches_reference_oracle() {
        let samples = [
            "",
            "\n",
            "\r",
            "\r\n",
            "a",
            "a\n",
            "a\r",
            "a\r\n",
            "a\nb",
            "a\nb\nc",
            "a\nb\nc\n",
            "a\r\nb\r\nc\r\n",
            "a\rb\rc\r",
            "a\nb\rc",
            "a\nb\r\nc",
            "x\r",
            "x\r\n",
            "head\r\nmid\r\ntail",
            "head\r\nchanged\r\ntail",
            "\r\n\r\n",
        ];
        for b in samples {
            for a in samples {
                assert_eq!(
                    counts(b, a),
                    reference_activity_counts(
                        &b.encode_utf16().collect::<Vec<_>>(),
                        &a.encode_utf16().collect::<Vec<_>>(),
                    ),
                    "b={b:?} a={a:?}"
                );
            }
        }
    }
}
