//! Direct zero-DOM `StoredMessage` JSONL decode and encode for `ChatStore` / `NativeChatLog`.
//!
//! - Decode: single-pass `serde::Deserialize` visitor over a JSONL line directly into a compact
//!   bitmask + little-endian binary record (UTF-16LE strings, raw primitives), bypassing
//!   `serde_json::Value`, `NativeJsonTree`, `JsonObject`, and `kotlinx.serialization` tree decode.
//! - Encode: direct UTF-16 -> UTF-8 JSONL encoder emitting exact `kotlinx.serialization`
//!   (`encodeDefaults = true`) field order, escaping, and unpaired-surrogate `?` replacement.

use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer};
#[cfg(any(unix, test))]
use crate::STATUS_CANCELLED;
#[cfg(any(unix, test))]
use memchr::memchr_iter;
#[cfg(any(unix, test))]
use serde::de::{self, DeserializeSeed, IgnoredAny, MapAccess, SeqAccess, Visitor};
#[cfg(any(unix, test))]
use std::borrow::Cow;
use std::ffi::c_void;
#[cfg(any(unix, test))]
use std::fmt;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use std::slice;
#[cfg(any(unix, test))]
use std::sync::atomic::{AtomicBool, Ordering};

const MAX_ARRAY_ITEMS: usize = 65_536;
const MAX_ENCODE_MESSAGES: usize = 262_144;
const MAX_ENCODE_OUTPUT_BYTES: usize = 64 * 1024 * 1024;

#[cfg(any(unix, test))]
mod decode {
    use super::*;

    const MAX_TYPED_LINE_BYTES: usize = 8 * 1024 * 1024;
    const SURROGATE_SCAN_CHUNK: usize = 64 * 1024;

    // Bitmask for `mode == 2` typed binary `StoredMessage` records.
    pub(super) const BIT_TEXT: u32 = 1 << 0;
    pub(super) const BIT_REASONING: u32 = 1 << 1;
    pub(super) const BIT_TOOL_NAME: u32 = 1 << 2;
    pub(super) const BIT_TOOL_ARGS: u32 = 1 << 3;
    pub(super) const BIT_TOOL_OUTPUT: u32 = 1 << 4;
    pub(super) const BIT_TOOL_OK_PRESENT: u32 = 1 << 5;
    pub(super) const BIT_TOOL_OK_TRUE: u32 = 1 << 6;
    pub(super) const BIT_TOOL_CALL_ID: u32 = 1 << 7;
    pub(super) const BIT_IMAGE_BASE64: u32 = 1 << 8;
    pub(super) const BIT_IMAGES_BASE64: u32 = 1 << 9;
    pub(super) const BIT_TOOL_CALLS: u32 = 1 << 10;
    pub(super) const BIT_RUN_ID: u32 = 1 << 11;
    pub(super) const BIT_MODEL: u32 = 1 << 12;
    pub(super) const BIT_PROMPT_TOKENS: u32 = 1 << 13;
    pub(super) const BIT_COMPLETION_TOKENS: u32 = 1 << 14;
    pub(super) const BIT_REASONING_TOKENS: u32 = 1 << 15;
    pub(super) const BIT_CACHED_TOKENS: u32 = 1 << 16;
    pub(super) const BIT_ELAPSED_MS: u32 = 1 << 17;
    pub(super) const BIT_FIRST_TOKEN_MS: u32 = 1 << 18;
    pub(super) const BIT_EDITED_TRUE: u32 = 1 << 19;
    pub(super) const BIT_TRACE_NOTE: u32 = 1 << 20;
    pub(super) const BIT_STEER_TRUE: u32 = 1 << 21;
    pub(super) const BIT_FILE_ACTIVITIES: u32 = 1 << 22;
    pub(super) const BIT_RUN_ELAPSED_MS: u32 = 1 << 23;

    // Bitmask for `FileActivity` binary sub-record.
    const FA_BIT_ADDED_LINES: u8 = 1 << 3;
    const FA_BIT_REMOVED_LINES: u8 = 1 << 4;
    const FA_BIT_SIZE_BYTES: u8 = 1 << 5;
    const FA_BIT_DESCRIPTION: u8 = 1 << 6;
    const FA_BIT_PREVIOUS_PATH: u8 = 1 << 7;

#[inline]
fn check_cancel(cancelled: &AtomicBool) -> Result<(), i32> {
    if cancelled.load(Ordering::Acquire) {
        Err(STATUS_CANCELLED)
    } else {
        Ok(())
    }
}

fn contains_surrogate_escape(bytes: &[u8], cancelled: &AtomicBool) -> Result<bool, i32> {
    let starts = &bytes[..bytes.len().saturating_sub(5)];
    for (index, chunk) in starts.chunks(SURROGATE_SCAN_CHUNK).enumerate() {
        check_cancel(cancelled)?;
        let base = index * SURROGATE_SCAN_CHUNK;
        for slash in memchr_iter(b'\\', chunk) {
            let part = &bytes[base + slash + 1..][..5];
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

struct ParseState<'c> {
    cancelled: &'c AtomicBool,
    steps: usize,
    stop: Option<i32>,
}

impl<'c> ParseState<'c> {
    #[inline]
    fn new(cancelled: &'c AtomicBool) -> Self {
        Self {
            cancelled,
            steps: 0,
            stop: None,
        }
    }

    #[inline]
    fn tick<E: de::Error>(&mut self) -> Result<(), E> {
        if self.steps & 31 == 0
            && let Err(status) = check_cancel(self.cancelled)
        {
            self.stop = Some(status);
            return Err(de::Error::custom("cancelled"));
        }
        self.steps += 1;
        Ok(())
    }
}

struct CowStrSeed<'a, 'c>(&'a mut ParseState<'c>);

impl<'de> DeserializeSeed<'de> for CowStrSeed<'_, '_> {
    type Value = Cow<'de, str>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        self.0.tick()?;
        deserializer.deserialize_str(self)
    }
}

impl<'de> Visitor<'de> for CowStrSeed<'_, '_> {
    type Value = Cow<'de, str>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("string")
    }

    #[inline]
    fn visit_borrowed_str<E: de::Error>(self, v: &'de str) -> Result<Self::Value, E> {
        Ok(Cow::Borrowed(v))
    }

    #[inline]
    fn visit_str<E: de::Error>(self, v: &str) -> Result<Self::Value, E> {
        Ok(Cow::Owned(v.to_owned()))
    }
}

struct OptCowStrSeed<'a, 'c>(&'a mut ParseState<'c>);

impl<'de> DeserializeSeed<'de> for OptCowStrSeed<'_, '_> {
    type Value = Option<Cow<'de, str>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        self.0.tick()?;
        deserializer.deserialize_option(self)
    }
}

impl<'de> Visitor<'de> for OptCowStrSeed<'_, '_> {
    type Value = Option<Cow<'de, str>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("optional string")
    }

    #[inline]
    fn visit_none<E: de::Error>(self) -> Result<Self::Value, E> {
        Ok(None)
    }

    #[inline]
    fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
        Ok(None)
    }

    #[inline]
    fn visit_some<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        CowStrSeed(self.0).deserialize(deserializer).map(Some)
    }
}

struct StrictBoolSeed;

impl<'de> DeserializeSeed<'de> for StrictBoolSeed {
    type Value = bool;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_bool(self)
    }
}

impl Visitor<'_> for StrictBoolSeed {
    type Value = bool;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("bool")
    }

    #[inline]
    fn visit_bool<E: de::Error>(self, v: bool) -> Result<Self::Value, E> {
        Ok(v)
    }
}

struct OptBoolSeed;

impl<'de> DeserializeSeed<'de> for OptBoolSeed {
    type Value = Option<bool>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_option(self)
    }
}

impl<'de> Visitor<'de> for OptBoolSeed {
    type Value = Option<bool>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("optional bool")
    }

    #[inline]
    fn visit_none<E: de::Error>(self) -> Result<Self::Value, E> {
        Ok(None)
    }

    #[inline]
    fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
        Ok(None)
    }

    #[inline]
    fn visit_some<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        StrictBoolSeed.deserialize(deserializer).map(Some)
    }
}

struct StrictI32Seed;

impl<'de> DeserializeSeed<'de> for StrictI32Seed {
    type Value = i32;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_i32(self)
    }
}

