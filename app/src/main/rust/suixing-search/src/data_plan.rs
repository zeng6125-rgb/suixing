//! Transcript branches, tool pairing and profile change plans. Bodies and platform IO stay host.
//!
//! `BorrowedKeys` interns every identifier into dense indices (`""` is 0), so transcript
//! planning indexes flat vectors instead of allocating SipHash maps per projection.
use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer};
use std::collections::{BTreeMap, HashMap};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use std::slice;

const NONE: u32 = u32::MAX;
const STATUS_COMPATIBILITY: i32 = 4;
const ALL_KEPT_SENTINEL: u32 = u32::MAX;
// The planner carries metadata for the complete segmented transcript.
const TYPED_MAX_ROWS: usize = 131_072;
const TYPED_MAX_KEYS: usize = 4 * TYPED_MAX_ROWS + 2;
const TYPED_MAX_BYTES: usize = 128 * 1024 * 1024;
const MAX_POOL_UNITS: usize = 16 * 1024 * 1024;
const MAX_OUTPUT_BYTES: usize = 16 * 1024 * 1024;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PlanningError {
    Budget,
    Cancelled,
    Invalid,
}

impl std::fmt::Display for PlanningError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self {
            Self::Budget => "转录规划超过预算",
            Self::Cancelled => "转录规划已取消",
            Self::Invalid => "转录规划参数无效",
        })
    }
}

#[derive(Clone, Copy, Debug)]
pub struct TranscriptRow<'a> {
    pub id: &'a str,
    pub is_user: bool,
    pub steer: bool,
    pub run_id: Option<&'a str>,
}

#[derive(Debug)]
pub struct CandidateGroup<'a> {
    pub turn_id: &'a str,
    pub runs: Vec<&'a str>,
}

#[derive(Debug)]
pub struct TranscriptProjection<'a> {
    pub turn_of: Vec<Option<&'a str>>,
    pub candidates: Vec<CandidateGroup<'a>>,
    pub chosen: Vec<(&'a str, &'a str)>,
    pub visible_indices: Vec<usize>,
}

struct BorrowedKeys<'a> {
    values: Vec<&'a str>,
    lookup: HashMap<&'a str, u32>,
    bytes: usize,
}

impl<'a> BorrowedKeys<'a> {
    fn new() -> Self {
        Self {
            values: vec![""],
            lookup: HashMap::from([("", 0)]),
            bytes: 0,
        }
    }
    fn key(&mut self, value: &'a str) -> Result<u32, PlanningError> {
        if let Some(key) = self.lookup.get(value) {
            return Ok(*key);
        }
        self.bytes = self
            .bytes
            .checked_add(value.len())
            .ok_or(PlanningError::Budget)?;
        if self.values.len() >= TYPED_MAX_KEYS || self.bytes > TYPED_MAX_BYTES {
            return Err(PlanningError::Budget);
        }
        self.values
            .try_reserve(1)
            .map_err(|_| PlanningError::Budget)?;
        self.lookup
            .try_reserve(1)
            .map_err(|_| PlanningError::Budget)?;
        let key = self.values.len() as u32;
        self.values.push(value);
        self.lookup.insert(value, key);
        Ok(key)
    }
    fn rows(
        &mut self,
        rows: &[TranscriptRow<'a>],
        cancelled: &impl Fn() -> bool,
    ) -> Result<Vec<Message>, PlanningError> {
        if rows.len() > TYPED_MAX_ROWS {
            return Err(PlanningError::Budget);
        }
        let extra_keys = rows
            .len()
            .min(TYPED_MAX_KEYS.saturating_sub(self.values.len()));
        self.values
            .try_reserve(extra_keys)
            .map_err(|_| PlanningError::Budget)?;
        self.lookup
            .try_reserve(extra_keys)
            .map_err(|_| PlanningError::Budget)?;
        let mut result = Vec::new();
        result
            .try_reserve(rows.len())
            .map_err(|_| PlanningError::Budget)?;
        for row in rows {
            if cancelled() {
                return Err(PlanningError::Cancelled);
            }
            result.push(Message {
                id: self.key(row.id)?,
                flags: u32::from(row.is_user) | if row.steer { 4 } else { 0 },
                run: self.key(row.run_id.unwrap_or(""))?,
            });
        }
        Ok(result)
    }
}

/// Calls the existing token-based projection directly, without serializing an ABI request.
pub fn project_transcript<'a>(
    sources: &[TranscriptRow<'a>],
    active_runs: &'a BTreeMap<String, String>,
    pending_run: Option<&'a str>,
    cancelled: impl Fn() -> bool,
) -> Result<TranscriptProjection<'a>, PlanningError> {
    if active_runs.len() > TYPED_MAX_ROWS || cancelled() {
        return Err(if cancelled() {
            PlanningError::Cancelled
        } else {
            PlanningError::Budget
        });
    }
    let mut keys = BorrowedKeys::new();
    let rows = keys.rows(sources, &cancelled)?;
    let mut active_pairs = Vec::new();
    active_pairs
        .try_reserve(active_runs.len())
        .map_err(|_| PlanningError::Budget)?;
    for (turn, run) in active_runs {
        if cancelled() {
            return Err(PlanningError::Cancelled);
        }
        active_pairs.push((keys.key(turn)?, keys.key(run)?));
    }
    let pending = pending_run
        .map(|value| keys.key(value))
        .transpose()?
        .unwrap_or(NONE);
    let key_count = keys.values.len();
    let turn_of = turns(&rows, key_count);
    if cancelled() {
        return Err(PlanningError::Cancelled);
    }
    let runs = groups(
        rows.iter()
            .map(|r| (r.user(), turn_of[r.id as usize], r.run)),
        key_count,
    );
    let mut active = vec![NONE; key_count];
    if cancelled() {
        return Err(PlanningError::Cancelled);
    }
    for (turn, run) in active_pairs {
        active[turn as usize] = run;
    }
    let mut chosen = Vec::with_capacity(runs.len());
    let mut selected = vec![NONE; key_count];
    for (turn, list) in &runs {
        if cancelled() {
            return Err(PlanningError::Cancelled);
        }
        let run = choose(list, active[*turn as usize], pending).ok_or(PlanningError::Invalid)?;
        chosen.push((keys.values[*turn as usize], keys.values[run as usize]));
        selected[*turn as usize] = run;
    }
    let mut visible_indices = Vec::with_capacity(rows.len());
    let mut mapped = Vec::with_capacity(rows.len());
    for (index, row) in rows.iter().enumerate() {
        if cancelled() {
            return Err(PlanningError::Cancelled);
        }
        let turn = turn_of[row.id as usize];
        mapped.push((turn != 0).then(|| keys.values[turn as usize]));
        if row.user() || turn == 0 || selected[turn as usize] == row.run {
            visible_indices.push(index);
        }
    }
    let candidates = runs
        .into_iter()
        .map(|(turn, runs)| CandidateGroup {
            turn_id: keys.values[turn as usize],
            runs: runs
                .into_iter()
                .map(|run| keys.values[run as usize])
                .collect(),
        })
        .collect();
    if cancelled() {
        return Err(PlanningError::Cancelled);
    }
    Ok(TranscriptProjection {
        turn_of: mapped,
        candidates,
        chosen,
        visible_indices,
    })
}

