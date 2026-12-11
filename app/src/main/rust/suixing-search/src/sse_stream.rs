//! Stateful SSE byte framing and JSON decoding. One completed event is returned per call so an
//! error in later buffered bytes never discards a delta that the caller has already received.
//! Common text and reasoning events cross the bridge as strings; other events keep their tree.

use crate::{STATUS_CANCELLED, STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR};
use memchr::memchr;
use serde::de::{self, DeserializeSeed, MapAccess, SeqAccess, Visitor};
use serde_json::Value;
use std::borrow::Cow;
use std::collections::{HashMap, HashSet};
use std::fmt;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use std::slice;
use std::str;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

const MAGIC: u32 = 0x3153_5853;
const HEADER_BYTES: usize = 20;
const READ_BYTES: usize = 8192;
const MAX_LINE_BYTES: usize = 3 * 1_048_576 + 16;
const MAX_FRAME_UNITS: usize = 1_048_576;
const MAX_TREE_BYTES: usize = 8 * 1_048_576;
const MAX_DEPTH: usize = 128;
const MAX_NODES: usize = 131_072;
const FLAG_DONE: u32 = 1;
const FLAG_EOF: u32 = 2;
const KIND_NONE: u32 = 0;
const KIND_TREE: u32 = 1;
const KIND_COMPATIBILITY: u32 = 2;
const KIND_ERROR: u32 = 3;
const KIND_NORMALIZE_LINE: u32 = 4;
const KIND_DELTA: u32 = 5;
const KIND_TURN_EVENT: u32 = 6;
const OPT_STRING_NONE: u32 = u32::MAX;

#[repr(C)]
pub struct SseBuffer {
    pub data: *mut u8,
    pub len: usize,
    pub capacity: usize,
}

#[derive(Default)]
struct Registry {
    last_id: u64,
    entries: HashMap<u64, Arc<Stream>>,
}

struct Stream {
    cancelled: AtomicBool,
    state: Mutex<State>,
}

static STREAMS: OnceLock<Mutex<Registry>> = OnceLock::new();

fn registry() -> &'static Mutex<Registry> {
    STREAMS.get_or_init(|| Mutex::new(Registry::default()))
}

fn stream(id: u64) -> Option<Arc<Stream>> {
    if id == 0 || id > i64::MAX as u64 {
        return None;
    }
    registry()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .entries
        .get(&id)
        .cloned()
}

#[unsafe(no_mangle)]
pub extern "C" fn sx_sse_create(protocol: u8) -> u64 {
    catch_unwind(|| {
        let mut registry = registry()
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
        registry.entries.insert(
            id,
            Arc::new(Stream {
                cancelled: AtomicBool::new(false),
                state: Mutex::new(State {
                    protocol,
                    ..State::default()
                }),
            }),
        );
        id
    })
    .unwrap_or(0)
}

#[unsafe(no_mangle)]
pub extern "C" fn sx_sse_cancel(id: u64) {
    let _ = catch_unwind(|| {
        if let Some(stream) = stream(id) {
            // Never wait for the parser's state mutex when cancellation races with feed.
            stream.cancelled.store(true, Ordering::Release);
        }
    });
}

#[unsafe(no_mangle)]
pub extern "C" fn sx_sse_release(id: u64) {
    let _ = catch_unwind(|| {
        if let Some(stream) = registry()
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .entries
            .remove(&id)
        {
            stream.cancelled.store(true, Ordering::Release);
        }
    });
}

/// Mode 0 consumes socket bytes, mode 1 consumes EOF, and mode 2 resumes a single line whose
/// malformed UTF-8 was decoded by Kotlin with the platform's existing readUtf8 replacement rules.
/// The returned header records exactly how many input bytes were consumed. Unconsumed bytes stay
/// in the caller's current read buffer; there is no accumulating output queue or batching delay.
///
/// # Safety
/// `output` must point to writable aligned SseBuffer storage. A non-empty input must contain
/// `length` readable immutable bytes for the duration of this synchronous call.
/// Release a returned buffer exactly once with `sx_sse_free`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_sse_feed(
    id: u64,
    input: *const u8,
    length: usize,
    mode: u8,
    output: *mut SseBuffer,
) -> i32 {
    if output.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    // SAFETY: storage is writable by the ABI contract.
    unsafe {
        output.write(SseBuffer {
            data: ptr::null_mut(),
            len: 0,
            capacity: 0,
        })
    };
    let bound = if mode == 2 {
        MAX_LINE_BYTES * 3
    } else {
        READ_BYTES
    };
    if mode > 2 || length > bound || (mode == 1 && length != 0) || (length > 0 && input.is_null()) {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let stream = stream(id).ok_or(STATUS_REQUEST_ERROR)?;
        check_cancel(&stream.cancelled)?;
        // SAFETY: non-empty input was checked; an empty slice never dereferences input.
        let bytes = if length == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(input, length) }
        };
        let mut state = stream
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let mut bytes = state.feed(bytes, mode, &stream.cancelled)?;
        check_cancel(&stream.cancelled)?;
        let len = bytes.len();
        let capacity = bytes.capacity();
        let data = bytes.as_mut_ptr();
        std::mem::forget(bytes);
        // SAFETY: the output storage is still valid for this call.
        unsafe {
            output.write(SseBuffer {
                data,
                len,
                capacity,
            })
        };
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

/// Release an SSE response without shrinking its original allocation first.
///
/// # Safety
/// All three values must be the unchanged result of `sx_sse_feed`, released exactly once.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_sse_free(data: *mut u8, len: usize, capacity: usize) {
    if data.is_null() {
        return;
    }
    // SAFETY: these are the original Vec pointer, initialized length and allocation capacity.
    unsafe { drop(Vec::from_raw_parts(data, len, capacity)) };
}

fn check_cancel(cancelled: &AtomicBool) -> Result<(), i32> {
    if cancelled.load(Ordering::Acquire) {
        Err(STATUS_CANCELLED)
    } else {
        Ok(())
    }
}

#[derive(Default)]
struct Frame {
    depth: i32,
    in_string: bool,
    escaped: bool,
}

impl Frame {
    fn feed(&mut self, data: &str, cancelled: &AtomicBool) -> Result<bool, i32> {
        for (index, byte) in data.bytes().enumerate() {
            if index % 1024 == 0 {
                check_cancel(cancelled)?;
            }
            if self.escaped {
                self.escaped = false;
            } else if byte == b'\\' && self.in_string {
                self.escaped = true;
            } else if byte == b'"' {
                self.in_string = !self.in_string;
            } else if !self.in_string {
                match byte {
                    b'{' | b'[' => self.depth += 1,
                    b'}' | b']' => self.depth -= 1,
                    _ => {}
                }
            }
        }
        Ok(self.depth == 0 && !self.in_string)
    }
}

#[derive(Default)]
struct State {
    protocol: u8,
    line: Vec<u8>,
    pending: String,
    pending_units: usize,
    frame: Frame,
    stopped: u32,
    normalizing: bool,
    normalization_at_eof: bool,
}

struct Event {
    kind: u32,
    body: Vec<u8>,
}

impl State {
    fn feed(&mut self, bytes: &[u8], mode: u8, cancelled: &AtomicBool) -> Result<Vec<u8>, i32> {
        if self.stopped != 0 {
            return Ok(response(0, self.stopped, None));
        }
        if self.normalizing {
            if mode != 2 {
                return Err(STATUS_REQUEST_ERROR);
            }
            let line = str::from_utf8(bytes).map_err(|_| STATUS_REQUEST_ERROR)?;
            self.normalizing = false;
            let mut event = self.accept_line(line, cancelled)?;
            if self.normalization_at_eof && self.stopped == 0 {
                self.stopped = FLAG_EOF;
                if event.is_none() {
                    event = self.flush(cancelled)?;
                }
            }
            self.normalization_at_eof = false;
            return Ok(response(bytes.len(), self.stopped, event));
        }
        if mode == 2 {
            return Err(STATUS_REQUEST_ERROR);
        }
        if mode == 1 {
            let mut event = if self.line.is_empty() {
                None
            } else {
                self.accept_bytes(false, cancelled)?
            };
            if self.normalizing {
                self.normalization_at_eof = true;
            } else if self.stopped == 0 {
                self.stopped = FLAG_EOF;
                if event.is_none() {
                    event = self.flush(cancelled)?;
                }
            }
            return Ok(response(0, self.stopped, event));
        }
        let mut consumed = 0;
        while consumed < bytes.len() {
            check_cancel(cancelled)?;
            let remaining = &bytes[consumed..];
            let end = memchr(b'\n', remaining).unwrap_or(remaining.len());
            let room = MAX_LINE_BYTES - self.line.len();
            if end > room {
                return Ok(response(consumed + room + 1, 0, Some(self.error(1))));
            }
            let prefix = &remaining[..end];
            if end == remaining.len() {
                self.line.extend_from_slice(prefix);
                break;
            }
            consumed += end + 1;
            let event = if self.line.is_empty() {
                self.accept_line_bytes(prefix, true, cancelled)?
            } else {
                self.line.extend_from_slice(prefix);
                self.accept_bytes(true, cancelled)?
            };
            if event.is_some() || self.stopped != 0 {
                return Ok(response(consumed, self.stopped, event));
            }
        }
        Ok(response(bytes.len(), 0, None))
    }

    fn accept_bytes(
        &mut self,
        terminated: bool,
        cancelled: &AtomicBool,
    ) -> Result<Option<Event>, i32> {
        let mut bytes = std::mem::take(&mut self.line);
        let event = self.accept_line_bytes(&bytes, terminated, cancelled);
        if !self.normalizing {
            bytes.clear();
            self.line = bytes;
        }
        event
    }

    fn accept_line_bytes(
        &mut self,
        bytes: &[u8],
        terminated: bool,
        cancelled: &AtomicBool,
    ) -> Result<Option<Event>, i32> {
        let bytes = if terminated {
            bytes.strip_suffix(b"\r").unwrap_or(bytes)
        } else {
            bytes
        };
        // Non-data fields are ignored by the existing reader even when they contain invalid UTF-8.
        if !bytes.is_empty() && !bytes.starts_with(b"data:") {
            return Ok(None);
        }
        match str::from_utf8(bytes) {
            Ok(line) => self.accept_line(line, cancelled),
            Err(_) => {
                self.normalizing = true;
                let mut body = response_buffer(bytes.len());
                body.extend_from_slice(bytes);
                Ok(Some(Event {
                    kind: KIND_NORMALIZE_LINE,
                    body,
                }))
            }
        }
    }

    fn accept_line(&mut self, line: &str, cancelled: &AtomicBool) -> Result<Option<Event>, i32> {
        if line.is_empty() {
            return self.flush(cancelled);
        }
        let Some(data) = line.strip_prefix("data:") else {
            return Ok(None);
        };
        let data = data.strip_prefix(' ').unwrap_or(data);
        if data.is_empty() {
            return Ok(None);
        }
        let units = data.encode_utf16().count();
        if self.pending_units + units + usize::from(!self.pending.is_empty()) > MAX_FRAME_UNITS {
            return Ok(Some(self.error(2)));
        }
        if data.trim_matches(kotlin_whitespace) == "[DONE]" {
            self.stopped = FLAG_DONE;
            return self.flush(cancelled);
        }
        if self.pending.is_empty() {
            // Deliver complete single-line objects immediately, without waiting for a blank line.
            if let Some(event) = decode_event(data, cancelled, self.protocol)? {
                return Ok(Some(event));
            }
        }
        if !self.pending.is_empty() {
            self.pending.push('\n');
            self.pending_units += 1;
        }
        self.pending.push_str(data);
        self.pending_units += units;
        if self.frame.feed(data, cancelled)? {
            self.flush(cancelled)
        } else {
            Ok(None)
        }
    }

    fn flush(&mut self, cancelled: &AtomicBool) -> Result<Option<Event>, i32> {
        if self.pending.is_empty() {
            return Ok(None);
        }
        let payload = std::mem::take(&mut self.pending);
        let units = self.pending_units;
        self.pending_units = 0;
        self.frame = Frame::default();
        if let Some(event) = decode_event(&payload, cancelled, self.protocol)? {
            Ok(Some(event))
        } else {
            let mut body = response_buffer(4 + units * 2);
            put_string(&mut body, &payload, units);
            Ok(Some(Event {
                kind: KIND_COMPATIBILITY,
                body,
            }))
        }
    }

    fn error(&mut self, code: u32) -> Event {
        // Error is terminal for this attempt. The caller receives previously returned events first.
        self.line.clear();
        self.pending.clear();
        self.pending_units = 0;
        self.frame = Frame::default();
        let mut body = response_buffer(4);
        body.extend_from_slice(&code.to_le_bytes());
        Event {
            kind: KIND_ERROR,
            body,
        }
    }
}

fn kotlin_whitespace(ch: char) -> bool {
    matches!(ch, '\u{0009}'..='\u{000d}' | '\u{001c}'..='\u{0020}' | '\u{00a0}' |
        '\u{1680}' | '\u{2000}'..='\u{200a}' | '\u{2028}' | '\u{2029}' | '\u{202f}' |
        '\u{205f}' | '\u{3000}')
}

fn response_buffer(body_bytes: usize) -> Vec<u8> {
    let mut output = Vec::with_capacity(HEADER_BYTES + body_bytes);
    output.resize(HEADER_BYTES, 0);
    output
}

fn response(consumed: usize, flags: u32, event: Option<Event>) -> Vec<u8> {
    let (kind, mut body) = match event {
        Some(Event { kind, body }) => (kind, body),
        None => (KIND_NONE, Vec::with_capacity(HEADER_BYTES)),
    };
    let body_bytes = if body.is_empty() {
        0
    } else {
        body.len() - HEADER_BYTES
    };
    let header = [MAGIC, consumed as u32, flags, kind, body_bytes as u32];
    if body.is_empty() {
        for value in header {
            body.extend_from_slice(&value.to_le_bytes());
        }
    } else {
        for (index, value) in header.into_iter().enumerate() {
            body[index * 4..index * 4 + 4].copy_from_slice(&value.to_le_bytes());
        }
    }
    body
}

#[inline]
fn utf16_len(text: &str) -> usize {
    if text.is_ascii() {
        text.len()
    } else {
        text.encode_utf16().count()
    }
}

#[inline]
fn push_ascii_as_utf16_le(output: &mut Vec<u8>, bytes: &[u8]) {
    let start = output.len();
    output.resize(start + bytes.len() * 2, 0);
    for (dst, &b) in output[start..].chunks_exact_mut(2).zip(bytes) {
        dst[0] = b;
    }
}

fn put_string(output: &mut Vec<u8>, text: &str, units: usize) {
    output.extend_from_slice(&(units as u32).to_le_bytes());
    if text.is_ascii() {
        push_ascii_as_utf16_le(output, text.as_bytes());
        return;
    }
    output.reserve(units * 2);
    let mut buf = [0u8; 64];
    let mut buf_len = 0usize;
    for unit in text.encode_utf16() {
        let le = unit.to_le_bytes();
        buf[buf_len] = le[0];
        buf[buf_len + 1] = le[1];
        buf_len += 2;
        if buf_len == buf.len() {
            output.extend_from_slice(&buf);
            buf_len = 0;
        }
    }
    if buf_len > 0 {
        output.extend_from_slice(&buf[..buf_len]);
    }
}

