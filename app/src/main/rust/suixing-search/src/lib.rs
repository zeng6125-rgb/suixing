//! Bounded literal file search behind a small C ABI.
//!
//! Kotlin owns traversal order, permissions and tool formatting. A scan receives at most sixteen
//! paths and returns UTF-16 snippets so Kotlin's `trim().take(200)` semantics are preserved.
//! Each file is a bounded read before matching. Changed or unreadable candidates return a
//! compatibility sentinel before emitting rows, so Kotlin can preserve its streaming semantics.

use std::collections::{HashMap, VecDeque};
use std::fs::{File, OpenOptions};
use std::io::{self, Read};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::Path;
use std::ptr;
use std::slice;
use std::str;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

const MAGIC: u32 = 0x3152_5853;
const MAX_REQUEST_BYTES: usize = 1024 * 1024;
pub(crate) const MAX_QUERY_BYTES: usize = 256 * 1024;
const MAX_PATHS: usize = 16;
pub(crate) const MAX_RESULTS: usize = 500;
pub(crate) const MAX_FILE_BYTES: usize = 2 * 1024 * 1024;
const READ_CHUNK_BYTES: usize = 8192;
const BINARY_PROBE_BYTES: usize = 2048;
const MAX_SNIPPET_UNITS: usize = 200;
const NO_COMPATIBILITY_FILE: u32 = u32::MAX;

const STATUS_OK: i32 = 0;
pub(crate) const STATUS_CANCELLED: i32 = 1;
const STATUS_REQUEST_ERROR: i32 = 2;
const STATUS_PANIC: i32 = 3;

/// Owned result storage. `sx_search_free` must receive the exact returned pointer and length.
#[repr(C)]
pub struct SearchBuffer {
    pub data: *mut u8,
    pub len: usize,
}

/// Owned UTF-16 output storage aligned for JNI `jchar`. Release with `sx_utf16_free`.
#[repr(C)]
pub struct Utf16Buffer {
    pub data: *mut u16,
    pub len: usize,
}

#[derive(Default)]
struct Tasks {
    last_id: u64,
    entries: HashMap<u64, Arc<AtomicBool>>,
}

static TASKS: OnceLock<Mutex<Tasks>> = OnceLock::new();

fn tasks() -> &'static Mutex<Tasks> {
    TASKS.get_or_init(|| Mutex::new(Tasks::default()))
}

fn task(id: u64) -> Option<Arc<AtomicBool>> {
    if id == 0 || id > i64::MAX as u64 {
        return None;
    }
    tasks()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .entries
        .get(&id)
        .cloned()
}

/// Create a monotonically numbered cancellation owner, never a raw pointer handle.
#[unsafe(no_mangle)]
pub extern "C" fn sx_search_create() -> u64 {
    catch_unwind(|| {
        let mut registry = tasks()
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
        registry
            .entries
            .insert(id, Arc::new(AtomicBool::new(false)));
        id
    })
    .unwrap_or(0)
}

#[unsafe(no_mangle)]
pub extern "C" fn sx_search_cancel(id: u64) {
    let _ = catch_unwind(|| {
        if let Some(cancelled) = task(id) {
            cancelled.store(true, Ordering::Release);
        }
    });
}

/// Remove the registry owner; an in-flight scan retains its own Arc until it exits.
#[unsafe(no_mangle)]
pub extern "C" fn sx_search_release(id: u64) {
    let _ = catch_unwind(|| {
        if let Some(cancelled) = tasks()
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .entries
            .remove(&id)
        {
            cancelled.store(true, Ordering::Release);
        }
    });
}

/// Scan a validated batch request. Non-success statuses return an empty output buffer.
///
/// # Safety
/// `output` must be writable and aligned for SearchBuffer. The non-null request must contain
/// `length` readable bytes, and neither memory region may be concurrently mutated by the caller.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_search_scan(
    id: u64,
    request: *const u8,
    length: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if output.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    // SAFETY: the caller provides a valid writable output pointer by the ABI contract.
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        });
    }
    if request.is_null() || length == 0 || length > MAX_REQUEST_BYTES {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let cancelled = task(id).ok_or(STATUS_REQUEST_ERROR)?;
        if cancelled.load(Ordering::Acquire) {
            return Err(STATUS_CANCELLED);
        }
        // SAFETY: the caller owns these request bytes throughout this synchronous scan.
        let bytes = unsafe { slice::from_raw_parts(request, length) };
        let parsed = Request::parse(bytes).ok_or(STATUS_REQUEST_ERROR)?;
        let result = scan(&parsed, &cancelled)?;
        let owned = result.into_boxed_slice();
        let len = owned.len();
        let data = Box::into_raw(owned) as *mut u8;
        // SAFETY: output remains valid for the duration of this call.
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
/// A non-null pointer must be the exact result returned by sx_search_scan, paired with its
/// original length, and must be released once. Null with length zero is allowed.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_search_free(data: *mut u8, len: usize) {
    if data.is_null() {
        return;
    }
    let _ = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: the ABI owner returns the unchanged Box<[u8]> pointer and length exactly once.
        let owned = unsafe { Box::from_raw(ptr::slice_from_raw_parts_mut(data, len)) };
        drop(owned);
    }));
}

/// # Safety
/// A non-null pointer must be the exact `Utf16Buffer` pointer and unit length returned by an
/// `sx_*_u16` FFI function, released once. Null with length zero is allowed.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_utf16_free(data: *mut u16, len: usize) {
    if data.is_null() {
        return;
    }
    let _ = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: the ABI owner returns the unchanged Box<[u16]> pointer and length exactly once.
        let owned = unsafe { Box::from_raw(ptr::slice_from_raw_parts_mut(data, len)) };
        drop(owned);
    }));
}

