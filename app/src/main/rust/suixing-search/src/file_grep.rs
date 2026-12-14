//! Single-JNI recursive directory tree grep (`grep_files`) reusing the crate's SIMD scanner.
//!
//! Eliminates Kotlin's per-entry `File.listFiles()` / `isFile` / `length()` allocations and
//! 16-file JNI batch round-trips while keeping exact fallback compatibility (`STATUS_COMPAT = 4`)
//! for invalid UTF-8 or cased non-ASCII files during case-insensitive searches.

use crate::{
    FileBytes, LiteralNeedle, MAX_FILE_BYTES, MAX_QUERY_BYTES, MAX_RESULTS, Response,
    STATUS_CANCELLED, STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer,
    all_ascii_or_caseless_non_ascii, check_cancelled, is_native_case_fold_query, read_file,
    scan_lines_params, task,
};
use std::fs;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::Path;
use std::ptr;
use std::slice;
use std::str;
use std::sync::atomic::{AtomicBool, Ordering};

const MAGIC_WALK: u32 = 0x3252_5853; // "SXR2"
const STATUS_COMPATIBILITY: i32 = 4;
const MAX_REQUEST_BYTES: usize = 512 * 1024;
const MAX_ROOT_BYTES: usize = 4096;
const MAX_EXCLUDE_BYTES: usize = 4096;
const MAX_FILES_CAP: usize = 5000;
const MAX_DEPTH_CAP: usize = 30;
const MAX_RESPONSE_BYTES: usize = 4 * 1024 * 1024;

struct WalkRequest<'a> {
    max_depth: usize,
    max_files: usize,
    max_results: usize,
    context: usize,
    files_only: bool,
    ignore_ascii_case: bool,
    root: &'a str,
    query: &'a str,
    exclude: &'a str,
}

impl<'a> WalkRequest<'a> {
    fn parse(bytes: &'a [u8]) -> Option<Self> {
        let mut at = 0usize;
        let read_u32 = |at: &mut usize| -> Option<u32> {
            let end = at.checked_add(4)?;
            let v = u32::from_le_bytes(bytes.get(*at..end)?.try_into().ok()?);
            *at = end;
            Some(v)
        };
        let read_str = |at: &mut usize| -> Option<&'a str> {
            let len = read_u32(at)? as usize;
            let end = at.checked_add(len)?;
            let s = str::from_utf8(bytes.get(*at..end)?).ok()?;
            *at = end;
            Some(s)
        };
        if read_u32(&mut at)? != MAGIC_WALK {
            return None;
        }
        let max_depth = read_u32(&mut at)? as usize;
        let max_files = read_u32(&mut at)? as usize;
        let max_results = read_u32(&mut at)? as usize;
        let context = read_u32(&mut at)? as usize;
        let flags = read_u32(&mut at)?;
        let max_file_bytes = read_u32(&mut at)? as usize;
        if max_depth > MAX_DEPTH_CAP
            || !(1..=MAX_FILES_CAP).contains(&max_files)
            || !(1..=MAX_RESULTS).contains(&max_results)
            || context > 5
            || flags > 3
            || max_file_bytes != MAX_FILE_BYTES
        {
            return None;
        }
        let root = read_str(&mut at)?;
        let query = read_str(&mut at)?;
        let exclude = read_str(&mut at)?;
        if at != bytes.len() {
            return None;
        }
        let ignore_ascii_case = flags & 2 != 0;
        if root.is_empty()
            || root.len() > MAX_ROOT_BYTES
            || root.contains('\0')
            || !Path::new(root).is_absolute()
            || query.is_empty()
            || query.len() > MAX_QUERY_BYTES
            || exclude.len() > MAX_EXCLUDE_BYTES
            || (ignore_ascii_case && !is_native_case_fold_query(query))
        {
            return None;
        }
        Some(Self {
            max_depth,
            max_files,
            max_results,
            context,
            files_only: flags & 1 != 0,
            ignore_ascii_case,
            root,
            query,
            exclude,
        })
    }
}