/// serde's arbitrary_precision still normalizes -0 and exponent spelling. Preserve original
/// number tokens alongside the ordered Value tree. Duplicate keys or reserved serde keys use the
/// per-frame Kotlin compatibility parser, since they can change Value traversal/token alignment.
fn number_tokens<'a>(
    payload: &'a str,
    cancelled: &AtomicBool,
) -> Result<Option<Vec<&'a str>>, i32> {
    const SMALL_OBJECT_KEYS: usize = 16;

    struct Context<'a> {
        key_start: usize,
        expecting_key: bool,
        overflow: Option<HashSet<Cow<'a, str>>>,
    }

    let bytes = payload.as_bytes();
    let mut contexts: Vec<Context<'a>> = Vec::with_capacity(8);
    let mut keys_arena: Vec<Cow<'a, str>> = Vec::with_capacity(16);
    let mut numbers = Vec::new();
    let mut nodes = 0usize;
    let mut index = 0usize;
    let mut next_cancel_at = 0usize;

    while index < bytes.len() {
        if index >= next_cancel_at {
            check_cancel(cancelled)?;
            next_cancel_at = index + 1024;
        }
        match bytes[index] {
            b'{' | b'[' => {
                let object = bytes[index] == b'{';
                if contexts.len() >= MAX_DEPTH {
                    return Ok(None);
                }
                contexts.push(Context {
                    key_start: if object { keys_arena.len() } else { usize::MAX },
                    expecting_key: object,
                    overflow: None,
                });
                nodes += 1;
                index += 1;
            }
            b'}' | b']' => {
                if let Some(ctx) = contexts.pop()
                    && ctx.key_start != usize::MAX
                {
                    keys_arena.truncate(ctx.key_start);
                }
                index += 1;
            }
            b',' => {
                if let Some(context) = contexts.last_mut() {
                    context.expecting_key = context.key_start != usize::MAX;
                }
                index += 1;
            }
            b':' => {
                if let Some(context) = contexts.last_mut() {
                    context.expecting_key = false;
                }
                index += 1;
            }
            b'"' => {
                let start = index;
                let mut has_escape = false;
                index += 1;
                let closed = loop {
                    if index >= next_cancel_at {
                        check_cancel(cancelled)?;
                        next_cancel_at = index + 1024;
                    }
                    let Some(rel) = memchr::memchr2(b'"', b'\\', &bytes[index..]) else {
                        index = bytes.len();
                        break false;
                    };
                    index += rel;
                    if bytes[index] == b'"' {
                        index += 1;
                        break true;
                    }
                    has_escape = true;
                    index += 1;
                    if index >= bytes.len() {
                        break false;
                    }
                    index += 1;
                };
                if !closed {
                    return Ok(None);
                }
                if let Some(context) = contexts.last_mut().filter(|context| context.expecting_key) {
                    let key = if has_escape {
                        let Ok(key) = serde_json::from_str::<String>(&payload[start..index]) else {
                            return Ok(None);
                        };
                        Cow::Owned(key)
                    } else {
                        Cow::Borrowed(&payload[start + 1..index - 1])
                    };
                    if key.starts_with("$serde_json::private::") {
                        return Ok(None);
                    }
                    if let Some(set) = context.overflow.as_mut() {
                        if !set.insert(key) {
                            return Ok(None);
                        }
                    } else {
                        let slice = &keys_arena[context.key_start..];
                        if slice.iter().any(|existing| existing == &key) {
                            return Ok(None);
                        }
                        if slice.len() >= SMALL_OBJECT_KEYS {
                            let mut set = HashSet::with_capacity(SMALL_OBJECT_KEYS * 2);
                            for existing in keys_arena.drain(context.key_start..) {
                                set.insert(existing);
                            }
                            set.insert(key);
                            context.overflow = Some(set);
                        } else {
                            keys_arena.push(key);
                        }
                    }
                }
                nodes += 1;
            }
            b'-' | b'0'..=b'9' => {
                let start = index;
                index += 1;
                while index < bytes.len()
                    && matches!(bytes[index], b'0'..=b'9' | b'e' | b'E' | b'+' | b'-' | b'.')
                {
                    if index >= next_cancel_at {
                        check_cancel(cancelled)?;
                        next_cancel_at = index + 1024;
                    }
                    index += 1;
                }
                numbers.push(&payload[start..index]);
                nodes += 1;
            }
            b't' | b'f' | b'n' => {
                nodes += 1;
                while index < bytes.len() && bytes[index].is_ascii_alphabetic() {
                    index += 1;
                }
            }
            _ => {
                index += 1;
            }
        }
        if nodes > MAX_NODES {
            return Ok(None);
        }
    }
    Ok(Some(numbers))
}

fn compact_delta(chunk: &Value, protocol: u8) -> Option<(&str, &str)> {
    // Preserve the Kotlin error path even for an explicit JSON null.
    if chunk.get("error").is_some() {
        return None;
    }
    match protocol {
        1 => {
            if chunk.get("usage").is_some()
                || chunk.get("reasoning_content").is_some()
                || chunk.get("reasoning").is_some()
            {
                return None;
            }
            let choice = chunk.get("choices")?.as_array()?.first()?.as_object()?;
            if choice
                .get("finish_reason")
                .is_some_and(|value| !value.is_null())
                || ["message", "reasoning_content", "reasoning"]
                    .iter()
                    .any(|key| choice.contains_key(*key))
            {
                return None;
            }
            let delta = choice.get("delta")?.as_object()?;
            if delta.contains_key("tool_calls") {
                return None;
            }
            let string = |key| match delta.get(key) {
                None | Some(Value::Null) => Some(""),
                Some(value) => value.as_str(),
            };
            let content = string("content")?;
            let primary = string("reasoning_content")?;
            let secondary = string("reasoning")?;
            Some((
                content,
                if primary.trim_matches(kotlin_whitespace).is_empty() {
                    secondary
                } else {
                    primary
                },
            ))
        }
        2 if chunk.get("type")?.as_str()? == "content_block_delta" => {
            let delta = chunk.get("delta")?;
            match delta.get("type")?.as_str()? {
                "text_delta" => Some((delta.get("text")?.as_str()?, "")),
                "thinking_delta" => Some(("", delta.get("thinking")?.as_str()?)),
                _ => None,
            }
        }
        3 => match chunk.get("type")?.as_str()? {
            "response.output_text.delta" => Some((chunk.get("delta")?.as_str()?, "")),
            "response.reasoning_summary_text.delta" | "response.reasoning_text.delta" => {
                Some(("", chunk.get("delta")?.as_str()?))
            }
            _ => None,
        },
        _ => None,
    }
}

struct TurnCallDelta<'a> {
    mode: u32,
    index: i32,
    item_id: Option<Cow<'a, str>>,
    id: Option<Cow<'a, str>>,
    name: Option<Cow<'a, str>>,
    arguments: Option<Cow<'a, str>>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct TurnUsage {
    prompt: i32,
    completion: i32,
    reasoning: i32,
    cached: i32,
}

impl TurnUsage {
    fn non_zero(prompt: i32, completion: i32, reasoning: i32, cached: i32) -> Option<Self> {
        if prompt == 0 && completion == 0 && reasoning == 0 && cached == 0 {
            None
        } else {
            Some(Self {
                prompt,
                completion,
                reasoning,
                cached,
            })
        }
    }
}

struct TurnEvent<'a> {
    text: Option<Cow<'a, str>>,
    reasoning: Option<Cow<'a, str>>,
    stop_if_null: bool,
    finish_reason: Option<Cow<'a, str>>,
    finish_by_tools: bool,
    usage: Option<TurnUsage>,
    merge_usage: bool,
    calls: Vec<TurnCallDelta<'a>>,
}

const TURN_FLAG_STOP_IF_NULL: u32 = 1 << 0;
const TURN_FLAG_FINISH_REASON: u32 = 1 << 1;
const TURN_FLAG_FINISH_BY_TOOLS: u32 = 1 << 2;
const TURN_FLAG_USAGE: u32 = 1 << 3;
const TURN_FLAG_MERGE_USAGE: u32 = 1 << 4;

fn to_finish_reason<'a>(raw: Cow<'a, str>) -> Cow<'a, str> {
    match raw.as_ref() {
        "max_tokens" | "max_output_tokens" => Cow::Borrowed("length"),
        "end_turn" => Cow::Borrowed("stop"),
        "tool_use" => Cow::Borrowed("tool_calls"),
        _ => raw,
    }
}

fn opt_string_field<'a>(value: Option<&'a Value>) -> Option<Option<&'a str>> {
    match value {
        None | Some(Value::Null) => Some(None),
        Some(Value::String(s)) => Some(Some(s.as_str())),
        _ => None,
    }
}

fn opt_usage_int_value(value: Option<&Value>) -> Option<Option<i32>> {
    match value {
        None | Some(Value::Null) => Some(None),
        Some(Value::Number(num)) => num
            .as_i64()
            .and_then(|v| i32::try_from(v).ok())
            .map(Some),
        _ => None,
    }
}

fn nested_usage_int_value(
    map: &serde_json::Map<String, Value>,
    parent: &str,
    child: &str,
) -> Option<Option<i32>> {
    match map.get(parent) {
        None | Some(Value::Null) => Some(None),
        Some(Value::Object(inner)) => opt_usage_int_value(inner.get(child)),
        _ => Some(None),
    }
}

fn parse_usage_value(value: Option<&Value>) -> Option<Option<TurnUsage>> {
    match value {
        None | Some(Value::Null) => Some(None),
        Some(Value::Object(map)) => {
            let prompt = opt_usage_int_value(map.get("prompt_tokens"))?
                .or(opt_usage_int_value(map.get("input_tokens"))?)
                .unwrap_or(0);
            let completion = opt_usage_int_value(map.get("completion_tokens"))?
                .or(opt_usage_int_value(map.get("output_tokens"))?)
                .unwrap_or(0);
            let reasoning = nested_usage_int_value(map, "completion_tokens_details", "reasoning_tokens")?
                .or(opt_usage_int_value(map.get("completion_thinking_tokens"))?)
                .or(opt_usage_int_value(map.get("reasoning_tokens"))?)
                .or(opt_usage_int_value(map.get("thinking_tokens"))?)
                .or(nested_usage_int_value(map, "output_tokens_details", "thinking_tokens")?)
                .unwrap_or(0);
            let cached = nested_usage_int_value(map, "prompt_tokens_details", "cached_tokens")?
                .or(opt_usage_int_value(map.get("prompt_cache_hit_tokens"))?)
                .or(opt_usage_int_value(map.get("cache_read_input_tokens"))?)
                .or(opt_usage_int_value(map.get("cached_tokens"))?)
                .unwrap_or(0);
            Some(TurnUsage::non_zero(prompt, completion, reasoning, cached))
        }
        _ => None,
    }
}

fn opt_int_or_zero(value: Option<&Value>) -> Option<i32> {
    match value {
        None | Some(Value::Null) => Some(0),
        Some(Value::Number(num)) => {
            if let Some(int) = num.as_i64() {
                Some(i32::try_from(int).unwrap_or(0))
            } else {
                Some(0)
            }
        }
        Some(Value::String(s)) => Some(s.parse::<i32>().unwrap_or(0)),
        Some(Value::Bool(_)) => Some(0),
        Some(Value::Array(_)) | Some(Value::Object(_)) => None,
    }
}

