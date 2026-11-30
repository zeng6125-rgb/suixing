//! Pure usage folds over bounded UTF-16 key/numeric metadata. No transcript bodies, Android
//! dates, file descriptors, generations, deletion commits or caches are owned here.

use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer, java_whitespace};
use std::collections::hash_map::Entry;
use std::collections::{HashMap, HashSet};
use std::hash::Hash;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::{ptr, slice};

const MAGIC: u32 = 0x3141_5855;
const MERGE: u32 = 1;
const SNAPSHOT: u32 = 2;
const WINDOW: u32 = 3;
const TOTALS: u32 = 4;
const STATUS_COMPATIBILITY: i32 = 4;
const MAX_BYTES: usize = 16 * 1024 * 1024;
const MAX_ROWS: usize = 262_144;
const MAX_KEYS: usize = 65_536;

/// # Safety
/// The caller retains length immutable readable request bytes and aligned writable output
/// storage for this synchronous call. Successful storage is released with sx_search_free.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_usage_aggregate(
    request: *const u8,
    length: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if output.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    // SAFETY: output is writable by the ABI contract.
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        })
    };
    if length > MAX_BYTES {
        return STATUS_COMPATIBILITY;
    }
    if request.is_null() || length < 12 {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: the caller owns this immutable bounded request until the call exits.
        let bytes = unsafe { slice::from_raw_parts(request, length) };
        let bytes = aggregate(bytes)?;
        let owned = bytes.into_boxed_slice();
        let len = owned.len();
        let data = Box::into_raw(owned) as *mut u8;
        // SAFETY: the caller still owns the output storage.
        unsafe { output.write(SearchBuffer { data, len }) };
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[derive(Clone, Copy, Default)]
struct Tally([i64; 4]);

impl Tally {
    fn add(&mut self, other: Self) {
        for (value, added) in self.0.iter_mut().zip(other.0) {
            *value = value.wrapping_add(added);
        }
    }
    fn total(self) -> i64 {
        self.0[0].wrapping_add(self.0[1])
    }
}

#[derive(Clone, Copy, Default)]
struct Bucket {
    tokens: Tally,
    reported: i64,
    unreported: i64,
}

impl Bucket {
    fn add(&mut self, other: Self) {
        self.tokens.add(other.tokens);
        self.reported = self.reported.wrapping_add(other.reported);
        self.unreported = self.unreported.wrapping_add(other.unreported);
    }
}

const EMPTY_INDEX: u32 = u32::MAX;

/// Hashing only locates entries. Observable order always follows the first insertion.
struct Ordered<K, V> {
    entries: Vec<(K, V)>,
    indices: HashMap<K, usize>,
}

impl<K, V> Default for Ordered<K, V> {
    fn default() -> Self {
        Self {
            entries: Vec::new(),
            indices: HashMap::new(),
        }
    }
}

impl<K: Copy + Eq + Hash, V: Default> Ordered<K, V> {
    fn with_capacity(count: usize) -> Self {
        Self {
            entries: Vec::with_capacity(count),
            indices: HashMap::with_capacity(count),
        }
    }

    fn entry(&mut self, key: K) -> &mut V {
        let index = *self.indices.entry(key).or_insert_with(|| {
            let index = self.entries.len();
            self.entries.push((key, V::default()));
            index
        });
        &mut self.entries[index].1
    }
    fn insert_unique(&mut self, key: K, value: V) -> Result<(), i32> {
        let Entry::Vacant(slot) = self.indices.entry(key) else {
            return Err(STATUS_REQUEST_ERROR);
        };
        slot.insert(self.entries.len());
        self.entries.push((key, value));
        Ok(())
    }
}

/// Key-pool-indexed ordered table. Avoids SipHash probing when keys are pool indices `< key_count`.
struct KeyTable<V> {
    entries: Vec<(u32, V)>,
    indices: Vec<u32>,
}

impl<V: Default> KeyTable<V> {
    fn new(key_count: usize) -> Self {
        Self {
            entries: Vec::new(),
            indices: vec![EMPTY_INDEX; key_count],
        }
    }
    #[inline]
    fn entry(&mut self, key: u32) -> &mut V {
        let slot = &mut self.indices[key as usize];
        let index = if *slot != EMPTY_INDEX {
            *slot as usize
        } else {
            let index = self.entries.len();
            *slot = index as u32;
            self.entries.push((key, V::default()));
            index
        };
        &mut self.entries[index].1
    }
    fn insert_unique(&mut self, key: u32, value: V) -> Result<(), i32> {
        let slot = &mut self.indices[key as usize];
        if *slot != EMPTY_INDEX {
            return Err(STATUS_REQUEST_ERROR);
        }
        *slot = self.entries.len() as u32;
        self.entries.push((key, value));
        Ok(())
    }
}

impl<V: Copy> KeyTable<V> {
    #[inline]
    fn get(&self, key: u32) -> Option<V> {
        let slot = self.indices[key as usize];
        if slot == EMPTY_INDEX {
            None
        } else {
            Some(self.entries[slot as usize].1)
        }
    }
}

#[cfg(test)]
type Tallies = Ordered<u32, Tally>;
type Buckets = Ordered<u32, Bucket>;

struct Input<'a> {
    bytes: &'a [u8],
    at: usize,
    rows: usize,
    keys: Vec<&'a [u8]>,
    blank_keys: Vec<bool>,
}

