//! Native directory listing (`FilesScreen`) and bounded Top-K file reference suggestions
//! (`FileReference`). Uses `opendir` + `readdir` + relative `fstatat` on Unix/Android so large
//! directories avoid per-entry JVM `Path`/`BasicFileAttributes` allocations and path rebuilds.

use crate::{
    LiteralNeedle, STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer,
    all_ascii_or_caseless_non_ascii, check_cancelled, is_native_case_fold_query, task,
};
use std::cmp::Ordering;
use std::collections::BinaryHeap;
use std::panic::{AssertUnwindSafe, catch_unwind};
#[cfg(any(not(unix), test))]
use std::path::Path;
use std::ptr;
use std::slice;
use std::sync::atomic::AtomicBool;

const MAGIC_LIST: u32 = 0x314C_5853; // "SXL1"
const MAGIC_TOOL_LIST: u32 = 0x324C_5853; // "SXL2"
const MAGIC_SUGGEST: u32 = 0x3152_5853; // "SXR1"
const COMPATIBILITY: i32 = 4;
const MAX_DIR_PATH_BYTES: usize = 4096;
const MAX_QUERY_BYTES: usize = 4096;
const MAX_ENTRIES: usize = 200_000;
const MAX_TOOL_LIST_LIMIT: usize = 1000;
const MAX_SUGGEST_LIMIT: usize = 256;
const MAX_RESPONSE_BYTES: usize = 32 * 1024 * 1024;
const POLL_MASK: usize = 63;

struct ListEntry {
    name: String,
    is_dir: bool,
    size: u64,
    modified_ms: i64,
}

#[inline]
fn ascii_lower_u16(unit: u16) -> u16 {
    if (b'A' as u16..=b'Z' as u16).contains(&unit) {
        unit + 32
    } else {
        unit
    }
}

/// Exact Java `a.lowercase().compareTo(b.lowercase())` parity for strings whose non-ASCII
/// scalars are caseless (ASCII + CJK + symbols + emoji). Compares remaining UTF-16 code units
/// after the common ASCII prefix so supplementary characters (surrogates 0xD800..0xDBFF) sort
/// identically to Java `String.compareTo` against BMP U+E000..U+FFFF.
pub(crate) fn cmp_java_ascii_lowercase(a: &str, b: &str) -> Ordering {
    let ab = a.as_bytes();
    let bb = b.as_bytes();
    let min_len = ab.len().min(bb.len());
    let mut i = 0usize;
    while i < min_len {
        let ca = ab[i];
        let cb = bb[i];
        if ca >= 0x80 || cb >= 0x80 {
            return a[i..]
                .encode_utf16()
                .map(ascii_lower_u16)
                .cmp(b[i..].encode_utf16().map(ascii_lower_u16));
        }
        let ord = ca.to_ascii_lowercase().cmp(&cb.to_ascii_lowercase());
        if ord != Ordering::Equal {
            return ord;
        }
        i += 1;
    }
    ab.len().cmp(&bb.len())
}

#[derive(Eq, PartialEq)]
struct SuggestCandidate {
    name: String,
    is_dir: bool,
    order: usize,
}

/// Ordered worst-first so a `BinaryHeap<SuggestCandidate>` tracks the current Top-K cutoff at
/// `peek()`. Better candidates are: directories first, then smaller `cmp_java_ascii_lowercase`,
/// then earlier enumeration `order`.
impl Ord for SuggestCandidate {
    fn cmp(&self, other: &Self) -> Ordering {
        // Reversed: larger in `Ord` means WORSE (evicted first from max-heap).
        self.is_dir
            .cmp(&other.is_dir)
            .reverse()
            .then_with(|| cmp_java_ascii_lowercase(&self.name, &other.name))
            .then_with(|| self.order.cmp(&other.order))
    }
}

impl PartialOrd for SuggestCandidate {
    fn partial_cmp(&self, other: &Self) -> Option<Ordering> {
        Some(self.cmp(other))
    }
}

#[cfg(unix)]
struct DirGuard(*mut libc::DIR);

#[cfg(unix)]
impl Drop for DirGuard {
    fn drop(&mut self) {
        if !self.0.is_null() {
            // SAFETY: `self.0` was returned by a successful `opendir` and closed exactly once.
            unsafe { libc::closedir(self.0) };
        }
    }
}