fn compact_turn_event(chunk: &Value, protocol: u8) -> Option<TurnEvent<'_>> {
    if chunk.get("error").is_some() {
        return None;
    }
    match protocol {
        1 => {
            if chunk.get("reasoning_content").is_some() || chunk.get("reasoning").is_some() {
                return None;
            }
            let usage = parse_usage_value(chunk.get("usage"))?;
            let choices = match chunk.get("choices") {
                None | Some(Value::Null) => None,
                Some(Value::Array(arr)) => Some(arr),
                _ => return None,
            };
            let Some(choice) = choices.and_then(|arr| arr.first()).and_then(Value::as_object) else {
                return usage.map(|u| TurnEvent {
                    text: None,
                    reasoning: None,
                    stop_if_null: false,
                    finish_reason: None,
                    finish_by_tools: false,
                    usage: Some(u),
                    merge_usage: false,
                    calls: Vec::new(),
                });
            };
            if ["message", "reasoning_content", "reasoning"]
                .iter()
                .any(|key| choice.contains_key(*key))
            {
                return None;
            }
            let finish_reason = opt_string_field(choice.get("finish_reason"))?.map(Cow::Borrowed);
            let delta = match choice.get("delta") {
                None | Some(Value::Null) => None,
                Some(Value::Object(obj)) => Some(obj),
                _ => return None,
            };
            let (text, reasoning, calls, saw_empty_calls) = if let Some(delta) = delta {
                let text = opt_string_field(delta.get("content"))?.map(Cow::Borrowed);
                let primary = opt_string_field(delta.get("reasoning_content"))?;
                let secondary = opt_string_field(delta.get("reasoning"))?;
                let reasoning = match primary {
                    Some(p) if !p.trim_matches(kotlin_whitespace).is_empty() => Some(Cow::Borrowed(p)),
                    _ => secondary.map(Cow::Borrowed),
                };
                let mut calls = Vec::new();
                let mut saw_empty_calls = false;
                if let Some(raw_calls_val) = delta.get("tool_calls") {
                    match raw_calls_val {
                        Value::Null => {}
                        Value::Array(raw_calls) => {
                            if raw_calls.is_empty() {
                                saw_empty_calls = true;
                            } else {
                                calls.reserve(raw_calls.len());
                                for element in raw_calls {
                                    let Some(item) = element.as_object() else {
                                        continue;
                                    };
                                    let Some(function) = item.get("function").and_then(Value::as_object) else {
                                        continue;
                                    };
                                    let index = opt_int_or_zero(item.get("index"))?;
                                    let id = opt_string_field(item.get("id"))?.map(Cow::Borrowed);
                                    let name = opt_string_field(function.get("name"))?.map(Cow::Borrowed);
                                    let arguments = opt_string_field(function.get("arguments"))?.map(Cow::Borrowed);
                                    calls.push(TurnCallDelta {
                                        mode: 0,
                                        index,
                                        item_id: None,
                                        id,
                                        name,
                                        arguments,
                                    });
                                }
                            }
                        }
                        _ => return None,
                    }
                }
                (text, reasoning, calls, saw_empty_calls)
            } else {
                (None, None, Vec::new(), false)
            };
            if saw_empty_calls && finish_reason.is_none() && usage.is_none() {
                return None;
            }
            if calls.is_empty() && finish_reason.is_none() && usage.is_none() {
                return None;
            }
            Some(TurnEvent {
                text,
                reasoning,
                stop_if_null: false,
                finish_reason,
                finish_by_tools: false,
                usage,
                merge_usage: false,
                calls,
            })
        }
        2 => match chunk.get("type")?.as_str()? {
            "content_block_delta" => {
                let delta = chunk.get("delta")?.as_object()?;
                if delta.get("type")?.as_str()? != "input_json_delta" {
                    return None;
                }
                let index = opt_int_or_zero(chunk.get("index"))?;
                let arguments = opt_string_field(delta.get("partial_json"))?.map(Cow::Borrowed);
                Some(TurnEvent {
                    text: None,
                    reasoning: None,
                    stop_if_null: false,
                    finish_reason: None,
                    finish_by_tools: false,
                    usage: None,
                    merge_usage: false,
                    calls: vec![TurnCallDelta {
                        mode: 0,
                        index,
                        item_id: None,
                        id: None,
                        name: None,
                        arguments,
                    }],
                })
            }
            "content_block_start" => {
                let block = chunk.get("content_block")?.as_object()?;
                if block.get("type")?.as_str()? != "tool_use" {
                    return None;
                }
                match block.get("input") {
                    None | Some(Value::Null) => {}
                    Some(Value::Object(map)) if map.is_empty() => {}
                    _ => return None,
                }
                let text = opt_string_field(block.get("text"))?.map(Cow::Borrowed);
                let index = opt_int_or_zero(chunk.get("index"))?;
                let id = opt_string_field(block.get("id"))?.map(Cow::Borrowed);
                let name = opt_string_field(block.get("name"))?.map(Cow::Borrowed);
                Some(TurnEvent {
                    text,
                    reasoning: None,
                    stop_if_null: false,
                    finish_reason: None,
                    finish_by_tools: false,
                    usage: None,
                    merge_usage: false,
                    calls: vec![TurnCallDelta {
                        mode: 0,
                        index,
                        item_id: None,
                        id,
                        name,
                        arguments: None,
                    }],
                })
            }
            "message_start" => {
                let usage = match chunk.get("message") {
                    None | Some(Value::Null) => None,
                    Some(Value::Object(msg)) => parse_usage_value(msg.get("usage"))?,
                    _ => return None,
                };
                Some(TurnEvent {
                    text: None,
                    reasoning: None,
                    stop_if_null: false,
                    finish_reason: None,
                    finish_by_tools: false,
                    usage,
                    merge_usage: false,
                    calls: Vec::new(),
                })
            }
            "message_delta" => {
                let finish_reason = match chunk.get("delta") {
                    None | Some(Value::Null) => None,
                    Some(Value::Object(delta)) => {
                        opt_string_field(delta.get("stop_reason"))?
                            .map(|s| to_finish_reason(Cow::Borrowed(s)))
                    }
                    _ => return None,
                };
                let usage = parse_usage_value(chunk.get("usage"))?;
                Some(TurnEvent {
                    text: None,
                    reasoning: None,
                    stop_if_null: false,
                    finish_reason,
                    finish_by_tools: false,
                    usage,
                    merge_usage: true,
                    calls: Vec::new(),
                })
            }
            "message_stop" => Some(TurnEvent {
                text: None,
                reasoning: None,
                stop_if_null: true,
                finish_reason: None,
                finish_by_tools: false,
                usage: None,
                merge_usage: false,
                calls: Vec::new(),
            }),
            _ => None,
        },
        3 => match chunk.get("type")?.as_str()? {
            "response.output_item.added" => {
                let item = chunk.get("item")?.as_object()?;
                if item.get("type")?.as_str()? != "function_call" {
                    return None;
                }
                let raw_id = opt_string_field(item.get("id"))?;
                let raw_call_id = opt_string_field(item.get("call_id"))?;
                let item_id = raw_id.or(raw_call_id)?;
                let id = raw_call_id.or(Some(item_id));
                let name = opt_string_field(item.get("name"))?.map(Cow::Borrowed);
                let arguments = opt_string_field(item.get("arguments"))?.map(Cow::Borrowed);
                Some(TurnEvent {
                    text: None,
                    reasoning: None,
                    stop_if_null: false,
                    finish_reason: None,
                    finish_by_tools: false,
                    usage: None,
                    merge_usage: false,
                    calls: vec![TurnCallDelta {
                        mode: 1,
                        index: 0,
                        item_id: Some(Cow::Borrowed(item_id)),
                        id: id.map(Cow::Borrowed),
                        name,
                        arguments,
                    }],
                })
            }
            "response.function_call_arguments.delta" => {
                let item_id = opt_string_field(chunk.get("item_id"))??;
                let arguments = opt_string_field(chunk.get("delta"))?.map(Cow::Borrowed);
                Some(TurnEvent {
                    text: None,
                    reasoning: None,
                    stop_if_null: false,
                    finish_reason: None,
                    finish_by_tools: false,
                    usage: None,
                    merge_usage: false,
                    calls: vec![TurnCallDelta {
                        mode: 2,
                        index: 0,
                        item_id: Some(Cow::Borrowed(item_id)),
                        id: None,
                        name: None,
                        arguments,
                    }],
                })
            }
            "response.completed" | "response.incomplete" => {
                let (usage, incomplete) = match chunk.get("response") {
                    None | Some(Value::Null) => (None, None),
                    Some(Value::Object(resp)) => {
                        let u = parse_usage_value(resp.get("usage"))?;
                        let reason = match resp.get("incomplete_details") {
                            None | Some(Value::Null) => None,
                            Some(Value::Object(details)) => {
                                opt_string_field(details.get("reason"))?
                                    .map(|s| to_finish_reason(Cow::Borrowed(s)))
                            }
                            _ => return None,
                        };
                        (u, reason)
                    }
                    _ => return None,
                };
                let finish_by_tools = incomplete.is_none();
                Some(TurnEvent {
                    text: None,
                    reasoning: None,
                    stop_if_null: false,
                    finish_reason: incomplete,
                    finish_by_tools,
                    usage,
                    merge_usage: false,
                    calls: Vec::new(),
                })
            }
            _ => None,
        },
        _ => None,
    }
}

fn put_opt_string(output: &mut Vec<u8>, value: Option<&str>) {
    match value {
        None => output.extend_from_slice(&OPT_STRING_NONE.to_le_bytes()),
        Some(text) => put_string(output, text, utf16_len(text)),
    }
}

fn encode_turn_event(event: TurnEvent<'_>) -> Option<Vec<u8>> {
    let mut body = response_buffer(64);
    let mut flags_mask = 0u32;
    if event.stop_if_null {
        flags_mask |= TURN_FLAG_STOP_IF_NULL;
    }
    if event.finish_reason.is_some() {
        flags_mask |= TURN_FLAG_FINISH_REASON;
    }
    if event.finish_by_tools {
        flags_mask |= TURN_FLAG_FINISH_BY_TOOLS;
    }
    if event.usage.is_some() {
        flags_mask |= TURN_FLAG_USAGE;
    }
    if event.merge_usage {
        flags_mask |= TURN_FLAG_MERGE_USAGE;
    }
    body.extend_from_slice(&flags_mask.to_le_bytes());
    put_opt_string(&mut body, event.text.as_deref());
    put_opt_string(&mut body, event.reasoning.as_deref());
    if event.calls.len() > 1024 {
        return None;
    }
    body.extend_from_slice(&(event.calls.len() as u32).to_le_bytes());
    for call in event.calls {
        body.extend_from_slice(&call.mode.to_le_bytes());
        body.extend_from_slice(&call.index.to_le_bytes());
        put_opt_string(&mut body, call.item_id.as_deref());
        put_opt_string(&mut body, call.id.as_deref());
        put_opt_string(&mut body, call.name.as_deref());
        put_opt_string(&mut body, call.arguments.as_deref());
        if body.len() > MAX_TREE_BYTES + HEADER_BYTES {
            return None;
        }
    }
    if let Some(ref reason) = event.finish_reason {
        put_opt_string(&mut body, Some(reason.as_ref()));
    }
    if let Some(u) = event.usage {
        body.extend_from_slice(&u.prompt.to_le_bytes());
        body.extend_from_slice(&u.completion.to_le_bytes());
        body.extend_from_slice(&u.reasoning.to_le_bytes());
        body.extend_from_slice(&u.cached.to_le_bytes());
    }
    if body.len() > MAX_TREE_BYTES + HEADER_BYTES {
        return None;
    }
    Some(body)
}

const FAST_MAX_DEPTH: usize = 32;
const FAST_MAX_NODES: usize = 512;
const FAST_MAX_KEYS: usize = 24;

struct FastState<'c> {
    cancelled: &'c AtomicBool,
    nodes: usize,
    depth: usize,
    stop: Option<i32>,
    bailed: bool,
}

impl<'c> FastState<'c> {
    #[inline]
    fn new(cancelled: &'c AtomicBool) -> Self {
        Self {
            cancelled,
            nodes: 0,
            depth: 0,
            stop: None,
            bailed: false,
        }
    }

    #[inline]
    fn node<E: de::Error>(&mut self) -> Result<(), E> {
        if self.nodes & 31 == 0
            && let Err(status) = check_cancel(self.cancelled)
        {
            self.stop = Some(status);
            return Err(de::Error::custom(""));
        }
        self.nodes += 1;
        if self.nodes > FAST_MAX_NODES {
            self.bailed = true;
            return Err(de::Error::custom(""));
        }
        Ok(())
    }

    #[inline]
    fn enter<E: de::Error>(&mut self) -> Result<(), E> {
        if self.depth >= FAST_MAX_DEPTH {
            self.bailed = true;
            return Err(de::Error::custom(""));
        }
        self.depth += 1;
        Ok(())
    }

    #[inline]
    fn leave(&mut self) {
        self.depth -= 1;
    }

    #[inline]
    fn bail<E: de::Error>(&mut self) -> E {
        self.bailed = true;
        de::Error::custom("")
    }
}

struct KeyTracker<'de> {
    keys: [&'de str; FAST_MAX_KEYS],
    len: usize,
}

impl<'de> KeyTracker<'de> {
    #[inline]
    fn new() -> Self {
        Self {
            keys: [""; FAST_MAX_KEYS],
            len: 0,
        }
    }

    #[inline]
    fn insert<E: de::Error>(&mut self, state: &mut FastState<'_>, key: &'de str) -> Result<(), E> {
        if key.starts_with("$serde_json::private::") || self.len >= FAST_MAX_KEYS {
            return Err(state.bail());
        }
        if self.keys[..self.len].contains(&key) {
            return Err(state.bail());
        }
        self.keys[self.len] = key;
        self.len += 1;
        Ok(())
    }
}

struct BorrowedKeySeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for BorrowedKeySeed<'_, '_> {
    type Value = &'de str;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_str(self)
    }
}

impl<'de> Visitor<'de> for BorrowedKeySeed<'_, '_> {
    type Value = &'de str;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("object key")
    }

    #[inline]
    fn visit_borrowed_str<E: de::Error>(self, v: &'de str) -> Result<Self::Value, E> {
        Ok(v)
    }

    fn visit_str<E: de::Error>(self, _: &str) -> Result<Self::Value, E> {
        // Escaped keys defer to the general DOM path so key unescaping stays trivial and exact.
        Err(self.0.bail())
    }
}

struct SkipValueSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for SkipValueSeed<'_, '_> {
    type Value = ();

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for SkipValueSeed<'_, '_> {
    type Value = ();

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("any JSON value")
    }

    #[inline]
    fn visit_bool<E: de::Error>(self, _: bool) -> Result<(), E> {
        self.0.node()
    }
    #[inline]
    fn visit_i64<E: de::Error>(self, _: i64) -> Result<(), E> {
        self.0.node()
    }
    #[inline]
    fn visit_u64<E: de::Error>(self, _: u64) -> Result<(), E> {
        self.0.node()
    }
    #[inline]
    fn visit_i128<E: de::Error>(self, _: i128) -> Result<(), E> {
        self.0.node()
    }
    #[inline]
    fn visit_u128<E: de::Error>(self, _: u128) -> Result<(), E> {
        self.0.node()
    }
    #[inline]
    fn visit_f64<E: de::Error>(self, _: f64) -> Result<(), E> {
        self.0.node()
    }
    #[inline]
    fn visit_unit<E: de::Error>(self) -> Result<(), E> {
        self.0.node()
    }
    #[inline]
    fn visit_borrowed_str<E: de::Error>(self, _: &'de str) -> Result<(), E> {
        self.0.node()
    }
    #[inline]
    fn visit_str<E: de::Error>(self, _: &str) -> Result<(), E> {
        self.0.node()
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<(), A::Error> {
        self.0.node()?;
        self.0.enter()?;
        while seq.next_element_seed(SkipValueSeed(self.0))?.is_some() {}
        self.0.leave();
        Ok(())
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<(), A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let mut seen = KeyTracker::new();
        while let Some(key) = map.next_key_seed(BorrowedKeySeed(self.0))? {
            seen.insert(self.0, key)?;
            map.next_value_seed(SkipValueSeed(self.0))?;
        }
        self.0.leave();
        Ok(())
    }
}

struct CowStrSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for CowStrSeed<'_, '_> {
    type Value = Cow<'de, str>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for CowStrSeed<'_, '_> {
    type Value = Cow<'de, str>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("string")
    }

    #[inline]
    fn visit_borrowed_str<E: de::Error>(self, v: &'de str) -> Result<Self::Value, E> {
        self.0.node()?;
        Ok(Cow::Borrowed(v))
    }

    #[inline]
    fn visit_str<E: de::Error>(self, v: &str) -> Result<Self::Value, E> {
        self.0.node()?;
        Ok(Cow::Owned(v.to_owned()))
    }
}

struct OptStrSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for OptStrSeed<'_, '_> {
    type Value = Option<Cow<'de, str>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for OptStrSeed<'_, '_> {
    type Value = Option<Cow<'de, str>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("null or string")
    }

    #[inline]
    fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
        self.0.node()?;
        Ok(None)
    }

    #[inline]
    fn visit_borrowed_str<E: de::Error>(self, v: &'de str) -> Result<Self::Value, E> {
        self.0.node()?;
        Ok(Some(Cow::Borrowed(v)))
    }

    #[inline]
    fn visit_str<E: de::Error>(self, v: &str) -> Result<Self::Value, E> {
        self.0.node()?;
        Ok(Some(Cow::Owned(v.to_owned())))
    }
}

struct NullOnlySeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for NullOnlySeed<'_, '_> {
    type Value = ();

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for NullOnlySeed<'_, '_> {
    type Value = ();

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("null")
    }

    #[inline]
    fn visit_unit<E: de::Error>(self) -> Result<(), E> {
        self.0.node()
    }
}

#[derive(Default)]
struct OaiDelta<'de> {
    content: Option<Cow<'de, str>>,
    reasoning_content: Option<Cow<'de, str>>,
    reasoning: Option<Cow<'de, str>>,
}

