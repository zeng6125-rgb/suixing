//! Bounded filesystem snapshot, SHA-256 change detection, rename verification,
//! and logical line diff counts for shell tool observation.

use crate::sha256::Sha256;
use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer};
use memchr::{memchr, memchr2};
use std::collections::{HashMap, HashSet};
use std::fs::{self, File};
use std::io::{ErrorKind, Read};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::Path;
use std::ptr;
use std::slice;
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

const MAGIC: u32 = 0x314F_5853; // SX O 1
const MAX_REQUEST_BYTES: usize = 256 * 1024;
const MAX_RESPONSE_BYTES: usize = 16 * 1024 * 1024;
const MAX_ROOTS: usize = 12;
const MAX_DEPTH: usize = 12;
const DEADLINE_MS: u64 = 300;
const MAX_HASH_FILE: u64 = 4 * 1024 * 1024;
const MAX_HASH_TOTAL: u64 = 16 * 1024 * 1024;
const MAX_TEXT_FILE: usize = 128 * 1024;
const MAX_TEXT_TOTAL: usize = 2 * 1024 * 1024;
const ACTIVITY_LINE_LIMIT: usize = 4_000;
const STATUS_COMPATIBILITY: i32 = 4;

const KIND_CREATED: u32 = 0;
const KIND_MODIFIED: u32 = 1;
const KIND_DELETED: u32 = 2;
const KIND_MOVED: u32 = 3;

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
struct FileIdentity {
    dev: u64,
    ino: u64,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum MtimeStamp {
    #[cfg(unix)]
    Unix(i64, i64),
    #[cfg(not(unix))]
    System(Option<std::time::SystemTime>),
}

#[cfg(unix)]
fn file_identity(meta: &fs::Metadata) -> Option<FileIdentity> {
    use std::os::unix::fs::MetadataExt;
    Some(FileIdentity {
        dev: meta.dev(),
        ino: meta.ino(),
    })
}

#[cfg(not(unix))]
fn file_identity(_meta: &fs::Metadata) -> Option<FileIdentity> {
    None
}

#[cfg(unix)]
fn mtime_stamp(meta: &fs::Metadata) -> MtimeStamp {
    use std::os::unix::fs::MetadataExt;
    MtimeStamp::Unix(meta.mtime(), meta.mtime_nsec())
}

#[cfg(not(unix))]
fn mtime_stamp(meta: &fs::Metadata) -> MtimeStamp {
    MtimeStamp::System(meta.modified().ok())
}

const RACILY_CLEAN_GUARD_SECS: i64 = 2;

#[cfg(unix)]
fn is_strictly_older_than_guard(mtime: MtimeStamp, before_started_unix_sec: i64) -> bool {
    let MtimeStamp::Unix(sec, _) = mtime;
    sec <= before_started_unix_sec.saturating_sub(RACILY_CLEAN_GUARD_SECS)
}

#[cfg(not(unix))]
fn is_strictly_older_than_guard(mtime: MtimeStamp, before_started_unix_sec: i64) -> bool {
    let MtimeStamp::System(Some(ts)) = mtime else {
        return false;
    };
    let Ok(dur) = ts.duration_since(UNIX_EPOCH) else {
        return false;
    };
    (dur.as_secs() as i64) <= before_started_unix_sec.saturating_sub(RACILY_CLEAN_GUARD_SECS)
}

fn now_unix_sec() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| d.as_secs() as i64)
}

struct FileState {
    size: u64,
    mtime: MtimeStamp,
    digest: Option<[u8; 32]>,
    text_utf8: Option<Vec<u8>>,
    identity: Option<FileIdentity>,
    /// Text budget bytes consumed when capturing `text_utf8` (0 if uncaptured).
    text_budget_used: usize,
}

struct Snapshot {
    order: Vec<Arc<str>>,
    files: HashMap<Arc<str>, FileState>,
    complete_roots: HashSet<Arc<str>>,
    limited: bool,
}

struct Observation {
    roots: Vec<String>,
    max_entries: usize,
    before_started_unix_sec: i64,
    before: Snapshot,
}