#[cfg(unix)]
fn read_dir_entries(
    dir_path: &str,
    allow_native_sort: bool,
    cancelled: &AtomicBool,
) -> Result<(Vec<ListEntry>, bool), i32> {
    use std::ffi::{CStr, CString};

    let c_path = CString::new(dir_path).map_err(|_| COMPATIBILITY)?;
    // SAFETY: `c_path` is a NUL-terminated path string.
    let raw_dir = unsafe { libc::opendir(c_path.as_ptr()) };
    if raw_dir.is_null() {
        return Err(COMPATIBILITY);
    }
    let dir = DirGuard(raw_dir);
    // SAFETY: `dir.0` is an open directory stream.
    let dirfd = unsafe { libc::dirfd(dir.0) };
    if dirfd < 0 {
        return Err(COMPATIBILITY);
    }

    let mut entries = Vec::new();
    let mut can_native_sort = allow_native_sort;
    let mut seen = 0usize;

    loop {
        if seen & POLL_MASK == 0 {
            check_cancelled(cancelled)?;
        }
        // SAFETY: `dir.0` is owned exclusively by this synchronous call.
        let dent = unsafe { libc::readdir(dir.0) };
        if dent.is_null() {
            break;
        }
        // SAFETY: `d_name` is NUL-terminated within the valid `dirent` returned by `readdir`.
        let name_cstr = unsafe { CStr::from_ptr((*dent).d_name.as_ptr()) };
        let name_bytes = name_cstr.to_bytes();
        if name_bytes == b"." || name_bytes == b".." {
            continue;
        }
        let Ok(name) = std::str::from_utf8(name_bytes) else {
            return Err(COMPATIBILITY);
        };
        seen += 1;
        if seen > MAX_ENTRIES {
            return Err(COMPATIBILITY);
        }
        if can_native_sort && !all_ascii_or_caseless_non_ascii(name) {
            can_native_sort = false;
        }

        let mut st: libc::stat = unsafe { std::mem::zeroed() };
        // SAFETY: `dirfd` is valid and `d_name` is NUL-terminated. Flag 0 follows symlinks,
        // matching Java `Files.readAttributes(path, BasicFileAttributes::class.java)`.
        let stat_ok = unsafe { libc::fstatat(dirfd, (*dent).d_name.as_ptr(), &mut st, 0) } == 0;
        let (is_dir, size, modified_ms) = if stat_ok {
            let is_dir = ((st.st_mode as u32) & (libc::S_IFMT as u32)) == (libc::S_IFDIR as u32);
            let size = (st.st_size as i64).max(0) as u64;
            let modified_ms = (st.st_mtime as i64)
                .saturating_mul(1000)
                .saturating_add((st.st_mtime_nsec as i64) / 1_000_000);
            (is_dir, size, modified_ms)
        } else {
            // Broken symlink or vanished entry: matches Kotlin `catch (_: IOException)` fallback.
            (false, 0, 0)
        };
        entries.push(ListEntry {
            name: name.to_owned(),
            is_dir,
            size,
            modified_ms,
        });
    }
    check_cancelled(cancelled)?;
    Ok((entries, can_native_sort))
}

#[cfg(not(unix))]
fn read_dir_entries(
    dir_path: &str,
    allow_native_sort: bool,
    cancelled: &AtomicBool,
) -> Result<(Vec<ListEntry>, bool), i32> {
    use std::fs;
    use std::time::UNIX_EPOCH;

    let read_dir = fs::read_dir(Path::new(dir_path)).map_err(|_| COMPATIBILITY)?;
    let mut entries = Vec::new();
    let mut can_native_sort = allow_native_sort;
    let mut seen = 0usize;

    for item in read_dir {
        if seen & POLL_MASK == 0 {
            check_cancelled(cancelled)?;
        }
        let Ok(entry) = item else {
            return Err(COMPATIBILITY);
        };
        let os_name = entry.file_name();
        let Some(name) = os_name.to_str() else {
            return Err(COMPATIBILITY);
        };
        seen += 1;
        if seen > MAX_ENTRIES {
            return Err(COMPATIBILITY);
        }
        if can_native_sort && !all_ascii_or_caseless_non_ascii(name) {
            can_native_sort = false;
        }
        let (is_dir, size, modified_ms) = match fs::metadata(entry.path()) {
            Ok(meta) => {
                let modified_ms = meta
                    .modified()
                    .ok()
                    .and_then(|t| {
                        t.duration_since(UNIX_EPOCH)
                            .map(|d| d.as_millis() as i64)
                            .or_else(|e| Ok::<i64, ()>(-(e.duration().as_millis() as i64)))
                            .ok()
                    })
                    .unwrap_or(0);
                (meta.is_dir(), meta.len(), modified_ms)
            }
            Err(_) => (false, 0, 0),
        };
        entries.push(ListEntry {
            name: name.to_owned(),
            is_dir,
            size,
            modified_ms,
        });
    }
    check_cancelled(cancelled)?;
    Ok((entries, can_native_sort))
}

fn list_directory(
    dir_path: &str,
    allow_native_sort: bool,
    cancelled: &AtomicBool,
) -> Result<Vec<u8>, i32> {
    check_cancelled(cancelled)?;
    let (mut entries, can_native_sort) = read_dir_entries(dir_path, allow_native_sort, cancelled)?;
    if can_native_sort && entries.len() > 1 {
        // Rust's `sort_by` is stable: ties keep original directory enumeration order.
        entries.sort_by(|a, b| {
            b.is_dir
                .cmp(&a.is_dir)
                .then_with(|| cmp_java_ascii_lowercase(&a.name, &b.name))
        });
    }
    check_cancelled(cancelled)?;

    let mut total_bytes = 12usize;
    for entry in &entries {
        total_bytes = total_bytes
            .checked_add(1 + 8 + 8 + 4 + entry.name.len())
            .filter(|&n| n <= MAX_RESPONSE_BYTES)
            .ok_or(COMPATIBILITY)?;
    }

    let mut out = Vec::with_capacity(total_bytes);
    out.extend_from_slice(&MAGIC_LIST.to_le_bytes());
    out.extend_from_slice(&u32::from(can_native_sort).to_le_bytes());
    out.extend_from_slice(&(entries.len() as u32).to_le_bytes());
    for (idx, entry) in entries.iter().enumerate() {
        if idx & POLL_MASK == 0 {
            check_cancelled(cancelled)?;
        }
        out.push(u8::from(entry.is_dir));
        out.extend_from_slice(&entry.size.to_le_bytes());
        out.extend_from_slice(&entry.modified_ms.to_le_bytes());
        out.extend_from_slice(&(entry.name.len() as u32).to_le_bytes());
        out.extend_from_slice(entry.name.as_bytes());
    }
    check_cancelled(cancelled)?;
    Ok(out)
}

