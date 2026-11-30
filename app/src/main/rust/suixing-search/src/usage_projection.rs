//! Read-only projection of a pinned, committed JSONL range. No transcript mutation or cache rules.

use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer, check_cancelled, task};
use memchr::memchr_iter;
use serde::de::{self, DeserializeSeed, MapAccess, SeqAccess, Visitor};
use serde::{Deserialize, Deserializer};
use serde_json::value::RawValue;
use std::borrow::Cow;
use std::fmt;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use std::sync::atomic::AtomicBool;

const MAGIC: u32 = 0x3155_5853;
const STATUS_COMPATIBILITY: i32 = 4;
const READ_BYTES: usize = 64 * 1024;
const MAX_LINE_BYTES: usize = 32 * 1024 * 1024;
const MAX_RESPONSE_BYTES: usize = 16 * 1024 * 1024;
const MAX_MESSAGES: u32 = 1_000_000;
const MAX_NESTED_ITEMS: usize = 65_536;

/// # Safety
/// `fd` is a readable descriptor retained by Kotlin until this synchronous call exits. Rust borrows
/// it without closing it or changing its seek offset. `output` is writable and correctly aligned.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_usage_project(
    id: u64,
    fd: i32,
    start: u64,
    end: u64,
    output: *mut SearchBuffer,
) -> i32 {
    if output.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    // SAFETY: the caller provides this writable output for the duration of the call.
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        })
    };
    if fd < 0 || start > end || end > i64::MAX as u64 {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let cancelled = task(id).ok_or(STATUS_REQUEST_ERROR)?;
        check_cancelled(&cancelled)?;
        // Match the existing Kotlin committed-reader size contract; unsupported spans fall back.
        if end - start > i32::MAX as u64 {
            return Err(STATUS_COMPATIBILITY);
        }
        let bytes = read_project(fd, start, end, &cancelled)?;
        check_cancelled(&cancelled)?;
        let owned = bytes.into_boxed_slice();
        let len = owned.len();
        let data = Box::into_raw(owned) as *mut u8;
        // SAFETY: the caller still owns this output and releases the result with sx_search_free.
        unsafe { output.write(SearchBuffer { data, len }) };
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[cfg(unix)]
fn read_project(fd: i32, start: u64, end: u64, cancelled: &AtomicBool) -> Result<Vec<u8>, i32> {
    use std::fs::File;
    use std::io;
    use std::mem::ManuallyDrop;
    use std::os::fd::FromRawFd;
    use std::os::unix::fs::FileExt;

    // SAFETY: the JNI owner retains this descriptor. ManuallyDrop prevents Rust from closing it.
    let file = ManuallyDrop::new(unsafe { File::from_raw_fd(fd) });
    let meta = file.metadata().map_err(|_| STATUS_REQUEST_ERROR)?;
    if !meta.is_file() || meta.len() < end {
        return Err(STATUS_REQUEST_ERROR);
    }
    if start > 0 && start < end {
        let mut preceding = [0u8; 1];
        file.read_exact_at(&mut preceding, start - 1)
            .map_err(|_| STATUS_REQUEST_ERROR)?;
        if preceding[0] != b'\n' {
            // A supplied mid-line watermark is not native-compatible; Kotlin determines damage.
            return Err(STATUS_COMPATIBILITY);
        }
    }
    let mut projector = LineProjector::new();
    let mut buffer = [0u8; READ_BYTES];
    let mut at = start;
    while at < end {
        check_cancelled(cancelled)?;
        let wanted = (end - at).min(READ_BYTES as u64) as usize;
        let count = match file.read_at(&mut buffer[..wanted], at) {
            Ok(0) => return Err(STATUS_REQUEST_ERROR),
            Ok(count) => count,
            Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
            Err(_) => return Err(STATUS_REQUEST_ERROR),
        };
        projector.feed(&buffer[..count], cancelled)?;
        at += count as u64;
    }
    // Existing readEntries accepts a final nonempty committed line without a trailing LF.
    projector.finish(start, end, cancelled)
}

#[cfg(not(unix))]
fn read_project(_fd: i32, _start: u64, _end: u64, cancelled: &AtomicBool) -> Result<Vec<u8>, i32> {
    check_cancelled(cancelled)?;
    Err(STATUS_COMPATIBILITY)
}

fn extend_line(line: &mut Vec<u8>, bytes: &[u8]) -> Result<(), i32> {
    if line
        .len()
        .checked_add(bytes.len())
        .is_none_or(|size| size > MAX_LINE_BYTES)
    {
        return Err(STATUS_COMPATIBILITY);
    }
    line.extend_from_slice(bytes);
    Ok(())
}

struct LineProjector {
    response: ProjectionResponse,
    line: Vec<u8>,
}

impl LineProjector {
    fn new() -> Self {
        Self {
            response: ProjectionResponse::new(),
            line: Vec::new(),
        }
    }

    fn feed(&mut self, chunk: &[u8], cancelled: &AtomicBool) -> Result<(), i32> {
        let mut part = 0;
        for index in memchr_iter(b'\n', chunk) {
            if self.line.is_empty() {
                self.response.line(&chunk[part..index], cancelled)?;
            } else {
                extend_line(&mut self.line, &chunk[part..index])?;
                self.response.line(&self.line, cancelled)?;
                self.line.clear();
            }
            part = index + 1;
        }
        if part < chunk.len() {
            extend_line(&mut self.line, &chunk[part..])?;
        }
        Ok(())
    }

    fn finish(mut self, start: u64, end: u64, cancelled: &AtomicBool) -> Result<Vec<u8>, i32> {
        self.response.line(&self.line, cancelled)?;
        check_cancelled(cancelled)?;
        Ok(self.response.finish(start, end))
    }
}

struct ProjectionResponse {
    bytes: Vec<u8>,
    messages: u32,
    assistants: u32,
}

impl ProjectionResponse {
    fn new() -> Self {
        let mut bytes = Vec::with_capacity(256);
        bytes.resize(20, 0);
        Self {
            bytes,
            messages: 0,
            assistants: 0,
        }
    }

    fn line(&mut self, bytes: &[u8], cancelled: &AtomicBool) -> Result<(), i32> {
        check_cancelled(cancelled)?;
        if bytes.is_empty() {
            return Ok(());
        }
        if self.messages >= MAX_MESSAGES {
            return Err(STATUS_COMPATIBILITY);
        }
        let text = std::str::from_utf8(bytes).map_err(|_| STATUS_COMPATIBILITY)?;
        // Kotlin's replacement UTF-8 decoder and permissive UTF-16 strings remain authoritative.
        // Conservatively fall back on surrogate escapes, even when a valid pair could be decoded.
        if contains_surrogate_escape(bytes, cancelled)? {
            return Err(STATUS_COMPATIBILITY);
        }
        let message: ProjectedMessage<'_> =
            serde_json::from_str(text).map_err(|_| STATUS_COMPATIBILITY)?;
        check_cancelled(cancelled)?;
        if message.role == "assistant" {
            let model = message.model.as_bytes();
            let added = 32usize
                .checked_add(model.len())
                .ok_or(STATUS_COMPATIBILITY)?;
            if self
                .bytes
                .len()
                .checked_add(added)
                .is_none_or(|size| size > MAX_RESPONSE_BYTES)
            {
                return Err(STATUS_COMPATIBILITY);
            }
            let start = self.bytes.len();
            self.bytes.resize(start + added, 0);
            let out = &mut self.bytes[start..];
            out[0..4].copy_from_slice(&self.messages.to_le_bytes());
            out[4..12].copy_from_slice(&message.timestamp.to_le_bytes());
            out[12..16].copy_from_slice(&message.prompt.to_le_bytes());
            out[16..20].copy_from_slice(&message.completion.to_le_bytes());
            out[20..24].copy_from_slice(&message.reasoning.to_le_bytes());
            out[24..28].copy_from_slice(&message.cached.to_le_bytes());
            out[28..32].copy_from_slice(&(model.len() as u32).to_le_bytes());
            out[32..].copy_from_slice(model);
            self.assistants += 1;
        }
        self.messages += 1;
        Ok(())
    }

    fn finish(mut self, start: u64, end: u64) -> Vec<u8> {
        self.bytes[0..4].copy_from_slice(&MAGIC.to_le_bytes());
        self.bytes[4..8].copy_from_slice(&self.messages.to_le_bytes());
        self.bytes[8..12].copy_from_slice(&self.assistants.to_le_bytes());
        self.bytes[12..20]
            .copy_from_slice(&(if self.messages == 0 { start } else { end }).to_le_bytes());
        self.bytes
    }
}

fn contains_surrogate_escape(bytes: &[u8], cancelled: &AtomicBool) -> Result<bool, i32> {
    let starts = &bytes[..bytes.len().saturating_sub(5)];
    for (index, chunk) in starts.chunks(READ_BYTES).enumerate() {
        check_cancelled(cancelled)?;
        let start = index * READ_BYTES;
        for slash in memchr_iter(b'\\', chunk) {
            let part = &bytes[start + slash + 1..][..5];
            if part[0] == b'u'
                && part[1].eq_ignore_ascii_case(&b'd')
                && matches!(part[2].to_ascii_lowercase(), b'8'..=b'f')
                && part[3].is_ascii_hexdigit()
                && part[4].is_ascii_hexdigit()
            {
                return Ok(true);
            }
        }
    }
    Ok(false)
}

#[cfg(test)]
#[test]
fn surrogate_scan_covers_chunk_boundaries_and_tail() {
    for start in [
        0,
        READ_BYTES - 5,
        READ_BYTES - 1,
        READ_BYTES,
        READ_BYTES + 1,
    ] {
        let mut bytes = vec![b'x'; start];
        bytes.extend_from_slice(br"\udB03");
        let cancelled = AtomicBool::new(false);
        assert_eq!(contains_surrogate_escape(&bytes, &cancelled), Ok(true));
        assert_eq!(
            contains_surrogate_escape(&bytes[..bytes.len() - 1], &cancelled),
            Ok(false)
        );
        bytes[start + 2] = b'c';
        assert_eq!(contains_surrogate_escape(&bytes, &cancelled), Ok(false));
    }
}

/// Borrow unescaped JSON string slices directly from the line buffer; allocate only on escapes.
struct BorrowedStr<'de>(Cow<'de, str>);

