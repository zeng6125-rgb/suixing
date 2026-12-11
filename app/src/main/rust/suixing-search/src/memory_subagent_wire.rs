//! Zero-DOM wire codec and file scanners for `MemoryStore` and `SubagentRecords`.
//!
//! - `sx_memory_read_file`: single-call read + SHA-256 unchanged short-circuit + single-pass
//!   `serde::Deserialize` for modern (`{"k":{"value":"...","updatedAt":123}}`) and legacy 0.7.0
//!   (`{"k":"..."}`) memory notes.
//! - `sx_memory_encode_and_hash`: single-pass UTF-16 -> UTF-8 JSON encode + unpaired-surrogate
//!   detection + SHA-256 digest in one FFI call.
//! - `sx_subagent_project_summary` / `sx_subagent_scan_summaries`: single-pass `serde::Deserialize`
//!   extracting `ChildRunSummary` while streaming `messages` to sum `totalTokens` without
//!   allocating message text, reasoning, tool outputs, or base64 images.
//! - `sx_subagent_project_usage`: single-pass `serde::Deserialize` extracting only assistant usage
//!   metadata + total message count from a `ChildRunRecord` file for `SubagentRecords.usageSources`.

use crate::sha256::hash_bytes;
use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer};
use serde::de::{self, DeserializeSeed, IgnoredAny, MapAccess, SeqAccess, Visitor};
use std::borrow::Cow;
use std::collections::HashMap;
use std::ffi::c_void;
use std::fmt;
use std::fs;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::Path;
use std::ptr;
use std::slice;
use std::str;

const STATUS_FALLBACK: i32 = 4;
const STATUS_UNCHANGED: i32 = 5;
const STATUS_EMPTY: i32 = 6;
const STATUS_CORRUPT: i32 = 7;

const MAGIC_MEM_READ: u32 = 0x314D_5853; // "SXM1"
const MAGIC_SUBAGENT_SUMMARY: u32 = 0x3153_5853; // "SXS1"
const MAGIC_SUBAGENT_SCAN: u32 = 0x3253_5853; // "SXS2"
const MAGIC_SUBAGENT_USAGE: u32 = 0x3353_5853; // "SXS3"

const SCAN_ITEM_SUMMARY: u8 = 0;
const SCAN_ITEM_NEEDS_FULL: u8 = 1;

const MAX_MEMORY_FILE_BYTES: usize = 16 * 1024 * 1024;
const MAX_MEMORY_ENTRIES: usize = 65_536;
const MAX_ENCODE_OUTPUT_BYTES: usize = 32 * 1024 * 1024;
const MAX_SUBAGENT_FILE_BYTES: usize = 32 * 1024 * 1024;
const MAX_SUBAGENT_SCAN_FILES: usize = 8_192;
const MAX_SUBAGENT_RESPONSE_BYTES: usize = 16 * 1024 * 1024;
const MAX_NESTED_ITEMS: usize = 65_536;
const SUMMARY_TEXT_MAX_UNITS: usize = 240;

const SUMMARY_FLAG_FINISHED_AT: u8 = 1 << 0;

const NUMBER_TOKEN_KEY: &str = "$serde_json::private::Number";

pub type StringConsumerFn = unsafe extern "C" fn(*mut c_void, *const u16, usize, bool) -> i32;
pub type VisitStringFn =
    unsafe extern "C" fn(*mut c_void, usize, StringConsumerFn, *mut c_void) -> i32;

// ─── Shared binary encoding helpers ──────────────────────────────────────────

#[inline]
fn is_plain_json_ascii(unit: u16) -> bool {
    (32..128).contains(&unit) && unit != 34 && unit != 92
}

#[inline]
fn push_bytes_bounded(out: &mut Vec<u8>, bytes: &[u8], max_len: usize) -> bool {
    if out.len().checked_add(bytes.len()).is_none_or(|n| n > max_len) {
        return false;
    }
    out.extend_from_slice(bytes);
    true
}

fn push_str_u16_bounded(out: &mut Vec<u8>, text: &str, max_len: usize) -> bool {
    let raw = text.as_bytes();
    if raw.is_ascii() {
        let count = raw.len();
        let added = match count.checked_mul(2).and_then(|n| n.checked_add(4)) {
            Some(n) => n,
            None => return false,
        };
        if out.len().checked_add(added).is_none_or(|n| n > max_len) {
            return false;
        }
        out.reserve(added);
        out.extend_from_slice(&(count as u32).to_le_bytes());
        for &b in raw {
            out.push(b);
            out.push(0);
        }
        return true;
    }
    let count: usize = text.chars().map(char::len_utf16).sum();
    let added = match count.checked_mul(2).and_then(|n| n.checked_add(4)) {
        Some(n) => n,
        None => return false,
    };
    if out.len().checked_add(added).is_none_or(|n| n > max_len) {
        return false;
    }
    out.reserve(added);
    out.extend_from_slice(&(count as u32).to_le_bytes());
    for unit in text.encode_utf16() {
        out.extend_from_slice(&unit.to_le_bytes());
    }
    true
}

fn push_str_u16_capped(out: &mut Vec<u8>, text: &str, max_units: usize, max_len: usize) -> bool {
    let raw = text.as_bytes();
    if raw.is_ascii() {
        let count = raw.len().min(max_units);
        let added = 4 + count * 2;
        if out.len().checked_add(added).is_none_or(|n| n > max_len) {
            return false;
        }
        out.reserve(added);
        out.extend_from_slice(&(count as u32).to_le_bytes());
        for &b in &raw[..count] {
            out.push(b);
            out.push(0);
        }
        return true;
    }
    let mut units = Vec::with_capacity(max_units.min(raw.len()));
    for unit in text.encode_utf16().take(max_units) {
        units.push(unit);
    }
    let added = 4 + units.len() * 2;
    if out.len().checked_add(added).is_none_or(|n| n > max_len) {
        return false;
    }
    out.reserve(added);
    out.extend_from_slice(&(units.len() as u32).to_le_bytes());
    for unit in units {
        out.extend_from_slice(&unit.to_le_bytes());
    }
    true
}

#[inline]
fn write_output_buffer(output: *mut SearchBuffer, bytes: Vec<u8>) {
    let owned = bytes.into_boxed_slice();
    let len = owned.len();
    let data = Box::into_raw(owned) as *mut u8;
    // SAFETY: caller provides valid writable SearchBuffer pointer; released via sx_search_free.
    unsafe {
        output.write(SearchBuffer { data, len });
    }
}

#[inline]
fn clear_output_buffer(output: *mut SearchBuffer) {
    // SAFETY: caller provides valid writable SearchBuffer pointer.
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        });
    }
}

// ─── Shared zero-DOM serde seeds ─────────────────────────────────────────────

struct CowStrSeed;

impl<'de> DeserializeSeed<'de> for CowStrSeed {
    type Value = Cow<'de, str>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_str(self)
    }
}

impl<'de> Visitor<'de> for CowStrSeed {
    type Value = Cow<'de, str>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("a JSON string")
    }

    #[inline]
    fn visit_borrowed_str<E: de::Error>(self, v: &'de str) -> Result<Self::Value, E> {
        Ok(Cow::Borrowed(v))
    }

    #[inline]
    fn visit_str<E: de::Error>(self, v: &str) -> Result<Self::Value, E> {
        Ok(Cow::Owned(v.to_owned()))
    }

    #[inline]
    fn visit_string<E: de::Error>(self, v: String) -> Result<Self::Value, E> {
        Ok(Cow::Owned(v))
    }
}

struct ValidateStringSeed;

impl<'de> DeserializeSeed<'de> for ValidateStringSeed {
    type Value = ();

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        deserializer.deserialize_str(self)
    }
}

impl<'de> Visitor<'de> for ValidateStringSeed {
    type Value = ();

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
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

struct ValidateOptStringSeed;

impl<'de> DeserializeSeed<'de> for ValidateOptStringSeed {
    type Value = ();

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        deserializer.deserialize_option(self)
    }
}

impl<'de> Visitor<'de> for ValidateOptStringSeed {
    type Value = ();

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("null or a JSON string")
    }

    #[inline]
    fn visit_none<E: de::Error>(self) -> Result<(), E> {
        Ok(())
    }

    #[inline]
    fn visit_unit<E: de::Error>(self) -> Result<(), E> {
        Ok(())
    }

    #[inline]
    fn visit_some<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        ValidateStringSeed.deserialize(deserializer)
    }
}

struct StrictI32Seed;

impl<'de> DeserializeSeed<'de> for StrictI32Seed {
    type Value = i32;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<i32, D::Error> {
        deserializer.deserialize_i32(self)
    }
}

impl Visitor<'_> for StrictI32Seed {
    type Value = i32;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("a 32-bit integer")
    }

    #[inline]
    fn visit_i64<E: de::Error>(self, v: i64) -> Result<i32, E> {
        i32::try_from(v).map_err(|_| E::custom("i32 out of range"))
    }

    #[inline]
    fn visit_u64<E: de::Error>(self, v: u64) -> Result<i32, E> {
        i32::try_from(v).map_err(|_| E::custom("i32 out of range"))
    }
}

struct OptI32Seed;

impl<'de> DeserializeSeed<'de> for OptI32Seed {
    type Value = Option<i32>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Option<i32>, D::Error> {
        deserializer.deserialize_option(self)
    }
}

impl<'de> Visitor<'de> for OptI32Seed {
    type Value = Option<i32>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("optional 32-bit integer")
    }

    #[inline]
    fn visit_none<E: de::Error>(self) -> Result<Option<i32>, E> {
        Ok(None)
    }

    #[inline]
    fn visit_unit<E: de::Error>(self) -> Result<Option<i32>, E> {
        Ok(None)
    }

    #[inline]
    fn visit_some<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Option<i32>, D::Error> {
        StrictI32Seed.deserialize(deserializer).map(Some)
    }
}

struct StrictI64Seed;

impl<'de> DeserializeSeed<'de> for StrictI64Seed {
    type Value = i64;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<i64, D::Error> {
        deserializer.deserialize_i64(self)
    }
}

impl Visitor<'_> for StrictI64Seed {
    type Value = i64;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("a 64-bit integer")
    }

    #[inline]
    fn visit_i64<E: de::Error>(self, v: i64) -> Result<i64, E> {
        Ok(v)
    }

    #[inline]
    fn visit_u64<E: de::Error>(self, v: u64) -> Result<i64, E> {
        i64::try_from(v).map_err(|_| E::custom("i64 out of range"))
    }
}

struct OptI64Seed;

impl<'de> DeserializeSeed<'de> for OptI64Seed {
    type Value = Option<i64>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Option<i64>, D::Error> {
        deserializer.deserialize_option(self)
    }
}

impl<'de> Visitor<'de> for OptI64Seed {
    type Value = Option<i64>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("optional 64-bit integer")
    }

    #[inline]
    fn visit_none<E: de::Error>(self) -> Result<Option<i64>, E> {
        Ok(None)
    }

    #[inline]
    fn visit_unit<E: de::Error>(self) -> Result<Option<i64>, E> {
        Ok(None)
    }

    #[inline]
    fn visit_some<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Option<i64>, D::Error> {
        StrictI64Seed.deserialize(deserializer).map(Some)
    }
}

struct StrictBoolSeed;

impl<'de> DeserializeSeed<'de> for StrictBoolSeed {
    type Value = bool;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<bool, D::Error> {
        deserializer.deserialize_bool(self)
    }
}

impl Visitor<'_> for StrictBoolSeed {
    type Value = bool;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("a boolean")
    }

    #[inline]
    fn visit_bool<E: de::Error>(self, v: bool) -> Result<bool, E> {
        Ok(v)
    }
}

struct OptBoolSeed;

impl<'de> DeserializeSeed<'de> for OptBoolSeed {
    type Value = Option<bool>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Option<bool>, D::Error> {
        deserializer.deserialize_option(self)
    }
}