struct Request<'a> {
    max_results: usize,
    context: usize,
    files_only: bool,
    ignore_ascii_case: bool,
    query: &'a str,
    paths: Vec<&'a str>,
}

impl<'a> Request<'a> {
    fn parse(bytes: &'a [u8]) -> Option<Self> {
        let mut input = Input { bytes, at: 0 };
        if input.u32()? != MAGIC {
            return None;
        }
        let count = input.u32()? as usize;
        let max_results = input.u32()? as usize;
        let context = input.u32()? as usize;
        let flags = input.u32()?;
        let max_file_bytes = input.u32()? as usize;
        if !(1..=MAX_PATHS).contains(&count)
            || !(1..=MAX_RESULTS).contains(&max_results)
            || context > 5
            || flags > 3
            || max_file_bytes != MAX_FILE_BYTES
        {
            return None;
        }
        let query = input.string()?;
        let ignore_ascii_case = flags & 2 != 0;
        if query.is_empty()
            || query.len() > MAX_QUERY_BYTES
            || (ignore_ascii_case && !is_native_case_fold_query(query))
        {
            return None;
        }
        let mut paths = Vec::with_capacity(count);
        for _ in 0..count {
            let path = input.string()?;
            if !Path::new(path).is_absolute() || path.contains('\0') {
                return None;
            }
            paths.push(path);
        }
        if input.at != bytes.len() {
            return None;
        }
        Some(Self {
            max_results,
            context,
            files_only: flags & 1 != 0,
            ignore_ascii_case,
            query,
            paths,
        })
    }
}

struct Input<'a> {
    bytes: &'a [u8],
    at: usize,
}

impl<'a> Input<'a> {
    fn u32(&mut self) -> Option<u32> {
        let end = self.at.checked_add(4)?;
        let value = u32::from_le_bytes(self.bytes.get(self.at..end)?.try_into().ok()?);
        self.at = end;
        Some(value)
    }

    fn string(&mut self) -> Option<&'a str> {
        let length = self.u32()? as usize;
        let end = self.at.checked_add(length)?;
        let value = str::from_utf8(self.bytes.get(self.at..end)?).ok()?;
        self.at = end;
        Some(value)
    }
}

pub(crate) struct Response {
    pub(crate) bytes: Vec<u8>,
    pub(crate) rows: usize,
}

impl Response {
    pub(crate) fn new() -> Self {
        Self {
            bytes: vec![0; 16],
            rows: 0,
        }
    }

    fn row(
        &mut self,
        path: usize,
        line: u32,
        marker: u32,
        snippet: &str,
        cancelled: &AtomicBool,
    ) -> Result<(), i32> {
        let trimmed = trim_java_whitespace(snippet, cancelled)?;
        let header = |bytes: &mut Vec<u8>, count: usize| {
            bytes.extend_from_slice(&(path as u32).to_le_bytes());
            bytes.extend_from_slice(&line.to_le_bytes());
            bytes.extend_from_slice(&marker.to_le_bytes());
            bytes.extend_from_slice(&(count as u32).to_le_bytes());
        };
        let raw = trimmed.as_bytes();
        let ascii_prefix = &raw[..raw.len().min(MAX_SNIPPET_UNITS)];
        if ascii_prefix.is_ascii() {
            let count = ascii_prefix.len();
            self.bytes.reserve(16 + count * 2);
            header(&mut self.bytes, count);
            let start = self.bytes.len();
            self.bytes.resize(start + count * 2, 0);
            for (dst, &b) in self.bytes[start..].chunks_exact_mut(2).zip(ascii_prefix) {
                dst[0] = b;
            }
            self.rows += 1;
            return Ok(());
        }
        let mut units = [0u16; MAX_SNIPPET_UNITS];
        let mut count = 0;
        for unit in trimmed.encode_utf16().take(MAX_SNIPPET_UNITS) {
            units[count] = unit;
            count += 1;
        }
        self.bytes.reserve(16 + count * 2);
        header(&mut self.bytes, count);
        #[cfg(target_endian = "little")]
        self.bytes.extend_from_slice(unsafe {
            slice::from_raw_parts(units.as_ptr().cast::<u8>(), count * 2)
        });
        #[cfg(target_endian = "big")]
        for unit in &units[..count] {
            self.bytes.extend_from_slice(&unit.to_le_bytes());
        }
        self.rows += 1;
        Ok(())
    }

    fn finish(mut self, processed: usize, compatibility: u32) -> Vec<u8> {
        self.bytes[0..4].copy_from_slice(&MAGIC.to_le_bytes());
        self.bytes[4..8].copy_from_slice(&(processed as u32).to_le_bytes());
        self.bytes[8..12].copy_from_slice(&(self.rows as u32).to_le_bytes());
        self.bytes[12..16].copy_from_slice(&compatibility.to_le_bytes());
        self.bytes
    }
}

fn java_whitespace(ch: char) -> bool {
    matches!(
        ch,
        '\u{0009}'..='\u{000d}'
            | '\u{001c}'..='\u{0020}'
            | '\u{00a0}'
            | '\u{1680}'
            | '\u{2000}'..='\u{200a}'
            | '\u{2028}'
            | '\u{2029}'
            | '\u{202f}'
            | '\u{205f}'
            | '\u{3000}'
    )
}

fn check_cancelled(cancelled: &AtomicBool) -> Result<(), i32> {
    if cancelled.load(Ordering::Acquire) {
        Err(STATUS_CANCELLED)
    } else {
        Ok(())
    }
}

