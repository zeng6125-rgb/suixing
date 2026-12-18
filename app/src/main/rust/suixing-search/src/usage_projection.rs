//! Read-only projection of a pinned, committed JSONL range. No transcript mutation or cache rules.

use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer, check_cancelled, task};
#[cfg(any(unix, test))]
use memchr::memchr_iter;
#[cfg(any(unix, test))]
use serde::de::{self, DeserializeSeed, IgnoredAny, MapAccess, SeqAccess, Visitor};
#[cfg(any(unix, test))]
use serde::{Deserialize, Deserializer};
#[cfg(any(unix, test))]
use std::borrow::Cow;
#[cfg(any(unix, test))]
use std::fmt;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use std::sync::atomic::AtomicBool;

#[cfg(any(unix, test))]
const MAGIC: u32 = 0x3155_5853;
const STATUS_COMPATIBILITY: i32 = 4;
#[cfg(any(unix, test))]
const READ_BYTES: usize = 64 * 1024;
#[cfg(any(unix, test))]
const MAX_LINE_BYTES: usize = 32 * 1024 * 1024;
#[cfg(any(unix, test))]
const MAX_RESPONSE_BYTES: usize = 16 * 1024 * 1024;
#[cfg(any(unix, test))]
const MAX_MESSAGES: u32 = 1_000_000;
#[cfg(any(unix, test))]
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
    let mut projector =
        LineProjector::with_capacity_hint(((end - start) / 8).clamp(256, 128 * 1024) as usize);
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

#[cfg(any(unix, test))]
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

#[cfg(any(unix, test))]
struct LineProjector {
    response: ProjectionResponse,
    line: Vec<u8>,
}

#[cfg(any(unix, test))]
impl LineProjector {
    #[cfg(test)]
    fn new() -> Self {
        Self::with_capacity_hint(256)
    }