impl Visitor<'_> for StrictI32Seed {
    type Value = i32;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("32-bit integer")
    }

    #[inline]
    fn visit_i64<E: de::Error>(self, v: i64) -> Result<Self::Value, E> {
        i32::try_from(v).map_err(|_| E::custom("i32 out of range"))
    }

    #[inline]
    fn visit_u64<E: de::Error>(self, v: u64) -> Result<Self::Value, E> {
        i32::try_from(v).map_err(|_| E::custom("i32 out of range"))
    }
}

struct OptI32Seed;

impl<'de> DeserializeSeed<'de> for OptI32Seed {
    type Value = Option<i32>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_option(self)
    }
}

impl<'de> Visitor<'de> for OptI32Seed {
    type Value = Option<i32>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("optional 32-bit integer")
    }

    #[inline]
    fn visit_none<E: de::Error>(self) -> Result<Self::Value, E> {
        Ok(None)
    }

    #[inline]
    fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
        Ok(None)
    }

    #[inline]
    fn visit_some<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        StrictI32Seed.deserialize(deserializer).map(Some)
    }
}

struct StrictI64Seed;

impl<'de> DeserializeSeed<'de> for StrictI64Seed {
    type Value = i64;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_i64(self)
    }
}

impl Visitor<'_> for StrictI64Seed {
    type Value = i64;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("64-bit integer")
    }

    #[inline]
    fn visit_i64<E: de::Error>(self, v: i64) -> Result<Self::Value, E> {
        Ok(v)
    }

    #[inline]
    fn visit_u64<E: de::Error>(self, v: u64) -> Result<Self::Value, E> {
        i64::try_from(v).map_err(|_| E::custom("i64 out of range"))
    }
}

struct OptI64Seed;

impl<'de> DeserializeSeed<'de> for OptI64Seed {
    type Value = Option<i64>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_option(self)
    }
}

impl<'de> Visitor<'de> for OptI64Seed {
    type Value = Option<i64>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("optional 64-bit integer")
    }

    #[inline]
    fn visit_none<E: de::Error>(self) -> Result<Self::Value, E> {
        Ok(None)
    }

    #[inline]
    fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
        Ok(None)
    }

    #[inline]
    fn visit_some<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        StrictI64Seed.deserialize(deserializer).map(Some)
    }
}

struct StrListSeed<'a, 'c>(&'a mut ParseState<'c>);

impl<'de> DeserializeSeed<'de> for StrListSeed<'_, '_> {
    type Value = Vec<Cow<'de, str>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        self.0.tick()?;
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for StrListSeed<'_, '_> {
    type Value = Vec<Cow<'de, str>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("string array")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        let mut out = Vec::with_capacity(seq.size_hint().unwrap_or(0).min(16));
        while let Some(item) = seq.next_element_seed(CowStrSeed(self.0))? {
            if out.len() >= MAX_ARRAY_ITEMS {
                return Err(de::Error::custom("too many images"));
            }
            out.push(item);
        }
        Ok(out)
    }
}

struct ToolCallWire<'de> {
    id: Cow<'de, str>,
    name: Cow<'de, str>,
    arguments: Cow<'de, str>,
}

struct ToolCallSeed<'a, 'c>(&'a mut ParseState<'c>);