struct WalkContext<'a> {
    req: &'a WalkRequest<'a>,
    needle: LiteralNeedle<'a>,
    needs_caseless_text: bool,
    cancelled: &'a AtomicBool,
    scanned: usize,
    hit_paths: Vec<String>,
    rows: Response,
}

impl<'a> WalkContext<'a> {
    #[inline]
    fn full(&self) -> bool {
        self.rows.rows >= self.req.max_results || self.scanned >= self.req.max_files
    }

    fn walk_dir(&mut self, dir: &Path, depth: usize) -> Result<(), i32> {
        check_cancelled(self.cancelled)?;
        if depth > self.req.max_depth || self.full() {
            return Ok(());
        }
        let Ok(read_dir) = fs::read_dir(dir) else {
            return Ok(());
        };
        for item in read_dir {
            check_cancelled(self.cancelled)?;
            if self.full() {
                return Ok(());
            }
            let Ok(entry) = item else {
                continue;
            };
            let child_path = entry.path();
            let Some(path_str) = child_path.to_str() else {
                return Err(STATUS_COMPATIBILITY);
            };
            let Ok(meta) = fs::metadata(&child_path) else {
                continue;
            };
            let excluded = !self.req.exclude.is_empty() && path_str.contains(self.req.exclude);
            if meta.is_file() {
                if !excluded && meta.len() <= MAX_FILE_BYTES as u64 {
                    self.scan_candidate(path_str)?;
                }
            } else if meta.is_dir() && !excluded {
                self.walk_dir(&child_path, depth + 1)?;
            }
        }
        Ok(())
    }

    fn scan_candidate(&mut self, path_str: &str) -> Result<(), i32> {
        if self.full() {
            return Ok(());
        }
        let file_bytes = read_file(path_str, self.cancelled)?;
        self.scanned += 1;
        let bytes = match file_bytes {
            FileBytes::Skip => return Ok(()),
            FileBytes::Compatibility => return Err(STATUS_COMPATIBILITY),
            FileBytes::Bytes(b) => b,
        };
        let Ok(text) = str::from_utf8(&bytes) else {
            return Err(STATUS_COMPATIBILITY);
        };
        if self.needs_caseless_text && !all_ascii_or_caseless_non_ascii(text) {
            return Err(STATUS_COMPATIBILITY);
        }
        let next_path_index = self.hit_paths.len();
        let before_rows = self.rows.rows;
        scan_lines_params(
            self.req.max_results,
            self.req.context,
            self.req.files_only,
            &self.needle,
            next_path_index,
            text,
            self.cancelled,
            &mut self.rows,
        )?;
        if self.rows.rows > before_rows {
            self.hit_paths.push(path_str.to_owned());
        }
        Ok(())
    }
}

fn walk_and_scan(req: &WalkRequest<'_>, cancelled: &AtomicBool) -> Result<Vec<u8>, i32> {
    let needle = LiteralNeedle::new(req.query, req.ignore_ascii_case, cancelled)?;
    let needs_caseless_text = matches!(needle, LiteralNeedle::AsciiCaseFold { .. });
    let mut ctx = WalkContext {
        req,
        needle,
        needs_caseless_text,
        cancelled,
        scanned: 0,
        hit_paths: Vec::new(),
        rows: Response::new(),
    };
    ctx.walk_dir(Path::new(req.root), 0)?;
    if cancelled.load(Ordering::Acquire) {
        return Err(STATUS_CANCELLED);
    }
    let row_payload = &ctx.rows.bytes[16..];
    let mut total_bytes = 16usize + row_payload.len();
    for p in &ctx.hit_paths {
        total_bytes = total_bytes
            .checked_add(4 + p.len())
            .filter(|&n| n <= MAX_RESPONSE_BYTES)
            .ok_or(STATUS_COMPATIBILITY)?;
    }
    let mut out = Vec::with_capacity(total_bytes);
    out.extend_from_slice(&MAGIC_WALK.to_le_bytes());
    out.extend_from_slice(&(ctx.scanned as u32).to_le_bytes());
    out.extend_from_slice(&(ctx.hit_paths.len() as u32).to_le_bytes());
    out.extend_from_slice(&(ctx.rows.rows as u32).to_le_bytes());
    for p in &ctx.hit_paths {
        let b = p.as_bytes();
        out.extend_from_slice(&(b.len() as u32).to_le_bytes());
        out.extend_from_slice(b);
    }
    out.extend_from_slice(row_payload);
    Ok(out)
}

