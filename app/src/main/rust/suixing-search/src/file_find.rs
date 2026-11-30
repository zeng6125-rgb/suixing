//! Native depth-first file enumeration. ASCII predicates stay native; Java-compatible Unicode
//! or unusual glob predicates return synchronously to Kotlin on this same calling thread.

use crate::{
    Input, LiteralNeedle, STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer,
    all_ascii_or_caseless_non_ascii, check_cancelled, is_native_case_fold_query, task,
};
use std::borrow::Cow;
use std::ffi::c_void;
use std::fs;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::{Path, PathBuf};
use std::ptr;
use std::slice;
use std::sync::atomic::AtomicBool;
use std::time::{Duration, Instant};

const MAGIC: u32 = 0x3146_5853;
const MAX_REQUEST: usize = 1024 * 1024;
const MAX_RESPONSE: usize = 4 * 1024 * 1024;
const MAX_NATIVE_PATTERN: usize = 4096;
const CALLBACK_FAILED: i32 = 4;
const KOTLIN_COMPATIBILITY: i32 = 5;
const TIME_END: i32 = 6;

type Predicate = unsafe extern "C" fn(*mut c_void, u32, *const u8, usize) -> i32;

struct Request<'a> {
    kind: u32,
    max_depth: u32,
    limit: usize,
    max_visited: u32,
    time_budget_ms: u32,
    root: &'a str,
    name: &'a str,
    pattern: &'a str,
    exclude: &'a str,
}

impl<'a> Request<'a> {
    fn parse(bytes: &'a [u8]) -> Option<Self> {
        let mut input = Input { bytes, at: 0 };
        if input.u32()? != MAGIC {
            return None;
        }
        let kind = input.u32()?;
        let max_depth = input.u32()?;
        let limit = input.u32()? as usize;
        let max_visited = input.u32()?;
        let time_budget_ms = input.u32()?;
        let root = input.string()?;
        let name = input.string()?;
        let pattern = input.string()?;
        let exclude = input.string()?;
        if kind > 2
            || !(1..=30).contains(&max_depth)
            || !(1..=500).contains(&limit)
            || !(100..=500_000).contains(&max_visited)
            // Kotlin has already spent part of the overall budget preparing the request.
            || !(1..=60_000).contains(&time_budget_ms)
            || !Path::new(root).is_absolute()
            || root.contains('\0')
            || (name.is_empty() && pattern.is_empty())
            || input.at != bytes.len()
        {
            return None;
        }
        Some(Self {
            kind,
            max_depth,
            limit,
            max_visited,
            time_budget_ms,
            root,
            name,
            pattern,
            exclude,
        })
    }
}

/// The callback uses mode 0 for a candidate matcher and 1 for a directory-prefix predicate.
/// It returns 0/1, or a negative value while preserving a pending JNI exception.
///
/// # Safety
/// Request/output memory and callback/context must remain valid throughout the synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_find_scan(
    id: u64,
    request: *const u8,
    len: usize,
    predicate: Option<Predicate>,
    context: *mut c_void,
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
    if request.is_null() || len == 0 || len > MAX_REQUEST {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let cancelled = task(id).ok_or(STATUS_REQUEST_ERROR)?;
        check_cancelled(&cancelled)?;
        let bytes = unsafe { slice::from_raw_parts(request, len) };
        let request = Request::parse(bytes).ok_or(STATUS_REQUEST_ERROR)?;
        let bytes = match Find::new(&request, &cancelled, predicate, context) {
            Ok(mut state) => {
                match state.walk(Path::new(request.root), 0) {
                    Ok(()) => {}
                    Err(TIME_END) => state.reason = 3,
                    Err(error) => return Err(error),
                }
                state.response()?
            }
            // Preparation consumes the same budget as walking, but visits no filesystem nodes.
            Err(TIME_END) => encode_response(0, 3, Vec::new())?,
            Err(error) => return Err(error),
        };
        check_cancelled(&cancelled)?;
        let bytes = bytes.into_boxed_slice();
        let len = bytes.len();
        let data = Box::into_raw(bytes) as *mut u8;
        unsafe {
            output.write(SearchBuffer { data, len });
        }
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(error)) => error,
        Err(_) => STATUS_PANIC,
    }
}

struct Clock<'a> {
    cancelled: &'a AtomicBool,
    started: Instant,
    budget: Duration,
}

impl Clock<'_> {
    fn check(&self) -> Result<(), i32> {
        check_cancelled(self.cancelled)?;
        if self.started.elapsed() >= self.budget {
            Err(TIME_END)
        } else {
            Ok(())
        }
    }
}