impl<'de> DeserializeSeed<'de> for ToolCallSeed<'_, '_> {
    type Value = ToolCallWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        self.0.tick()?;
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ToolCallSeed<'_, '_> {
    type Value = ToolCallWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("StoredToolCall object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut id: Option<Cow<'de, str>> = None;
        let mut name: Option<Cow<'de, str>> = None;
        let mut arguments: Option<Cow<'de, str>> = None;
        while let Some(key) = map.next_key_seed(CowStrSeed(self.0))? {
            match key.as_ref() {
                "id" => {
                    if seen & 1 != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1;
                    id = Some(map.next_value_seed(CowStrSeed(self.0))?);
                }
                "name" => {
                    if seen & 2 != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 2;
                    name = Some(map.next_value_seed(CowStrSeed(self.0))?);
                }
                "arguments" => {
                    if seen & 4 != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 4;
                    arguments = Some(map.next_value_seed(CowStrSeed(self.0))?);
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }
        Ok(ToolCallWire {
            id: id.ok_or_else(|| de::Error::custom("missing id"))?,
            name: name.ok_or_else(|| de::Error::custom("missing name"))?,
            arguments: arguments.unwrap_or(Cow::Borrowed("{}")),
        })
    }
}

struct ToolCallListSeed<'a, 'c>(&'a mut ParseState<'c>);

impl<'de> DeserializeSeed<'de> for ToolCallListSeed<'_, '_> {
    type Value = Vec<ToolCallWire<'de>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        self.0.tick()?;
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for ToolCallListSeed<'_, '_> {
    type Value = Vec<ToolCallWire<'de>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("toolCalls array")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        let mut out = Vec::with_capacity(seq.size_hint().unwrap_or(0).min(16));
        while let Some(item) = seq.next_element_seed(ToolCallSeed(self.0))? {
            if out.len() >= MAX_ARRAY_ITEMS {
                return Err(de::Error::custom("too many toolCalls"));
            }
            out.push(item);
        }
        Ok(out)
    }
}

struct FileActivityWire<'de> {
    path: Cow<'de, str>,
    kind: u8,
    added_lines: Option<i32>,
    removed_lines: Option<i32>,
    size_bytes: Option<i64>,
    description: Cow<'de, str>,
    previous_path: Option<Cow<'de, str>>,
}

struct FileActivitySeed<'a, 'c>(&'a mut ParseState<'c>);

impl<'de> DeserializeSeed<'de> for FileActivitySeed<'_, '_> {
    type Value = FileActivityWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        self.0.tick()?;
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for FileActivitySeed<'_, '_> {
    type Value = FileActivityWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("FileActivity object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut path: Option<Cow<'de, str>> = None;
        let mut kind: Option<u8> = None;
        let mut added_lines: Option<i32> = None;
        let mut removed_lines: Option<i32> = None;
        let mut size_bytes: Option<i64> = None;
        let mut description: Cow<'de, str> = Cow::Borrowed("");
        let mut previous_path: Option<Cow<'de, str>> = None;
        while let Some(key) = map.next_key_seed(CowStrSeed(self.0))? {
            match key.as_ref() {
                "path" => {
                    if seen & (1 << 0) != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 0;
                    path = Some(map.next_value_seed(CowStrSeed(self.0))?);
                }
                "kind" => {
                    if seen & (1 << 1) != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 1;
                    let raw = map.next_value_seed(CowStrSeed(self.0))?;
                    let code = match raw.as_ref() {
                        "CREATED" => 0,
                        "MODIFIED" => 1,
                        "DOWNLOADED" => 2,
                        "DELIVERED" => 3,
                        "DELETED" => 4,
                        "MOVED" => 5,
                        _ => return Err(de::Error::custom("unknown FileActivityKind")),
                    };
                    kind = Some(code);
                }
                "addedLines" => {
                    if seen & (1 << 2) != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 2;
                    added_lines = map.next_value_seed(OptI32Seed)?;
                }
                "removedLines" => {
                    if seen & (1 << 3) != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 3;
                    removed_lines = map.next_value_seed(OptI32Seed)?;
                }
                "sizeBytes" => {
                    if seen & (1 << 4) != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 4;
                    size_bytes = map.next_value_seed(OptI64Seed)?;
                }
                "description" => {
                    if seen & (1 << 5) != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 5;
                    description = map.next_value_seed(CowStrSeed(self.0))?;
                }
                "previousPath" => {
                    if seen & (1 << 6) != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 6;
                    previous_path = map.next_value_seed(OptCowStrSeed(self.0))?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }
        Ok(FileActivityWire {
            path: path.ok_or_else(|| de::Error::custom("missing path"))?,
            kind: kind.ok_or_else(|| de::Error::custom("missing kind"))?,
            added_lines,
            removed_lines,
            size_bytes,
            description,
            previous_path,
        })
    }
}

struct FileActivityListSeed<'a, 'c>(&'a mut ParseState<'c>);

impl<'de> DeserializeSeed<'de> for FileActivityListSeed<'_, '_> {
    type Value = Vec<FileActivityWire<'de>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        self.0.tick()?;
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for FileActivityListSeed<'_, '_> {
    type Value = Vec<FileActivityWire<'de>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("fileActivities array")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        let mut out = Vec::with_capacity(seq.size_hint().unwrap_or(0).min(16));
        while let Some(item) = seq.next_element_seed(FileActivitySeed(self.0))? {
            if out.len() >= MAX_ARRAY_ITEMS {
                return Err(de::Error::custom("too many fileActivities"));
            }
            out.push(item);
        }
        Ok(out)
    }
}

struct StoredMessageWire<'de> {
    id: Cow<'de, str>,
    role: Cow<'de, str>,
    text: Cow<'de, str>,
    reasoning: Option<Cow<'de, str>>,
    tool_name: Option<Cow<'de, str>>,
    tool_args: Option<Cow<'de, str>>,
    tool_output: Option<Cow<'de, str>>,
    tool_ok: Option<bool>,
    tool_call_id: Option<Cow<'de, str>>,
    image_base64: Option<Cow<'de, str>>,
    images_base64: Vec<Cow<'de, str>>,
    tool_calls: Vec<ToolCallWire<'de>>,
    run_id: Option<Cow<'de, str>>,
    model: Cow<'de, str>,
    prompt_tokens: i32,
    completion_tokens: i32,
    reasoning_tokens: i32,
    cached_tokens: i32,
    elapsed_ms: i64,
    first_token_ms: i64,
    edited: bool,
    trace_note: Option<Cow<'de, str>>,
    steer: bool,
    timestamp: i64,
    file_activities: Vec<FileActivityWire<'de>>,
    run_elapsed_ms: Option<i64>,
}

struct StoredMessageSeed<'a, 'c>(&'a mut ParseState<'c>);

impl<'de> DeserializeSeed<'de> for StoredMessageSeed<'_, '_> {
    type Value = StoredMessageWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        self.0.tick()?;
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for StoredMessageSeed<'_, '_> {
    type Value = StoredMessageWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("StoredMessage object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u32;
        let mut id: Option<Cow<'de, str>> = None;
        let mut role: Option<Cow<'de, str>> = None;
        let mut text: Cow<'de, str> = Cow::Borrowed("");
        let mut reasoning: Option<Cow<'de, str>> = None;
        let mut tool_name: Option<Cow<'de, str>> = None;
        let mut tool_args: Option<Cow<'de, str>> = None;
        let mut tool_output: Option<Cow<'de, str>> = None;
        let mut tool_ok: Option<bool> = None;
        let mut tool_call_id: Option<Cow<'de, str>> = None;
        let mut image_base64: Option<Cow<'de, str>> = None;
        let mut images_base64: Vec<Cow<'de, str>> = Vec::new();
        let mut tool_calls: Vec<ToolCallWire<'de>> = Vec::new();
        let mut run_id: Option<Cow<'de, str>> = None;
        let mut model: Cow<'de, str> = Cow::Borrowed("");
        let mut prompt_tokens = 0i32;
        let mut completion_tokens = 0i32;
        let mut reasoning_tokens = 0i32;
        let mut cached_tokens = 0i32;
        let mut elapsed_ms = 0i64;
        let mut first_token_ms = 0i64;
        let mut edited = false;
        let mut trace_note: Option<Cow<'de, str>> = None;
        let mut steer = false;
        let mut timestamp: Option<i64> = None;
        let mut file_activities: Vec<FileActivityWire<'de>> = Vec::new();
        let mut run_elapsed_ms: Option<i64> = None;

        macro_rules! mark {
            ($bit:expr) => {{
                let mask: u32 = 1u32 << $bit;
                if seen & mask != 0 {
                    return Err(de::Error::custom("duplicate key"));
                }
                seen |= mask;
            }};
        }

        while let Some(key) = map.next_key_seed(CowStrSeed(self.0))? {
            match key.as_ref() {
                "id" => {
                    mark!(0);
                    id = Some(map.next_value_seed(CowStrSeed(self.0))?);
                }
                "role" => {
                    mark!(1);
                    role = Some(map.next_value_seed(CowStrSeed(self.0))?);
                }
                "text" => {
                    mark!(2);
                    text = map.next_value_seed(CowStrSeed(self.0))?;
                }
                "reasoning" => {
                    mark!(3);
                    reasoning = map.next_value_seed(OptCowStrSeed(self.0))?;
                }
                "toolName" => {
                    mark!(4);
                    tool_name = map.next_value_seed(OptCowStrSeed(self.0))?;
                }
                "toolArgs" => {
                    mark!(5);
                    tool_args = map.next_value_seed(OptCowStrSeed(self.0))?;
                }
                "toolOutput" => {
                    mark!(6);
                    tool_output = map.next_value_seed(OptCowStrSeed(self.0))?;
                }
                "toolOk" => {
                    mark!(7);
                    tool_ok = map.next_value_seed(OptBoolSeed)?;
                }
                "toolCallId" => {
                    mark!(8);
                    tool_call_id = map.next_value_seed(OptCowStrSeed(self.0))?;
                }
                "imageBase64" => {
                    mark!(9);
                    image_base64 = map.next_value_seed(OptCowStrSeed(self.0))?;
                }
                "imagesBase64" => {
                    mark!(10);
                    images_base64 = map.next_value_seed(StrListSeed(self.0))?;
                }
                "toolCalls" => {
                    mark!(11);
                    tool_calls = map.next_value_seed(ToolCallListSeed(self.0))?;
                }
                "runId" => {
                    mark!(12);
                    run_id = map.next_value_seed(OptCowStrSeed(self.0))?;
                }
                "model" => {
                    mark!(13);
                    model = map.next_value_seed(CowStrSeed(self.0))?;
                }
                "promptTokens" => {
                    mark!(14);
                    prompt_tokens = map.next_value_seed(StrictI32Seed)?;
                }
                "completionTokens" => {
                    mark!(15);
                    completion_tokens = map.next_value_seed(StrictI32Seed)?;
                }
                "reasoningTokens" => {
                    mark!(16);
                    reasoning_tokens = map.next_value_seed(StrictI32Seed)?;
                }
                "cachedTokens" => {
                    mark!(17);
                    cached_tokens = map.next_value_seed(StrictI32Seed)?;
                }
                "elapsedMs" => {
                    mark!(18);
                    elapsed_ms = map.next_value_seed(StrictI64Seed)?;
                }
                "firstTokenMs" => {
                    mark!(19);
                    first_token_ms = map.next_value_seed(StrictI64Seed)?;
                }
                "edited" => {
                    mark!(20);
                    edited = map.next_value_seed(StrictBoolSeed)?;
                }
                "traceNote" => {
                    mark!(21);
                    trace_note = map.next_value_seed(OptCowStrSeed(self.0))?;
                }
                "steer" => {
                    mark!(22);
                    steer = map.next_value_seed(StrictBoolSeed)?;
                }
                "timestamp" => {
                    mark!(23);
                    timestamp = Some(map.next_value_seed(StrictI64Seed)?);
                }
                "fileActivities" => {
                    mark!(24);
                    file_activities = map.next_value_seed(FileActivityListSeed(self.0))?;
                }
                "runElapsedMs" => {
                    mark!(25);
                    run_elapsed_ms = map.next_value_seed(OptI64Seed)?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }

        // `timestamp` has a dynamic `System.currentTimeMillis()` default in Kotlin; when absent,
        // fall back to Kotlin so its wall-clock default is evaluated identically.
        Ok(StoredMessageWire {
            id: id.ok_or_else(|| de::Error::custom("missing id"))?,
            role: role.ok_or_else(|| de::Error::custom("missing role"))?,
            text,
            reasoning,
            tool_name,
            tool_args,
            tool_output,
            tool_ok,
            tool_call_id,
            image_base64,
            images_base64,
            tool_calls,
            run_id,
            model,
            prompt_tokens,
            completion_tokens,
            reasoning_tokens,
            cached_tokens,
            elapsed_ms,
            first_token_ms,
            edited,
            trace_note,
            steer,
            timestamp: timestamp.ok_or_else(|| de::Error::custom("missing timestamp"))?,
            file_activities,
            run_elapsed_ms,
        })
    }
}

#[inline]
fn utf16_len(text: &str) -> usize {
    if text.is_ascii() {
        text.len()
    } else {
        text.encode_utf16().count()
    }
}

fn push_str_u16(output: &mut Vec<u8>, text: &str, limit_end: usize) -> bool {
    let units = utf16_len(text);
    let added = match units.checked_mul(2).and_then(|n| n.checked_add(4)) {
        Some(n) => n,
        None => return false,
    };
    if output.len().checked_add(added).is_none_or(|n| n > limit_end) {
        return false;
    }
    output.extend_from_slice(&(units as u32).to_le_bytes());
    if text.is_ascii() {
        let start = output.len();
        output.resize(start + units * 2, 0);
        for (dst, &b) in output[start..].chunks_exact_mut(2).zip(text.as_bytes()) {
            dst[0] = b;
        }
        return true;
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
    true
}

#[inline]
fn push_bytes_bounded(output: &mut Vec<u8>, bytes: &[u8], limit_end: usize) -> bool {
    if output
        .len()
        .checked_add(bytes.len())
        .is_none_or(|n| n > limit_end)
    {
        return false;
    }
    output.extend_from_slice(bytes);
    true
}

/// Single-pass zero-DOM `StoredMessage` JSONL line decoder into the compact `mode == 2`
/// binary format. Returns `Ok(false)` (leaving `output` truncated to its entry length) for any
/// compatibility or diagnostic case so the caller falls back to the exact Kotlin decoder.
pub(crate) fn decode_stored_message_into(
    line: &str,
    cancelled: &AtomicBool,
    output: &mut Vec<u8>,
    max_payload_bytes: usize,
) -> Result<bool, i32> {
    check_cancel(cancelled)?;
    if line.len() > MAX_TYPED_LINE_BYTES {
        return Ok(false);
    }
    if contains_surrogate_escape(line.as_bytes(), cancelled)? {
        return Ok(false);
    }
    let mut state = ParseState::new(cancelled);
    let mut de = serde_json::Deserializer::from_str(line);
    let parsed = StoredMessageSeed(&mut state).deserialize(&mut de);
    if let Some(status) = state.stop {
        return Err(status);
    }
    let msg = match parsed {
        Ok(value) if de.end().is_ok() => value,
        _ => return Ok(false),
    };
    check_cancel(cancelled)?;

    let start = output.len();
    let Some(limit_end) = start.checked_add(max_payload_bytes) else {
        return Ok(false);
    };

    let mut presence = 0u32;
    if !msg.text.is_empty() {
        presence |= BIT_TEXT;
    }
    if msg.reasoning.is_some() {
        presence |= BIT_REASONING;
    }
    if msg.tool_name.is_some() {
        presence |= BIT_TOOL_NAME;
    }
    if msg.tool_args.is_some() {
        presence |= BIT_TOOL_ARGS;
    }
    if msg.tool_output.is_some() {
        presence |= BIT_TOOL_OUTPUT;
    }
    if let Some(ok) = msg.tool_ok {
        presence |= BIT_TOOL_OK_PRESENT;
        if ok {
            presence |= BIT_TOOL_OK_TRUE;
        }
    }
    if msg.tool_call_id.is_some() {
        presence |= BIT_TOOL_CALL_ID;
    }
    if msg.image_base64.is_some() {
        presence |= BIT_IMAGE_BASE64;
    }
    if !msg.images_base64.is_empty() {
        presence |= BIT_IMAGES_BASE64;
    }
    if !msg.tool_calls.is_empty() {
        presence |= BIT_TOOL_CALLS;
    }
    if msg.run_id.is_some() {
        presence |= BIT_RUN_ID;
    }
    if !msg.model.is_empty() {
        presence |= BIT_MODEL;
    }
    if msg.prompt_tokens != 0 {
        presence |= BIT_PROMPT_TOKENS;
    }
    if msg.completion_tokens != 0 {
        presence |= BIT_COMPLETION_TOKENS;
    }
    if msg.reasoning_tokens != 0 {
        presence |= BIT_REASONING_TOKENS;
    }
    if msg.cached_tokens != 0 {
        presence |= BIT_CACHED_TOKENS;
    }
    if msg.elapsed_ms != 0 {
        presence |= BIT_ELAPSED_MS;
    }
    if msg.first_token_ms != 0 {
        presence |= BIT_FIRST_TOKEN_MS;
    }
    if msg.edited {
        presence |= BIT_EDITED_TRUE;
    }
    if msg.trace_note.is_some() {
        presence |= BIT_TRACE_NOTE;
    }
    if msg.steer {
        presence |= BIT_STEER_TRUE;
    }
    if !msg.file_activities.is_empty() {
        presence |= BIT_FILE_ACTIVITIES;
    }
    if msg.run_elapsed_ms.is_some() {
        presence |= BIT_RUN_ELAPSED_MS;
    }

    let ok = (|| -> bool {
        if !push_bytes_bounded(output, &presence.to_le_bytes(), limit_end) {
            return false;
        }
        if !push_str_u16(output, &msg.id, limit_end)
            || !push_str_u16(output, &msg.role, limit_end)
            || !push_bytes_bounded(output, &msg.timestamp.to_le_bytes(), limit_end)
        {
            return false;
        }
        if !msg.text.is_empty() && !push_str_u16(output, &msg.text, limit_end) {
            return false;
        }
        if let Some(ref v) = msg.reasoning
            && !push_str_u16(output, v, limit_end)
        {
            return false;
        }
        if let Some(ref v) = msg.tool_name
            && !push_str_u16(output, v, limit_end)
        {
            return false;
        }
        if let Some(ref v) = msg.tool_args
            && !push_str_u16(output, v, limit_end)
        {
            return false;
        }
        if let Some(ref v) = msg.tool_output
            && !push_str_u16(output, v, limit_end)
        {
            return false;
        }
        if let Some(ref v) = msg.tool_call_id
            && !push_str_u16(output, v, limit_end)
        {
            return false;
        }
        if let Some(ref v) = msg.image_base64
            && !push_str_u16(output, v, limit_end)
        {
            return false;
        }
        if !msg.images_base64.is_empty() {
            if !push_bytes_bounded(
                output,
                &(msg.images_base64.len() as u32).to_le_bytes(),
                limit_end,
            ) {
                return false;
            }
            for image in &msg.images_base64 {
                if !push_str_u16(output, image, limit_end) {
                    return false;
                }
            }
        }
        if !msg.tool_calls.is_empty() {
            if !push_bytes_bounded(
                output,
                &(msg.tool_calls.len() as u32).to_le_bytes(),
                limit_end,
            ) {
                return false;
            }
            for call in &msg.tool_calls {
                if !push_str_u16(output, &call.id, limit_end)
                    || !push_str_u16(output, &call.name, limit_end)
                    || !push_str_u16(output, &call.arguments, limit_end)
                {
                    return false;
                }
            }
        }
        if let Some(ref v) = msg.run_id
            && !push_str_u16(output, v, limit_end)
        {
            return false;
        }
        if !msg.model.is_empty() && !push_str_u16(output, &msg.model, limit_end) {
            return false;
        }
        if msg.prompt_tokens != 0
            && !push_bytes_bounded(output, &msg.prompt_tokens.to_le_bytes(), limit_end)
        {
            return false;
        }
        if msg.completion_tokens != 0
            && !push_bytes_bounded(output, &msg.completion_tokens.to_le_bytes(), limit_end)
        {
            return false;
        }
        if msg.reasoning_tokens != 0
            && !push_bytes_bounded(output, &msg.reasoning_tokens.to_le_bytes(), limit_end)
        {
            return false;
        }
        if msg.cached_tokens != 0
            && !push_bytes_bounded(output, &msg.cached_tokens.to_le_bytes(), limit_end)
        {
            return false;
        }
        if msg.elapsed_ms != 0
            && !push_bytes_bounded(output, &msg.elapsed_ms.to_le_bytes(), limit_end)
        {
            return false;
        }
        if msg.first_token_ms != 0
            && !push_bytes_bounded(output, &msg.first_token_ms.to_le_bytes(), limit_end)
        {
            return false;
        }
        if let Some(ref v) = msg.trace_note
            && !push_str_u16(output, v, limit_end)
        {
            return false;
        }
        if !msg.file_activities.is_empty() {
            if !push_bytes_bounded(
                output,
                &(msg.file_activities.len() as u32).to_le_bytes(),
                limit_end,
            ) {
                return false;
            }
            for fa in &msg.file_activities {
                let mut fa_flags = fa.kind & 0x07;
                if fa.added_lines.is_some() {
                    fa_flags |= FA_BIT_ADDED_LINES;
                }
                if fa.removed_lines.is_some() {
                    fa_flags |= FA_BIT_REMOVED_LINES;
                }
                if fa.size_bytes.is_some() {
                    fa_flags |= FA_BIT_SIZE_BYTES;
                }
                if !fa.description.is_empty() {
                    fa_flags |= FA_BIT_DESCRIPTION;
                }
                if fa.previous_path.is_some() {
                    fa_flags |= FA_BIT_PREVIOUS_PATH;
                }
                if !push_bytes_bounded(output, &[fa_flags], limit_end)
                    || !push_str_u16(output, &fa.path, limit_end)
                {
                    return false;
                }
                if let Some(v) = fa.added_lines
                    && !push_bytes_bounded(output, &v.to_le_bytes(), limit_end)
                {
                    return false;
                }
                if let Some(v) = fa.removed_lines
                    && !push_bytes_bounded(output, &v.to_le_bytes(), limit_end)
                {
                    return false;
                }
                if let Some(v) = fa.size_bytes
                    && !push_bytes_bounded(output, &v.to_le_bytes(), limit_end)
                {
                    return false;
                }
                if !fa.description.is_empty() && !push_str_u16(output, &fa.description, limit_end) {
                    return false;
                }
                if let Some(ref v) = fa.previous_path
                    && !push_str_u16(output, v, limit_end)
                {
                    return false;
                }
            }
        }
        if let Some(v) = msg.run_elapsed_ms
            && !push_bytes_bounded(output, &v.to_le_bytes(), limit_end)
        {
            return false;
        }
        true
    })();

    if !ok {
        output.truncate(start);
        return Ok(false);
    }
    Ok(true)
}
}

#[cfg(any(unix, test))]
pub(crate) use decode::decode_stored_message_into;

// ─── Direct zero-DOM JSONL encoding ─────────────────────────────────────────

// Bitmask for `encode_messages_jsonl` input `ints` message flags.
const ENC_FLAG_TOOL_OK_PRESENT: i32 = 1 << 0;
const ENC_FLAG_TOOL_OK_TRUE: i32 = 1 << 1;
const ENC_FLAG_EDITED: i32 = 1 << 2;
const ENC_FLAG_STEER: i32 = 1 << 3;
const ENC_FLAG_RUN_ELAPSED_PRESENT: i32 = 1 << 4;

// Bitmask for `encode_messages_jsonl` input `FileActivity` flags.
const ENC_FA_ADDED_LINES: i32 = 1 << 3;
const ENC_FA_REMOVED_LINES: i32 = 1 << 4;
const ENC_FA_SIZE_BYTES: i32 = 1 << 5;

const FILE_ACTIVITY_KINDS: [&[u8]; 6] = [
    b"\"CREATED\"",
    b"\"MODIFIED\"",
    b"\"DOWNLOADED\"",
    b"\"DELIVERED\"",
    b"\"DELETED\"",
    b"\"MOVED\"",
];

#[inline]
fn is_plain_json_ascii(unit: u16) -> bool {
    (32..128).contains(&unit) && unit != 34 && unit != 92
}

fn push_json_quoted_u16(out: &mut Vec<u8>, units: &[u16]) -> Result<(), i32> {
    if out.len().saturating_add(2) > MAX_ENCODE_OUTPUT_BYTES {
        return Err(STATUS_REQUEST_ERROR);
    }
    out.push(b'"');
    let mut index = 0usize;
    while index < units.len() {
        let unit = units[index];
        if is_plain_json_ascii(unit) {
            let start = index;
            index += 1;
            while index + 4 <= units.len()
                && is_plain_json_ascii(units[index])
                && is_plain_json_ascii(units[index + 1])
                && is_plain_json_ascii(units[index + 2])
                && is_plain_json_ascii(units[index + 3])
            {
                index += 4;
            }
            while index < units.len() && is_plain_json_ascii(units[index]) {
                index += 1;
            }
            let run = &units[start..index];
            if out
                .len()
                .checked_add(run.len())
                .is_none_or(|n| n > MAX_ENCODE_OUTPUT_BYTES)
            {
                return Err(STATUS_REQUEST_ERROR);
            }
            out.reserve(run.len());
            out.extend(run.iter().map(|&u| u as u8));
            continue;
        }
        let escaped = match unit {
            8 => Some(b'b'),
            9 => Some(b't'),
            10 => Some(b'n'),
            12 => Some(b'f'),
            13 => Some(b'r'),
            34 => Some(b'"'),
            92 => Some(b'\\'),
            _ => None,
        };
        if let Some(ch) = escaped {
            if out.len().saturating_add(2) > MAX_ENCODE_OUTPUT_BYTES {
                return Err(STATUS_REQUEST_ERROR);
            }
            out.extend_from_slice(&[b'\\', ch]);
            index += 1;
        } else if unit < 32 {
            const HEX: &[u8; 16] = b"0123456789abcdef";
            if out.len().saturating_add(6) > MAX_ENCODE_OUTPUT_BYTES {
                return Err(STATUS_REQUEST_ERROR);
            }
            out.extend_from_slice(&[
                b'\\',
                b'u',
                b'0',
                b'0',
                HEX[(unit >> 4) as usize],
                HEX[(unit & 15) as usize],
            ]);
            index += 1;
        } else {
            let (cp, count) = if (0xd800..=0xdbff).contains(&unit) {
                if index + 1 < units.len() && (0xdc00..=0xdfff).contains(&units[index + 1]) {
                    (
                        0x10000
                            + (((unit as u32 - 0xd800) << 10)
                                | (units[index + 1] as u32 - 0xdc00)),
                        2,
                    )
                } else {
                    (b'?' as u32, 1)
                }
            } else if (0xdc00..=0xdfff).contains(&unit) {
                (b'?' as u32, 1)
            } else {
                (unit as u32, 1)
            };
            let mut utf8 = [0u8; 4];
            let encoded = char::from_u32(cp)
                .ok_or(STATUS_REQUEST_ERROR)?
                .encode_utf8(&mut utf8);
            if out.len().saturating_add(encoded.len()) > MAX_ENCODE_OUTPUT_BYTES {
                return Err(STATUS_REQUEST_ERROR);
            }
            out.extend_from_slice(encoded.as_bytes());
            index += count;
        }
    }
    if out.len().saturating_add(1) > MAX_ENCODE_OUTPUT_BYTES {
        return Err(STATUS_REQUEST_ERROR);
    }
    out.push(b'"');
    Ok(())
}

#[inline]
fn push_raw(out: &mut Vec<u8>, bytes: &[u8]) -> Result<(), i32> {
    if out
        .len()
        .checked_add(bytes.len())
        .is_none_or(|n| n > MAX_ENCODE_OUTPUT_BYTES)
    {
        return Err(STATUS_REQUEST_ERROR);
    }
    out.extend_from_slice(bytes);
    Ok(())
}

fn push_i64(out: &mut Vec<u8>, value: i64) -> Result<(), i32> {
    let mut buf = [0u8; 24];
    let mut pos = buf.len();
    let neg = value < 0;
    let mut rem = value.unsigned_abs();
    if rem == 0 {
        return push_raw(out, b"0");
    }
    while rem > 0 {
        pos -= 1;
        buf[pos] = b'0' + (rem % 10) as u8;
        rem /= 10;
    }
    if neg {
        pos -= 1;
        buf[pos] = b'-';
    }
    push_raw(out, &buf[pos..])
}

#[inline]
fn push_bool(out: &mut Vec<u8>, value: bool) -> Result<(), i32> {
    push_raw(out, if value { b"true" } else { b"false" })
}

fn encode_messages_jsonl<F>(
    ints: &[i32],
    longs: &[i64],
    string_count: usize,
    mut visit_str: F,
) -> Result<Vec<u8>, i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    let mut ipos = 0usize;
    let mut lpos = 0usize;
    let mut spos = 0usize;

    let read_int = |pos: &mut usize| -> Result<i32, i32> {
        let v = *ints.get(*pos).ok_or(STATUS_REQUEST_ERROR)?;
        *pos += 1;
        Ok(v)
    };
    let read_long = |pos: &mut usize| -> Result<i64, i32> {
        let v = *longs.get(*pos).ok_or(STATUS_REQUEST_ERROR)?;
        *pos += 1;
        Ok(v)
    };

    let msg_count = usize::try_from(read_int(&mut ipos)?).map_err(|_| STATUS_REQUEST_ERROR)?;
    if msg_count > MAX_ENCODE_MESSAGES {
        return Err(STATUS_REQUEST_ERROR);
    }
    let mut out = Vec::with_capacity(msg_count.saturating_mul(384).min(256 * 1024));

    let write_req_str = |out: &mut Vec<u8>,
                         idx: usize,
                         visit: &mut F|
     -> Result<(), i32> {
        if idx >= string_count {
            return Err(STATUS_REQUEST_ERROR);
        }
        let mut called = false;
        visit(idx, &mut |opt| {
            called = true;
            let units = opt.ok_or(STATUS_REQUEST_ERROR)?;
            push_json_quoted_u16(out, units)
        })?;
        if !called {
            return Err(STATUS_REQUEST_ERROR);
        }
        Ok(())
    };

    let write_opt_str = |out: &mut Vec<u8>,
                         idx: usize,
                         visit: &mut F|
     -> Result<(), i32> {
        if idx >= string_count {
            return Err(STATUS_REQUEST_ERROR);
        }
        let mut called = false;
        visit(idx, &mut |opt| {
            called = true;
            match opt {
                Some(units) => push_json_quoted_u16(out, units),
                None => push_raw(out, b"null"),
            }
        })?;
        if !called {
            return Err(STATUS_REQUEST_ERROR);
        }
        Ok(())
    };

    for _ in 0..msg_count {
        let flags = read_int(&mut ipos)?;
        let prompt_tokens = read_int(&mut ipos)?;
        let completion_tokens = read_int(&mut ipos)?;
        let reasoning_tokens = read_int(&mut ipos)?;
        let cached_tokens = read_int(&mut ipos)?;
        let images_count =
            usize::try_from(read_int(&mut ipos)?).map_err(|_| STATUS_REQUEST_ERROR)?;
        let calls_count =
            usize::try_from(read_int(&mut ipos)?).map_err(|_| STATUS_REQUEST_ERROR)?;
        let fa_count =
            usize::try_from(read_int(&mut ipos)?).map_err(|_| STATUS_REQUEST_ERROR)?;
        if images_count > MAX_ARRAY_ITEMS
            || calls_count > MAX_ARRAY_ITEMS
            || fa_count > MAX_ARRAY_ITEMS
        {
            return Err(STATUS_REQUEST_ERROR);
        }

        let elapsed_ms = read_long(&mut lpos)?;
        let first_token_ms = read_long(&mut lpos)?;
        let timestamp = read_long(&mut lpos)?;
        let run_elapsed_ms = if flags & ENC_FLAG_RUN_ELAPSED_PRESENT != 0 {
            Some(read_long(&mut lpos)?)
        } else {
            None
        };

        // 12 fixed string slots per message:
        // 0:id, 1:role, 2:text, 3:reasoning, 4:toolName, 5:toolArgs,
        // 6:toolOutput, 7:toolCallId, 8:imageBase64, 9:runId, 10:model, 11:traceNote
        let base_str = spos;
        let images_start = base_str
            .checked_add(12)
            .ok_or(STATUS_REQUEST_ERROR)?;
        let calls_start = images_start
            .checked_add(images_count)
            .ok_or(STATUS_REQUEST_ERROR)?;
        let fa_start = calls_count
            .checked_mul(3)
            .and_then(|n| calls_start.checked_add(n))
            .ok_or(STATUS_REQUEST_ERROR)?;
        let next_spos = fa_count
            .checked_mul(3)
            .and_then(|n| fa_start.checked_add(n))
            .ok_or(STATUS_REQUEST_ERROR)?;
        if next_spos > string_count {
            return Err(STATUS_REQUEST_ERROR);
        }
        spos = next_spos;

        push_raw(&mut out, b"{\"id\":")?;
        write_req_str(&mut out, base_str, &mut visit_str)?;
        push_raw(&mut out, b",\"role\":")?;
        write_req_str(&mut out, base_str + 1, &mut visit_str)?;
        push_raw(&mut out, b",\"text\":")?;
        write_req_str(&mut out, base_str + 2, &mut visit_str)?;
        push_raw(&mut out, b",\"reasoning\":")?;
        write_opt_str(&mut out, base_str + 3, &mut visit_str)?;
        push_raw(&mut out, b",\"toolName\":")?;
        write_opt_str(&mut out, base_str + 4, &mut visit_str)?;
        push_raw(&mut out, b",\"toolArgs\":")?;
        write_opt_str(&mut out, base_str + 5, &mut visit_str)?;
        push_raw(&mut out, b",\"toolOutput\":")?;
        write_opt_str(&mut out, base_str + 6, &mut visit_str)?;
        push_raw(&mut out, b",\"toolOk\":")?;
        if flags & ENC_FLAG_TOOL_OK_PRESENT != 0 {
            push_bool(&mut out, flags & ENC_FLAG_TOOL_OK_TRUE != 0)?;
        } else {
            push_raw(&mut out, b"null")?;
        }
        push_raw(&mut out, b",\"toolCallId\":")?;
        write_opt_str(&mut out, base_str + 7, &mut visit_str)?;
        push_raw(&mut out, b",\"imageBase64\":")?;
        write_opt_str(&mut out, base_str + 8, &mut visit_str)?;

        push_raw(&mut out, b",\"imagesBase64\":[")?;
        for i in 0..images_count {
            if i > 0 {
                push_raw(&mut out, b",")?;
            }
            write_req_str(&mut out, images_start + i, &mut visit_str)?;
        }
        push_raw(&mut out, b"],\"toolCalls\":[")?;
        for i in 0..calls_count {
            if i > 0 {
                push_raw(&mut out, b",")?;
            }
            let c = calls_start + i * 3;
            push_raw(&mut out, b"{\"id\":")?;
            write_req_str(&mut out, c, &mut visit_str)?;
            push_raw(&mut out, b",\"name\":")?;
            write_req_str(&mut out, c + 1, &mut visit_str)?;
            push_raw(&mut out, b",\"arguments\":")?;
            write_req_str(&mut out, c + 2, &mut visit_str)?;
            push_raw(&mut out, b"}")?;
        }
        push_raw(&mut out, b"],\"runId\":")?;
        write_opt_str(&mut out, base_str + 9, &mut visit_str)?;
        push_raw(&mut out, b",\"model\":")?;
        write_req_str(&mut out, base_str + 10, &mut visit_str)?;
        push_raw(&mut out, b",\"promptTokens\":")?;
        push_i64(&mut out, i64::from(prompt_tokens))?;
        push_raw(&mut out, b",\"completionTokens\":")?;
        push_i64(&mut out, i64::from(completion_tokens))?;
        push_raw(&mut out, b",\"reasoningTokens\":")?;
        push_i64(&mut out, i64::from(reasoning_tokens))?;
        push_raw(&mut out, b",\"cachedTokens\":")?;
        push_i64(&mut out, i64::from(cached_tokens))?;
        push_raw(&mut out, b",\"elapsedMs\":")?;
        push_i64(&mut out, elapsed_ms)?;
        push_raw(&mut out, b",\"firstTokenMs\":")?;
        push_i64(&mut out, first_token_ms)?;
        push_raw(&mut out, b",\"edited\":")?;
        push_bool(&mut out, flags & ENC_FLAG_EDITED != 0)?;
        push_raw(&mut out, b",\"traceNote\":")?;
        write_opt_str(&mut out, base_str + 11, &mut visit_str)?;
        push_raw(&mut out, b",\"steer\":")?;
        push_bool(&mut out, flags & ENC_FLAG_STEER != 0)?;
        push_raw(&mut out, b",\"timestamp\":")?;
        push_i64(&mut out, timestamp)?;

        push_raw(&mut out, b",\"fileActivities\":[")?;
        for i in 0..fa_count {
            if i > 0 {
                push_raw(&mut out, b",")?;
            }
            let fa_flags = read_int(&mut ipos)?;
            let kind_idx = (fa_flags & 0x07) as usize;
            let kind_bytes = *FILE_ACTIVITY_KINDS
                .get(kind_idx)
                .ok_or(STATUS_REQUEST_ERROR)?;
            let added_lines = if fa_flags & ENC_FA_ADDED_LINES != 0 {
                Some(read_int(&mut ipos)?)
            } else {
                None
            };
            let removed_lines = if fa_flags & ENC_FA_REMOVED_LINES != 0 {
                Some(read_int(&mut ipos)?)
            } else {
                None
            };
            let size_bytes = if fa_flags & ENC_FA_SIZE_BYTES != 0 {
                Some(read_long(&mut lpos)?)
            } else {
                None
            };
            let f = fa_start + i * 3;
            push_raw(&mut out, b"{\"path\":")?;
            write_req_str(&mut out, f, &mut visit_str)?;
            push_raw(&mut out, b",\"kind\":")?;
            push_raw(&mut out, kind_bytes)?;
            push_raw(&mut out, b",\"addedLines\":")?;
            match added_lines {
                Some(v) => push_i64(&mut out, i64::from(v))?,
                None => push_raw(&mut out, b"null")?,
            }
            push_raw(&mut out, b",\"removedLines\":")?;
            match removed_lines {
                Some(v) => push_i64(&mut out, i64::from(v))?,
                None => push_raw(&mut out, b"null")?,
            }
            push_raw(&mut out, b",\"sizeBytes\":")?;
            match size_bytes {
                Some(v) => push_i64(&mut out, v)?,
                None => push_raw(&mut out, b"null")?,
            }
            push_raw(&mut out, b",\"description\":")?;
            write_req_str(&mut out, f + 1, &mut visit_str)?;
            push_raw(&mut out, b",\"previousPath\":")?;
            write_opt_str(&mut out, f + 2, &mut visit_str)?;
            push_raw(&mut out, b"}")?;
        }
        push_raw(&mut out, b"],\"runElapsedMs\":")?;
        match run_elapsed_ms {
            Some(v) => push_i64(&mut out, v)?,
            None => push_raw(&mut out, b"null")?,
        }
        push_raw(&mut out, b"}\n")?;
    }

    if ipos != ints.len() || lpos != longs.len() || spos != string_count {
        return Err(STATUS_REQUEST_ERROR);
    }
    Ok(out)
}

pub type StringConsumerFn = unsafe extern "C" fn(*mut c_void, *const u16, usize, bool) -> i32;
pub type VisitStringFn =
    unsafe extern "C" fn(*mut c_void, usize, StringConsumerFn, *mut c_void) -> i32;

/// Encode one or more `StoredMessage` records directly to UTF-8 JSONL bytes (each ending in `\n`).
///
/// # Safety
/// `ints`, `longs`, and `output` must be valid for the call duration; `visit_string` must invoke
/// its consumer callback synchronously with either `is_null = true` or a readable slice of `len`
/// UTF-16 code units. Release successful output with `sx_search_free`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_stored_msg_encode_jsonl(
    ints: *const i32,
    ints_len: usize,
    longs: *const i64,
    longs_len: usize,
    string_count: usize,
    visit_string: Option<VisitStringFn>,
    visit_ctx: *mut c_void,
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
    if ints.is_null()
        || ints_len == 0
        || (longs_len != 0 && longs.is_null())
        || (string_count != 0 && visit_string.is_none())
    {
        return STATUS_REQUEST_ERROR;
    }

    let result = catch_unwind(AssertUnwindSafe(|| {
        let ints_slice = unsafe { slice::from_raw_parts(ints, ints_len) };
        let longs_slice = if longs_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(longs, longs_len) }
        };

        struct CallbackState<'a> {
            func: &'a mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>,
            err: Option<i32>,
        }

        unsafe extern "C" fn trampoline(
            ctx: *mut c_void,
            ptr: *const u16,
            len: usize,
            is_null: bool,
        ) -> i32 {
            let state = unsafe { &mut *(ctx as *mut CallbackState<'_>) };
            let slice = if is_null {
                None
            } else if len == 0 {
                Some(&[][..])
            } else if ptr.is_null() {
                state.err = Some(STATUS_REQUEST_ERROR);
                return STATUS_REQUEST_ERROR;
            } else {
                Some(unsafe { slice::from_raw_parts(ptr, len) })
            };
            match (state.func)(slice) {
                Ok(()) => STATUS_OK,
                Err(code) => {
                    state.err = Some(code);
                    code
                }
            }
        }

        let bytes = encode_messages_jsonl(ints_slice, longs_slice, string_count, |idx, cb| {
            let Some(visit) = visit_string else {
                return Err(STATUS_REQUEST_ERROR);
            };
            let mut state = CallbackState {
                func: cb,
                err: None,
            };
            let status = unsafe {
                visit(
                    visit_ctx,
                    idx,
                    trampoline,
                    (&raw mut state).cast::<c_void>(),
                )
            };
            if let Some(code) = state.err {
                Err(code)
            } else if status != STATUS_OK {
                Err(status)
            } else {
                Ok(())
            }
        })?;

        let owned = bytes.into_boxed_slice();
        let len = owned.len();
        let data = Box::into_raw(owned) as *mut u8;
        unsafe {
            output.write(SearchBuffer { data, len });
        }
        Ok(())
    }));

    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

#[cfg(test)]
mod tests {
    use super::decode::*;
    use super::*;

    fn read_u32(buf: &[u8], pos: &mut usize) -> u32 {
        let v = u32::from_le_bytes(buf[*pos..*pos + 4].try_into().unwrap());
        *pos += 4;
        v
    }

    fn read_i32(buf: &[u8], pos: &mut usize) -> i32 {
        read_u32(buf, pos) as i32
    }

    fn read_i64(buf: &[u8], pos: &mut usize) -> i64 {
        let v = i64::from_le_bytes(buf[*pos..*pos + 8].try_into().unwrap());
        *pos += 8;
        v
    }

    fn read_u16_str(buf: &[u8], pos: &mut usize) -> String {
        let units = read_u32(buf, pos) as usize;
        let mut raw = Vec::with_capacity(units);
        for _ in 0..units {
            raw.push(u16::from_le_bytes(buf[*pos..*pos + 2].try_into().unwrap()));
            *pos += 2;
        }
        String::from_utf16(&raw).unwrap()
    }

    #[test]
    fn roundtrips_full_stored_message_with_cjk_emoji_escapes_and_nested_records() {
        let strings: Vec<Option<Vec<u16>>> = vec![
            Some("m-1".encode_utf16().collect()),
            Some("assistant".encode_utf16().collect()),
            Some("你好\n\"世界\"\\🚀\t\x01".encode_utf16().collect()),
            Some("思考过程🙂".encode_utf16().collect()),
            Some("edit_file".encode_utf16().collect()),
            Some("{\"path\":\"a.kt\"}".encode_utf16().collect()),
            Some("ok\r\nline2".encode_utf16().collect()),
            Some("call_9".encode_utf16().collect()),
            Some("IMG_SINGLE".encode_utf16().collect()),
            Some("run-42".encode_utf16().collect()),
            Some("gpt-5.4".encode_utf16().collect()),
            Some("自动重试 1 次".encode_utf16().collect()),
            // imagesBase64 (2)
            Some("IMG_A".encode_utf16().collect()),
            Some("IMG_B".encode_utf16().collect()),
            // toolCalls (1)
            Some("tc_1".encode_utf16().collect()),
            Some("read_file".encode_utf16().collect()),
            Some("{\"p\":\"/tmp/中文.kt\"}".encode_utf16().collect()),
            // fileActivities (2)
            Some("/tmp/a.kt".encode_utf16().collect()),
            Some("修改配置".encode_utf16().collect()),
            Some("/tmp/old.kt".encode_utf16().collect()),
            Some("/tmp/b.kt".encode_utf16().collect()),
            Some(String::new().encode_utf16().collect()),
            None,
        ];
        let flags = ENC_FLAG_TOOL_OK_PRESENT
            | ENC_FLAG_TOOL_OK_TRUE
            | ENC_FLAG_EDITED
            | ENC_FLAG_STEER
            | ENC_FLAG_RUN_ELAPSED_PRESENT;
        let ints = vec![
            1, // msg_count
            flags,
            1200, // promptTokens
            345,  // completionTokens
            99,   // reasoningTokens
            800,  // cachedTokens
            2,    // imagesCount
            1,    // toolCallsCount
            2,    // fileActivitiesCount
            // fa 0: MOVED(5), addedLines, removedLines, sizeBytes
            5 | ENC_FA_ADDED_LINES | ENC_FA_REMOVED_LINES | ENC_FA_SIZE_BYTES,
            12,
            -3,
            // fa 1: CREATED(0), none
            0,
        ];
        let longs = vec![
            4321,            // elapsedMs
            678,             // firstTokenMs
            1_735_000_000_000, // timestamp
            9999,            // runElapsedMs
            4096,            // fa 0 sizeBytes
        ];

        let encoded = encode_messages_jsonl(&ints, &longs, strings.len(), |idx, cb| {
            cb(strings[idx].as_deref())
        })
        .unwrap();
        assert_eq!(encoded.last(), Some(&b'\n'));
        let json_line = std::str::from_utf8(&encoded[..encoded.len() - 1]).unwrap();
        assert!(json_line.starts_with("{\"id\":\"m-1\",\"role\":\"assistant\","));
        assert!(json_line.contains("\\u0001"));
        assert!(json_line.ends_with("\"runElapsedMs\":9999}"));

        // Decode that exact encoded JSONL line back through our zero-DOM typed decoder!
        let mut wire = Vec::new();
        assert!(
            decode_stored_message_into(json_line, &AtomicBool::new(false), &mut wire, 1024 * 1024)
                .unwrap()
        );
        let mut pos = 0usize;
        let presence = read_u32(&wire, &mut pos);
        assert_eq!(presence & BIT_TOOL_OK_PRESENT, BIT_TOOL_OK_PRESENT);
        assert_eq!(presence & BIT_TOOL_OK_TRUE, BIT_TOOL_OK_TRUE);
        assert_eq!(presence & BIT_EDITED_TRUE, BIT_EDITED_TRUE);
        assert_eq!(presence & BIT_STEER_TRUE, BIT_STEER_TRUE);
        assert_eq!(read_u16_str(&wire, &mut pos), "m-1");
        assert_eq!(read_u16_str(&wire, &mut pos), "assistant");
        assert_eq!(read_i64(&wire, &mut pos), 1_735_000_000_000);
        assert_eq!(read_u16_str(&wire, &mut pos), "你好\n\"世界\"\\🚀\t\x01");
        assert_eq!(read_u16_str(&wire, &mut pos), "思考过程🙂");
        assert_eq!(read_u16_str(&wire, &mut pos), "edit_file");
        assert_eq!(read_u16_str(&wire, &mut pos), "{\"path\":\"a.kt\"}");
        assert_eq!(read_u16_str(&wire, &mut pos), "ok\r\nline2");
        assert_eq!(read_u16_str(&wire, &mut pos), "call_9");
        assert_eq!(read_u16_str(&wire, &mut pos), "IMG_SINGLE");
        assert_eq!(read_u32(&wire, &mut pos), 2);
        assert_eq!(read_u16_str(&wire, &mut pos), "IMG_A");
        assert_eq!(read_u16_str(&wire, &mut pos), "IMG_B");
        assert_eq!(read_u32(&wire, &mut pos), 1);
        assert_eq!(read_u16_str(&wire, &mut pos), "tc_1");
        assert_eq!(read_u16_str(&wire, &mut pos), "read_file");
        assert_eq!(read_u16_str(&wire, &mut pos), "{\"p\":\"/tmp/中文.kt\"}");
        assert_eq!(read_u16_str(&wire, &mut pos), "run-42");
        assert_eq!(read_u16_str(&wire, &mut pos), "gpt-5.4");
        assert_eq!(read_i32(&wire, &mut pos), 1200);
        assert_eq!(read_i32(&wire, &mut pos), 345);
        assert_eq!(read_i32(&wire, &mut pos), 99);
        assert_eq!(read_i32(&wire, &mut pos), 800);
        assert_eq!(read_i64(&wire, &mut pos), 4321);
        assert_eq!(read_i64(&wire, &mut pos), 678);
        assert_eq!(read_u16_str(&wire, &mut pos), "自动重试 1 次");
        assert_eq!(read_u32(&wire, &mut pos), 2);
        let fa0 = wire[pos];
        pos += 1;
        assert_eq!(fa0 & 0x07, 5);
        assert_eq!(read_u16_str(&wire, &mut pos), "/tmp/a.kt");
        assert_eq!(read_i32(&wire, &mut pos), 12);
        assert_eq!(read_i32(&wire, &mut pos), -3);
        assert_eq!(read_i64(&wire, &mut pos), 4096);
        assert_eq!(read_u16_str(&wire, &mut pos), "修改配置");
        assert_eq!(read_u16_str(&wire, &mut pos), "/tmp/old.kt");
        let fa1 = wire[pos];
        pos += 1;
        assert_eq!(fa1, 0);
        assert_eq!(read_u16_str(&wire, &mut pos), "/tmp/b.kt");
        assert_eq!(read_i64(&wire, &mut pos), 9999);
        assert_eq!(pos, wire.len());
    }

    #[test]
    fn decoder_falls_back_cleanly_on_edge_cases_and_malformed_json() {
        let never = AtomicBool::new(false);
        for fallback_line in [
            // Missing dynamic default timestamp
            r#"{"id":"u1","role":"user","text":"hi"}"#,
            // Missing required id
            r#"{"role":"user","timestamp":1}"#,
            // Float where Int expected
            r#"{"id":"u1","role":"user","timestamp":1,"promptTokens":1.0}"#,
            // Out-of-range Int
            r#"{"id":"u1","role":"user","timestamp":1,"promptTokens":2147483648}"#,
            // Null for non-nullable string
            r#"{"id":"u1","role":"user","timestamp":1,"text":null}"#,
            // Duplicate known key
            r#"{"id":"u1","id":"u2","role":"user","timestamp":1}"#,
            // Surrogate escape
            r#"{"id":"u1","role":"user","timestamp":1,"text":"\uD83D\uDE00"}"#,
            // Unknown FileActivityKind
            r#"{"id":"u1","role":"user","timestamp":1,"fileActivities":[{"path":"a","kind":"UNKNOWN"}]}"#,
            // Trailing garbage
            r#"{"id":"u1","role":"user","timestamp":1} trailing"#,
            // Damaged JSON
            r#"{"id":"u1","role":"user""#,
        ] {
            let mut out = vec![0xAAu8; 4];
            let ok = decode_stored_message_into(fallback_line, &never, &mut out, 65536).unwrap();
            assert!(!ok, "expected fallback for {fallback_line}");
            assert_eq!(out, vec![0xAAu8; 4]);
        }

        // Unknown fields are ignored, matching `ignoreUnknownKeys = true`.
        let with_unknown = r#"{"id":"u2","role":"user","timestamp":42,"futureField":{"a":[1,2]},"toolCalls":[{"id":"c","name":"t","extra":true}]}"#;
        let mut out = Vec::new();
        assert!(decode_stored_message_into(with_unknown, &never, &mut out, 65536).unwrap());
    }

    #[test]
    fn encoder_replaces_unpaired_surrogates_with_question_mark() {
        let mut bad_utf16: Vec<u16> = "hi".encode_utf16().collect();
        bad_utf16.push(0xD800); // lone high
        bad_utf16.push(0xDC00); // lone low -> wait: D800 + DC00 is a VALID surrogate pair!
        let mut lone: Vec<u16> = "a".encode_utf16().collect();
        lone.push(0xD800);
        lone.push(b'b' as u16);
        lone.push(0xDC00);

        let strings: Vec<Option<Vec<u16>>> = vec![
            Some("id1".encode_utf16().collect()),
            Some("user".encode_utf16().collect()),
            Some(lone),
            None,
            None,
            None,
            None,
            None,
            None,
            None,
            Some(Vec::new()),
            None,
        ];
        let ints = vec![1, 0, 0, 0, 0, 0, 0, 0, 0];
        let longs = vec![0, 0, -5];
        let encoded = encode_messages_jsonl(&ints, &longs, strings.len(), |idx, cb| {
            cb(strings[idx].as_deref())
        })
        .unwrap();
        let s = std::str::from_utf8(&encoded).unwrap();
        assert!(s.contains(r#""text":"a?b?""#), "got {s}");
        assert!(s.contains(r#""timestamp":-5"#), "got {s}");
        // Verify bad_utf16 (valid surrogate pair U+10000) encodes as valid 4-byte UTF-8.
        let mut pair_out = Vec::new();
        push_json_quoted_u16(&mut pair_out, &bad_utf16).unwrap();
        assert_eq!(std::str::from_utf8(&pair_out).unwrap(), "\"hi\u{10000}\"");
    }
}