impl<'de> Visitor<'de> for OptBoolSeed {
    type Value = Option<bool>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("optional boolean")
    }

    #[inline]
    fn visit_none<E: de::Error>(self) -> Result<Option<bool>, E> {
        Ok(None)
    }

    #[inline]
    fn visit_unit<E: de::Error>(self) -> Result<Option<bool>, E> {
        Ok(None)
    }

    #[inline]
    fn visit_some<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Option<bool>, D::Error> {
        StrictBoolSeed.deserialize(deserializer).map(Some)
    }
}

struct StrListSeed;

impl<'de> DeserializeSeed<'de> for StrListSeed {
    type Value = Vec<Cow<'de, str>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for StrListSeed {
    type Value = Vec<Cow<'de, str>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("a JSON array of strings")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        let mut out = Vec::with_capacity(seq.size_hint().unwrap_or(0).min(16));
        while let Some(item) = seq.next_element_seed(CowStrSeed)? {
            if out.len() >= MAX_NESTED_ITEMS {
                return Err(de::Error::custom("string array budget exceeded"));
            }
            out.push(item);
        }
        Ok(out)
    }
}

struct ValidateStringSeqSeed;

impl<'de> DeserializeSeed<'de> for ValidateStringSeqSeed {
    type Value = ();

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for ValidateStringSeqSeed {
    type Value = ();

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("a JSON array of strings")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<(), A::Error> {
        let mut count = 0usize;
        while seq.next_element_seed(ValidateStringSeed)?.is_some() {
            count += 1;
            if count > MAX_NESTED_ITEMS {
                return Err(de::Error::custom("nested list budget exceeded"));
            }
        }
        Ok(())
    }
}

// ─── Part 1: MemoryStore zero-DOM read & encode+hash ─────────────────────────

/// Parse `"updatedAt"` flexibly like `(element["updatedAt"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L`.
/// Handles `serde_json` `arbitrary_precision` (numbers delivered as a 1-entry map with key
/// `"$serde_json::private::Number"`).
struct FlexibleUpdatedAtSeed;

impl<'de> DeserializeSeed<'de> for FlexibleUpdatedAtSeed {
    type Value = i64;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<i64, D::Error> {
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for FlexibleUpdatedAtSeed {
    type Value = i64;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("updatedAt JSON value")
    }

    fn visit_i64<E: de::Error>(self, v: i64) -> Result<i64, E> {
        Ok(v)
    }

    fn visit_u64<E: de::Error>(self, v: u64) -> Result<i64, E> {
        Ok(i64::try_from(v).unwrap_or(0))
    }

    fn visit_f64<E: de::Error>(self, _: f64) -> Result<i64, E> {
        Ok(0)
    }

    fn visit_str<E: de::Error>(self, v: &str) -> Result<i64, E> {
        Ok(v.parse::<i64>().unwrap_or(0))
    }

    fn visit_bool<E: de::Error>(self, _: bool) -> Result<i64, E> {
        Ok(0)
    }

    fn visit_unit<E: de::Error>(self) -> Result<i64, E> {
        Ok(0)
    }

    fn visit_none<E: de::Error>(self) -> Result<i64, E> {
        Ok(0)
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<i64, A::Error> {
        while seq.next_element::<IgnoredAny>()?.is_some() {}
        Ok(0)
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<i64, A::Error> {
        let mut parsed = 0i64;
        if let Some(first_key) = map.next_key_seed(CowStrSeed)? {
            if first_key.as_ref() == NUMBER_TOKEN_KEY {
                let raw = map.next_value_seed(CowStrSeed)?;
                parsed = raw.parse::<i64>().unwrap_or(0);
            } else {
                let _: IgnoredAny = map.next_value()?;
            }
            while map.next_entry::<IgnoredAny, IgnoredAny>()?.is_some() {}
        }
        Ok(parsed)
    }
}

/// Extractor for the `"value"` property inside a modern memory object, matching
/// Kotlin `(element["value"] as? JsonPrimitive)?.content ?: continue`.
/// - String / bool / null -> `Ok(Some(content))`
/// - Array / object -> `Ok(None)` (skipped)
/// - Number -> `Err` (triggers `STATUS_FALLBACK` so kotlinx emits exact numeric literal content)
struct MaybePrimitiveContentSeed;

impl<'de> DeserializeSeed<'de> for MaybePrimitiveContentSeed {
    type Value = Option<Cow<'de, str>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for MaybePrimitiveContentSeed {
    type Value = Option<Cow<'de, str>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("any JSON value")
    }

    fn visit_borrowed_str<E: de::Error>(self, v: &'de str) -> Result<Self::Value, E> {
        Ok(Some(Cow::Borrowed(v)))
    }

    fn visit_str<E: de::Error>(self, v: &str) -> Result<Self::Value, E> {
        Ok(Some(Cow::Owned(v.to_owned())))
    }

    fn visit_string<E: de::Error>(self, v: String) -> Result<Self::Value, E> {
        Ok(Some(Cow::Owned(v)))
    }

    fn visit_bool<E: de::Error>(self, v: bool) -> Result<Self::Value, E> {
        Ok(Some(Cow::Borrowed(if v { "true" } else { "false" })))
    }

    fn visit_i64<E: de::Error>(self, _: i64) -> Result<Self::Value, E> {
        Err(E::custom("numeric primitive requires Kotlin fallback"))
    }

    fn visit_u64<E: de::Error>(self, _: u64) -> Result<Self::Value, E> {
        Err(E::custom("numeric primitive requires Kotlin fallback"))
    }

    fn visit_f64<E: de::Error>(self, _: f64) -> Result<Self::Value, E> {
        Err(E::custom("numeric primitive requires Kotlin fallback"))
    }

    fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
        Ok(Some(Cow::Borrowed("null")))
    }

    fn visit_none<E: de::Error>(self) -> Result<Self::Value, E> {
        Ok(Some(Cow::Borrowed("null")))
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        while seq.next_element::<IgnoredAny>()?.is_some() {}
        Ok(None)
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        if let Some(first_key) = map.next_key_seed(CowStrSeed)? {
            if first_key.as_ref() == NUMBER_TOKEN_KEY {
                let _: IgnoredAny = map.next_value()?;
                while map.next_entry::<IgnoredAny, IgnoredAny>()?.is_some() {}
                return Err(de::Error::custom("numeric primitive requires Kotlin fallback"));
            }
            let _: IgnoredAny = map.next_value()?;
            while map.next_entry::<IgnoredAny, IgnoredAny>()?.is_some() {}
        }
        Ok(None)
    }
}

/// Top-level memory entry value matching Kotlin `Memory.kt`:
/// - Modern object `{"value": <JsonPrimitive>, "updatedAt": ...}` -> `Ok(Some((content, updated_at)))`
/// - Legacy bare string / bool / null (`JsonPrimitive`) -> `Ok(Some((content, 0)))`
/// - JSON array (`else -> Unit`) or object without primitive `"value"` -> `Ok(None)`
/// - JSON number (`JsonPrimitive`) -> `Err` (triggers `STATUS_FALLBACK` for exact kotlinx content)
struct MemoryValueSeed;

impl<'de> DeserializeSeed<'de> for MemoryValueSeed {
    type Value = Option<(Cow<'de, str>, i64)>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for MemoryValueSeed {
    type Value = Option<(Cow<'de, str>, i64)>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("memory entry object or primitive")
    }

    fn visit_borrowed_str<E: de::Error>(self, v: &'de str) -> Result<Self::Value, E> {
        Ok(Some((Cow::Borrowed(v), 0)))
    }

    fn visit_str<E: de::Error>(self, v: &str) -> Result<Self::Value, E> {
        Ok(Some((Cow::Owned(v.to_owned()), 0)))
    }

    fn visit_string<E: de::Error>(self, v: String) -> Result<Self::Value, E> {
        Ok(Some((Cow::Owned(v), 0)))
    }

    fn visit_bool<E: de::Error>(self, v: bool) -> Result<Self::Value, E> {
        Ok(Some((Cow::Borrowed(if v { "true" } else { "false" }), 0)))
    }

    fn visit_i64<E: de::Error>(self, _: i64) -> Result<Self::Value, E> {
        Err(E::custom("numeric primitive requires Kotlin fallback"))
    }

    fn visit_u64<E: de::Error>(self, _: u64) -> Result<Self::Value, E> {
        Err(E::custom("numeric primitive requires Kotlin fallback"))
    }

    fn visit_f64<E: de::Error>(self, _: f64) -> Result<Self::Value, E> {
        Err(E::custom("numeric primitive requires Kotlin fallback"))
    }

    fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
        Ok(Some((Cow::Borrowed("null"), 0)))
    }

    fn visit_none<E: de::Error>(self) -> Result<Self::Value, E> {
        Ok(Some((Cow::Borrowed("null"), 0)))
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        while seq.next_element::<IgnoredAny>()?.is_some() {}
        Ok(None)
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut value: Option<Cow<'de, str>> = None;
        let mut updated_at = 0i64;
        let mut first = true;
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            // Under serde_json's `arbitrary_precision`, JSON numbers arrive in `deserialize_any`
            // as a 1-entry map with key `$serde_json::private::Number`. Fall back to Kotlin so
            // kotlinx.serialization preserves exact numeric literal `.content`.
            if first && key.as_ref() == NUMBER_TOKEN_KEY {
                let _: IgnoredAny = map.next_value()?;
                while map.next_entry::<IgnoredAny, IgnoredAny>()?.is_some() {}
                return Err(de::Error::custom("numeric primitive requires Kotlin fallback"));
            }
            first = false;
            match key.as_ref() {
                "value" => value = map.next_value_seed(MaybePrimitiveContentSeed)?,
                "updatedAt" => updated_at = map.next_value_seed(FlexibleUpdatedAtSeed)?,
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }
        Ok(value.map(|v| (v, updated_at)))
    }
}

struct MemoryRootSeed;

impl<'de> DeserializeSeed<'de> for MemoryRootSeed {
    type Value = Vec<(Cow<'de, str>, Cow<'de, str>, i64)>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for MemoryRootSeed {
    type Value = Vec<(Cow<'de, str>, Cow<'de, str>, i64)>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("root JSON object for memory.json")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut slots: Vec<(Cow<'de, str>, Option<(Cow<'de, str>, i64)>)> = Vec::new();
        let mut positions: HashMap<String, usize> = HashMap::new();
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            let entry = map.next_value_seed(MemoryValueSeed)?;
            if let Some(&existing) = positions.get(key.as_ref()) {
                slots[existing].1 = entry;
            } else {
                if slots.len() >= MAX_MEMORY_ENTRIES {
                    return Err(de::Error::custom("too many memory entries"));
                }
                let idx = slots.len();
                positions.insert(key.as_ref().to_owned(), idx);
                slots.push((key, entry));
            }
        }
        let mut out = Vec::with_capacity(slots.len());
        for (key, value_opt) in slots {
            if let Some((value, updated_at)) = value_opt {
                out.push((key, value, updated_at));
            }
        }
        Ok(out)
    }
}