impl<'a> Input<'a> {
    fn take(&mut self, count: usize) -> Result<&'a [u8], i32> {
        let end = self.at.checked_add(count).ok_or(STATUS_REQUEST_ERROR)?;
        let value = self.bytes.get(self.at..end).ok_or(STATUS_REQUEST_ERROR)?;
        self.at = end;
        Ok(value)
    }
    fn u32(&mut self) -> Result<u32, i32> {
        let value = self.take(4)?;
        Ok(u32::from_le_bytes([value[0], value[1], value[2], value[3]]))
    }
    fn i32(&mut self) -> Result<i32, i32> {
        Ok(self.u32()? as i32)
    }
    fn i64(&mut self) -> Result<i64, i32> {
        let value = self.take(8)?;
        Ok(i64::from_le_bytes([
            value[0], value[1], value[2], value[3], value[4], value[5], value[6], value[7],
        ]))
    }
    fn key(&mut self) -> Result<u32, i32> {
        let index = self.u32()?;
        if index as usize >= self.keys.len() {
            return Err(STATUS_REQUEST_ERROR);
        }
        Ok(index)
    }
    fn count(&mut self, min_bytes: usize) -> Result<usize, i32> {
        let count = self.u32()? as usize;
        if min_bytes > 0 && count > (self.bytes.len() - self.at) / min_bytes {
            return Err(STATUS_REQUEST_ERROR);
        }
        self.rows = self.rows.checked_add(count).ok_or(STATUS_REQUEST_ERROR)?;
        if self.rows > MAX_ROWS {
            return Err(STATUS_COMPATIBILITY);
        }
        Ok(count)
    }
    fn flag(&mut self) -> Result<bool, i32> {
        match self.u32()? {
            0 => Ok(false),
            1 => Ok(true),
            _ => Err(STATUS_REQUEST_ERROR),
        }
    }
    fn tally(&mut self) -> Result<Tally, i32> {
        let b = self.take(32)?;
        Ok(Tally([
            i64::from_le_bytes(b[0..8].try_into().unwrap()),
            i64::from_le_bytes(b[8..16].try_into().unwrap()),
            i64::from_le_bytes(b[16..24].try_into().unwrap()),
            i64::from_le_bytes(b[24..32].try_into().unwrap()),
        ]))
    }
    fn bucket(&mut self) -> Result<Bucket, i32> {
        let b = self.take(48)?;
        Ok(Bucket {
            tokens: Tally([
                i64::from_le_bytes(b[0..8].try_into().unwrap()),
                i64::from_le_bytes(b[8..16].try_into().unwrap()),
                i64::from_le_bytes(b[16..24].try_into().unwrap()),
                i64::from_le_bytes(b[24..32].try_into().unwrap()),
            ]),
            reported: i64::from_le_bytes(b[32..40].try_into().unwrap()),
            unreported: i64::from_le_bytes(b[40..48].try_into().unwrap()),
        })
    }
    #[cfg(test)]
    fn tallies(&mut self) -> Result<Tallies, i32> {
        let count = self.count(36)?;
        let mut values = Tallies::with_capacity(count);
        for _ in 0..count {
            let key = self.key()?;
            let value = self.tally()?;
            values.insert_unique(key, value)?;
        }
        Ok(values)
    }
    fn key_tallies(&mut self, key_count: usize) -> Result<KeyTable<Tally>, i32> {
        let count = self.count(36)?;
        let mut values = KeyTable::new(key_count);
        for _ in 0..count {
            let key = self.key()?;
            let value = self.tally()?;
            values.insert_unique(key, value)?;
        }
        Ok(values)
    }
    fn key_daily_models(&mut self, key_count: usize) -> Result<KeyTable<Buckets>, i32> {
        let count = self.count(8)?;
        let mut days = KeyTable::new(key_count);
        for _ in 0..count {
            let date = self.key()?;
            let count = self.count(52)?;
            let mut models = Buckets::with_capacity(count);
            for _ in 0..count {
                let model = self.key()?;
                let value = self.bucket()?;
                models.insert_unique(model, value)?;
            }
            // Empty daily model maps in an existing seed must survive a merge too.
            days.insert_unique(date, models)?;
        }
        Ok(days)
    }
    fn done(&self) -> Result<(), i32> {
        if self.at == self.bytes.len() {
            Ok(())
        } else {
            Err(STATUS_REQUEST_ERROR)
        }
    }
}

/// Walk daily buckets in wire order without building per-chat maps that the fold would discard.
struct DailyModelScan {
    seen_dates: Vec<u32>,
    seen_models: Vec<u32>,
    chat_stamp: u32,
    day_stamp: u32,
}

impl DailyModelScan {
    fn new(keys: usize) -> Self {
        Self {
            seen_dates: vec![0; keys],
            seen_models: vec![0; keys],
            chat_stamp: 0,
            day_stamp: 0,
        }
    }

    fn visit(
        &mut self,
        input: &mut Input<'_>,
        mut consume: impl FnMut(u32, u32, Bucket),
    ) -> Result<(), i32> {
        // The request-wide row limit also bounds both stamps.
        self.chat_stamp += 1;
        for _ in 0..input.count(8)? {
            let date = input.key()?;
            if std::mem::replace(&mut self.seen_dates[date as usize], self.chat_stamp)
                == self.chat_stamp
            {
                return Err(STATUS_REQUEST_ERROR);
            }
            self.day_stamp += 1;
            for _ in 0..input.count(52)? {
                let model = input.key()?;
                if std::mem::replace(&mut self.seen_models[model as usize], self.day_stamp)
                    == self.day_stamp
                {
                    return Err(STATUS_REQUEST_ERROR);
                }
                consume(date, model, input.bucket()?);
            }
        }
        Ok(())
    }
}

