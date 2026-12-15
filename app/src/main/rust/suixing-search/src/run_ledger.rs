//! Bounded run-local repetition and progress state. Only tool tokens and SHA-256 bytes enter.
use crate::sha256::Sha256;
use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR};
use serde_json::Value;
use std::cmp::Ordering;
use std::collections::{BTreeSet, HashMap, VecDeque};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::slice;
use std::sync::{Mutex, OnceLock};

const STATUS_COMPATIBILITY: i32 = 4;

const NONE_SLOT: u32 = u32::MAX;

#[derive(Clone, Copy)]
struct Entry {
    step: i32,
    tool: u64,
    ok: bool,
    #[allow(dead_code)]
    args: [u8; 32],
    #[allow(dead_code)]
    result: [u8; 32],
    #[allow(dead_code)]
    at: i64,
}
type Key = (u64, [u8; 32]);
struct RepeatedNode {
    key: Key,
    result: [u8; 32],
    count: i32,
    notified: i32,
    prev: u32,
    next: u32,
}
#[derive(Clone, Copy)]
struct Reminder {
    tool: u64,
    level: i32,
    count: i32,
}
struct Ledger {
    limit: usize,
    threshold: i32,
    entries: VecDeque<Entry>,
    nodes: Vec<RepeatedNode>,
    node_index: HashMap<Key, u32>,
    head: u32,
    tail: u32,
    polls: HashMap<u64, [u8; 32]>,
    poll_order: VecDeque<u64>,
    reminders: VecDeque<Reminder>,
    sequence: u128,
    total: i32,
    failed: i32,
}
impl Ledger {
    fn new(threshold: i32, limit: usize) -> Self {
        Self {
            limit,
            threshold,
            entries: VecDeque::new(),
            nodes: Vec::new(),
            node_index: HashMap::new(),
            head: NONE_SLOT,
            tail: NONE_SLOT,
            polls: HashMap::new(),
            poll_order: VecDeque::new(),
            reminders: VecDeque::new(),
            sequence: 0,
            total: 0,
            failed: 0,
        }
    }
    #[inline]
    fn detach(&mut self, slot: u32) {
        let (prev, next) = {
            let node = &self.nodes[slot as usize];
            (node.prev, node.next)
        };
        if prev != NONE_SLOT {
            self.nodes[prev as usize].next = next;
        } else {
            self.head = next;
        }
        if next != NONE_SLOT {
            self.nodes[next as usize].prev = prev;
        } else {
            self.tail = prev;
        }
        let node = &mut self.nodes[slot as usize];
        node.prev = NONE_SLOT;
        node.next = NONE_SLOT;
    }
    #[inline]
    fn push_tail(&mut self, slot: u32) {
        let tail = self.tail;
        let node = &mut self.nodes[slot as usize];
        node.prev = tail;
        node.next = NONE_SLOT;
        if tail != NONE_SLOT {
            self.nodes[tail as usize].next = slot;
        } else {
            self.head = slot;
        }
        self.tail = slot;
    }
    fn progress(&mut self) {
        for node in &mut self.nodes {
            node.count = 0;
            node.notified = 0;
        }
        self.reminders.clear();
    }
    fn record(&mut self, entry: Entry, polling: bool) -> Result<(), i32> {
        // Reserve a never-reused order before changing state. Counters intentionally wrap as JVM Int.
        let sequence = self.sequence.checked_add(1).ok_or(STATUS_REQUEST_ERROR)?;
        self.entries.push_back(entry);
        while self.entries.len() > self.limit {
            self.entries.pop_front();
        }
        self.total = self.total.wrapping_add(1);
        if !entry.ok {
            self.failed = self.failed.wrapping_add(1);
        }
        if polling {
            let previous = self.polls.insert(entry.tool, entry.result);
            if previous.is_none() {
                self.poll_order.push_back(entry.tool);
            }
            if previous.is_some_and(|previous| previous != entry.result) {
                self.progress();
            }
            while self.polls.len() > self.limit {
                if let Some(tool) = self.poll_order.pop_front() {
                    self.polls.remove(&tool);
                }
            }
            return Ok(());
        }
        self.sequence = sequence;
        if self.limit == 0 {
            self.progress();
            return Ok(());
        }
        let key = (entry.tool, entry.args);
        let slot = if let Some(&slot) = self.node_index.get(&key) {
            let same_result = self.nodes[slot as usize].result == entry.result;
            if !same_result {
                self.progress();
            }
            if slot != self.tail {
                self.detach(slot);
                self.push_tail(slot);
            }
            let node = &mut self.nodes[slot as usize];
            if same_result {
                node.count = node.count.wrapping_add(1);
            } else {
                node.result = entry.result;
                node.count = 1;
                node.notified = 0;
            }
            slot
        } else {
            self.progress();
            if self.nodes.len() < self.limit {
                let slot = self.nodes.len() as u32;
                self.nodes.push(RepeatedNode {
                    key,
                    result: entry.result,
                    count: 1,
                    notified: 0,
                    prev: NONE_SLOT,
                    next: NONE_SLOT,
                });
                self.push_tail(slot);
                self.node_index.insert(key, slot);
                slot
            } else {
                let slot = self.head;
                let old_key = self.nodes[slot as usize].key;
                self.node_index.remove(&old_key);
                self.detach(slot);
                self.nodes[slot as usize] = RepeatedNode {
                    key,
                    result: entry.result,
                    count: 1,
                    notified: 0,
                    prev: NONE_SLOT,
                    next: NONE_SLOT,
                };
                self.push_tail(slot);
                self.node_index.insert(key, slot);
                slot
            }
        };
        let node = &mut self.nodes[slot as usize];
        let level = if i64::from(node.count) >= i64::from(self.threshold) * 2 {
            2
        } else if node.count >= self.threshold {
            1
        } else {
            0
        };
        if level > node.notified {
            node.notified = level;
            self.reminders.push_back(Reminder {
                tool: entry.tool,
                level,
                count: node.count,
            });
            while self.reminders.len() > 2 {
                self.reminders.pop_front();
            }
        }
        Ok(())
    }
    fn retained(&self) -> BTreeSet<u64> {
        let mut retained = BTreeSet::new();
        for entry in &self.entries {
            retained.insert(entry.tool);
        }
        for node in &self.nodes {
            retained.insert(node.key.0);
        }
        for &tool in self.polls.keys() {
            retained.insert(tool);
        }
        for reminder in &self.reminders {
            retained.insert(reminder.tool);
        }
        retained
    }
}

