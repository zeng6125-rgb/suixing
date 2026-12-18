//! Single-JNI recursive directory tree grep (`grep_files`) for both literal and regex queries.
//!
//! Uses `entry.file_type()` (`d_type`) to avoid redundant `stat()` syscalls, reuses a single
//! scratch buffer across files, runs SIMD `memmem` prefiltering, and executes regexes on a
//! zero-allocation linear-time Thompson NFA (`grep_regex.rs`). Falls back cleanly via
//! `STATUS_COMPATIBILITY (4)` whenever JVM Unicode or exotic Java regex semantics are needed.

use crate::grep_regex::{GrepRegex, NfaScratch};
use crate::{
    FileReadStatus, LiteralNeedle, MAX_FILE_BYTES, MAX_QUERY_BYTES, MAX_RESULTS, Response,
    STATUS_CANCELLED, STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer,
    all_ascii_or_caseless_non_ascii, check_cancelled, count_lines_between, emit, find_line_end,
    is_native_case_fold_query, read_file_into, scan_lines_params, task,
};
use std::collections::VecDeque;
use std::fs;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::Path;
use std::ptr;
use std::slice;
use std::str;
use std::sync::atomic::{AtomicBool, Ordering};

const MAGIC_WALK: u32 = 0x3252_5853; // "SXR2"
const STATUS_COMPATIBILITY: i32 = 4;
const FLAG_FILES_ONLY: u32 = 1;
const FLAG_IGNORE_CASE: u32 = 2;
const FLAG_REGEX: u32 = 4;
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
    regex: bool,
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
            || flags > (FLAG_FILES_ONLY | FLAG_IGNORE_CASE | FLAG_REGEX)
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
        let ignore_ascii_case = flags & FLAG_IGNORE_CASE != 0;
        let regex = flags & FLAG_REGEX != 0;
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
            files_only: flags & FLAG_FILES_ONLY != 0,
            ignore_ascii_case,
            regex,
            root,
            query,
            exclude,
        })
    }
}

enum Matcher<'a> {
    Literal(LiteralNeedle<'a>),
    Regex {
        compiled: GrepRegex,
        scratch: NfaScratch,
    },
}

struct WalkContext<'a> {
    req: &'a WalkRequest<'a>,
    matcher: Matcher<'a>,
    needs_caseless_text: bool,
    needs_ascii_text: bool,
    cancelled: &'a AtomicBool,
    scanned: usize,
    file_buf: Vec<u8>,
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
        let mut path_buf = dir.to_str().ok_or(STATUS_COMPATIBILITY)?.to_owned();
        if !path_buf.ends_with('/') && !path_buf.ends_with('\\') {
            path_buf.push(std::path::MAIN_SEPARATOR);
        }
        let prefix_len = path_buf.len();
        for item in read_dir {
            check_cancelled(self.cancelled)?;
            if self.full() {
                return Ok(());
            }
            let Ok(entry) = item else {
                continue;
            };
            let os_name = entry.file_name();
            let Some(name_str) = os_name.to_str() else {
                return Err(STATUS_COMPATIBILITY);
            };
            path_buf.truncate(prefix_len);
            path_buf.push_str(name_str);
            // Check exclusion BEFORE file_type/metadata to avoid stat() on ignored subtrees.
            if !self.req.exclude.is_empty() && path_buf.contains(self.req.exclude) {
                continue;
            }
            match entry.file_type() {
                Ok(ft) if ft.is_dir() => {
                    let next_dir = Path::new(&path_buf).to_path_buf();
                    self.walk_dir(&next_dir, depth + 1)?;
                }
                Ok(ft) if ft.is_file() => {
                    self.scan_candidate(&path_buf, true)?;
                }
                Ok(ft) if !ft.is_symlink() => {
                    // Skip sockets, FIFOs, and device nodes without stat().
                }
                _ => {
                    let child_path = Path::new(&path_buf);
                    let Ok(meta) = fs::metadata(child_path) else {
                        continue;
                    };
                    if meta.is_file() {
                        if meta.len() <= MAX_FILE_BYTES as u64 {
                            self.scan_candidate(&path_buf, false)?;
                        }
                    } else if meta.is_dir() {
                        let next_dir = child_path.to_path_buf();
                        self.walk_dir(&next_dir, depth + 1)?;
                    }
                }
            }
        }
        Ok(())
    }

    fn scan_candidate(&mut self, path_str: &str, known_regular: bool) -> Result<(), i32> {
        if self.full() {
            return Ok(());
        }
        match read_file_into(path_str, known_regular, &mut self.file_buf, self.cancelled)? {
            FileReadStatus::TooLarge => return Ok(()),
            FileReadStatus::Skip => {
                self.scanned += 1;
                return Ok(());
            }
            FileReadStatus::Compatibility => return Err(STATUS_COMPATIBILITY),
            FileReadStatus::Ready => {
                self.scanned += 1;
            }
        }
        let Ok(text) = str::from_utf8(&self.file_buf) else {
            return Err(STATUS_COMPATIBILITY);
        };
        if self.needs_ascii_text && !text.is_ascii() {
            return Err(STATUS_COMPATIBILITY);
        }
        if self.needs_caseless_text && !all_ascii_or_caseless_non_ascii(text) {
            return Err(STATUS_COMPATIBILITY);
        }
        let next_path_index = self.hit_paths.len();
        let before_rows = self.rows.rows;
        match &mut self.matcher {
            Matcher::Literal(needle) => {
                scan_lines_params(
                    self.req.max_results,
                    self.req.context,
                    self.req.files_only,
                    needle,
                    next_path_index,
                    text,
                    self.cancelled,
                    &mut self.rows,
                )?;
            }
            Matcher::Regex { compiled, scratch } => {
                scan_regex_lines(
                    self.req.max_results,
                    self.req.context,
                    self.req.files_only,
                    compiled,
                    scratch,
                    next_path_index,
                    text,
                    self.cancelled,
                    &mut self.rows,
                )?;
            }
        }
        if self.rows.rows > before_rows {
            self.hit_paths.push(path_str.to_owned());
        }
        Ok(())
    }
}