impl<'de> Deserialize<'de> for BorrowedStr<'de> {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        struct StrVisitor;
        impl<'de> Visitor<'de> for StrVisitor {
            type Value = Cow<'de, str>;
            fn expecting(&self, formatter: &mut fmt::Formatter) -> fmt::Result {
                formatter.write_str("a string")
            }
            fn visit_borrowed_str<E: de::Error>(self, value: &'de str) -> Result<Self::Value, E> {
                Ok(Cow::Borrowed(value))
            }
            fn visit_str<E: de::Error>(self, value: &str) -> Result<Self::Value, E> {
                Ok(Cow::Owned(value.to_owned()))
            }
            fn visit_string<E: de::Error>(self, value: String) -> Result<Self::Value, E> {
                Ok(Cow::Owned(value))
            }
        }
        deserializer.deserialize_str(StrVisitor).map(Self)
    }
}

struct ProjectedMessage<'de> {
    role: Cow<'de, str>,
    steer: bool,
    timestamp: i64,
    model: Cow<'de, str>,
    prompt: i32,
    completion: i32,
    reasoning: i32,
    cached: i32,
}

impl<'de> Deserialize<'de> for ProjectedMessage<'de> {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        struct MessageVisitor;
        impl<'de> Visitor<'de> for MessageVisitor {
            type Value = ProjectedMessage<'de>;
            fn expecting(&self, formatter: &mut fmt::Formatter) -> fmt::Result {
                formatter.write_str("a stored message")
            }
            fn visit_map<M: MapAccess<'de>>(self, mut map: M) -> Result<Self::Value, M::Error> {
                let mut id = false;
                let mut role = None;
                let mut timestamp = None;
                let mut steer = false;
                let mut model = Cow::Borrowed("");
                let (mut prompt, mut completion, mut reasoning, mut cached) = (0, 0, 0, 0);
                let parse_error = || <M::Error as de::Error>::custom("incompatible message field");
                // RawValue borrows each serialized value. Large text/image/tool bodies are scanned
                // for JSON syntax without materializing owned Strings on unescaped keys or values.
                while let Some((key, raw)) = map.next_entry::<BorrowedStr<'de>, &'de RawValue>()? {
                    let value = raw.get();
                    match key.0.as_ref() {
                        "id" => {
                            if !string(value) {
                                return Err(parse_error());
                            }
                            id = true;
                        }
                        "role" => {
                            if !string(value) {
                                return Err(parse_error());
                            }
                            role = Some(
                                serde_json::from_str::<BorrowedStr<'de>>(value)
                                    .map_err(|_| parse_error())?
                                    .0,
                            );
                        }
                        "steer" => {
                            if !boolean(value) {
                                return Err(parse_error());
                            }
                            steer = value == "true";
                        }
                        "timestamp" => {
                            timestamp =
                                Some(serde_json::from_str(value).map_err(|_| parse_error())?);
                        }
                        "model" => {
                            if !string(value) {
                                return Err(parse_error());
                            }
                            model = serde_json::from_str::<BorrowedStr<'de>>(value)
                                .map_err(|_| parse_error())?
                                .0;
                        }
                        "promptTokens" => {
                            prompt = serde_json::from_str(value).map_err(|_| parse_error())?;
                        }
                        "completionTokens" => {
                            completion = serde_json::from_str(value).map_err(|_| parse_error())?;
                        }
                        "reasoningTokens" => {
                            reasoning = serde_json::from_str(value).map_err(|_| parse_error())?;
                        }
                        "cachedTokens" => {
                            cached = serde_json::from_str(value).map_err(|_| parse_error())?;
                        }
                        other => {
                            if !extra_message_field_valid(other, value) {
                                return Err(parse_error());
                            }
                        }
                    }
                }
                if !id {
                    return Err(de::Error::custom("missing message id"));
                }
                // A missing timestamp invokes Kotlin's clock-valued default, so defer that record.
                Ok(ProjectedMessage {
                    role: role.ok_or_else(|| de::Error::custom("missing role"))?,
                    steer,
                    timestamp: timestamp.ok_or_else(|| de::Error::custom("missing timestamp"))?,
                    model,
                    prompt,
                    completion,
                    reasoning,
                    cached,
                })
            }
        }
        deserializer.deserialize_map(MessageVisitor)
    }
}