/// Match UTF-8 bytes using SIMD prefilters while bounding cancellation checks to chunk windows.
enum LiteralNeedle<'a> {
    Sensitive {
        bytes: &'a [u8],
        finder: memchr::memmem::Finder<'a>,
    },
    AsciiCaseFold {
        bytes: &'a [u8],
        first_lo: u8,
        first_hi: u8,
    },
}

impl<'a> LiteralNeedle<'a> {
    fn new(query: &'a str, ignore_ascii_case: bool, cancelled: &AtomicBool) -> Result<Self, i32> {
        check_cancelled(cancelled)?;
        let bytes = query.as_bytes();
        // When a case-insensitive query has no ASCII letters (e.g. CJK + digits/symbols),
        // exact UTF-8 SIMD search matches Kotlin `contains(ignoreCase = true)` directly.
        if ignore_ascii_case && bytes.iter().any(|byte| byte.is_ascii_alphabetic()) {
            Ok(Self::AsciiCaseFold {
                bytes,
                first_lo: bytes[0].to_ascii_lowercase(),
                first_hi: bytes[0].to_ascii_uppercase(),
            })
        } else {
            Ok(Self::Sensitive {
                bytes,
                finder: memchr::memmem::Finder::new(bytes),
            })
        }
    }

    fn matches(&self, line: &str, cancelled: &AtomicBool) -> Result<bool, i32> {
        self.find_from(line.as_bytes(), 0, cancelled)
            .map(|found| found.is_some())
    }

    #[inline]
    fn needle_bytes(&self) -> &[u8] {
        match self {
            Self::Sensitive { bytes, .. } | Self::AsciiCaseFold { bytes, .. } => bytes,
        }
    }

    #[inline]
    fn has_line_break(&self) -> bool {
        memchr::memchr2(b'\n', b'\r', self.needle_bytes()).is_some()
    }

    fn find_from(
        &self,
        hay: &[u8],
        from: usize,
        cancelled: &AtomicBool,
    ) -> Result<Option<usize>, i32> {
        check_cancelled(cancelled)?;
        let needle_len = self.needle_bytes().len();
        if hay.len().saturating_sub(from) < needle_len {
            return Ok(None);
        }
        let overlap = needle_len.saturating_sub(1);
        let mut start = from;
        loop {
            let end = (start + READ_CHUNK_BYTES).min(hay.len());
            if start > from {
                check_cancelled(cancelled)?;
            }
            let window = &hay[start..end];
            let found = match self {
                Self::Sensitive { finder, .. } => finder.find(window),
                Self::AsciiCaseFold {
                    bytes,
                    first_lo,
                    first_hi,
                } => find_ascii_case_fold_at(window, bytes, *first_lo, *first_hi),
            };
            if let Some(rel) = found {
                return Ok(Some(start + rel));
            }
            if end == hay.len() {
                return Ok(None);
            }
            start = end - overlap;
        }
    }
}

#[inline]
pub(crate) fn is_caseless_non_ascii(ch: char) -> bool {
    matches!(
        ch,
        '\u{2000}'..='\u{206F}'
            | '\u{2190}'..='\u{24B5}'
            | '\u{2500}'..='\u{27BF}'
            | '\u{3000}'..='\u{31EF}'
            | '\u{3400}'..='\u{4DBF}'
            | '\u{4E00}'..='\u{9FFF}'
            | '\u{AC00}'..='\u{D7AF}'
            | '\u{F900}'..='\u{FAFF}'
            | '\u{FE10}'..='\u{FE6F}'
            | '\u{FF01}'..='\u{FF20}'
            | '\u{FF3B}'..='\u{FF40}'
            | '\u{FF5B}'..='\u{FF9F}'
    )
}

#[inline]
pub(crate) fn is_native_case_fold_query(query: &str) -> bool {
    query.is_ascii()
        || query
            .chars()
            .all(|ch| ch.is_ascii() || is_caseless_non_ascii(ch))
}

#[inline]
pub(crate) fn all_ascii_or_caseless_non_ascii(text: &str) -> bool {
    if text.is_ascii() {
        return true;
    }
    let bytes = text.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] < 0x80 {
            i += 1;
        } else {
            let Some(ch) = text[i..].chars().next() else {
                return false;
            };
            if !is_caseless_non_ascii(ch) {
                return false;
            }
            i += ch.len_utf8();
        }
    }
    true
}

#[inline]
pub(crate) fn find_ascii_case_fold_at(
    window: &[u8],
    needle: &[u8],
    first_lo: u8,
    first_hi: u8,
) -> Option<usize> {
    let find_first = |slice: &[u8]| {
        if first_lo == first_hi {
            memchr::memchr(first_lo, slice)
        } else {
            memchr::memchr2(first_lo, first_hi, slice)
        }
    };
    if needle.len() == 1 {
        return find_first(window);
    }
    let limit = window.len() - needle.len() + 1;
    let mut pos = 0usize;
    while pos < limit {
        let rel = find_first(&window[pos..limit])?;
        let at = pos + rel;
        if window[at + 1..at + needle.len()].eq_ignore_ascii_case(&needle[1..]) {
            return Some(at);
        }
        pos = at + 1;
    }
    None
}

#[inline]
fn is_java_ascii_whitespace(byte: u8) -> bool {
    matches!(byte, 0x09..=0x0d | 0x1c..=0x20)
}