/// Progress and repetition state for one agent run.
pub struct RunLedger(Ledger);

impl RunLedger {
    pub fn new(max_rounds: u32) -> Self {
        let threshold = if max_rounds == 0 {
            5
        } else {
            (max_rounds / 10).max(3) as i32
        };
        Self(Ledger::new(threshold, 96))
    }

    pub fn record(
        &mut self,
        tool: u64,
        args: [u8; 32],
        result: [u8; 32],
        ok: bool,
        polling: bool,
    ) -> Result<(), i32> {
        self.0.record(
            Entry {
                step: self.0.total.wrapping_add(1),
                tool,
                ok,
                args,
                result,
                at: 0,
            },
            polling,
        )
    }

    pub fn warning(&mut self) -> Option<(u64, i32, i32)> {
        self.0
            .reminders
            .pop_front()
            .map(|value| (value.tool, value.level, value.count))
    }

    pub fn totals(&self) -> (i32, i32) {
        (self.0.total, self.0.failed)
    }

    pub fn recent(&self) -> impl Iterator<Item = (i32, u64, bool)> + '_ {
        self.0
            .entries
            .iter()
            .skip(self.0.entries.len().saturating_sub(4))
            .map(|entry| (entry.step, entry.tool, entry.ok))
    }

    pub fn retained_tools(&self) -> BTreeSet<u64> {
        self.0.retained()
    }
}

#[derive(Default)]
struct LedgerRegistry {
    last_id: u64,
    entries: HashMap<u64, Ledger>,
}

static LEDGERS: OnceLock<Mutex<LedgerRegistry>> = OnceLock::new();

fn ledgers() -> &'static Mutex<LedgerRegistry> {
    LEDGERS.get_or_init(|| Mutex::new(LedgerRegistry::default()))
}

#[unsafe(no_mangle)]
pub extern "C" fn sx_run_ledger_create(max_rounds: i32, capacity: i32) -> u64 {
    catch_unwind(|| {
        let threshold = if max_rounds <= 0 {
            5
        } else {
            (max_rounds / 10).max(3)
        };
        let limit = capacity.max(1) as usize;
        let mut registry = ledgers()
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let Some(id) = registry
            .last_id
            .checked_add(1)
            .filter(|id| *id <= i64::MAX as u64)
        else {
            return 0;
        };
        registry.last_id = id;
        registry.entries.insert(id, Ledger::new(threshold, limit));
        id
    })
    .unwrap_or(0)
}

