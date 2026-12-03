//! Compaction and checkpoint plans over message metadata.
use crate::{STATUS_CANCELLED, STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, java_whitespace};
use std::collections::HashMap;
use std::ops::Range;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::slice;

const TYPED_MAX_KEY_BYTES: usize = 128 * 1024 * 1024;
const MAX_ROWS: usize = 131_072;
const MAX_CHECKPOINTS: usize = 65_536;
const SMALL_ENDPOINT_LIMIT: usize = 16;

const MAGIC_COMPACTION: u32 = 0x3143_5053; // "SPC1"
const OP_PLAN: u32 = 1;
const OP_REUSABLE: u32 = 2;
const STATUS_COMPATIBILITY: i32 = 4;
const MAX_PROTOCOL_BYTES: usize = 16 * 1024 * 1024;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PlanningError {
    Budget,
    Cancelled,
    Invalid,
}

impl std::fmt::Display for PlanningError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self {
            Self::Budget => "压缩规划超过预算",
            Self::Cancelled => "压缩规划已取消",
            Self::Invalid => "压缩规划参数无效",
        })
    }
}

#[derive(Clone, Copy, Debug)]
pub struct CompactionRow<'a> {
    pub id: &'a str,
    pub is_tool: bool,
}

#[derive(Clone, Copy, Debug)]
pub struct CheckpointRef<'a> {
    pub from: &'a str,
    pub to: &'a str,
    pub usable: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct CheckpointPosition {
    pub index: usize,
    pub from: usize,
    pub to: usize,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct CompactionCut {
    pub checkpoint: Option<CheckpointPosition>,
    pub covered: Range<usize>,
    pub fresh: Range<usize>,
    pub tail: Range<usize>,
}

enum EndpointPositions<'a> {
    Empty,
    Small(Vec<(&'a str, Option<usize>)>),
    Large(HashMap<&'a str, Option<usize>>),
}

impl<'a> EndpointPositions<'a> {
    fn insert_key(&mut self, key: &'a str) -> Result<(), PlanningError> {
        match self {
            Self::Empty => {
                let mut vec = Vec::with_capacity(4);
                vec.push((key, None));
                *self = Self::Small(vec);
            }
            Self::Small(vec) => {
                if vec.iter().any(|&(k, _)| k == key) {
                    return Ok(());
                }
                if vec.len() < SMALL_ENDPOINT_LIMIT {
                    vec.push((key, None));
                } else {
                    let mut map = HashMap::new();
                    map.try_reserve(vec.len() + 4)
                        .map_err(|_| PlanningError::Budget)?;
                    for &(k, v) in vec.iter() {
                        map.insert(k, v);
                    }
                    map.insert(key, None);
                    *self = Self::Large(map);
                }
            }
            Self::Large(map) => {
                if !map.contains_key(key) {
                    map.try_reserve(1).map_err(|_| PlanningError::Budget)?;
                    map.insert(key, None);
                }
            }
        }
        Ok(())
    }

    #[inline]
    fn record_row(&mut self, id: &str, index: usize) {
        match self {
            Self::Empty => {}
            Self::Small(vec) => {
                for (k, pos) in vec.iter_mut() {
                    if *k == id {
                        *pos = Some(index);
                    }
                }
            }
            Self::Large(map) => {
                if let Some(pos) = map.get_mut(id) {
                    *pos = Some(index);
                }
            }
        }
    }

    #[inline]
    fn get(&self, key: &str) -> Option<usize> {
        match self {
            Self::Empty => None,
            Self::Small(vec) => vec.iter().find_map(|&(k, pos)| (k == key).then_some(pos?)),
            Self::Large(map) => map.get(key).copied().flatten(),
        }
    }
}

pub fn checkpoint_position(
    rows: &[CompactionRow<'_>],
    checkpoints: &[CheckpointRef<'_>],
    cancelled: impl Fn() -> bool,
) -> Result<Option<CheckpointPosition>, PlanningError> {
    if rows.len() > MAX_ROWS || checkpoints.len() > MAX_CHECKPOINTS {
        return Err(PlanningError::Budget);
    }
    let mut bytes = 0usize;
    let mut endpoints = EndpointPositions::Empty;
    for checkpoint in checkpoints {
        if cancelled() {
            return Err(PlanningError::Cancelled);
        }
        bytes = bytes
            .checked_add(checkpoint.from.len())
            .and_then(|n| n.checked_add(checkpoint.to.len()))
            .ok_or(PlanningError::Budget)?;
        if bytes > TYPED_MAX_KEY_BYTES {
            return Err(PlanningError::Budget);
        }
        if checkpoint.usable {
            endpoints.insert_key(checkpoint.from)?;
            endpoints.insert_key(checkpoint.to)?;
        }
    }

    for (index, row) in rows.iter().enumerate() {
        if cancelled() {
            return Err(PlanningError::Cancelled);
        }
        bytes = bytes
            .checked_add(row.id.len())
            .ok_or(PlanningError::Budget)?;
        if bytes > TYPED_MAX_KEY_BYTES {
            return Err(PlanningError::Budget);
        }
        // The existing ABI resolves duplicate IDs to their last source occurrence.
        endpoints.record_row(row.id, index);
    }

    if cancelled() {
        return Err(PlanningError::Cancelled);
    }
    if matches!(endpoints, EndpointPositions::Empty) {
        return Ok(None);
    }
    for (index, checkpoint) in checkpoints.iter().enumerate().rev() {
        if checkpoint.usable
            && let Some((from, to)) = endpoints
                .get(checkpoint.from)
                .zip(endpoints.get(checkpoint.to))
            && from <= to
        {
            return Ok(Some(CheckpointPosition { index, from, to }));
        }
    }
    Ok(None)
}

pub fn plan_compaction(
    rows: &[CompactionRow<'_>],
    checkpoints: &[CheckpointRef<'_>],
    keep_recent: usize,
    min_messages: usize,
    cancelled: impl Fn() -> bool,
) -> Result<Option<CompactionCut>, PlanningError> {
    if keep_recent == 0 {
        return Err(PlanningError::Invalid);
    }
    let checkpoint = checkpoint_position(rows, checkpoints, &cancelled)?;
    let Some(cut) =
        compaction_cut_rows(rows, checkpoint.map(|cp| cp.to), keep_recent, min_messages)
    else {
        return Ok(None);
    };
    let from = checkpoint.map_or(0, |cp| cp.from);
    let fresh = checkpoint.map_or(0, |cp| cp.to + 1);
    if from >= cut || fresh >= cut {
        return Ok(None);
    }
    if cancelled() {
        return Err(PlanningError::Cancelled);
    }
    Ok(Some(CompactionCut {
        checkpoint,
        covered: from..cut,
        fresh: fresh..cut,
        tail: cut..rows.len(),
    }))
}

#[inline]
fn compaction_cut_rows(
    rows: &[CompactionRow<'_>],
    to: Option<usize>,
    keep: usize,
    min: usize,
) -> Option<usize> {
    if rows.len() <= min || keep >= rows.len() {
        return None;
    }
    let mut candidate = rows.len() - keep;
    while candidate > 0 && rows[candidate].is_tool {
        candidate -= 1;
    }
    (candidate > 0 && to.is_none_or(|to| to < candidate - 1)).then_some(candidate)
}

struct WireReader<'a> {
    bytes: &'a [u8],
    at: usize,
}

impl<'a> WireReader<'a> {
    fn take(&mut self, n: usize) -> Result<&'a [u8], i32> {
        let end = self.at.checked_add(n).ok_or(STATUS_REQUEST_ERROR)?;
        let out = self.bytes.get(self.at..end).ok_or(STATUS_REQUEST_ERROR)?;
        self.at = end;
        Ok(out)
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

    fn utf16_slice(&mut self) -> Result<&'a [u8], i32> {
        let units = self.u32()? as usize;
        let bytes = units.checked_mul(2).ok_or(STATUS_COMPATIBILITY)?;
        self.take(bytes)
    }
}

fn decode_utf16_le_into(raw_le: &[u8], out: &mut Vec<u8>) -> Result<(usize, usize), i32> {
    let start = out.len();
    if raw_le.is_empty() {
        return Ok((start, 0));
    }
    let unit_len = raw_le.len() / 2;
    if raw_le
        .chunks_exact(2)
        .all(|pair| pair[1] == 0 && pair[0] < 0x80)
    {
        out.reserve(unit_len);
        for pair in raw_le.chunks_exact(2) {
            out.push(pair[0]);
        }
        return Ok((start, unit_len));
    }
    out.reserve(unit_len.saturating_mul(2));
    let mut buf = [0u8; 4];
    for decoded in char::decode_utf16(
        raw_le
            .chunks_exact(2)
            .map(|pair| u16::from_le_bytes([pair[0], pair[1]])),
    ) {
        let Ok(ch) = decoded else {
            return Err(STATUS_COMPATIBILITY);
        };
        let encoded = ch.encode_utf8(&mut buf);
        out.extend_from_slice(encoded.as_bytes());
    }
    Ok((start, out.len() - start))
}

fn execute_compaction_wire(bytes: &[u8]) -> Result<[i32; 5], i32> {
    if bytes.len() > MAX_PROTOCOL_BYTES {
        return Err(STATUS_COMPATIBILITY);
    }
    let mut reader = WireReader { bytes, at: 0 };
    if reader.u32()? != MAGIC_COMPACTION {
        return Err(STATUS_REQUEST_ERROR);
    }
    let op = reader.u32()?;
    if op != OP_PLAN && op != OP_REUSABLE {
        return Err(STATUS_REQUEST_ERROR);
    }
    let keep_recent = reader.i32()?;
    let min_messages = reader.i32()?;
    if op == OP_PLAN && (keep_recent <= 0 || min_messages < 0) {
        return Err(STATUS_COMPATIBILITY);
    }
    let has_ids = match reader.u8()? {
        0 => false,
        1 => true,
        _ => return Err(STATUS_REQUEST_ERROR),
    };
    let row_count = reader.u32()? as usize;
    if row_count > MAX_ROWS {
        return Err(STATUS_COMPATIBILITY);
    }
    if row_count > (bytes.len() - reader.at) / if has_ids { 5 } else { 1 } {
        return Err(STATUS_REQUEST_ERROR);
    }

    let mut utf8_pool = Vec::new();
    let mut row_specs: Vec<(bool, usize, usize)> = Vec::with_capacity(row_count);
    for _ in 0..row_count {
        let is_tool = match reader.u8()? {
            0 => false,
            1 => true,
            _ => return Err(STATUS_REQUEST_ERROR),
        };
        if has_ids {
            let raw = reader.utf16_slice()?;
            let (s, l) = decode_utf16_le_into(raw, &mut utf8_pool)?;
            row_specs.push((is_tool, s, l));
        } else {
            row_specs.push((is_tool, 0, 0));
        }
    }

    let cp_count = reader.u32()? as usize;
    if cp_count > MAX_CHECKPOINTS {
        return Err(STATUS_COMPATIBILITY);
    }
    if cp_count > (bytes.len() - reader.at) / 9 {
        return Err(STATUS_REQUEST_ERROR);
    }
    let mut cp_specs: Vec<(bool, usize, usize, usize, usize)> = Vec::with_capacity(cp_count);
    for _ in 0..cp_count {
        let usable = match reader.u8()? {
            0 => false,
            1 => true,
            _ => return Err(STATUS_REQUEST_ERROR),
        };
        let from_raw = reader.utf16_slice()?;
        let (fs, fl) = decode_utf16_le_into(from_raw, &mut utf8_pool)?;
        let to_raw = reader.utf16_slice()?;
        let (ts, tl) = decode_utf16_le_into(to_raw, &mut utf8_pool)?;
        cp_specs.push((usable, fs, fl, ts, tl));
    }
    if reader.at != bytes.len() {
        return Err(STATUS_REQUEST_ERROR);
    }

    let utf8_slice = utf8_pool.as_slice();
    let mut rows = Vec::with_capacity(row_specs.len());
    for &(is_tool, s, l) in &row_specs {
        let id = unsafe { std::str::from_utf8_unchecked(&utf8_slice[s..s + l]) };
        rows.push(CompactionRow { id, is_tool });
    }
    let mut checkpoints = Vec::with_capacity(cp_specs.len());
    for &(usable, fs, fl, ts, tl) in &cp_specs {
        let from = unsafe { std::str::from_utf8_unchecked(&utf8_slice[fs..fs + fl]) };
        let to = unsafe { std::str::from_utf8_unchecked(&utf8_slice[ts..ts + tl]) };
        checkpoints.push(CheckpointRef { from, to, usable });
    }

    let map_err = |err: PlanningError| match err {
        PlanningError::Budget => STATUS_COMPATIBILITY,
        PlanningError::Cancelled => STATUS_CANCELLED,
        PlanningError::Invalid => STATUS_COMPATIBILITY,
    };

    if op == OP_REUSABLE {
        let pos = checkpoint_position(&rows, &checkpoints, || false).map_err(map_err)?;
        return Ok(match pos {
            Some(cp) => [1, cp.index as i32, cp.from as i32, cp.to as i32, 0],
            None => [0, -1, 0, 0, 0],
        });
    }

    let plan = plan_compaction(
        &rows,
        &checkpoints,
        keep_recent as usize,
        min_messages as usize,
        || false,
    )
    .map_err(map_err)?;
    Ok(match plan {
        Some(cut) => [
            1,
            cut.checkpoint.map_or(-1, |cp| cp.index as i32),
            cut.covered.start as i32,
            cut.covered.end as i32,
            cut.fresh.start as i32,
        ],
        None => [0, -1, 0, 0, 0],
    })
}

/// # Safety
/// `request` holds `request_len` immutable bytes and `out_words` points to `out_len` (`5`) writable `i32`s.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_compaction_plan(
    request: *const u8,
    request_len: usize,
    out_words: *mut i32,
    out_len: usize,
) -> i32 {
    if out_words.is_null() || out_len != 5 || request.is_null() || request_len < 16 {
        return STATUS_REQUEST_ERROR;
    }
    unsafe { slice::from_raw_parts_mut(out_words, 5).fill(0) };
    if request_len > MAX_PROTOCOL_BYTES {
        return STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let bytes = unsafe { slice::from_raw_parts(request, request_len) };
        let words = execute_compaction_wire(bytes)?;
        unsafe { slice::from_raw_parts_mut(out_words, 5).copy_from_slice(&words) };
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[inline]
fn check_kotlin_trim_unit(unit: u16) -> Result<bool, i32> {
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

#[inline]
fn eq_ascii_u16(units: &[u16], lit: &[u8]) -> bool {
    units.len() == lit.len()
        && units
            .iter()
            .zip(lit.iter())
            .all(|(&u, &b)| u == u16::from(b))
}

fn eval_checked_summary(
    text: &[u16],
    finish_reason: Option<&[u16]>,
    source_chars: i32,
) -> Result<[i32; 4], i32> {
    let mut start = 0usize;
    let mut end = text.len();
    while start < end && check_kotlin_trim_unit(text[start])? {
        start += 1;
    }
    while end > start && check_kotlin_trim_unit(text[end - 1])? {
        end -= 1;
    }
    let summary_len = end - start;
    if summary_len > i32::MAX as usize {
        return Err(STATUS_COMPATIBILITY);
    }
    let truncated = finish_reason.is_some_and(|r| {
        eq_ascii_u16(r, b"cut")
            || eq_ascii_u16(r, b"length")
            || eq_ascii_u16(r, b"max_tokens")
            || eq_ascii_u16(r, b"content_filter")
    });
    let reason_code = if summary_len == 0 {
        1
    } else if truncated {
        2
    } else if summary_len > 32_000 || (source_chars < 2000 && summary_len > 2000) {
        3
    } else if source_chars >= 2000 && (summary_len as i64) * 2 >= i64::from(source_chars) {
        4
    } else {
        0
    };
    Ok([
        start as i32,
        end as i32,
        i32::from(reason_code == 0),
        reason_code,
    ])
}

/// # Safety
/// `text` (`text_len` units) and optional `finish_reason` (`finish_len` units) stay readable, and
/// `out_words` points to `4` writable `i32`s (`[trim_start, trim_end, commit, reason_code]`).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_checked_summary(
    text: *const u16,
    text_len: usize,
    finish_reason: *const u16,
    finish_len: usize,
    has_finish_reason: bool,
    source_chars: i32,
    out_words: *mut i32,
    out_len: usize,
) -> i32 {
    if out_words.is_null()
        || out_len != 4
        || (text_len != 0 && text.is_null())
        || (has_finish_reason && finish_len != 0 && finish_reason.is_null())
    {
        return STATUS_REQUEST_ERROR;
    }
    unsafe { slice::from_raw_parts_mut(out_words, 4).fill(0) };
    if text_len > i32::MAX as usize || finish_len > 256 {
        return STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let text_units = if text_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(text, text_len) }
        };
        let finish_units = if !has_finish_reason {
            None
        } else if finish_len == 0 {
            Some(&[][..])
        } else {
            Some(unsafe { slice::from_raw_parts(finish_reason, finish_len) })
        };
        let words = eval_checked_summary(text_units, finish_units, source_chars)?;
        unsafe { slice::from_raw_parts_mut(out_words, 4).copy_from_slice(&words) };
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn sx_compaction_retry_allows(
    rows: i32,
    chars: i32,
    manual: bool,
    rejected_rows: i32,
    rejected_chars: i32,
) -> i32 {
    let threshold = i64::from(rejected_chars) + i64::from(2048.max(rejected_chars / 10));
    let allowed = manual
        || rejected_rows < 0
        || rows >= rejected_rows.wrapping_add(4)
        || i64::from(chars) >= threshold;
    i32::from(allowed)
}

#[inline]
fn eq_ascii_exact_u16(units: &[u16], ascii: &[u8]) -> bool {
    units.len() == ascii.len()
        && units
            .iter()
            .zip(ascii.iter())
            .all(|(&unit, &byte)| unit == u16::from(byte))
}

#[inline]
pub(crate) fn tool_is_parallelizable_u16(name: &[u16]) -> bool {
    if eq_ascii_exact_u16(name, b"run_shell")
        || eq_ascii_exact_u16(name, b"bash")
        || eq_ascii_exact_u16(name, b"open_app")
        || eq_ascii_exact_u16(name, b"browser_open")
        || eq_ascii_exact_u16(name, b"ask_user")
        || eq_ascii_exact_u16(name, b"app_action")
    {
        return false;
    }
    if eq_ascii_exact_u16(name, b"ui_dump") || eq_ascii_exact_u16(name, b"ui_screenshot") {
        return true;
    }
    !(name.len() >= 3 && eq_ascii_exact_u16(&name[..3], b"ui_"))
}

pub(crate) fn plan_tool_batch_groups_u16(
    units: &[u16],
    lengths: &[u32],
    parallel: i32,
    out_sizes: &mut [i32],
) -> Result<usize, i32> {
    if lengths.is_empty() {
        return Ok(0);
    }
    if out_sizes.len() < lengths.len() {
        return Err(STATUS_REQUEST_ERROR);
    }
    let width = parallel.max(1) as usize;
    let mut offset = 0usize;
    let mut run_len = 0usize;
    let mut group_count = 0usize;
    for &raw_len in lengths {
        let len = raw_len as usize;
        let end = offset.checked_add(len).ok_or(STATUS_REQUEST_ERROR)?;
        if end > units.len() {
            return Err(STATUS_REQUEST_ERROR);
        }
        let name = &units[offset..end];
        offset = end;
        if tool_is_parallelizable_u16(name) {
            run_len += 1;
            if run_len == width {
                out_sizes[group_count] = run_len as i32;
                group_count += 1;
                run_len = 0;
            }
        } else {
            if run_len > 0 {
                out_sizes[group_count] = run_len as i32;
                group_count += 1;
                run_len = 0;
            }
            out_sizes[group_count] = 1;
            group_count += 1;
        }
    }
    if run_len > 0 {
        out_sizes[group_count] = run_len as i32;
        group_count += 1;
    }
    Ok(group_count)
}

/// # Safety
/// `tool_name` (`tool_len` units) stays readable for this call. Returns `1` if parallelizable,
/// `0` if serial barrier, or negative ABI status (`-4` if oversized).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_tool_is_parallelizable(tool_name: *const u16, tool_len: usize) -> i32 {
    if tool_len != 0 && tool_name.is_null() {
        return -STATUS_REQUEST_ERROR;
    }
    if tool_len > MAX_PROTOCOL_BYTES / 2 {
        return -STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let slice = if tool_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(tool_name, tool_len) }
        };
        i32::from(tool_is_parallelizable_u16(slice))
    }));
    result.unwrap_or(-STATUS_PANIC)
}

/// # Safety
/// `units` (`total_units`), `lengths` (`count`), `out_sizes` (`out_cap >= count`), and `out_count`
/// remain valid for this call. Returns `STATUS_OK` (`0`) or a positive ABI error status.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_tool_batch_groups(
    units: *const u16,
    total_units: usize,
    lengths: *const u32,
    count: usize,
    parallel: i32,
    out_sizes: *mut i32,
    out_cap: usize,
    out_count: *mut usize,
) -> i32 {
    if out_count.is_null()
        || (count > 0 && (lengths.is_null() || out_sizes.is_null()))
        || (total_units > 0 && units.is_null())
    {
        return STATUS_REQUEST_ERROR;
    }
    if count > MAX_ROWS || total_units > MAX_PROTOCOL_BYTES / 2 {
        return STATUS_COMPATIBILITY;
    }
    if out_cap < count {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let unit_slice = if total_units == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(units, total_units) }
        };
        let len_slice = if count == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(lengths, count) }
        };
        let out_slice = if out_cap == 0 {
            &mut []
        } else {
            unsafe { slice::from_raw_parts_mut(out_sizes, out_cap) }
        };
        let written = plan_tool_batch_groups_u16(unit_slice, len_slice, parallel, out_slice)?;
        unsafe { *out_count = written };
        Ok::<(), i32>(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

const MAX_TOOL_FILENAME_LEN: usize = 40;

#[inline]
fn sanitize_tool_filename_u16(tool: &[u16], out: &mut [u16]) -> Result<usize, i32> {
    if tool
        .iter()
        .copied()
        .all(|u| char::from_u32(u32::from(u)).is_some_and(java_whitespace))
    {
        if out.len() < 4 {
            return Err(STATUS_REQUEST_ERROR);
        }
        out[0..4].copy_from_slice(&[b't' as u16, b'o' as u16, b'o' as u16, b'l' as u16]);
        return Ok(4);
    }
    let len = tool.len().min(MAX_TOOL_FILENAME_LEN);
    if out.len() < len {
        return Err(STATUS_REQUEST_ERROR);
    }
    for (idx, &ch) in tool[..len].iter().enumerate() {
        out[idx] = if matches!(
            ch,
            0x0041..=0x005a | 0x0061..=0x007a | 0x0030..=0x0039 | 0x005f | 0x002e | 0x002d
        ) {
            ch
        } else {
            b'_' as u16
        };
    }
    Ok(len)
}

/// Returns indices in `timestamps` to delete (same TimSort descending + reverse single-drop order).
fn plan_spill_prune_indices(
    timestamps: &[i64],
    keep: usize,
    out_indices: &mut [i32],
) -> Result<usize, i32> {
    if keep == 0 || timestamps.len() <= keep {
        return Ok(0);
    }
    let drop_count = timestamps.len() - keep;
    if out_indices.len() < drop_count {
        return Err(STATUS_REQUEST_ERROR);
    }
    if drop_count == 1 {
        let mut oldest_idx = timestamps.len() - 1;
        let mut oldest_time = timestamps[oldest_idx];
        for (idx, &ts) in timestamps[..timestamps.len() - 1].iter().enumerate().rev() {
            if ts < oldest_time {
                oldest_time = ts;
                oldest_idx = idx;
            }
        }
        out_indices[0] = oldest_idx as i32;
        return Ok(1);
    }
    let mut stamped: Vec<(i32, i64)> = timestamps
        .iter()
        .enumerate()
        .map(|(idx, &ts)| (idx as i32, ts))
        .collect();
    // Matches Kotlin ArrayList.sortByDescending { it.second } (stable descending sort).
    stamped.sort_by(|left, right| right.1.cmp(&left.1).then_with(|| left.0.cmp(&right.0)));
    for (pos, &(idx, _)) in stamped[keep..].iter().enumerate() {
        out_indices[pos] = idx;
    }
    Ok(drop_count)
}

/// # Safety
/// `tool` (`tool_len` units) stays readable; `out_units` (`out_cap >= 40`) and `out_len` are writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_tool_sanitize_filename(
    tool: *const u16,
    tool_len: usize,
    out_units: *mut u16,
    out_cap: usize,
    out_len: *mut usize,
) -> i32 {
    if out_units.is_null() || out_len.is_null() || (tool_len > 0 && tool.is_null()) {
        return STATUS_REQUEST_ERROR;
    }
    if tool_len > MAX_PROTOCOL_BYTES / 2 {
        return STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let tool_slice = if tool_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(tool, tool_len) }
        };
        let out_slice = unsafe { slice::from_raw_parts_mut(out_units, out_cap) };
        let written = sanitize_tool_filename_u16(tool_slice, out_slice)?;
        unsafe { *out_len = written };
        Ok::<(), i32>(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

/// # Safety
/// `timestamps` (`len` items) stays readable; `out_indices` (`out_cap >= len.saturating_sub(keep)`)
/// and `out_len` are writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_tool_spill_prune_plan(
    timestamps: *const i64,
    len: usize,
    keep: i32,
    out_indices: *mut i32,
    out_cap: usize,
    out_len: *mut usize,
) -> i32 {
    if out_len.is_null()
        || (len > 0 && timestamps.is_null())
        || (out_cap > 0 && out_indices.is_null())
    {
        return STATUS_REQUEST_ERROR;
    }
    if len > MAX_ROWS {
        return STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let ts = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(timestamps, len) }
        };
        let out_slice = if out_cap == 0 {
            &mut []
        } else {
            unsafe { slice::from_raw_parts_mut(out_indices, out_cap) }
        };
        let keep = usize::try_from(keep).unwrap_or(0);
        let written = plan_spill_prune_indices(ts, keep, out_slice)?;
        unsafe { *out_len = written };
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

    fn push_u16_str(buf: &mut Vec<u8>, s: &str) {
        let units: Vec<u16> = s.encode_utf16().collect();
        buf.extend_from_slice(&(units.len() as u32).to_le_bytes());
        for u in units {
            buf.extend_from_slice(&u.to_le_bytes());
        }
    }

    #[test]
    fn small_and_large_checkpoint_lookup_match_last_occurrence_and_empty_fast_path() {
        let rows = [
            CompactionRow {
                id: "m1",
                is_tool: false,
            },
            CompactionRow {
                id: "m1",
                is_tool: false,
            },
            CompactionRow {
                id: "m2",
                is_tool: true,
            },
            CompactionRow {
                id: "m3",
                is_tool: false,
            },
            CompactionRow {
                id: "m4",
                is_tool: false,
            },
            CompactionRow {
                id: "m5",
                is_tool: false,
            },
            CompactionRow {
                id: "m6",
                is_tool: false,
            },
        ];
        // Empty checkpoints -> None with zero map allocation.
        assert_eq!(checkpoint_position(&rows, &[], || false).unwrap(), None);

        // Duplicate row IDs resolve to last occurrence (index 1 for m1), unusable/later invalid skipped.
        let cps = [
            CheckpointRef {
                from: "m1",
                to: "m3",
                usable: true,
            },
            CheckpointRef {
                from: "m4",
                to: "m2",
                usable: true,
            },
            CheckpointRef {
                from: "m1",
                to: "m4",
                usable: false,
            },
        ];
        assert_eq!(
            checkpoint_position(&rows, &cps, || false).unwrap(),
            Some(CheckpointPosition {
                index: 0,
                from: 1,
                to: 3
            })
        );

        // Large endpoint set (> SMALL_ENDPOINT_LIMIT = 16) promotes to HashMap and still picks last valid.
        let big_rows: Vec<(String, bool)> =
            (0..40).map(|i| (format!("id-{i}"), i % 5 == 0)).collect();
        let big_refs: Vec<CompactionRow<'_>> = big_rows
            .iter()
            .map(|(id, t)| CompactionRow { id, is_tool: *t })
            .collect();
        let big_cps: Vec<(String, String)> = (0..20)
            .map(|i| (format!("id-{i}"), format!("id-{}", i + 10)))
            .collect();
        let big_cp_refs: Vec<CheckpointRef<'_>> = big_cps
            .iter()
            .map(|(f, t)| CheckpointRef {
                from: f,
                to: t,
                usable: true,
            })
            .collect();
        let pos = checkpoint_position(&big_refs, &big_cp_refs, || false)
            .unwrap()
            .unwrap();
        assert_eq!(
            pos,
            CheckpointPosition {
                index: 19,
                from: 19,
                to: 29
            }
        );
    }

    #[test]
    fn wire_compaction_plan_summary_and_retry_gate_match_kotlin() {
        let mut req = Vec::new();
        req.extend_from_slice(&MAGIC_COMPACTION.to_le_bytes());
        req.extend_from_slice(&OP_PLAN.to_le_bytes());
        req.extend_from_slice(&6i32.to_le_bytes());
        req.extend_from_slice(&8i32.to_le_bytes());
        req.push(1); // has_ids
        req.extend_from_slice(&20u32.to_le_bytes());
        for i in 1..=20 {
            req.push(u8::from(i == 15));
            push_u16_str(&mut req, &format!("m{i}"));
        }
        req.extend_from_slice(&1u32.to_le_bytes()); // 1 cp
        req.push(1);
        push_u16_str(&mut req, "m1");
        push_u16_str(&mut req, "m8");
        assert_eq!(execute_compaction_wire(&req).unwrap(), [1, 0, 0, 13, 8]);

        let sum = eval_checked_summary(
            &"  useful  ".encode_utf16().collect::<Vec<_>>(),
            Some(&"stop".encode_utf16().collect::<Vec<_>>()),
            5000,
        )
        .unwrap();
        assert_eq!(sum, [2, 8, 1, 0]);
        assert_eq!(
            eval_checked_summary(&"   ".encode_utf16().collect::<Vec<_>>(), None, 5000,).unwrap(),
            [3, 3, 0, 1]
        );
        assert_eq!(
            eval_checked_summary(
                &"half".encode_utf16().collect::<Vec<_>>(),
                Some(&"cut".encode_utf16().collect::<Vec<_>>()),
                5000,
            )
            .unwrap(),
            [0, 4, 0, 2]
        );
        assert_eq!(
            sx_compaction_retry_allows(20, 100_000, false, 20, 100_000),
            0
        );
        assert_eq!(
            sx_compaction_retry_allows(24, 100_000, false, 20, 100_000),
            1
        );
        assert_eq!(
            sx_compaction_retry_allows(21, 110_000, false, 20, 100_000),
            1
        );
        assert_eq!(
            sx_compaction_retry_allows(20, 100_000, true, 20, 100_000),
            1
        );
    }

    #[test]
    fn tool_parallelizable_and_batch_groups_match_kotlin_rules() {
        let to_u16 = |s: &str| s.encode_utf16().collect::<Vec<u16>>();
        for serial in [
            "run_shell",
            "bash",
            "open_app",
            "browser_open",
            "ask_user",
            "app_action",
            "ui_",
            "ui_tap",
            "ui_swipe",
        ] {
            let u = to_u16(serial);
            assert!(!tool_is_parallelizable_u16(&u), "serial={serial}");
            assert_eq!(unsafe { sx_tool_is_parallelizable(u.as_ptr(), u.len()) }, 0);
        }
        for par in [
            "ui_dump",
            "ui_screenshot",
            "read_file",
            "search",
            "UI_tap",
            "",
        ] {
            let u = to_u16(par);
            assert!(tool_is_parallelizable_u16(&u), "par={par}");
            assert_eq!(unsafe { sx_tool_is_parallelizable(u.as_ptr(), u.len()) }, 1);
        }

        let names = [
            "read_file",
            "ui_dump",
            "ui_screenshot",
            "ui_tap",
            "find_files",
            "grep",
            "bash",
            "read_file",
        ];
        let mut flat = Vec::new();
        let mut lens = Vec::new();
        for name in names {
            let u = to_u16(name);
            lens.push(u.len() as u32);
            flat.extend(u);
        }
        let mut sizes = vec![0i32; lens.len()];
        let mut count = 0usize;
        let status = unsafe {
            sx_tool_batch_groups(
                flat.as_ptr(),
                flat.len(),
                lens.as_ptr(),
                lens.len(),
                2,
                sizes.as_mut_ptr(),
                sizes.len(),
                &mut count,
            )
        };
        assert_eq!(status, STATUS_OK);
        assert_eq!(&sizes[..count], &[2, 1, 1, 2, 1, 1]);
    }

    #[test]
    fn tool_spill_rules_sanitize_and_plan_prune_indices() {
        let mut buf = [0u16; 40];
        let mut out_len = 0usize;
        let blank = "\u{3000} \n\t".encode_utf16().collect::<Vec<_>>();
        assert_eq!(
            unsafe {
                sx_tool_sanitize_filename(
                    blank.as_ptr(),
                    blank.len(),
                    buf.as_mut_ptr(),
                    buf.len(),
                    &mut out_len,
                )
            },
            STATUS_OK
        );
        assert_eq!(String::from_utf16_lossy(&buf[..out_len]), "tool");

        let weird = "weird/name:*?-\u{4e2d}_very_long_tool_identifier_over_40_chars"
            .encode_utf16()
            .collect::<Vec<_>>();
        assert_eq!(
            unsafe {
                sx_tool_sanitize_filename(
                    weird.as_ptr(),
                    weird.len(),
                    buf.as_mut_ptr(),
                    buf.len(),
                    &mut out_len,
                )
            },
            STATUS_OK
        );
        assert_eq!(out_len, 40);
        assert_eq!(
            String::from_utf16_lossy(&buf[..out_len]),
            "weird_name___-__very_long_tool_identifie"
        );

        // Single drop (len == keep + 1) tie-breaks on the higher index like Kotlin downTo 0.
        let tied = [100i64, 100i64, 100i64];
        let mut drops = [0i32; 4];
        assert_eq!(
            unsafe {
                sx_tool_spill_prune_plan(
                    tied.as_ptr(),
                    tied.len(),
                    2,
                    drops.as_mut_ptr(),
                    drops.len(),
                    &mut out_len,
                )
            },
            STATUS_OK
        );
        assert_eq!(&drops[..out_len], &[2]);

        // Multi drop matches stable sort descending by timestamp.
        let ts = [5i64, 30, 10, 30, 20];
        assert_eq!(
            unsafe {
                sx_tool_spill_prune_plan(
                    ts.as_ptr(),
                    ts.len(),
                    2,
                    drops.as_mut_ptr(),
                    drops.len(),
                    &mut out_len,
                )
            },
            STATUS_OK
        );
        assert_eq!(&drops[..out_len], &[4, 2, 0]);
    }
}