struct OaiDeltaSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for OaiDeltaSeed<'_, '_> {
    type Value = OaiDelta<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for OaiDeltaSeed<'_, '_> {
    type Value = OaiDelta<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("openai delta object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let mut seen = KeyTracker::new();
        let mut delta = OaiDelta::default();
        while let Some(key) = map.next_key_seed(BorrowedKeySeed(self.0))? {
            seen.insert(self.0, key)?;
            match key {
                "tool_calls" => return Err(self.0.bail()),
                "content" => delta.content = map.next_value_seed(OptStrSeed(self.0))?,
                "reasoning_content" => {
                    delta.reasoning_content = map.next_value_seed(OptStrSeed(self.0))?
                }
                "reasoning" => delta.reasoning = map.next_value_seed(OptStrSeed(self.0))?,
                _ => map.next_value_seed(SkipValueSeed(self.0))?,
            }
        }
        self.0.leave();
        Ok(delta)
    }
}

struct OaiChoice0Seed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for OaiChoice0Seed<'_, '_> {
    type Value = OaiDelta<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for OaiChoice0Seed<'_, '_> {
    type Value = OaiDelta<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("openai choice object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let mut seen = KeyTracker::new();
        let mut delta = None;
        while let Some(key) = map.next_key_seed(BorrowedKeySeed(self.0))? {
            seen.insert(self.0, key)?;
            match key {
                "message" | "reasoning_content" | "reasoning" => return Err(self.0.bail()),
                "finish_reason" => map.next_value_seed(NullOnlySeed(self.0))?,
                "delta" => delta = Some(map.next_value_seed(OaiDeltaSeed(self.0))?),
                _ => map.next_value_seed(SkipValueSeed(self.0))?,
            }
        }
        self.0.leave();
        delta.ok_or_else(|| self.0.bail())
    }
}

struct OaiChoicesSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for OaiChoicesSeed<'_, '_> {
    type Value = OaiDelta<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for OaiChoicesSeed<'_, '_> {
    type Value = OaiDelta<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("choices array")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let first = seq
            .next_element_seed(OaiChoice0Seed(self.0))?
            .ok_or_else(|| self.0.bail())?;
        while seq.next_element_seed(SkipValueSeed(self.0))?.is_some() {}
        self.0.leave();
        Ok(first)
    }
}

struct OaiRootSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for OaiRootSeed<'_, '_> {
    type Value = (Cow<'de, str>, Cow<'de, str>);

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for OaiRootSeed<'_, '_> {
    type Value = (Cow<'de, str>, Cow<'de, str>);

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("openai chunk object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let mut seen = KeyTracker::new();
        let mut delta = None;
        while let Some(key) = map.next_key_seed(BorrowedKeySeed(self.0))? {
            seen.insert(self.0, key)?;
            match key {
                "error" | "usage" | "reasoning_content" | "reasoning" => return Err(self.0.bail()),
                "choices" => delta = Some(map.next_value_seed(OaiChoicesSeed(self.0))?),
                _ => map.next_value_seed(SkipValueSeed(self.0))?,
            }
        }
        self.0.leave();
        let d = delta.ok_or_else(|| self.0.bail())?;
        let text = d.content.unwrap_or(Cow::Borrowed(""));
        let primary = d.reasoning_content.unwrap_or(Cow::Borrowed(""));
        let secondary = d.reasoning.unwrap_or(Cow::Borrowed(""));
        let reasoning = if primary.trim_matches(kotlin_whitespace).is_empty() {
            secondary
        } else {
            primary
        };
        Ok((text, reasoning))
    }
}

#[derive(Default)]
struct AnthropicDelta<'de> {
    kind: Option<Cow<'de, str>>,
    text: Option<Cow<'de, str>>,
    thinking: Option<Cow<'de, str>>,
}

struct AnthropicDeltaSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for AnthropicDeltaSeed<'_, '_> {
    type Value = AnthropicDelta<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for AnthropicDeltaSeed<'_, '_> {
    type Value = AnthropicDelta<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("anthropic delta object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let mut seen = KeyTracker::new();
        let mut delta = AnthropicDelta::default();
        while let Some(key) = map.next_key_seed(BorrowedKeySeed(self.0))? {
            seen.insert(self.0, key)?;
            match key {
                "type" => delta.kind = Some(map.next_value_seed(CowStrSeed(self.0))?),
                "text" => {
                    if delta.kind.as_deref().is_none_or(|k| k == "text_delta") {
                        delta.text = Some(map.next_value_seed(CowStrSeed(self.0))?);
                    } else {
                        map.next_value_seed(SkipValueSeed(self.0))?;
                    }
                }
                "thinking" => {
                    if delta.kind.as_deref().is_none_or(|k| k == "thinking_delta") {
                        delta.thinking = Some(map.next_value_seed(CowStrSeed(self.0))?);
                    } else {
                        map.next_value_seed(SkipValueSeed(self.0))?;
                    }
                }
                _ => map.next_value_seed(SkipValueSeed(self.0))?,
            }
        }
        self.0.leave();
        match delta.kind.as_deref() {
            Some("text_delta") if delta.text.is_some() => Ok(delta),
            Some("thinking_delta") if delta.thinking.is_some() => Ok(delta),
            _ => Err(self.0.bail()),
        }
    }
}

struct AnthropicRootSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for AnthropicRootSeed<'_, '_> {
    type Value = (Cow<'de, str>, Cow<'de, str>);

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for AnthropicRootSeed<'_, '_> {
    type Value = (Cow<'de, str>, Cow<'de, str>);

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("anthropic event object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let mut seen = KeyTracker::new();
        let mut kind = None;
        let mut delta = None;
        while let Some(key) = map.next_key_seed(BorrowedKeySeed(self.0))? {
            seen.insert(self.0, key)?;
            match key {
                "error" => return Err(self.0.bail()),
                "type" => {
                    let value = map.next_value_seed(CowStrSeed(self.0))?;
                    if value != "content_block_delta" {
                        return Err(self.0.bail());
                    }
                    kind = Some(value);
                }
                "delta" => delta = Some(map.next_value_seed(AnthropicDeltaSeed(self.0))?),
                _ => map.next_value_seed(SkipValueSeed(self.0))?,
            }
        }
        self.0.leave();
        if kind.is_none() {
            return Err(self.0.bail());
        }
        let d = delta.ok_or_else(|| self.0.bail())?;
        match d.kind.as_deref() {
            Some("text_delta") => Ok((d.text.ok_or_else(|| self.0.bail())?, Cow::Borrowed(""))),
            Some("thinking_delta") => {
                Ok((Cow::Borrowed(""), d.thinking.ok_or_else(|| self.0.bail())?))
            }
            _ => Err(self.0.bail()),
        }
    }
}

struct ResponsesRootSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for ResponsesRootSeed<'_, '_> {
    type Value = (Cow<'de, str>, Cow<'de, str>);

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ResponsesRootSeed<'_, '_> {
    type Value = (Cow<'de, str>, Cow<'de, str>);

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("responses event object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let mut seen = KeyTracker::new();
        let mut kind: Option<Cow<'de, str>> = None;
        let mut delta: Option<Cow<'de, str>> = None;
        while let Some(key) = map.next_key_seed(BorrowedKeySeed(self.0))? {
            seen.insert(self.0, key)?;
            match key {
                "error" => return Err(self.0.bail()),
                "type" => {
                    let value = map.next_value_seed(CowStrSeed(self.0))?;
                    if !matches!(
                        value.as_ref(),
                        "response.output_text.delta"
                            | "response.reasoning_summary_text.delta"
                            | "response.reasoning_text.delta"
                    ) {
                        return Err(self.0.bail());
                    }
                    kind = Some(value);
                }
                "delta" => delta = Some(map.next_value_seed(CowStrSeed(self.0))?),
                _ => map.next_value_seed(SkipValueSeed(self.0))?,
            }
        }
        self.0.leave();
        let delta = delta.ok_or_else(|| self.0.bail())?;
        match kind.as_deref() {
            Some("response.output_text.delta") => Ok((delta, Cow::Borrowed(""))),
            Some("response.reasoning_summary_text.delta" | "response.reasoning_text.delta") => {
                Ok((Cow::Borrowed(""), delta))
            }
            _ => Err(self.0.bail()),
        }
    }
}

fn fast_compact_delta<'a>(
    payload: &'a str,
    cancelled: &AtomicBool,
    protocol: u8,
) -> Result<Option<(Cow<'a, str>, Cow<'a, str>)>, i32> {
    check_cancel(cancelled)?;
    if !matches!(protocol, 1..=3) {
        return Ok(None);
    }
    let mut state = FastState::new(cancelled);
    let mut de = serde_json::Deserializer::from_str(payload);
    let extracted = match protocol {
        1 => OaiRootSeed(&mut state).deserialize(&mut de),
        2 => AnthropicRootSeed(&mut state).deserialize(&mut de),
        3 => ResponsesRootSeed(&mut state).deserialize(&mut de),
        _ => return Ok(None),
    };
    if let Some(status) = state.stop {
        return Err(status);
    }
    match extracted {
        Ok(pair) if de.end().is_ok() => Ok(Some(pair)),
        _ => Ok(None),
    }
}

struct OptIntOrZeroSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for OptIntOrZeroSeed<'_, '_> {
    type Value = i32;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for OptIntOrZeroSeed<'_, '_> {
    type Value = i32;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("int, string, bool, or null")
    }

    #[inline]
    fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
        self.0.node()?;
        Ok(0)
    }
    #[inline]
    fn visit_bool<E: de::Error>(self, _: bool) -> Result<Self::Value, E> {
        self.0.node()?;
        Ok(0)
    }
    #[inline]
    fn visit_i64<E: de::Error>(self, v: i64) -> Result<Self::Value, E> {
        self.0.node()?;
        Ok(i32::try_from(v).unwrap_or(0))
    }
    #[inline]
    fn visit_u64<E: de::Error>(self, v: u64) -> Result<Self::Value, E> {
        self.0.node()?;
        Ok(i32::try_from(v).unwrap_or(0))
    }
    #[inline]
    fn visit_f64<E: de::Error>(self, _: f64) -> Result<Self::Value, E> {
        self.0.node()?;
        Ok(0)
    }
    #[inline]
    fn visit_str<E: de::Error>(self, v: &str) -> Result<Self::Value, E> {
        self.0.node()?;
        Ok(v.parse::<i32>().unwrap_or(0))
    }
}

struct OptUsageIntSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for OptUsageIntSeed<'_, '_> {
    type Value = Option<i32>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for OptUsageIntSeed<'_, '_> {
    type Value = Option<i32>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("integer or null")
    }

    #[inline]
    fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
        self.0.node()?;
        Ok(None)
    }
    #[inline]
    fn visit_i64<E: de::Error>(self, v: i64) -> Result<Self::Value, E> {
        self.0.node()?;
        i32::try_from(v).map(Some).map_err(|_| self.0.bail())
    }
    #[inline]
    fn visit_u64<E: de::Error>(self, v: u64) -> Result<Self::Value, E> {
        self.0.node()?;
        i32::try_from(v).map(Some).map_err(|_| self.0.bail())
    }
}

struct UsageDetailsSeed<'a, 'c> {
    state: &'a mut FastState<'c>,
    target_key: &'static str,
}

impl<'de> DeserializeSeed<'de> for UsageDetailsSeed<'_, '_> {
    type Value = Option<i32>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for UsageDetailsSeed<'_, '_> {
    type Value = Option<i32>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("usage details object or null")
    }

    fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
        self.state.node()?;
        Ok(None)
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        self.state.node()?;
        self.state.enter()?;
        let mut seen = KeyTracker::new();
        let mut out = None;
        while let Some(key) = map.next_key_seed(BorrowedKeySeed(self.state))? {
            seen.insert(self.state, key)?;
            if key == self.target_key {
                out = map.next_value_seed(OptUsageIntSeed(self.state))?;
            } else {
                map.next_value_seed(SkipValueSeed(self.state))?;
            }
        }
        self.state.leave();
        Ok(out)
    }
}

struct OptUsageSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for OptUsageSeed<'_, '_> {
    type Value = Option<TurnUsage>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for OptUsageSeed<'_, '_> {
    type Value = Option<TurnUsage>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("usage object or null")
    }

    fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
        self.0.node()?;
        Ok(None)
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let mut seen = KeyTracker::new();
        let mut prompt_tokens = None;
        let mut input_tokens = None;
        let mut completion_tokens = None;
        let mut output_tokens = None;
        let mut ctd_reasoning = None;
        let mut completion_thinking = None;
        let mut reasoning_tokens = None;
        let mut thinking_tokens = None;
        let mut otd_thinking = None;
        let mut ptd_cached = None;
        let mut cache_hit = None;
        let mut cache_read = None;
        let mut cached_tokens = None;

        while let Some(key) = map.next_key_seed(BorrowedKeySeed(self.0))? {
            seen.insert(self.0, key)?;
            match key {
                "prompt_tokens" => prompt_tokens = map.next_value_seed(OptUsageIntSeed(self.0))?,
                "input_tokens" => input_tokens = map.next_value_seed(OptUsageIntSeed(self.0))?,
                "completion_tokens" => {
                    completion_tokens = map.next_value_seed(OptUsageIntSeed(self.0))?
                }
                "output_tokens" => output_tokens = map.next_value_seed(OptUsageIntSeed(self.0))?,
                "completion_tokens_details" => {
                    ctd_reasoning = map.next_value_seed(UsageDetailsSeed {
                        state: self.0,
                        target_key: "reasoning_tokens",
                    })?
                }
                "completion_thinking_tokens" => {
                    completion_thinking = map.next_value_seed(OptUsageIntSeed(self.0))?
                }
                "reasoning_tokens" => {
                    reasoning_tokens = map.next_value_seed(OptUsageIntSeed(self.0))?
                }
                "thinking_tokens" => {
                    thinking_tokens = map.next_value_seed(OptUsageIntSeed(self.0))?
                }
                "output_tokens_details" => {
                    otd_thinking = map.next_value_seed(UsageDetailsSeed {
                        state: self.0,
                        target_key: "thinking_tokens",
                    })?
                }
                "prompt_tokens_details" => {
                    ptd_cached = map.next_value_seed(UsageDetailsSeed {
                        state: self.0,
                        target_key: "cached_tokens",
                    })?
                }
                "prompt_cache_hit_tokens" => {
                    cache_hit = map.next_value_seed(OptUsageIntSeed(self.0))?
                }
                "cache_read_input_tokens" => {
                    cache_read = map.next_value_seed(OptUsageIntSeed(self.0))?
                }
                "cached_tokens" => cached_tokens = map.next_value_seed(OptUsageIntSeed(self.0))?,
                _ => map.next_value_seed(SkipValueSeed(self.0))?,
            }
        }
        self.0.leave();
        let prompt = prompt_tokens.or(input_tokens).unwrap_or(0);
        let completion = completion_tokens.or(output_tokens).unwrap_or(0);
        let reasoning = ctd_reasoning
            .or(completion_thinking)
            .or(reasoning_tokens)
            .or(thinking_tokens)
            .or(otd_thinking)
            .unwrap_or(0);
        let cached = ptd_cached
            .or(cache_hit)
            .or(cache_read)
            .or(cached_tokens)
            .unwrap_or(0);
        Ok(TurnUsage::non_zero(prompt, completion, reasoning, cached))
    }
}

struct OaiFunctionSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for OaiFunctionSeed<'_, '_> {
    type Value = (Option<Cow<'de, str>>, Option<Cow<'de, str>>);

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for OaiFunctionSeed<'_, '_> {
    type Value = (Option<Cow<'de, str>>, Option<Cow<'de, str>>);

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("tool call function object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let mut seen = KeyTracker::new();
        let mut name = None;
        let mut arguments = None;
        while let Some(key) = map.next_key_seed(BorrowedKeySeed(self.0))? {
            seen.insert(self.0, key)?;
            match key {
                "name" => name = map.next_value_seed(OptStrSeed(self.0))?,
                "arguments" => arguments = map.next_value_seed(OptStrSeed(self.0))?,
                _ => map.next_value_seed(SkipValueSeed(self.0))?,
            }
        }
        self.0.leave();
        Ok((name, arguments))
    }
}

struct OaiToolCallItemSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for OaiToolCallItemSeed<'_, '_> {
    type Value = Option<TurnCallDelta<'de>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for OaiToolCallItemSeed<'_, '_> {
    type Value = Option<TurnCallDelta<'de>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("tool call item")
    }

    fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
        self.0.node()?;
        Ok(None)
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let mut seen = KeyTracker::new();
        let mut index = 0i32;
        let mut id = None;
        let mut func: Option<(Option<Cow<'de, str>>, Option<Cow<'de, str>>)> = None;
        while let Some(key) = map.next_key_seed(BorrowedKeySeed(self.0))? {
            seen.insert(self.0, key)?;
            match key {
                "index" => index = map.next_value_seed(OptIntOrZeroSeed(self.0))?,
                "id" => id = map.next_value_seed(OptStrSeed(self.0))?,
                "function" => func = Some(map.next_value_seed(OaiFunctionSeed(self.0))?),
                _ => map.next_value_seed(SkipValueSeed(self.0))?,
            }
        }
        self.0.leave();
        Ok(func.map(|(name, arguments)| TurnCallDelta {
            mode: 0,
            index,
            item_id: None,
            id,
            name,
            arguments,
        }))
    }
}