    fn with_capacity_hint(capacity_hint: usize) -> Self {
        Self {
            response: ProjectionResponse::with_capacity(capacity_hint),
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

#[cfg(any(unix, test))]
struct ProjectionResponse {
    bytes: Vec<u8>,
    messages: u32,
    assistants: u32,
}

#[cfg(any(unix, test))]
impl ProjectionResponse {
    #[cfg(test)]
    fn new() -> Self {
        Self::with_capacity(256)
    }

    fn with_capacity(capacity: usize) -> Self {
        let mut bytes = Vec::with_capacity(capacity.max(256));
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
            let mut header = [0u8; 32];
            header[0..4].copy_from_slice(&self.messages.to_le_bytes());
            header[4..12].copy_from_slice(&message.timestamp.to_le_bytes());
            header[12..16].copy_from_slice(&message.prompt.to_le_bytes());
            header[16..20].copy_from_slice(&message.completion.to_le_bytes());
            header[20..24].copy_from_slice(&message.reasoning.to_le_bytes());
            header[24..28].copy_from_slice(&message.cached.to_le_bytes());
            header[28..32].copy_from_slice(&(model.len() as u32).to_le_bytes());
            self.bytes.reserve(added);
            self.bytes.extend_from_slice(&header);
            self.bytes.extend_from_slice(model);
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

#[cfg(any(unix, test))]
fn contains_surrogate_escape(bytes: &[u8], cancelled: &AtomicBool) -> Result<bool, i32> {
    let starts = &bytes[..bytes.len().saturating_sub(5)];
    if starts.len() <= READ_BYTES {
        check_cancelled(cancelled)?;
        for slash in memchr_iter(b'\\', starts) {
            let part = &bytes[slash + 1..][..5];
            if part[0] == b'u'
                && part[1].eq_ignore_ascii_case(&b'd')
                && matches!(part[2].to_ascii_lowercase(), b'8'..=b'f')
                && part[3].is_ascii_hexdigit()
                && part[4].is_ascii_hexdigit()
            {
                return Ok(true);
            }
        }
        return Ok(false);
    }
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
#[cfg(any(unix, test))]
struct BorrowedStr<'de>(Cow<'de, str>);

#[cfg(any(unix, test))]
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

#[cfg(any(unix, test))]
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

/// Reject any non-string JSON value while ignoring string contents without allocation.
#[cfg(any(unix, test))]
struct ValidateStringSeed;
#[cfg(any(unix, test))]
impl<'de> DeserializeSeed<'de> for ValidateStringSeed {
    type Value = ();
    fn deserialize<D: Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        struct StringOnlyVisitor;
        impl<'de> Visitor<'de> for StringOnlyVisitor {
            type Value = ();
            fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
                f.write_str("a JSON string")
            }
            #[inline]
            fn visit_borrowed_str<E: de::Error>(self, _: &'de str) -> Result<(), E> {
                Ok(())
            }
            #[inline]
            fn visit_str<E: de::Error>(self, _: &str) -> Result<(), E> {
                Ok(())
            }
            #[inline]
            fn visit_string<E: de::Error>(self, _: String) -> Result<(), E> {
                Ok(())
            }
        }
        deserializer.deserialize_any(StringOnlyVisitor)
    }
}

#[cfg(any(unix, test))]
struct ValidateOptStringSeed;
#[cfg(any(unix, test))]
impl<'de> DeserializeSeed<'de> for ValidateOptStringSeed {
    type Value = ();
    fn deserialize<D: Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        struct OptStringVisitor;
        impl<'de> Visitor<'de> for OptStringVisitor {
            type Value = ();
            fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
                f.write_str("null or a JSON string")
            }
            #[inline]
            fn visit_unit<E: de::Error>(self) -> Result<(), E> {
                Ok(())
            }
            #[inline]
            fn visit_borrowed_str<E: de::Error>(self, _: &'de str) -> Result<(), E> {
                Ok(())
            }
            #[inline]
            fn visit_str<E: de::Error>(self, _: &str) -> Result<(), E> {
                Ok(())
            }
            #[inline]
            fn visit_string<E: de::Error>(self, _: String) -> Result<(), E> {
                Ok(())
            }
        }
        deserializer.deserialize_any(OptStringVisitor)
    }
}

#[cfg(any(unix, test))]
struct ValidateStringSeqSeed;
#[cfg(any(unix, test))]
impl<'de> DeserializeSeed<'de> for ValidateStringSeqSeed {
    type Value = ();
    fn deserialize<D: Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        struct SeqVisitor;
        impl<'de> Visitor<'de> for SeqVisitor {
            type Value = ();
            fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
                f.write_str("a JSON array of strings")
            }
            fn visit_seq<S: SeqAccess<'de>>(self, mut seq: S) -> Result<(), S::Error> {
                let mut count = 0usize;
                while seq.next_element_seed(ValidateStringSeed)?.is_some() {
                    count += 1;
                    if count > MAX_NESTED_ITEMS {
                        return Err(de::Error::custom("nested list budget"));
                    }
                }
                Ok(())
            }
        }
        deserializer.deserialize_seq(SeqVisitor)
    }
}

#[cfg(any(unix, test))]
struct SchemaSeqSeed(SchemaKind);
#[cfg(any(unix, test))]
impl<'de> DeserializeSeed<'de> for SchemaSeqSeed {
    type Value = ();
    fn deserialize<D: Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        struct SeqVisitor(SchemaKind);
        impl<'de> Visitor<'de> for SeqVisitor {
            type Value = ();
            fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
                f.write_str("a stored list")
            }
            fn visit_seq<S: SeqAccess<'de>>(self, mut seq: S) -> Result<(), S::Error> {
                let mut count = 0usize;
                while seq.next_element_seed(SchemaSeed(self.0))?.is_some() {
                    count += 1;
                    if count > MAX_NESTED_ITEMS {
                        return Err(de::Error::custom("nested list budget"));
                    }
                }
                Ok(())
            }
        }
        deserializer.deserialize_seq(SeqVisitor(self.0))
    }
}

#[cfg(any(unix, test))]
struct ProjectedMessageSeed<const KEEP_FIELDS: bool>;

#[cfg(any(unix, test))]
impl<'de, const KEEP_FIELDS: bool> DeserializeSeed<'de> for ProjectedMessageSeed<KEEP_FIELDS> {
    type Value = ProjectedMessage<'de>;