pub(super) fn message_starts_turn(bytes: &[u8], cancelled: &AtomicBool) -> Result<bool, i32> {
    let text = std::str::from_utf8(bytes).map_err(|_| STATUS_COMPATIBILITY)?;
    if contains_surrogate_escape(bytes, cancelled)? {
        return Err(STATUS_COMPATIBILITY);
    }
    let message: ProjectedMessage<'_> =
        serde_json::from_str(text).map_err(|_| STATUS_COMPATIBILITY)?;
    Ok(message.role == "user" && !message.steer)
}

fn string(value: &str) -> bool {
    value.starts_with('"')
}
fn optional_string(value: &str) -> bool {
    value == "null" || string(value)
}
fn integer(value: &str) -> bool {
    serde_json::from_str::<i32>(value).is_ok()
}
fn long(value: &str) -> bool {
    serde_json::from_str::<i64>(value).is_ok()
}
fn boolean(value: &str) -> bool {
    matches!(value, "true" | "false")
}

fn extra_message_field_valid(key: &str, value: &str) -> bool {
    match key {
        "text" => string(value),
        "reasoning" | "toolName" | "toolArgs" | "toolOutput" | "toolCallId" | "imageBase64"
        | "runId" | "traceNote" => optional_string(value),
        "toolOk" => value == "null" || boolean(value),
        "edited" => boolean(value),
        "elapsedMs" | "firstTokenMs" => long(value),
        "imagesBase64" => validate_sequence(value, SchemaKind::String),
        "toolCalls" => validate_sequence(value, SchemaKind::ToolCall),
        "fileActivities" => validate_sequence(value, SchemaKind::FileActivity),
        // ChatStore's ignoreUnknownKeys=true remains supported without interpreting future fields.
        _ => true,
    }
}