struct Find<'a> {
    request: &'a Request<'a>,
    clock: Clock<'a>,
    predicate: Option<Predicate>,
    context: *mut c_void,
    base: String,
    prefix: Vec<&'a str>,
    glob: Option<Glob>,
    name: Option<LiteralNeedle<'a>>,
    visited: u32,
    reason: u32,
    hits: Vec<String>,
    glob_chars: Vec<char>,
    glob_curr: Vec<bool>,
    glob_next: Vec<bool>,
}

impl<'a> Find<'a> {
    fn new(
        request: &'a Request<'a>,
        cancelled: &'a AtomicBool,
        predicate: Option<Predicate>,
        context: *mut c_void,
    ) -> Result<Self, i32> {
        let clock = Clock {
            cancelled,
            started: Instant::now(),
            budget: Duration::from_millis(request.time_budget_ms as u64),
        };
        clock.check()?;
        let prefix_text = request
            .pattern
            .trim_start_matches('/')
            .rsplit_once('/')
            .map(|(prefix, _)| prefix)
            .unwrap_or("");
        let prefix = prefix_text
            .split('/')
            .take_while(|part| !part.is_empty() && !part.contains('*') && !part.contains('?'))
            .collect();
        clock.check()?;
        let glob = if request.pattern.is_empty() {
            None
        } else {
            Glob::compile(request.pattern)
        };
        clock.check()?;
        let name = if request.pattern.is_empty() && is_native_case_fold_query(request.name) {
            Some(LiteralNeedle::new(request.name, true, cancelled)?)
        } else {
            None
        };
        clock.check()?;
        let base = normalize_slashes(request.root)
            .trim_end_matches('/')
            .to_owned()
            + "/";
        clock.check()?;
        Ok(Self {
            request,
            clock,
            predicate,
            context,
            base,
            prefix,
            glob,
            name,
            visited: 0,
            reason: 0,
            hits: Vec::with_capacity(request.limit),
            glob_chars: Vec::with_capacity(256),
            glob_curr: Vec::with_capacity(256),
            glob_next: Vec::with_capacity(256),
        })
    }

    fn stopped(&mut self) -> Result<bool, i32> {
        check_cancelled(self.clock.cancelled)?;
        self.reason = if self.hits.len() >= self.request.limit {
            1
        } else if self.visited >= self.request.max_visited {
            2
        } else if self.clock.started.elapsed() >= self.clock.budget {
            3
        } else {
            return Ok(false);
        };
        Ok(true)
    }

    fn callback(&self, path: &str, mode: u32) -> Result<bool, i32> {
        self.clock.check()?;
        let callback = self.predicate.ok_or(STATUS_REQUEST_ERROR)?;
        let value = unsafe { callback(self.context, mode, path.as_ptr(), path.len()) };
        // Callback exceptions win over time/cancel checks, so JNI keeps their original cause.
        if value < 0 {
            return Err(CALLBACK_FAILED);
        }
        self.clock.check()?;
        match value {
            0 => Ok(false),
            1 => Ok(true),
            _ => Err(STATUS_REQUEST_ERROR),
        }
    }

    fn walk(&mut self, directory: &Path, depth: u32) -> Result<(), i32> {
        if depth > self.request.max_depth || self.stopped()? {
            return Ok(());
        }
        let entries = match fs::read_dir(directory) {
            Ok(entries) => entries,
            Err(_) => return Ok(()),
        };
        // Snapshot this directory's enumeration order before descending, like File.listFiles().
        // More than the remaining visit budget plus one cannot be reached by the old walker.
        let remaining = (self.request.max_visited - self.visited) as usize + 1;
        let mut children: Vec<PathBuf> = Vec::new();
        for entry in entries.take(remaining) {
            self.clock.check()?;
            if let Ok(entry) = entry {
                children.push(entry.path());
            }
        }
        for child in children {
            if self.stopped()? {
                return Ok(());
            }
            let path = child.to_str().ok_or(KOTLIN_COMPATIBILITY)?;
            let metadata = fs::metadata(&child).ok(); // Follow symlinks, as File.isDirectory/isFile do.
            let is_dir = metadata.as_ref().is_some_and(|metadata| metadata.is_dir());
            let is_file = metadata.as_ref().is_some_and(|metadata| metadata.is_file());
            self.visited += 1;
            let excluded = !self.request.exclude.is_empty() && path.contains(self.request.exclude);
            let kind_ok = match self.request.kind {
                1 => is_dir,
                2 => true,
                _ => is_file,
            };
            if kind_ok && !excluded && self.matches(path, &child)? {
                self.hits.push(path.to_owned());
            }
            if is_dir && !excluded && self.descend(path)? {
                self.walk(&child, depth + 1)?;
            }
        }
        Ok(())
    }