fn trim_java_whitespace<'a>(text: &'a str, cancelled: &AtomicBool) -> Result<&'a str, i32> {
    check_cancelled(cancelled)?;
    let bytes = text.as_bytes();
    let len = bytes.len();
    if len < READ_CHUNK_BYTES {
        let mut start = 0;
        while start < len {
            let byte = bytes[start];
            if byte < 0x80 {
                if !is_java_ascii_whitespace(byte) {
                    break;
                }
                start += 1;
            } else {
                let Some(ch) = text[start..].chars().next() else {
                    break;
                };
                if !java_whitespace(ch) {
                    break;
                }
                start += ch.len_utf8();
            }
        }
        if start == len {
            check_cancelled(cancelled)?;
            return Ok("");
        }
        let mut end = len;
        while end > start {
            let byte = bytes[end - 1];
            if byte < 0x80 {
                if !is_java_ascii_whitespace(byte) {
                    break;
                }
                end -= 1;
            } else {
                let Some(ch) = text[start..end].chars().next_back() else {
                    break;
                };
                if !java_whitespace(ch) {
                    break;
                }
                end -= ch.len_utf8();
            }
        }
        check_cancelled(cancelled)?;
        return Ok(&text[start..end]);
    }
    let mut start = 0;
    let mut next_poll = READ_CHUNK_BYTES;
    while start < len {
        if start >= next_poll {
            check_cancelled(cancelled)?;
            next_poll = start.saturating_add(READ_CHUNK_BYTES);
        }
        let byte = bytes[start];
        if byte < 0x80 {
            if !is_java_ascii_whitespace(byte) {
                break;
            }
            start += 1;
        } else {
            let Some(ch) = text[start..].chars().next() else {
                break;
            };
            if !java_whitespace(ch) {
                break;
            }
            start += ch.len_utf8();
        }
    }
    if start == len {
        check_cancelled(cancelled)?;
        return Ok("");
    }
    let mut end = len;
    let mut next_tail_poll = READ_CHUNK_BYTES;
    while end > start {
        let consumed = len - end;
        if consumed >= next_tail_poll {
            check_cancelled(cancelled)?;
            next_tail_poll = consumed.saturating_add(READ_CHUNK_BYTES);
        }
        let byte = bytes[end - 1];
        if byte < 0x80 {
            if !is_java_ascii_whitespace(byte) {
                break;
            }
            end -= 1;
        } else {
            let Some(ch) = text[start..end].chars().next_back() else {
                break;
            };
            if !java_whitespace(ch) {
                break;
            }
            end -= ch.len_utf8();
        }
    }
    check_cancelled(cancelled)?;
    Ok(&text[start..end])
}

pub(crate) enum FileBytes {
    Skip,
    Compatibility,
    Bytes(Vec<u8>),
}

pub(crate) enum FileReadStatus {
    TooLarge,
    Skip,
    Compatibility,
    Ready,
}

pub(crate) fn read_file_into(
    path: &str,
    known_regular: bool,
    buf: &mut Vec<u8>,
    cancelled: &AtomicBool,
) -> Result<FileReadStatus, i32> {
    if cancelled.load(Ordering::Acquire) {
        return Err(STATUS_CANCELLED);
    }
    buf.clear();
    if !known_regular {
        match std::fs::metadata(path) {
            Ok(metadata) if !metadata.is_file() => return Ok(FileReadStatus::Skip),
            Ok(metadata) if metadata.len() > MAX_FILE_BYTES as u64 => {
                return Ok(FileReadStatus::TooLarge);
            }
            Ok(_) => {}
            Err(_) => return Ok(FileReadStatus::Compatibility),
        }
    }
    let mut file = match open_regular(path) {
        Ok(file) => file,
        Err(_) => return Ok(FileReadStatus::Skip),
    };
    let expected_len = match file.metadata() {
        Ok(opened) if !opened.is_file() => return Ok(FileReadStatus::Skip),
        Ok(opened) if opened.len() > MAX_FILE_BYTES as u64 => return Ok(FileReadStatus::TooLarge),
        Ok(opened) => opened.len() as usize,
        Err(_) => return Ok(FileReadStatus::Compatibility),
    };
    buf.reserve(expected_len);
    let mut chunk = [0u8; READ_CHUNK_BYTES];
    loop {
        if cancelled.load(Ordering::Acquire) {
            return Err(STATUS_CANCELLED);
        }
        let remaining = MAX_FILE_BYTES + 1 - buf.len();
        let count = match file.read(&mut chunk[..remaining.min(READ_CHUNK_BYTES)]) {
            Ok(0) => break,
            Ok(count) => count,
            Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
            Err(_) => return Ok(FileReadStatus::Compatibility),
        };
        let prefix_remaining = BINARY_PROBE_BYTES.saturating_sub(buf.len());
        if memchr::memchr(0, &chunk[..count.min(prefix_remaining)]).is_some() {
            return Ok(FileReadStatus::Skip);
        }
        buf.extend_from_slice(&chunk[..count]);
        if buf.len() > MAX_FILE_BYTES {
            return Ok(FileReadStatus::Compatibility);
        }
    }
    Ok(FileReadStatus::Ready)
}