struct OaiToolCallsSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for OaiToolCallsSeed<'_, '_> {
    type Value = (Vec<TurnCallDelta<'de>>, bool);

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for OaiToolCallsSeed<'_, '_> {
    type Value = (Vec<TurnCallDelta<'de>>, bool);

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("tool_calls array or null")
    }

    fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
        self.0.node()?;
        Ok((Vec::new(), false))
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let mut calls = Vec::new();
        let mut saw_any = false;
        while let Some(item) = seq.next_element_seed(OaiToolCallItemSeed(self.0))? {
            saw_any = true;
            if let Some(call) = item {
                if calls.len() >= 1024 {
                    return Err(self.0.bail());
                }
                calls.push(call);
            }
        }
        self.0.leave();
        Ok((calls, !saw_any))
    }
}

#[derive(Default)]
struct OaiTurnDelta<'de> {
    content: Option<Cow<'de, str>>,
    reasoning_content: Option<Cow<'de, str>>,
    reasoning: Option<Cow<'de, str>>,
    calls: Vec<TurnCallDelta<'de>>,
    saw_empty_calls: bool,
}

struct OaiTurnDeltaSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for OaiTurnDeltaSeed<'_, '_> {
    type Value = Option<OaiTurnDelta<'de>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for OaiTurnDeltaSeed<'_, '_> {
    type Value = Option<OaiTurnDelta<'de>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("openai delta object or null")
    }

    fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
        self.0.node()?;
        Ok(None)
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let mut seen = KeyTracker::new();
        let mut delta = OaiTurnDelta::default();
        while let Some(key) = map.next_key_seed(BorrowedKeySeed(self.0))? {
            seen.insert(self.0, key)?;
            match key {
                "content" => delta.content = map.next_value_seed(OptStrSeed(self.0))?,
                "reasoning_content" => {
                    delta.reasoning_content = map.next_value_seed(OptStrSeed(self.0))?
                }
                "reasoning" => delta.reasoning = map.next_value_seed(OptStrSeed(self.0))?,
                "tool_calls" => {
                    let (calls, empty) = map.next_value_seed(OaiToolCallsSeed(self.0))?;
                    delta.calls = calls;
                    delta.saw_empty_calls = empty;
                }
                _ => map.next_value_seed(SkipValueSeed(self.0))?,
            }
        }
        self.0.leave();
        Ok(Some(delta))
    }
}

struct OaiTurnChoice<'de> {
    finish_reason: Option<Cow<'de, str>>,
    delta: Option<OaiTurnDelta<'de>>,
}

struct OaiTurnChoice0Seed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for OaiTurnChoice0Seed<'_, '_> {
    type Value = Option<OaiTurnChoice<'de>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for OaiTurnChoice0Seed<'_, '_> {
    type Value = Option<OaiTurnChoice<'de>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("openai choice object")
    }

    fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
        self.0.node()?;
        Ok(None)
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let mut seen = KeyTracker::new();
        let mut finish_reason = None;
        let mut delta = None;
        while let Some(key) = map.next_key_seed(BorrowedKeySeed(self.0))? {
            seen.insert(self.0, key)?;
            match key {
                "message" | "reasoning_content" | "reasoning" => return Err(self.0.bail()),
                "finish_reason" => finish_reason = map.next_value_seed(OptStrSeed(self.0))?,
                "delta" => delta = map.next_value_seed(OaiTurnDeltaSeed(self.0))?,
                _ => map.next_value_seed(SkipValueSeed(self.0))?,
            }
        }
        self.0.leave();
        Ok(Some(OaiTurnChoice {
            finish_reason,
            delta,
        }))
    }
}

struct OaiTurnChoicesSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for OaiTurnChoicesSeed<'_, '_> {
    type Value = Option<OaiTurnChoice<'de>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for OaiTurnChoicesSeed<'_, '_> {
    type Value = Option<OaiTurnChoice<'de>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("choices array or null")
    }

    fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
        self.0.node()?;
        Ok(None)
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let first = match seq.next_element_seed(OaiTurnChoice0Seed(self.0))? {
            Some(choice) => choice,
            None => None,
        };
        while seq.next_element_seed(SkipValueSeed(self.0))?.is_some() {}
        self.0.leave();
        Ok(first)
    }
}

struct OaiTurnRootSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for OaiTurnRootSeed<'_, '_> {
    type Value = TurnEvent<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for OaiTurnRootSeed<'_, '_> {
    type Value = TurnEvent<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("openai turn chunk object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let mut seen = KeyTracker::new();
        let mut usage = None;
        let mut choice = None;
        while let Some(key) = map.next_key_seed(BorrowedKeySeed(self.0))? {
            seen.insert(self.0, key)?;
            match key {
                "error" | "reasoning_content" | "reasoning" => return Err(self.0.bail()),
                "usage" => usage = map.next_value_seed(OptUsageSeed(self.0))?,
                "choices" => choice = map.next_value_seed(OaiTurnChoicesSeed(self.0))?,
                _ => map.next_value_seed(SkipValueSeed(self.0))?,
            }
        }
        self.0.leave();
        let Some(choice) = choice else {
            return match usage {
                Some(u) => Ok(TurnEvent {
                    text: None,
                    reasoning: None,
                    stop_if_null: false,
                    finish_reason: None,
                    finish_by_tools: false,
                    usage: Some(u),
                    merge_usage: false,
                    calls: Vec::new(),
                }),
                None => Err(self.0.bail()),
            };
        };
        let (text, reasoning, calls, saw_empty_calls) = if let Some(d) = choice.delta {
            let reasoning = match d.reasoning_content {
                Some(ref p) if !p.trim_matches(kotlin_whitespace).is_empty() => d.reasoning_content,
                _ => d.reasoning,
            };
            (d.content, reasoning, d.calls, d.saw_empty_calls)
        } else {
            (None, None, Vec::new(), false)
        };
        if saw_empty_calls && choice.finish_reason.is_none() && usage.is_none() {
            return Err(self.0.bail());
        }
        if calls.is_empty() && choice.finish_reason.is_none() && usage.is_none() {
            return Err(self.0.bail());
        }
        Ok(TurnEvent {
            text,
            reasoning,
            stop_if_null: false,
            finish_reason: choice.finish_reason,
            finish_by_tools: false,
            usage,
            merge_usage: false,
            calls,
        })
    }
}

struct EmptyObjOrNullSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for EmptyObjOrNullSeed<'_, '_> {
    type Value = bool;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for EmptyObjOrNullSeed<'_, '_> {
    type Value = bool;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("null or empty object")
    }

    fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
        self.0.node()?;
        Ok(true)
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let empty = map.next_key_seed(BorrowedKeySeed(self.0))?.is_none();
        self.0.leave();
        if empty {
            Ok(true)
        } else {
            Err(self.0.bail())
        }
    }
}

#[derive(Default)]
struct AnthTurnDelta<'de> {
    kind: Option<Cow<'de, str>>,
    partial_json: Option<Cow<'de, str>>,
    stop_reason: Option<Cow<'de, str>>,
}

struct AnthTurnDeltaSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for AnthTurnDeltaSeed<'_, '_> {
    type Value = Option<AnthTurnDelta<'de>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for AnthTurnDeltaSeed<'_, '_> {
    type Value = Option<AnthTurnDelta<'de>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("anthropic delta object or null")
    }

    fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
        self.0.node()?;
        Ok(None)
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let mut seen = KeyTracker::new();
        let mut d = AnthTurnDelta::default();
        while let Some(key) = map.next_key_seed(BorrowedKeySeed(self.0))? {
            seen.insert(self.0, key)?;
            match key {
                "type" => d.kind = map.next_value_seed(OptStrSeed(self.0))?,
                "partial_json" => d.partial_json = map.next_value_seed(OptStrSeed(self.0))?,
                "stop_reason" => d.stop_reason = map.next_value_seed(OptStrSeed(self.0))?,
                _ => map.next_value_seed(SkipValueSeed(self.0))?,
            }
        }
        self.0.leave();
        Ok(Some(d))
    }
}

#[derive(Default)]
struct AnthContentBlock<'de> {
    kind: Option<Cow<'de, str>>,
    id: Option<Cow<'de, str>>,
    name: Option<Cow<'de, str>>,
    text: Option<Cow<'de, str>>,
}

struct AnthContentBlockSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for AnthContentBlockSeed<'_, '_> {
    type Value = AnthContentBlock<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for AnthContentBlockSeed<'_, '_> {
    type Value = AnthContentBlock<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("anthropic content_block object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let mut seen = KeyTracker::new();
        let mut block = AnthContentBlock::default();
        while let Some(key) = map.next_key_seed(BorrowedKeySeed(self.0))? {
            seen.insert(self.0, key)?;
            match key {
                "type" => block.kind = map.next_value_seed(OptStrSeed(self.0))?,
                "id" => block.id = map.next_value_seed(OptStrSeed(self.0))?,
                "name" => block.name = map.next_value_seed(OptStrSeed(self.0))?,
                "text" => block.text = map.next_value_seed(OptStrSeed(self.0))?,
                "input" => {
                    let _ = map.next_value_seed(EmptyObjOrNullSeed(self.0))?;
                }
                _ => map.next_value_seed(SkipValueSeed(self.0))?,
            }
        }
        self.0.leave();
        Ok(block)
    }
}

struct AnthMessageUsageSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for AnthMessageUsageSeed<'_, '_> {
    type Value = Option<TurnUsage>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for AnthMessageUsageSeed<'_, '_> {
    type Value = Option<TurnUsage>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("anthropic message object or null")
    }

    fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
        self.0.node()?;
        Ok(None)
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let mut seen = KeyTracker::new();
        let mut usage = None;
        while let Some(key) = map.next_key_seed(BorrowedKeySeed(self.0))? {
            seen.insert(self.0, key)?;
            if key == "usage" {
                usage = map.next_value_seed(OptUsageSeed(self.0))?;
            } else {
                map.next_value_seed(SkipValueSeed(self.0))?;
            }
        }
        self.0.leave();
        Ok(usage)
    }
}

struct AnthropicTurnRootSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for AnthropicTurnRootSeed<'_, '_> {
    type Value = TurnEvent<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for AnthropicTurnRootSeed<'_, '_> {
    type Value = TurnEvent<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("anthropic turn event object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let mut seen = KeyTracker::new();
        let mut kind: Option<Cow<'de, str>> = None;
        let mut index = 0i32;
        let mut delta: Option<AnthTurnDelta<'de>> = None;
        let mut content_block: Option<AnthContentBlock<'de>> = None;
        let mut message_usage: Option<TurnUsage> = None;
        let mut top_usage: Option<TurnUsage> = None;
        while let Some(key) = map.next_key_seed(BorrowedKeySeed(self.0))? {
            seen.insert(self.0, key)?;
            match key {
                "error" => return Err(self.0.bail()),
                "type" => kind = Some(map.next_value_seed(CowStrSeed(self.0))?),
                "index" => index = map.next_value_seed(OptIntOrZeroSeed(self.0))?,
                "delta" => delta = map.next_value_seed(AnthTurnDeltaSeed(self.0))?,
                "content_block" => {
                    content_block = Some(map.next_value_seed(AnthContentBlockSeed(self.0))?)
                }
                "message" => message_usage = map.next_value_seed(AnthMessageUsageSeed(self.0))?,
                "usage" => top_usage = map.next_value_seed(OptUsageSeed(self.0))?,
                _ => map.next_value_seed(SkipValueSeed(self.0))?,
            }
        }
        self.0.leave();
        match kind.as_deref() {
            Some("content_block_delta") => {
                let d = delta.ok_or_else(|| self.0.bail())?;
                if d.kind.as_deref() != Some("input_json_delta") {
                    return Err(self.0.bail());
                }
                Ok(TurnEvent {
                    text: None,
                    reasoning: None,
                    stop_if_null: false,
                    finish_reason: None,
                    finish_by_tools: false,
                    usage: None,
                    merge_usage: false,
                    calls: vec![TurnCallDelta {
                        mode: 0,
                        index,
                        item_id: None,
                        id: None,
                        name: None,
                        arguments: d.partial_json,
                    }],
                })
            }
            Some("content_block_start") => {
                let block = content_block.ok_or_else(|| self.0.bail())?;
                if block.kind.as_deref() != Some("tool_use") {
                    return Err(self.0.bail());
                }
                Ok(TurnEvent {
                    text: block.text,
                    reasoning: None,
                    stop_if_null: false,
                    finish_reason: None,
                    finish_by_tools: false,
                    usage: None,
                    merge_usage: false,
                    calls: vec![TurnCallDelta {
                        mode: 0,
                        index,
                        item_id: None,
                        id: block.id,
                        name: block.name,
                        arguments: None,
                    }],
                })
            }
            Some("message_start") => Ok(TurnEvent {
                text: None,
                reasoning: None,
                stop_if_null: false,
                finish_reason: None,
                finish_by_tools: false,
                usage: message_usage,
                merge_usage: false,
                calls: Vec::new(),
            }),
            Some("message_delta") => Ok(TurnEvent {
                text: None,
                reasoning: None,
                stop_if_null: false,
                finish_reason: delta.and_then(|d| d.stop_reason).map(to_finish_reason),
                finish_by_tools: false,
                usage: top_usage,
                merge_usage: true,
                calls: Vec::new(),
            }),
            Some("message_stop") => Ok(TurnEvent {
                text: None,
                reasoning: None,
                stop_if_null: true,
                finish_reason: None,
                finish_by_tools: false,
                usage: None,
                merge_usage: false,
                calls: Vec::new(),
            }),
            _ => Err(self.0.bail()),
        }
    }
}

#[derive(Default)]
struct RespItem<'de> {
    kind: Option<Cow<'de, str>>,
    id: Option<Cow<'de, str>>,
    call_id: Option<Cow<'de, str>>,
    name: Option<Cow<'de, str>>,
    arguments: Option<Cow<'de, str>>,
}

struct RespItemSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for RespItemSeed<'_, '_> {
    type Value = RespItem<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for RespItemSeed<'_, '_> {
    type Value = RespItem<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("responses item object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let mut seen = KeyTracker::new();
        let mut item = RespItem::default();
        while let Some(key) = map.next_key_seed(BorrowedKeySeed(self.0))? {
            seen.insert(self.0, key)?;
            match key {
                "type" => item.kind = map.next_value_seed(OptStrSeed(self.0))?,
                "id" => item.id = map.next_value_seed(OptStrSeed(self.0))?,
                "call_id" => item.call_id = map.next_value_seed(OptStrSeed(self.0))?,
                "name" => item.name = map.next_value_seed(OptStrSeed(self.0))?,
                "arguments" => item.arguments = map.next_value_seed(OptStrSeed(self.0))?,
                _ => map.next_value_seed(SkipValueSeed(self.0))?,
            }
        }
        self.0.leave();
        Ok(item)
    }
}

struct RespIncompleteDetailsSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for RespIncompleteDetailsSeed<'_, '_> {
    type Value = Option<Cow<'de, str>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for RespIncompleteDetailsSeed<'_, '_> {
    type Value = Option<Cow<'de, str>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("incomplete_details object or null")
    }

    fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
        self.0.node()?;
        Ok(None)
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let mut seen = KeyTracker::new();
        let mut reason = None;
        while let Some(key) = map.next_key_seed(BorrowedKeySeed(self.0))? {
            seen.insert(self.0, key)?;
            if key == "reason" {
                reason = map.next_value_seed(OptStrSeed(self.0))?;
            } else {
                map.next_value_seed(SkipValueSeed(self.0))?;
            }
        }
        self.0.leave();
        Ok(reason)
    }
}

struct RespObjectSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for RespObjectSeed<'_, '_> {
    type Value = (Option<TurnUsage>, Option<Cow<'de, str>>);

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for RespObjectSeed<'_, '_> {
    type Value = (Option<TurnUsage>, Option<Cow<'de, str>>);

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("responses response object or null")
    }

    fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
        self.0.node()?;
        Ok((None, None))
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let mut seen = KeyTracker::new();
        let mut usage = None;
        let mut incomplete = None;
        while let Some(key) = map.next_key_seed(BorrowedKeySeed(self.0))? {
            seen.insert(self.0, key)?;
            match key {
                "usage" => usage = map.next_value_seed(OptUsageSeed(self.0))?,
                "incomplete_details" => {
                    incomplete = map.next_value_seed(RespIncompleteDetailsSeed(self.0))?
                }
                _ => map.next_value_seed(SkipValueSeed(self.0))?,
            }
        }
        self.0.leave();
        Ok((usage, incomplete))
    }
}

struct ResponsesTurnRootSeed<'a, 'c>(&'a mut FastState<'c>);

impl<'de> DeserializeSeed<'de> for ResponsesTurnRootSeed<'_, '_> {
    type Value = TurnEvent<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ResponsesTurnRootSeed<'_, '_> {
    type Value = TurnEvent<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("responses turn event object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        self.0.node()?;
        self.0.enter()?;
        let mut seen = KeyTracker::new();
        let mut kind: Option<Cow<'de, str>> = None;
        let mut item_id: Option<Cow<'de, str>> = None;
        let mut delta: Option<Cow<'de, str>> = None;
        let mut item: Option<RespItem<'de>> = None;
        let mut resp: Option<(Option<TurnUsage>, Option<Cow<'de, str>>)> = None;
        while let Some(key) = map.next_key_seed(BorrowedKeySeed(self.0))? {
            seen.insert(self.0, key)?;
            match key {
                "error" => return Err(self.0.bail()),
                "type" => kind = Some(map.next_value_seed(CowStrSeed(self.0))?),
                "item_id" => item_id = map.next_value_seed(OptStrSeed(self.0))?,
                "delta" => delta = map.next_value_seed(OptStrSeed(self.0))?,
                "item" => item = Some(map.next_value_seed(RespItemSeed(self.0))?),
                "response" => resp = Some(map.next_value_seed(RespObjectSeed(self.0))?),
                _ => map.next_value_seed(SkipValueSeed(self.0))?,
            }
        }
        self.0.leave();
        match kind.as_deref() {
            Some("response.output_item.added") => {
                let it = item.ok_or_else(|| self.0.bail())?;
                if it.kind.as_deref() != Some("function_call") {
                    return Err(self.0.bail());
                }
                let resolved_item_id = it.id.clone().or_else(|| it.call_id.clone()).ok_or_else(|| self.0.bail())?;
                let resolved_id = it.call_id.or_else(|| Some(resolved_item_id.clone()));
                Ok(TurnEvent {
                    text: None,
                    reasoning: None,
                    stop_if_null: false,
                    finish_reason: None,
                    finish_by_tools: false,
                    usage: None,
                    merge_usage: false,
                    calls: vec![TurnCallDelta {
                        mode: 1,
                        index: 0,
                        item_id: Some(resolved_item_id),
                        id: resolved_id,
                        name: it.name,
                        arguments: it.arguments,
                    }],
                })
            }
            Some("response.function_call_arguments.delta") => {
                let item_id = item_id.ok_or_else(|| self.0.bail())?;
                Ok(TurnEvent {
                    text: None,
                    reasoning: None,
                    stop_if_null: false,
                    finish_reason: None,
                    finish_by_tools: false,
                    usage: None,
                    merge_usage: false,
                    calls: vec![TurnCallDelta {
                        mode: 2,
                        index: 0,
                        item_id: Some(item_id),
                        id: None,
                        name: None,
                        arguments: delta,
                    }],
                })
            }
            Some("response.completed" | "response.incomplete") => {
                let (usage, incomplete) = resp.unwrap_or((None, None));
                let finish_reason = incomplete.map(to_finish_reason);
                let finish_by_tools = finish_reason.is_none();
                Ok(TurnEvent {
                    text: None,
                    reasoning: None,
                    stop_if_null: false,
                    finish_reason,
                    finish_by_tools,
                    usage,
                    merge_usage: false,
                    calls: Vec::new(),
                })
            }
            _ => Err(self.0.bail()),
        }
    }
}

fn fast_compact_turn_event<'a>(
    payload: &'a str,
    cancelled: &AtomicBool,
    protocol: u8,
) -> Result<Option<TurnEvent<'a>>, i32> {
    check_cancel(cancelled)?;
    if !matches!(protocol, 1..=3) {
        return Ok(None);
    }
    let mut state = FastState::new(cancelled);
    let mut de = serde_json::Deserializer::from_str(payload);
    let extracted = match protocol {
        1 => OaiTurnRootSeed(&mut state).deserialize(&mut de),
        2 => AnthropicTurnRootSeed(&mut state).deserialize(&mut de),
        3 => ResponsesTurnRootSeed(&mut state).deserialize(&mut de),
        _ => return Ok(None),
    };
    if let Some(status) = state.stop {
        return Err(status);
    }
    match extracted {
        Ok(event) if de.end().is_ok() => Ok(Some(event)),
        _ => Ok(None),
    }
}

fn encode_delta_event(text: &str, reasoning: &str) -> Event {
    let text_units = utf16_len(text);
    let reasoning_units = utf16_len(reasoning);
    let mut body = response_buffer(8 + 2 * (text_units + reasoning_units));
    put_string(&mut body, text, text_units);
    put_string(&mut body, reasoning, reasoning_units);
    Event {
        kind: KIND_DELTA,
        body,
    }
}

fn decode_event(payload: &str, cancelled: &AtomicBool, protocol: u8) -> Result<Option<Event>, i32> {
    if let Some((text, reasoning)) = fast_compact_delta(payload, cancelled, protocol)? {
        return Ok(Some(encode_delta_event(&text, &reasoning)));
    }
    if let Some(turn_event) = fast_compact_turn_event(payload, cancelled, protocol)?
        && let Some(body) = encode_turn_event(turn_event)
    {
        return Ok(Some(Event {
            kind: KIND_TURN_EVENT,
            body,
        }));
    }
    let Some((value, tokens)) = parse_json(payload, cancelled)? else {
        return Ok(None);
    };
    if !value.is_object() {
        return Ok(None);
    }
    if let Some((text, reasoning)) = compact_delta(&value, protocol) {
        return Ok(Some(encode_delta_event(text, reasoning)));
    }
    if let Some(turn_event) = compact_turn_event(&value, protocol)
        && let Some(body) = encode_turn_event(turn_event)
    {
        return Ok(Some(Event {
            kind: KIND_TURN_EVENT,
            body,
        }));
    }
    Ok(
        encode_tree(&value, tokens, cancelled, true)?.map(|body| Event {
            kind: KIND_TREE,
            body,
        }),
    )
}

#[cfg(test)]
mod delta_tests {
    use super::*;

    #[test]
    fn complete_lines_do_not_need_a_carry_buffer() {
        let cancelled = AtomicBool::new(false);
        let mut state = State {
            protocol: 3,
            ..State::default()
        };
        let delta = "data: {\"type\":\"response.output_text.delta\",\"delta\":\"你好🙂\"}\r\n";
        let comment = b": ignored \xff\r\n";
        let done = b"data: [DONE]\r\n";
        let input = [comment.as_slice(), delta.as_bytes(), done.as_slice()].concat();

        let first = state.feed(&input, 0, &cancelled).unwrap();
        let consumed = comment.len() + delta.len();
        assert_eq!(&first[4..8], &(consumed as u32).to_le_bytes());
        assert_eq!(&first[12..16], &KIND_DELTA.to_le_bytes());
        assert_eq!(state.line.capacity(), 0);

        let end = state.feed(&input[consumed..], 0, &cancelled).unwrap();
        assert_eq!(&end[4..8], &(done.len() as u32).to_le_bytes());
        assert_eq!(&end[8..12], &FLAG_DONE.to_le_bytes());
        assert_eq!(state.line.capacity(), 0);
    }

    #[test]
    fn split_utf8_and_crlf_lines_match_the_borrowed_path() {
        let cancelled = AtomicBool::new(false);
        let line =
            "data: {\"type\":\"response.output_text.delta\",\"delta\":\"你好🙂\"}\r\n".as_bytes();
        let start = || State {
            protocol: 3,
            ..State::default()
        };
        let complete = start().feed(line, 0, &cancelled).unwrap();
        for split in 1..line.len() {
            let mut state = start();
            let prefix = state.feed(&line[..split], 0, &cancelled).unwrap();
            assert_eq!(&prefix[12..16], &KIND_NONE.to_le_bytes());
            let output = state.feed(&line[split..], 0, &cancelled).unwrap();
            assert_eq!(&output[4..8], &((line.len() - split) as u32).to_le_bytes());
            assert_eq!(&output[8..], &complete[8..]);
        }
    }

    #[test]
    fn malformed_final_line_can_be_normalized_and_delivered_at_eof() {
        let cancelled = AtomicBool::new(false);
        let mut state = State {
            protocol: 3,
            ..State::default()
        };
        let raw = b"data: {\"type\":\"response.output_text.delta\",\"delta\":\"\xff\"}";
        state.feed(&raw[..20], 0, &cancelled).unwrap();
        state.feed(&raw[20..], 0, &cancelled).unwrap();
        let requested = state.feed(&[], 1, &cancelled).unwrap();
        assert_eq!(&requested[12..16], &KIND_NORMALIZE_LINE.to_le_bytes());
        assert_eq!(&requested[HEADER_BYTES..], raw);

        let normalized = String::from_utf8_lossy(raw);
        let result = state.feed(normalized.as_bytes(), 2, &cancelled).unwrap();
        assert_eq!(&result[8..12], &FLAG_EOF.to_le_bytes());
        assert_eq!(&result[12..16], &KIND_DELTA.to_le_bytes());
    }

    #[test]
    fn projects_text_and_reasoning_through_the_stream_wire() {
        let cases = [
            (
                1,
                r#"{"choices":[{"finish_reason":null,"delta":{"content":"\n🙂","reasoning_content":" ","reasoning":"想"}}]}"#,
                "\n🙂",
                "想",
            ),
            (
                2,
                r#"{"type":"content_block_delta","delta":{"type":"thinking_delta","thinking":"想"}}"#,
                "",
                "想",
            ),
            (
                3,
                r#"{"type":"response.output_text.delta","delta":"\n🙂"}"#,
                "\n🙂",
                "",
            ),
        ];
        for (protocol, json, text, reasoning) in cases {
            let mut state = State {
                protocol,
                ..State::default()
            };
            let frame = format!("data: {json}\n\n");
            let output = state
                .feed(frame.as_bytes(), 0, &AtomicBool::new(false))
                .unwrap();
            let mut body = response_buffer(32);
            for piece in [text, reasoning] {
                put_string(&mut body, piece, piece.encode_utf16().count());
            }
            assert_eq!(&output[12..16], &KIND_DELTA.to_le_bytes());
            assert_eq!(&output[HEADER_BYTES..], &body[HEADER_BYTES..]);
        }
    }