    fn deserialize<D: Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        struct MessageVisitor<const KEEP_FIELDS: bool>;
        impl<'de, const KEEP_FIELDS: bool> Visitor<'de> for MessageVisitor<KEEP_FIELDS> {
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
                // Decode known scalars and validate optional nested payloads in one streaming pass.
                while let Some(key) = map.next_key::<BorrowedStr<'de>>()? {
                    match key.0.as_ref() {
                        "id" => {
                            map.next_value_seed(ValidateStringSeed)?;
                            id = true;
                        }
                        "role" => role = Some(map.next_value::<BorrowedStr<'de>>()?.0),
                        "steer" => steer = map.next_value::<bool>()?,
                        "timestamp" => timestamp = Some(map.next_value::<i64>()?),
                        "model" => {
                            if KEEP_FIELDS {
                                model = map.next_value::<BorrowedStr<'de>>()?.0;
                            } else {
                                map.next_value_seed(ValidateStringSeed)?;
                            }
                        }
                        "promptTokens" => prompt = map.next_value::<i32>()?,
                        "completionTokens" => completion = map.next_value::<i32>()?,
                        "reasoningTokens" => reasoning = map.next_value::<i32>()?,
                        "cachedTokens" => cached = map.next_value::<i32>()?,
                        "text" => map.next_value_seed(ValidateStringSeed)?,
                        "reasoning" | "toolName" | "toolArgs" | "toolOutput" | "toolCallId"
                        | "imageBase64" | "runId" | "traceNote" => {
                            map.next_value_seed(ValidateOptStringSeed)?;
                        }
                        "toolOk" => {
                            let _ = map.next_value::<Option<bool>>()?;
                        }
                        "edited" => {
                            let _ = map.next_value::<bool>()?;
                        }
                        "elapsedMs" | "firstTokenMs" => {
                            let _ = map.next_value::<i64>()?;
                        }
                        "runElapsedMs" => {
                            let _ = map.next_value::<Option<i64>>()?;
                        }
                        "imagesBase64" => map.next_value_seed(ValidateStringSeqSeed)?,
                        "toolCalls" => map.next_value_seed(SchemaSeqSeed(SchemaKind::ToolCall))?,
                        "fileActivities" => {
                            map.next_value_seed(SchemaSeqSeed(SchemaKind::FileActivity))?;
                        }
                        // ChatStore's ignoreUnknownKeys=true remains supported without interpreting future fields.
                        _ => {
                            let _ = map.next_value::<IgnoredAny>()?;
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
        deserializer.deserialize_map(MessageVisitor::<KEEP_FIELDS>)
    }
}

#[cfg(any(unix, test))]
impl<'de> Deserialize<'de> for ProjectedMessage<'de> {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        ProjectedMessageSeed::<true>.deserialize(deserializer)
    }
}

#[cfg(any(unix, test))]
pub(super) fn message_starts_turn(bytes: &[u8], cancelled: &AtomicBool) -> Result<bool, i32> {
    let text = std::str::from_utf8(bytes).map_err(|_| STATUS_COMPATIBILITY)?;
    if contains_surrogate_escape(bytes, cancelled)? {
        return Err(STATUS_COMPATIBILITY);
    }
    let mut de = serde_json::Deserializer::from_str(text);
    let message = ProjectedMessageSeed::<false>
        .deserialize(&mut de)
        .map_err(|_| STATUS_COMPATIBILITY)?;
    de.end().map_err(|_| STATUS_COMPATIBILITY)?;
    Ok(message.role == "user" && !message.steer)
}

#[cfg(any(unix, test))]
#[derive(Clone, Copy)]
enum SchemaKind {
    ToolCall,
    FileActivity,
}

#[cfg(any(unix, test))]
struct SchemaSeed(SchemaKind);
#[cfg(any(unix, test))]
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
                while let Some(key) = map.next_key::<BorrowedStr<'de>>()? {
                    match self.0 {
                        SchemaKind::ToolCall => match key.0.as_ref() {
                            "id" => {
                                map.next_value_seed(ValidateStringSeed)?;
                                required |= 1;
                            }
                            "name" => {
                                map.next_value_seed(ValidateStringSeed)?;
                                required |= 2;
                            }
                            "arguments" => map.next_value_seed(ValidateStringSeed)?,
                            _ => {
                                let _ = map.next_value::<IgnoredAny>()?;
                            }
                        },
                        SchemaKind::FileActivity => match key.0.as_ref() {
                            "path" => {
                                map.next_value_seed(ValidateStringSeed)?;
                                required |= 1;
                            }
                            "kind" => {
                                let kind = map.next_value::<BorrowedStr<'de>>()?;
                                if !matches!(
                                    kind.0.as_ref(),
                                    "CREATED"
                                        | "MODIFIED"
                                        | "DOWNLOADED"
                                        | "DELIVERED"
                                        | "DELETED"
                                        | "MOVED"
                                ) {
                                    return Err(de::Error::custom("incompatible nested field"));
                                }
                                required |= 2;
                            }
                            "addedLines" | "removedLines" => {
                                let _ = map.next_value::<Option<i32>>()?;
                            }
                            "sizeBytes" => {
                                let _ = map.next_value::<Option<i64>>()?;
                            }
                            "description" => map.next_value_seed(ValidateStringSeed)?,
                            "previousPath" => map.next_value_seed(ValidateOptStringSeed)?,
                            _ => {
                                let _ = map.next_value::<IgnoredAny>()?;
                            }
                        },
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

    #[test]
    fn projection_validates_all_optional_nulls_duplicates_nested_and_run_elapsed_ms() {
        let cancelled = AtomicBool::new(false);

        // Full valid payload exercising nullable nulls, escaped keys/strings, nested items, future keys, and duplicate last-wins.
        let full_valid = concat!(
            r#"{"id":"m1","role":"user","role":"assistant","timestamp":10,"timestamp":250,"#,
            r#""model":"gpt-4o","model":"claude-\"sonnet\"\\4","promptTokens":3,"completionTokens":7,"#,
            r#""reasoningTokens":1,"cachedTokens":2,"text":"ok\nline","reasoning":null,"toolName":null,"#,
            r#""toolArgs":null,"toolOutput":null,"toolOk":null,"toolCallId":null,"imageBase64":null,"#,
            r#""imagesBase64":["a","b\\c"],"toolCalls":[{"id":"t1","name":"read","arguments":"{}"}],"#,
            r#""fileActivities":[{"path":"src/main.rs","kind":"CREATED","addedLines":null,"removedLines":0,"sizeBytes":42,"description":"new","previousPath":null}],"#,
            r#""runId":null,"elapsedMs":100,"firstTokenMs":20,"edited":true,"traceNote":"retry","steer":false,"#,
            r#""runElapsedMs":null,"runElapsedMs":9876,"futureUnknown":{"deep":[1,true,null]}}"#
        );
        let resp = push_test_chunks(&[full_valid.as_bytes()], 0, full_valid.len() as u64).unwrap();
        assert_eq!(u32::from_le_bytes(resp[4..8].try_into().unwrap()), 1);
        assert_eq!(u32::from_le_bytes(resp[8..12].try_into().unwrap()), 1);
        assert_eq!(i64::from_le_bytes(resp[24..32].try_into().unwrap()), 250);
        let model_len = u32::from_le_bytes(resp[48..52].try_into().unwrap()) as usize;
        assert_eq!(&resp[52..52 + model_len], br#"claude-"sonnet"\4"#);

        // Null vs missing behavior: missing defaulted non-null fields are valid; explicit null on non-null fields fails.
        let nullable_nulls_ok = br#"{"id":"m2","role":"user","timestamp":1,"runElapsedMs":null,"toolOk":true,"traceNote":null}"#;
        assert!(push_test_chunks(&[nullable_nulls_ok], 0, 1).is_ok());

        let invalid_cases: &[&[u8]] = &[
            // Invalid runElapsedMs type must trigger Kotlin compatibility fallback instead of IgnoredAny.
            br#"{"id":"1","role":"user","timestamp":1,"runElapsedMs":"fast"}"#,
            br#"{"id":"1","role":"user","timestamp":1,"runElapsedMs":12.5}"#,
            // Non-nullable fields must reject explicit null.
            br#"{"id":null,"role":"user","timestamp":1}"#,
            br#"{"id":"1","role":null,"timestamp":1}"#,
            br#"{"id":"1","role":"user","timestamp":null}"#,
            br#"{"id":"1","role":"user","timestamp":1,"text":null}"#,
            br#"{"id":"1","role":"user","timestamp":1,"model":null}"#,
            br#"{"id":"1","role":"user","timestamp":1,"edited":null}"#,
            br#"{"id":"1","role":"user","timestamp":1,"steer":null}"#,
            br#"{"id":"1","role":"user","timestamp":1,"elapsedMs":null}"#,
            br#"{"id":"1","role":"user","timestamp":1,"firstTokenMs":null}"#,
            br#"{"id":"1","role":"user","timestamp":1,"imagesBase64":null}"#,
            br#"{"id":"1","role":"user","timestamp":1,"imagesBase64":[null]}"#,
            br#"{"id":"1","role":"user","timestamp":1,"toolCalls":null}"#,
            br#"{"id":"1","role":"user","timestamp":1,"fileActivities":null}"#,
            // Duplicate key with invalid value (even before or after valid one) must fail.
            br#"{"id":"1","role":"user","timestamp":1,"promptTokens":"bad","promptTokens":5}"#,
            br#"{"id":"1","role":"assistant","timestamp":1,"fileActivities":[{"path":"a","kind":"BOGUS","kind":"CREATED","description":"x"}]}"#,
            // Nested missing required fields.
            br#"{"id":"1","role":"assistant","timestamp":1,"toolCalls":[{"id":"t1"}]}"#,
            br#"{"id":"1","role":"assistant","timestamp":1,"fileActivities":[{"path":"a","description":"d"}]}"#,
            // Escaped lone/paired surrogate fallback (checked on message_starts_turn too).
            br#"{"id":"1","role":"user","timestamp":1,"text":"x\ud83d\ude00"}"#,
        ];
        for raw in invalid_cases {
            let mut single = ProjectionResponse::new();
            assert_eq!(
                single.line(raw, &cancelled),
                Err(STATUS_COMPATIBILITY),
                "expected fallback on {}",
                String::from_utf8_lossy(raw)
            );
            assert_eq!(
                message_starts_turn(raw, &cancelled),
                Err(STATUS_COMPATIBILITY),
                "expected message_starts_turn fallback on {}",
                String::from_utf8_lossy(raw)
            );
        }
    }

    #[test]
    #[ignore]
    fn usage_projection_timing_probe() {
        use std::time::Instant;

        let mut jsonl = Vec::new();
        for i in 0..1000 {
            let line = if i % 2 == 0 {
                format!(
                    "{{\"id\":\"u{i}\",\"role\":\"user\",\"text\":\"question {i}\",\"timestamp\":{}}}\n",
                    1000 + i
                )
            } else {
                format!(
                    "{{\"id\":\"a{i}\",\"role\":\"assistant\",\"model\":\"claude-sonnet-4\",\"promptTokens\":{},\"completionTokens\":{},\"reasoningTokens\":{},\"cachedTokens\":{},\"elapsedMs\":1200,\"firstTokenMs\":150,\"runElapsedMs\":1400,\"text\":\"answer text payload {i}\",\"toolCalls\":[{{\"id\":\"tc{i}\",\"name\":\"read_file\",\"arguments\":\"{{\\\"path\\\":\\\"a.kt\\\"}}\"}}],\"timestamp\":{}}}\n",
                    100 + i,
                    50 + (i % 40),
                    10,
                    20,
                    1000 + i
                )
            };
            jsonl.extend_from_slice(line.as_bytes());
        }
        let start = Instant::now();
        let mut total = 0usize;
        for _ in 0..50 {
            let resp = push_test_chunks(&[&jsonl], 0, jsonl.len() as u64).unwrap();
            total += resp.len();
        }
        let elapsed = start.elapsed();
        println!("usage_projection_timing_probe: 50x1000 msgs bytes={total} elapsed={elapsed:?}");
        assert!(total > 0);
    }
}