#[cfg(unix)]
fn suggest_top_entries(
    dir_path: &str,
    query: &str,
    limit: usize,
    cancelled: &AtomicBool,
) -> Result<Vec<SuggestCandidate>, i32> {
    use std::ffi::{CStr, CString};

    let needle = if query.is_empty() {
        None
    } else {
        if !is_native_case_fold_query(query) {
            return Err(COMPATIBILITY);
        }
        Some(LiteralNeedle::new(query, true, cancelled)?)
    };

    let c_path = CString::new(dir_path).map_err(|_| COMPATIBILITY)?;
    // SAFETY: `c_path` is a NUL-terminated path string.
    let raw_dir = unsafe { libc::opendir(c_path.as_ptr()) };
    if raw_dir.is_null() {
        return Err(COMPATIBILITY);
    }
    let dir = DirGuard(raw_dir);
    // SAFETY: `dir.0` is an open directory stream.
    let dirfd = unsafe { libc::dirfd(dir.0) };
    if dirfd < 0 {
        return Err(COMPATIBILITY);
    }

    let mut heap: BinaryHeap<SuggestCandidate> = BinaryHeap::with_capacity(limit + 1);
    let mut order = 0usize;

    loop {
        if order & POLL_MASK == 0 {
            check_cancelled(cancelled)?;
        }
        // SAFETY: `dir.0` is owned exclusively by this call.
        let dent = unsafe { libc::readdir(dir.0) };
        if dent.is_null() {
            break;
        }
        // SAFETY: `d_name` is NUL-terminated within the valid `dirent`.
        let name_cstr = unsafe { CStr::from_ptr((*dent).d_name.as_ptr()) };
        let name_bytes = name_cstr.to_bytes();
        if name_bytes == b"." || name_bytes == b".." {
            continue;
        }
        let Ok(name) = std::str::from_utf8(name_bytes) else {
            return Err(COMPATIBILITY);
        };
        if !all_ascii_or_caseless_non_ascii(name) {
            return Err(COMPATIBILITY);
        }
        let current_order = order;
        order += 1;
        if let Some(ref n) = needle
            && !n.matches(name, cancelled)?
        {
            continue;
        }
        if heap.len() == limit
            && let Some(worst) = heap.peek()
            && worst.is_dir
            && cmp_java_ascii_lowercase(name, &worst.name) != Ordering::Less
        {
            continue;
        }

        let d_type = unsafe { (*dent).d_type };
        let is_dir = match d_type {
            libc::DT_DIR => true,
            libc::DT_REG | libc::DT_FIFO | libc::DT_CHR | libc::DT_BLK | libc::DT_SOCK => false,
            _ => {
                // Symlink or unknown filesystem d_type: follow symlink like `File.isDirectory`.
                let mut st: libc::stat = unsafe { std::mem::zeroed() };
                let stat_ok = unsafe { libc::fstatat(dirfd, (*dent).d_name.as_ptr(), &mut st, 0) } == 0;
                stat_ok
                    && (((st.st_mode as u32) & (libc::S_IFMT as u32)) == (libc::S_IFDIR as u32))
            }
        };

        if heap.len() == limit {
            let worst = heap.peek().expect("non-empty heap");
            let candidate_cmp = is_dir
                .cmp(&worst.is_dir)
                .reverse()
                .then_with(|| cmp_java_ascii_lowercase(name, &worst.name))
                .then_with(|| current_order.cmp(&worst.order));
            if candidate_cmp != Ordering::Less {
                continue;
            }
            heap.pop();
        }
        heap.push(SuggestCandidate {
            name: name.to_owned(),
            is_dir,
            order: current_order,
        });
    }
    check_cancelled(cancelled)?;
    Ok(heap.into_sorted_vec())
}