/// # Safety
/// `request` (`length` readable bytes) and `output` (writable `SearchBuffer`) must be valid for
/// this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_search_walk_and_scan(
    id: u64,
    request: *const u8,
    length: usize,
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
    if request.is_null() || length == 0 || length > MAX_REQUEST_BYTES {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let cancelled = task(id).ok_or(STATUS_REQUEST_ERROR)?;
        check_cancelled(&cancelled)?;
        let bytes = unsafe { slice::from_raw_parts(request, length) };
        let parsed = WalkRequest::parse(bytes).ok_or(STATUS_REQUEST_ERROR)?;
        let encoded = walk_and_scan(&parsed, &cancelled)?;
        let owned = encoded.into_boxed_slice();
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
    use std::time::{SystemTime, UNIX_EPOCH};

    fn temp_dir(tag: &str) -> std::path::PathBuf {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("sx-file-grep-{tag}-{nonce}"));
        fs::create_dir_all(&dir).expect("create temp dir");
        dir
    }

    fn build_walk_req(
        root: &Path,
        query: &str,
        exclude: &str,
        context: u32,
        flags: u32,
        max_files: u32,
        limit: u32,
    ) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(&MAGIC_WALK.to_le_bytes());
        out.extend_from_slice(&12u32.to_le_bytes());
        out.extend_from_slice(&max_files.to_le_bytes());
        out.extend_from_slice(&limit.to_le_bytes());
        out.extend_from_slice(&context.to_le_bytes());
        out.extend_from_slice(&flags.to_le_bytes());
        out.extend_from_slice(&(MAX_FILE_BYTES as u32).to_le_bytes());
        for s in [root.to_str().unwrap(), query, exclude] {
            let b = s.as_bytes();
            out.extend_from_slice(&(b.len() as u32).to_le_bytes());
            out.extend_from_slice(b);
        }
        out
    }

    #[test]
    fn walk_and_scan_skips_excluded_dirs_binary_files_and_emits_only_hit_paths() {
        let dir = temp_dir("walk");
        fs::create_dir_all(dir.join(".git")).unwrap();
        fs::create_dir_all(dir.join("src")).unwrap();
        fs::write(dir.join(".git/ignored.txt"), "needle\n").unwrap();
        fs::write(dir.join("src/bin.dat"), b"needle\0binary").unwrap();
        fs::write(dir.join("src/miss.txt"), "nothing here\n").unwrap();
        fs::write(dir.join("src/hit.kt"), "line1\nval NEEDLE = 1\nline3\n").unwrap();

        let req_bytes = build_walk_req(&dir, "needle", ".git", 1, 2, 400, 60);
        let parsed = WalkRequest::parse(&req_bytes).unwrap();
        let never = AtomicBool::new(false);
        let res = walk_and_scan(&parsed, &never).unwrap();
        assert_eq!(u32::from_le_bytes(res[0..4].try_into().unwrap()), MAGIC_WALK);
        let scanned = u32::from_le_bytes(res[4..8].try_into().unwrap());
        let path_count = u32::from_le_bytes(res[8..12].try_into().unwrap());
        let row_count = u32::from_le_bytes(res[12..16].try_into().unwrap());
        assert_eq!(scanned, 3); // bin.dat + miss.txt + hit.kt (skipping .git)
        assert_eq!(path_count, 1); // only hit.kt emitted in path table
        assert_eq!(row_count, 3); // context 1: line1 (-), line2 (:), line3 (-)

        let _ = fs::remove_dir_all(&dir);
    }
}