#[unsafe(no_mangle)]
pub extern "C" fn sx_run_ledger_release(id: u64) {
    let _ = catch_unwind(|| {
        if id == 0 || id > i64::MAX as u64 {
            return;
        }
        ledgers()
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .entries
            .remove(&id);
    });
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_run_ledger_record(
    id: u64,
    step: i32,
    tool_id: u64,
    polling: u8,
    args_hash: *const u8,
    result_hash: *const u8,
    ok: u8,
    at_ms: i64,
) -> i32 {
    if id == 0 || id > i64::MAX as u64 || args_hash.is_null() || result_hash.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let mut args = [0u8; 32];
        let mut result = [0u8; 32];
        unsafe {
            std::ptr::copy_nonoverlapping(args_hash, args.as_mut_ptr(), args.len());
            std::ptr::copy_nonoverlapping(result_hash, result.as_mut_ptr(), result.len());
        }
        let mut registry = ledgers()
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let ledger = registry.entries.get_mut(&id).ok_or(STATUS_REQUEST_ERROR)?;
        ledger.record(
            Entry {
                step,
                tool: tool_id,
                ok: ok != 0,
                args,
                result,
                at: at_ms,
            },
            polling != 0,
        )?;
        Ok(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_run_ledger_pop_warning(
    id: u64,
    out_has: *mut i32,
    out_reminder: *mut i64,
) -> i32 {
    if id == 0 || id > i64::MAX as u64 || out_has.is_null() || out_reminder.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let mut registry = ledgers()
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let ledger = registry.entries.get_mut(&id).ok_or(STATUS_REQUEST_ERROR)?;
        if let Some(rem) = ledger.reminders.pop_front() {
            unsafe {
                out_has.write(1);
                out_reminder.add(0).write(rem.tool as i64);
                out_reminder.add(1).write(rem.level as i64);
                out_reminder.add(2).write(rem.count as i64);
            }
        } else {
            unsafe { out_has.write(0) };
        }
        Ok(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_run_ledger_summary(
    id: u64,
    out_totals: *mut i32,
    out_recent: *mut i64,
) -> i32 {
    if id == 0 || id > i64::MAX as u64 || out_totals.is_null() || out_recent.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let registry = ledgers()
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let ledger = registry.entries.get(&id).ok_or(STATUS_REQUEST_ERROR)?;
        let recent_start = ledger.entries.len().saturating_sub(4);
        let recent_count = ledger.entries.len() - recent_start;
        unsafe {
            out_totals.add(0).write(ledger.total);
            out_totals.add(1).write(ledger.failed);
            out_totals.add(2).write(recent_count as i32);
        }
        for (idx, entry) in ledger.entries.iter().skip(recent_start).enumerate() {
            let base = idx * 3;
            unsafe {
                out_recent.add(base).write(entry.step as i64);
                out_recent.add(base + 1).write(entry.tool as i64);
                out_recent.add(base + 2).write(if entry.ok { 1 } else { 0 });
            }
        }
        Ok(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[inline]
fn is_job_list_space_u16(c: u16) -> bool {
    matches!(c, 0x20 | 0x09 | 0x0a | 0x0d | 0x0b | 0x0c)
}

#[inline]
fn is_word_char_u16(c: u16) -> bool {
    matches!(c, 0x41..=0x5a | 0x61..=0x7a | 0x30..=0x39 | 0x5f)
}

#[inline]
fn starts_with_ascii_u16(hay: &[u16], at: usize, needle: &[u8]) -> bool {
    let Some(slice) = hay.get(at..at + needle.len()) else {
        return false;
    };
    slice
        .iter()
        .zip(needle)
        .all(|(&unit, &byte)| unit == u16::from(byte))
}

fn find_job_list_strip_spans(units: &[u16]) -> Vec<(usize, usize)> {
    let n = units.len();
    let mut spans = Vec::new();
    let mut line_start = 0usize;
    while line_start < n {
        if line_start + 2 < n
            && units[line_start] == u16::from(b'-')
            && units[line_start + 1] == u16::from(b' ')
        {
            let mut p = line_start + 2;
            while p < n && !is_job_list_space_u16(units[p]) {
                p += 1;
            }
            if p > line_start + 2 && p < n && units[p] == u16::from(b' ') {
                let tag_end = if starts_with_ascii_u16(units, p + 1, b"[running]") {
                    Some(p + 10)
                } else if starts_with_ascii_u16(units, p + 1, b"[done]") {
                    Some(p + 7)
                } else if starts_with_ascii_u16(units, p + 1, b"[failed]") {
                    Some(p + 9)
                } else {
                    None
                };
                if let Some(tag_end) = tag_end
                    && tag_end < n
                    && units[tag_end] == u16::from(b' ')
                {
                    let mut d = tag_end + 1;
                    while d < n && matches!(units[d], 0x30..=0x39) {
                        d += 1;
                    }
                    if d > tag_end + 1
                        && d + 2 < n
                        && units[d] == u16::from(b'.')
                        && matches!(units[d + 1], 0x30..=0x39)
                        && units[d + 2] == u16::from(b's')
                    {
                        let end = d + 3;
                        if end == n || !is_word_char_u16(units[end]) {
                            spans.push((tag_end, end));
                        }
                    }
                }
            }
        }
        let mut i = line_start;
        while i < n && units[i] != u16::from(b'\n') && units[i] != u16::from(b'\r') {
            i += 1;
        }
        if i >= n {
            break;
        }
        line_start = if units[i] == u16::from(b'\r') && i + 1 < n && units[i + 1] == u16::from(b'\n')
        {
            i + 2
        } else {
            i + 1
        };
    }
    spans
}

fn hash_u16_utf8_strict(hasher: &mut Sha256, units: &[u16]) -> Result<(), i32> {
    let mut buf = [0u8; 512];
    let mut buf_len = 0usize;
    let mut i = 0usize;
    let n = units.len();
    while i < n {
        let unit = units[i];
        if unit < 0x80 {
            let start = i;
            i += 1;
            let max_run = (512 - buf_len).min(n - start);
            let limit = start + max_run;
            while i < limit && units[i] < 0x80 {
                i += 1;
            }
            for &u in &units[start..i] {
                buf[buf_len] = u as u8;
                buf_len += 1;
            }
            if buf_len >= 480 {
                hasher.update(&buf[..buf_len]);
                buf_len = 0;
            }
            continue;
        }
        if buf_len > 508 {
            hasher.update(&buf[..buf_len]);
            buf_len = 0;
        }
        let cp = if (0xd800..=0xdbff).contains(&unit) {
            if i + 1 < n && (0xdc00..=0xdfff).contains(&units[i + 1]) {
                let high = u32::from(unit) - 0xd800;
                let low = u32::from(units[i + 1]) - 0xdc00;
                i += 2;
                0x10000 + ((high << 10) | low)
            } else {
                return Err(STATUS_COMPATIBILITY);
            }
        } else if (0xdc00..=0xdfff).contains(&unit) {
            return Err(STATUS_COMPATIBILITY);
        } else {
            i += 1;
            u32::from(unit)
        };
        let ch = char::from_u32(cp).ok_or(STATUS_COMPATIBILITY)?;
        let encoded = ch.encode_utf8(&mut buf[buf_len..buf_len + 4]);
        buf_len += encoded.len();
    }
    if buf_len > 0 {
        hasher.update(&buf[..buf_len]);
    }
    Ok(())
}

fn hash_string_header(hasher: &mut Sha256, utf16_len: usize) {
    let mut hdr = [0u8; 24];
    let mut pos = hdr.len() - 1;
    hdr[pos] = b':';
    let mut rem = utf16_len;
    if rem == 0 {
        pos -= 1;
        hdr[pos] = b'0';
    } else {
        while rem > 0 {
            pos -= 1;
            hdr[pos] = b'0' + (rem % 10) as u8;
            rem /= 10;
        }
    }
    pos -= 1;
    hdr[pos] = b's';
    hasher.update(&hdr[pos..]);
}

fn compute_result_digest(
    ok: bool,
    strip_job_list: bool,
    output: &[u16],
    image: Option<&[u16]>,
) -> Result<[u8; 32], i32> {
    let mut hasher = Sha256::new();
    hasher.update(if ok { b"ok:" } else { b"failed:" });
    if strip_job_list {
        let spans = find_job_list_strip_spans(output);
        if spans.is_empty() {
            hash_string_header(&mut hasher, output.len());
            hash_u16_utf8_strict(&mut hasher, output)?;
        } else {
            let removed: usize = spans.iter().map(|(s, e)| e - s).sum();
            hash_string_header(&mut hasher, output.len() - removed);
            let mut cursor = 0usize;
            for (start, end) in spans {
                hash_u16_utf8_strict(&mut hasher, &output[cursor..start])?;
                cursor = end;
            }
            hash_u16_utf8_strict(&mut hasher, &output[cursor..])?;
        }
    } else {
        hash_string_header(&mut hasher, output.len());
        hash_u16_utf8_strict(&mut hasher, output)?;
    }
    if let Some(img) = image {
        hash_string_header(&mut hasher, img.len());
        hash_u16_utf8_strict(&mut hasher, img)?;
    }
    Ok(hasher.finalize())
}

const MAX_ARGS_JSON_UNITS: usize = 4 * 1024 * 1024;
const MAX_DECIMAL_EXP: i64 = 1_000_000;

#[inline]
fn is_non_semantic_root_arg(key: &str) -> bool {
    matches!(
        key,
        "timeout" | "timeout_ms" | "timeout_seconds" | "deadline_ms" | "wait_ms"
    )
}

fn cmp_str_utf16(a: &str, b: &str) -> Ordering {
    let ab = a.as_bytes();
    let bb = b.as_bytes();
    let min_len = ab.len().min(bb.len());
    let mut i = 0usize;
    while i < min_len && ab[i] < 0x80 && bb[i] < 0x80 {
        match ab[i].cmp(&bb[i]) {
            Ordering::Equal => i += 1,
            non_eq => return non_eq,
        }
    }
    if i == min_len && ab.get(i).is_none_or(|&c| c < 0x80) && bb.get(i).is_none_or(|&c| c < 0x80) {
        return ab.len().cmp(&bb.len());
    }
    a[i..].encode_utf16().cmp(b[i..].encode_utf16())
}

#[inline]
fn utf16_len_of_str(s: &str) -> usize {
    if s.is_ascii() {
        s.len()
    } else {
        s.chars().map(char::len_utf16).sum()
    }
}

fn hash_utf8_str_with_u16_header(hasher: &mut Sha256, s: &str) {
    hash_string_header(hasher, utf16_len_of_str(s));
    hasher.update(s.as_bytes());
}

/// Format a JSON number token identically to Java `BigDecimal(raw).stripTrailingZeros().toString()`.
fn format_big_decimal_stripped(raw: &str, out: &mut Vec<u8>) -> Result<(), i32> {
    out.clear();
    let bytes = raw.as_bytes();
    if bytes.is_empty() {
        return Err(STATUS_COMPATIBILITY);
    }
    let mut idx = 0usize;
    let neg = if bytes[idx] == b'-' {
        idx += 1;
        true
    } else if bytes[idx] == b'+' {
        idx += 1;
        false
    } else {
        false
    };
    if idx >= bytes.len() {
        return Err(STATUS_COMPATIBILITY);
    }

    let exp_pos = bytes[idx..]
        .iter()
        .position(|&b| b == b'e' || b == b'E')
        .map(|p| idx + p);
    let mantissa = &bytes[idx..exp_pos.unwrap_or(bytes.len())];
    let exp: i64 = if let Some(ep) = exp_pos {
        let exp_str = std::str::from_utf8(&bytes[ep + 1..]).map_err(|_| STATUS_COMPATIBILITY)?;
        if exp_str.is_empty() {
            return Err(STATUS_COMPATIBILITY);
        }
        exp_str.parse::<i64>().map_err(|_| STATUS_COMPATIBILITY)?
    } else {
        0
    };
    if !(-MAX_DECIMAL_EXP..=MAX_DECIMAL_EXP).contains(&exp) {
        return Err(STATUS_COMPATIBILITY);
    }

    let mut sig: Vec<u8> = Vec::with_capacity(mantissa.len());
    let mut saw_dot = false;
    let mut saw_digit = false;
    let mut frac_len: i64 = 0;
    for &b in mantissa {
        if b == b'.' {
            if saw_dot {
                return Err(STATUS_COMPATIBILITY);
            }
            saw_dot = true;
            continue;
        }
        if !b.is_ascii_digit() {
            return Err(STATUS_COMPATIBILITY);
        }
        saw_digit = true;
        if saw_dot {
            frac_len += 1;
        }
        if !(sig.is_empty() && b == b'0') {
            sig.push(b);
        }
    }
    if !saw_digit {
        return Err(STATUS_COMPATIBILITY);
    }
    if sig.is_empty() {
        // Java 8+ `new BigDecimal("-0.00").stripTrailingZeros().toString()` is `"0"`.
        out.push(b'0');
        return Ok(());
    }

    let mut tz = 0usize;
    while tz < sig.len() && sig[sig.len() - 1 - tz] == b'0' {
        tz += 1;
    }
    sig.truncate(sig.len() - tz);

    let scale = frac_len
        .checked_sub(exp)
        .and_then(|s| s.checked_sub(tz as i64))
        .ok_or(STATUS_COMPATIBILITY)?;
    if !(-MAX_DECIMAL_EXP..=MAX_DECIMAL_EXP).contains(&scale) {
        return Err(STATUS_COMPATIBILITY);
    }
    let prec = sig.len() as i64;
    let adjusted = (-scale)
        .checked_add(prec - 1)
        .ok_or(STATUS_COMPATIBILITY)?;

    if neg {
        out.push(b'-');
    }
    if scale >= 0 && adjusted >= -6 {
        let pad = scale - prec;
        if scale == 0 {
            out.extend_from_slice(&sig);
        } else if pad >= 0 {
            out.extend_from_slice(b"0.");
            out.resize(out.len() + pad as usize, b'0');
            out.extend_from_slice(&sig);
        } else {
            let split = (prec - scale) as usize;
            out.extend_from_slice(&sig[..split]);
            out.push(b'.');
            out.extend_from_slice(&sig[split..]);
        }
    } else {
        out.push(sig[0]);
        if sig.len() > 1 {
            out.push(b'.');
            out.extend_from_slice(&sig[1..]);
        }
        if adjusted != 0 {
            out.push(b'E');
            if adjusted < 0 {
                out.push(b'-');
            } else {
                out.push(b'+');
            }
            use std::io::Write as _;
            let _ = write!(out, "{}", adjusted.unsigned_abs());
        }
    }
    Ok(())
}

fn hash_canonical_json_value(
    hasher: &mut Sha256,
    value: &Value,
    root: bool,
    num_buf: &mut Vec<u8>,
) -> Result<(), i32> {
    match value {
        Value::Object(map) => {
            hasher.update(b"{");
            let mut entries: Vec<(&str, &Value)> = Vec::with_capacity(map.len());
            for (k, v) in map {
                if root && is_non_semantic_root_arg(k) {
                    continue;
                }
                entries.push((k.as_str(), v));
            }
            entries.sort_by(|(ka, _), (kb, _)| cmp_str_utf16(ka, kb));
            for (k, v) in entries {
                hash_utf8_str_with_u16_header(hasher, k);
                hash_canonical_json_value(hasher, v, false, num_buf)?;
            }
            hasher.update(b"}");
        }
        Value::Array(items) => {
            hasher.update(b"[");
            for item in items {
                hash_canonical_json_value(hasher, item, false, num_buf)?;
            }
            hasher.update(b"]");
        }
        Value::String(s) => {
            hash_utf8_str_with_u16_header(hasher, s);
        }
        Value::Null => {
            hasher.update(b"ps4:null");
        }
        Value::Bool(b) => {
            hasher.update(if *b { b"ps4:true" } else { b"ps5:false" });
        }
        Value::Number(n) => {
            format_big_decimal_stripped(n.as_str(), num_buf)?;
            hasher.update(b"p");
            hash_string_header(hasher, num_buf.len());
            hasher.update(num_buf);
        }
    }
    Ok(())
}

fn compute_args_digest_u16(units: &[u16]) -> Result<[u8; 32], i32> {
    if units.len() > MAX_ARGS_JSON_UNITS {
        return Err(STATUS_COMPATIBILITY);
    }
    let raw = String::from_utf16(units).map_err(|_| STATUS_COMPATIBILITY)?;
    let root = serde_json::from_str::<Value>(&raw).map_err(|_| STATUS_COMPATIBILITY)?;
    let Value::Object(ref map) = root else {
        return Err(STATUS_COMPATIBILITY);
    };
    if map.is_empty() {
        return Ok(crate::sha256::hash_bytes(b"{}"));
    }
    let mut hasher = Sha256::new();
    let mut num_buf = Vec::with_capacity(32);
    hash_canonical_json_value(&mut hasher, &root, true, &mut num_buf)?;
    Ok(hasher.finalize())
}

/// Compute the canonical RunLedger `argsDigest` SHA-256 directly from a raw JSON object UTF-16 slice.
/// Returns `STATUS_COMPATIBILITY (4)` on invalid JSON, non-objects, unpaired surrogates, or extreme
/// exponents so Kotlin's fallback remains authoritative.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_run_ledger_args_digest(
    raw_json: *const u16,
    raw_len: usize,
    out_digest: *mut u8,
) -> i32 {
    if out_digest.is_null() || (raw_len != 0 && raw_json.is_null()) {
        return STATUS_REQUEST_ERROR;
    }
    if raw_len > MAX_ARGS_JSON_UNITS {
        return STATUS_COMPATIBILITY;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let slice = if raw_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(raw_json, raw_len) }
        };
        let digest = compute_args_digest_u16(slice)?;
        unsafe {
            std::ptr::copy_nonoverlapping(digest.as_ptr(), out_digest, 32);
        }
        Ok(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

/// Compute the canonical RunLedger result SHA-256 digest directly from UTF-16 slices.
/// Returns `STATUS_COMPATIBILITY (4)` on unpaired surrogates so Kotlin's `OutputStreamWriter`
/// replacement behavior remains authoritative.
///
/// # Safety
/// Non-empty `output` and `image` pointers must remain readable for their lengths; `out_digest`
/// must be writable for 32 bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_run_ledger_result_digest(
    ok: u8,
    strip_job_list: u8,
    output: *const u16,
    output_len: usize,
    has_image: u8,
    image: *const u16,
    image_len: usize,
    out_digest: *mut u8,
) -> i32 {
    if out_digest.is_null()
        || (output_len != 0 && output.is_null())
        || (has_image != 0 && image_len != 0 && image.is_null())
    {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let output_slice = if output_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(output, output_len) }
        };
        let image_slice = if has_image == 0 {
            None
        } else if image_len == 0 {
            Some(&[][..])
        } else {
            Some(unsafe { slice::from_raw_parts(image, image_len) })
        };
        let digest = compute_result_digest(ok != 0, strip_job_list != 0, output_slice, image_slice)?;
        unsafe {
            std::ptr::copy_nonoverlapping(digest.as_ptr(), out_digest, 32);
        }
        Ok(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn digest_records_keep_summary_and_repeat_state_across_results() {
        let id = sx_run_ledger_create(20, 96);
        assert!(id > 0);
        let args = [1u8; 32];
        let same_result = [2u8; 32];
        let record = |step, tool, polling, result: &[u8; 32], ok| {
            let status = unsafe {
                sx_run_ledger_record(
                    id,
                    step,
                    tool,
                    polling,
                    args.as_ptr(),
                    result.as_ptr(),
                    ok,
                    i64::from(step),
                )
            };
            assert_eq!(status, STATUS_OK);
        };
        let pop_warning = || {
            let mut has = 0;
            let mut warning = [0; 3];
            let status = unsafe { sx_run_ledger_pop_warning(id, &mut has, warning.as_mut_ptr()) };
            assert_eq!(status, STATUS_OK);
            (has != 0).then_some(warning)
        };
        for step in 1..=6 {
            record(step, 1, 0, &same_result, 1);
            let expected = match step {
                3 => Some([1, 1, 3]),
                6 => Some([1, 2, 6]),
                _ => None,
            };
            assert_eq!(pop_warning(), expected);
        }

        record(7, 2, 1, &same_result, 1);
        record(8, 2, 1, &[3u8; 32], 0);
        record(9, 1, 0, &same_result, 1);
        record(10, 1, 0, &same_result, 1);
        assert_eq!(pop_warning(), None);
        record(11, 1, 0, &same_result, 1);
        assert_eq!(pop_warning(), Some([1, 1, 3]));

        let mut totals = [0i32; 3];
        let mut recent = [0i64; 12];
        assert_eq!(
            unsafe { sx_run_ledger_summary(id, totals.as_mut_ptr(), recent.as_mut_ptr()) },
            STATUS_OK
        );
        assert_eq!(totals, [11, 1, 4]);
        assert_eq!(recent, [8, 2, 0, 9, 1, 1, 10, 1, 1, 11, 1, 1]);
        sx_run_ledger_release(id);
    }

    #[test]
    fn intrusive_lru_matches_btree_reference_on_bounded_evictions() {
        use std::collections::BTreeMap;

        struct RefLedger {
            limit: usize,
            threshold: i32,
            entries: VecDeque<Entry>,
            repeated: HashMap<Key, (i32, i32, [u8; 32], u128)>,
            order: BTreeMap<u128, Key>,
            polls: HashMap<u64, [u8; 32]>,
            poll_order: VecDeque<u64>,
            reminders: VecDeque<(u64, i32, i32)>,
            sequence: u128,
        }
        impl RefLedger {
            fn progress(&mut self) {
                for v in self.repeated.values_mut() {
                    v.0 = 0;
                    v.1 = 0;
                }
                self.reminders.clear();
            }
            fn record(&mut self, entry: Entry, polling: bool) {
                self.sequence += 1;
                let seq = self.sequence;
                self.entries.push_back(entry);
                while self.entries.len() > self.limit {
                    self.entries.pop_front();
                }
                if polling {
                    let prev = self.polls.insert(entry.tool, entry.result);
                    if prev.is_none() {
                        self.poll_order.push_back(entry.tool);
                    }
                    if prev.is_some_and(|p| p != entry.result) {
                        self.progress();
                    }
                    while self.polls.len() > self.limit {
                        if let Some(t) = self.poll_order.pop_front() {
                            self.polls.remove(&t);
                        }
                    }
                    return;
                }
                let key = (entry.tool, entry.args);
                let prev = self.repeated.remove(&key);
                if let Some(ref p) = prev {
                    self.order.remove(&p.3);
                }
                let (count, mut notified, res) = match prev {
                    Some((c, n, r, _)) if r == entry.result => (c.wrapping_add(1), n, r),
                    _ => {
                        self.progress();
                        (1, 0, entry.result)
                    }
                };
                let level = if i64::from(count) >= i64::from(self.threshold) * 2 {
                    2
                } else if count >= self.threshold {
                    1
                } else {
                    0
                };
                if level > notified {
                    notified = level;
                    self.reminders.push_back((entry.tool, level, count));
                    while self.reminders.len() > 2 {
                        self.reminders.pop_front();
                    }
                }
                self.repeated.insert(key, (count, notified, res, seq));
                self.order.insert(seq, key);
                while self.repeated.len() > self.limit {
                    if let Some((_, oldest)) = self.order.pop_first() {
                        self.repeated.remove(&oldest);
                    }
                }
            }
            fn retained(&self) -> BTreeSet<u64> {
                self.entries
                    .iter()
                    .map(|e| e.tool)
                    .chain(self.repeated.keys().map(|k| k.0))
                    .chain(self.polls.keys().copied())
                    .chain(self.reminders.iter().map(|r| r.0))
                    .collect()
            }
        }

        let mut actual = Ledger::new(3, 5);
        let mut expected = RefLedger {
            limit: 5,
            threshold: 3,
            entries: VecDeque::new(),
            repeated: HashMap::new(),
            order: BTreeMap::new(),
            polls: HashMap::new(),
            poll_order: VecDeque::new(),
            reminders: VecDeque::new(),
            sequence: 0,
        };
        let mut rng = 0xCAFE_BABE_1234_5678u64;
        for step in 1..=300i32 {
            rng ^= rng << 13;
            rng ^= rng >> 7;
            rng ^= rng << 17;
            let tool = (rng % 9) + 1;
            let arg_tag = ((rng >> 8) % 3) as u8;
            let res_tag = ((rng >> 12) % 2) as u8;
            let polling = (rng >> 16) % 7 == 0;
            let e = Entry {
                step,
                tool,
                ok: (rng >> 20) % 4 != 0,
                args: [arg_tag; 32],
                result: [res_tag; 32],
                at: i64::from(step),
            };
            actual.record(e, polling).unwrap();
            expected.record(e, polling);
            assert_eq!(actual.retained(), expected.retained());
            assert_eq!(
                actual
                    .reminders
                    .pop_front()
                    .map(|r| (r.tool, r.level, r.count)),
                expected.reminders.pop_front()
            );
        }
    }

    #[test]
    fn result_digest_matches_canonical_utf8_sha256_and_strips_job_list_elapsed() {
        let raw_a = "1 background job(s):\r\n- job-1 [running] 2.0s  download | last: received 2.0s of data\n- job-2 [done] 14.9s\n- job-3 [failed] 0.0seconds";
        let raw_b = "1 background job(s):\r\n- job-1 [running] 999.7s  download | last: received 2.0s of data\n- job-2 [done] 0.1s\n- job-3 [failed] 0.0seconds";
        let stripped = "1 background job(s):\r\n- job-1 [running]  download | last: received 2.0s of data\n- job-2 [done]\n- job-3 [failed] 0.0seconds";

        let u16_a: Vec<u16> = raw_a.encode_utf16().collect();
        let u16_b: Vec<u16> = raw_b.encode_utf16().collect();
        let digest_a = compute_result_digest(true, true, &u16_a, None).unwrap();
        let digest_b = compute_result_digest(true, true, &u16_b, None).unwrap();
        assert_eq!(digest_a, digest_b);

        let expected_canonical = format!("ok:s{}:{}", stripped.encode_utf16().count(), stripped);
        assert_eq!(digest_a, crate::sha256::hash_bytes(expected_canonical.as_bytes()));

        // Without job_list stripping, differing elapsed durations hash differently.
        let digest_unstripped_a = compute_result_digest(true, false, &u16_a, None).unwrap();
        let digest_unstripped_b = compute_result_digest(true, false, &u16_b, None).unwrap();
        assert_ne!(digest_unstripped_a, digest_unstripped_b);

        // CJK + emoji surrogate pair + imageBase64 + failed status parity across chunk boundaries.
        let cjk_out = format!("中文结果🙂\n{}", "A".repeat(1200));
        let img = "Base64Img🚀".repeat(80);
        let cjk_u16: Vec<u16> = cjk_out.encode_utf16().collect();
        let img_u16: Vec<u16> = img.encode_utf16().collect();
        let mut out_digest = [0u8; 32];
        let status = unsafe {
            sx_run_ledger_result_digest(
                0,
                0,
                cjk_u16.as_ptr(),
                cjk_u16.len(),
                1,
                img_u16.as_ptr(),
                img_u16.len(),
                out_digest.as_mut_ptr(),
            )
        };
        assert_eq!(status, STATUS_OK);
        let expected_img = format!(
            "failed:s{}:{}s{}:{}",
            cjk_u16.len(),
            cjk_out,
            img_u16.len(),
            img
        );
        assert_eq!(out_digest, crate::sha256::hash_bytes(expected_img.as_bytes()));

        // Unpaired surrogate conservatively returns STATUS_COMPATIBILITY (4) for Kotlin fallback.
        let lone_high = [b'a' as u16, 0xD800, b'b' as u16];
        let lone_low = [0xDC00];
        assert_eq!(
            compute_result_digest(true, false, &lone_high, None),
            Err(STATUS_COMPATIBILITY)
        );
        assert_eq!(
            compute_result_digest(true, false, &[], Some(&lone_low)),
            Err(STATUS_COMPATIBILITY)
        );
    }

    #[test]
    fn args_digest_matches_java_big_decimal_and_utf16_key_order() {
        let u = |s: &str| s.encode_utf16().collect::<Vec<u16>>();
        let raw1 = r#"{"path":"/tmp/demo","values":{"a":1.0,"b":1000,"z":0.00,"n":-0.0,"u":0.000001,"v":0.0000001,"timeout":1},"items":[1,2,true,false,null],"timeout_seconds":10,"wait_ms":1}"#;
        let raw2 = r#"{"timeout_ms":500,"items":[1.00,2,true,false,null],"values":{"timeout":1,"v":1e-7,"u":1e-6,"n":0,"z":0e5,"b":1e3,"a":1},"path":"/tmp/demo","deadline_ms":900}"#;

        let d1 = compute_args_digest_u16(&u(raw1)).unwrap();
        let d2 = compute_args_digest_u16(&u(raw2)).unwrap();
        assert_eq!(d1, d2);

        // Only non-semantic root args hashes to canonical "{}"
        let only_timeouts = r#"{"timeout":5,"wait_ms":100}"#;
        assert_eq!(
            compute_args_digest_u16(&u(only_timeouts)).unwrap(),
            crate::sha256::hash_bytes(b"{}")
        );
        assert_eq!(
            compute_args_digest_u16(&u("{}")).unwrap(),
            crate::sha256::hash_bytes(b"{}")
        );

        // UTF-16 key ordering: astral U+1F600 (0xD83D 0xDE00) sorts BEFORE BMP U+FF01 (0xFF01)
        let astral_vs_bmp = "{\"！\":1,\"😀\":2}";
        let expected_stream = "{s2:😀ps1:2s1:！ps1:1}";
        assert_eq!(
            compute_args_digest_u16(&u(astral_vs_bmp)).unwrap(),
            crate::sha256::hash_bytes(expected_stream.as_bytes())
        );

        // Invalid JSON or non-object returns STATUS_COMPATIBILITY
        assert_eq!(compute_args_digest_u16(&u("[1,2]")), Err(STATUS_COMPATIBILITY));
        assert_eq!(compute_args_digest_u16(&u("{bad")), Err(STATUS_COMPATIBILITY));
    }
}