    #[test]
    fn errors_and_non_delta_fields_keep_their_tree() {
        for json in [
            r#"{"error":null,"choices":[{"delta":{"content":"a"}}]}"#,
            r#"{"choices":[{"delta":{"content":"a","tool_calls":[]}}]}"#,
        ] {
            assert_eq!(
                decode_event(json, &AtomicBool::new(false), 1)
                    .unwrap()
                    .unwrap()
                    .kind,
                KIND_TREE
            );
        }
        // Finish reason & usage chunks now take the zero-DOM KIND_TURN_EVENT path.
        for (protocol, json) in [
            (1, r#"{"choices":[{"finish_reason":"stop","delta":{"content":"a"}}]}"#),
            (1, r#"{"choices":[],"usage":{"prompt_tokens":100,"completion_tokens":40,"prompt_tokens_details":{"cached_tokens":60},"completion_tokens_details":{"reasoning_tokens":12}}}"#),
            (2, r#"{"type":"message_start","message":{"usage":{"input_tokens":50,"cache_read_input_tokens":20}}}"#),
            (2, r#"{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":30,"output_tokens_details":{"thinking_tokens":8}}}"#),
            (3, r#"{"type":"response.completed","response":{"usage":{"input_tokens":75,"output_tokens":25}}}"#),
            (3, r#"{"type":"response.incomplete","response":{"incomplete_details":{"reason":"max_output_tokens"}}}"#),
        ] {
            let fast = fast_compact_turn_event(json, &AtomicBool::new(false), protocol).unwrap();
            assert!(fast.is_some(), "expected fast turn event for p={protocol} {json}");
            assert_eq!(
                decode_event(json, &AtomicBool::new(false), protocol)
                    .unwrap()
                    .unwrap()
                    .kind,
                KIND_TURN_EVENT
            );
        }
    }

    #[test]
    fn projects_tool_call_deltas_across_all_three_protocols() {
        let cases = [
            (
                1,
                r#"{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","function":{"name":"edit_file","arguments":"{\"a\":1}"}}]}}]}"#,
            ),
            (
                2,
                r#"{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_1","name":"run_shell","input":{}}}"#,
            ),
            (
                2,
                r#"{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\"cmd\":\"ls\"}"}}"#,
            ),
            (2, r#"{"type":"message_stop"}"#),
            (
                3,
                r#"{"type":"response.output_item.added","item":{"type":"function_call","id":"item_1","call_id":"c1","name":"echo","arguments":""}}"#,
            ),
            (
                3,
                r#"{"type":"response.function_call_arguments.delta","item_id":"item_1","delta":"{\"x\":2}"}"#,
            ),
        ];
        for (protocol, json) in cases {
            let fast = fast_compact_turn_event(json, &AtomicBool::new(false), protocol).unwrap();
            assert!(fast.is_some(), "expected zero-DOM turn event for p={protocol} {json}");
            assert_eq!(
                decode_event(json, &AtomicBool::new(false), protocol)
                    .unwrap()
                    .unwrap()
                    .kind,
                KIND_TURN_EVENT
            );
            let fast_ev = decode_event(json, &AtomicBool::new(false), protocol).unwrap().unwrap();
            let ref_ev = decode_event_reference(json, &AtomicBool::new(false), protocol).unwrap().unwrap();
            assert_eq!((fast_ev.kind, fast_ev.body), (ref_ev.kind, ref_ev.body));
        }
    }

    fn decode_event_reference(
        payload: &str,
        cancelled: &AtomicBool,
        protocol: u8,
    ) -> Result<Option<Event>, i32> {
        let Some((value, tokens)) = parse_json(payload, cancelled)? else {
            return Ok(None);
        };
        if !value.is_object() {
            return Ok(None);
        }
        if let Some((text, reasoning)) = compact_delta(&value, protocol) {
            return Ok(Some(encode_delta_event(text, reasoning)));
        }
        if let Some(turn_event) = compact_turn_event(&value, protocol)
            && let Some(body) = encode_turn_event(turn_event)
        {
            return Ok(Some(Event {
                kind: KIND_TURN_EVENT,
                body,
            }));
        }
        Ok(
            encode_tree(&value, tokens, cancelled, true)?.map(|body| Event {
                kind: KIND_TREE,
                body,
            }),
        )
    }

    #[test]
    fn fast_delta_matches_reference_decoder_across_edge_cases() {
        let never = AtomicBool::new(false);
        let cases = [
            (
                1,
                r#"{"id":"c1","object":"chat.completion.chunk","created":1,"model":"gpt-4","choices":[{"index":0,"delta":{"content":"hello"},"finish_reason":null}]}"#,
            ),
            (
                1,
                r#"{"choices":[{"delta":{"content":"hi","reasoning_content":"\t ","reasoning":"think\n"}}]}"#,
            ),
            (
                1,
                r#"{"choices":[{"delta":{"role":"assistant","content":null}}]}"#,
            ),
            (
                1,
                r#"{"choices":[{"delta":{"content":"dup"},"extra":1}],"error":null}"#,
            ),
            (
                1,
                r#"{"choices":[{"delta":{"content":"dup"}}],"usage":{"total_tokens":3}}"#,
            ),
            (
                1,
                r#"{"choices":[{"delta":{"content":"dup","content":"dup2"}}]}"#,
            ),
            (
                1,
                r#"{"choices":[{"delta":{"content":"ok"}}],"nested":{"a":1,"a":2}}"#,
            ),
            (
                1,
                r#"{"choices":[{"delta":{"content":"ok","tool_calls":[]}}]}"#,
            ),
            (
                1,
                r#"{"choices":[{"finish_reason":"stop","delta":{"content":"ok"}}]}"#,
            ),
            (1, r#"{"choices":[]}"#),
            (
                1,
                r#"{"con\u0074ent":1,"choices":[{"delta":{"content":"escaped-key"}}]}"#,
            ),
            (
                1,
                r#"{"choices":[{"delta":{"content":"trailing"}}]} garbage"#,
            ),
            (
                2,
                r#"{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"你🙂"}}"#,
            ),
            (
                2,
                r#"{"delta":{"thinking":"想\n","type":"thinking_delta"},"index":0,"type":"content_block_delta"}"#,
            ),
            (
                2,
                r#"{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":null}}"#,
            ),
            (
                2,
                r#"{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"t1","name":"ls","input":{}}}"#,
            ),
            (
                3,
                r#"{"type":"response.output_text.delta","sequence_number":2,"delta":"chunk"}"#,
            ),
            (
                3,
                r#"{"delta":"why","type":"response.reasoning_summary_text.delta"}"#,
            ),
            (
                3,
                r#"{"type":"response.function_call_arguments.delta","item_id":"i1","delta":"{}"}"#,
            ),
            (3, r#"[1, 2, 3]"#),
        ];
        for (protocol, payload) in cases {
            let fast = decode_event(payload, &never, protocol).unwrap();
            let reference = decode_event_reference(payload, &never, protocol).unwrap();
            assert_eq!(
                fast.as_ref().map(|e| (e.kind, &e.body)),
                reference.as_ref().map(|e| (e.kind, &e.body)),
                "protocol={protocol} payload={payload}"
            );
        }
    }

    #[test]
    #[ignore = "host timing probe: cargo test --release -- --ignored --nocapture"]
    fn sse_delta_timing_probe() {
        let never = AtomicBool::new(false);
        let samples = [
            (
                1u8,
                r#"{"id":"chatcmpl-123","object":"chat.completion.chunk","created":1700000000,"model":"gpt-4o","choices":[{"index":0,"delta":{"content":"hello world"},"finish_reason":null}]}"#,
            ),
            (
                2u8,
                r#"{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"reasoning step"}}"#,
            ),
            (
                3u8,
                r#"{"type":"response.output_text.delta","item_id":"msg_1","output_index":0,"content_index":0,"delta":"流式文本🙂"}"#,
            ),
        ];
        for (protocol, payload) in samples {
            assert_eq!(
                decode_event(payload, &never, protocol)
                    .unwrap()
                    .unwrap()
                    .body,
                decode_event_reference(payload, &never, protocol)
                    .unwrap()
                    .unwrap()
                    .body
            );
            let time = |f: &dyn Fn(&str) -> Result<Option<Event>, i32>| {
                let start = std::time::Instant::now();
                for _ in 0..10_000 {
                    std::hint::black_box(f(std::hint::black_box(payload)).unwrap());
                }
                start.elapsed().as_secs_f64() * 1e6 / 10_000.0
            };
            let old = time(&|p| decode_event_reference(p, &never, protocol));
            let new = time(&|p| decode_event(p, &never, protocol));
            println!("sse delta p={protocol}: dom+hash {old:.2} us, fast {new:.2} us");
        }
    }

    #[test]
    fn flat_arena_number_tokens_handles_nested_large_escaped_duplicate_and_reserved_keys() {
        let never = AtomicBool::new(false);
        let small = r#"{"a":1,"nested":{"b":2.5,"c":"x\"y"},"arr":[1,-0,1e5],"d":"done"}"#;
        assert_eq!(
            number_tokens(small, &never),
            Ok(Some(vec!["1", "2.5", "1", "-0", "1e5"]))
        );

        let big_keys: Vec<String> = (0..22).map(|i| format!(r#""k{i}":{i}"#)).collect();
        let big = format!(r#"{{"wrap":{{{}}},"tail":-3.25}}"#, big_keys.join(","));
        let got = number_tokens(&big, &never).unwrap().unwrap();
        assert_eq!(got.len(), 23);
        assert_eq!(got[0], "0");
        assert_eq!(got[21], "21");
        assert_eq!(got[22], "-3.25");

        assert_eq!(number_tokens(r#"{"a":1,"a":2}"#, &never), Ok(None));
        assert_eq!(number_tokens(r#"{"a":1,"\u0061":2}"#, &never), Ok(None));
        let mut big_dup = format!(r#"{{{},"k5":99}}"#, big_keys.join(","));
        assert_eq!(number_tokens(&big_dup, &never), Ok(None));
        big_dup.clear();
        assert_eq!(
            number_tokens(r#"{"$serde_json::private::Number":1}"#, &never),
            Ok(None)
        );
    }

    #[test]
    fn direct_json_encoder_matches_dom_oracle_byte_for_byte() {
        let never = AtomicBool::new(false);
        let valid_cases = [
            "null",
            "true",
            "false",
            "0",
            "-0",
            "42",
            "-123456789012345678901234567890",
            "3.141592653589793238462643383279",
            "1e+5",
            "-2.5E-10",
            "\"\"",
            "\"plain ascii string\"",
            r#""escaped \" \\ \/ \b \f \n \r \t \u0000 \u001f \u0041 \u4e2d \uD83D\uDE00""#,
            "\"中文🙂mixed\u{2028}text\"",
            "[]",
            "{}",
            r#"{"a":1,"b":[true,false,null,"x",{"nested":[-0,1.5e2]}],"empty":{}}"#,
            r#"{"k0":0,"k1":1,"k2":2,"k3":3,"k4":4,"k5":5,"k6":6,"k7":7,"k8":8,"k9":9,"k10":10,"k11":11,"k12":12,"k13":13,"k14":14,"k15":15,"k16":16,"k17":17,"k18":18}"#,
            r#"{"a\nb":"val\t1","😀":"emoji","esc\u0020key":[1,2,3]}"#,
        ];
        for payload in valid_cases {
            let (value, tokens) = parse_json(payload, &never).unwrap().unwrap();
            let expected = encode_tree(&value, tokens, &never, false).unwrap().unwrap();
            let mut actual = Vec::new();
            assert!(
                decode_value_into(payload, &never, false, &mut actual, MAX_TREE_BYTES).unwrap(),
                "expected valid parse for {payload}"
            );
            assert_eq!(actual, expected, "mismatch for {payload}");
        }

        // Reject invalid syntax, duplicate keys (including via escapes/surrogates), lone surrogates,
        // unescaped control chars, leading zeros, trailing commas, and depth > MAX_DEPTH.
        let invalid_cases = [
            "",
            "   ",
            "{\"a\":1} trailing",
            "01",
            "-01",
            ".5",
            "1.",
            "1e",
            "1e+",
            "[1,]",
            "{\"a\":1,}",
            "{\"a\":1,\"a\":2}",
            "{\"a\":1,\"\\u0061\":2}",
            "{\"😀\":1,\"\\uD83D\\uDE00\":2}",
            "\"\\uD800\"",
            "\"\\uDC00\"",
            "\"\\uD83D\\u0041\"",
            "\"raw\nnewline\"",
            "\"raw\tcontrol\"",
            "\"bad\\xescape\"",
            "{1:2}",
            "{\"a\":1 \"b\":2}",
        ];
        for payload in invalid_cases {
            let mut out = vec![0xAAu8; 7];
            assert!(
                !decode_value_into(payload, &never, false, &mut out, MAX_TREE_BYTES).unwrap(),
                "expected reject for {payload}"
            );
            assert_eq!(out, vec![0xAAu8; 7], "buffer not rolled back for {payload}");
        }

        // Depth boundary: 128 containers with a leaf at depth 128 passes; 129 containers fails.
        let ok_depth = format!("{}1{}", "[".repeat(MAX_DEPTH), "]".repeat(MAX_DEPTH));
        let mut out = Vec::new();
        assert!(decode_value_into(&ok_depth, &never, false, &mut out, MAX_TREE_BYTES).unwrap());
        let bad_depth = format!("{}1{}", "[".repeat(MAX_DEPTH + 1), "]".repeat(MAX_DEPTH + 1));
        out.clear();
        assert!(!decode_value_into(&bad_depth, &never, false, &mut out, MAX_TREE_BYTES).unwrap());
    }
}

pub(super) fn decode_value_into(
    payload: &str,
    cancelled: &AtomicBool,
    object_only: bool,
    output: &mut Vec<u8>,
    max_tree_bytes: usize,
) -> Result<bool, i32> {
    let base = output.len();
    let max_end = base.saturating_add(max_tree_bytes);
    let mut parser = DirectJsonEncoder {
        payload,
        bytes: payload.as_bytes(),
        pos: 0,
        output,
        max_end,
        nodes: 0,
        next_cancel_at: 0,
        cancelled,
        keys_arena: Vec::new(),
    };
    let ok = parser.parse_root(object_only)?;
    if !ok {
        parser.output.truncate(base);
    }
    Ok(ok)
}

#[allow(dead_code)]
pub(super) fn decode_value(
    payload: &str,
    cancelled: &AtomicBool,
    object_only: bool,
) -> Result<Option<Vec<u8>>, i32> {
    let mut output = Vec::with_capacity(
        payload
            .len()
            .saturating_mul(2)
            .clamp(64, MAX_TREE_BYTES),
    );
    if decode_value_into(payload, cancelled, object_only, &mut output, MAX_TREE_BYTES)? {
        Ok(Some(output))
    } else {
        Ok(None)
    }
}

struct DirectJsonEncoder<'a, 'b> {
    payload: &'a str,
    bytes: &'a [u8],
    pos: usize,
    output: &'b mut Vec<u8>,
    max_end: usize,
    nodes: usize,
    next_cancel_at: usize,
    cancelled: &'a AtomicBool,
    keys_arena: Vec<Cow<'a, str>>,
}

#[inline]
fn decode_hex_nibble(b: u8) -> Option<u16> {
    match b {
        b'0'..=b'9' => Some(u16::from(b - b'0')),
        b'a'..=b'f' => Some(u16::from(b - b'a' + 10)),
        b'A'..=b'F' => Some(u16::from(b - b'A' + 10)),
        _ => None,
    }
}

#[inline]
fn parse_hex4(bytes: &[u8], at: usize) -> Option<u16> {
    let slice = bytes.get(at..at + 4)?;
    let h0 = decode_hex_nibble(slice[0])?;
    let h1 = decode_hex_nibble(slice[1])?;
    let h2 = decode_hex_nibble(slice[2])?;
    let h3 = decode_hex_nibble(slice[3])?;
    Some((h0 << 12) | (h1 << 8) | (h2 << 4) | h3)
}

impl<'a> DirectJsonEncoder<'a, '_> {
    #[inline]
    fn poll_pos(&mut self) -> Result<(), i32> {
        if self.pos >= self.next_cancel_at {
            check_cancel(self.cancelled)?;
            self.next_cancel_at = self.pos.saturating_add(1024);
        }
        Ok(())
    }

    #[inline]
    fn skip_ws(&mut self) -> Result<(), i32> {
        while self.pos < self.bytes.len() {
            if self.pos >= self.next_cancel_at {
                check_cancel(self.cancelled)?;
                self.next_cancel_at = self.pos.saturating_add(1024);
            }
            if matches!(self.bytes[self.pos], b' ' | b'\t' | b'\n' | b'\r') {
                self.pos += 1;
            } else {
                break;
            }
        }
        Ok(())
    }

    fn parse_root(&mut self, object_only: bool) -> Result<bool, i32> {
        self.skip_ws()?;
        let Some(&first) = self.bytes.get(self.pos) else {
            return Ok(false);
        };
        if object_only && first != b'{' {
            return Ok(false);
        }
        if !self.parse_value(0)? {
            return Ok(false);
        }
        self.skip_ws()?;
        if self.pos != self.bytes.len() {
            return Ok(false);
        }
        check_cancel(self.cancelled)?;
        Ok(self.output.len() <= self.max_end)
    }

    fn parse_value(&mut self, depth: usize) -> Result<bool, i32> {
        if self.nodes & 31 == 0 {
            check_cancel(self.cancelled)?;
        }
        self.nodes += 1;
        if depth > MAX_DEPTH || self.nodes > MAX_NODES || self.output.len() >= self.max_end {
            return Ok(false);
        }
        let Some(&byte) = self.bytes.get(self.pos) else {
            return Ok(false);
        };
        match byte {
            b'n' => {
                if self.bytes.get(self.pos..self.pos + 4) != Some(b"null") {
                    return Ok(false);
                }
                self.pos += 4;
                self.output.push(0);
                Ok(true)
            }
            b'f' => {
                if self.bytes.get(self.pos..self.pos + 5) != Some(b"false") {
                    return Ok(false);
                }
                self.pos += 5;
                self.output.push(1);
                Ok(true)
            }
            b't' => {
                if self.bytes.get(self.pos..self.pos + 4) != Some(b"true") {
                    return Ok(false);
                }
                self.pos += 4;
                self.output.push(2);
                Ok(true)
            }
            b'"' => {
                self.output.push(3);
                self.parse_string_into_output(false).map(|k| k.is_some())
            }
            b'-' | b'0'..=b'9' => self.parse_number(),
            b'[' => self.parse_array(depth),
            b'{' => self.parse_object(depth),
            _ => Ok(false),
        }
    }

    fn parse_number(&mut self) -> Result<bool, i32> {
        let start = self.pos;
        if self.bytes[self.pos] == b'-' {
            self.pos += 1;
        }
        let Some(&first_digit) = self.bytes.get(self.pos) else {
            return Ok(false);
        };
        if first_digit == b'0' {
            self.pos += 1;
            if self.bytes.get(self.pos).is_some_and(u8::is_ascii_digit) {
                return Ok(false);
            }
        } else if (b'1'..=b'9').contains(&first_digit) {
            self.pos += 1;
            while self.pos < self.bytes.len() && self.bytes[self.pos].is_ascii_digit() {
                self.poll_pos()?;
                self.pos += 1;
            }
        } else {
            return Ok(false);
        }
        if self.bytes.get(self.pos) == Some(&b'.') {
            self.pos += 1;
            let frac_start = self.pos;
            while self.pos < self.bytes.len() && self.bytes[self.pos].is_ascii_digit() {
                self.poll_pos()?;
                self.pos += 1;
            }
            if self.pos == frac_start {
                return Ok(false);
            }
        }
        if matches!(self.bytes.get(self.pos), Some(b'e' | b'E')) {
            self.pos += 1;
            if matches!(self.bytes.get(self.pos), Some(b'+' | b'-')) {
                self.pos += 1;
            }
            let exp_start = self.pos;
            while self.pos < self.bytes.len() && self.bytes[self.pos].is_ascii_digit() {
                self.poll_pos()?;
                self.pos += 1;
            }
            if self.pos == exp_start {
                return Ok(false);
            }
        }
        let raw = &self.bytes[start..self.pos];
        let units = raw.len();
        if units > MAX_FRAME_UNITS
            || self
                .output
                .len()
                .checked_add(5 + units * 2)
                .is_none_or(|end| end > self.max_end)
        {
            return Ok(false);
        }
        self.output.push(4);
        self.output.extend_from_slice(&(units as u32).to_le_bytes());
        push_ascii_as_utf16_le(self.output, raw);
        Ok(true)
    }

    fn append_validated_raw_segment(
        &mut self,
        start: usize,
        end: usize,
        units: &mut usize,
    ) -> Result<bool, i32> {
        let raw = &self.bytes[start..end];
        if raw.is_empty() {
            return Ok(true);
        }
        let mut high_bit = 0u8;
        for chunk in raw.chunks(1024) {
            check_cancel(self.cancelled)?;
            for &b in chunk {
                if b < 0x20 {
                    return Ok(false);
                }
                high_bit |= b;
            }
        }
        if high_bit < 0x80 {
            let next_units = units.saturating_add(raw.len());
            if next_units > MAX_FRAME_UNITS
                || self
                    .output
                    .len()
                    .checked_add(raw.len() * 2)
                    .is_none_or(|n| n > self.max_end)
            {
                return Ok(false);
            }
            push_ascii_as_utf16_le(self.output, raw);
            *units = next_units;
            return Ok(true);
        }
        let seg = &self.payload[start..end];
        let mut buf = [0u8; 64];
        let mut buf_len = 0usize;
        let mut emitted = 0usize;
        for unit in seg.encode_utf16() {
            if emitted & 1023 == 0 {
                check_cancel(self.cancelled)?;
            }
            emitted += 1;
            *units += 1;
            if *units > MAX_FRAME_UNITS || self.output.len() + buf_len + 2 > self.max_end {
                return Ok(false);
            }
            let le = unit.to_le_bytes();
            buf[buf_len] = le[0];
            buf[buf_len + 1] = le[1];
            buf_len += 2;
            if buf_len == buf.len() {
                self.output.extend_from_slice(&buf);
                buf_len = 0;
            }
        }
        if buf_len > 0 {
            self.output.extend_from_slice(&buf[..buf_len]);
        }
        Ok(true)
    }

    fn parse_string_into_output(&mut self, capture_key: bool) -> Result<Option<Cow<'a, str>>, i32> {
        if self.bytes.get(self.pos) != Some(&b'"') {
            return Ok(None);
        }
        self.pos += 1;
        let str_start = self.pos;
        let Some(rel) = memchr::memchr2(b'"', b'\\', &self.bytes[str_start..]) else {
            return Ok(None);
        };
        let hit = str_start + rel;
        if self.output.len().saturating_add(4) > self.max_end {
            return Ok(None);
        }
        let len_pos = self.output.len();
        self.output.extend_from_slice(&0u32.to_le_bytes());
        let mut units = 0usize;

        if self.bytes[hit] == b'"' {
            if !self.append_validated_raw_segment(str_start, hit, &mut units)? {
                return Ok(None);
            }
            self.output[len_pos..len_pos + 4].copy_from_slice(&(units as u32).to_le_bytes());
            self.pos = hit + 1;
            return Ok(Some(if capture_key {
                Cow::Borrowed(&self.payload[str_start..hit])
            } else {
                Cow::Borrowed("")
            }));
        }

        // Slow path: string contains one or more escape sequences.
        if !self.append_validated_raw_segment(str_start, hit, &mut units)? {
            return Ok(None);
        }
        let mut owned_key = if capture_key {
            let mut s = String::with_capacity((hit - str_start).saturating_add(16));
            s.push_str(&self.payload[str_start..hit]);
            Some(s)
        } else {
            None
        };
        self.pos = hit;
        loop {
            self.poll_pos()?;
            // Current byte is `\\`.
            self.pos += 1;
            let Some(&esc) = self.bytes.get(self.pos) else {
                return Ok(None);
            };
            match esc {
                b'"' | b'\\' | b'/' | b'b' | b'f' | b'n' | b'r' | b't' => {
                    let ch = match esc {
                        b'"' => b'"',
                        b'\\' => b'\\',
                        b'/' => b'/',
                        b'b' => 0x08,
                        b'f' => 0x0C,
                        b'n' => b'\n',
                        b'r' => b'\r',
                        b't' => b'\t',
                        _ => unreachable!(),
                    };
                    self.pos += 1;
                    units += 1;
                    if units > MAX_FRAME_UNITS || self.output.len() + 2 > self.max_end {
                        return Ok(None);
                    }
                    self.output.extend_from_slice(&[ch, 0]);
                    if let Some(ref mut key) = owned_key {
                        key.push(ch as char);
                    }
                }
                b'u' => {
                    let Some(code) = parse_hex4(self.bytes, self.pos + 1) else {
                        return Ok(None);
                    };
                    self.pos += 5;
                    if (0xD800..=0xDBFF).contains(&code) {
                        if self.bytes.get(self.pos..self.pos + 2) != Some(b"\\u") {
                            return Ok(None);
                        }
                        let Some(low) = parse_hex4(self.bytes, self.pos + 2) else {
                            return Ok(None);
                        };
                        if !(0xDC00..=0xDFFF).contains(&low) {
                            return Ok(None);
                        }
                        self.pos += 6;
                        units += 2;
                        if units > MAX_FRAME_UNITS || self.output.len() + 4 > self.max_end {
                            return Ok(None);
                        }
                        self.output.extend_from_slice(&code.to_le_bytes());
                        self.output.extend_from_slice(&low.to_le_bytes());
                        if let Some(ref mut key) = owned_key {
                            let scalar = 0x10000
                                + ((u32::from(code - 0xD800) << 10) | u32::from(low - 0xDC00));
                            let Some(c) = char::from_u32(scalar) else {
                                return Ok(None);
                            };
                            key.push(c);
                        }
                    } else if (0xDC00..=0xDFFF).contains(&code) {
                        return Ok(None);
                    } else {
                        units += 1;
                        if units > MAX_FRAME_UNITS || self.output.len() + 2 > self.max_end {
                            return Ok(None);
                        }
                        self.output.extend_from_slice(&code.to_le_bytes());
                        if let Some(ref mut key) = owned_key {
                            let Some(c) = char::from_u32(u32::from(code)) else {
                                return Ok(None);
                            };
                            key.push(c);
                        }
                    }
                }
                _ => return Ok(None),
            }
            let Some(next_rel) = memchr::memchr2(b'"', b'\\', &self.bytes[self.pos..]) else {
                return Ok(None);
            };
            let next_hit = self.pos + next_rel;
            if next_hit > self.pos {
                if !self.append_validated_raw_segment(self.pos, next_hit, &mut units)? {
                    return Ok(None);
                }
                if let Some(ref mut key) = owned_key {
                    key.push_str(&self.payload[self.pos..next_hit]);
                }
            }
            if self.bytes[next_hit] == b'"' {
                self.pos = next_hit + 1;
                break;
            }
            self.pos = next_hit;
        }
        self.output[len_pos..len_pos + 4].copy_from_slice(&(units as u32).to_le_bytes());
        Ok(Some(match owned_key {
            Some(key) => Cow::Owned(key),
            None => Cow::Borrowed(""),
        }))
    }

    fn parse_array(&mut self, depth: usize) -> Result<bool, i32> {
        if depth >= MAX_DEPTH || self.output.len().saturating_add(5) > self.max_end {
            return Ok(false);
        }
        self.pos += 1;
        self.output.push(5);
        let count_pos = self.output.len();
        self.output.extend_from_slice(&0u32.to_le_bytes());
        self.skip_ws()?;
        if self.bytes.get(self.pos) == Some(&b']') {
            self.pos += 1;
            return Ok(true);
        }
        let mut count = 0u32;
        loop {
            if !self.parse_value(depth + 1)? {
                return Ok(false);
            }
            count += 1;
            self.skip_ws()?;
            match self.bytes.get(self.pos) {
                Some(&b',') => {
                    self.pos += 1;
                    self.skip_ws()?;
                }
                Some(&b']') => {
                    self.pos += 1;
                    break;
                }
                _ => return Ok(false),
            }
        }
        self.output[count_pos..count_pos + 4].copy_from_slice(&count.to_le_bytes());
        Ok(true)
    }

    fn parse_object(&mut self, depth: usize) -> Result<bool, i32> {
        const SMALL_OBJECT_KEYS: usize = 16;
        if depth >= MAX_DEPTH || self.output.len().saturating_add(5) > self.max_end {
            return Ok(false);
        }
        self.pos += 1;
        self.output.push(6);
        let count_pos = self.output.len();
        self.output.extend_from_slice(&0u32.to_le_bytes());
        self.skip_ws()?;
        if self.bytes.get(self.pos) == Some(&b'}') {
            self.pos += 1;
            return Ok(true);
        }
        let arena_base = self.keys_arena.len();
        let mut overflow: Option<HashSet<Cow<'a, str>>> = None;
        let mut count = 0u32;
        let result = (|| -> Result<bool, i32> {
            loop {
                let Some(key) = self.parse_string_into_output(true)? else {
                    return Ok(false);
                };
                if let Some(set) = overflow.as_mut() {
                    if !set.insert(key) {
                        return Ok(false);
                    }
                } else {
                    let slice = &self.keys_arena[arena_base..];
                    if slice.iter().any(|existing| existing == &key) {
                        return Ok(false);
                    }
                    if slice.len() >= SMALL_OBJECT_KEYS {
                        let mut set = HashSet::with_capacity(SMALL_OBJECT_KEYS * 2);
                        for existing in self.keys_arena.drain(arena_base..) {
                            set.insert(existing);
                        }
                        set.insert(key);
                        overflow = Some(set);
                    } else {
                        self.keys_arena.push(key);
                    }
                }
                self.skip_ws()?;
                if self.bytes.get(self.pos) != Some(&b':') {
                    return Ok(false);
                }
                self.pos += 1;
                self.skip_ws()?;
                if !self.parse_value(depth + 1)? {
                    return Ok(false);
                }
                count += 1;
                self.skip_ws()?;
                match self.bytes.get(self.pos) {
                    Some(&b',') => {
                        self.pos += 1;
                        self.skip_ws()?;
                    }
                    Some(&b'}') => {
                        self.pos += 1;
                        break;
                    }
                    _ => return Ok(false),
                }
            }
            self.output[count_pos..count_pos + 4].copy_from_slice(&count.to_le_bytes());
            Ok(true)
        })();
        self.keys_arena.truncate(arena_base);
        result
    }
}

fn parse_json<'a>(
    payload: &'a str,
    cancelled: &AtomicBool,
) -> Result<Option<(Value, Vec<&'a str>)>, i32> {
    let Some(tokens) = number_tokens(payload, cancelled)? else {
        return Ok(None);
    };
    let Ok(value) = serde_json::from_str::<Value>(payload) else {
        return Ok(None);
    };
    check_cancel(cancelled)?;
    Ok(Some((value, tokens)))
}

fn encode_tree(
    value: &Value,
    tokens: Vec<&str>,
    cancelled: &AtomicBool,
    framed: bool,
) -> Result<Option<Vec<u8>>, i32> {
    let mut encoder = Encoder {
        output: if framed {
            // Start geometric growth at a power of two after reserving the wire header.
            response_buffer(HEADER_BYTES.next_power_of_two() - HEADER_BYTES)
        } else {
            Vec::new()
        },
        max_bytes: MAX_TREE_BYTES + if framed { HEADER_BYTES } else { 0 },
        tokens: tokens.into_iter(),
        nodes: 0,
        cancelled,
    };
    if !encoder.value(value, 0)? || encoder.tokens.next().is_some() {
        return Ok(None);
    }
    Ok(Some(encoder.output))
}

struct Encoder<'a> {
    output: Vec<u8>,
    max_bytes: usize,
    tokens: std::vec::IntoIter<&'a str>,
    nodes: usize,
    cancelled: &'a AtomicBool,
}

impl Encoder<'_> {
    fn value(&mut self, value: &Value, depth: usize) -> Result<bool, i32> {
        check_cancel(self.cancelled)?;
        self.nodes += 1;
        if depth > MAX_DEPTH || self.nodes > MAX_NODES || self.output.len() >= self.max_bytes {
            return Ok(false);
        }
        match value {
            Value::Null => self.output.push(0),
            Value::Bool(false) => self.output.push(1),
            Value::Bool(true) => self.output.push(2),
            Value::String(text) => {
                self.output.push(3);
                if !self.string(text)? {
                    return Ok(false);
                }
            }
            Value::Number(_) => {
                let Some(raw) = self.tokens.next() else {
                    return Ok(false);
                };
                self.output.push(4);
                if !self.string(raw)? {
                    return Ok(false);
                }
            }
            Value::Array(items) => {
                self.output.push(5);
                self.output
                    .extend_from_slice(&(items.len() as u32).to_le_bytes());
                for item in items {
                    if !self.value(item, depth + 1)? {
                        return Ok(false);
                    }
                }
            }
            Value::Object(items) => {
                self.output.push(6);
                self.output
                    .extend_from_slice(&(items.len() as u32).to_le_bytes());
                for (key, item) in items {
                    if !self.string(key)? || !self.value(item, depth + 1)? {
                        return Ok(false);
                    }
                }
            }
        }
        Ok(self.output.len() <= self.max_bytes)
    }

    fn string(&mut self, text: &str) -> Result<bool, i32> {
        let is_ascii = text.is_ascii();
        let units = if is_ascii {
            text.len()
        } else {
            text.encode_utf16().count()
        };
        if units > MAX_FRAME_UNITS || self.output.len() + 4 + units * 2 > self.max_bytes {
            return Ok(false);
        }
        self.output.reserve(4 + units * 2);
        self.output.extend_from_slice(&(units as u32).to_le_bytes());
        if is_ascii {
            push_ascii_as_utf16_le(&mut self.output, text.as_bytes());
            return Ok(true);
        }
        let mut buf = [0u8; 64];
        let mut buf_len = 0usize;
        for (index, unit) in text.encode_utf16().enumerate() {
            if index & 1023 == 0 {
                check_cancel(self.cancelled)?;
            }
            let le = unit.to_le_bytes();
            buf[buf_len] = le[0];
            buf[buf_len + 1] = le[1];
            buf_len += 2;
            if buf_len == buf.len() {
                self.output.extend_from_slice(&buf);
                buf_len = 0;
            }
        }
        if buf_len > 0 {
            self.output.extend_from_slice(&buf[..buf_len]);
        }
        Ok(true)
    }
}