fn read_memory_bytes(bytes: &[u8], prev_sha256: Option<&[u8; 32]>) -> Result<Vec<u8>, i32> {
    if bytes.len() > MAX_MEMORY_FILE_BYTES {
        return Err(STATUS_FALLBACK);
    }
    let digest = hash_bytes(bytes);
    if let Some(prev) = prev_sha256
        && &digest == prev
    {
        return Err(STATUS_UNCHANGED);
    }
    let Ok(text) = str::from_utf8(bytes) else {
        return Err(STATUS_FALLBACK);
    };
    // Kotlin `Char.isWhitespace()` treats 0x09..=0x0D and 0x1C..=0x20 as ASCII whitespace.
    let trimmed = text.trim_matches(|c: char| matches!(c as u32, 0x09..=0x0D | 0x1C..=0x20));
    if trimmed.is_empty() {
        return Err(STATUS_EMPTY);
    }
    // Non-ASCII leading whitespace (e.g. U+3000) is Kotlin-blank, not valid JSON; delegate to Kotlin.
    if trimmed.as_bytes()[0] >= 0x80 {
        return Err(STATUS_FALLBACK);
    }

    // Any serde_json error (including recursion depth > 128, numeric primitives, lone surrogates,
    // or genuinely corrupt JSON) delegates to Kotlin so kotlinx.serialization makes the final
    // parse vs quarantine decision.
    let mut de = serde_json::Deserializer::from_str(text);
    let parsed = match MemoryRootSeed.deserialize(&mut de) {
        Ok(entries) if de.end().is_ok() => entries,
        _ => return Err(STATUS_FALLBACK),
    };

    let mut out = Vec::with_capacity((40 + bytes.len()).min(256 * 1024));
    out.extend_from_slice(&MAGIC_MEM_READ.to_le_bytes());
    out.extend_from_slice(&digest);
    out.extend_from_slice(&(parsed.len() as u32).to_le_bytes());
    let limit = MAX_MEMORY_FILE_BYTES * 2 + 4096;
    for (key, value, updated_at) in &parsed {
        if !push_str_u16_bounded(&mut out, key, limit)
            || !push_str_u16_bounded(&mut out, value, limit)
            || !push_bytes_bounded(&mut out, &updated_at.to_le_bytes(), limit)
        {
            return Err(STATUS_FALLBACK);
        }
    }
    Ok(out)
}

fn read_memory_file_impl(path: &str, prev_sha256: Option<&[u8; 32]>) -> Result<Vec<u8>, i32> {
    let Ok(meta) = fs::metadata(path) else {
        return Err(STATUS_EMPTY);
    };
    if !meta.is_file() {
        return Err(STATUS_EMPTY);
    }
    if meta.len() > MAX_MEMORY_FILE_BYTES as u64 {
        return Err(STATUS_FALLBACK);
    }
    let Ok(bytes) = fs::read(path) else {
        return Err(STATUS_EMPTY);
    };
    read_memory_bytes(&bytes, prev_sha256)
}

/// Read `memory.json`, hash it with SHA-256, short-circuit with `STATUS_UNCHANGED` if the digest
/// matches `prev_sha256`, or parse modern/legacy entries in a single zero-DOM pass.
///
/// # Safety
/// `path_ptr` (`path_len` UTF-8 bytes) and `output` must be valid for the call duration. When
/// `has_prev_sha256` is true, `prev_sha256` must point to 32 readable bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_memory_read_file(
    path_ptr: *const u8,
    path_len: usize,
    prev_sha256: *const u8,
    has_prev_sha256: bool,
    output: *mut SearchBuffer,
) -> i32 {
    if output.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    clear_output_buffer(output);
    if path_ptr.is_null() || path_len == 0 || (has_prev_sha256 && prev_sha256.is_null()) {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let path_bytes = unsafe { slice::from_raw_parts(path_ptr, path_len) };
        let path = str::from_utf8(path_bytes).map_err(|_| STATUS_REQUEST_ERROR)?;
        let prev = if has_prev_sha256 {
            let raw = unsafe { slice::from_raw_parts(prev_sha256, 32) };
            let arr: &[u8; 32] = raw.try_into().map_err(|_| STATUS_REQUEST_ERROR)?;
            Some(arr)
        } else {
            None
        };
        let encoded = read_memory_file_impl(path, prev)?;
        write_output_buffer(output, encoded);
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

fn push_json_quoted_u16_track_surrogates(
    out: &mut Vec<u8>,
    units: &[u16],
    has_unpaired: &mut bool,
) -> Result<(), i32> {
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
                    *has_unpaired = true;
                    (b'?' as u32, 1)
                }
            } else if (0xdc00..=0xdfff).contains(&unit) {
                *has_unpaired = true;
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
fn push_raw_encode(out: &mut Vec<u8>, bytes: &[u8]) -> Result<(), i32> {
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

fn push_i64_ascii(out: &mut Vec<u8>, value: i64) -> Result<(), i32> {
    let mut buf = [0u8; 24];
    let mut pos = buf.len();
    let neg = value < 0;
    let mut rem = value.unsigned_abs();
    if rem == 0 {
        return push_raw_encode(out, b"0");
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
    push_raw_encode(out, &buf[pos..])
}

fn encode_memory_and_hash_impl<F>(
    updated_ats: &[i64],
    mut visit_str: F,
) -> Result<(Vec<u8>, [u8; 32], bool), i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    if updated_ats.len() > MAX_MEMORY_ENTRIES {
        return Err(STATUS_REQUEST_ERROR);
    }
    let mut out = Vec::with_capacity((updated_ats.len().saturating_mul(96) + 2).min(256 * 1024));
    let mut has_unpaired = false;
    push_raw_encode(&mut out, b"{")?;
    for (i, &updated_at) in updated_ats.iter().enumerate() {
        if i > 0 {
            push_raw_encode(&mut out, b",")?;
        }
        // Key at index 2*i
        let mut called = false;
        visit_str(i * 2, &mut |opt| {
            called = true;
            let units = opt.ok_or(STATUS_REQUEST_ERROR)?;
            push_json_quoted_u16_track_surrogates(&mut out, units, &mut has_unpaired)
        })?;
        if !called {
            return Err(STATUS_REQUEST_ERROR);
        }
        push_raw_encode(&mut out, b":{\"value\":")?;
        // Value at index 2*i + 1
        let mut val_called = false;
        visit_str(i * 2 + 1, &mut |opt| {
            val_called = true;
            let units = opt.ok_or(STATUS_REQUEST_ERROR)?;
            push_json_quoted_u16_track_surrogates(&mut out, units, &mut has_unpaired)
        })?;
        if !val_called {
            return Err(STATUS_REQUEST_ERROR);
        }
        push_raw_encode(&mut out, b",\"updatedAt\":")?;
        push_i64_ascii(&mut out, updated_at)?;
        push_raw_encode(&mut out, b"}")?;
    }
    push_raw_encode(&mut out, b"}")?;
    let digest = hash_bytes(&out);
    Ok((out, digest, has_unpaired))
}

/// Encode `MemoryStore` entries directly from UTF-16 strings into UTF-8 JSON bytes while
/// detecting unpaired surrogates and computing the SHA-256 digest in one FFI call.
///
/// # Safety
/// `updated_ats` (`count` entries when `count > 0`), `digest_out` (32 bytes), `has_unpaired_out`,
/// and `output` must be valid for the call duration. `visit_string` visits index `2*i` (key) and
/// `2*i + 1` (value) synchronously.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_memory_encode_and_hash(
    count: usize,
    updated_ats: *const i64,
    visit_string: Option<VisitStringFn>,
    visit_ctx: *mut c_void,
    digest_out: *mut u8,
    has_unpaired_out: *mut bool,
    output: *mut SearchBuffer,
) -> i32 {
    if output.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    clear_output_buffer(output);
    if digest_out.is_null()
        || has_unpaired_out.is_null()
        || (count != 0 && (updated_ats.is_null() || visit_string.is_none()))
    {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let ats = if count == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(updated_ats, count) }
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

        let (bytes, digest, has_unpaired) = encode_memory_and_hash_impl(ats, |idx, cb| {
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

        unsafe {
            ptr::copy_nonoverlapping(digest.as_ptr(), digest_out, 32);
            has_unpaired_out.write(has_unpaired);
        }
        write_output_buffer(output, bytes);
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

// ─── Part 2: SubagentRecords zero-DOM summary & usage projection ─────────────

#[derive(Clone, Copy)]
enum NestedSchemaKind {
    ToolCall,
    FileActivity,
}

struct ValidateNestedSeed(NestedSchemaKind);

impl<'de> DeserializeSeed<'de> for ValidateNestedSeed {
    type Value = ();

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ValidateNestedSeed {
    type Value = ();

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("nested StoredMessage metadata object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<(), A::Error> {
        let mut required = 0u8;
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match self.0 {
                NestedSchemaKind::ToolCall => match key.as_ref() {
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
                        let _: IgnoredAny = map.next_value()?;
                    }
                },
                NestedSchemaKind::FileActivity => match key.as_ref() {
                    "path" => {
                        map.next_value_seed(ValidateStringSeed)?;
                        required |= 1;
                    }
                    "kind" => {
                        let kind = map.next_value_seed(CowStrSeed)?;
                        if !matches!(
                            kind.as_ref(),
                            "CREATED"
                                | "MODIFIED"
                                | "DOWNLOADED"
                                | "DELIVERED"
                                | "DELETED"
                                | "MOVED"
                        ) {
                            return Err(de::Error::custom("unknown FileActivityKind"));
                        }
                        required |= 2;
                    }
                    "addedLines" | "removedLines" => {
                        let _ = map.next_value_seed(OptI32Seed)?;
                    }
                    "sizeBytes" => {
                        let _ = map.next_value_seed(OptI64Seed)?;
                    }
                    "description" => map.next_value_seed(ValidateStringSeed)?,
                    "previousPath" => map.next_value_seed(ValidateOptStringSeed)?,
                    _ => {
                        let _: IgnoredAny = map.next_value()?;
                    }
                },
            }
        }
        if required != 3 {
            return Err(de::Error::custom("missing required nested field"));
        }
        Ok(())
    }
}

struct ValidateNestedSeqSeed(NestedSchemaKind);

impl<'de> DeserializeSeed<'de> for ValidateNestedSeqSeed {
    type Value = ();

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for ValidateNestedSeqSeed {
    type Value = ();

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("nested metadata array")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<(), A::Error> {
        let mut count = 0usize;
        while seq.next_element_seed(ValidateNestedSeed(self.0))?.is_some() {
            count += 1;
            if count > MAX_NESTED_ITEMS {
                return Err(de::Error::custom("nested list budget exceeded"));
            }
        }
        Ok(())
    }
}

struct ChildRunConfigWire<'de> {
    profile_id: Cow<'de, str>,
    profile_name: Cow<'de, str>,
    assistant_id: Cow<'de, str>,
    assistant_name: Cow<'de, str>,
    provider_id: Cow<'de, str>,
    model: Cow<'de, str>,
    approval_mode: u8,
    allowed_tools: Vec<Cow<'de, str>>,
    allowed_actions: Vec<(Cow<'de, str>, Vec<Cow<'de, str>>)>,
    max_tool_rounds: i32,
    timeout_seconds: i32,
    extra_instructions: Cow<'de, str>,
}

struct AllowedActionsSeed;

impl<'de> DeserializeSeed<'de> for AllowedActionsSeed {
    type Value = Vec<(Cow<'de, str>, Vec<Cow<'de, str>>)>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for AllowedActionsSeed {
    type Value = Vec<(Cow<'de, str>, Vec<Cow<'de, str>>)>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("allowedActions map")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut out: Vec<(Cow<'de, str>, Vec<Cow<'de, str>>)> = Vec::new();
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            let values = map.next_value_seed(StrListSeed)?;
            if let Some(existing) = out.iter_mut().find(|(k, _)| k.as_ref() == key.as_ref()) {
                existing.1 = values;
            } else {
                if out.len() >= MAX_NESTED_ITEMS {
                    return Err(de::Error::custom("allowedActions budget exceeded"));
                }
                out.push((key, values));
            }
        }
        Ok(out)
    }
}

struct ChildRunConfigSeed;

impl<'de> DeserializeSeed<'de> for ChildRunConfigSeed {
    type Value = ChildRunConfigWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ChildRunConfigSeed {
    type Value = ChildRunConfigWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ChildRunConfig object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut config = ChildRunConfigWire {
            profile_id: Cow::Borrowed(""),
            profile_name: Cow::Borrowed("跟随父任务"),
            assistant_id: Cow::Borrowed(""),
            assistant_name: Cow::Borrowed("跟随父助手"),
            provider_id: Cow::Borrowed(""),
            model: Cow::Borrowed(""),
            approval_mode: 1, // ApprovalMode.ASK
            allowed_tools: Vec::new(),
            allowed_actions: Vec::new(),
            max_tool_rounds: 0,
            timeout_seconds: 0,
            extra_instructions: Cow::Borrowed(""),
        };
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "profileId" => config.profile_id = map.next_value_seed(CowStrSeed)?,
                "profileName" => config.profile_name = map.next_value_seed(CowStrSeed)?,
                "assistantId" => config.assistant_id = map.next_value_seed(CowStrSeed)?,
                "assistantName" => config.assistant_name = map.next_value_seed(CowStrSeed)?,
                "providerId" => config.provider_id = map.next_value_seed(CowStrSeed)?,
                "model" => config.model = map.next_value_seed(CowStrSeed)?,
                "approvalMode" => {
                    let raw = map.next_value_seed(CowStrSeed)?;
                    config.approval_mode = match raw.as_ref() {
                        "AUTO" => 0,
                        "ASK" => 1,
                        "DENY" => 2,
                        _ => return Err(de::Error::custom("unknown ApprovalMode")),
                    };
                }
                "allowedTools" => config.allowed_tools = map.next_value_seed(StrListSeed)?,
                "allowedActions" => config.allowed_actions = map.next_value_seed(AllowedActionsSeed)?,
                "maxToolRounds" => config.max_tool_rounds = map.next_value_seed(StrictI32Seed)?,
                "timeoutSeconds" => config.timeout_seconds = map.next_value_seed(StrictI32Seed)?,
                "extraInstructions" => config.extra_instructions = map.next_value_seed(CowStrSeed)?,
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }
        Ok(config)
    }
}

/// Validates a `ChildRunConfig` object without retaining any of its strings/collections.
struct ValidateChildRunConfigSeed;

impl<'de> DeserializeSeed<'de> for ValidateChildRunConfigSeed {
    type Value = ();

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ValidateChildRunConfigSeed {
    type Value = ();

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ChildRunConfig object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<(), A::Error> {
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "profileId" | "profileName" | "assistantId" | "assistantName" | "providerId"
                | "model" | "extraInstructions" => map.next_value_seed(ValidateStringSeed)?,
                "approvalMode" => {
                    let raw = map.next_value_seed(CowStrSeed)?;
                    if !matches!(raw.as_ref(), "AUTO" | "ASK" | "DENY") {
                        return Err(de::Error::custom("unknown ApprovalMode"));
                    }
                }
                "allowedTools" => map.next_value_seed(ValidateStringSeqSeed)?,
                "allowedActions" => {
                    struct ValidateActionsMap;
                    impl<'de> DeserializeSeed<'de> for ValidateActionsMap {
                        type Value = ();
                        fn deserialize<D: de::Deserializer<'de>>(
                            self,
                            deserializer: D,
                        ) -> Result<(), D::Error> {
                            deserializer.deserialize_map(self)
                        }
                    }
                    impl<'de> Visitor<'de> for ValidateActionsMap {
                        type Value = ();
                        fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                            f.write_str("allowedActions map")
                        }
                        fn visit_map<M: MapAccess<'de>>(
                            self,
                            mut inner: M,
                        ) -> Result<(), M::Error> {
                            let mut count = 0usize;
                            while inner.next_key_seed(ValidateStringSeed)?.is_some() {
                                count += 1;
                                if count > MAX_NESTED_ITEMS {
                                    return Err(de::Error::custom("allowedActions budget exceeded"));
                                }
                                inner.next_value_seed(ValidateStringSeqSeed)?;
                            }
                            Ok(())
                        }
                    }
                    map.next_value_seed(ValidateActionsMap)?;
                }
                "maxToolRounds" | "timeoutSeconds" => {
                    let _ = map.next_value_seed(StrictI32Seed)?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }
        Ok(())
    }
}