/// Walk per-chat tallies in wire order without allocating transient maps or vectors per chat.
struct TallyScan {
    seen: Vec<u32>,
    stamp: u32,
}

impl TallyScan {
    fn new(keys: usize) -> Self {
        Self {
            seen: vec![0; keys],
            stamp: 0,
        }
    }

    fn visit(
        &mut self,
        input: &mut Input<'_>,
        mut consume: impl FnMut(u32, Tally),
    ) -> Result<(), i32> {
        // Every chat tally list consumes at least 4 bytes, so MAX_BYTES bounds stamps well below u32::MAX.
        self.stamp += 1;
        for _ in 0..input.count(36)? {
            let key = input.key()?;
            if std::mem::replace(&mut self.seen[key as usize], self.stamp) == self.stamp {
                return Err(STATUS_REQUEST_ERROR);
            }
            consume(key, input.tally()?);
        }
        Ok(())
    }
}

struct Output {
    bytes: Vec<u8>,
    rows: usize,
}

impl Output {
    fn new(operation: u32) -> Result<Self, i32> {
        let mut output = Self {
            bytes: Vec::with_capacity(256),
            rows: 0,
        };
        output.u32(MAGIC)?;
        output.u32(operation)?;
        Ok(output)
    }
    fn append(&mut self, value: &[u8]) -> Result<(), i32> {
        if self
            .bytes
            .len()
            .checked_add(value.len())
            .is_none_or(|size| size > MAX_BYTES)
        {
            return Err(STATUS_COMPATIBILITY);
        }
        self.bytes.extend_from_slice(value);
        Ok(())
    }
    fn u32(&mut self, value: u32) -> Result<(), i32> {
        self.append(&value.to_le_bytes())
    }
    fn i32(&mut self, value: i32) -> Result<(), i32> {
        self.append(&value.to_le_bytes())
    }
    fn i64(&mut self, value: i64) -> Result<(), i32> {
        self.append(&value.to_le_bytes())
    }
    fn count(&mut self, count: usize) -> Result<(), i32> {
        self.rows = self.rows.checked_add(count).ok_or(STATUS_COMPATIBILITY)?;
        if self.rows > MAX_ROWS {
            return Err(STATUS_COMPATIBILITY);
        }
        self.u32(count as u32)
    }
    fn tally(&mut self, value: Tally) -> Result<(), i32> {
        let mut buf = [0u8; 32];
        buf[0..8].copy_from_slice(&value.0[0].to_le_bytes());
        buf[8..16].copy_from_slice(&value.0[1].to_le_bytes());
        buf[16..24].copy_from_slice(&value.0[2].to_le_bytes());
        buf[24..32].copy_from_slice(&value.0[3].to_le_bytes());
        self.append(&buf)
    }
    fn bucket(&mut self, value: Bucket) -> Result<(), i32> {
        let mut buf = [0u8; 48];
        buf[0..8].copy_from_slice(&value.tokens.0[0].to_le_bytes());
        buf[8..16].copy_from_slice(&value.tokens.0[1].to_le_bytes());
        buf[16..24].copy_from_slice(&value.tokens.0[2].to_le_bytes());
        buf[24..32].copy_from_slice(&value.tokens.0[3].to_le_bytes());
        buf[32..40].copy_from_slice(&value.reported.to_le_bytes());
        buf[40..48].copy_from_slice(&value.unreported.to_le_bytes());
        self.append(&buf)
    }
    fn key_tallies(&mut self, values: &KeyTable<Tally>) -> Result<(), i32> {
        self.count(values.entries.len())?;
        for &(key, value) in &values.entries {
            self.u32(key)?;
            self.tally(value)?;
        }
        Ok(())
    }
    fn key_daily_models(&mut self, values: &KeyTable<Buckets>) -> Result<(), i32> {
        self.count(values.entries.len())?;
        for (date, models) in &values.entries {
            self.u32(*date)?;
            self.count(models.entries.len())?;
            for &(model, value) in &models.entries {
                self.u32(model)?;
                self.bucket(value)?;
            }
        }
        Ok(())
    }
}