pub(crate) fn read_file(path: &str, cancelled: &AtomicBool) -> Result<FileBytes, i32> {
    if cancelled.load(Ordering::Acquire) {
        return Err(STATUS_CANCELLED);
    }
    // Check the path before open, then the opened descriptor too, to reject non-regular files.
    let metadata = match std::fs::metadata(path) {
        Ok(metadata) if !metadata.is_file() => return Ok(FileBytes::Skip),
        Ok(metadata) if metadata.len() <= MAX_FILE_BYTES as u64 => metadata,
        _ => return Ok(FileBytes::Compatibility),
    };
    let mut file = match open_regular(path) {
        Ok(file) => file,
        Err(_) => return Ok(FileBytes::Skip),
    };
    match file.metadata() {
        Ok(opened) if !opened.is_file() => return Ok(FileBytes::Skip),
        Ok(opened) if opened.len() <= MAX_FILE_BYTES as u64 => {}
        _ => return Ok(FileBytes::Compatibility),
    }
    let mut bytes = Vec::with_capacity((metadata.len() as usize).min(MAX_FILE_BYTES));
    let mut buffer = [0u8; READ_CHUNK_BYTES];
    loop {
        if cancelled.load(Ordering::Acquire) {
            return Err(STATUS_CANCELLED);
        }
        let remaining = MAX_FILE_BYTES + 1 - bytes.len();
        let count = match file.read(&mut buffer[..remaining.min(READ_CHUNK_BYTES)]) {
            Ok(0) => break,
            Ok(count) => count,
            Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
            Err(_) => return Ok(FileBytes::Compatibility),
        };
        let prefix_remaining = BINARY_PROBE_BYTES.saturating_sub(bytes.len());
        if memchr::memchr(0, &buffer[..count.min(prefix_remaining)]).is_some() {
            return Ok(FileBytes::Skip);
        }
        bytes.extend_from_slice(&buffer[..count]);
        if bytes.len() > MAX_FILE_BYTES {
            return Ok(FileBytes::Compatibility);
        }
    }
    Ok(FileBytes::Bytes(bytes))
}

pub(crate) fn open_regular(path: &str) -> io::Result<File> {
    let mut options = OpenOptions::new();
    options.read(true);
    #[cfg(any(target_os = "android", target_os = "linux"))]
    {
        use std::os::unix::fs::OpenOptionsExt;
        // Linux/Android O_NONBLOCK prevents a raced FIFO replacement from blocking at open.
        options.custom_flags(0x800);
    }
    options.open(path)
}

fn scan(request: &Request<'_>, cancelled: &AtomicBool) -> Result<Vec<u8>, i32> {
    let mut response = Response::new();
    let needle = LiteralNeedle::new(request.query, request.ignore_ascii_case, cancelled)?;
    let needs_caseless_text = matches!(needle, LiteralNeedle::AsciiCaseFold { .. });
    let mut processed = 0;
    let mut compatibility = NO_COMPATIBILITY_FILE;
    for (path_index, path) in request.paths.iter().enumerate() {
        if cancelled.load(Ordering::Acquire) {
            return Err(STATUS_CANCELLED);
        }
        if response.rows >= request.max_results {
            break;
        }
        let bytes = read_file(path, cancelled)?;
        processed += 1;
        let bytes = match bytes {
            FileBytes::Skip => continue,
            FileBytes::Compatibility => {
                compatibility = path_index as u32;
                break;
            }
            FileBytes::Bytes(bytes) => bytes,
        };
        // Validate before emitting any rows from this file. Kotlin can rescan precisely this
        // candidate with its replacement decoder, then continue the rest of the batch.
        let text = match str::from_utf8(&bytes) {
            Ok(text) => text,
            Err(_) => {
                compatibility = path_index as u32;
                break;
            }
        };
        if needs_caseless_text && !all_ascii_or_caseless_non_ascii(text) {
            compatibility = path_index as u32;
            break;
        }
        scan_lines(request, &needle, path_index, text, cancelled, &mut response)?;
    }
    if cancelled.load(Ordering::Acquire) {
        return Err(STATUS_CANCELLED);
    }
    Ok(response.finish(processed, compatibility))
}

pub(crate) fn find_line_end(bytes: &[u8], from: usize, cancelled: &AtomicBool) -> Result<usize, i32> {
    let mut scan = from;
    loop {
        let end = (scan + READ_CHUNK_BYTES).min(bytes.len());
        if let Some(rel) = memchr::memchr2(b'\n', b'\r', &bytes[scan..end]) {
            return Ok(scan + rel);
        }
        if end == bytes.len() {
            return Ok(bytes.len());
        }
        check_cancelled(cancelled)?;
        scan = end;
    }
}

pub(crate) fn count_lines_between(bytes: &[u8], from: usize, to: usize) -> u32 {
    let mut count = 0u32;
    let mut pos = from;
    while let Some(rel) = memchr::memchr2(b'\n', b'\r', &bytes[pos..to]) {
        let delim = pos + rel;
        count += 1;
        pos = delim + 1;
        if bytes[delim] == b'\r' && pos < to && bytes[pos] == b'\n' {
            pos += 1;
        }
    }
    count
}

fn scan_lines(
    request: &Request<'_>,
    needle: &LiteralNeedle<'_>,
    path: usize,
    text: &str,
    cancelled: &AtomicBool,
    response: &mut Response,
) -> Result<(), i32> {
    scan_lines_params(
        request.max_results,
        request.context,
        request.files_only,
        needle,
        path,
        text,
        cancelled,
        response,
    )
}