pub fn without_last_answer(
    sources: &[TranscriptRow<'_>],
    cancelled: impl Fn() -> bool,
) -> Result<Vec<usize>, PlanningError> {
    let mut keys = BorrowedKeys::new();
    let rows = keys.rows(sources, &cancelled)?;
    let turn_of = turns(&rows, keys.values.len());
    let last = rows
        .iter()
        .rev()
        .find(|row| row.user() && row.flags & 4 == 0)
        .map(|row| row.id);
    let mut result = Vec::with_capacity(rows.len());
    for (index, row) in rows.iter().enumerate() {
        if cancelled() {
            return Err(PlanningError::Cancelled);
        }
        if last.is_none_or(|id| turn_of[row.id as usize] != id) || row.user() {
            result.push(index);
        }
    }
    if cancelled() {
        return Err(PlanningError::Cancelled);
    }
    Ok(result)
}

#[derive(Clone, Copy)]
struct Message {
    id: u32,
    flags: u32,
    run: u32,
}
impl Message {
    #[inline]
    fn user(self) -> bool {
        self.flags & 3 == 1
    }
}
fn turns(rows: &[Message], key_count: usize) -> Vec<u32> {
    let mut lookup = vec![0u32; key_count];
    let mut current = 0u32;
    for row in rows {
        if row.user() && row.flags & 4 == 0 {
            current = row.id;
        }
        lookup[row.id as usize] = current;
    }
    lookup
}
fn groups(rows: impl Iterator<Item = (bool, u32, u32)>, key_count: usize) -> Vec<(u32, Vec<u32>)> {
    let mut out = Vec::<(u32, Vec<u32>)>::new();
    let mut slots = vec![NONE; key_count];
    for (user, turn, run) in rows {
        if user || turn == 0 {
            continue;
        }
        let slot = &mut slots[turn as usize];
        if *slot != NONE {
            let list = &mut out[*slot as usize].1;
            if !list.contains(&run) {
                list.push(run);
            }
        } else {
            *slot = out.len() as u32;
            out.push((turn, vec![run]));
        }
    }
    out
}
fn choose(list: &[u32], wanted: u32, pending: u32) -> Option<u32> {
    if wanted != NONE && (list.contains(&wanted) || (pending != NONE && wanted == pending)) {
        return Some(wanted);
    }
    list.iter()
        .rev()
        .find(|&&run| run != 0)
        .or_else(|| list.last())
        .copied()
}

struct U16Keys<'a> {
    values: Vec<&'a [u16]>,
    lookup: HashMap<&'a [u16], u32>,
    units: usize,
}

impl<'a> U16Keys<'a> {
    fn with_capacity(rows_hint: usize) -> Self {
        let cap = rows_hint.min(TYPED_MAX_KEYS);
        let mut values = Vec::with_capacity(cap);
        values.push(&[][..]);
        let mut lookup = HashMap::with_capacity(cap);
        lookup.insert(&[][..], 0);
        Self {
            values,
            lookup,
            units: 0,
        }
    }

    fn key(&mut self, value: &'a [u16]) -> Result<u32, i32> {
        if let Some(&key) = self.lookup.get(value) {
            return Ok(key);
        }
        self.units = self
            .units
            .checked_add(value.len())
            .ok_or(STATUS_COMPATIBILITY)?;
        if self.values.len() >= TYPED_MAX_KEYS || self.units > MAX_POOL_UNITS {
            return Err(STATUS_COMPATIBILITY);
        }
        self.values
            .try_reserve(1)
            .map_err(|_| STATUS_COMPATIBILITY)?;
        self.lookup
            .try_reserve(1)
            .map_err(|_| STATUS_COMPATIBILITY)?;
        let key = self.values.len() as u32;
        self.values.push(value);
        self.lookup.insert(value, key);
        Ok(key)
    }
}