fn aggregate(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    let mut input = Input {
        bytes,
        at: 0,
        rows: 0,
        keys: Vec::new(),
        blank_keys: Vec::new(),
    };
    if input.u32()? != MAGIC {
        return Err(STATUS_REQUEST_ERROR);
    }
    let operation = input.u32()?;
    if !(MERGE..=TOTALS).contains(&operation) {
        return Err(STATUS_REQUEST_ERROR);
    }
    let key_count = input.u32()? as usize;
    if key_count > (input.bytes.len() - input.at) / 4 {
        return Err(STATUS_REQUEST_ERROR);
    }
    if key_count > MAX_KEYS {
        return Err(STATUS_COMPATIBILITY);
    }
    let mut seen = HashSet::with_capacity(key_count);
    input.keys.reserve(key_count);
    if operation == MERGE {
        input.blank_keys.reserve(key_count);
    }
    for _ in 0..key_count {
        let length = input.u32()? as usize;
        let raw = input.take(length.checked_mul(2).ok_or(STATUS_REQUEST_ERROR)?)?;
        // A duplicate pool entry would split same-name aggregation across distinct indices.
        if !seen.insert(raw) {
            return Err(STATUS_REQUEST_ERROR);
        }
        // Classify each UTF-16 model key once rather than rescanning it for every message.
        if operation == MERGE {
            input.blank_keys.push(blank(raw));
        }
        input.keys.push(raw);
    }
    let mut output = Output::new(operation)?;
    match operation {
        MERGE => merge(&mut input, &mut output)?,
        SNAPSHOT => snapshot(&mut input, &mut output)?,
        WINDOW => window(&mut input, &mut output)?,
        TOTALS => totals(&mut input, &mut output)?,
        _ => return Err(STATUS_REQUEST_ERROR),
    }
    input.done()?;
    Ok(output.bytes)
}

fn blank(key: &[u8]) -> bool {
    key.chunks_exact(2).all(|unit| {
        char::from_u32(u32::from(u16::from_le_bytes([unit[0], unit[1]])))
            .is_some_and(java_whitespace)
    })
}

fn cmp_utf16_le(left: &[u8], right: &[u8]) -> std::cmp::Ordering {
    for (l, r) in left.chunks_exact(2).zip(right.chunks_exact(2)) {
        let ord = u16::from_le_bytes([l[0], l[1]]).cmp(&u16::from_le_bytes([r[0], r[1]]));
        if ord != std::cmp::Ordering::Equal {
            return ord;
        }
    }
    left.len().cmp(&right.len())
}

fn merge(input: &mut Input<'_>, output: &mut Output) -> Result<(), i32> {
    let key_count = input.keys.len();
    let unknown = input.key()?;
    let mut newest = input.i64()?;
    let mut days = input.key_tallies(key_count)?;
    let mut models = input.key_tallies(key_count)?;
    let mut daily_models = input.key_daily_models(key_count)?;
    let count = input.count(32)?;
    for _ in 0..count {
        let date = input.key()?;
        let raw_model = input.key()?;
        let model = if input.blank_keys[raw_model as usize] {
            unknown
        } else {
            raw_model
        };
        let timestamp = input.i64()?;
        let prompt = input.i32()?;
        let completion = input.i32()?;
        let reasoning = input.i32()?;
        let cached = input.i32()?;
        let known = prompt > 0 || completion > 0;
        let bucket = if known {
            Bucket {
                tokens: Tally([
                    i64::from(prompt.max(0)),
                    i64::from(completion.max(0)),
                    i64::from(reasoning.max(0)),
                    i64::from(cached.max(0)),
                ]),
                reported: 1,
                unreported: 0,
            }
        } else {
            Bucket {
                tokens: Tally::default(),
                reported: 0,
                unreported: 1,
            }
        };
        daily_models.entry(date).entry(model).add(bucket);
        if known {
            days.entry(date).add(bucket.tokens);
            models.entry(model).add(bucket.tokens);
        }
        newest = newest.max(timestamp);
    }
    output.key_tallies(&days)?;
    output.key_tallies(&models)?;
    output.key_daily_models(&daily_models)?;
    output.i64(newest)
}

fn snapshot(input: &mut Input<'_>, output: &mut Output) -> Result<(), i32> {
    let key_count = input.keys.len();
    let count = input.count(16)?;
    let mut days = KeyTable::<Tally>::new(key_count);
    let mut models = KeyTable::<Tally>::new(key_count);
    let mut coverage = Bucket::default();
    let mut deleted_coverage = Bucket::default();
    let mut tally_scan = TallyScan::new(key_count);
    let mut daily_scan = DailyModelScan::new(key_count);
    for _ in 0..count {
        let deleted = input.flag()?;
        tally_scan.visit(input, |key, tally| days.entry(key).add(tally))?;
        tally_scan.visit(input, |key, tally| models.entry(key).add(tally))?;
        daily_scan.visit(input, |_, _, bucket| {
            coverage.add(bucket);
            if deleted {
                deleted_coverage.add(bucket);
            }
        })?;
    }
    let mut total = Tally::default();
    for &(_, tally) in &days.entries {
        total.add(tally);
    }
    output.key_tallies(&days)?;
    output.key_tallies(&models)?;
    output.tally(total)?;
    output.bucket(coverage)?;
    output.bucket(deleted_coverage)
}