#[allow(clippy::too_many_arguments)]
pub(crate) fn scan_lines_params(
    max_results: usize,
    context: usize,
    files_only: bool,
    needle: &LiteralNeedle<'_>,
    path: usize,
    text: &str,
    cancelled: &AtomicBool,
    response: &mut Response,
) -> Result<(), i32> {
    let single_line = !needle.has_line_break();
    if files_only && single_line {
        if needle.find_from(text.as_bytes(), 0, cancelled)?.is_some() {
            response.row(path, 0, 2, "", cancelled)?;
        }
        return Ok(());
    }
    let bytes = text.as_bytes();
    if context == 0 && single_line {
        let needle_len = needle.needle_bytes().len();
        let mut cursor = 0usize;
        let mut number = 1u32;
        while response.rows < max_results {
            let Some(match_at) = needle.find_from(bytes, cursor, cancelled)? else {
                return Ok(());
            };
            let line_start = memchr::memrchr2(b'\n', b'\r', &bytes[cursor..match_at])
                .map_or(cursor, |rel| cursor + rel + 1);
            number += count_lines_between(bytes, cursor, line_start);
            let line_end = find_line_end(bytes, match_at + needle_len, cancelled)?;
            let line = &text[line_start..line_end];
            response.row(path, number, 0, line, cancelled)?;
            if line_end == bytes.len() {
                return Ok(());
            }
            let mut next = line_end + 1;
            if bytes[line_end] == b'\r' && next < bytes.len() && bytes[next] == b'\n' {
                next += 1;
            }
            cursor = next;
            number += 1;
        }
        return Ok(());
    }

    let mut previous: VecDeque<(u32, &str)> = VecDeque::with_capacity(context);
    let mut number = 0u32;
    let mut after = 0usize;
    let mut last_emitted = 0u32;
    let mut start = 0usize;
    loop {
        if cancelled.load(Ordering::Acquire) {
            return Err(STATUS_CANCELLED);
        }
        let mut at = find_line_end(bytes, start, cancelled)?;
        number += 1;
        let line = &text[start..at];
        let matched = needle.matches(line, cancelled)?;
        if matched && files_only {
            response.row(path, 0, 2, "", cancelled)?;
            return Ok(());
        }
        if matched {
            for &(before_number, before_line) in &previous {
                emit(
                    response,
                    max_results,
                    path,
                    before_number,
                    1,
                    before_line,
                    &mut last_emitted,
                    cancelled,
                )?;
            }
            emit(
                response,
                max_results,
                path,
                number,
                0,
                line,
                &mut last_emitted,
                cancelled,
            )?;
            after = context;
        } else if after > 0 {
            emit(
                response,
                max_results,
                path,
                number,
                1,
                line,
                &mut last_emitted,
                cancelled,
            )?;
            after -= 1;
        }
        if response.rows >= max_results || at == bytes.len() {
            return Ok(());
        }
        if context > 0 {
            previous.push_back((number, line));
            if previous.len() > context {
                previous.pop_front();
            }
        }
        let delimiter = bytes[at];
        at += 1;
        if delimiter == b'\r' && at < bytes.len() && bytes[at] == b'\n' {
            at += 1;
        }
        start = at;
        // An empty final line is visited even if the file is empty or ends in CR/LF/CRLF.
    }
}

pub(crate) fn emit(
    response: &mut Response,
    max_results: usize,
    path: usize,
    number: u32,
    marker: u32,
    line: &str,
    last_emitted: &mut u32,
    cancelled: &AtomicBool,
) -> Result<(), i32> {
    check_cancelled(cancelled)?;
    if number > *last_emitted && response.rows < max_results {
        response.row(path, number, marker, line, cancelled)?;
        *last_emitted = number;
    }
    Ok(())
}

// Feature modules share the parent buffer/cancellation ABI; JNI is a thin byte bridge.
mod app_stores_wire;
mod chat_log;
mod chat_meta_wire;
mod config_stores_wire;
mod core_ops;
mod domain_rules;
pub mod drawer_gesture;
mod drawer_order;
mod edit_ops;
mod file_find;
mod file_grep;
mod file_list;
mod file_observe;
mod file_path_ops;
mod glob_match;
mod grep_regex;
mod job_log;
mod json_document;
mod json_encode;
mod live_metrics;
mod llm_ops;
mod llm_request_wire;
mod loop_policy;
pub mod markdown_native;
mod mcp_ops;
mod mcp_tool_wire;
mod memory_prompt;
mod memory_subagent_wire;
mod perf_stats;
mod plugin_ops;
mod profile_ops;
#[cfg(target_os = "android")]
mod pty_android;
mod request_budget;
pub mod run_ledger;
mod runtime_wire;
mod settings_wire;
pub mod sha256;
mod shell_inspect;
mod skill_catalog;
mod speech_clean;
mod sse_stream;
mod storage_scan;
mod stored_message_wire;
mod terminal;
#[cfg(any(target_os = "android", test))]
mod terminal_output;
mod text_read;
mod tool_preview;
mod tools_extra_wire;
mod transcript_plan;
mod ui_dump;
mod usage_aggregation;
mod usage_cache_wire;
mod usage_projection;
mod web_html;

pub mod data_plan;
#[cfg(feature = "rust-app")]
pub mod rust_protocol;
#[cfg(all(feature = "rust-app", target_os = "android"))]
pub mod rust_terminal;
#[cfg(feature = "rust-app")]
pub mod text_parsers;
pub mod tool_plan;
mod wire_sanitize;
mod wire_text;

const MAX_LINE_MATCH_UNITS: usize = 4 * 1024 * 1024;
const LINE_MATCH_COMPATIBILITY: i32 = 4;

#[inline]
fn is_caseless_or_ascii_u16(unit: u16) -> bool {
    unit < 0x80 || char::from_u32(u32::from(unit)).is_some_and(is_caseless_non_ascii)
}

#[inline]
fn ascii_icase_eq_u16(a: u16, b: u16) -> bool {
    a == b || (a < 0x80 && b < 0x80 && (a as u8).eq_ignore_ascii_case(&(b as u8)))
}