#[derive(Clone, Copy)]
enum SchemaKind {
    String,
    ToolCall,
    FileActivity,
}

struct SchemaSeed(SchemaKind);
impl<'de> DeserializeSeed<'de> for SchemaSeed {
    type Value = ();
    fn deserialize<D: Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        struct ObjectVisitor(SchemaKind);
        impl<'de> Visitor<'de> for ObjectVisitor {
            type Value = ();
            fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
                f.write_str("a stored metadata object")
            }
            fn visit_map<M: MapAccess<'de>>(self, mut map: M) -> Result<(), M::Error> {
                let mut required = 0u8;
                while let Some((key, raw)) = map.next_entry::<BorrowedStr<'de>, &'de RawValue>()? {
                    let value = raw.get();
                    let valid = match self.0 {
                        SchemaKind::ToolCall => match key.0.as_ref() {
                            "id" => {
                                required |= 1;
                                string(value)
                            }
                            "name" => {
                                required |= 2;
                                string(value)
                            }
                            "arguments" => string(value),
                            _ => true,
                        },
                        SchemaKind::FileActivity => match key.0.as_ref() {
                            "path" => {
                                required |= 1;
                                string(value)
                            }
                            "kind" => {
                                required |= 2;
                                serde_json::from_str::<BorrowedStr<'de>>(value).is_ok_and(|kind| {
                                    matches!(
                                        kind.0.as_ref(),
                                        "CREATED"
                                            | "MODIFIED"
                                            | "DOWNLOADED"
                                            | "DELIVERED"
                                            | "DELETED"
                                            | "MOVED"
                                    )
                                })
                            }
                            "addedLines" | "removedLines" => value == "null" || integer(value),
                            "sizeBytes" => value == "null" || long(value),
                            "description" => string(value),
                            "previousPath" => optional_string(value),
                            _ => true,
                        },
                        SchemaKind::String => false,
                    };
                    if !valid {
                        return Err(de::Error::custom("incompatible nested field"));
                    }
                }
                if required != 3 {
                    return Err(de::Error::custom("missing nested field"));
                }
                Ok(())
            }
        }
        deserializer.deserialize_map(ObjectVisitor(self.0))
    }
}