#[cfg(not(unix))]
fn suggest_top_entries(
    dir_path: &str,
    query: &str,
    limit: usize,
    cancelled: &AtomicBool,
) -> Result<Vec<SuggestCandidate>, i32> {
    use std::fs;

    let needle = if query.is_empty() {
        None
    } else {
        if !is_native_case_fold_query(query) {
            return Err(COMPATIBILITY);
        }
        Some(LiteralNeedle::new(query, true, cancelled)?)
    };

    let read_dir = fs::read_dir(Path::new(dir_path)).map_err(|_| COMPATIBILITY)?;
    let mut heap: BinaryHeap<SuggestCandidate> = BinaryHeap::with_capacity(limit + 1);
    let mut order = 0usize;

    for item in read_dir {
        if order & POLL_MASK == 0 {
            check_cancelled(cancelled)?;
        }
        let Ok(entry) = item else {
            return Err(COMPATIBILITY);
        };
        let os_name = entry.file_name();
        let Some(name) = os_name.to_str() else {
            return Err(COMPATIBILITY);
        };
        if !all_ascii_or_caseless_non_ascii(name) {
            return Err(COMPATIBILITY);
        }
        let current_order = order;
        order += 1;
        if let Some(ref n) = needle
            && !n.matches(name, cancelled)?
        {
            continue;
        }
        if heap.len() == limit
            && let Some(worst) = heap.peek()
            && worst.is_dir
            && cmp_java_ascii_lowercase(name, &worst.name) != Ordering::Less
        {
            continue;
        }
        let is_dir = match entry.file_type().ok() {
            Some(ft) if ft.is_dir() => true,
            Some(ft) if !ft.is_symlink() => false,
            _ => fs::metadata(entry.path()).is_ok_and(|m| m.is_dir()),
        };
        if heap.len() == limit {
            let worst = heap.peek().expect("non-empty heap");
            let candidate_cmp = is_dir
                .cmp(&worst.is_dir)
                .reverse()
                .then_with(|| cmp_java_ascii_lowercase(name, &worst.name))
                .then_with(|| current_order.cmp(&worst.order));
            if candidate_cmp != Ordering::Less {
                continue;
            }
            heap.pop();
        }
        heap.push(SuggestCandidate {
            name: name.to_owned(),
            is_dir,
            order: current_order,
        });
    }
    check_cancelled(cancelled)?;
    Ok(heap.into_sorted_vec())
}

fn suggest_top(
    dir_path: &str,
    query: &str,
    limit: usize,
    cancelled: &AtomicBool,
) -> Result<Vec<u8>, i32> {
    check_cancelled(cancelled)?;
    let items = suggest_top_entries(dir_path, query, limit, cancelled)?;
    let mut total_bytes = 8usize;
    for item in &items {
        total_bytes = total_bytes
            .checked_add(1 + 4 + item.name.len())
            .filter(|&n| n <= MAX_RESPONSE_BYTES)
            .ok_or(COMPATIBILITY)?;
    }
    let mut out = Vec::with_capacity(total_bytes);
    out.extend_from_slice(&MAGIC_SUGGEST.to_le_bytes());
    out.extend_from_slice(&(items.len() as u32).to_le_bytes());
    for item in &items {
        out.push(u8::from(item.is_dir));
        out.extend_from_slice(&(item.name.len() as u32).to_le_bytes());
        out.extend_from_slice(item.name.as_bytes());
    }
    Ok(out)
}

/// Exact Java `String.compareTo` (UTF-16 code unit order) with an ASCII fast path.
fn cmp_java_utf16(a: &str, b: &str) -> Ordering {
    let ab = a.as_bytes();
    let bb = b.as_bytes();
    let min_len = ab.len().min(bb.len());
    let mut i = 0usize;
    while i < min_len {
        let ca = ab[i];
        let cb = bb[i];
        if ca >= 0x80 || cb >= 0x80 {
            return a[i..].encode_utf16().cmp(b[i..].encode_utf16());
        }
        let ord = ca.cmp(&cb);
        if ord != Ordering::Equal {
            return ord;
        }
        i += 1;
    }
    ab.len().cmp(&bb.len())
}

#[inline]
fn is_simple_tool_glob_pattern(pattern: &str) -> bool {
    if !all_ascii_or_caseless_non_ascii(pattern) {
        return false;
    }
    !pattern
        .as_bytes()
        .iter()
        .any(|&b| matches!(b, b'\\' | b'{' | b'}' | b'\r' | b'\n'))
}

#[inline]
fn is_plain_tool_glob_name(name: &str) -> bool {
    if !all_ascii_or_caseless_non_ascii(name) {
        return false;
    }
    !name.as_bytes().iter().any(|&b| matches!(b, b'\r' | b'\n'))
}