#[inline]
fn pool_slice(pool: &[u16], off: u32, len: u32) -> Result<&[u16], i32> {
    let start = off as usize;
    let count = len as usize;
    let end = start.checked_add(count).ok_or(STATUS_REQUEST_ERROR)?;
    if end > pool.len() {
        return Err(STATUS_REQUEST_ERROR);
    }
    Ok(&pool[start..end])
}

#[inline]
fn init_search_buffer(output: *mut SearchBuffer) -> bool {
    if output.is_null() {
        return false;
    }
    // SAFETY: Caller guarantees `output` points to writable SearchBuffer storage.
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        });
    }
    true
}

fn finish_u32_output(words: &[u32], output: *mut SearchBuffer) -> i32 {
    let Some(byte_len) = words.len().checked_mul(4) else {
        return STATUS_COMPATIBILITY;
    };
    if byte_len > MAX_OUTPUT_BYTES {
        return STATUS_COMPATIBILITY;
    }
    if byte_len == 0 {
        return STATUS_OK;
    }
    let mut bytes = Vec::with_capacity(byte_len);
    for &word in words {
        bytes.extend_from_slice(&word.to_le_bytes());
    }
    let owned = bytes.into_boxed_slice();
    let len = owned.len();
    let raw = Box::into_raw(owned) as *mut u8;
    // SAFETY: Caller passed writable SearchBuffer initialized cleanly at entry.
    unsafe {
        output.write(SearchBuffer { data: raw, len });
    }
    STATUS_OK
}

struct LoadedTranscriptU16 {
    rows: Vec<Message>,
    active_pairs: Vec<(u32, u32)>,
    pending: u32,
    id_first_msg: Vec<u32>,
    run_first_msg: Vec<u32>,
    active_first_val: Vec<u32>,
    key_count: usize,
}

fn load_transcript_u16(
    pool: &[u16],
    msg_spans: &[u32],
    msg_flags: &[u8],
    msg_count: usize,
    active_spans: &[u32],
    active_count: usize,
    has_pending: bool,
    pending_off: usize,
    pending_len: usize,
    include_runs_and_active: bool,
) -> Result<LoadedTranscriptU16, i32> {
    if msg_count > TYPED_MAX_ROWS || active_count > TYPED_MAX_ROWS {
        return Err(STATUS_COMPATIBILITY);
    }
    let span_stride = if include_runs_and_active { 4 } else { 2 };
    if msg_spans.len() != msg_count * span_stride || msg_flags.len() != msg_count {
        return Err(STATUS_REQUEST_ERROR);
    }
    if include_runs_and_active && active_spans.len() != active_count * 4 {
        return Err(STATUS_REQUEST_ERROR);
    }

    let mut keys = U16Keys::with_capacity(msg_count * 2 + active_count * 2 + 2);
    let mut rows = Vec::with_capacity(msg_count);
    for i in 0..msg_count {
        let base = i * span_stride;
        let id = keys.key(pool_slice(pool, msg_spans[base], msg_spans[base + 1])?)?;
        let run = if include_runs_and_active {
            keys.key(pool_slice(pool, msg_spans[base + 2], msg_spans[base + 3])?)?
        } else {
            0
        };
        let f = msg_flags[i];
        let is_user = (f & 1) != 0;
        let steer = (f & 2) != 0;
        rows.push(Message {
            id,
            flags: u32::from(is_user) | if steer { 4 } else { 0 },
            run,
        });
    }

    let mut active_pairs = Vec::with_capacity(active_count);
    if include_runs_and_active {
        for j in 0..active_count {
            let base = j * 4;
            let turn = keys.key(pool_slice(
                pool,
                active_spans[base],
                active_spans[base + 1],
            )?)?;
            let run = keys.key(pool_slice(
                pool,
                active_spans[base + 2],
                active_spans[base + 3],
            )?)?;
            active_pairs.push((turn, run));
        }
    }

    let pending = if include_runs_and_active && has_pending {
        let end = pending_off
            .checked_add(pending_len)
            .ok_or(STATUS_REQUEST_ERROR)?;
        if end > pool.len() {
            return Err(STATUS_REQUEST_ERROR);
        }
        keys.key(&pool[pending_off..end])?
    } else {
        NONE
    };

    let key_count = keys.values.len();
    let mut id_first_msg = Vec::new();
    let mut run_first_msg = Vec::new();
    let mut active_first_val = Vec::new();
    if include_runs_and_active {
        id_first_msg.resize(key_count, NONE);
        run_first_msg.resize(key_count, NONE);
        active_first_val.resize(key_count, NONE);
        for (i, row) in rows.iter().enumerate() {
            if id_first_msg[row.id as usize] == NONE {
                id_first_msg[row.id as usize] = i as u32;
            }
            if !row.user() && run_first_msg[row.run as usize] == NONE {
                run_first_msg[row.run as usize] = i as u32;
            }
        }
        for (j, &(_, run)) in active_pairs.iter().enumerate() {
            if active_first_val[run as usize] == NONE {
                active_first_val[run as usize] = j as u32;
            }
        }
    }

    Ok(LoadedTranscriptU16 {
        rows,
        active_pairs,
        pending,
        id_first_msg,
        run_first_msg,
        active_first_val,
        key_count,
    })
}