fn window(input: &mut Input<'_>, output: &mut Output) -> Result<(), i32> {
    let key_count = input.keys.len();
    let count = input.count(4)?;
    let mut dates = Vec::with_capacity(count);
    let mut selected = vec![false; key_count];
    for _ in 0..count {
        let date = input.key()?;
        if selected[date as usize] {
            return Err(STATUS_REQUEST_ERROR);
        }
        selected[date as usize] = true;
        dates.push(date);
    }
    let count = input.count(4)?;
    let mut days = KeyTable::<Bucket>::new(key_count);
    let mut models = KeyTable::<Bucket>::new(key_count);
    let mut daily_scan = DailyModelScan::new(key_count);
    for _ in 0..count {
        daily_scan.visit(input, |date, model, bucket| {
            if selected[date as usize] {
                days.entry(date).add(bucket);
                models.entry(model).add(bucket);
            }
        })?;
    }
    let mut usage = Bucket::default();
    for &(_, bucket) in &days.entries {
        usage.add(bucket);
    }
    output.count(dates.len())?;
    for date in dates {
        let bucket = days.get(date).unwrap_or_default();
        output.u32(date)?;
        output.bucket(bucket)?;
    }
    // JVM compares signed wrapped totals, then String's raw UTF-16 lexicographic order.
    models
        .entries
        .sort_unstable_by(|(left_key, left), (right_key, right)| {
            right
                .tokens
                .total()
                .cmp(&left.tokens.total())
                .then_with(|| {
                    cmp_utf16_le(
                        input.keys[*left_key as usize],
                        input.keys[*right_key as usize],
                    )
                })
        });
    output.count(models.entries.len())?;
    for (model, bucket) in models.entries {
        output.u32(model)?;
        output.bucket(bucket)?;
    }
    output.bucket(usage)
}

struct ChatTotals {
    turns: i32,
    steps: i32,
    prompt: i32,
    completion: i32,
    cached: i32,
    context: i32,
    elapsed: i64,
    first_token: i64,
    longest: i64,
    trailing_prompt: i64,
    trailing_completion: i64,
    run: u32,
    wall_elapsed: i64,
    trailing_run_request_ms: i64,
    trailing_run_wall_ms: Option<i64>,
}

impl ChatTotals {
    fn read(input: &mut Input<'_>) -> Result<Self, i32> {
        let turns = input.i32()?;
        let steps = input.i32()?;
        let prompt = input.i32()?;
        let completion = input.i32()?;
        let cached = input.i32()?;
        let context = input.i32()?;
        let elapsed = input.i64()?;
        let first_token = input.i64()?;
        let longest = input.i64()?;
        let trailing_prompt = input.i64()?;
        let trailing_completion = input.i64()?;
        let run = input.key()?;
        let has_wall = input.flag()?;
        let raw_wall = input.i64()?;
        let trailing_run_request_ms = input.i64()?;
        let has_trailing_wall = input.flag()?;
        let raw_trailing_wall = input.i64()?;
        Ok(Self {
            turns,
            steps,
            prompt,
            completion,
            cached,
            context,
            elapsed,
            first_token,
            longest,
            trailing_prompt,
            trailing_completion,
            run,
            wall_elapsed: if has_wall { raw_wall } else { elapsed },
            trailing_run_request_ms,
            trailing_run_wall_ms: if has_trailing_wall {
                Some(raw_trailing_wall)
            } else {
                None
            },
        })
    }
    fn write(self, output: &mut Output) -> Result<(), i32> {
        for field in [
            self.turns,
            self.steps,
            self.prompt,
            self.completion,
            self.cached,
            self.context,
        ] {
            output.i32(field)?;
        }
        for field in [
            self.elapsed,
            self.first_token,
            self.longest,
            self.trailing_prompt,
            self.trailing_completion,
        ] {
            output.i64(field)?;
        }
        output.u32(self.run)?;
        output.i64(self.wall_elapsed)?;
        output.i64(self.trailing_run_request_ms)?;
        match self.trailing_run_wall_ms {
            Some(ms) => {
                output.u32(1)?;
                output.i64(ms)
            }
            None => {
                output.u32(0)?;
                output.i64(0)
            }
        }
    }
}

fn ascii(key: &[u8], value: &[u8]) -> bool {
    key.len() == value.len() * 2
        && key
            .chunks_exact(2)
            .zip(value)
            .all(|(unit, &byte)| unit[0] == byte && unit[1] == 0)
}

fn settle(keys: &[&[u8]], run: u32, prompt: i64, completion: i64, longest: &mut i64) {
    if !keys[run as usize].is_empty() {
        *longest = (*longest).max(prompt.wrapping_add(completion));
    }
}