/// ASCII case-insensitive `*`/`?` glob matcher over UTF-8 chars (parity with `Glob.nameMatches`
/// for simple patterns on ASCII + caseless non-ASCII strings).
fn simple_name_glob_matches(pattern: &str, name: &str) -> bool {
    if pattern.is_ascii() && name.is_ascii() {
        let pb = pattern.as_bytes();
        let sb = name.as_bytes();
        let (mut pi, mut si) = (0usize, 0usize);
        let mut star: Option<usize> = None;
        let mut match_idx = 0usize;
        while si < sb.len() {
            if pi < pb.len() && pb[pi] == b'*' {
                star = Some(pi);
                pi += 1;
                match_idx = si;
            } else if pi < pb.len()
                && (pb[pi] == b'?' || pb[pi].eq_ignore_ascii_case(&sb[si]))
            {
                pi += 1;
                si += 1;
            } else if let Some(st) = star {
                pi = st + 1;
                match_idx += 1;
                si = match_idx;
            } else {
                return false;
            }
        }
        while pi < pb.len() && pb[pi] == b'*' {
            pi += 1;
        }
        return pi == pb.len();
    }
    let pc: Vec<char> = pattern.chars().collect();
    let sc: Vec<char> = name.chars().collect();
    let (mut pi, mut si) = (0usize, 0usize);
    let mut star: Option<usize> = None;
    let mut match_idx = 0usize;
    while si < sc.len() {
        if pi < pc.len() && pc[pi] == '*' {
            star = Some(pi);
            pi += 1;
            match_idx = si;
        } else if pi < pc.len()
            && (pc[pi] == '?'
                || pc[pi] == sc[si]
                || (pc[pi].is_ascii()
                    && sc[si].is_ascii()
                    && (pc[pi] as u8).eq_ignore_ascii_case(&(sc[si] as u8))))
        {
            pi += 1;
            si += 1;
        } else if let Some(st) = star {
            pi = st + 1;
            match_idx += 1;
            si = match_idx;
        } else {
            return false;
        }
    }
    while pi < pc.len() && pc[pi] == '*' {
        pi += 1;
    }
    pi == pc.len()
}

struct ToolListEntry {
    name: String,
    is_dir: bool,
    size: u64,
}

#[cfg(unix)]
fn read_tool_dir_entries(
    dir_path: &str,
    pattern: Option<&str>,
    include_hidden: bool,
    cancelled: &AtomicBool,
) -> Result<Vec<ToolListEntry>, i32> {
    use std::ffi::{CStr, CString};

    let c_path = CString::new(dir_path).map_err(|_| COMPATIBILITY)?;
    // SAFETY: `c_path` is a NUL-terminated path string.
    let raw_dir = unsafe { libc::opendir(c_path.as_ptr()) };
    if raw_dir.is_null() {
        return Err(COMPATIBILITY);
    }
    let dir = DirGuard(raw_dir);
    // SAFETY: `dir.0` is an open directory stream.
    let dirfd = unsafe { libc::dirfd(dir.0) };
    if dirfd < 0 {
        return Err(COMPATIBILITY);
    }

    let mut entries = Vec::new();
    let mut seen = 0usize;
    loop {
        if seen & POLL_MASK == 0 {
            check_cancelled(cancelled)?;
        }
        // SAFETY: `dir.0` is owned exclusively by this synchronous call.
        let dent = unsafe { libc::readdir(dir.0) };
        if dent.is_null() {
            break;
        }
        // SAFETY: `d_name` is NUL-terminated within the valid `dirent`.
        let name_cstr = unsafe { CStr::from_ptr((*dent).d_name.as_ptr()) };
        let name_bytes = name_cstr.to_bytes();
        if name_bytes == b"." || name_bytes == b".." {
            continue;
        }
        if !include_hidden && name_bytes.first() == Some(&b'.') {
            continue;
        }
        let Ok(name) = std::str::from_utf8(name_bytes) else {
            return Err(COMPATIBILITY);
        };
        seen += 1;
        if seen > MAX_ENTRIES {
            return Err(COMPATIBILITY);
        }
        if let Some(pat) = pattern {
            if !is_plain_tool_glob_name(name) {
                return Err(COMPATIBILITY);
            }
            if !simple_name_glob_matches(pat, name) {
                continue;
            }
        }

        let mut st: libc::stat = unsafe { std::mem::zeroed() };
        // SAFETY: `dirfd` is valid and `d_name` is NUL-terminated. Flag 0 follows symlinks,
        // matching Java `File.isDirectory()` and `File.length()`.
        let stat_ok = unsafe { libc::fstatat(dirfd, (*dent).d_name.as_ptr(), &mut st, 0) } == 0;
        let (is_dir, size) = if stat_ok {
            let is_dir = ((st.st_mode as u32) & (libc::S_IFMT as u32)) == (libc::S_IFDIR as u32);
            let size = if is_dir {
                0
            } else {
                (st.st_size as i64).max(0) as u64
            };
            (is_dir, size)
        } else {
            (false, 0)
        };
        entries.push(ToolListEntry {
            name: name.to_owned(),
            is_dir,
            size,
        });
    }
    check_cancelled(cancelled)?;
    Ok(entries)
}

#[cfg(not(unix))]
fn read_tool_dir_entries(
    dir_path: &str,
    pattern: Option<&str>,
    include_hidden: bool,
    cancelled: &AtomicBool,
) -> Result<Vec<ToolListEntry>, i32> {
    use std::fs;

    let read_dir = fs::read_dir(Path::new(dir_path)).map_err(|_| COMPATIBILITY)?;
    let mut entries = Vec::new();
    let mut seen = 0usize;
    for item in read_dir {
        if seen & POLL_MASK == 0 {
            check_cancelled(cancelled)?;
        }
        let Ok(entry) = item else {
            return Err(COMPATIBILITY);
        };
        let os_name = entry.file_name();
        let Some(name) = os_name.to_str() else {
            return Err(COMPATIBILITY);
        };
        if !include_hidden && name.starts_with('.') {
            continue;
        }
        seen += 1;
        if seen > MAX_ENTRIES {
            return Err(COMPATIBILITY);
        }
        if let Some(pat) = pattern {
            if !is_plain_tool_glob_name(name) {
                return Err(COMPATIBILITY);
            }
            if !simple_name_glob_matches(pat, name) {
                continue;
            }
        }
        let (is_dir, size) = match fs::metadata(entry.path()) {
            Ok(meta) => {
                let is_dir = meta.is_dir();
                (is_dir, if is_dir { 0 } else { meta.len() })
            }
            Err(_) => (false, 0),
        };
        entries.push(ToolListEntry {
            name: name.to_owned(),
            is_dir,
            size,
        });
    }
    check_cancelled(cancelled)?;
    Ok(entries)
}