fn active_indices_u16(loaded: &LoadedTranscriptU16) -> Result<Vec<u32>, i32> {
    if loaded.rows.is_empty() {
        return Ok(Vec::new());
    }
    let turn_of = turns(&loaded.rows, loaded.key_count);
    let runs = groups(
        loaded
            .rows
            .iter()
            .map(|r| (r.user(), turn_of[r.id as usize], r.run)),
        loaded.key_count,
    );
    let mut active = vec![NONE; loaded.key_count];
    for &(turn, run) in &loaded.active_pairs {
        active[turn as usize] = run;
    }
    let mut selected = vec![NONE; loaded.key_count];
    for (turn, list) in &runs {
        let run =
            choose(list, active[*turn as usize], loaded.pending).ok_or(STATUS_REQUEST_ERROR)?;
        selected[*turn as usize] = run;
    }
    let mut visible = Vec::with_capacity(loaded.rows.len());
    for (index, row) in loaded.rows.iter().enumerate() {
        let turn = turn_of[row.id as usize];
        if row.user() || turn == 0 || selected[turn as usize] == row.run {
            visible.push(index as u32);
        }
    }
    if visible.len() == loaded.rows.len() {
        return Ok(vec![ALL_KEPT_SENTINEL]);
    }
    Ok(visible)
}

fn chosen_runs_u16(loaded: &LoadedTranscriptU16) -> Result<Vec<u32>, i32> {
    if loaded.rows.is_empty() {
        return Ok(Vec::new());
    }
    let turn_of = turns(&loaded.rows, loaded.key_count);
    let runs = groups(
        loaded
            .rows
            .iter()
            .map(|r| (r.user(), turn_of[r.id as usize], r.run)),
        loaded.key_count,
    );
    if runs.is_empty() {
        return Ok(Vec::new());
    }
    let mut active = vec![NONE; loaded.key_count];
    for &(turn, run) in &loaded.active_pairs {
        active[turn as usize] = run;
    }
    let mut out = Vec::with_capacity(runs.len() * 3);
    for (turn, list) in &runs {
        let run =
            choose(list, active[*turn as usize], loaded.pending).ok_or(STATUS_REQUEST_ERROR)?;
        let turn_msg_idx = loaded.id_first_msg[*turn as usize];
        if turn_msg_idx == NONE {
            return Err(STATUS_REQUEST_ERROR);
        }
        let (kind, src_idx) = if run == 0 {
            (1u32, 0u32)
        } else if loaded.run_first_msg[run as usize] != NONE {
            (0u32, loaded.run_first_msg[run as usize])
        } else if loaded.pending != NONE && run == loaded.pending {
            (2u32, 0u32)
        } else if loaded.active_first_val[run as usize] != NONE {
            (3u32, loaded.active_first_val[run as usize])
        } else {
            return Err(STATUS_REQUEST_ERROR);
        };
        out.push(turn_msg_idx);
        out.push(kind);
        out.push(src_idx);
    }
    Ok(out)
}

fn without_last_indices_u16(loaded: &LoadedTranscriptU16) -> Vec<u32> {
    if loaded.rows.is_empty() {
        return Vec::new();
    }
    let last = loaded
        .rows
        .iter()
        .rev()
        .find(|row| row.user() && row.flags & 4 == 0)
        .map(|row| row.id);
    let Some(last_turn) = last else {
        return vec![ALL_KEPT_SENTINEL];
    };
    let turn_of = turns(&loaded.rows, loaded.key_count);
    let mut kept = Vec::with_capacity(loaded.rows.len());
    for (index, row) in loaded.rows.iter().enumerate() {
        if row.user() || turn_of[row.id as usize] != last_turn {
            kept.push(index as u32);
        }
    }
    if kept.len() == loaded.rows.len() {
        return vec![ALL_KEPT_SENTINEL];
    }
    kept
}

fn run_project_u16_op<F>(
    pool: *const u16,
    pool_units: usize,
    msg_spans: *const u32,
    msg_flags: *const u8,
    msg_count: usize,
    active_spans: *const u32,
    active_count: usize,
    has_pending: bool,
    pending_off: usize,
    pending_len: usize,
    output: *mut SearchBuffer,
    op: F,
) -> i32
where
    F: FnOnce(&LoadedTranscriptU16) -> Result<Vec<u32>, i32>,
{
    if !init_search_buffer(output) {
        return STATUS_REQUEST_ERROR;
    }
    if pool_units > MAX_POOL_UNITS || msg_count > TYPED_MAX_ROWS || active_count > TYPED_MAX_ROWS {
        return STATUS_COMPATIBILITY;
    }
    if (pool_units != 0 && pool.is_null())
        || (msg_count != 0 && (msg_spans.is_null() || msg_flags.is_null()))
        || (active_count != 0 && active_spans.is_null())
    {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let pool_slice = if pool_units == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(pool, pool_units) }
        };
        let spans_slice = if msg_count == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(msg_spans, msg_count * 4) }
        };
        let flags_slice = if msg_count == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(msg_flags, msg_count) }
        };
        let active_slice = if active_count == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(active_spans, active_count * 4) }
        };
        let loaded = load_transcript_u16(
            pool_slice,
            spans_slice,
            flags_slice,
            msg_count,
            active_slice,
            active_count,
            has_pending,
            pending_off,
            pending_len,
            true,
        )?;
        let words = op(&loaded)?;
        Ok::<i32, i32>(finish_u32_output(&words, output))
    })) {
        Ok(Ok(status)) => status,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

/// Computes `Transcript.active` visible indices over UTF-16 slices.
///
/// # Safety
/// All non-empty pointer arguments must remain valid for the duration of this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_data_transcript_active(
    pool: *const u16,
    pool_units: usize,
    msg_spans: *const u32,
    msg_flags: *const u8,
    msg_count: usize,
    active_spans: *const u32,
    active_count: usize,
    has_pending: bool,
    pending_off: usize,
    pending_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_project_u16_op(
        pool,
        pool_units,
        msg_spans,
        msg_flags,
        msg_count,
        active_spans,
        active_count,
        has_pending,
        pending_off,
        pending_len,
        output,
        active_indices_u16,
    )
}