/// Streaming single-pass visitor over `messages: List<StoredMessage>` that computes `totalTokens`
/// without allocating any message text, reasoning, tool outputs, or base64 images.
struct MessageTokensSumSeed;

impl<'de> DeserializeSeed<'de> for MessageTokensSumSeed {
    type Value = i32;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<i32, D::Error> {
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for MessageTokensSumSeed {
    type Value = i32;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("messages array")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<i32, A::Error> {
        let mut total = 0i32;
        let mut count = 0usize;
        while let Some(msg_tokens) = seq.next_element_seed(SingleMessageTokensSeed)? {
            count += 1;
            if count > MAX_NESTED_ITEMS {
                return Err(de::Error::custom("messages budget exceeded"));
            }
            total = total.wrapping_add(msg_tokens);
        }
        Ok(total)
    }
}

struct SingleMessageTokensSeed;

impl<'de> DeserializeSeed<'de> for SingleMessageTokensSeed {
    type Value = i32;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<i32, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for SingleMessageTokensSeed {
    type Value = i32;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("StoredMessage object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<i32, A::Error> {
        let mut has_id = false;
        let mut role: Option<Cow<'de, str>> = None;
        let mut prompt_tokens = 0i32;
        let mut completion_tokens = 0i32;

        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "id" => {
                    map.next_value_seed(ValidateStringSeed)?;
                    has_id = true;
                }
                "role" => role = Some(map.next_value_seed(CowStrSeed)?),
                "promptTokens" => prompt_tokens = map.next_value_seed(StrictI32Seed)?,
                "completionTokens" => completion_tokens = map.next_value_seed(StrictI32Seed)?,
                "reasoningTokens" | "cachedTokens" => {
                    let _ = map.next_value_seed(StrictI32Seed)?;
                }
                "text" | "model" => map.next_value_seed(ValidateStringSeed)?,
                "reasoning" | "toolName" | "toolArgs" | "toolOutput" | "toolCallId"
                | "imageBase64" | "runId" | "traceNote" => {
                    map.next_value_seed(ValidateOptStringSeed)?;
                }
                "toolOk" => {
                    let _ = map.next_value_seed(OptBoolSeed)?;
                }
                "edited" | "steer" => {
                    let _ = map.next_value_seed(StrictBoolSeed)?;
                }
                "elapsedMs" | "firstTokenMs" | "timestamp" => {
                    let _ = map.next_value_seed(StrictI64Seed)?;
                }
                "runElapsedMs" => {
                    let _ = map.next_value_seed(OptI64Seed)?;
                }
                "imagesBase64" => map.next_value_seed(ValidateStringSeqSeed)?,
                "toolCalls" => map.next_value_seed(ValidateNestedSeqSeed(NestedSchemaKind::ToolCall))?,
                "fileActivities" => {
                    map.next_value_seed(ValidateNestedSeqSeed(NestedSchemaKind::FileActivity))?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }

        if !has_id {
            return Err(de::Error::custom("missing StoredMessage id"));
        }
        let role = role.ok_or_else(|| de::Error::custom("missing StoredMessage role"))?;
        if role.as_ref() == "assistant" {
            Ok(prompt_tokens.wrapping_add(completion_tokens).max(0))
        } else {
            Ok(0)
        }
    }
}

struct ChildRunSummaryWire<'de> {
    id: Cow<'de, str>,
    parent_chat_id: Cow<'de, str>,
    parent_run_id: Cow<'de, str>,
    name: Cow<'de, str>,
    status: u8,
    result: Cow<'de, str>,
    config: ChildRunConfigWire<'de>,
    created_at: Option<i64>,
    updated_at: Option<i64>,
    task: Cow<'de, str>,
    current_tool: Cow<'de, str>,
    status_line: Cow<'de, str>,
    finished_at: Option<i64>,
    total_tokens: i32,
}

struct ChildRunSummarySeed;

impl<'de> DeserializeSeed<'de> for ChildRunSummarySeed {
    type Value = ChildRunSummaryWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ChildRunSummarySeed {
    type Value = ChildRunSummaryWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ChildRunRecord object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut id: Option<Cow<'de, str>> = None;
        let mut parent_chat_id: Option<Cow<'de, str>> = None;
        let mut parent_run_id: Option<Cow<'de, str>> = None;
        let mut name: Option<Cow<'de, str>> = None;
        let mut task: Option<Cow<'de, str>> = None;
        let mut has_context = false;
        let mut config: Option<ChildRunConfigWire<'de>> = None;
        let mut status = 0u8; // SubagentStatus.QUEUED
        let mut total_tokens = 0i32;
        let mut current_tool: Cow<'de, str> = Cow::Borrowed("");
        let mut status_line: Cow<'de, str> = Cow::Borrowed("");
        let mut result: Cow<'de, str> = Cow::Borrowed("");
        let mut created_at: Option<i64> = None;
        let mut updated_at: Option<i64> = None;
        let mut finished_at: Option<i64> = None;

        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "id" => id = Some(map.next_value_seed(CowStrSeed)?),
                "parentChatId" => parent_chat_id = Some(map.next_value_seed(CowStrSeed)?),
                "parentRunId" => parent_run_id = Some(map.next_value_seed(CowStrSeed)?),
                "name" => name = Some(map.next_value_seed(CowStrSeed)?),
                "task" => task = Some(map.next_value_seed(CowStrSeed)?),
                "context" => {
                    map.next_value_seed(ValidateStringSeed)?;
                    has_context = true;
                }
                "config" => config = Some(map.next_value_seed(ChildRunConfigSeed)?),
                "status" => {
                    let raw = map.next_value_seed(CowStrSeed)?;
                    status = match raw.as_ref() {
                        "QUEUED" => 0,
                        "RUNNING" => 1,
                        "COMPLETED" => 2,
                        "FAILED" => 3,
                        "CANCELLED" => 4,
                        _ => return Err(de::Error::custom("unknown SubagentStatus")),
                    };
                }
                "messages" => total_tokens = map.next_value_seed(MessageTokensSumSeed)?,
                "liveText" | "liveReasoning" | "currentToolArgs" | "saveError" => {
                    map.next_value_seed(ValidateStringSeed)?;
                }
                "currentTool" => current_tool = map.next_value_seed(CowStrSeed)?,
                "statusLine" => status_line = map.next_value_seed(CowStrSeed)?,
                "result" => result = map.next_value_seed(CowStrSeed)?,
                "createdAt" => created_at = Some(map.next_value_seed(StrictI64Seed)?),
                "updatedAt" => updated_at = Some(map.next_value_seed(StrictI64Seed)?),
                "finishedAt" => finished_at = map.next_value_seed(OptI64Seed)?,
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }

        if !has_context {
            return Err(de::Error::custom("missing context"));
        }
        Ok(ChildRunSummaryWire {
            id: id.ok_or_else(|| de::Error::custom("missing id"))?,
            parent_chat_id: parent_chat_id
                .ok_or_else(|| de::Error::custom("missing parentChatId"))?,
            parent_run_id: parent_run_id
                .ok_or_else(|| de::Error::custom("missing parentRunId"))?,
            name: name.ok_or_else(|| de::Error::custom("missing name"))?,
            status,
            result,
            config: config.ok_or_else(|| de::Error::custom("missing config"))?,
            created_at,
            updated_at,
            task: task.ok_or_else(|| de::Error::custom("missing task"))?,
            current_tool,
            status_line,
            finished_at,
            total_tokens,
        })
    }
}

fn append_summary_payload(
    out: &mut Vec<u8>,
    summary: &ChildRunSummaryWire<'_>,
    created_at: i64,
    updated_at: i64,
    max_len: usize,
) -> bool {
    let flags = if summary.finished_at.is_some() {
        SUMMARY_FLAG_FINISHED_AT
    } else {
        0
    };
    if !push_bytes_bounded(out, &[summary.status, flags], max_len)
        || !push_str_u16_bounded(out, &summary.id, max_len)
        || !push_str_u16_bounded(out, &summary.parent_chat_id, max_len)
        || !push_str_u16_bounded(out, &summary.parent_run_id, max_len)
        || !push_str_u16_bounded(out, &summary.name, max_len)
        || !push_str_u16_capped(out, &summary.result, SUMMARY_TEXT_MAX_UNITS, max_len)
        || !push_str_u16_capped(out, &summary.task, SUMMARY_TEXT_MAX_UNITS, max_len)
        || !push_str_u16_bounded(out, &summary.current_tool, max_len)
        || !push_str_u16_bounded(out, &summary.status_line, max_len)
        || !push_bytes_bounded(out, &created_at.to_le_bytes(), max_len)
        || !push_bytes_bounded(out, &updated_at.to_le_bytes(), max_len)
        || !push_bytes_bounded(out, &summary.total_tokens.to_le_bytes(), max_len)
    {
        return false;
    }
    if let Some(finished_at) = summary.finished_at
        && !push_bytes_bounded(out, &finished_at.to_le_bytes(), max_len)
    {
        return false;
    }
    let cfg = &summary.config;
    if !push_bytes_bounded(out, &[cfg.approval_mode], max_len)
        || !push_bytes_bounded(out, &cfg.max_tool_rounds.to_le_bytes(), max_len)
        || !push_bytes_bounded(out, &cfg.timeout_seconds.to_le_bytes(), max_len)
        || !push_str_u16_bounded(out, &cfg.profile_id, max_len)
        || !push_str_u16_bounded(out, &cfg.profile_name, max_len)
        || !push_str_u16_bounded(out, &cfg.assistant_id, max_len)
        || !push_str_u16_bounded(out, &cfg.assistant_name, max_len)
        || !push_str_u16_bounded(out, &cfg.provider_id, max_len)
        || !push_str_u16_bounded(out, &cfg.model, max_len)
        || !push_str_u16_bounded(out, &cfg.extra_instructions, max_len)
        || !push_bytes_bounded(out, &(cfg.allowed_tools.len() as u32).to_le_bytes(), max_len)
    {
        return false;
    }
    for tool in &cfg.allowed_tools {
        if !push_str_u16_bounded(out, tool, max_len) {
            return false;
        }
    }
    if !push_bytes_bounded(
        out,
        &(cfg.allowed_actions.len() as u32).to_le_bytes(),
        max_len,
    ) {
        return false;
    }
    for (tool_name, actions) in &cfg.allowed_actions {
        if !push_str_u16_bounded(out, tool_name, max_len)
            || !push_bytes_bounded(out, &(actions.len() as u32).to_le_bytes(), max_len)
        {
            return false;
        }
        for action in actions {
            if !push_str_u16_bounded(out, action, max_len) {
                return false;
            }
        }
    }
    true
}

fn project_summary_from_bytes<'a>(
    bytes: &'a [u8],
) -> Result<(ChildRunSummaryWire<'a>, i64, i64), i32> {
    if bytes.len() > MAX_SUBAGENT_FILE_BYTES {
        return Err(STATUS_FALLBACK);
    }
    let Ok(text) = str::from_utf8(bytes) else {
        return Err(STATUS_FALLBACK);
    };
    // Any serde_json error (depth > 128, quoted numerics, lone surrogates, or corrupt JSON)
    // delegates to Kotlin's decoder so kotlinx.serialization makes the authoritative decision.
    let mut de = serde_json::Deserializer::from_str(text);
    let summary = match ChildRunSummarySeed.deserialize(&mut de) {
        Ok(value) if de.end().is_ok() => value,
        _ => return Err(STATUS_FALLBACK),
    };
    // Missing `createdAt` invokes Kotlin's `System.currentTimeMillis()` default -> fallback.
    let Some(created_at) = summary.created_at else {
        return Err(STATUS_FALLBACK);
    };
    let updated_at = summary.updated_at.unwrap_or(created_at);
    Ok((summary, created_at, updated_at))
}