fn list_tool_directory(
    dir_path: &str,
    pattern: Option<&str>,
    include_hidden: bool,
    limit: usize,
    cancelled: &AtomicBool,
) -> Result<Vec<u8>, i32> {
    check_cancelled(cancelled)?;
    if let Some(pat) = pattern
        && !is_simple_tool_glob_pattern(pat)
    {
        return Err(COMPATIBILITY);
    }
    let mut entries = read_tool_dir_entries(dir_path, pattern, include_hidden, cancelled)?;
    let total_matched = entries.len();
    if entries.len() > 1 {
        entries.sort_by(|a, b| {
            b.is_dir
                .cmp(&a.is_dir)
                .then_with(|| cmp_java_utf16(&a.name, &b.name))
        });
    }
    check_cancelled(cancelled)?;
    let shown = total_matched.min(limit);
    let mut total_bytes = 12usize;
    for entry in &entries[..shown] {
        total_bytes = total_bytes
            .checked_add(1 + 8 + 4 + entry.name.len())
            .filter(|&n| n <= MAX_RESPONSE_BYTES)
            .ok_or(COMPATIBILITY)?;
    }
    let mut out = Vec::with_capacity(total_bytes);
    out.extend_from_slice(&MAGIC_TOOL_LIST.to_le_bytes());
    out.extend_from_slice(&(total_matched as u32).to_le_bytes());
    out.extend_from_slice(&(shown as u32).to_le_bytes());
    for entry in &entries[..shown] {
        out.push(u8::from(entry.is_dir));
        out.extend_from_slice(&entry.size.to_le_bytes());
        out.extend_from_slice(&(entry.name.len() as u32).to_le_bytes());
        out.extend_from_slice(entry.name.as_bytes());
    }
    Ok(out)
}