pub(crate) fn line_matches_u16(
    line: &[u16],
    query: &[u16],
    case_sensitive: bool,
) -> Result<bool, i32> {
    if query.is_empty() {
        return Ok(true);
    }
    if query.len() > line.len() {
        return Ok(false);
    }
    if case_sensitive {
        if query.len() == 1 {
            return Ok(line.contains(&query[0]));
        }
        let first = query[0];
        let limit = line.len() - query.len();
        let mut pos = 0usize;
        while pos <= limit {
            let Some(rel) = line[pos..=limit].iter().position(|&unit| unit == first) else {
                return Ok(false);
            };
            let at = pos + rel;
            if &line[at..at + query.len()] == query {
                return Ok(true);
            }
            pos = at + 1;
        }
        return Ok(false);
    }

    if !query.iter().copied().all(is_caseless_or_ascii_u16)
        || !line.iter().copied().all(is_caseless_or_ascii_u16)
    {
        return Err(LINE_MATCH_COMPATIBILITY);
    }
    if !query
        .iter()
        .any(|&u| u < 0x80 && (u as u8).is_ascii_alphabetic())
    {
        return line_matches_u16(line, query, true);
    }
    let first = query[0];
    let limit = line.len() - query.len();
    for start in 0..=limit {
        if ascii_icase_eq_u16(line[start], first)
            && line[start + 1..start + query.len()]
                .iter()
                .zip(&query[1..])
                .all(|(&a, &b)| ascii_icase_eq_u16(a, b))
        {
            return Ok(true);
        }
    }
    Ok(false)
}