fn validate_sequence(value: &str, kind: SchemaKind) -> bool {
    struct SequenceVisitor(SchemaKind);
    impl<'de> Visitor<'de> for SequenceVisitor {
        type Value = ();
        fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
            f.write_str("a stored list")
        }
        fn visit_seq<S: SeqAccess<'de>>(self, mut seq: S) -> Result<(), S::Error> {
            let mut count = 0;
            while let Some(raw) = seq.next_element::<&'de RawValue>()? {
                count += 1;
                if count > MAX_NESTED_ITEMS {
                    return Err(de::Error::custom("nested list budget"));
                }
                let valid = if matches!(self.0, SchemaKind::String) {
                    string(raw.get())
                } else {
                    let mut nested = serde_json::Deserializer::from_str(raw.get());
                    SchemaSeed(self.0).deserialize(&mut nested).is_ok() && nested.end().is_ok()
                };
                if !valid {
                    return Err(de::Error::custom("incompatible nested item"));
                }
            }
            Ok(())
        }
    }
    let mut deserializer = serde_json::Deserializer::from_str(value);
    deserializer.deserialize_seq(SequenceVisitor(kind)).is_ok() && deserializer.end().is_ok()
}

#[cfg(test)]
mod projection_tests {
    use super::*;

    fn push_test_chunks(chunks: &[&[u8]], start: u64, end: u64) -> Result<Vec<u8>, i32> {
        let cancelled = AtomicBool::new(false);
        let mut projector = LineProjector::new();
        for chunk in chunks {
            projector.feed(chunk, &cancelled)?;
        }
        projector.finish(start, end, &cancelled)
    }