/// # Safety
/// `dir_path` (`dir_len` UTF-8 bytes), `pattern` (`pattern_len` UTF-8 bytes when non-empty), and
/// `output` must remain valid for the duration of this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_file_list_tool_dir(
    id: u64,
    dir_path: *const u8,
    dir_len: usize,
    pattern: *const u8,
    pattern_len: usize,
    include_hidden: bool,
    limit: u32,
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
    if dir_path.is_null()
        || dir_len == 0
        || dir_len > MAX_DIR_PATH_BYTES
        || (pattern_len != 0 && pattern.is_null())
        || pattern_len > MAX_QUERY_BYTES
        || !(1..=MAX_TOOL_LIST_LIMIT as u32).contains(&limit)
    {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let cancelled = task(id).ok_or(STATUS_REQUEST_ERROR)?;
        check_cancelled(&cancelled)?;
        let dir_raw = unsafe { slice::from_raw_parts(dir_path, dir_len) };
        let path = std::str::from_utf8(dir_raw).map_err(|_| COMPATIBILITY)?;
        if path.contains('\0') {
            return Err(COMPATIBILITY);
        }
        let pat = if pattern_len == 0 {
            None
        } else {
            let pat_raw = unsafe { slice::from_raw_parts(pattern, pattern_len) };
            let pat_str = std::str::from_utf8(pat_raw).map_err(|_| COMPATIBILITY)?;
            if pat_str.is_empty() { None } else { Some(pat_str) }
        };
        let bytes = list_tool_directory(path, pat, include_hidden, limit as usize, &cancelled)?;
        let owned = bytes.into_boxed_slice();
        let len = owned.len();
        let data = Box::into_raw(owned) as *mut u8;
        unsafe { output.write(SearchBuffer { data, len }) };
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

/// # Safety
/// `dir_path` must point to `dir_len` readable UTF-8 bytes and `output` must be writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_file_list_dir(
    id: u64,
    dir_path: *const u8,
    dir_len: usize,
    allow_native_sort: bool,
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
    if dir_path.is_null() || dir_len == 0 || dir_len > MAX_DIR_PATH_BYTES {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let cancelled = task(id).ok_or(STATUS_REQUEST_ERROR)?;
        check_cancelled(&cancelled)?;
        let raw = unsafe { slice::from_raw_parts(dir_path, dir_len) };
        let path = std::str::from_utf8(raw).map_err(|_| COMPATIBILITY)?;
        if path.contains('\0') {
            return Err(COMPATIBILITY);
        }
        let bytes = list_directory(path, allow_native_sort, &cancelled)?;
        let owned = bytes.into_boxed_slice();
        let len = owned.len();
        let data = Box::into_raw(owned) as *mut u8;
        unsafe { output.write(SearchBuffer { data, len }) };
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

/// # Safety
/// `dir_path` (`dir_len` UTF-8 bytes), `query` (`query_len` UTF-8 bytes when non-empty), and
/// `output` must remain valid for the duration of this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_file_suggest_top(
    id: u64,
    dir_path: *const u8,
    dir_len: usize,
    query: *const u8,
    query_len: usize,
    limit: u32,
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
    if dir_path.is_null()
        || dir_len == 0
        || dir_len > MAX_DIR_PATH_BYTES
        || (query_len != 0 && query.is_null())
        || query_len > MAX_QUERY_BYTES
        || !(1..=MAX_SUGGEST_LIMIT as u32).contains(&limit)
    {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let cancelled = task(id).ok_or(STATUS_REQUEST_ERROR)?;
        check_cancelled(&cancelled)?;
        let dir_raw = unsafe { slice::from_raw_parts(dir_path, dir_len) };
        let path = std::str::from_utf8(dir_raw).map_err(|_| COMPATIBILITY)?;
        if path.contains('\0') {
            return Err(COMPATIBILITY);
        }
        let q_raw = if query_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(query, query_len) }
        };
        let q = std::str::from_utf8(q_raw).map_err(|_| COMPATIBILITY)?;
        let bytes = suggest_top(path, q, limit as usize, &cancelled)?;
        let owned = bytes.into_boxed_slice();
        let len = owned.len();
        let data = Box::into_raw(owned) as *mut u8;
        unsafe { output.write(SearchBuffer { data, len }) };
        Ok(())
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
    use std::fs;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn temp_dir(tag: &str) -> std::path::PathBuf {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("sx-file-list-{tag}-{nonce}"));
        fs::create_dir_all(&dir).expect("create temp dir");
        dir
    }

    fn decode_list(buf: &[u8]) -> (bool, Vec<(String, bool, u64, i64)>) {
        assert_eq!(u32::from_le_bytes(buf[0..4].try_into().unwrap()), MAGIC_LIST);
        let sorted = u32::from_le_bytes(buf[4..8].try_into().unwrap()) != 0;
        let count = u32::from_le_bytes(buf[8..12].try_into().unwrap()) as usize;
        let mut at = 12usize;
        let mut out = Vec::with_capacity(count);
        for _ in 0..count {
            let is_dir = buf[at] != 0;
            at += 1;
            let size = u64::from_le_bytes(buf[at..at + 8].try_into().unwrap());
            at += 8;
            let modified = i64::from_le_bytes(buf[at..at + 8].try_into().unwrap());
            at += 8;
            let len = u32::from_le_bytes(buf[at..at + 4].try_into().unwrap()) as usize;
            at += 4;
            let name = std::str::from_utf8(&buf[at..at + len]).unwrap().to_owned();
            at += len;
            out.push((name, is_dir, size, modified));
        }
        assert_eq!(at, buf.len());
        (sorted, out)
    }

    fn decode_suggest(buf: &[u8]) -> Vec<(String, bool)> {
        assert_eq!(
            u32::from_le_bytes(buf[0..4].try_into().unwrap()),
            MAGIC_SUGGEST
        );
        let count = u32::from_le_bytes(buf[4..8].try_into().unwrap()) as usize;
        let mut at = 8usize;
        let mut out = Vec::with_capacity(count);
        for _ in 0..count {
            let is_dir = buf[at] != 0;
            at += 1;
            let len = u32::from_le_bytes(buf[at..at + 4].try_into().unwrap()) as usize;
            at += 4;
            let name = std::str::from_utf8(&buf[at..at + len]).unwrap().to_owned();
            at += len;
            out.push((name, is_dir));
        }
        assert_eq!(at, buf.len());
        out
    }

    #[test]
    fn java_utf16_ascii_lowercase_order_matches_supplementary_vs_bmp_high() {
        // Emoji U+1F600 (UTF-16 lead surrogate 0xD83D) sorts BEFORE fullwidth U+FF01 (0xFF01) in Java.
        assert_eq!(
            cmp_java_ascii_lowercase("😀.txt", "！.txt"),
            Ordering::Less
        );
        assert_eq!(cmp_java_ascii_lowercase("Alpha", "alpha"), Ordering::Equal);
        assert_eq!(cmp_java_ascii_lowercase("alpha", "Beta"), Ordering::Less);
        assert_eq!(cmp_java_ascii_lowercase("中文A", "中文b"), Ordering::Less);
    }

    #[test]
    fn list_directory_sorts_directories_first_and_flags_cased_non_ascii_for_kotlin_sort() {
        let dir = temp_dir("sort");
        fs::create_dir(dir.join("ZebraDir")).unwrap();
        fs::create_dir(dir.join("alphaDir")).unwrap();
        fs::write(dir.join("report.txt"), b"hello").unwrap();
        fs::write(dir.join("Backup.log"), b"123456789").unwrap();
        fs::write(dir.join("中文说明.md"), b"doc").unwrap();

        let never = AtomicBool::new(false);
        let raw = list_directory(dir.to_str().unwrap(), true, &never).unwrap();
        let (sorted, rows) = decode_list(&raw);
        assert!(sorted);
        let names: Vec<(&str, bool)> = rows.iter().map(|r| (r.0.as_str(), r.1)).collect();
        assert_eq!(
            names,
            vec![
                ("alphaDir", true),
                ("ZebraDir", true),
                ("Backup.log", false),
                ("report.txt", false),
                ("中文说明.md", false),
            ]
        );
        assert_eq!(rows[2].2, 9);
        assert_eq!(rows[3].2, 5);

        // Adding a cased non-ASCII filename still returns all metadata natively with sorted=false.
        fs::write(dir.join("Äudit.txt"), b"de").unwrap();
        let raw_cased = list_directory(dir.to_str().unwrap(), true, &never).unwrap();
        let (sorted_cased, rows_cased) = decode_list(&raw_cased);
        assert!(!sorted_cased);
        assert_eq!(rows_cased.len(), 6);

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn suggest_top_filters_prefers_directories_and_respects_limit_and_fallback() {
        let dir = temp_dir("suggest");
        for i in 0..30 {
            fs::write(dir.join(format!("file-{i:02}.txt")), b"x").unwrap();
        }
        fs::create_dir(dir.join("zz-folder")).unwrap();
        fs::create_dir(dir.join("aa-folder")).unwrap();
        fs::write(dir.join("中文Report.txt"), b"r").unwrap();

        let never = AtomicBool::new(false);
        let raw = suggest_top(dir.to_str().unwrap(), "", 24, &never).unwrap();
        let items = decode_suggest(&raw);
        assert_eq!(items.len(), 24);
        assert_eq!(items[0], ("aa-folder".to_string(), true));
        assert_eq!(items[1], ("zz-folder".to_string(), true));
        assert_eq!(items[2], ("file-00.txt".to_string(), false));
        assert_eq!(items[23], ("file-21.txt".to_string(), false));

        // Case-insensitive mixed CJK + ASCII query matches natively.
        let filtered = suggest_top(dir.to_str().unwrap(), "中文report", 24, &never).unwrap();
        assert_eq!(
            decode_suggest(&filtered),
            vec![("中文Report.txt".to_string(), false)]
        );

        // Cased non-ASCII query falls back cleanly to compatibility status 4.
        assert_eq!(
            suggest_top(dir.to_str().unwrap(), "äudit", 24, &never),
            Err(COMPATIBILITY)
        );

        // Cancellation interrupts cleanly.
        let cancelled = AtomicBool::new(true);
        assert_eq!(
            suggest_top(dir.to_str().unwrap(), "", 24, &cancelled),
            Err(crate::STATUS_CANCELLED)
        );

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn list_tool_directory_filters_hidden_and_glob_sorts_dirs_first_and_truncates() {
        let dir = temp_dir("tool-list");
        fs::create_dir(dir.join(".hiddenDir")).unwrap();
        fs::create_dir(dir.join("zDir")).unwrap();
        fs::create_dir(dir.join("ADir")).unwrap();
        fs::write(dir.join(".env"), b"secret").unwrap();
        fs::write(dir.join("Main.kt"), b"12345").unwrap();
        fs::write(dir.join("app.kt"), b"123").unwrap();
        fs::write(dir.join("readme.md"), b"doc").unwrap();

        let never = AtomicBool::new(false);
        let raw = list_tool_directory(dir.to_str().unwrap(), None, false, 3, &never).unwrap();
        assert_eq!(u32::from_le_bytes(raw[0..4].try_into().unwrap()), MAGIC_TOOL_LIST);
        let total = u32::from_le_bytes(raw[4..8].try_into().unwrap());
        let shown = u32::from_le_bytes(raw[8..12].try_into().unwrap());
        assert_eq!(total, 5);
        assert_eq!(shown, 3);

        let mut at = 12usize;
        let mut items = Vec::new();
        for _ in 0..shown {
            let is_dir = raw[at] != 0;
            at += 1;
            let size = u64::from_le_bytes(raw[at..at + 8].try_into().unwrap());
            at += 8;
            let len = u32::from_le_bytes(raw[at..at + 4].try_into().unwrap()) as usize;
            at += 4;
            let name = std::str::from_utf8(&raw[at..at + len]).unwrap().to_owned();
            at += len;
            items.push((name, is_dir, size));
        }
        assert_eq!(at, raw.len());
        // Exact UTF-16 case-sensitive order (`ADir` < `zDir`, `Main.kt` < `app.kt`).
        assert_eq!(
            items,
            vec![
                ("ADir".to_string(), true, 0),
                ("zDir".to_string(), true, 0),
                ("Main.kt".to_string(), false, 5),
            ]
        );

        let globbed = list_tool_directory(dir.to_str().unwrap(), Some("*.KT"), false, 10, &never).unwrap();
        let glob_total = u32::from_le_bytes(globbed[4..8].try_into().unwrap());
        let glob_shown = u32::from_le_bytes(globbed[8..12].try_into().unwrap());
        assert_eq!((glob_total, glob_shown), (2, 2));

        let _ = fs::remove_dir_all(&dir);
    }
}