    fn matches(&mut self, path: &str, child: &Path) -> Result<bool, i32> {
        if self.request.pattern.is_empty() {
            let name = child
                .file_name()
                .and_then(|name| name.to_str())
                .ok_or(KOTLIN_COMPATIBILITY)?;
            return match &self.name {
                Some(needle)
                    if matches!(needle, LiteralNeedle::Sensitive { .. })
                        || all_ascii_or_caseless_non_ascii(name) =>
                {
                    self.clock.check()?;
                    let result = needle.matches(name, self.clock.cancelled)?;
                    self.clock.check()?;
                    Ok(result)
                }
                _ => self.callback(path, 0),
            };
        }
        let normalized;
        let value = if self.request.pattern.contains('/') {
            normalized = normalize_slashes(path);
            normalized
                .strip_prefix(&self.base)
                .unwrap_or(normalized.as_ref())
        } else {
            child
                .file_name()
                .and_then(|name| name.to_str())
                .ok_or(KOTLIN_COMPATIBILITY)?
        };
        if let Some(glob) = &self.glob
            && (value.is_ascii() || all_ascii_or_caseless_non_ascii(value))
        {
            return glob.matches(
                value,
                &self.clock,
                &mut self.glob_chars,
                &mut self.glob_curr,
                &mut self.glob_next,
            );
        }
        self.callback(path, 0)
    }

    fn descend(&self, path: &str) -> Result<bool, i32> {
        if self.prefix.is_empty() {
            return Ok(true);
        }
        let normalized = normalize_slashes(path);
        let relative = normalized
            .strip_prefix(&self.base)
            .unwrap_or(normalized.as_ref());
        for (part, expected) in relative.split('/').zip(&self.prefix) {
            self.clock.check()?;
            if part.is_ascii() && expected.is_ascii() {
                if !part.eq_ignore_ascii_case(expected) {
                    return Ok(false);
                }
            } else if all_ascii_or_caseless_non_ascii(part)
                && all_ascii_or_caseless_non_ascii(expected)
            {
                if !part
                    .chars()
                    .map(|ch| ch.to_ascii_lowercase())
                    .eq(expected.chars().map(|ch| ch.to_ascii_lowercase()))
                {
                    return Ok(false);
                }
            } else {
                return self.callback(path, 1);
            }
        }
        Ok(true)
    }

    fn response(self) -> Result<Vec<u8>, i32> {
        encode_response(self.visited, self.reason, self.hits)
    }
}

fn encode_response(visited: u32, reason: u32, hits: Vec<String>) -> Result<Vec<u8>, i32> {
    let size = 16usize
        .checked_add(hits.iter().map(|path| 4 + path.len()).sum())
        .ok_or(STATUS_REQUEST_ERROR)?;
    if size > MAX_RESPONSE {
        return Err(KOTLIN_COMPATIBILITY);
    }
    let mut bytes = Vec::with_capacity(size);
    for integer in [MAGIC, visited, reason, hits.len() as u32] {
        bytes.extend_from_slice(&integer.to_le_bytes());
    }
    for path in hits {
        bytes.extend_from_slice(&(path.len() as u32).to_le_bytes());
        bytes.extend_from_slice(path.as_bytes());
    }
    Ok(bytes)
}

#[derive(Clone, Copy)]
enum Token {
    Literal(u8),
    LiteralChar(char),
    One(bool),
    Star(bool),
} // bool means regex dot: excludes CR/LF in ASCII/BMP.

struct Glob {
    ascii_only: bool,
    tokens: Vec<Token>,
}

impl Glob {
    fn compile(pattern: &str) -> Option<Self> {
        // The legacy Regex builder leaves backslashes and braces unescaped. Keep its escapes
        // and quantifier behavior in Kotlin instead of interpreting them as literal glob tokens.
        if !is_native_case_fold_query(pattern)
            || pattern
                .bytes()
                .any(|byte| matches!(byte, b'\\' | b'{' | b'}' | b'\r' | b'\n'))
            || pattern.len() > MAX_NATIVE_PATTERN
        {
            return None;
        }
        let ascii_only = pattern.is_ascii();
        let path = pattern.contains('/');
        let slice = if path {
            pattern.trim_start_matches('/')
        } else {
            pattern
        };
        let mut iter = slice.chars().peekable();
        let mut tokens = Vec::with_capacity(slice.len());
        while let Some(ch) = iter.next() {
            match ch {
                '*' if path && iter.peek() == Some(&'*') => {
                    iter.next();
                    if !matches!(tokens.last(), Some(Token::Star(true))) {
                        tokens.push(Token::Star(true));
                    }
                }
                '*' => {
                    let dot = !path;
                    if !matches!(tokens.last(), Some(Token::Star(prev)) if *prev == dot) {
                        tokens.push(Token::Star(dot));
                    }
                }
                '?' => tokens.push(Token::One(!path)),
                _ if ch.is_ascii() => tokens.push(Token::Literal((ch as u8).to_ascii_lowercase())),
                _ => tokens.push(Token::LiteralChar(ch)),
            }
        }
        Some(Self { ascii_only, tokens })
    }