#[allow(clippy::too_many_arguments)]
fn scan_regex_lines(
    max_results: usize,
    context: usize,
    files_only: bool,
    regex: &GrepRegex,
    scratch: &mut NfaScratch,
    path: usize,
    text: &str,
    cancelled: &AtomicBool,
    response: &mut Response,
) -> Result<(), i32> {
    let bytes = text.as_bytes();
    if regex.has_prefilter() {
        let Some(first_hit) = regex.prefilter_find_from(bytes, 0, cancelled)? else {
            return Ok(());
        };
        if files_only {
            let mut cursor = 0usize;
            let mut pending_hit = Some(first_hit);
            while let Some(hit) = match pending_hit.take() {
                Some(h) => Some(h),
                None => regex.prefilter_find_from(bytes, cursor, cancelled)?,
            } {
                let line_start = memchr::memrchr2(b'\n', b'\r', &bytes[cursor..hit])
                    .map_or(cursor, |rel| cursor + rel + 1);
                let line_end = find_line_end(bytes, hit, cancelled)?;
                let line = &text[line_start..line_end];
                if regex.is_match(line, scratch) {
                    response.row(path, 0, 2, "", cancelled)?;
                    return Ok(());
                }
                if line_end == bytes.len() {
                    return Ok(());
                }
                let mut next = line_end + 1;
                if bytes[line_end] == b'\r' && next < bytes.len() && bytes[next] == b'\n' {
                    next += 1;
                }
                cursor = next;
            }
            return Ok(());
        }
        if context == 0 {
            let mut cursor = 0usize;
            let mut number = 1u32;
            let mut pending_hit = Some(first_hit);
            while response.rows < max_results {
                let hit_opt = match pending_hit.take() {
                    Some(h) => Some(h),
                    None => regex.prefilter_find_from(bytes, cursor, cancelled)?,
                };
                let Some(hit) = hit_opt else {
                    return Ok(());
                };
                let line_start = memchr::memrchr2(b'\n', b'\r', &bytes[cursor..hit])
                    .map_or(cursor, |rel| cursor + rel + 1);
                number += count_lines_between(bytes, cursor, line_start);
                let line_end = find_line_end(bytes, hit, cancelled)?;
                let line = &text[line_start..line_end];
                if regex.is_match(line, scratch) {
                    response.row(path, number, 0, line, cancelled)?;
                }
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
        let matched = regex.is_match(line, scratch);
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
    }
}

fn walk_and_scan(req: &WalkRequest<'_>, cancelled: &AtomicBool) -> Result<Vec<u8>, i32> {
    let (matcher, needs_caseless_text, needs_ascii_text) = if req.regex {
        let compiled =
            GrepRegex::compile(req.query, req.ignore_ascii_case).map_err(|_| STATUS_COMPATIBILITY)?;
        let caseless = compiled.needs_caseless_text();
        let ascii_only = compiled.needs_ascii_text();
        let scratch = NfaScratch::new(compiled.num_states());
        (Matcher::Regex { compiled, scratch }, caseless, ascii_only)
    } else {
        let needle = LiteralNeedle::new(req.query, req.ignore_ascii_case, cancelled)?;
        let caseless = matches!(needle, LiteralNeedle::AsciiCaseFold { .. });
        (Matcher::Literal(needle), caseless, false)
    };
    let mut ctx = WalkContext {
        req,
        matcher,
        needs_caseless_text,
        needs_ascii_text,
        cancelled,
        scanned: 0,
        file_buf: Vec::with_capacity(32 * 1024),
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

    fn decode_rows(res: &[u8]) -> (u32, Vec<String>, Vec<(u32, u32, u32, String)>) {
        assert_eq!(u32::from_le_bytes(res[0..4].try_into().unwrap()), MAGIC_WALK);
        let scanned = u32::from_le_bytes(res[4..8].try_into().unwrap());
        let path_count = u32::from_le_bytes(res[8..12].try_into().unwrap()) as usize;
        let row_count = u32::from_le_bytes(res[12..16].try_into().unwrap()) as usize;
        let mut off = 16usize;
        let mut paths = Vec::with_capacity(path_count);
        for _ in 0..path_count {
            let len = u32::from_le_bytes(res[off..off + 4].try_into().unwrap()) as usize;
            off += 4;
            paths.push(String::from_utf8(res[off..off + len].to_vec()).unwrap());
            off += len;
        }
        let mut rows = Vec::with_capacity(row_count);
        for _ in 0..row_count {
            let file_idx = u32::from_le_bytes(res[off..off + 4].try_into().unwrap());
            let number = u32::from_le_bytes(res[off + 4..off + 8].try_into().unwrap());
            let marker = u32::from_le_bytes(res[off + 8..off + 12].try_into().unwrap());
            let len = u32::from_le_bytes(res[off + 12..off + 16].try_into().unwrap()) as usize;
            off += 16;
            let mut u16s = Vec::with_capacity(len);
            for _ in 0..len {
                u16s.push(u16::from_le_bytes(res[off..off + 2].try_into().unwrap()));
                off += 2;
            }
            rows.push((file_idx, number, marker, String::from_utf16(&u16s).unwrap()));
        }
        assert_eq!(off, res.len());
        (scanned, paths, rows)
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

        let req_bytes = build_walk_req(&dir, "needle", ".git", 1, FLAG_IGNORE_CASE, 400, 60);
        let parsed = WalkRequest::parse(&req_bytes).unwrap();
        let never = AtomicBool::new(false);
        let res = walk_and_scan(&parsed, &never).unwrap();
        let (scanned, paths, rows) = decode_rows(&res);
        assert_eq!(scanned, 3); // bin.dat + miss.txt + hit.kt (skipping .git)
        assert_eq!(paths.len(), 1); // only hit.kt emitted in path table
        assert_eq!(rows.len(), 3); // context 1: line1 (-), line2 (:), line3 (-)

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn walk_and_scan_regex_supports_prefilter_context_files_only_empty_line_and_compat_fallback() {
        let dir = temp_dir("regex");
        fs::create_dir_all(dir.join("src")).unwrap();
        fs::write(
            dir.join("src/code.kt"),
            "package demo\r\nfunny()\nprivate fun searchInFiles(a: Int)\n// TODO: clean\n",
        )
        .unwrap();
        fs::write(dir.join("src/miss.kt"), "val x = 1\nval y = 2\n").unwrap();

        let never = AtomicBool::new(false);

        // 1. Prefiltered regex with false-positive prefilter line ("funny()") + CRLF line numbers.
        let req_bytes = build_walk_req(&dir, r"fun\s+\w+\(", ".git", 0, FLAG_REGEX, 400, 60);
        let parsed = WalkRequest::parse(&req_bytes).unwrap();
        let (scanned, paths, rows) = decode_rows(&walk_and_scan(&parsed, &never).unwrap());
        assert_eq!(scanned, 2);
        assert_eq!(paths.len(), 1);
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].1, 3); // line 3
        assert_eq!(rows[0].2, 0); // match marker
        assert_eq!(rows[0].3, "private fun searchInFiles(a: Int)");

        // 2. Regex with context lines + ignore_case.
        let req_bytes = build_walk_req(
            &dir,
            r"todo:\s+clean",
            ".git",
            1,
            FLAG_REGEX | FLAG_IGNORE_CASE,
            400,
            60,
        );
        let parsed = WalkRequest::parse(&req_bytes).unwrap();
        let (_, _, rows) = decode_rows(&walk_and_scan(&parsed, &never).unwrap());
        assert_eq!(rows.len(), 3);
        assert_eq!((rows[0].1, rows[0].2), (3, 1));
        assert_eq!((rows[1].1, rows[1].2), (4, 0));
        assert_eq!((rows[2].1, rows[2].2), (5, 1)); // trailing empty line context

        // 3. Trailing empty line matching `^$`.
        let req_bytes = build_walk_req(&dir, "^$", ".git", 0, FLAG_REGEX, 400, 60);
        let parsed = WalkRequest::parse(&req_bytes).unwrap();
        let (_, _, rows) = decode_rows(&walk_and_scan(&parsed, &never).unwrap());
        assert_eq!(rows.len(), 2); // code.kt line 5 + miss.kt line 3

        // 4. files_only with prefilter.
        let req_bytes = build_walk_req(
            &dir,
            r"TODO|FIXME",
            ".git",
            0,
            FLAG_REGEX | FLAG_FILES_ONLY,
            400,
            60,
        );
        let parsed = WalkRequest::parse(&req_bytes).unwrap();
        let (_, paths, rows) = decode_rows(&walk_and_scan(&parsed, &never).unwrap());
        assert_eq!(paths.len(), 1);
        assert!(paths[0].ends_with("code.kt"));
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].2, 2);

        // 5. Unsupported lookaround returns STATUS_COMPATIBILITY cleanly.
        let req_bytes = build_walk_req(&dir, r"(?=fun)fun", ".git", 0, FLAG_REGEX, 400, 60);
        let parsed = WalkRequest::parse(&req_bytes).unwrap();
        assert_eq!(walk_and_scan(&parsed, &never), Err(STATUS_COMPATIBILITY));

        let _ = fs::remove_dir_all(&dir);
    }
}