fn totals(input: &mut Input<'_>, output: &mut Output) -> Result<(), i32> {
    let mut totals = ChatTotals::read(input)?;
    let mut run = totals.run;
    let mut prompt = totals.trailing_prompt;
    let mut completion = totals.trailing_completion;
    let mut longest = totals.longest;
    let mut wall_run = totals.run;
    let mut wall_requests = totals.trailing_run_request_ms;
    let mut wall_complete = totals.trailing_run_wall_ms;
    let mut wall_elapsed = totals.wall_elapsed;
    let count = input.count(52)?;
    for _ in 0..count {
        let role = input.key()?;
        let steer = input.flag()?;
        let id = input.key()?;
        let message_prompt = input.i32()?;
        let message_completion = input.i32()?;
        let message_cached = input.i32()?;
        let elapsed = input.i64()?;
        let first_token = input.i64()?;
        let has_run_elapsed = input.flag()?;
        let run_elapsed_value = input.i64()?;
        let turn_start = ascii(&input.keys[role as usize], b"user") && !steer;
        if turn_start {
            totals.turns = totals.turns.wrapping_add(1);
        }
        if ascii(&input.keys[role as usize], b"tool") {
            totals.steps = totals.steps.wrapping_add(1);
        }
        // ChatTotals preserves raw negative values, unlike the usage page's known-token buckets.
        totals.prompt = totals.prompt.wrapping_add(message_prompt);
        totals.completion = totals.completion.wrapping_add(message_completion);
        totals.cached = totals.cached.wrapping_add(message_cached);
        totals.elapsed = totals.elapsed.wrapping_add(elapsed);
        totals.first_token = totals.first_token.wrapping_add(first_token);
        if message_prompt > 0 {
            totals.context = message_prompt;
        }
        // plus(totalsOfMessage) compares the accumulator against the message's default zero.
        // Empty input must retain an initially negative longest value instead.
        totals.longest = totals.longest.max(0);
        if id != run {
            settle(&input.keys, run, prompt, completion, &mut longest);
            run = id;
            prompt = 0;
            completion = 0;
        }
        if message_prompt > 0 {
            prompt = i64::from(message_prompt);
        }
        completion = completion.wrapping_add(i64::from(message_completion));

        if id != wall_run || turn_start {
            wall_run = id;
            wall_requests = 0;
            wall_complete = None;
        }
        let previous = wall_complete.unwrap_or(wall_requests);
        wall_requests = wall_requests.wrapping_add(elapsed);
        if has_run_elapsed {
            wall_complete = Some(run_elapsed_value);
        }
        wall_elapsed = wall_elapsed.wrapping_add(
            wall_complete
                .unwrap_or(wall_requests)
                .wrapping_sub(previous),
        );
    }
    settle(&input.keys, run, prompt, completion, &mut longest);
    totals.longest = longest.max(totals.longest);
    totals.run = run;
    totals.trailing_prompt = prompt;
    totals.trailing_completion = completion;
    totals.wall_elapsed = wall_elapsed;
    totals.trailing_run_request_ms = wall_requests;
    totals.trailing_run_wall_ms = wall_complete;
    totals.write(output)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn push_key(buf: &mut Vec<u8>, s: &str) {
        let units: Vec<u16> = s.encode_utf16().collect();
        buf.extend_from_slice(&(units.len() as u32).to_le_bytes());
        for u in units {
            buf.extend_from_slice(&u.to_le_bytes());
        }
    }

    #[test]
    fn snapshot_accepts_shared_keys_across_chats_but_rejects_duplicate_wire_rows() {
        fn request(duplicate_model: bool) -> Vec<u8> {
            let mut req = Output::new(SNAPSHOT).unwrap();
            req.u32(2).unwrap();
            push_key(&mut req.bytes, "2026-11-30");
            push_key(&mut req.bytes, "model");
            req.u32(2).unwrap();
            for deleted in [false, true] {
                req.u32(u32::from(deleted)).unwrap();
                req.u32(0).unwrap(); // day tallies
                req.u32(0).unwrap(); // model tallies
                req.u32(1).unwrap(); // daily buckets
                req.u32(0).unwrap(); // date key
                let models = if duplicate_model { 2 } else { 1 };
                req.u32(models).unwrap();
                for _ in 0..models {
                    req.u32(1).unwrap();
                    req.bucket(Bucket {
                        tokens: Tally([10, 5, 2, 3]),
                        reported: 1,
                        unreported: 0,
                    })
                    .unwrap();
                }
            }
            req.bytes
        }

        let response = aggregate(&request(false)).unwrap();
        let mut output = Input {
            bytes: &response,
            at: 8,
            rows: 0,
            keys: Vec::new(),
            blank_keys: Vec::new(),
        };
        assert!(output.tallies().unwrap().entries.is_empty());
        assert!(output.tallies().unwrap().entries.is_empty());
        assert_eq!(output.tally().unwrap().total(), 0);
        let coverage = output.bucket().unwrap();
        let deleted = output.bucket().unwrap();
        assert_eq!((coverage.tokens.0, coverage.reported), ([20, 10, 4, 6], 2));
        assert_eq!((deleted.tokens.0, deleted.reported), ([10, 5, 2, 3], 1));
        assert!(output.done().is_ok());
        assert_eq!(aggregate(&request(true)), Err(STATUS_REQUEST_ERROR));
    }

    #[test]
    fn totals_folds_wall_elapsed_and_longest_turn_in_one_pass() {
        let keys = ["", "user", "assistant", "tool", "run-1"];
        let mut req = Vec::new();
        req.extend_from_slice(&MAGIC.to_le_bytes());
        req.extend_from_slice(&TOTALS.to_le_bytes());
        req.extend_from_slice(&(keys.len() as u32).to_le_bytes());
        for k in keys {
            push_key(&mut req, k);
        }
        // initial ChatTotals: all zero except wallElapsedMs absent (flag=0)
        for _ in 0..6 {
            req.extend_from_slice(&0i32.to_le_bytes());
        }
        for _ in 0..5 {
            req.extend_from_slice(&0i64.to_le_bytes());
        }
        req.extend_from_slice(&0u32.to_le_bytes()); // trailingRunId = ""
        req.extend_from_slice(&0u32.to_le_bytes()); // has_wall_elapsed = false
        req.extend_from_slice(&0i64.to_le_bytes()); // raw_wall
        req.extend_from_slice(&0i64.to_le_bytes()); // trailing_run_request_ms
        req.extend_from_slice(&0u32.to_le_bytes()); // has_trailing_wall = false
        req.extend_from_slice(&0i64.to_le_bytes()); // raw_trailing_wall

        // 3 messages: user("", steer=0), assistant(run-1, prompt=100, comp=20, elapsed=30, no runElapsed),
        // assistant(run-1, prompt=150, comp=40, elapsed=50, runElapsed=900)
        req.extend_from_slice(&3u32.to_le_bytes());

        // msg 0: user
        for v in [1u32, 0, 0] {
            req.extend_from_slice(&v.to_le_bytes());
        }
        for v in [0i32, 0, 0] {
            req.extend_from_slice(&v.to_le_bytes());
        }
        for v in [0i64, 0] {
            req.extend_from_slice(&v.to_le_bytes());
        }
        req.extend_from_slice(&0u32.to_le_bytes());
        req.extend_from_slice(&0i64.to_le_bytes());

        // msg 1: assistant run-1 partial
        for v in [2u32, 0, 4] {
            req.extend_from_slice(&v.to_le_bytes());
        }
        for v in [100i32, 20, 0] {
            req.extend_from_slice(&v.to_le_bytes());
        }
        for v in [30i64, 10] {
            req.extend_from_slice(&v.to_le_bytes());
        }
        req.extend_from_slice(&0u32.to_le_bytes());
        req.extend_from_slice(&0i64.to_le_bytes());

        // msg 2: assistant run-1 final with wall = 900
        for v in [2u32, 0, 4] {
            req.extend_from_slice(&v.to_le_bytes());
        }
        for v in [150i32, 40, 0] {
            req.extend_from_slice(&v.to_le_bytes());
        }
        for v in [50i64, 15] {
            req.extend_from_slice(&v.to_le_bytes());
        }
        req.extend_from_slice(&1u32.to_le_bytes());
        req.extend_from_slice(&900i64.to_le_bytes());

        let resp = aggregate(&req).expect("aggregate succeeds");
        let off = 8; // MAGIC + TOTALS
        let turns = i32::from_le_bytes(resp[off..off + 4].try_into().unwrap());
        let longest = i64::from_le_bytes(resp[off + 40..off + 48].try_into().unwrap());
        let wall_elapsed = i64::from_le_bytes(resp[off + 68..off + 76].try_into().unwrap());
        let trailing_req = i64::from_le_bytes(resp[off + 76..off + 84].try_into().unwrap());
        let has_trailing_wall = u32::from_le_bytes(resp[off + 84..off + 88].try_into().unwrap());
        let trailing_wall = i64::from_le_bytes(resp[off + 88..off + 96].try_into().unwrap());

        assert_eq!(turns, 1);
        assert_eq!(longest, 210); // prompt=150 + comp(20+40)=60
        assert_eq!(wall_elapsed, 900);
        assert_eq!(trailing_req, 80);
        assert_eq!(has_trailing_wall, 1);
        assert_eq!(trailing_wall, 900);
    }

    #[test]
    fn snapshot_streaming_folds_tallies_preserves_order_and_rejects_duplicate_tallies() {
        fn build_request(dup_day_tally: bool, dup_model_tally: bool) -> Vec<u8> {
            let mut req = Output::new(SNAPSHOT).unwrap();
            let keys = ["2026-11-29", "2026-11-30", "gpt-5", "claude"];
            req.u32(keys.len() as u32).unwrap();
            for k in keys {
                push_key(&mut req.bytes, k);
            }
            req.u32(2).unwrap(); // 2 chats

            // Chat 0 (active)
            req.u32(0).unwrap();
            let day_rows = if dup_day_tally { 2 } else { 1 };
            req.u32(day_rows).unwrap();
            for _ in 0..day_rows {
                req.u32(1).unwrap();
                req.tally(Tally([10, 5, 1, 2])).unwrap();
            }
            req.u32(1).unwrap();
            req.u32(2).unwrap();
            req.tally(Tally([10, 5, 1, 2])).unwrap();
            req.u32(0).unwrap(); // daily models

            // Chat 1 (deleted)
            req.u32(1).unwrap();
            req.u32(1).unwrap();
            req.u32(0).unwrap();
            req.tally(Tally([4, 6, 0, 1])).unwrap();
            req.u32(2).unwrap();
            req.u32(3).unwrap();
            req.tally(Tally([4, 2, 0, 0])).unwrap();
            req.u32(if dup_model_tally { 3 } else { 2 }).unwrap();
            req.tally(Tally([0, 4, 0, 1])).unwrap();
            req.u32(0).unwrap();
            req.bytes
        }

        let resp = aggregate(&build_request(false, false)).unwrap();
        let mut out = Input {
            bytes: &resp,
            at: 8,
            rows: 0,
            keys: vec![b""; 4],
            blank_keys: Vec::new(),
        };
        let days = out.tallies().unwrap();
        assert_eq!(days.entries.len(), 2);
        assert_eq!((days.entries[0].0, days.entries[0].1.0), (1, [10, 5, 1, 2]));
        assert_eq!((days.entries[1].0, days.entries[1].1.0), (0, [4, 6, 0, 1]));
        let models = out.tallies().unwrap();
        assert_eq!(models.entries.len(), 2);
        assert_eq!(
            (models.entries[0].0, models.entries[0].1.0),
            (2, [10, 9, 1, 3])
        );
        assert_eq!(
            (models.entries[1].0, models.entries[1].1.0),
            (3, [4, 2, 0, 0])
        );
        assert_eq!(out.tally().unwrap().total(), 25);
        let _cov = out.bucket().unwrap();
        let _del = out.bucket().unwrap();
        assert!(out.done().is_ok());

        assert_eq!(
            aggregate(&build_request(true, false)),
            Err(STATUS_REQUEST_ERROR)
        );
        assert_eq!(
            aggregate(&build_request(false, true)),
            Err(STATUS_REQUEST_ERROR)
        );
    }

    #[test]
    fn window_preserves_requested_day_order_utf16_tiebreak_and_rejects_duplicate_dates() {
        let mut req = Output::new(WINDOW).unwrap();
        let keys = ["2026-11-30", "2026-11-29", "zeta", "alpha\u{1F680}"];
        req.u32(keys.len() as u32).unwrap();
        for k in keys {
            push_key(&mut req.bytes, k);
        }
        req.u32(2).unwrap(); // dates: [0, 1]
        req.u32(0).unwrap();
        req.u32(1).unwrap();
        req.u32(1).unwrap(); // 1 chat
        req.u32(1).unwrap(); // 1 day (only key 0)
        req.u32(0).unwrap();
        req.u32(2).unwrap(); // 2 models tied on total = 15
        req.u32(2).unwrap(); // zeta
        req.bucket(Bucket {
            tokens: Tally([10, 5, 0, 0]),
            reported: 1,
            unreported: 0,
        })
        .unwrap();
        req.u32(3).unwrap(); // alpha + surrogate pair
        req.bucket(Bucket {
            tokens: Tally([7, 8, 0, 0]),
            reported: 1,
            unreported: 0,
        })
        .unwrap();

        let resp = aggregate(&req.bytes).unwrap();
        let mut out = Input {
            bytes: &resp,
            at: 8,
            rows: 0,
            keys: Vec::new(),
            blank_keys: Vec::new(),
        };
        assert_eq!(out.u32().unwrap(), 2);
        assert_eq!(out.u32().unwrap(), 0);
        assert_eq!(out.bucket().unwrap().tokens.total(), 30);
        assert_eq!(out.u32().unwrap(), 1);
        assert_eq!(out.bucket().unwrap().tokens.total(), 0);
        assert_eq!(out.u32().unwrap(), 2);
        // "alpha\u{1F680}" < "zeta" in UTF-16 lexicographic tie-break
        assert_eq!(out.u32().unwrap(), 3);
        let _ = out.bucket().unwrap();
        assert_eq!(out.u32().unwrap(), 2);
        let _ = out.bucket().unwrap();
        assert_eq!(out.bucket().unwrap().tokens.total(), 30);
        assert!(out.done().is_ok());

        // Duplicate selected date must be rejected.
        let mut dup = Output::new(WINDOW).unwrap();
        dup.u32(1).unwrap();
        push_key(&mut dup.bytes, "2026-11-30");
        dup.u32(2).unwrap();
        dup.u32(0).unwrap();
        dup.u32(0).unwrap();
        assert_eq!(aggregate(&dup.bytes), Err(STATUS_REQUEST_ERROR));
    }

    #[test]
    fn merge_maps_blank_keys_and_preserves_empty_day_buckets() {
        let mut req = Output::new(MERGE).unwrap();
        let keys = ["unknown", "2026-11-30", " \t\n", "gpt-5"];
        req.u32(keys.len() as u32).unwrap();
        for k in keys {
            push_key(&mut req.bytes, k);
        }
        req.u32(0).unwrap(); // unknown
        req.i64(100).unwrap(); // newest
        req.u32(0).unwrap(); // days
        req.u32(0).unwrap(); // models
        req.u32(1).unwrap(); // existing empty day 1
        req.u32(1).unwrap();
        req.u32(0).unwrap();
        req.u32(2).unwrap(); // 2 new messages
        // msg 0: blank model, known tokens
        req.u32(1).unwrap();
        req.u32(2).unwrap();
        req.i64(250).unwrap();
        req.i32(12).unwrap();
        req.i32(3).unwrap();
        req.i32(1).unwrap();
        req.i32(2).unwrap();
        // msg 1: gpt-5, zero tokens (unreported)
        req.u32(1).unwrap();
        req.u32(3).unwrap();
        req.i64(200).unwrap();
        req.i32(0).unwrap();
        req.i32(-5).unwrap();
        req.i32(0).unwrap();
        req.i32(0).unwrap();

        let resp = aggregate(&req.bytes).unwrap();
        let mut out = Input {
            bytes: &resp,
            at: 8,
            rows: 0,
            keys: vec![b""; 4],
            blank_keys: Vec::new(),
        };
        let days = out.tallies().unwrap();
        assert_eq!(days.entries.len(), 1);
        assert_eq!(days.entries[0].1.0, [12, 3, 1, 2]);
        let models = out.tallies().unwrap();
        assert_eq!(models.entries.len(), 1);
        assert_eq!(models.entries[0].0, 0); // remapped blank key to "unknown"
        assert_eq!(out.u32().unwrap(), 1); // 1 day
        assert_eq!(out.u32().unwrap(), 1); // date 1
        assert_eq!(out.u32().unwrap(), 2); // 2 models (unknown + gpt-5)
        assert_eq!(out.u32().unwrap(), 0);
        let b0 = out.bucket().unwrap();
        assert_eq!((b0.reported, b0.unreported), (1, 0));
        assert_eq!(out.u32().unwrap(), 3);
        let b1 = out.bucket().unwrap();
        assert_eq!((b1.reported, b1.unreported), (0, 1));
        assert_eq!(out.i64().unwrap(), 250);
        assert!(out.done().is_ok());
    }
}