    fn matches(
        &self,
        value: &str,
        clock: &Clock<'_>,
        chars: &mut Vec<char>,
        current: &mut Vec<bool>,
        next: &mut Vec<bool>,
    ) -> Result<bool, i32> {
        if self.ascii_only && value.is_ascii() {
            return self.matches_bytes(value.as_bytes(), clock, current, next);
        }
        chars.clear();
        chars.extend(value.chars());
        self.matches_chars(chars, clock, current, next)
    }

    fn matches_bytes(
        &self,
        bytes: &[u8],
        clock: &Clock<'_>,
        current: &mut Vec<bool>,
        next: &mut Vec<bool>,
    ) -> Result<bool, i32> {
        let needed = bytes.len() + 1;
        current.clear();
        current.resize(needed, false);
        next.clear();
        next.resize(needed, false);
        current[0] = true;
        let mut work = 0usize;
        for token in &self.tokens {
            work += needed;
            if work >= 8192 {
                work = 0;
                clock.check()?;
            }
            next.fill(false);
            match *token {
                Token::Literal(lower) => {
                    for (at, &byte) in bytes.iter().enumerate() {
                        if current[at] && byte.to_ascii_lowercase() == lower {
                            next[at + 1] = true;
                        }
                    }
                }
                Token::LiteralChar(_) => {}
                Token::One(dot) => {
                    for (at, &byte) in bytes.iter().enumerate() {
                        if current[at] && allowed(byte, dot) {
                            next[at + 1] = true;
                        }
                    }
                }
                Token::Star(dot) => {
                    let mut active = false;
                    for at in 0..needed {
                        if current[at] {
                            active = true;
                        }
                        if active {
                            next[at] = true;
                            if at < bytes.len() && !allowed(bytes[at], dot) {
                                active = false;
                            }
                        }
                    }
                }
            }
            std::mem::swap(current, next);
        }
        clock.check()?;
        Ok(current[bytes.len()])
    }

    fn matches_chars(
        &self,
        chars: &[char],
        clock: &Clock<'_>,
        current: &mut Vec<bool>,
        next: &mut Vec<bool>,
    ) -> Result<bool, i32> {
        let needed = chars.len() + 1;
        current.clear();
        current.resize(needed, false);
        next.clear();
        next.resize(needed, false);
        current[0] = true;
        let mut work = 0usize;
        for token in &self.tokens {
            work += needed;
            if work >= 8192 {
                work = 0;
                clock.check()?;
            }
            next.fill(false);
            match *token {
                Token::Literal(lower) => {
                    for (at, &ch) in chars.iter().enumerate() {
                        if current[at] && ch.is_ascii() && (ch as u8).to_ascii_lowercase() == lower
                        {
                            next[at + 1] = true;
                        }
                    }
                }
                Token::LiteralChar(expected) => {
                    for (at, &ch) in chars.iter().enumerate() {
                        if current[at] && ch == expected {
                            next[at + 1] = true;
                        }
                    }
                }
                Token::One(dot) => {
                    for (at, &ch) in chars.iter().enumerate() {
                        if current[at] && allowed_char(ch, dot) {
                            next[at + 1] = true;
                        }
                    }
                }
                Token::Star(dot) => {
                    let mut active = false;
                    for at in 0..needed {
                        if current[at] {
                            active = true;
                        }
                        if active {
                            next[at] = true;
                            if at < chars.len() && !allowed_char(chars[at], dot) {
                                active = false;
                            }
                        }
                    }
                }
            }
            std::mem::swap(current, next);
        }
        clock.check()?;
        Ok(current[chars.len()])
    }
}

fn normalize_slashes(path: &str) -> Cow<'_, str> {
    if path.as_bytes().contains(&b'\\') {
        Cow::Owned(path.replace('\\', "/"))
    } else {
        Cow::Borrowed(path)
    }
}