fn project_summary_bytes_to_wire(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    let (summary, created_at, updated_at) = project_summary_from_bytes(bytes)?;
    let mut out = Vec::with_capacity(512);
    out.extend_from_slice(&MAGIC_SUBAGENT_SUMMARY.to_le_bytes());
    if !append_summary_payload(
        &mut out,
        &summary,
        created_at,
        updated_at,
        MAX_SUBAGENT_RESPONSE_BYTES,
    ) {
        return Err(STATUS_FALLBACK);
    }
    Ok(out)
}

/// Project a single `ChildRunRecord` JSON byte slice into a binary `ChildRunSummary`.
///
/// # Safety
/// `bytes_ptr` (`bytes_len` bytes) and `output` must be valid for the call duration.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_subagent_project_summary(
    bytes_ptr: *const u8,
    bytes_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if output.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    clear_output_buffer(output);
    if bytes_len != 0 && bytes_ptr.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let bytes = if bytes_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(bytes_ptr, bytes_len) }
        };
        let encoded = project_summary_bytes_to_wire(bytes)?;
        write_output_buffer(output, encoded);
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

fn split_json_stem(file_name: &str) -> Option<&str> {
    let (stem, ext) = file_name.rsplit_once('.')?;
    if ext == "json" { Some(stem) } else { None }
}

fn scan_summaries_dir_impl(dir_path: &str, expected_parent_chat_id: &str) -> Result<Vec<u8>, i32> {
    let dir = Path::new(dir_path);
    let Ok(read_dir) = fs::read_dir(dir) else {
        return Err(STATUS_EMPTY);
    };

    let mut out = Vec::with_capacity(1024);
    out.extend_from_slice(&MAGIC_SUBAGENT_SCAN.to_le_bytes());
    out.extend_from_slice(&0u32.to_le_bytes()); // placeholder for item_count
    let mut item_count = 0u32;
    let mut visited_files = 0usize;

    for entry_res in read_dir {
        let Ok(entry) = entry_res else { continue };
        let os_name = entry.file_name();
        let Some(file_name) = os_name.to_str() else {
            continue;
        };
        let Some(expected_id) = split_json_stem(file_name) else {
            continue;
        };
        let path = entry.path();
        let Ok(meta) = fs::metadata(&path) else {
            continue;
        };
        if !meta.is_file() {
            continue;
        }
        visited_files += 1;
        if visited_files > MAX_SUBAGENT_SCAN_FILES {
            return Err(STATUS_FALLBACK);
        }

        if meta.len() > MAX_SUBAGENT_FILE_BYTES as u64 {
            if !push_bytes_bounded(&mut out, &[SCAN_ITEM_NEEDS_FULL], MAX_SUBAGENT_RESPONSE_BYTES)
                || !push_str_u16_bounded(&mut out, file_name, MAX_SUBAGENT_RESPONSE_BYTES)
            {
                return Err(STATUS_FALLBACK);
            }
            item_count += 1;
            continue;
        }
        let Ok(bytes) = fs::read(&path) else {
            continue;
        };
        match project_summary_from_bytes(&bytes) {
            Ok((summary, created_at, updated_at)) => {
                if summary.parent_chat_id.as_ref() != expected_parent_chat_id
                    || summary.id.as_ref() != expected_id
                {
                    continue;
                }
                // Interrupted records (QUEUED=0, RUNNING=1) must be hydrated into live Entry objects.
                if summary.status == 0 || summary.status == 1 {
                    if !push_bytes_bounded(
                        &mut out,
                        &[SCAN_ITEM_NEEDS_FULL],
                        MAX_SUBAGENT_RESPONSE_BYTES,
                    ) || !push_str_u16_bounded(&mut out, file_name, MAX_SUBAGENT_RESPONSE_BYTES)
                    {
                        return Err(STATUS_FALLBACK);
                    }
                    item_count += 1;
                } else {
                    let checkpoint = out.len();
                    if !push_bytes_bounded(
                        &mut out,
                        &[SCAN_ITEM_SUMMARY],
                        MAX_SUBAGENT_RESPONSE_BYTES,
                    ) || !append_summary_payload(
                        &mut out,
                        &summary,
                        created_at,
                        updated_at,
                        MAX_SUBAGENT_RESPONSE_BYTES,
                    ) {
                        out.truncate(checkpoint);
                        return Err(STATUS_FALLBACK);
                    }
                    item_count += 1;
                }
            }
            Err(_) => {
                // Delegate any unparsed/fallback file to Kotlin `readRecord(file)` so kotlinx
                // makes the authoritative decision (depth > 128, quoted numerics, surrogates,
                // missing createdAt, or genuinely corrupt JSON).
                if !push_bytes_bounded(
                    &mut out,
                    &[SCAN_ITEM_NEEDS_FULL],
                    MAX_SUBAGENT_RESPONSE_BYTES,
                ) || !push_str_u16_bounded(&mut out, file_name, MAX_SUBAGENT_RESPONSE_BYTES)
                {
                    return Err(STATUS_FALLBACK);
                }
                item_count += 1;
            }
        }
    }

    out[4..8].copy_from_slice(&item_count.to_le_bytes());
    Ok(out)
}

/// Scan all `*.json` subagent record files in `dir_path` in ONE native call and project their
/// `ChildRunSummary` fields without loading full message transcripts into JVM memory.
///
/// # Safety
/// `dir_ptr`, `expected_parent_ptr`, and `output` must be valid for the call duration.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_subagent_scan_summaries(
    dir_ptr: *const u8,
    dir_len: usize,
    expected_parent_ptr: *const u8,
    expected_parent_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if output.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    clear_output_buffer(output);
    if dir_ptr.is_null()
        || dir_len == 0
        || (expected_parent_len != 0 && expected_parent_ptr.is_null())
    {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let dir_bytes = unsafe { slice::from_raw_parts(dir_ptr, dir_len) };
        let dir_path = str::from_utf8(dir_bytes).map_err(|_| STATUS_REQUEST_ERROR)?;
        let parent_bytes = if expected_parent_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(expected_parent_ptr, expected_parent_len) }
        };
        let parent_id = str::from_utf8(parent_bytes).map_err(|_| STATUS_REQUEST_ERROR)?;
        let encoded = scan_summaries_dir_impl(dir_path, parent_id)?;
        write_output_buffer(output, encoded);
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

// ─── Subagent zero-DOM usage projection (`SubagentRecords.usageSources`) ─────

struct AssistantUsageItem<'de> {
    index: u32,
    timestamp: i64,
    prompt_tokens: i32,
    completion_tokens: i32,
    reasoning_tokens: i32,
    cached_tokens: i32,
    model: Cow<'de, str>,
}

struct UsageMessagesWire<'de> {
    message_count: u32,
    assistants: Vec<AssistantUsageItem<'de>>,
    needs_fallback: bool,
}

struct UsageMessagesSeqSeed;

impl<'de> DeserializeSeed<'de> for UsageMessagesSeqSeed {
    type Value = UsageMessagesWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for UsageMessagesSeqSeed {
    type Value = UsageMessagesWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("messages array for usage projection")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        let mut count = 0u32;
        let mut assistants = Vec::new();
        let mut needs_fallback = false;
        while let Some(item) = seq.next_element_seed(SingleUsageMessageSeed)? {
            if count as usize >= MAX_NESTED_ITEMS {
                return Err(de::Error::custom("messages budget exceeded"));
            }
            if let Some(asst) = item {
                if let Some(ts) = asst.timestamp {
                    assistants.push(AssistantUsageItem {
                        index: count,
                        timestamp: ts,
                        prompt_tokens: asst.prompt_tokens,
                        completion_tokens: asst.completion_tokens,
                        reasoning_tokens: asst.reasoning_tokens,
                        cached_tokens: asst.cached_tokens,
                        model: asst.model,
                    });
                } else {
                    needs_fallback = true;
                }
            }
            count += 1;
        }
        Ok(UsageMessagesWire {
            message_count: count,
            assistants,
            needs_fallback,
        })
    }
}