    #[test]
    fn line_projector_splits_arbitrarily_chunked_jsonl_and_tracks_watermark() {
        let payload = concat!(
            "{\"id\":\"u1\",\"role\":\"user\",\"timestamp\":100}\n",
            "\n",
            "{\"id\":\"a1\",\"role\":\"assistant\",\"model\":\"gpt-5\",\"promptTokens\":12,\"completionTokens\":8,\"reasoningTokens\":2,\"cachedTokens\":3,\"timestamp\":200}"
        )
        .as_bytes();

        for chunk_size in [1usize, 7, 64, READ_BYTES] {
            let chunks: Vec<&[u8]> = payload.chunks(chunk_size).collect();
            let resp = push_test_chunks(&chunks, 50, 50 + payload.len() as u64).unwrap();
            assert_eq!(&resp[0..4], &MAGIC.to_le_bytes());
            assert_eq!(u32::from_le_bytes(resp[4..8].try_into().unwrap()), 2);
            assert_eq!(u32::from_le_bytes(resp[8..12].try_into().unwrap()), 1);
            assert_eq!(
                u64::from_le_bytes(resp[12..20].try_into().unwrap()),
                50 + payload.len() as u64
            );
            assert_eq!(u32::from_le_bytes(resp[20..24].try_into().unwrap()), 1);
            assert_eq!(i64::from_le_bytes(resp[24..32].try_into().unwrap()), 200);
            assert_eq!(i32::from_le_bytes(resp[32..36].try_into().unwrap()), 12);
            assert_eq!(i32::from_le_bytes(resp[36..40].try_into().unwrap()), 8);
            assert_eq!(i32::from_le_bytes(resp[40..44].try_into().unwrap()), 2);
            assert_eq!(i32::from_le_bytes(resp[44..48].try_into().unwrap()), 3);
            assert_eq!(u32::from_le_bytes(resp[48..52].try_into().unwrap()), 5);
            assert_eq!(&resp[52..], b"gpt-5");
        }

        // Empty lines keep watermark anchored at `start`.
        let blank = push_test_chunks(&[b"\n\n"], 77, 79).unwrap();
        assert_eq!(u32::from_le_bytes(blank[4..8].try_into().unwrap()), 0);
        assert_eq!(u64::from_le_bytes(blank[12..20].try_into().unwrap()), 77);
    }

    #[test]
    fn projection_supports_escaped_keys_and_validates_nested_schemas() {
        let line = concat!(
            "{\"id\":\"a1\",\"ro\\u006ce\":\"assistant\",\"\\u006dodel\":\"claude\\\\4\",",
            "\"timestamp\":500,\"promptTokens\":10,\"completionTokens\":5,",
            "\"toolCalls\":[{\"id\":\"tc1\",\"name\":\"read\",\"arguments\":\"{}\"}],",
            "\"fileActivities\":[{\"path\":\"a.rs\",\"kind\":\"MOD\\u0049FIED\",\"description\":\"edit\"}]}"
        )
        .as_bytes();
        let resp = push_test_chunks(&[line], 0, line.len() as u64).unwrap();
        assert_eq!(u32::from_le_bytes(resp[8..12].try_into().unwrap()), 1);
        let model_len = u32::from_le_bytes(resp[48..52].try_into().unwrap()) as usize;
        assert_eq!(&resp[52..52 + model_len], br"claude\4");
    }

    #[test]
    fn projection_rejects_invalid_fields_and_surrogates_with_compatibility_status() {
        let cancelled = AtomicBool::new(false);
        let bad_cases: &[&[u8]] = &[
            br#"{"id":"1","role":"user","timestamp":1,"steer":"yes"}"#,
            br#"{"id":"1","role":"user","timestamp":1,"promptTokens":1.5}"#,
            br#"{"id":"1","role":"user","timestamp":1,"fileActivities":[{"path":"x","kind":"UNKNOWN","description":"d"}]}"#,
            br#"{"id":"1","role":"user"}"#,
            br#"{"id":"1","role":"user","timestamp":1,"text":"hi\ud83d"}"#,
        ];
        for raw in bad_cases {
            let mut resp = ProjectionResponse::new();
            assert_eq!(resp.line(raw, &cancelled), Err(STATUS_COMPATIBILITY));
        }
    }

    #[test]
    fn message_starts_turn_respects_user_role_steer_and_escapes() {
        let cancelled = AtomicBool::new(false);
        assert_eq!(
            message_starts_turn(
                br#"{"id":"1","role":"user","steer":false,"timestamp":1}"#,
                &cancelled
            ),
            Ok(true)
        );
        assert_eq!(
            message_starts_turn(
                br#"{"id":"2","role":"us\u0065r","steer":false,"timestamp":2}"#,
                &cancelled
            ),
            Ok(true)
        );
        assert_eq!(
            message_starts_turn(
                br#"{"id":"3","role":"user","steer":true,"timestamp":3}"#,
                &cancelled
            ),
            Ok(false)
        );
        assert_eq!(
            message_starts_turn(
                br#"{"id":"4","role":"assistant","timestamp":4}"#,
                &cancelled
            ),
            Ok(false)
        );
    }
}