#[derive(Default)]
struct Registry {
    last_id: u64,
    entries: HashMap<u64, Observation>,
}

static OBSERVATIONS: OnceLock<Mutex<Registry>> = OnceLock::new();

fn registry() -> &'static Mutex<Registry> {
    OBSERVATIONS.get_or_init(|| Mutex::new(Registry::default()))
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_file_obs_begin(
    request: *const u8,
    len: usize,
    max_entries: i32,
    force_limited: u8,
    out_handle: *mut u64,
) -> i32 {
    if out_handle.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    // SAFETY: Caller provides writable 8-byte out handle storage.
    unsafe { out_handle.write(0) };
    if max_entries <= 0 || (len > 0 && request.is_null()) || !(8..=MAX_REQUEST_BYTES).contains(&len)
    {
        return STATUS_COMPATIBILITY;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: Validated non-null `request` slice of `len` bytes for this call.
        let bytes = unsafe { slice::from_raw_parts(request, len) };
        let roots = decode_roots(bytes)?;
        let before_started_unix_sec = now_unix_sec();
        let mut before = take_snapshot(&roots, max_entries as usize, None, 0);
        if force_limited != 0 || roots.is_empty() {
            before.limited = true;
        }
        let mut reg = registry()
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let Some(id) = reg
            .last_id
            .checked_add(1)
            .filter(|id| *id <= i64::MAX as u64)
        else {
            return Err(STATUS_COMPATIBILITY);
        };
        reg.last_id = id;
        reg.entries.insert(
            id,
            Observation {
                roots,
                max_entries: max_entries as usize,
                before_started_unix_sec,
                before,
            },
        );
        // SAFETY: `out_handle` was validated writable at entry.
        unsafe { out_handle.write(id) };
        Ok(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn sx_file_obs_release(id: u64) {
    if id == 0 || id > i64::MAX as u64 {
        return;
    }
    let _ = catch_unwind(|| {
        registry()
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .entries
            .remove(&id);
    });
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_file_obs_finish(
    id: u64,
    overlapping: u8,
    output: *mut SearchBuffer,
) -> i32 {
    if output.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    // SAFETY: Caller provides writable SearchBuffer storage.
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        });
    }
    if id == 0 || id > i64::MAX as u64 {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let Some(obs) = registry()
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .entries
            .remove(&id)
        else {
            return Err(STATUS_REQUEST_ERROR);
        };
        let bytes = if overlapping != 0 {
            encode_changes(&[], 2)?
        } else {
            let after = take_snapshot(
                &obs.roots,
                obs.max_entries,
                Some(&obs.before),
                obs.before_started_unix_sec,
            );
            let (activities, limited) = compute_changes(&obs.roots, &obs.before, &after);
            let notice = if limited { 1 } else { 0 };
            encode_changes(&activities, notice)?
        };
        if bytes.len() > MAX_RESPONSE_BYTES {
            return Err(STATUS_REQUEST_ERROR);
        }
        let owned = bytes.into_boxed_slice();
        let len = owned.len();
        let data = Box::into_raw(owned) as *mut u8;
        // SAFETY: Caller owns output storage and frees via `sx_search_free`.
        unsafe { output.write(SearchBuffer { data, len }) };
        Ok(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

fn decode_roots(bytes: &[u8]) -> Result<Vec<String>, i32> {
    if bytes.len() < 8 {
        return Err(STATUS_COMPATIBILITY);
    }
    let magic = u32::from_le_bytes(bytes[0..4].try_into().unwrap());
    let count = u32::from_le_bytes(bytes[4..8].try_into().unwrap()) as usize;
    if magic != MAGIC || count > MAX_ROOTS {
        return Err(STATUS_COMPATIBILITY);
    }
    let mut at = 8usize;
    let mut roots = Vec::with_capacity(count);
    for _ in 0..count {
        if at + 4 > bytes.len() {
            return Err(STATUS_COMPATIBILITY);
        }
        let unit_len = u32::from_le_bytes(bytes[at..at + 4].try_into().unwrap()) as usize;
        at += 4;
        let byte_len = unit_len.checked_mul(2).ok_or(STATUS_COMPATIBILITY)?;
        if at + byte_len > bytes.len() {
            return Err(STATUS_COMPATIBILITY);
        }
        let mut root = String::with_capacity(unit_len);
        for ch in char::decode_utf16(
            bytes[at..at + byte_len]
                .chunks_exact(2)
                .map(|chunk| u16::from_le_bytes([chunk[0], chunk[1]])),
        ) {
            root.push(ch.map_err(|_| STATUS_COMPATIBILITY)?);
        }
        at += byte_len;
        roots.push(root);
    }
    if at != bytes.len() {
        return Err(STATUS_COMPATIBILITY);
    }
    Ok(roots)
}

fn take_snapshot(
    roots: &[String],
    max_entries: usize,
    previous: Option<&Snapshot>,
    before_started_unix_sec: i64,
) -> Snapshot {
    let mut state = SnapshotBuilder {
        order: Vec::new(),
        files: HashMap::new(),
        visited: HashMap::new(),
        complete_roots: HashSet::new(),
        entries: 0,
        max_entries,
        remaining_hash: MAX_HASH_TOTAL,
        remaining_text: MAX_TEXT_TOTAL,
        limited: false,
        deadline: Instant::now() + Duration::from_millis(DEADLINE_MS),
        scratch: [0u8; 8192],
        previous,
        before_started_unix_sec,
    };
    for root in roots {
        if state.scan(root, 0, None) {
            state.complete_roots.insert(Arc::from(root.as_str()));
        }
    }
    Snapshot {
        order: state.order,
        files: state.files,
        complete_roots: state.complete_roots,
        limited: state.limited,
    }
}

struct SnapshotBuilder<'a> {
    order: Vec<Arc<str>>,
    files: HashMap<Arc<str>, FileState>,
    visited: HashMap<Arc<str>, bool>,
    complete_roots: HashSet<Arc<str>>,
    entries: usize,
    max_entries: usize,
    remaining_hash: u64,
    remaining_text: usize,
    limited: bool,
    deadline: Instant,
    scratch: [u8; 8192],
    previous: Option<&'a Snapshot>,
    before_started_unix_sec: i64,
}

impl<'a> SnapshotBuilder<'a> {
    fn scan(&mut self, path_str: &str, depth: usize, known_type: Option<fs::FileType>) -> bool {
        if let Some(&cached) = self.visited.get(path_str) {
            return cached;
        }
        self.entries += 1;
        if self.entries > self.max_entries || depth > MAX_DEPTH || Instant::now() > self.deadline {
            self.limited = true;
            return false;
        }
        match self.scan_uncached(path_str, depth, known_type) {
            Some((scanned, key)) => {
                let visited_key = key.unwrap_or_else(|| Arc::from(path_str));
                self.visited.insert(visited_key, scanned);
                scanned
            }
            None => true,
        }
    }

    fn scan_dir(&mut self, path: &Path, depth: usize) -> Option<(bool, Option<Arc<str>>)> {
        let Ok(read_dir) = fs::read_dir(path) else {
            self.limited = true;
            return Some((false, None));
        };
        let mut all = true;
        for entry in read_dir {
            if self.entries >= self.max_entries || Instant::now() > self.deadline {
                self.limited = true;
                all = false;
                break;
            }
            let Ok(entry) = entry else {
                self.limited = true;
                return Some((false, None));
            };
            let child_ft = entry.file_type().ok();
            let child_path = entry.path();
            let Some(child_str) = child_path.to_str() else {
                self.limited = true;
                return Some((false, None));
            };
            if !self.scan(child_str, depth + 1, child_ft) {
                all = false;
            }
        }
        Some((all, None))
    }

    /// Returns `None` for `NotFound` (matching Kotlin's early return before `visited[path]`),
    /// otherwise `Some((scanned, optional_shared_key))`.
    fn scan_uncached(
        &mut self,
        path_str: &str,
        depth: usize,
        known_type: Option<fs::FileType>,
    ) -> Option<(bool, Option<Arc<str>>)> {
        let path = Path::new(path_str);
        if let Some(ft) = known_type {
            if ft.is_symlink() {
                self.limited = true;
                return Some((false, None));
            }
            if ft.is_dir() {
                return self.scan_dir(path, depth);
            }
            if !ft.is_file() {
                return Some((true, None));
            }
        }
        let meta = match fs::symlink_metadata(path) {
            Ok(meta) => meta,
            Err(err) if err.kind() == ErrorKind::NotFound => return None,
            Err(_) => {
                self.limited = true;
                return Some((false, None));
            }
        };
        if meta.file_type().is_symlink() {
            self.limited = true;
            return Some((false, None));
        }
        if meta.is_dir() {
            return self.scan_dir(path, depth);
        }
        if meta.is_file() {
            let size = meta.len();
            let start_mtime = mtime_stamp(&meta);
            let start_id = file_identity(&meta);
            let mut digest: Option<[u8; 32]> = None;
            let mut text_utf8: Option<Vec<u8>> = None;
            let mut text_budget_used = 0usize;

            // Racily-clean-safe fast path: on the `after` snapshot, if an untouched file has the
            // same (size, mtime, dev/ino) and its mtime is strictly older than `begin() - 2s`,
            // skip reopening, reading, and re-hashing SHA-256.
            let reused = self.previous.and_then(|prev| {
                let prior = prev.files.get(path_str)?;
                if prior.digest.is_some()
                    && prior.size == size
                    && prior.mtime == start_mtime
                    && prior.identity.is_some()
                    && prior.identity == start_id
                    && is_strictly_older_than_guard(prior.mtime, self.before_started_unix_sec)
                    && size <= MAX_HASH_FILE
                    && size <= self.remaining_hash
                {
                    Some(prior)
                } else {
                    None
                }
            });

            if let Some(prior) = reused {
                self.remaining_hash -= size;
                if prior.text_budget_used <= self.remaining_text {
                    self.remaining_text -= prior.text_budget_used;
                    text_budget_used = prior.text_budget_used;
                }
                digest = prior.digest;
            } else if size <= MAX_HASH_FILE && size <= self.remaining_hash {
                let Ok(mut file) = File::open(path) else {
                    self.limited = true;
                    return Some((false, None));
                };
                let mut hasher = Sha256::new();
                let mut capture =
                    if size <= MAX_TEXT_FILE as u64 && (size as usize) <= self.remaining_text {
                        Some(Vec::with_capacity(size as usize))
                    } else {
                        None
                    };
                let mut read_total = 0u64;
                loop {
                    let count = match file.read(&mut self.scratch) {
                        Ok(0) => break,
                        Ok(n) => n,
                        Err(err) if err.kind() == ErrorKind::Interrupted => continue,
                        Err(_) => {
                            self.limited = true;
                            return Some((false, None));
                        }
                    };
                    read_total += count as u64;
                    if read_total > size
                        || read_total > self.remaining_hash
                        || Instant::now() > self.deadline
                    {
                        self.limited = true;
                        return Some((false, None));
                    }
                    hasher.update(&self.scratch[..count]);
                    if let Some(buf) = capture.as_mut() {
                        buf.extend_from_slice(&self.scratch[..count]);
                    }
                }
                self.remaining_hash -= read_total;
                if let Ok(end) = fs::symlink_metadata(path)
                    && read_total == size
                    && end.len() == size
                    && mtime_stamp(&end) == start_mtime
                    && file_identity(&end) == start_id
                {
                    digest = Some(hasher.finalize());
                    if let Some(bytes) = capture {
                        text_budget_used = bytes.len();
                        self.remaining_text -= bytes.len();
                        if memchr(0, &bytes).is_none() && std::str::from_utf8(&bytes).is_ok() {
                            text_utf8 = Some(bytes);
                        }
                    }
                } else {
                    self.limited = true;
                }
            } else {
                self.limited = true;
            }

            let state = FileState {
                size,
                mtime: start_mtime,
                digest,
                text_utf8,
                identity: start_id,
                text_budget_used,
            };
            if let Some(existing) = self.files.get_mut(path_str) {
                *existing = state;
                return Some((true, None));
            }
            let key: Arc<str> = Arc::from(path_str);
            self.order.push(Arc::clone(&key));
            self.files.insert(Arc::clone(&key), state);
            return Some((true, Some(key)));
        }
        Some((true, None))
    }
}

struct ActivityRecord {
    path: String,
    kind: u32,
    added_lines: Option<i32>,
    removed_lines: Option<i32>,
    size_bytes: Option<u64>,
    previous_path: Option<String>,
}

fn is_under_complete_root(roots: &[String], path: &str, snapshot: &Snapshot) -> bool {
    roots.iter().any(|root| {
        snapshot.complete_roots.contains(root.as_str())
            && (path == root
                || (path.len() > root.len()
                    && path.starts_with(root)
                    && matches!(path.as_bytes().get(root.len()), Some(b'/' | b'\\'))))
    })
}

fn compute_changes(
    roots: &[String],
    old: &Snapshot,
    new: &Snapshot,
) -> (Vec<ActivityRecord>, bool) {
    let mut keys: Vec<&str> = Vec::with_capacity(old.order.len() + new.order.len());
    for k in &old.order {
        keys.push(k.as_ref());
    }
    for k in &new.order {
        if !old.files.contains_key(k.as_ref()) {
            keys.push(k.as_ref());
        }
    }

    let mut activities: Vec<ActivityRecord> = Vec::new();
    let mut deleted_indices: Vec<usize> = Vec::new();
    let mut created_indices: Vec<usize> = Vec::new();
    for path in keys {
        let first = old.files.get(path);
        let last = new.files.get(path);
        let kind = match (first, last) {
            (None, Some(_)) if is_under_complete_root(roots, path, old) => KIND_CREATED,
            (Some(_), None) if is_under_complete_root(roots, path, new) => KIND_DELETED,
            (Some(a), Some(b))
                if a.size != b.size
                    || matches!((a.digest, b.digest), (Some(da), Some(db)) if da != db) =>
            {
                KIND_MODIFIED
            }
            _ => continue,
        };
        let before_text = match first {
            None => Some(&[][..]),
            Some(s) => s.text_utf8.as_deref(),
        };
        let after_text = match last {
            None => Some(&[][..]),
            Some(s) => s.text_utf8.as_deref(),
        };
        let counts = activity_line_counts(before_text, after_text);
        let idx = activities.len();
        if kind == KIND_DELETED {
            deleted_indices.push(idx);
        } else if kind == KIND_CREATED {
            created_indices.push(idx);
        }
        activities.push(ActivityRecord {
            path: path.to_owned(),
            kind,
            added_lines: counts.map(|(a, _)| a),
            removed_lines: counts.map(|(_, r)| r),
            size_bytes: last.map(|s| s.size),
            previous_path: None,
        });
    }

    if !deleted_indices.is_empty() && !created_indices.is_empty() {
        let mut deleted_id_counts: HashMap<FileIdentity, u32> =
            HashMap::with_capacity(deleted_indices.len());
        for &d_idx in &deleted_indices {
            if let Some(id) = old.files[activities[d_idx].path.as_str()].identity {
                *deleted_id_counts.entry(id).or_insert(0) += 1;
            }
        }
        let mut created_by_sig: HashMap<(FileIdentity, [u8; 32]), Option<usize>> =
            HashMap::with_capacity(created_indices.len());
        for &c_idx in &created_indices {
            let state = &new.files[activities[c_idx].path.as_str()];
            if let (Some(id), Some(digest)) = (state.identity, state.digest) {
                created_by_sig
                    .entry((id, digest))
                    .and_modify(|slot| *slot = None)
                    .or_insert(Some(c_idx));
            }
        }

        let mut removed = vec![false; activities.len()];
        let mut any_moved = false;
        for &d_idx in &deleted_indices {
            let first = &old.files[activities[d_idx].path.as_str()];
            let (Some(first_id), Some(first_digest)) = (first.identity, first.digest) else {
                continue;
            };
            if deleted_id_counts.get(&first_id).copied() != Some(1) {
                continue;
            }
            let Some(Some(c_idx)) = created_by_sig.get(&(first_id, first_digest)).copied() else {
                continue;
            };
            let source_path = std::mem::take(&mut activities[d_idx].path);
            removed[d_idx] = true;
            any_moved = true;
            let target = &mut activities[c_idx];
            target.kind = KIND_MOVED;
            target.previous_path = Some(source_path);
            target.added_lines = None;
            target.removed_lines = None;
        }
        if any_moved {
            let mut idx = 0usize;
            activities.retain(|_| {
                let keep = !removed[idx];
                idx += 1;
                keep
            });
        }
    }

    (activities, old.limited || new.limited)
}

fn activity_line_counts(before: Option<&[u8]>, after: Option<&[u8]>) -> Option<(i32, i32)> {
    let (before, after) = (before?, after?);
    if before.len() > MAX_TEXT_FILE
        || after.len() > MAX_TEXT_FILE
        || before.contains(&0)
        || after.contains(&0)
    {
        return None;
    }
    if before == after {
        return Some((0, 0));
    }
    let old_ends = activity_line_ends(before)?;
    let new_ends = activity_line_ends(after)?;
    let equal_line = |old_idx: usize, new_idx: usize| -> bool {
        let old_start = if old_idx == 0 {
            0
        } else {
            old_ends[old_idx - 1]
        };
        let new_start = if new_idx == 0 {
            0
        } else {
            new_ends[new_idx - 1]
        };
        before[old_start..old_ends[old_idx]] == after[new_start..new_ends[new_idx]]
    };
    let mut first = 0usize;
    while first < old_ends.len() && first < new_ends.len() && equal_line(first, first) {
        first += 1;
    }
    let mut old_last = old_ends.len();
    let mut new_last = new_ends.len();
    while old_last > first && new_last > first && equal_line(old_last - 1, new_last - 1) {
        old_last -= 1;
        new_last -= 1;
    }
    Some(((new_last - first) as i32, (old_last - first) as i32))
}

fn activity_line_ends(bytes: &[u8]) -> Option<Vec<usize>> {
    if bytes.is_empty() {
        return Some(Vec::new());
    }
    let mut ends = Vec::with_capacity((bytes.len() / 48).clamp(8, 256).min(ACTIVITY_LINE_LIMIT));
    let mut index = 0usize;
    let mut last_end = 0usize;
    while let Some(rel) = memchr2(b'\r', b'\n', &bytes[index..]) {
        let hit = index + rel;
        let b = bytes[hit];
        index = hit + 1;
        if b == b'\r' && bytes.get(index) == Some(&b'\n') {
            index += 1;
        }
        if ends.len() >= ACTIVITY_LINE_LIMIT {
            return None;
        }
        ends.push(index);
        last_end = index;
    }
    if last_end < bytes.len() {
        if ends.len() >= ACTIVITY_LINE_LIMIT {
            return None;
        }
        ends.push(bytes.len());
    }
    Some(ends)
}

fn put_utf16_str(out: &mut Vec<u8>, s: &str) {
    if s.is_ascii() {
        let bytes = s.as_bytes();
        out.extend_from_slice(&(bytes.len() as u32).to_le_bytes());
        let old = out.len();
        out.resize(old + bytes.len() * 2, 0);
        for (pair, &b) in out[old..].chunks_exact_mut(2).zip(bytes.iter()) {
            pair[0] = b;
        }
        return;
    }
    let unit_len = s.encode_utf16().count();
    out.extend_from_slice(&(unit_len as u32).to_le_bytes());
    out.reserve(unit_len * 2);
    let mut buf = [0u8; 64];
    let mut buf_len = 0usize;
    for u in s.encode_utf16() {
        let le = u.to_le_bytes();
        buf[buf_len] = le[0];
        buf[buf_len + 1] = le[1];
        buf_len += 2;
        if buf_len == buf.len() {
            out.extend_from_slice(&buf);
            buf_len = 0;
        }
    }
    if buf_len > 0 {
        out.extend_from_slice(&buf[..buf_len]);
    }
}

fn put_opt_utf16_str(out: &mut Vec<u8>, s: Option<&str>) {
    match s {
        None => out.extend_from_slice(&u32::MAX.to_le_bytes()),
        Some(text) => put_utf16_str(out, text),
    }
}

fn encode_changes(activities: &[ActivityRecord], notice_code: u32) -> Result<Vec<u8>, i32> {
    let mut out = Vec::with_capacity(64 + activities.len() * 96);
    out.extend_from_slice(&MAGIC.to_le_bytes());
    out.extend_from_slice(&notice_code.to_le_bytes());
    out.extend_from_slice(&(activities.len() as u32).to_le_bytes());
    for item in activities {
        out.extend_from_slice(&item.kind.to_le_bytes());
        out.extend_from_slice(&item.added_lines.unwrap_or(-1).to_le_bytes());
        out.extend_from_slice(&item.removed_lines.unwrap_or(-1).to_le_bytes());
        let size = item.size_bytes.map_or(-1i64, |v| v as i64);
        out.extend_from_slice(&size.to_le_bytes());
        put_utf16_str(&mut out, &item.path);
        put_opt_utf16_str(&mut out, item.previous_path.as_deref());
        if out.len() > MAX_RESPONSE_BYTES {
            return Err(STATUS_REQUEST_ERROR);
        }
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn activity_line_counts_and_changes_capture_writes_edits_deletes_and_limits() {
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("suixing_obs_test_{nanos}"));
        fs::create_dir_all(&dir).unwrap();
        let edited = dir.join("edited.txt");
        let deleted = dir.join("deleted.txt");
        let unchanged = dir.join("unchanged.txt");
        fs::write(&edited, "before\n").unwrap();
        fs::write(&deleted, "remove\n").unwrap();
        fs::write(&unchanged, "same\n").unwrap();

        let roots = vec![dir.to_str().unwrap().to_owned()];
        let before_sec = now_unix_sec();
        let before = take_snapshot(&roots, 512, None, 0);
        fs::write(&edited, "after\nextra\n").unwrap();
        fs::remove_file(&deleted).unwrap();
        fs::write(dir.join("copy.txt"), "same\n").unwrap();
        let after = take_snapshot(&roots, 512, Some(&before), before_sec);
        let (activities, limited) = compute_changes(&roots, &before, &after);
        assert!(!limited);
        let edited_act = activities
            .iter()
            .find(|a| a.path.ends_with("edited.txt"))
            .unwrap();
        assert_eq!(edited_act.kind, KIND_MODIFIED);
        assert_eq!(edited_act.added_lines, Some(2));
        assert_eq!(edited_act.removed_lines, Some(1));
        assert!(
            activities
                .iter()
                .any(|a| a.path.ends_with("deleted.txt") && a.kind == KIND_DELETED)
        );
        assert!(
            activities
                .iter()
                .any(|a| a.path.ends_with("copy.txt") && a.kind == KIND_CREATED)
        );

        // Same-size rapid edit within racily-clean window must still be detected by SHA-256.
        let rapid_before_sec = now_unix_sec();
        let rapid_before = take_snapshot(&roots, 512, None, 0);
        fs::write(&unchanged, "diff\n").unwrap();
        let rapid_after = take_snapshot(&roots, 512, Some(&rapid_before), rapid_before_sec);
        let (rapid_acts, rapid_limited) = compute_changes(&roots, &rapid_before, &rapid_after);
        assert!(!rapid_limited);
        assert!(
            rapid_acts
                .iter()
                .any(|a| a.path.ends_with("unchanged.txt") && a.kind == KIND_MODIFIED)
        );

        // Bounded scan limit must not emit false additions/deletions.
        let before_small = take_snapshot(&roots, 1, None, 0);
        fs::write(dir.join("new_under_limit.txt"), "hi").unwrap();
        let after_small = take_snapshot(&roots, 1, Some(&before_small), now_unix_sec());
        let (bounded_acts, bounded_limited) = compute_changes(&roots, &before_small, &after_small);
        assert!(bounded_limited);
        assert!(bounded_acts.is_empty());

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn rename_and_ambiguous_identity_preserve_exact_semantics() {
        let dir_str = "/work".to_owned();
        let digest_a = [0x11u8; 32];
        let digest_b = [0x22u8; 32];
        let id1 = FileIdentity { dev: 1, ino: 100 };
        let id2 = FileIdentity { dev: 1, ino: 200 };

        let old_src: Arc<str> = Arc::from("/work/old.txt");
        let dup_del_1: Arc<str> = Arc::from("/work/dup_a.txt");
        let dup_del_2: Arc<str> = Arc::from("/work/dup_b.txt");
        let new_dst: Arc<str> = Arc::from("/work/moved.txt");
        let root_arc: Arc<str> = Arc::from("/work");

        #[cfg(unix)]
        let dummy_mtime = MtimeStamp::Unix(0, 0);
        #[cfg(not(unix))]
        let dummy_mtime = MtimeStamp::System(None);
        let mut old_files = HashMap::new();
        old_files.insert(
            Arc::clone(&old_src),
            FileState {
                size: 10,
                mtime: dummy_mtime,
                digest: Some(digest_a),
                text_utf8: None,
                identity: Some(id1),
                text_budget_used: 0,
            },
        );
        old_files.insert(
            Arc::clone(&dup_del_1),
            FileState {
                size: 5,
                mtime: dummy_mtime,
                digest: Some(digest_b),
                text_utf8: None,
                identity: Some(id2),
                text_budget_used: 0,
            },
        );
        old_files.insert(
            Arc::clone(&dup_del_2),
            FileState {
                size: 5,
                mtime: dummy_mtime,
                digest: Some(digest_b),
                text_utf8: None,
                identity: Some(id2),
                text_budget_used: 0,
            },
        );

        let mut new_files = HashMap::new();
        new_files.insert(
            Arc::clone(&new_dst),
            FileState {
                size: 10,
                mtime: dummy_mtime,
                digest: Some(digest_a),
                text_utf8: None,
                identity: Some(id1),
                text_budget_used: 0,
            },
        );
        new_files.insert(
            Arc::from("/work/dup_created.txt"),
            FileState {
                size: 5,
                mtime: dummy_mtime,
                digest: Some(digest_b),
                text_utf8: None,
                identity: Some(id2),
                text_budget_used: 0,
            },
        );

        let mut roots_set = HashSet::new();
        roots_set.insert(root_arc);
        let old = Snapshot {
            order: vec![old_src, dup_del_1, dup_del_2],
            files: old_files,
            complete_roots: roots_set.clone(),
            limited: false,
        };
        let new = Snapshot {
            order: vec![new_dst, Arc::from("/work/dup_created.txt")],
            files: new_files,
            complete_roots: roots_set,
            limited: false,
        };

        let (acts, limited) = compute_changes(&[dir_str], &old, &new);
        assert!(!limited);
        // old.txt -> moved.txt collapsed into KIND_MOVED with previous_path = "/work/old.txt",
        // while duplicate deleted FileIdentity(id2) stays two KIND_DELETED + one KIND_CREATED.
        assert_eq!(acts.len(), 4);
        assert_eq!(acts[0].kind, KIND_DELETED);
        assert_eq!(acts[1].kind, KIND_DELETED);
        assert_eq!(acts[2].kind, KIND_MOVED);
        assert_eq!(acts[2].path, "/work/moved.txt");
        assert_eq!(acts[2].previous_path.as_deref(), Some("/work/old.txt"));
        assert_eq!(acts[3].kind, KIND_CREATED);
    }
}