struct ParsedAssistantUsage<'de> {
    timestamp: Option<i64>,
    prompt_tokens: i32,
    completion_tokens: i32,
    reasoning_tokens: i32,
    cached_tokens: i32,
    model: Cow<'de, str>,
}

struct SingleUsageMessageSeed;

impl<'de> DeserializeSeed<'de> for SingleUsageMessageSeed {
    type Value = Option<ParsedAssistantUsage<'de>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for SingleUsageMessageSeed {
    type Value = Option<ParsedAssistantUsage<'de>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("StoredMessage object for usage")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut has_id = false;
        let mut role: Option<Cow<'de, str>> = None;
        let mut model: Cow<'de, str> = Cow::Borrowed("");
        let mut timestamp: Option<i64> = None;
        let mut prompt_tokens = 0i32;
        let mut completion_tokens = 0i32;
        let mut reasoning_tokens = 0i32;
        let mut cached_tokens = 0i32;

        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "id" => {
                    map.next_value_seed(ValidateStringSeed)?;
                    has_id = true;
                }
                "role" => role = Some(map.next_value_seed(CowStrSeed)?),
                "model" => model = map.next_value_seed(CowStrSeed)?,
                "timestamp" => timestamp = Some(map.next_value_seed(StrictI64Seed)?),
                "promptTokens" => prompt_tokens = map.next_value_seed(StrictI32Seed)?,
                "completionTokens" => completion_tokens = map.next_value_seed(StrictI32Seed)?,
                "reasoningTokens" => reasoning_tokens = map.next_value_seed(StrictI32Seed)?,
                "cachedTokens" => cached_tokens = map.next_value_seed(StrictI32Seed)?,
                "text" => map.next_value_seed(ValidateStringSeed)?,
                "reasoning" | "toolName" | "toolArgs" | "toolOutput" | "toolCallId"
                | "imageBase64" | "runId" | "traceNote" => {
                    map.next_value_seed(ValidateOptStringSeed)?;
                }
                "toolOk" => {
                    let _ = map.next_value_seed(OptBoolSeed)?;
                }
                "edited" | "steer" => {
                    let _ = map.next_value_seed(StrictBoolSeed)?;
                }
                "elapsedMs" | "firstTokenMs" => {
                    let _ = map.next_value_seed(StrictI64Seed)?;
                }
                "runElapsedMs" => {
                    let _ = map.next_value_seed(OptI64Seed)?;
                }
                "imagesBase64" => map.next_value_seed(ValidateStringSeqSeed)?,
                "toolCalls" => map.next_value_seed(ValidateNestedSeqSeed(NestedSchemaKind::ToolCall))?,
                "fileActivities" => {
                    map.next_value_seed(ValidateNestedSeqSeed(NestedSchemaKind::FileActivity))?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }

        if !has_id {
            return Err(de::Error::custom("missing StoredMessage id"));
        }
        let role = role.ok_or_else(|| de::Error::custom("missing StoredMessage role"))?;
        if role.as_ref() == "assistant" {
            Ok(Some(ParsedAssistantUsage {
                timestamp,
                prompt_tokens,
                completion_tokens,
                reasoning_tokens,
                cached_tokens,
                model,
            }))
        } else {
            Ok(None)
        }
    }
}

struct ChildRunUsageWire<'de> {
    id: Cow<'de, str>,
    parent_chat_id: Cow<'de, str>,
    messages: UsageMessagesWire<'de>,
}

struct ChildRunUsageSeed;

impl<'de> DeserializeSeed<'de> for ChildRunUsageSeed {
    type Value = ChildRunUsageWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ChildRunUsageSeed {
    type Value = ChildRunUsageWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ChildRunRecord object for usage")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut id: Option<Cow<'de, str>> = None;
        let mut parent_chat_id: Option<Cow<'de, str>> = None;
        let mut has_parent_run_id = false;
        let mut has_name = false;
        let mut has_task = false;
        let mut has_context = false;
        let mut has_config = false;
        let mut messages = UsageMessagesWire {
            message_count: 0,
            assistants: Vec::new(),
            needs_fallback: false,
        };

        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "id" => id = Some(map.next_value_seed(CowStrSeed)?),
                "parentChatId" => parent_chat_id = Some(map.next_value_seed(CowStrSeed)?),
                "parentRunId" => {
                    map.next_value_seed(ValidateStringSeed)?;
                    has_parent_run_id = true;
                }
                "name" => {
                    map.next_value_seed(ValidateStringSeed)?;
                    has_name = true;
                }
                "task" => {
                    map.next_value_seed(ValidateStringSeed)?;
                    has_task = true;
                }
                "context" => {
                    map.next_value_seed(ValidateStringSeed)?;
                    has_context = true;
                }
                "config" => {
                    map.next_value_seed(ValidateChildRunConfigSeed)?;
                    has_config = true;
                }
                "status" => {
                    let raw = map.next_value_seed(CowStrSeed)?;
                    if !matches!(
                        raw.as_ref(),
                        "QUEUED" | "RUNNING" | "COMPLETED" | "FAILED" | "CANCELLED"
                    ) {
                        return Err(de::Error::custom("unknown SubagentStatus"));
                    }
                }
                "messages" => messages = map.next_value_seed(UsageMessagesSeqSeed)?,
                "liveText" | "liveReasoning" | "currentTool" | "currentToolArgs"
                | "statusLine" | "result" | "saveError" => {
                    map.next_value_seed(ValidateStringSeed)?;
                }
                "createdAt" | "updatedAt" => {
                    let _ = map.next_value_seed(StrictI64Seed)?;
                }
                "finishedAt" => {
                    let _ = map.next_value_seed(OptI64Seed)?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }

        if !(has_parent_run_id && has_name && has_task && has_context && has_config) {
            return Err(de::Error::custom("missing required ChildRunRecord field"));
        }
        Ok(ChildRunUsageWire {
            id: id.ok_or_else(|| de::Error::custom("missing id"))?,
            parent_chat_id: parent_chat_id
                .ok_or_else(|| de::Error::custom("missing parentChatId"))?,
            messages,
        })
    }
}

fn project_usage_from_bytes(
    bytes: &[u8],
    expected_id: &str,
    expected_parent_chat_id: &str,
) -> Result<Vec<u8>, i32> {
    if bytes.len() > MAX_SUBAGENT_FILE_BYTES {
        return Err(STATUS_FALLBACK);
    }
    let Ok(text) = str::from_utf8(bytes) else {
        return Err(STATUS_FALLBACK);
    };
    // Delegate any serde_json parse error to Kotlin (handles depth > 128, quoted numerics,
    // lone surrogates, or genuinely corrupt JSON); keep STATUS_CORRUPT only for id/parent mismatch.
    let mut de = serde_json::Deserializer::from_str(text);
    let parsed = match ChildRunUsageSeed.deserialize(&mut de) {
        Ok(value) if de.end().is_ok() => value,
        _ => return Err(STATUS_FALLBACK),
    };
    if parsed.id.as_ref() != expected_id || parsed.parent_chat_id.as_ref() != expected_parent_chat_id
    {
        return Err(STATUS_CORRUPT);
    }
    if parsed.messages.needs_fallback {
        return Err(STATUS_FALLBACK);
    }

    let mut out = Vec::with_capacity(12 + parsed.messages.assistants.len() * 48);
    out.extend_from_slice(&MAGIC_SUBAGENT_USAGE.to_le_bytes());
    out.extend_from_slice(&parsed.messages.message_count.to_le_bytes());
    out.extend_from_slice(&(parsed.messages.assistants.len() as u32).to_le_bytes());
    for item in &parsed.messages.assistants {
        if !push_bytes_bounded(&mut out, &item.index.to_le_bytes(), MAX_SUBAGENT_RESPONSE_BYTES)
            || !push_bytes_bounded(
                &mut out,
                &item.timestamp.to_le_bytes(),
                MAX_SUBAGENT_RESPONSE_BYTES,
            )
            || !push_bytes_bounded(
                &mut out,
                &item.prompt_tokens.to_le_bytes(),
                MAX_SUBAGENT_RESPONSE_BYTES,
            )
            || !push_bytes_bounded(
                &mut out,
                &item.completion_tokens.to_le_bytes(),
                MAX_SUBAGENT_RESPONSE_BYTES,
            )
            || !push_bytes_bounded(
                &mut out,
                &item.reasoning_tokens.to_le_bytes(),
                MAX_SUBAGENT_RESPONSE_BYTES,
            )
            || !push_bytes_bounded(
                &mut out,
                &item.cached_tokens.to_le_bytes(),
                MAX_SUBAGENT_RESPONSE_BYTES,
            )
            || !push_str_u16_bounded(&mut out, &item.model, MAX_SUBAGENT_RESPONSE_BYTES)
        {
            return Err(STATUS_FALLBACK);
        }
    }
    Ok(out)
}

fn project_usage_file_impl(
    path: &str,
    expected_id: &str,
    expected_parent_chat_id: &str,
) -> Result<Vec<u8>, i32> {
    let Ok(meta) = fs::metadata(path) else {
        return Err(STATUS_CORRUPT);
    };
    if !meta.is_file() {
        return Err(STATUS_CORRUPT);
    }
    if meta.len() > MAX_SUBAGENT_FILE_BYTES as u64 {
        return Err(STATUS_FALLBACK);
    }
    let Ok(bytes) = fs::read(path) else {
        return Err(STATUS_CORRUPT);
    };
    project_usage_from_bytes(&bytes, expected_id, expected_parent_chat_id)
}