/// Computes `Transcript.chosenRuns` resolved `(turnMsgIdx, runKind, runSrcIdx)` triples.
///
/// # Safety
/// All non-empty pointer arguments must remain valid for the duration of this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_data_transcript_chosen_runs(
    pool: *const u16,
    pool_units: usize,
    msg_spans: *const u32,
    msg_flags: *const u8,
    msg_count: usize,
    active_spans: *const u32,
    active_count: usize,
    has_pending: bool,
    pending_off: usize,
    pending_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_project_u16_op(
        pool,
        pool_units,
        msg_spans,
        msg_flags,
        msg_count,
        active_spans,
        active_count,
        has_pending,
        pending_off,
        pending_len,
        output,
        chosen_runs_u16,
    )
}

/// Computes `Transcript.withoutLastAnswer` kept message indices over UTF-16 slices.
///
/// # Safety
/// All non-empty pointer arguments must remain valid for the duration of this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_data_transcript_without_last(
    pool: *const u16,
    pool_units: usize,
    msg_spans: *const u32,
    msg_flags: *const u8,
    msg_count: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if !init_search_buffer(output) {
        return STATUS_REQUEST_ERROR;
    }
    if pool_units > MAX_POOL_UNITS || msg_count > TYPED_MAX_ROWS {
        return STATUS_COMPATIBILITY;
    }
    if (pool_units != 0 && pool.is_null())
        || (msg_count != 0 && (msg_spans.is_null() || msg_flags.is_null()))
    {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let pool_slice = if pool_units == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(pool, pool_units) }
        };
        let spans_slice = if msg_count == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(msg_spans, msg_count * 2) }
        };
        let flags_slice = if msg_count == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(msg_flags, msg_count) }
        };
        let loaded = load_transcript_u16(
            pool_slice,
            spans_slice,
            flags_slice,
            msg_count,
            &[],
            0,
            false,
            0,
            0,
            false,
        )?;
        let words = without_last_indices_u16(&loaded);
        Ok::<i32, i32>(finish_u32_output(&words, output))
    })) {
        Ok(Ok(status)) => status,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashSet;
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::time::Instant;

    #[derive(Clone, Copy)]
    struct Rng(u64);

    impl Rng {
        fn next_u32(&mut self) -> u32 {
            let mut x = self.0;
            x ^= x << 13;
            x ^= x >> 7;
            x ^= x << 17;
            self.0 = x;
            (x >> 16) as u32
        }

        fn gen_range(&mut self, upper: usize) -> usize {
            (self.next_u32() as usize) % upper
        }
    }

    fn oracle_turns(rows: &[Message]) -> (Vec<(u32, u32)>, HashMap<u32, u32>) {
        let mut values = Vec::with_capacity(rows.len());
        let mut positions = HashMap::<u32, usize>::with_capacity(rows.len());
        let mut lookup = HashMap::<u32, u32>::with_capacity(rows.len());
        let mut current = 0u32;
        for row in rows {
            if row.user() && row.flags & 4 == 0 {
                current = row.id;
            }
            lookup.insert(row.id, current);
            if let Some(&slot) = positions.get(&row.id) {
                values[slot] = (row.id, current);
            } else {
                positions.insert(row.id, values.len());
                values.push((row.id, current));
            }
        }
        (values, lookup)
    }

    fn oracle_groups(rows: impl Iterator<Item = (bool, u32, u32)>) -> Vec<(u32, Vec<u32>)> {
        let mut out = Vec::<(u32, Vec<u32>)>::new();
        let mut slots = HashMap::<u32, usize>::new();
        let mut seen = HashSet::<(u32, u32)>::new();
        for (user, turn, run) in rows {
            if user || turn == 0 {
                continue;
            }
            let idx = if let Some(&idx) = slots.get(&turn) {
                idx
            } else {
                let idx = out.len();
                slots.insert(turn, idx);
                out.push((turn, Vec::new()));
                idx
            };
            if seen.insert((turn, run)) {
                out[idx].1.push(run);
            }
        }
        out
    }

    fn oracle_choose(list: &[u32], wanted: Option<u32>, pending: Option<u32>) -> Option<u32> {
        if let Some(wanted) = wanted
            && (list.contains(&wanted) || pending == Some(wanted))
        {
            return Some(wanted);
        }
        list.iter()
            .rev()
            .find(|&&run| run != 0)
            .or_else(|| list.last())
            .copied()
    }

    fn oracle_project_transcript<'a>(
        sources: &[TranscriptRow<'a>],
        active_runs: &'a BTreeMap<String, String>,
        pending_run: Option<&'a str>,
        cancelled: impl Fn() -> bool,
    ) -> Result<TranscriptProjection<'a>, PlanningError> {
        if active_runs.len() > TYPED_MAX_ROWS || cancelled() {
            return Err(if cancelled() {
                PlanningError::Cancelled
            } else {
                PlanningError::Budget
            });
        }
        let mut keys = BorrowedKeys::new();
        let rows = keys.rows(sources, &cancelled)?;
        for (turn, run) in active_runs {
            if cancelled() {
                return Err(PlanningError::Cancelled);
            }
            keys.key(turn)?;
            keys.key(run)?;
        }
        let pending = pending_run.map(|value| keys.key(value)).transpose()?;
        let (_, turn_of) = oracle_turns(&rows);
        if cancelled() {
            return Err(PlanningError::Cancelled);
        }
        let runs = oracle_groups(
            rows.iter()
                .map(|r| (r.user(), turn_of.get(&r.id).copied().unwrap_or(0), r.run)),
        );
        let mut active = HashMap::with_capacity(active_runs.len());
        for (turn, run) in active_runs {
            if cancelled() {
                return Err(PlanningError::Cancelled);
            }
            active.insert(keys.lookup[turn.as_str()], keys.lookup[run.as_str()]);
        }
        let mut chosen = Vec::with_capacity(runs.len());
        let mut selected = HashMap::with_capacity(runs.len());
        for (turn, list) in &runs {
            if cancelled() {
                return Err(PlanningError::Cancelled);
            }
            let run = oracle_choose(list, active.get(turn).copied(), pending)
                .ok_or(PlanningError::Invalid)?;
            chosen.push((keys.values[*turn as usize], keys.values[run as usize]));
            selected.insert(*turn, run);
        }
        let mut visible_indices = Vec::with_capacity(rows.len());
        let mut mapped = Vec::with_capacity(rows.len());
        for (index, row) in rows.iter().enumerate() {
            if cancelled() {
                return Err(PlanningError::Cancelled);
            }
            let turn = turn_of.get(&row.id).copied().unwrap_or(0);
            mapped.push((turn != 0).then(|| keys.values[turn as usize]));
            if row.user() || turn == 0 || selected.get(&turn).copied() == Some(row.run) {
                visible_indices.push(index);
            }
        }
        let candidates = runs
            .into_iter()
            .map(|(turn, runs)| CandidateGroup {
                turn_id: keys.values[turn as usize],
                runs: runs
                    .into_iter()
                    .map(|run| keys.values[run as usize])
                    .collect(),
            })
            .collect();
        if cancelled() {
            return Err(PlanningError::Cancelled);
        }
        Ok(TranscriptProjection {
            turn_of: mapped,
            candidates,
            chosen,
            visible_indices,
        })
    }

    fn oracle_without_last_answer(
        sources: &[TranscriptRow<'_>],
        cancelled: impl Fn() -> bool,
    ) -> Result<Vec<usize>, PlanningError> {
        let mut keys = BorrowedKeys::new();
        let rows = keys.rows(sources, &cancelled)?;
        let (_, turn_of) = oracle_turns(&rows);
        let last = rows
            .iter()
            .rev()
            .find(|row| row.user() && row.flags & 4 == 0)
            .map(|row| row.id);
        let mut result = Vec::with_capacity(rows.len());
        for (index, row) in rows.iter().enumerate() {
            if cancelled() {
                return Err(PlanningError::Cancelled);
            }
            if last.is_none() || turn_of.get(&row.id).copied() != last || row.user() {
                result.push(index);
            }
        }
        if cancelled() {
            return Err(PlanningError::Cancelled);
        }
        Ok(result)
    }

    fn assert_projection_eq(
        actual: &TranscriptProjection<'_>,
        expected: &TranscriptProjection<'_>,
    ) {
        assert_eq!(actual.turn_of, expected.turn_of);
        assert_eq!(actual.chosen, expected.chosen);
        assert_eq!(actual.visible_indices, expected.visible_indices);
        assert_eq!(actual.candidates.len(), expected.candidates.len());
        for (a, e) in actual.candidates.iter().zip(&expected.candidates) {
            assert_eq!(a.turn_id, e.turn_id);
            assert_eq!(a.runs, e.runs);
        }
    }

    #[test]
    fn edge_cases_match_oracle_exactly() {
        let active_empty = BTreeMap::new();
        let proj = project_transcript(&[], &active_empty, None, || false).unwrap();
        assert!(proj.turn_of.is_empty());
        assert!(proj.candidates.is_empty());
        assert!(proj.chosen.is_empty());
        assert!(proj.visible_indices.is_empty());
        assert_eq!(
            without_last_answer(&[], || false).unwrap(),
            Vec::<usize>::new()
        );

        let mut active = BTreeMap::new();
        active.insert("missing-turn".to_string(), "missing-run".to_string());
        active.insert("u1".to_string(), "pending-only".to_string());
        active.insert("".to_string(), "orphan-run".to_string());

        let rows = vec![
            TranscriptRow {
                id: "a0",
                is_user: false,
                steer: false,
                run_id: Some("r0"),
            },
            TranscriptRow {
                id: "s0",
                is_user: true,
                steer: true,
                run_id: None,
            },
            TranscriptRow {
                id: "u1",
                is_user: true,
                steer: false,
                run_id: None,
            },
            TranscriptRow {
                id: "a1",
                is_user: false,
                steer: false,
                run_id: None,
            },
            TranscriptRow {
                id: "a2",
                is_user: false,
                steer: false,
                run_id: Some("r1"),
            },
            TranscriptRow {
                id: "",
                is_user: true,
                steer: false,
                run_id: None,
            },
            TranscriptRow {
                id: "a1",
                is_user: false,
                steer: false,
                run_id: Some("r2"),
            },
            TranscriptRow {
                id: "u2",
                is_user: true,
                steer: false,
                run_id: None,
            },
            TranscriptRow {
                id: "u2",
                is_user: true,
                steer: true,
                run_id: None,
            },
            TranscriptRow {
                id: "a3",
                is_user: false,
                steer: false,
                run_id: Some("r3"),
            },
        ];

        for pending in [None, Some("pending-only"), Some(""), Some("unseen")] {
            let actual = project_transcript(&rows, &active, pending, || false).unwrap();
            let expected = oracle_project_transcript(&rows, &active, pending, || false).unwrap();
            assert_projection_eq(&actual, &expected);
            assert_eq!(
                without_last_answer(&rows, || false).unwrap(),
                oracle_without_last_answer(&rows, || false).unwrap()
            );
        }

        let cancel_count = AtomicUsize::new(0);
        let err = project_transcript(&rows, &active, None, || {
            cancel_count.fetch_add(1, Ordering::Relaxed) >= 4
        });
        assert_eq!(err.unwrap_err(), PlanningError::Cancelled);
    }

    #[test]
    fn dense_data_plan_matches_hash_map_oracle_across_20000_cases() {
        let id_pool: Vec<String> = (0..28)
            .map(|i| match i {
                0 => String::new(),
                1..=4 => format!("turn-{i}"),
                5..=12 => format!("msg-{i}"),
                _ => format!("dup-{}", i % 7),
            })
            .collect();
        let run_pool: Vec<String> = (0..10)
            .map(|i| match i {
                0 => String::new(),
                _ => format!("run-{i}"),
            })
            .collect();

        let mut rng = Rng(0x9E37_79B9_7F4A_7C15);
        for _ in 0..20_000 {
            let row_count = rng.gen_range(24);
            let mut rows = Vec::with_capacity(row_count);
            for _ in 0..row_count {
                let id_idx = rng.gen_range(id_pool.len());
                let is_user = rng.gen_range(10) < 4;
                let steer = is_user && rng.gen_range(5) == 0;
                let run_id = match rng.gen_range(6) {
                    0 => None,
                    1 => Some(run_pool[0].as_str()),
                    _ => Some(run_pool[rng.gen_range(run_pool.len())].as_str()),
                };
                rows.push(TranscriptRow {
                    id: id_pool[id_idx].as_str(),
                    is_user,
                    steer,
                    run_id,
                });
            }

            let mut active = BTreeMap::new();
            let active_count = rng.gen_range(6);
            for _ in 0..active_count {
                let turn_idx = rng.gen_range(id_pool.len() + 2);
                let run_idx = rng.gen_range(run_pool.len() + 2);
                let turn_key = id_pool
                    .get(turn_idx)
                    .cloned()
                    .unwrap_or_else(|| format!("unknown-turn-{turn_idx}"));
                let run_key = run_pool
                    .get(run_idx)
                    .cloned()
                    .unwrap_or_else(|| format!("unknown-run-{run_idx}"));
                active.insert(turn_key, run_key);
            }

            let pending = match rng.gen_range(5) {
                0 => None,
                1 => Some(""),
                2 => Some("unknown-pending"),
                _ => Some(run_pool[rng.gen_range(run_pool.len())].as_str()),
            };

            let actual_proj = project_transcript(&rows, &active, pending, || false).unwrap();
            let expected_proj =
                oracle_project_transcript(&rows, &active, pending, || false).unwrap();
            assert_projection_eq(&actual_proj, &expected_proj);

            let actual_wo = without_last_answer(&rows, || false).unwrap();
            let expected_wo = oracle_without_last_answer(&rows, || false).unwrap();
            assert_eq!(actual_wo, expected_wo);
        }
    }

    #[test]
    #[ignore = "host timing probe: verifies dense flat-vector projection throughput vs HashMap oracle"]
    fn data_plan_timing_probe() {
        let turn_ids: Vec<String> = (0..1200).map(|i| format!("turn-{i:04}")).collect();
        let msg_ids: Vec<String> = (0..4800).map(|i| format!("msg-{i:04}")).collect();
        let run_ids: Vec<String> = (0..8).map(|i| format!("run-{i}")).collect();
        let mut rows = Vec::with_capacity(6000);
        for t in 0..1200 {
            rows.push(TranscriptRow {
                id: turn_ids[t].as_str(),
                is_user: true,
                steer: t % 9 == 0,
                run_id: None,
            });
            for k in 0..4 {
                rows.push(TranscriptRow {
                    id: msg_ids[t * 4 + k].as_str(),
                    is_user: false,
                    steer: false,
                    run_id: Some(run_ids[(t + k / 2) % run_ids.len()].as_str()),
                });
            }
        }
        let mut active = BTreeMap::new();
        for t in (0..1200).step_by(3) {
            active.insert(turn_ids[t].clone(), run_ids[t % run_ids.len()].clone());
        }

        let rounds = 40;
        let dense_start = Instant::now();
        let mut checksum = 0usize;
        for _ in 0..rounds {
            let p = project_transcript(&rows, &active, Some("run-pending"), || false).unwrap();
            let w = without_last_answer(&rows, || false).unwrap();
            checksum ^= p.visible_indices.len() ^ w.len() ^ p.chosen.len();
        }
        let dense_elapsed = dense_start.elapsed();

        let oracle_start = Instant::now();
        let mut oracle_checksum = 0usize;
        for _ in 0..rounds {
            let p =
                oracle_project_transcript(&rows, &active, Some("run-pending"), || false).unwrap();
            let w = oracle_without_last_answer(&rows, || false).unwrap();
            oracle_checksum ^= p.visible_indices.len() ^ w.len() ^ p.chosen.len();
        }
        let oracle_elapsed = oracle_start.elapsed();
        assert_eq!(checksum, oracle_checksum);
        println!(
            "data_plan_timing_probe: {}x{} rows -> dense={:?}, oracle={:?}, speedup={:.2}x",
            rounds,
            rows.len(),
            dense_elapsed,
            oracle_elapsed,
            oracle_elapsed.as_secs_f64() / dense_elapsed.as_secs_f64().max(1e-9)
        );
    }

    fn take_u32_buffer(buf: SearchBuffer) -> Vec<u32> {
        if buf.len == 0 || buf.data.is_null() {
            return Vec::new();
        }
        assert_eq!(buf.len % 4, 0);
        let slice = unsafe { slice::from_raw_parts(buf.data, buf.len) };
        let out = slice
            .chunks_exact(4)
            .map(|c| u32::from_le_bytes(c.try_into().unwrap()))
            .collect();
        unsafe { crate::sx_search_free(buf.data, buf.len) };
        out
    }

    #[test]
    fn u16_cabi_matches_dense_planner_and_handles_surrogates() {
        let ids = ["", "u-\u{1f600}", "a1", "a2", "u-\u{1f600}", "u2", "a3"];
        let runs = [
            None,
            None,
            Some(""),
            Some("run-\u{1f680}"),
            None,
            None,
            Some("r2"),
        ];
        let is_user = [false, true, false, false, true, true, false];
        let steer = [false, false, false, false, true, false, false];
        let active_kv = [("u-\u{1f600}", "fresh-\u{1f9ea}"), ("u2", "gone")];
        let pending = Some("fresh-\u{1f9ea}");

        let mut pool: Vec<u16> = Vec::new();
        let mut msg_spans = Vec::new();
        let mut msg_spans_wo = Vec::new();
        let mut msg_flags = Vec::new();
        let mut push_str = |s: &str| -> (u32, u32) {
            let off = pool.len() as u32;
            pool.extend(s.encode_utf16());
            (off, (pool.len() as u32) - off)
        };
        for i in 0..ids.len() {
            let (id_off, id_len) = push_str(ids[i]);
            let (run_off, run_len) = push_str(runs[i].unwrap_or(""));
            msg_spans.extend_from_slice(&[id_off, id_len, run_off, run_len]);
            msg_spans_wo.extend_from_slice(&[id_off, id_len]);
            msg_flags.push(u8::from(is_user[i]) | if steer[i] { 2 } else { 0 });
        }
        let mut active_spans = Vec::new();
        for &(k, v) in &active_kv {
            let (k_off, k_len) = push_str(k);
            let (v_off, v_len) = push_str(v);
            active_spans.extend_from_slice(&[k_off, k_len, v_off, v_len]);
        }
        let (p_off, p_len) = push_str(pending.unwrap());

        let mut out_active = SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        };
        let status = unsafe {
            sx_data_transcript_active(
                pool.as_ptr(),
                pool.len(),
                msg_spans.as_ptr(),
                msg_flags.as_ptr(),
                ids.len(),
                active_spans.as_ptr(),
                active_kv.len(),
                true,
                p_off as usize,
                p_len as usize,
                &mut out_active,
            )
        };
        assert_eq!(status, STATUS_OK);
        let active_words = take_u32_buffer(out_active);
        // Orphan a0 (0), user u-😀 (1), steer u-😀 (4), u2 (5), a3 (6) -> a1 & a2 hidden for pending
        assert_eq!(active_words, vec![0, 1, 4, 5, 6]);

        let mut out_chosen = SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        };
        let status = unsafe {
            sx_data_transcript_chosen_runs(
                pool.as_ptr(),
                pool.len(),
                msg_spans.as_ptr(),
                msg_flags.as_ptr(),
                ids.len(),
                active_spans.as_ptr(),
                active_kv.len(),
                true,
                p_off as usize,
                p_len as usize,
                &mut out_chosen,
            )
        };
        assert_eq!(status, STATUS_OK);
        let chosen = take_u32_buffer(out_chosen);
        // turn u-😀 (msg idx 1) -> pending (kind=2), turn u2 (msg idx 5) -> a3.runId (kind=0, idx=6)
        assert_eq!(chosen, vec![1, 2, 0, 5, 0, 6]);

        let mut out_wo = SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        };
        let status = unsafe {
            sx_data_transcript_without_last(
                pool.as_ptr(),
                pool.len(),
                msg_spans_wo.as_ptr(),
                msg_flags.as_ptr(),
                ids.len(),
                &mut out_wo,
            )
        };
        assert_eq!(status, STATUS_OK);
        let wo_words = take_u32_buffer(out_wo);
        // Last non-steer user is u2 (idx 5), so a3 (idx 6) is dropped, others kept.
        assert_eq!(wo_words, vec![0, 1, 2, 3, 4, 5]);
    }
}
