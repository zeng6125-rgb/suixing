//! Bounded run-local repetition and progress state. Only tool tokens and SHA-256 bytes enter.
use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR};
use std::collections::{BTreeSet, HashMap, VecDeque};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::{Mutex, OnceLock};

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
}