/// # Safety
/// `line` (`line_len` UTF-16 units) and `query` (`query_len` UTF-16 units) remain readable for this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_search_line_matches(
    line: *const u16,
    line_len: usize,
    query: *const u16,
    query_len: usize,
    case_sensitive: bool,
) -> i32 {
    if (line_len != 0 && line.is_null()) || (query_len != 0 && query.is_null()) {
        return -STATUS_REQUEST_ERROR;
    }
    if line_len > MAX_LINE_MATCH_UNITS || query_len > MAX_LINE_MATCH_UNITS {
        return -LINE_MATCH_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let line_slice = if line_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(line, line_len) }
        };
        let query_slice = if query_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(query, query_len) }
        };
        line_matches_u16(line_slice, query_slice, case_sensitive).map(i32::from)
    }));
    match result {
        Ok(Ok(flag)) => flag,
        Ok(Err(status)) => -status,
        Err(_) => -STATUS_PANIC,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn temp_test_dir(tag: &str) -> std::path::PathBuf {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("sx-search-{tag}-{nonce}"));
        fs_create(&dir);
        dir
    }

    fn fs_create(dir: &Path) {
        std::fs::create_dir_all(dir).expect("create temp test dir");
    }

    fn build_request(query: &str, flags: u32, paths: &[&Path]) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(&MAGIC.to_le_bytes());
        out.extend_from_slice(&(paths.len() as u32).to_le_bytes());
        out.extend_from_slice(&60u32.to_le_bytes());
        out.extend_from_slice(&0u32.to_le_bytes());
        out.extend_from_slice(&flags.to_le_bytes());
        out.extend_from_slice(&(MAX_FILE_BYTES as u32).to_le_bytes());
        for s in std::iter::once(query).chain(paths.iter().map(|p| p.to_str().unwrap())) {
            let b = s.as_bytes();
            out.extend_from_slice(&(b.len() as u32).to_le_bytes());
            out.extend_from_slice(b);
        }
        out
    }

    fn decode_header(buf: &[u8]) -> (u32, u32, u32) {
        assert_eq!(u32::from_le_bytes(buf[0..4].try_into().unwrap()), MAGIC);
        let processed = u32::from_le_bytes(buf[4..8].try_into().unwrap());
        let rows = u32::from_le_bytes(buf[8..12].try_into().unwrap());
        let compatibility = u32::from_le_bytes(buf[12..16].try_into().unwrap());
        (processed, rows, compatibility)
    }

    #[test]
    fn caseless_non_ascii_table_has_no_unicode_case_mappings() {
        for cp in 0u32..=0x10_FFFF {
            let Some(ch) = char::from_u32(cp) else {
                continue;
            };
            if is_caseless_non_ascii(ch) {
                assert!(
                    !ch.is_ascii(),
                    "caseless non-ascii must exclude ASCII {ch:?}"
                );
                let lower: Vec<char> = ch.to_lowercase().collect();
                let upper: Vec<char> = ch.to_uppercase().collect();
                assert_eq!(lower, vec![ch], "{ch:?} has lowercase mapping");
                assert_eq!(upper, vec![ch], "{ch:?} has uppercase mapping");
            } else {
                for target in ch.to_lowercase().chain(ch.to_uppercase()) {
                    assert!(
                        !is_caseless_non_ascii(target) || target == ch,
                        "{ch:?} folds into caseless set {target:?}"
                    );
                }
            }
        }
    }

    #[test]
    fn case_insensitive_scan_handles_cjk_and_mixed_utf8_natively_and_falls_back_on_cased_utf8() {
        let dir = temp_test_dir("cjk");
        let chinese = dir.join("chinese.txt");
        let mixed_chunk = dir.join("chunk.txt");
        let german = dir.join("german.txt");
        std::fs::write(&chinese, "第一行：中文配置说明\n第二行：KEY\n").unwrap();
        let big_line = format!("{}中文Key{}\n", "a".repeat(8188), "b".repeat(16));
        std::fs::write(&mixed_chunk, big_line).unwrap();
        std::fs::write(&german, "Äudit 配置_01\n").unwrap();

        let cancelled = AtomicBool::new(false);

        // Pure CJK case-insensitive query stays native even across files containing Äudit.
        let req = build_request("配置_01", 2, &[&german]);
        let parsed = Request::parse(&req).expect("cjk query accepted");
        let res = scan(&parsed, &cancelled).unwrap();
        let (processed, rows, compatibility) = decode_header(&res);
        assert_eq!(
            (processed, rows, compatibility),
            (1, 1, NO_COMPATIBILITY_FILE)
        );

        // Mixed CJK + ASCII case-insensitive query matches across 8192-byte chunk overlap.
        let req = build_request("中文key", 2, &[&chinese, &mixed_chunk]);
        let parsed = Request::parse(&req).expect("mixed cjk+ascii accepted");
        let res = scan(&parsed, &cancelled).unwrap();
        let (processed, rows, compatibility) = decode_header(&res);
        assert_eq!(
            (processed, rows, compatibility),
            (2, 1, NO_COMPATIBILITY_FILE)
        );

        // Cased non-ASCII query (Ä) still stays out of native case-insensitive parsing.
        assert!(Request::parse(&build_request("äudit", 2, &[&german])).is_none());
        // ASCII case-insensitive query hitting file with cased non-ASCII triggers compatibility.
        let req = build_request("audit", 2, &[&chinese, &german]);
        let parsed = Request::parse(&req).unwrap();
        let res = scan(&parsed, &cancelled).unwrap();
        let (processed, rows, compatibility) = decode_header(&res);
        assert_eq!((processed, rows, compatibility), (2, 0, 1));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn fast_scan_lines_and_snippets_match_line_by_line_semantics() {
        let dir = temp_test_dir("lines");
        let target = dir.join("sample.txt");
        let long_tail = "x".repeat(220);
        let content = format!(
            "hit one and hit two\r\nno match\r\rmid\thit\n  \u{3000}中文hit {long_tail}  \r\n"
        );
        std::fs::write(&target, &content).unwrap();

        let cancelled = AtomicBool::new(false);
        let req = build_request("HIT", 2, &[&target]);
        let parsed = Request::parse(&req).unwrap();
        let res = scan(&parsed, &cancelled).unwrap();
        let (processed, rows, compatibility) = decode_header(&res);
        assert_eq!(
            (processed, rows, compatibility),
            (1, 3, NO_COMPATIBILITY_FILE)
        );

        let mut at = 16usize;
        let read_u32 = |pos: &mut usize| -> u32 {
            let v = u32::from_le_bytes(res[*pos..*pos + 4].try_into().unwrap());
            *pos += 4;
            v
        };
        let mut decoded = Vec::new();
        for _ in 0..rows {
            let p = read_u32(&mut at);
            let line_no = read_u32(&mut at);
            let marker = read_u32(&mut at);
            let units_len = read_u32(&mut at) as usize;
            let units: Vec<u16> = (0..units_len)
                .map(|i| u16::from_le_bytes(res[at + i * 2..at + i * 2 + 2].try_into().unwrap()))
                .collect();
            at += units_len * 2;
            decoded.push((p, line_no, marker, String::from_utf16(&units).unwrap()));
        }
        assert_eq!(at, res.len());
        assert_eq!(decoded[0], (0, 1, 0, "hit one and hit two".to_string()));
        assert_eq!(decoded[1], (0, 4, 0, "mid\thit".to_string()));
        assert_eq!(decoded[2].0, 0);
        assert_eq!(decoded[2].1, 5);
        assert_eq!(decoded[2].2, 0);
        assert_eq!(decoded[2].3.encode_utf16().count(), MAX_SNIPPET_UNITS);
        assert!(decoded[2].3.starts_with("中文hit "));

        // Query containing LF never matches across lines.
        let req_nl = build_request("no match\r\n", 0, &[&target]);
        let parsed_nl = Request::parse(&req_nl).unwrap();
        let res_nl = scan(&parsed_nl, &cancelled).unwrap();
        assert_eq!(decode_header(&res_nl), (1, 0, NO_COMPATIBILITY_FILE));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn line_matches_u16_parity_and_cased_non_ascii_compatibility() {
        let to_u16 = |s: &str| s.encode_utf16().collect::<Vec<_>>();
        assert_eq!(
            line_matches_u16(&to_u16("Hello WORLD"), &to_u16("world"), false),
            Ok(true)
        );
        assert_eq!(
            line_matches_u16(&to_u16("WORLD"), &to_u16("world"), true),
            Ok(false)
        );
        assert_eq!(
            line_matches_u16(&to_u16("中文配置Key"), &to_u16("配置key"), false),
            Ok(true)
        );
        assert_eq!(
            line_matches_u16(&to_u16("abc"), &to_u16("a.c"), false),
            Ok(false)
        );
        assert_eq!(
            line_matches_u16(&to_u16("Äudit"), &to_u16("audit"), false),
            Err(LINE_MATCH_COMPATIBILITY)
        );
        assert_eq!(
            line_matches_u16(&to_u16("Kelvin \u{212A}"), &to_u16("k"), false),
            Err(LINE_MATCH_COMPATIBILITY)
        );
        // Case-sensitive mode matches exact UTF-16 even with cased non-ASCII or unpaired surrogates.
        assert_eq!(
            line_matches_u16(&to_u16("Äudit"), &to_u16("Äudit"), true),
            Ok(true)
        );
        assert_eq!(
            line_matches_u16(&[0xd800, 0x0041], &[0xd800], true),
            Ok(true)
        );
    }
}