/// Project only usage-relevant fields from a `ChildRunRecord` disk file for
/// `SubagentRecords.usageSources()`, validating full record schema without allocating message text.
///
/// # Safety
/// Pointer/length pairs and `output` must be valid for the call duration.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_subagent_project_usage(
    path_ptr: *const u8,
    path_len: usize,
    expected_id_ptr: *const u8,
    expected_id_len: usize,
    expected_parent_ptr: *const u8,
    expected_parent_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if output.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    clear_output_buffer(output);
    if path_ptr.is_null()
        || path_len == 0
        || (expected_id_len != 0 && expected_id_ptr.is_null())
        || (expected_parent_len != 0 && expected_parent_ptr.is_null())
    {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let path =
            str::from_utf8(unsafe { slice::from_raw_parts(path_ptr, path_len) })
                .map_err(|_| STATUS_REQUEST_ERROR)?;
        let expected_id = if expected_id_len == 0 {
            ""
        } else {
            str::from_utf8(unsafe { slice::from_raw_parts(expected_id_ptr, expected_id_len) })
                .map_err(|_| STATUS_REQUEST_ERROR)?
        };
        let expected_parent = if expected_parent_len == 0 {
            ""
        } else {
            str::from_utf8(unsafe {
                slice::from_raw_parts(expected_parent_ptr, expected_parent_len)
            })
            .map_err(|_| STATUS_REQUEST_ERROR)?
        };
        let encoded = project_usage_file_impl(path, expected_id, expected_parent)?;
        write_output_buffer(output, encoded);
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
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn temp_dir(tag: &str) -> std::path::PathBuf {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("sx-mem-subagent-{tag}-{nonce}"));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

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
    fn memory_read_modern_legacy_primitives_order_and_unchanged_short_circuit() {
        let dir = temp_dir("mem-read");
        let path = dir.join("memory.json");
        let payload = concat!(
            "{",
            r#""city":{"value":"杭州","updatedAt":1700000001234,"extra":true},"#,
            r#""old":"老笔记","#,
            r#""skipArr":[1,2,3],"#,
            r#""boolTop":true,"#,
            r#""nullTop":null,"#,
            r#""boolVal":{"value":false,"updatedAt":11},"#,
            r#""nullVal":{"value":null,"updatedAt":22},"#,
            r#""skipMissingVal":{"updatedAt":999},"#,
            r#""skipObjVal":{"value":{"nested":1}},"#,
            r#""strAt":{"value":"ok","updatedAt":"555"},"#,
            r#""floatAt":{"value":"f","updatedAt":12.5},"#,
            r#""dup":"first","#,
            r#""dup":{"value":"second","updatedAt":77}"#,
            "}"
        );
        fs::write(&path, payload).unwrap();
        let path_str = path.to_str().unwrap();

        let bytes = read_memory_file_impl(path_str, None).unwrap();
        let mut pos = 0usize;
        assert_eq!(read_u32(&bytes, &mut pos), MAGIC_MEM_READ);
        let digest: [u8; 32] = bytes[pos..pos + 32].try_into().unwrap();
        pos += 32;
        assert_eq!(digest, hash_bytes(payload.as_bytes()));
        let count = read_u32(&bytes, &mut pos);
        assert_eq!(count, 9);

        let mut decoded = Vec::new();
        for _ in 0..count {
            let k = read_u16_str(&bytes, &mut pos);
            let v = read_u16_str(&bytes, &mut pos);
            let at = read_i64(&bytes, &mut pos);
            decoded.push((k, v, at));
        }
        assert_eq!(pos, bytes.len());
        assert_eq!(
            decoded,
            vec![
                ("city".to_string(), "杭州".to_string(), 1700000001234),
                ("old".to_string(), "老笔记".to_string(), 0),
                ("boolTop".to_string(), "true".to_string(), 0),
                ("nullTop".to_string(), "null".to_string(), 0),
                ("boolVal".to_string(), "false".to_string(), 11),
                ("nullVal".to_string(), "null".to_string(), 22),
                ("strAt".to_string(), "ok".to_string(), 555),
                ("floatAt".to_string(), "f".to_string(), 0),
                ("dup".to_string(), "second".to_string(), 77),
            ]
        );

        // Numeric primitives (top-level or inside "value") trigger STATUS_FALLBACK so Kotlin
        // preserves exact kotlinx JsonPrimitive.content without dropping notes.
        let top_num = dir.join("top_num.json");
        fs::write(&top_num, r#"{"n":42}"#).unwrap();
        assert_eq!(
            read_memory_file_impl(top_num.to_str().unwrap(), None),
            Err(STATUS_FALLBACK)
        );
        let obj_num = dir.join("obj_num.json");
        fs::write(&obj_num, r#"{"n":{"value":42,"updatedAt":5}}"#).unwrap();
        assert_eq!(
            read_memory_file_impl(obj_num.to_str().unwrap(), None),
            Err(STATUS_FALLBACK)
        );

        // Unchanged SHA-256 short-circuits with STATUS_UNCHANGED and allocates 0 output bytes via FFI.
        assert_eq!(
            read_memory_file_impl(path_str, Some(&digest)),
            Err(STATUS_UNCHANGED)
        );
        let mut out = SearchBuffer {
            data: ptr::null_mut(),
            len: 999,
        };
        let status = unsafe {
            sx_memory_read_file(
                path_str.as_ptr(),
                path_str.len(),
                digest.as_ptr(),
                true,
                &mut out,
            )
        };
        assert_eq!(status, STATUS_UNCHANGED);
        assert!(out.data.is_null());
        assert_eq!(out.len, 0);

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn memory_read_handles_missing_kotlin_blank_fallback_on_errors_and_surrogates() {
        let dir = temp_dir("mem-edges");
        let missing = dir.join("missing.json");
        assert_eq!(
            read_memory_file_impl(missing.to_str().unwrap(), None),
            Err(STATUS_EMPTY)
        );

        // Kotlin isBlank() whitespace including \u000B, \u000C, \u001C..\u001F -> STATUS_EMPTY (never quarantined)
        let blank = dir.join("blank.json");
        for ws in ["  \r\n\t  ", "\u{000C}", "\u{000B}\u{001C}\u{001F}"] {
            fs::write(&blank, ws).unwrap();
            assert_eq!(
                read_memory_file_impl(blank.to_str().unwrap(), None),
                Err(STATUS_EMPTY),
                "expected empty for Kotlin blank {ws:?}"
            );
        }

        // Parse errors and non-objects delegate via STATUS_FALLBACK so Kotlin makes the
        // authoritative parse vs quarantine decision.
        let corrupt = dir.join("corrupt.json");
        for case in [
            "{ 这不是 json",
            "[]",
            "12345",
            "\"hello\"",
            "true",
            "null",
            "{}{\"a\":1}",
        ] {
            fs::write(&corrupt, case).unwrap();
            assert_eq!(
                read_memory_file_impl(corrupt.to_str().unwrap(), None),
                Err(STATUS_FALLBACK),
                "expected fallback for {case}"
            );
        }

        // Depth-200 nested junk under an unknown key is never falsely ruled corrupt
        // (either parsed natively via IgnoredAny or delegated via STATUS_FALLBACK).
        let deep_junk = format!(
            "{{\"k\":{{\"value\":\"v\",\"extra\":{}0{}}}}}",
            "[".repeat(200),
            "]".repeat(200)
        );
        fs::write(&corrupt, &deep_junk).unwrap();
        let deep_res = read_memory_file_impl(corrupt.to_str().unwrap(), None);
        assert_ne!(deep_res, Err(STATUS_CORRUPT));
        if let Ok(buf) = deep_res {
            let mut pos = 36;
            assert_eq!(read_u32(&buf, &mut pos), 1);
            assert_eq!(read_u16_str(&buf, &mut pos), "k");
            assert_eq!(read_u16_str(&buf, &mut pos), "v");
        }

        // Unpaired surrogate escape -> STATUS_FALLBACK (so Kotlin can decode identically)
        let lone = dir.join("lone.json");
        fs::write(&lone, r#"{"k":"\uD800"}"#).unwrap();
        assert_eq!(
            read_memory_file_impl(lone.to_str().unwrap(), None),
            Err(STATUS_FALLBACK)
        );

        // Valid surrogate pair -> STATUS_OK with decoded emoji
        let emoji = dir.join("emoji.json");
        fs::write(&emoji, r#"{"e":"\uD83D\uDE00"}"#).unwrap();
        let buf = read_memory_file_impl(emoji.to_str().unwrap(), None).unwrap();
        let mut pos = 36;
        assert_eq!(read_u32(&buf, &mut pos), 1);
        assert_eq!(read_u16_str(&buf, &mut pos), "e");
        assert_eq!(read_u16_str(&buf, &mut pos), "😀");

        // Invalid UTF-8 -> STATUS_FALLBACK
        let invalid_utf8 = dir.join("bad_utf8.json");
        fs::write(&invalid_utf8, [0x7b, 0xff, 0x7d]).unwrap();
        assert_eq!(
            read_memory_file_impl(invalid_utf8.to_str().unwrap(), None),
            Err(STATUS_FALLBACK)
        );

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn memory_encode_and_hash_matches_json_and_tracks_surrogates() {
        // Normal CJK, emoji surrogate pair, escapes, control chars
        let keys: Vec<Vec<u16>> = vec![
            "city".encode_utf16().collect(),
            "k\"\\\n\x01".encode_utf16().collect(),
        ];
        let vals: Vec<Vec<u16>> = vec![
            "杭州😀".encode_utf16().collect(),
            "a\tb\rc\x08\x0c".encode_utf16().collect(),
        ];
        let ats = [1700000001234i64, -42i64];

        let (bytes, digest, has_unpaired) = encode_memory_and_hash_impl(&ats, |idx, cb| {
            let slice = if idx % 2 == 0 {
                &keys[idx / 2]
            } else {
                &vals[idx / 2]
            };
            cb(Some(slice))
        })
        .unwrap();
        let expected = concat!(
            r#"{"city":{"value":"杭州😀","updatedAt":1700000001234},"#,
            r#""k\"\\\n\u0001":{"value":"a\tb\rc\b\f","updatedAt":-42}}"#
        );
        assert_eq!(str::from_utf8(&bytes).unwrap(), expected);
        assert_eq!(digest, hash_bytes(expected.as_bytes()));
        assert!(!has_unpaired);

        // Unpaired surrogates in key and value -> replaced with '?' and flagged
        let bad_keys: Vec<Vec<u16>> = vec![vec![b'k' as u16, 0xD800]];
        let bad_vals: Vec<Vec<u16>> = vec![vec![b'v' as u16, 0xDC00]];
        let bad_ats = [100i64];
        let (bytes2, digest2, has_unpaired2) =
            encode_memory_and_hash_impl(&bad_ats, |idx, cb| {
                let slice = if idx % 2 == 0 {
                    &bad_keys[idx / 2]
                } else {
                    &bad_vals[idx / 2]
                };
                cb(Some(slice))
            })
            .unwrap();
        let expected2 = r#"{"k?":{"value":"v?","updatedAt":100}}"#;
        assert_eq!(str::from_utf8(&bytes2).unwrap(), expected2);
        assert_eq!(digest2, hash_bytes(expected2.as_bytes()));
        assert!(has_unpaired2);

        // Empty map -> "{}"
        let (empty_bytes, empty_digest, empty_unpaired) =
            encode_memory_and_hash_impl(&[], |_, _| unreachable!()).unwrap();
        assert_eq!(empty_bytes, b"{}");
        assert_eq!(empty_digest, hash_bytes(b"{}"));
        assert!(!empty_unpaired);
    }

    fn sample_child_record_json(id: &str, parent_chat_id: &str, status: &str, huge_text_len: usize) -> String {
        let huge = "中文payload🚀".repeat(huge_text_len / 12 + 1);
        let long_result = "R".repeat(300);
        let long_task = "T".repeat(260);
        format!(
            concat!(
                r#"{{"id":"{id}","parentChatId":"{parent}","parentRunId":"run-9","#,
                r#""name":"审计子任务","task":"{task}","context":"huge context {huge}","#,
                r#""config":{{"profileId":"p1","profileName":"模板A","assistantId":"a1","#,
                r#""assistantName":"审查助手","providerId":"prov1","model":"gpt-5","#,
                r#""approvalMode":"DENY","allowedTools":["read_file","grep"],"#,
                r#""allowedActions":{{"shell":["status","diff"]}},"maxToolRounds":8,"#,
                r#""timeoutSeconds":120,"extraInstructions":"be careful"}},"#,
                r#""status":"{status}","messages":["#,
                r#"{{"id":"m0","role":"user","text":"{huge}","timestamp":1000,"promptTokens":999,"completionTokens":999}},"#,
                r#"{{"id":"m1","role":"assistant","text":"{huge}","reasoning":"think {huge}","#,
                r#""model":"gpt-5","promptTokens":120,"completionTokens":45,"reasoningTokens":10,"cachedTokens":20,"#,
                r#""timestamp":2000,"toolCalls":[{{"id":"tc1","name":"read_file","arguments":"{{}}"}}],"#,
                r#""fileActivities":[{{"path":"a.rs","kind":"MODIFIED","addedLines":3,"removedLines":1,"sizeBytes":99,"description":"fix","previousPath":null}}]}},"#,
                r#"{{"id":"m2","role":"tool","toolName":"read_file","toolOutput":"{huge}","toolOk":true,"toolCallId":"tc1","timestamp":2100}},"#,
                r#"{{"id":"m3","role":"assistant","text":"final","model":"claude-4","promptTokens":200,"completionTokens":80,"timestamp":3000}},"#,
                r#"{{"id":"m4","role":"assistant","text":"neg","model":"gpt-5","promptTokens":-50,"completionTokens":10,"timestamp":3500}}"#,
                r#"],"liveText":"draft","liveReasoning":"","currentTool":"grep","currentToolArgs":"{{}}","#,
                r#""statusLine":"done line","result":"{result}","createdAt":1000,"updatedAt":3600,"finishedAt":3600,"saveError":""}}"#
            ),
            id = id,
            parent = parent_chat_id,
            status = status,
            task = long_task,
            huge = huge,
            result = long_result,
        )
    }

    #[test]
    fn subagent_project_summary_skips_huge_messages_and_sums_exact_tokens() {
        let json = sample_child_record_json("child_1", "chat_1", "COMPLETED", 200_000);
        let wire = project_summary_bytes_to_wire(json.as_bytes()).unwrap();
        let mut pos = 0usize;
        assert_eq!(read_u32(&wire, &mut pos), MAGIC_SUBAGENT_SUMMARY);
        assert_eq!(wire[pos], 2); // COMPLETED
        pos += 1;
        assert_eq!(wire[pos], SUMMARY_FLAG_FINISHED_AT);
        pos += 1;
        assert_eq!(read_u16_str(&wire, &mut pos), "child_1");
        assert_eq!(read_u16_str(&wire, &mut pos), "chat_1");
        assert_eq!(read_u16_str(&wire, &mut pos), "run-9");
        assert_eq!(read_u16_str(&wire, &mut pos), "审计子任务");
        assert_eq!(read_u16_str(&wire, &mut pos), "R".repeat(240));
        assert_eq!(read_u16_str(&wire, &mut pos), "T".repeat(240));
        assert_eq!(read_u16_str(&wire, &mut pos), "grep");
        assert_eq!(read_u16_str(&wire, &mut pos), "done line");
        assert_eq!(read_i64(&wire, &mut pos), 1000);
        assert_eq!(read_i64(&wire, &mut pos), 3600);
        // m0 is user (ignored), m1 = 120+45 = 165, m2 is tool (ignored), m3 = 200+80 = 280, m4 = (-50+10).max(0) = 0
        assert_eq!(read_i32(&wire, &mut pos), 445);
        assert_eq!(read_i64(&wire, &mut pos), 3600); // finishedAt

        // Config
        assert_eq!(wire[pos], 2); // DENY
        pos += 1;
        assert_eq!(read_i32(&wire, &mut pos), 8);
        assert_eq!(read_i32(&wire, &mut pos), 120);
        assert_eq!(read_u16_str(&wire, &mut pos), "p1");
        assert_eq!(read_u16_str(&wire, &mut pos), "模板A");
        assert_eq!(read_u16_str(&wire, &mut pos), "a1");
        assert_eq!(read_u16_str(&wire, &mut pos), "审查助手");
        assert_eq!(read_u16_str(&wire, &mut pos), "prov1");
        assert_eq!(read_u16_str(&wire, &mut pos), "gpt-5");
        assert_eq!(read_u16_str(&wire, &mut pos), "be careful");
        assert_eq!(read_u32(&wire, &mut pos), 2);
        assert_eq!(read_u16_str(&wire, &mut pos), "read_file");
        assert_eq!(read_u16_str(&wire, &mut pos), "grep");
        assert_eq!(read_u32(&wire, &mut pos), 1);
        assert_eq!(read_u16_str(&wire, &mut pos), "shell");
        assert_eq!(read_u32(&wire, &mut pos), 2);
        assert_eq!(read_u16_str(&wire, &mut pos), "status");
        assert_eq!(read_u16_str(&wire, &mut pos), "diff");
        assert_eq!(pos, wire.len());
    }

    #[test]
    fn subagent_scan_dir_handles_completed_interrupted_corrupt_mismatched_and_fallback() {
        let dir = temp_dir("sub-scan");
        fs::write(
            dir.join("done1.json"),
            sample_child_record_json("done1", "chat_x", "COMPLETED", 2048),
        )
        .unwrap();
        fs::write(
            dir.join("running1.json"),
            sample_child_record_json("running1", "chat_x", "RUNNING", 512),
        )
        .unwrap();
        // Wrong parentChatId -> skipped
        fs::write(
            dir.join("other_parent.json"),
            sample_child_record_json("other_parent", "chat_other", "COMPLETED", 128),
        )
        .unwrap();
        // Wrong id vs filename -> skipped
        fs::write(
            dir.join("wrong_stem.json"),
            sample_child_record_json("different_id", "chat_x", "COMPLETED", 128),
        )
        .unwrap();
        // Corrupt JSON, invalid nested message, depth-200 unknown key, quoted numerics, and missing createdAt
        // all emit SCAN_ITEM_NEEDS_FULL so Kotlin's decoder makes the authoritative skip vs accept decision.
        fs::write(dir.join("corrupt.json"), "{ not valid").unwrap();
        fs::write(
            dir.join("bad_msg.json"),
            r#"{"id":"bad_msg","parentChatId":"chat_x","parentRunId":"r","name":"n","task":"t","context":"","config":{},"status":"COMPLETED","messages":[{"id":"m1","role":"assistant","promptTokens":"oops"}],"createdAt":1}"#,
        )
        .unwrap();
        let deep_record = format!(
            r#"{{"id":"deep_1","parentChatId":"chat_x","parentRunId":"r","name":"n","task":"t","context":"","config":{{}},"status":"COMPLETED","createdAt":1,"unknown":{open}0{close}}}"#,
            open = "[".repeat(200),
            close = "]".repeat(200),
        );
        fs::write(dir.join("deep_1.json"), &deep_record).unwrap();
        let quoted_num_record = r#"{"id":"quoted_1","parentChatId":"chat_x","parentRunId":"r","name":"n","task":"t","context":"","config":{},"status":"COMPLETED","messages":[{"id":"m1","role":"assistant","promptTokens":"120","timestamp":2}],"createdAt":"1000"}"#;
        fs::write(dir.join("quoted_1.json"), quoted_num_record).unwrap();
        fs::write(
            dir.join("no_ts.json"),
            r#"{"id":"no_ts","parentChatId":"chat_x","parentRunId":"r","name":"n","task":"t","context":"","config":{},"status":"COMPLETED"}"#,
        )
        .unwrap();
        // Non-json ignored
        fs::write(dir.join("notes.txt"), "ignore me").unwrap();

        // Direct summary & usage projections must never return STATUS_CORRUPT for depth-200
        // unknown keys (parsed natively or fallback) and must return STATUS_FALLBACK for quoted numerics.
        let deep_summary = project_summary_bytes_to_wire(deep_record.as_bytes());
        assert_ne!(deep_summary, Err(STATUS_CORRUPT));
        let deep_usage = project_usage_from_bytes(deep_record.as_bytes(), "deep_1", "chat_x");
        assert_ne!(deep_usage, Err(STATUS_CORRUPT));
        assert_eq!(
            project_summary_bytes_to_wire(quoted_num_record.as_bytes()),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            project_usage_from_bytes(quoted_num_record.as_bytes(), "quoted_1", "chat_x"),
            Err(STATUS_FALLBACK)
        );

        let wire = scan_summaries_dir_impl(dir.to_str().unwrap(), "chat_x").unwrap();
        let mut pos = 0usize;
        assert_eq!(read_u32(&wire, &mut pos), MAGIC_SUBAGENT_SCAN);
        let item_count = read_u32(&wire, &mut pos);
        assert_eq!(item_count, 7);

        let mut summaries = Vec::new();
        let mut needs_full = Vec::new();
        for _ in 0..item_count {
            let tag = wire[pos];
            pos += 1;
            if tag == SCAN_ITEM_SUMMARY {
                let status = wire[pos];
                let flags = wire[pos + 1];
                pos += 2;
                let id = read_u16_str(&wire, &mut pos);
                let _parent = read_u16_str(&wire, &mut pos);
                let _run = read_u16_str(&wire, &mut pos);
                let _name = read_u16_str(&wire, &mut pos);
                let _result = read_u16_str(&wire, &mut pos);
                let _task = read_u16_str(&wire, &mut pos);
                let _tool = read_u16_str(&wire, &mut pos);
                let _line = read_u16_str(&wire, &mut pos);
                let _created = read_i64(&wire, &mut pos);
                let _updated = read_i64(&wire, &mut pos);
                let tokens = read_i32(&wire, &mut pos);
                if flags & SUMMARY_FLAG_FINISHED_AT != 0 {
                    let _finished = read_i64(&wire, &mut pos);
                }
                // Skip config
                pos += 1 + 4 + 4;
                for _ in 0..7 {
                    let _ = read_u16_str(&wire, &mut pos);
                }
                let tools_n = read_u32(&wire, &mut pos);
                for _ in 0..tools_n {
                    let _ = read_u16_str(&wire, &mut pos);
                }
                let actions_n = read_u32(&wire, &mut pos);
                for _ in 0..actions_n {
                    let _ = read_u16_str(&wire, &mut pos);
                    let list_n = read_u32(&wire, &mut pos);
                    for _ in 0..list_n {
                        let _ = read_u16_str(&wire, &mut pos);
                    }
                }
                summaries.push((id, status, tokens));
            } else {
                assert_eq!(tag, SCAN_ITEM_NEEDS_FULL);
                needs_full.push(read_u16_str(&wire, &mut pos));
            }
        }
        assert_eq!(pos, wire.len());
        summaries.sort();
        assert_eq!(
            summaries,
            vec![
                ("deep_1".to_string(), 2, 0),
                ("done1".to_string(), 2, 445),
            ]
        );
        needs_full.sort();
        assert_eq!(
            needs_full,
            vec![
                "bad_msg.json".to_string(),
                "corrupt.json".to_string(),
                "no_ts.json".to_string(),
                "quoted_1.json".to_string(),
                "running1.json".to_string(),
            ]
        );

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn subagent_project_usage_extracts_exact_assistant_indices_and_validates_schema() {
        let dir = temp_dir("sub-usage");
        let file = dir.join("child_1.json");
        fs::write(
            &file,
            sample_child_record_json("child_1", "chat_1", "COMPLETED", 65_536),
        )
        .unwrap();

        let wire = project_usage_file_impl(file.to_str().unwrap(), "child_1", "chat_1").unwrap();
        let mut pos = 0usize;
        assert_eq!(read_u32(&wire, &mut pos), MAGIC_SUBAGENT_USAGE);
        assert_eq!(read_u32(&wire, &mut pos), 5); // 5 total messages
        assert_eq!(read_u32(&wire, &mut pos), 3); // 3 assistant messages (indices 1, 3, 4)

        let a1 = (
            read_u32(&wire, &mut pos),
            read_i64(&wire, &mut pos),
            read_i32(&wire, &mut pos),
            read_i32(&wire, &mut pos),
            read_i32(&wire, &mut pos),
            read_i32(&wire, &mut pos),
            read_u16_str(&wire, &mut pos),
        );
        assert_eq!(a1, (1, 2000, 120, 45, 10, 20, "gpt-5".to_string()));

        let a2 = (
            read_u32(&wire, &mut pos),
            read_i64(&wire, &mut pos),
            read_i32(&wire, &mut pos),
            read_i32(&wire, &mut pos),
            read_i32(&wire, &mut pos),
            read_i32(&wire, &mut pos),
            read_u16_str(&wire, &mut pos),
        );
        assert_eq!(a2, (3, 3000, 200, 80, 0, 0, "claude-4".to_string()));

        let a3 = (
            read_u32(&wire, &mut pos),
            read_i64(&wire, &mut pos),
            read_i32(&wire, &mut pos),
            read_i32(&wire, &mut pos),
            read_i32(&wire, &mut pos),
            read_i32(&wire, &mut pos),
            read_u16_str(&wire, &mut pos),
        );
        assert_eq!(a3, (4, 3500, -50, 10, 0, 0, "gpt-5".to_string()));
        assert_eq!(pos, wire.len());

        // Mismatched expected_id or expected_parent -> STATUS_CORRUPT
        assert_eq!(
            project_usage_file_impl(file.to_str().unwrap(), "other", "chat_1"),
            Err(STATUS_CORRUPT)
        );
        assert_eq!(
            project_usage_file_impl(file.to_str().unwrap(), "child_1", "other_chat"),
            Err(STATUS_CORRUPT)
        );

        let _ = fs::remove_dir_all(&dir);
    }
}