fn allowed(byte: u8, dot: bool) -> bool {
    if dot {
        byte != b'\n' && byte != b'\r'
    } else {
        byte != b'/'
    }
}

fn allowed_char(ch: char, dot: bool) -> bool {
    if dot {
        ch != '\n' && ch != '\r'
    } else {
        ch != '/'
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::AtomicUsize;

    fn encode_test_request(root: &Path, name: &str, pattern: &str) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(&MAGIC.to_le_bytes());
        out.extend_from_slice(&0u32.to_le_bytes()); // kind = file
        out.extend_from_slice(&10u32.to_le_bytes());
        out.extend_from_slice(&50u32.to_le_bytes());
        out.extend_from_slice(&500u32.to_le_bytes());
        out.extend_from_slice(&5_000u32.to_le_bytes());
        for s in [root.to_str().unwrap(), name, pattern, ""] {
            let b = s.as_bytes();
            out.extend_from_slice(&(b.len() as u32).to_le_bytes());
            out.extend_from_slice(b);
        }
        out
    }

    unsafe extern "C" fn counting_reject_callback(
        ctx: *mut c_void,
        _mode: u32,
        _path: *const u8,
        _len: usize,
    ) -> i32 {
        let count = unsafe { &*(ctx as *const AtomicUsize) };
        count.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
        0
    }

    fn decode_hits(buf: &[u8]) -> Vec<String> {
        assert_eq!(u32::from_le_bytes(buf[0..4].try_into().unwrap()), MAGIC);
        let count = u32::from_le_bytes(buf[12..16].try_into().unwrap()) as usize;
        let mut off = 16;
        let mut hits = Vec::with_capacity(count);
        for _ in 0..count {
            let len = u32::from_le_bytes(buf[off..off + 4].try_into().unwrap()) as usize;
            off += 4;
            hits.push(String::from_utf8(buf[off..off + len].to_vec()).unwrap());
            off += len;
        }
        hits
    }

    #[test]
    fn cjk_name_and_glob_stay_native_without_jni_callbacks() {
        let nonce = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("sx-find-{nonce}"));
        let docs = dir.join("文档");
        let other = dir.join("其他");
        std::fs::create_dir_all(&docs).unwrap();
        std::fs::create_dir_all(&other).unwrap();
        let target_md = docs.join("笔记Key.md");
        let target_txt = docs.join("日志.txt");
        let skipped_md = other.join("笔记Key.md");
        std::fs::write(&target_md, "a").unwrap();
        std::fs::write(&target_txt, "b").unwrap();
        std::fs::write(&skipped_md, "c").unwrap();

        let cancelled = AtomicBool::new(false);
        let callbacks = AtomicUsize::new(0);
        let ctx = (&callbacks as *const AtomicUsize) as *mut c_void;

        // 1. CJK + ASCII mixed name search stays native.
        let req_bytes = encode_test_request(&dir, "笔记key", "");
        let req = Request::parse(&req_bytes).unwrap();
        let mut state = Find::new(&req, &cancelled, Some(counting_reject_callback), ctx).unwrap();
        state.walk(&dir, 0).unwrap();
        let hits = decode_hits(&state.response().unwrap());
        assert_eq!(hits.len(), 2);
        assert_eq!(callbacks.load(std::sync::atomic::Ordering::SeqCst), 0);

        // 2. CJK prefix + ASCII/CJK glob matches cleanly with zero callbacks.
        let req_bytes = encode_test_request(&dir, "", "文档/笔记?ey.MD");
        let req = Request::parse(&req_bytes).unwrap();
        let mut state = Find::new(&req, &cancelled, Some(counting_reject_callback), ctx).unwrap();
        state.walk(&dir, 0).unwrap();
        let hits = decode_hits(&state.response().unwrap());
        assert_eq!(hits.len(), 1);
        assert!(hits[0].ends_with("笔记Key.md"));
        assert_eq!(callbacks.load(std::sync::atomic::Ordering::SeqCst), 0);

        // 3. Cased non-ASCII filenames fall back via predicate callback for exact JVM folding.
        let cased = docs.join("Übung.md");
        std::fs::write(&cased, "d").unwrap();
        let req_bytes = encode_test_request(&dir, "", "*.md");
        let req = Request::parse(&req_bytes).unwrap();
        let mut state = Find::new(&req, &cancelled, Some(counting_reject_callback), ctx).unwrap();
        state.walk(&dir, 0).unwrap();
        assert_eq!(callbacks.load(std::sync::atomic::Ordering::SeqCst), 1);

        let _ = std::fs::remove_dir_all(&dir);
    }
}
