//! Zero-DOM Safe Rust wire codecs and command helpers for runtime hot paths:
//! 1. `SubagentRecords` full `ChildRunRecord` (file read / bytes decode / JSON encode)
//! 2. `ChatRepository` `LiveDraft` and `List<StoredMessage>` snapshots (file read / bytes decode / JSON encode)
//! 3. `TerminalSessionManager` `List<TerminalInfo>` snapshots (file read / bytes decode / JSON encode with `encodeDefaults = false`)
//! 4. `SlashCommand` parsing, JSON object argument parsing, and command filtering
//!
//! Strict parity policy:
//! - No `unwrap()` / `expect()` panics on untrusted input; all FFI entries wrap in `catch_unwind`.
//! - All file reads use `O_NONBLOCK` (Linux/Android) + pre/post regular-file metadata checks + bounded chunked reads.
//! - Any `serde_json` parse error, recursion-limit error, trailing tokens, quoted numeric/bool,
//!   out-of-range numeric, missing required field, missing dynamic-default timestamp/createdAt,
//!   duplicate key, invalid UTF-8, or surrogate escape returns `STATUS_FALLBACK` so Kotlin handles
//!   it authoritatively.

use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer, is_caseless_non_ascii};
use memchr::memchr_iter;
use serde::de::{self, DeserializeSeed, IgnoredAny, MapAccess, SeqAccess, Visitor};
use std::borrow::Cow;
use std::collections::HashSet;
use std::ffi::c_void;
use std::fmt;
use std::fs::{File, OpenOptions};
use std::io::{self, Read};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::Path;
use std::ptr;
use std::slice;

pub const STATUS_FALLBACK: i32 = 4;
pub const STATUS_MISSING: i32 = 5;
pub const STATUS_NOT_MATCH: i32 = 6;

const MAGIC_CHILD_RECORD: u32 = 0x3152_4353; // "SCR1"
const MAGIC_LIVE_DRAFT: u32 = 0x3144_4C53; // "SLD1"
const MAGIC_MSG_LIST: u32 = 0x314C_4D53; // "SML1"
const MAGIC_TERMINAL_LIST: u32 = 0x3153_5453; // "STS1"
const MAGIC_SLASH_JSON: u32 = 0x314A_5353; // "SSJ1"
const MAGIC_SLASH_FILTER: u32 = 0x3146_5353; // "SSF1"

const MAX_PATH_BYTES: usize = 4096;
const MAX_RECORD_FILE_BYTES: usize = 16 * 1024 * 1024;
const MAX_WIRE_BYTES: usize = 32 * 1024 * 1024;
const MAX_ENCODE_OUTPUT_BYTES: usize = 32 * 1024 * 1024;
const MAX_COLLECTION_ITEMS: usize = 65_536;
const MAX_SLASH_JSON_UNITS: usize = 1_048_576;
const MAX_SLASH_JSON_NODES: usize = 131_072;
const MAX_SLASH_JSON_DEPTH: usize = 128;

const NUMBER_TOKEN_KEY: &str = "$serde_json::private::Number";

// StoredMessage decode bitmask (compact binary wire)
const MSG_BIT_TEXT: u32 = 1 << 0;
const MSG_BIT_REASONING: u32 = 1 << 1;
const MSG_BIT_TOOL_NAME: u32 = 1 << 2;
const MSG_BIT_TOOL_ARGS: u32 = 1 << 3;
const MSG_BIT_TOOL_OUTPUT: u32 = 1 << 4;
const MSG_BIT_TOOL_OK_PRESENT: u32 = 1 << 5;
const MSG_BIT_TOOL_OK_TRUE: u32 = 1 << 6;
const MSG_BIT_TOOL_CALL_ID: u32 = 1 << 7;
const MSG_BIT_IMAGE_BASE64: u32 = 1 << 8;
const MSG_BIT_IMAGES_BASE64: u32 = 1 << 9;
const MSG_BIT_TOOL_CALLS: u32 = 1 << 10;
const MSG_BIT_RUN_ID: u32 = 1 << 11;
const MSG_BIT_MODEL: u32 = 1 << 12;
const MSG_BIT_PROMPT_TOKENS: u32 = 1 << 13;
const MSG_BIT_COMPLETION_TOKENS: u32 = 1 << 14;
const MSG_BIT_REASONING_TOKENS: u32 = 1 << 15;
const MSG_BIT_CACHED_TOKENS: u32 = 1 << 16;
const MSG_BIT_ELAPSED_MS: u32 = 1 << 17;
const MSG_BIT_FIRST_TOKEN_MS: u32 = 1 << 18;
const MSG_BIT_EDITED_TRUE: u32 = 1 << 19;
const MSG_BIT_TRACE_NOTE: u32 = 1 << 20;
const MSG_BIT_STEER_TRUE: u32 = 1 << 21;
const MSG_BIT_FILE_ACTIVITIES: u32 = 1 << 22;
const MSG_BIT_RUN_ELAPSED_MS: u32 = 1 << 23;

const FA_BIT_ADDED_LINES: u8 = 1 << 3;
const FA_BIT_REMOVED_LINES: u8 = 1 << 4;
const FA_BIT_SIZE_BYTES: u8 = 1 << 5;
const FA_BIT_DESCRIPTION: u8 = 1 << 6;
const FA_BIT_PREVIOUS_PATH: u8 = 1 << 7;

// StoredMessage encode input flags
const ENC_MSG_TOOL_OK_PRESENT: i32 = 1 << 0;
const ENC_MSG_TOOL_OK_TRUE: i32 = 1 << 1;
const ENC_MSG_EDITED: i32 = 1 << 2;
const ENC_MSG_STEER: i32 = 1 << 3;
const ENC_MSG_RUN_ELAPSED_PRESENT: i32 = 1 << 4;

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

const SUBAGENT_STATUS_JSON: [&[u8]; 5] = [
    b"\"QUEUED\"",
    b"\"RUNNING\"",
    b"\"COMPLETED\"",
    b"\"FAILED\"",
    b"\"CANCELLED\"",
];

const APPROVAL_MODE_JSON: [&[u8]; 3] = [b"\"AUTO\"", b"\"ASK\"", b"\"DENY\""];

// ChildRunRecord decode wire flags
const CR_APPROVAL_SHIFT: u32 = 3;
const CR_BIT_LIVE_TEXT: u32 = 1 << 5;
const CR_BIT_LIVE_REASONING: u32 = 1 << 6;
const CR_BIT_CURRENT_TOOL: u32 = 1 << 7;
const CR_BIT_CURRENT_TOOL_ARGS: u32 = 1 << 8;
const CR_BIT_STATUS_LINE: u32 = 1 << 9;
const CR_BIT_RESULT: u32 = 1 << 10;
const CR_BIT_FINISHED_AT: u32 = 1 << 11;
const CR_BIT_SAVE_ERROR: u32 = 1 << 12;
const CR_BIT_MESSAGES: u32 = 1 << 13;

// ChildRunConfig decode wire flags
const CFG_BIT_PROFILE_ID: u32 = 1 << 0;
const CFG_BIT_PROFILE_NAME_CUSTOM: u32 = 1 << 1;
const CFG_BIT_ASSISTANT_ID: u32 = 1 << 2;
const CFG_BIT_ASSISTANT_NAME_CUSTOM: u32 = 1 << 3;
const CFG_BIT_PROVIDER_ID: u32 = 1 << 4;
const CFG_BIT_MODEL: u32 = 1 << 5;
const CFG_BIT_ALLOWED_TOOLS: u32 = 1 << 6;
const CFG_BIT_ALLOWED_ACTIONS: u32 = 1 << 7;
const CFG_BIT_MAX_TOOL_ROUNDS: u32 = 1 << 8;
const CFG_BIT_TIMEOUT_SECONDS: u32 = 1 << 9;
const CFG_BIT_EXTRA_INSTRUCTIONS: u32 = 1 << 10;

// ChildRunRecord encode input flags
const ENC_CR_FINISHED_AT_PRESENT: i32 = 1 << 5;

const DEFAULT_PROFILE_NAME: &str = "跟随父任务";
const DEFAULT_ASSISTANT_NAME: &str = "跟随父助手";

// LiveDraft decode wire flags
const LD_BIT_REASONING: u32 = 1 << 0;
const LD_BIT_MESSAGES: u32 = 1 << 1;
const LD_BIT_MESSAGE_SNAPSHOT: u32 = 1 << 2;
const LD_BIT_PENDING_PROMPT: u32 = 1 << 3;

// TerminalInfo decode wire flags
const TI_BIT_PID: u8 = 1 << 0;
const TI_BIT_PHASE_CUSTOM: u8 = 1 << 1;
const TI_BIT_OWNER_CHAT_ID: u8 = 1 << 2;
const TI_BIT_EXIT_CODE: u8 = 1 << 3;
const TI_BIT_NOTE: u8 = 1 << 4;

// TerminalInfo encode input flags
const ENC_TI_HAS_PID: i32 = 1 << 0;
const ENC_TI_HAS_EXIT_CODE: i32 = 1 << 1;

const TERMINAL_DEFAULT_PHASE_U16: [u16; 7] = [
    b'r' as u16,
    b'u' as u16,
    b'n' as u16,
    b'n' as u16,
    b'i' as u16,
    b'n' as u16,
    b'g' as u16,
];

// SlashCommand filter modes
const SLASH_FILTER_PREFIX: i32 = 0;
const SLASH_FILTER_FUZZY: i32 = 1;

pub type StringConsumerFn = unsafe extern "C" fn(*mut c_void, *const u16, usize, bool) -> i32;
pub type VisitStringFn =
    unsafe extern "C" fn(*mut c_void, usize, StringConsumerFn, *mut c_void) -> i32;

// ─── Shared File / Wire / JSON Encode Helpers ───────────────────────────────

fn contains_surrogate_escape(bytes: &[u8]) -> bool {
    let starts = &bytes[..bytes.len().saturating_sub(5)];
    for slash in memchr_iter(b'\\', starts) {
        let part = &bytes[slash + 1..][..5];
        if part[0] == b'u'
            && part[1].eq_ignore_ascii_case(&b'd')
            && matches!(part[2].to_ascii_lowercase(), b'8'..=b'f')
            && part[3].is_ascii_hexdigit()
            && part[4].is_ascii_hexdigit()
        {
            return true;
        }
    }
    false
}

fn open_regular(path: &Path) -> io::Result<File> {
    let mut options = OpenOptions::new();
    options.read(true);
    #[cfg(any(target_os = "android", target_os = "linux"))]
    {
        use std::os::unix::fs::OpenOptionsExt;
        // O_NONBLOCK prevents a raced FIFO replacement from blocking open.
        options.custom_flags(0x800);
    }
    options.open(path)
}

enum ReadBounded {
    Missing,
    Fallback,
    Bytes(Vec<u8>),
}

fn read_bounded_file(path: &Path, max_bytes: usize) -> ReadBounded {
    let meta = match std::fs::metadata(path) {
        Ok(m) => m,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return ReadBounded::Missing,
        Err(_) => return ReadBounded::Fallback,
    };
    if !meta.is_file() || meta.len() > max_bytes as u64 {
        return ReadBounded::Fallback;
    }
    let mut file = match open_regular(path) {
        Ok(f) => f,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return ReadBounded::Missing,
        Err(_) => return ReadBounded::Fallback,
    };
    match file.metadata() {
        Ok(m) if !m.is_file() || m.len() > max_bytes as u64 => return ReadBounded::Fallback,
        Err(_) => return ReadBounded::Fallback,
        _ => {}
    }
    let mut bytes = Vec::with_capacity((meta.len() as usize).min(max_bytes));
    let mut buf = [0u8; 8192];
    loop {
        let remaining = max_bytes + 1 - bytes.len();
        let to_read = remaining.min(buf.len());
        match file.read(&mut buf[..to_read]) {
            Ok(0) => break,
            Ok(n) => {
                bytes.extend_from_slice(&buf[..n]);
                if bytes.len() > max_bytes {
                    return ReadBounded::Fallback;
                }
            }
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(_) => return ReadBounded::Fallback,
        }
    }
    ReadBounded::Bytes(bytes)
}

#[inline]
fn push_wire_bytes(out: &mut Vec<u8>, bytes: &[u8]) -> Result<(), i32> {
    if out
        .len()
        .checked_add(bytes.len())
        .is_none_or(|n| n > MAX_WIRE_BYTES)
    {
        return Err(STATUS_FALLBACK);
    }
    out.extend_from_slice(bytes);
    Ok(())
}

#[inline]
fn push_wire_u8(out: &mut Vec<u8>, v: u8) -> Result<(), i32> {
    push_wire_bytes(out, &[v])
}

#[inline]
fn push_wire_u32(out: &mut Vec<u8>, v: u32) -> Result<(), i32> {
    push_wire_bytes(out, &v.to_le_bytes())
}

#[inline]
fn push_wire_i32(out: &mut Vec<u8>, v: i32) -> Result<(), i32> {
    push_wire_bytes(out, &v.to_le_bytes())
}

#[inline]
fn push_wire_i64(out: &mut Vec<u8>, v: i64) -> Result<(), i32> {
    push_wire_bytes(out, &v.to_le_bytes())
}

fn push_str_u16_wire(out: &mut Vec<u8>, text: &str) -> Result<(), i32> {
    let raw = text.as_bytes();
    if raw.is_ascii() {
        let units = raw.len();
        let added = units
            .checked_mul(2)
            .and_then(|n| n.checked_add(4))
            .ok_or(STATUS_FALLBACK)?;
        if out
            .len()
            .checked_add(added)
            .is_none_or(|n| n > MAX_WIRE_BYTES)
        {
            return Err(STATUS_FALLBACK);
        }
        out.extend_from_slice(&(units as u32).to_le_bytes());
        let start = out.len();
        out.resize(start + units * 2, 0);
        for (dst, &b) in out[start..].chunks_exact_mut(2).zip(raw) {
            dst[0] = b;
        }
        return Ok(());
    }
    let units: usize = text.chars().map(char::len_utf16).sum();
    let added = units
        .checked_mul(2)
        .and_then(|n| n.checked_add(4))
        .ok_or(STATUS_FALLBACK)?;
    if out
        .len()
        .checked_add(added)
        .is_none_or(|n| n > MAX_WIRE_BYTES)
    {
        return Err(STATUS_FALLBACK);
    }
    out.reserve(added);
    out.extend_from_slice(&(units as u32).to_le_bytes());
    let mut buf = [0u8; 64];
    let mut buf_len = 0usize;
    for unit in text.encode_utf16() {
        let le = unit.to_le_bytes();
        buf[buf_len] = le[0];
        buf[buf_len + 1] = le[1];
        buf_len += 2;
        if buf_len == buf.len() {
            out.extend_from_slice(&buf);
            buf_len = 0;
        }
    }
    if buf_len > 0 {
        out.extend_from_slice(&buf[..buf_len]);
    }
    Ok(())
}

#[inline]
fn is_plain_json_ascii(unit: u16) -> bool {
    (32..128).contains(&unit) && unit != 34 && unit != 92
}

#[inline]
fn push_raw(out: &mut Vec<u8>, bytes: &[u8]) -> Result<(), i32> {
    if out
        .len()
        .checked_add(bytes.len())
        .is_none_or(|n| n > MAX_ENCODE_OUTPUT_BYTES)
    {
        return Err(STATUS_FALLBACK);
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

/// Exact `kotlinx.serialization` JSON string encoder from UTF-16LE code units.
/// Matches `encodeToString(...).toByteArray(UTF_8)` and `encodeCoreBytes(...)`:
/// unpaired UTF-16 surrogates become `?` (`0x3f`).
fn push_json_quoted_u16(out: &mut Vec<u8>, units: &[u16]) -> Result<(), i32> {
    if out.len().saturating_add(2) > MAX_ENCODE_OUTPUT_BYTES {
        return Err(STATUS_FALLBACK);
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
                return Err(STATUS_FALLBACK);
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
                return Err(STATUS_FALLBACK);
            }
            out.extend_from_slice(&[b'\\', ch]);
            index += 1;
        } else if unit < 32 {
            const HEX: &[u8; 16] = b"0123456789abcdef";
            if out.len().saturating_add(6) > MAX_ENCODE_OUTPUT_BYTES {
                return Err(STATUS_FALLBACK);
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
                .ok_or(STATUS_FALLBACK)?
                .encode_utf8(&mut utf8);
            if out.len().saturating_add(encoded.len()) > MAX_ENCODE_OUTPUT_BYTES {
                return Err(STATUS_FALLBACK);
            }
            out.extend_from_slice(encoded.as_bytes());
            index += count;
        }
    }
    if out.len().saturating_add(1) > MAX_ENCODE_OUTPUT_BYTES {
        return Err(STATUS_FALLBACK);
    }
    out.push(b'"');
    Ok(())
}

// ─── Strict Serde Primitive Seeds ───────────────────────────────────────────

struct CowStrSeed;

impl<'de> DeserializeSeed<'de> for CowStrSeed {
    type Value = Cow<'de, str>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_str(self)
    }
}

impl<'de> Visitor<'de> for CowStrSeed {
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

struct OptCowStrSeed;

impl<'de> DeserializeSeed<'de> for OptCowStrSeed {
    type Value = Option<Cow<'de, str>>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_option(self)
    }
}

impl<'de> Visitor<'de> for OptCowStrSeed {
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
    fn visit_some<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        CowStrSeed.deserialize(deserializer).map(Some)
    }
}

struct StrictBoolSeed;

impl<'de> DeserializeSeed<'de> for StrictBoolSeed {
    type Value = bool;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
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

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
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
    fn visit_some<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        StrictBoolSeed.deserialize(deserializer).map(Some)
    }
}

struct StrictI32Seed;

impl<'de> DeserializeSeed<'de> for StrictI32Seed {
    type Value = i32;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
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

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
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
    fn visit_some<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        StrictI32Seed.deserialize(deserializer).map(Some)
    }
}

struct StrictI64Seed;

impl<'de> DeserializeSeed<'de> for StrictI64Seed {
    type Value = i64;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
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

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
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
    fn visit_some<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        StrictI64Seed.deserialize(deserializer).map(Some)
    }
}

struct StrListSeed;

impl<'de> DeserializeSeed<'de> for StrListSeed {
    type Value = Vec<Cow<'de, str>>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for StrListSeed {
    type Value = Vec<Cow<'de, str>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("string array")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        let mut out = Vec::with_capacity(seq.size_hint().unwrap_or(0).min(16));
        while let Some(item) = seq.next_element_seed(CowStrSeed)? {
            if out.len() >= MAX_COLLECTION_ITEMS {
                return Err(de::Error::custom("string array too large"));
            }
            out.push(item);
        }
        Ok(out)
    }
}

// ─── Shared StoredMessage Decode & Wire Writer ──────────────────────────────

struct ToolCallWire<'de> {
    id: Cow<'de, str>,
    name: Cow<'de, str>,
    arguments: Cow<'de, str>,
}

struct ToolCallSeed;

impl<'de> DeserializeSeed<'de> for ToolCallSeed {
    type Value = ToolCallWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ToolCallSeed {
    type Value = ToolCallWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("StoredToolCall object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut id: Option<Cow<'de, str>> = None;
        let mut name: Option<Cow<'de, str>> = None;
        let mut arguments: Option<Cow<'de, str>> = None;
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "id" => {
                    if seen & 1 != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1;
                    id = Some(map.next_value_seed(CowStrSeed)?);
                }
                "name" => {
                    if seen & 2 != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 2;
                    name = Some(map.next_value_seed(CowStrSeed)?);
                }
                "arguments" => {
                    if seen & 4 != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 4;
                    arguments = Some(map.next_value_seed(CowStrSeed)?);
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

struct ToolCallListSeed;

impl<'de> DeserializeSeed<'de> for ToolCallListSeed {
    type Value = Vec<ToolCallWire<'de>>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for ToolCallListSeed {
    type Value = Vec<ToolCallWire<'de>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("toolCalls array")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        let mut out = Vec::with_capacity(seq.size_hint().unwrap_or(0).min(16));
        while let Some(item) = seq.next_element_seed(ToolCallSeed)? {
            if out.len() >= MAX_COLLECTION_ITEMS {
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

struct FileActivitySeed;

impl<'de> DeserializeSeed<'de> for FileActivitySeed {
    type Value = FileActivityWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for FileActivitySeed {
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
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "path" => {
                    if seen & (1 << 0) != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 0;
                    path = Some(map.next_value_seed(CowStrSeed)?);
                }
                "kind" => {
                    if seen & (1 << 1) != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 1;
                    let raw = map.next_value_seed(CowStrSeed)?;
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
                    description = map.next_value_seed(CowStrSeed)?;
                }
                "previousPath" => {
                    if seen & (1 << 6) != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 6;
                    previous_path = map.next_value_seed(OptCowStrSeed)?;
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

struct FileActivityListSeed;

impl<'de> DeserializeSeed<'de> for FileActivityListSeed {
    type Value = Vec<FileActivityWire<'de>>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for FileActivityListSeed {
    type Value = Vec<FileActivityWire<'de>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("fileActivities array")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        let mut out = Vec::with_capacity(seq.size_hint().unwrap_or(0).min(16));
        while let Some(item) = seq.next_element_seed(FileActivitySeed)? {
            if out.len() >= MAX_COLLECTION_ITEMS {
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

struct StoredMessageSeed;

impl<'de> DeserializeSeed<'de> for StoredMessageSeed {
    type Value = StoredMessageWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for StoredMessageSeed {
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

        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "id" => {
                    mark!(0);
                    id = Some(map.next_value_seed(CowStrSeed)?);
                }
                "role" => {
                    mark!(1);
                    role = Some(map.next_value_seed(CowStrSeed)?);
                }
                "text" => {
                    mark!(2);
                    text = map.next_value_seed(CowStrSeed)?;
                }
                "reasoning" => {
                    mark!(3);
                    reasoning = map.next_value_seed(OptCowStrSeed)?;
                }
                "toolName" => {
                    mark!(4);
                    tool_name = map.next_value_seed(OptCowStrSeed)?;
                }
                "toolArgs" => {
                    mark!(5);
                    tool_args = map.next_value_seed(OptCowStrSeed)?;
                }
                "toolOutput" => {
                    mark!(6);
                    tool_output = map.next_value_seed(OptCowStrSeed)?;
                }
                "toolOk" => {
                    mark!(7);
                    tool_ok = map.next_value_seed(OptBoolSeed)?;
                }
                "toolCallId" => {
                    mark!(8);
                    tool_call_id = map.next_value_seed(OptCowStrSeed)?;
                }
                "imageBase64" => {
                    mark!(9);
                    image_base64 = map.next_value_seed(OptCowStrSeed)?;
                }
                "imagesBase64" => {
                    mark!(10);
                    images_base64 = map.next_value_seed(StrListSeed)?;
                }
                "toolCalls" => {
                    mark!(11);
                    tool_calls = map.next_value_seed(ToolCallListSeed)?;
                }
                "runId" => {
                    mark!(12);
                    run_id = map.next_value_seed(OptCowStrSeed)?;
                }
                "model" => {
                    mark!(13);
                    model = map.next_value_seed(CowStrSeed)?;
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
                    trace_note = map.next_value_seed(OptCowStrSeed)?;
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
                    file_activities = map.next_value_seed(FileActivityListSeed)?;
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
            // Dynamic System.currentTimeMillis() default: require explicit timestamp.
            timestamp: timestamp.ok_or_else(|| de::Error::custom("missing timestamp"))?,
            file_activities,
            run_elapsed_ms,
        })
    }
}

struct StoredMessageListSeed;

impl<'de> DeserializeSeed<'de> for StoredMessageListSeed {
    type Value = Vec<StoredMessageWire<'de>>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for StoredMessageListSeed {
    type Value = Vec<StoredMessageWire<'de>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("StoredMessage array")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        let mut out = Vec::with_capacity(seq.size_hint().unwrap_or(0).min(32));
        while let Some(item) = seq.next_element_seed(StoredMessageSeed)? {
            if out.len() >= MAX_COLLECTION_ITEMS {
                return Err(de::Error::custom("too many messages"));
            }
            out.push(item);
        }
        Ok(out)
    }
}

fn write_stored_message_wire(out: &mut Vec<u8>, msg: &StoredMessageWire<'_>) -> Result<(), i32> {
    let mut presence = 0u32;
    if !msg.text.is_empty() {
        presence |= MSG_BIT_TEXT;
    }
    if msg.reasoning.is_some() {
        presence |= MSG_BIT_REASONING;
    }
    if msg.tool_name.is_some() {
        presence |= MSG_BIT_TOOL_NAME;
    }
    if msg.tool_args.is_some() {
        presence |= MSG_BIT_TOOL_ARGS;
    }
    if msg.tool_output.is_some() {
        presence |= MSG_BIT_TOOL_OUTPUT;
    }
    if let Some(ok) = msg.tool_ok {
        presence |= MSG_BIT_TOOL_OK_PRESENT;
        if ok {
            presence |= MSG_BIT_TOOL_OK_TRUE;
        }
    }
    if msg.tool_call_id.is_some() {
        presence |= MSG_BIT_TOOL_CALL_ID;
    }
    if msg.image_base64.is_some() {
        presence |= MSG_BIT_IMAGE_BASE64;
    }
    if !msg.images_base64.is_empty() {
        presence |= MSG_BIT_IMAGES_BASE64;
    }
    if !msg.tool_calls.is_empty() {
        presence |= MSG_BIT_TOOL_CALLS;
    }
    if msg.run_id.is_some() {
        presence |= MSG_BIT_RUN_ID;
    }
    if !msg.model.is_empty() {
        presence |= MSG_BIT_MODEL;
    }
    if msg.prompt_tokens != 0 {
        presence |= MSG_BIT_PROMPT_TOKENS;
    }
    if msg.completion_tokens != 0 {
        presence |= MSG_BIT_COMPLETION_TOKENS;
    }
    if msg.reasoning_tokens != 0 {
        presence |= MSG_BIT_REASONING_TOKENS;
    }
    if msg.cached_tokens != 0 {
        presence |= MSG_BIT_CACHED_TOKENS;
    }
    if msg.elapsed_ms != 0 {
        presence |= MSG_BIT_ELAPSED_MS;
    }
    if msg.first_token_ms != 0 {
        presence |= MSG_BIT_FIRST_TOKEN_MS;
    }
    if msg.edited {
        presence |= MSG_BIT_EDITED_TRUE;
    }
    if msg.trace_note.is_some() {
        presence |= MSG_BIT_TRACE_NOTE;
    }
    if msg.steer {
        presence |= MSG_BIT_STEER_TRUE;
    }
    if !msg.file_activities.is_empty() {
        presence |= MSG_BIT_FILE_ACTIVITIES;
    }
    if msg.run_elapsed_ms.is_some() {
        presence |= MSG_BIT_RUN_ELAPSED_MS;
    }

    push_wire_u32(out, presence)?;
    push_str_u16_wire(out, &msg.id)?;
    push_str_u16_wire(out, &msg.role)?;
    push_wire_i64(out, msg.timestamp)?;

    if !msg.text.is_empty() {
        push_str_u16_wire(out, &msg.text)?;
    }
    if let Some(ref v) = msg.reasoning {
        push_str_u16_wire(out, v)?;
    }
    if let Some(ref v) = msg.tool_name {
        push_str_u16_wire(out, v)?;
    }
    if let Some(ref v) = msg.tool_args {
        push_str_u16_wire(out, v)?;
    }
    if let Some(ref v) = msg.tool_output {
        push_str_u16_wire(out, v)?;
    }
    if let Some(ref v) = msg.tool_call_id {
        push_str_u16_wire(out, v)?;
    }
    if let Some(ref v) = msg.image_base64 {
        push_str_u16_wire(out, v)?;
    }
    if !msg.images_base64.is_empty() {
        push_wire_u32(out, msg.images_base64.len() as u32)?;
        for img in &msg.images_base64 {
            push_str_u16_wire(out, img)?;
        }
    }
    if !msg.tool_calls.is_empty() {
        push_wire_u32(out, msg.tool_calls.len() as u32)?;
        for call in &msg.tool_calls {
            push_str_u16_wire(out, &call.id)?;
            push_str_u16_wire(out, &call.name)?;
            push_str_u16_wire(out, &call.arguments)?;
        }
    }
    if let Some(ref v) = msg.run_id {
        push_str_u16_wire(out, v)?;
    }
    if !msg.model.is_empty() {
        push_str_u16_wire(out, &msg.model)?;
    }
    if msg.prompt_tokens != 0 {
        push_wire_i32(out, msg.prompt_tokens)?;
    }
    if msg.completion_tokens != 0 {
        push_wire_i32(out, msg.completion_tokens)?;
    }
    if msg.reasoning_tokens != 0 {
        push_wire_i32(out, msg.reasoning_tokens)?;
    }
    if msg.cached_tokens != 0 {
        push_wire_i32(out, msg.cached_tokens)?;
    }
    if msg.elapsed_ms != 0 {
        push_wire_i64(out, msg.elapsed_ms)?;
    }
    if msg.first_token_ms != 0 {
        push_wire_i64(out, msg.first_token_ms)?;
    }
    if let Some(ref v) = msg.trace_note {
        push_str_u16_wire(out, v)?;
    }
    if !msg.file_activities.is_empty() {
        push_wire_u32(out, msg.file_activities.len() as u32)?;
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
            push_wire_u8(out, fa_flags)?;
            push_str_u16_wire(out, &fa.path)?;
            if let Some(v) = fa.added_lines {
                push_wire_i32(out, v)?;
            }
            if let Some(v) = fa.removed_lines {
                push_wire_i32(out, v)?;
            }
            if let Some(v) = fa.size_bytes {
                push_wire_i64(out, v)?;
            }
            if !fa.description.is_empty() {
                push_str_u16_wire(out, &fa.description)?;
            }
            if let Some(ref v) = fa.previous_path {
                push_str_u16_wire(out, v)?;
            }
        }
    }
    if let Some(v) = msg.run_elapsed_ms {
        push_wire_i64(out, v)?;
    }
    Ok(())
}

// ─── Shared StoredMessage JSON Array Encoder ────────────────────────────────

struct EncodeCursor<'a, F> {
    ints: &'a [i32],
    longs: &'a [i64],
    ipos: usize,
    lpos: usize,
    spos: usize,
    string_count: usize,
    visit_str: F,
}

impl<'a, F> EncodeCursor<'a, F>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    #[inline]
    fn next_int(&mut self) -> Result<i32, i32> {
        let v = *self.ints.get(self.ipos).ok_or(STATUS_REQUEST_ERROR)?;
        self.ipos += 1;
        Ok(v)
    }

    #[inline]
    fn next_usize(&mut self) -> Result<usize, i32> {
        usize::try_from(self.next_int()?).map_err(|_| STATUS_REQUEST_ERROR)
    }

    #[inline]
    fn next_long(&mut self) -> Result<i64, i32> {
        let v = *self.longs.get(self.lpos).ok_or(STATUS_REQUEST_ERROR)?;
        self.lpos += 1;
        Ok(v)
    }

    fn write_req_str_at(&mut self, out: &mut Vec<u8>, idx: usize) -> Result<(), i32> {
        if idx >= self.string_count {
            return Err(STATUS_REQUEST_ERROR);
        }
        let mut called = false;
        (self.visit_str)(idx, &mut |opt| {
            called = true;
            let units = opt.ok_or(STATUS_REQUEST_ERROR)?;
            push_json_quoted_u16(out, units)
        })?;
        if !called {
            return Err(STATUS_REQUEST_ERROR);
        }
        Ok(())
    }

    fn write_opt_str_at(&mut self, out: &mut Vec<u8>, idx: usize) -> Result<(), i32> {
        if idx >= self.string_count {
            return Err(STATUS_REQUEST_ERROR);
        }
        let mut called = false;
        (self.visit_str)(idx, &mut |opt| {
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
    }

    fn write_next_req_str(&mut self, out: &mut Vec<u8>) -> Result<(), i32> {
        let idx = self.spos;
        self.spos = idx.checked_add(1).ok_or(STATUS_REQUEST_ERROR)?;
        self.write_req_str_at(out, idx)
    }

    fn write_stored_message_array(&mut self, out: &mut Vec<u8>) -> Result<(), i32> {
        let count = self.next_usize()?;
        if count > MAX_COLLECTION_ITEMS {
            return Err(STATUS_FALLBACK);
        }
        push_raw(out, b"[")?;
        for idx in 0..count {
            if idx > 0 {
                push_raw(out, b",")?;
            }
            self.write_one_stored_message(out)?;
        }
        push_raw(out, b"]")
    }

    fn write_one_stored_message(&mut self, out: &mut Vec<u8>) -> Result<(), i32> {
        let flags = self.next_int()?;
        let prompt_tokens = self.next_int()?;
        let completion_tokens = self.next_int()?;
        let reasoning_tokens = self.next_int()?;
        let cached_tokens = self.next_int()?;
        let images_count = self.next_usize()?;
        let calls_count = self.next_usize()?;
        let fa_count = self.next_usize()?;
        if images_count > MAX_COLLECTION_ITEMS
            || calls_count > MAX_COLLECTION_ITEMS
            || fa_count > MAX_COLLECTION_ITEMS
        {
            return Err(STATUS_FALLBACK);
        }

        let elapsed_ms = self.next_long()?;
        let first_token_ms = self.next_long()?;
        let timestamp = self.next_long()?;
        let run_elapsed_ms = if flags & ENC_MSG_RUN_ELAPSED_PRESENT != 0 {
            Some(self.next_long()?)
        } else {
            None
        };

        let base_str = self.spos;
        let images_start = base_str.checked_add(12).ok_or(STATUS_REQUEST_ERROR)?;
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
        if next_spos > self.string_count {
            return Err(STATUS_REQUEST_ERROR);
        }
        self.spos = next_spos;

        push_raw(out, b"{\"id\":")?;
        self.write_req_str_at(out, base_str)?;
        push_raw(out, b",\"role\":")?;
        self.write_req_str_at(out, base_str + 1)?;
        push_raw(out, b",\"text\":")?;
        self.write_req_str_at(out, base_str + 2)?;
        push_raw(out, b",\"reasoning\":")?;
        self.write_opt_str_at(out, base_str + 3)?;
        push_raw(out, b",\"toolName\":")?;
        self.write_opt_str_at(out, base_str + 4)?;
        push_raw(out, b",\"toolArgs\":")?;
        self.write_opt_str_at(out, base_str + 5)?;
        push_raw(out, b",\"toolOutput\":")?;
        self.write_opt_str_at(out, base_str + 6)?;
        push_raw(out, b",\"toolOk\":")?;
        if flags & ENC_MSG_TOOL_OK_PRESENT != 0 {
            push_bool(out, flags & ENC_MSG_TOOL_OK_TRUE != 0)?;
        } else {
            push_raw(out, b"null")?;
        }
        push_raw(out, b",\"toolCallId\":")?;
        self.write_opt_str_at(out, base_str + 7)?;
        push_raw(out, b",\"imageBase64\":")?;
        self.write_opt_str_at(out, base_str + 8)?;

        push_raw(out, b",\"imagesBase64\":[")?;
        for i in 0..images_count {
            if i > 0 {
                push_raw(out, b",")?;
            }
            self.write_req_str_at(out, images_start + i)?;
        }
        push_raw(out, b"],\"toolCalls\":[")?;
        for i in 0..calls_count {
            if i > 0 {
                push_raw(out, b",")?;
            }
            let cbase = calls_start + i * 3;
            push_raw(out, b"{\"id\":")?;
            self.write_req_str_at(out, cbase)?;
            push_raw(out, b",\"name\":")?;
            self.write_req_str_at(out, cbase + 1)?;
            push_raw(out, b",\"arguments\":")?;
            self.write_req_str_at(out, cbase + 2)?;
            push_raw(out, b"}")?;
        }

        push_raw(out, b"],\"runId\":")?;
        self.write_opt_str_at(out, base_str + 9)?;
        push_raw(out, b",\"model\":")?;
        self.write_req_str_at(out, base_str + 10)?;
        push_raw(out, b",\"promptTokens\":")?;
        push_i64(out, prompt_tokens as i64)?;
        push_raw(out, b",\"completionTokens\":")?;
        push_i64(out, completion_tokens as i64)?;
        push_raw(out, b",\"reasoningTokens\":")?;
        push_i64(out, reasoning_tokens as i64)?;
        push_raw(out, b",\"cachedTokens\":")?;
        push_i64(out, cached_tokens as i64)?;
        push_raw(out, b",\"elapsedMs\":")?;
        push_i64(out, elapsed_ms)?;
        push_raw(out, b",\"firstTokenMs\":")?;
        push_i64(out, first_token_ms)?;
        push_raw(out, b",\"edited\":")?;
        push_bool(out, flags & ENC_MSG_EDITED != 0)?;
        push_raw(out, b",\"traceNote\":")?;
        self.write_opt_str_at(out, base_str + 11)?;
        push_raw(out, b",\"steer\":")?;
        push_bool(out, flags & ENC_MSG_STEER != 0)?;
        push_raw(out, b",\"timestamp\":")?;
        push_i64(out, timestamp)?;

        push_raw(out, b",\"fileActivities\":[")?;
        for i in 0..fa_count {
            if i > 0 {
                push_raw(out, b",")?;
            }
            let fa_flags = self.next_int()?;
            let kind_idx = (fa_flags & 0x07) as usize;
            let kind_json = *FILE_ACTIVITY_KINDS
                .get(kind_idx)
                .ok_or(STATUS_REQUEST_ERROR)?;
            let added = if fa_flags & ENC_FA_ADDED_LINES != 0 {
                Some(self.next_int()?)
            } else {
                None
            };
            let removed = if fa_flags & ENC_FA_REMOVED_LINES != 0 {
                Some(self.next_int()?)
            } else {
                None
            };
            let size_bytes = if fa_flags & ENC_FA_SIZE_BYTES != 0 {
                Some(self.next_long()?)
            } else {
                None
            };
            let fbase = fa_start + i * 3;
            push_raw(out, b"{\"path\":")?;
            self.write_req_str_at(out, fbase)?;
            push_raw(out, b",\"kind\":")?;
            push_raw(out, kind_json)?;
            push_raw(out, b",\"addedLines\":")?;
            match added {
                Some(v) => push_i64(out, v as i64)?,
                None => push_raw(out, b"null")?,
            }
            push_raw(out, b",\"removedLines\":")?;
            match removed {
                Some(v) => push_i64(out, v as i64)?,
                None => push_raw(out, b"null")?,
            }
            push_raw(out, b",\"sizeBytes\":")?;
            match size_bytes {
                Some(v) => push_i64(out, v)?,
                None => push_raw(out, b"null")?,
            }
            push_raw(out, b",\"description\":")?;
            self.write_req_str_at(out, fbase + 1)?;
            push_raw(out, b",\"previousPath\":")?;
            self.write_opt_str_at(out, fbase + 2)?;
            push_raw(out, b"}")?;
        }
        push_raw(out, b"],\"runElapsedMs\":")?;
        match run_elapsed_ms {
            Some(v) => push_i64(out, v)?,
            None => push_raw(out, b"null")?,
        }
        push_raw(out, b"}")
    }
}

// ─── 1. SubagentRecords: Full ChildRunRecord Decode & Encode ────────────────

struct AllowedActionsSeed;

impl<'de> DeserializeSeed<'de> for AllowedActionsSeed {
    type Value = Vec<(Cow<'de, str>, Vec<Cow<'de, str>>)>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for AllowedActionsSeed {
    type Value = Vec<(Cow<'de, str>, Vec<Cow<'de, str>>)>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("allowedActions map")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut out = Vec::with_capacity(map.size_hint().unwrap_or(0).min(16));
        let mut seen = HashSet::new();
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            if out.len() >= MAX_COLLECTION_ITEMS {
                return Err(de::Error::custom("too many allowedActions"));
            }
            if !seen.insert(key.clone()) {
                return Err(de::Error::custom("duplicate allowedActions key"));
            }
            let values = map.next_value_seed(StrListSeed)?;
            out.push((key, values));
        }
        Ok(out)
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

struct ChildRunConfigSeed;

impl<'de> DeserializeSeed<'de> for ChildRunConfigSeed {
    type Value = ChildRunConfigWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ChildRunConfigSeed {
    type Value = ChildRunConfigWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ChildRunConfig object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u16;
        let mut profile_id = Cow::Borrowed("");
        let mut profile_name = Cow::Borrowed(DEFAULT_PROFILE_NAME);
        let mut assistant_id = Cow::Borrowed("");
        let mut assistant_name = Cow::Borrowed(DEFAULT_ASSISTANT_NAME);
        let mut provider_id = Cow::Borrowed("");
        let mut model = Cow::Borrowed("");
        let mut approval_mode = 1u8; // ApprovalMode.ASK
        let mut allowed_tools = Vec::new();
        let mut allowed_actions = Vec::new();
        let mut max_tool_rounds = 0i32;
        let mut timeout_seconds = 0i32;
        let mut extra_instructions = Cow::Borrowed("");

        macro_rules! mark {
            ($bit:expr) => {{
                let mask: u16 = 1u16 << $bit;
                if seen & mask != 0 {
                    return Err(de::Error::custom("duplicate key"));
                }
                seen |= mask;
            }};
        }

        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "profileId" => {
                    mark!(0);
                    profile_id = map.next_value_seed(CowStrSeed)?;
                }
                "profileName" => {
                    mark!(1);
                    profile_name = map.next_value_seed(CowStrSeed)?;
                }
                "assistantId" => {
                    mark!(2);
                    assistant_id = map.next_value_seed(CowStrSeed)?;
                }
                "assistantName" => {
                    mark!(3);
                    assistant_name = map.next_value_seed(CowStrSeed)?;
                }
                "providerId" => {
                    mark!(4);
                    provider_id = map.next_value_seed(CowStrSeed)?;
                }
                "model" => {
                    mark!(5);
                    model = map.next_value_seed(CowStrSeed)?;
                }
                "approvalMode" => {
                    mark!(6);
                    let raw = map.next_value_seed(CowStrSeed)?;
                    approval_mode = match raw.as_ref() {
                        "AUTO" => 0,
                        "ASK" => 1,
                        "DENY" => 2,
                        _ => return Err(de::Error::custom("unknown ApprovalMode")),
                    };
                }
                "allowedTools" => {
                    mark!(7);
                    allowed_tools = map.next_value_seed(StrListSeed)?;
                }
                "allowedActions" => {
                    mark!(8);
                    allowed_actions = map.next_value_seed(AllowedActionsSeed)?;
                }
                "maxToolRounds" => {
                    mark!(9);
                    max_tool_rounds = map.next_value_seed(StrictI32Seed)?;
                }
                "timeoutSeconds" => {
                    mark!(10);
                    timeout_seconds = map.next_value_seed(StrictI32Seed)?;
                }
                "extraInstructions" => {
                    mark!(11);
                    extra_instructions = map.next_value_seed(CowStrSeed)?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }

        Ok(ChildRunConfigWire {
            profile_id,
            profile_name,
            assistant_id,
            assistant_name,
            provider_id,
            model,
            approval_mode,
            allowed_tools,
            allowed_actions,
            max_tool_rounds,
            timeout_seconds,
            extra_instructions,
        })
    }
}

struct ChildRunRecordWire<'de> {
    id: Cow<'de, str>,
    parent_chat_id: Cow<'de, str>,
    parent_run_id: Cow<'de, str>,
    name: Cow<'de, str>,
    task: Cow<'de, str>,
    context: Cow<'de, str>,
    config: ChildRunConfigWire<'de>,
    status: u8,
    messages: Vec<StoredMessageWire<'de>>,
    live_text: Cow<'de, str>,
    live_reasoning: Cow<'de, str>,
    current_tool: Cow<'de, str>,
    current_tool_args: Cow<'de, str>,
    status_line: Cow<'de, str>,
    result: Cow<'de, str>,
    created_at: i64,
    updated_at: i64,
    finished_at: Option<i64>,
    save_error: Cow<'de, str>,
}

struct ChildRunRecordSeed;

impl<'de> DeserializeSeed<'de> for ChildRunRecordSeed {
    type Value = ChildRunRecordWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ChildRunRecordSeed {
    type Value = ChildRunRecordWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ChildRunRecord object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u32;
        let mut id: Option<Cow<'de, str>> = None;
        let mut parent_chat_id: Option<Cow<'de, str>> = None;
        let mut parent_run_id: Option<Cow<'de, str>> = None;
        let mut name: Option<Cow<'de, str>> = None;
        let mut task: Option<Cow<'de, str>> = None;
        let mut context: Option<Cow<'de, str>> = None;
        let mut config: Option<ChildRunConfigWire<'de>> = None;
        let mut status = 0u8; // SubagentStatus.QUEUED
        let mut messages: Vec<StoredMessageWire<'de>> = Vec::new();
        let mut live_text = Cow::Borrowed("");
        let mut live_reasoning = Cow::Borrowed("");
        let mut current_tool = Cow::Borrowed("");
        let mut current_tool_args = Cow::Borrowed("");
        let mut status_line = Cow::Borrowed("");
        let mut result = Cow::Borrowed("");
        let mut created_at: Option<i64> = None;
        let mut updated_at: Option<i64> = None;
        let mut finished_at: Option<i64> = None;
        let mut save_error = Cow::Borrowed("");

        macro_rules! mark {
            ($bit:expr) => {{
                let mask: u32 = 1u32 << $bit;
                if seen & mask != 0 {
                    return Err(de::Error::custom("duplicate key"));
                }
                seen |= mask;
            }};
        }

        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "id" => {
                    mark!(0);
                    id = Some(map.next_value_seed(CowStrSeed)?);
                }
                "parentChatId" => {
                    mark!(1);
                    parent_chat_id = Some(map.next_value_seed(CowStrSeed)?);
                }
                "parentRunId" => {
                    mark!(2);
                    parent_run_id = Some(map.next_value_seed(CowStrSeed)?);
                }
                "name" => {
                    mark!(3);
                    name = Some(map.next_value_seed(CowStrSeed)?);
                }
                "task" => {
                    mark!(4);
                    task = Some(map.next_value_seed(CowStrSeed)?);
                }
                "context" => {
                    mark!(5);
                    context = Some(map.next_value_seed(CowStrSeed)?);
                }
                "config" => {
                    mark!(6);
                    config = Some(map.next_value_seed(ChildRunConfigSeed)?);
                }
                "status" => {
                    mark!(7);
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
                "messages" => {
                    mark!(8);
                    messages = map.next_value_seed(StoredMessageListSeed)?;
                }
                "liveText" => {
                    mark!(9);
                    live_text = map.next_value_seed(CowStrSeed)?;
                }
                "liveReasoning" => {
                    mark!(10);
                    live_reasoning = map.next_value_seed(CowStrSeed)?;
                }
                "currentTool" => {
                    mark!(11);
                    current_tool = map.next_value_seed(CowStrSeed)?;
                }
                "currentToolArgs" => {
                    mark!(12);
                    current_tool_args = map.next_value_seed(CowStrSeed)?;
                }
                "statusLine" => {
                    mark!(13);
                    status_line = map.next_value_seed(CowStrSeed)?;
                }
                "result" => {
                    mark!(14);
                    result = map.next_value_seed(CowStrSeed)?;
                }
                "createdAt" => {
                    mark!(15);
                    created_at = Some(map.next_value_seed(StrictI64Seed)?);
                }
                "updatedAt" => {
                    mark!(16);
                    updated_at = Some(map.next_value_seed(StrictI64Seed)?);
                }
                "finishedAt" => {
                    mark!(17);
                    finished_at = map.next_value_seed(OptI64Seed)?;
                }
                "saveError" => {
                    mark!(18);
                    save_error = map.next_value_seed(CowStrSeed)?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }

        // Dynamic System.currentTimeMillis() default on createdAt: require explicit field.
        let created = created_at.ok_or_else(|| de::Error::custom("missing createdAt"))?;
        Ok(ChildRunRecordWire {
            id: id.ok_or_else(|| de::Error::custom("missing id"))?,
            parent_chat_id: parent_chat_id.ok_or_else(|| de::Error::custom("missing parentChatId"))?,
            parent_run_id: parent_run_id.ok_or_else(|| de::Error::custom("missing parentRunId"))?,
            name: name.ok_or_else(|| de::Error::custom("missing name"))?,
            task: task.ok_or_else(|| de::Error::custom("missing task"))?,
            context: context.ok_or_else(|| de::Error::custom("missing context"))?,
            config: config.ok_or_else(|| de::Error::custom("missing config"))?,
            status,
            messages,
            live_text,
            live_reasoning,
            current_tool,
            current_tool_args,
            status_line,
            result,
            created_at: created,
            updated_at: updated_at.unwrap_or(created),
            finished_at,
            save_error,
        })
    }
}

fn decode_child_record_bytes(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    if bytes.is_empty() || bytes.len() > MAX_RECORD_FILE_BYTES {
        return Err(STATUS_FALLBACK);
    }
    if contains_surrogate_escape(bytes) {
        return Err(STATUS_FALLBACK);
    }
    let text = std::str::from_utf8(bytes).map_err(|_| STATUS_FALLBACK)?;
    let mut de = serde_json::Deserializer::from_str(text);
    let rec = ChildRunRecordSeed
        .deserialize(&mut de)
        .map_err(|_| STATUS_FALLBACK)?;
    if de.end().is_err() {
        return Err(STATUS_FALLBACK);
    }

    let mut flags: u32 = (rec.status as u32) | ((rec.config.approval_mode as u32) << CR_APPROVAL_SHIFT);
    if !rec.live_text.is_empty() {
        flags |= CR_BIT_LIVE_TEXT;
    }
    if !rec.live_reasoning.is_empty() {
        flags |= CR_BIT_LIVE_REASONING;
    }
    if !rec.current_tool.is_empty() {
        flags |= CR_BIT_CURRENT_TOOL;
    }
    if !rec.current_tool_args.is_empty() {
        flags |= CR_BIT_CURRENT_TOOL_ARGS;
    }
    if !rec.status_line.is_empty() {
        flags |= CR_BIT_STATUS_LINE;
    }
    if !rec.result.is_empty() {
        flags |= CR_BIT_RESULT;
    }
    if rec.finished_at.is_some() {
        flags |= CR_BIT_FINISHED_AT;
    }
    if !rec.save_error.is_empty() {
        flags |= CR_BIT_SAVE_ERROR;
    }
    if !rec.messages.is_empty() {
        flags |= CR_BIT_MESSAGES;
    }

    let mut cfg_flags: u32 = 0;
    if !rec.config.profile_id.is_empty() {
        cfg_flags |= CFG_BIT_PROFILE_ID;
    }
    if rec.config.profile_name.as_ref() != DEFAULT_PROFILE_NAME {
        cfg_flags |= CFG_BIT_PROFILE_NAME_CUSTOM;
    }
    if !rec.config.assistant_id.is_empty() {
        cfg_flags |= CFG_BIT_ASSISTANT_ID;
    }
    if rec.config.assistant_name.as_ref() != DEFAULT_ASSISTANT_NAME {
        cfg_flags |= CFG_BIT_ASSISTANT_NAME_CUSTOM;
    }
    if !rec.config.provider_id.is_empty() {
        cfg_flags |= CFG_BIT_PROVIDER_ID;
    }
    if !rec.config.model.is_empty() {
        cfg_flags |= CFG_BIT_MODEL;
    }
    if !rec.config.allowed_tools.is_empty() {
        cfg_flags |= CFG_BIT_ALLOWED_TOOLS;
    }
    if !rec.config.allowed_actions.is_empty() {
        cfg_flags |= CFG_BIT_ALLOWED_ACTIONS;
    }
    if rec.config.max_tool_rounds != 0 {
        cfg_flags |= CFG_BIT_MAX_TOOL_ROUNDS;
    }
    if rec.config.timeout_seconds != 0 {
        cfg_flags |= CFG_BIT_TIMEOUT_SECONDS;
    }
    if !rec.config.extra_instructions.is_empty() {
        cfg_flags |= CFG_BIT_EXTRA_INSTRUCTIONS;
    }

    let mut out = Vec::with_capacity(bytes.len().saturating_mul(2).clamp(256, 256 * 1024));
    push_wire_u32(&mut out, MAGIC_CHILD_RECORD)?;
    push_wire_u32(&mut out, flags)?;
    push_str_u16_wire(&mut out, &rec.id)?;
    push_str_u16_wire(&mut out, &rec.parent_chat_id)?;
    push_str_u16_wire(&mut out, &rec.parent_run_id)?;
    push_str_u16_wire(&mut out, &rec.name)?;
    push_str_u16_wire(&mut out, &rec.task)?;
    push_str_u16_wire(&mut out, &rec.context)?;
    push_wire_i64(&mut out, rec.created_at)?;
    push_wire_i64(&mut out, rec.updated_at)?;

    if !rec.live_text.is_empty() {
        push_str_u16_wire(&mut out, &rec.live_text)?;
    }
    if !rec.live_reasoning.is_empty() {
        push_str_u16_wire(&mut out, &rec.live_reasoning)?;
    }
    if !rec.current_tool.is_empty() {
        push_str_u16_wire(&mut out, &rec.current_tool)?;
    }
    if !rec.current_tool_args.is_empty() {
        push_str_u16_wire(&mut out, &rec.current_tool_args)?;
    }
    if !rec.status_line.is_empty() {
        push_str_u16_wire(&mut out, &rec.status_line)?;
    }
    if !rec.result.is_empty() {
        push_str_u16_wire(&mut out, &rec.result)?;
    }
    if let Some(v) = rec.finished_at {
        push_wire_i64(&mut out, v)?;
    }
    if !rec.save_error.is_empty() {
        push_str_u16_wire(&mut out, &rec.save_error)?;
    }

    push_wire_u32(&mut out, cfg_flags)?;
    if cfg_flags & CFG_BIT_PROFILE_ID != 0 {
        push_str_u16_wire(&mut out, &rec.config.profile_id)?;
    }
    if cfg_flags & CFG_BIT_PROFILE_NAME_CUSTOM != 0 {
        push_str_u16_wire(&mut out, &rec.config.profile_name)?;
    }
    if cfg_flags & CFG_BIT_ASSISTANT_ID != 0 {
        push_str_u16_wire(&mut out, &rec.config.assistant_id)?;
    }
    if cfg_flags & CFG_BIT_ASSISTANT_NAME_CUSTOM != 0 {
        push_str_u16_wire(&mut out, &rec.config.assistant_name)?;
    }
    if cfg_flags & CFG_BIT_PROVIDER_ID != 0 {
        push_str_u16_wire(&mut out, &rec.config.provider_id)?;
    }
    if cfg_flags & CFG_BIT_MODEL != 0 {
        push_str_u16_wire(&mut out, &rec.config.model)?;
    }
    if cfg_flags & CFG_BIT_ALLOWED_TOOLS != 0 {
        push_wire_u32(&mut out, rec.config.allowed_tools.len() as u32)?;
        for t in &rec.config.allowed_tools {
            push_str_u16_wire(&mut out, t)?;
        }
    }
    if cfg_flags & CFG_BIT_ALLOWED_ACTIONS != 0 {
        push_wire_u32(&mut out, rec.config.allowed_actions.len() as u32)?;
        for (k, vals) in &rec.config.allowed_actions {
            push_str_u16_wire(&mut out, k)?;
            push_wire_u32(&mut out, vals.len() as u32)?;
            for v in vals {
                push_str_u16_wire(&mut out, v)?;
            }
        }
    }
    if cfg_flags & CFG_BIT_MAX_TOOL_ROUNDS != 0 {
        push_wire_i32(&mut out, rec.config.max_tool_rounds)?;
    }
    if cfg_flags & CFG_BIT_TIMEOUT_SECONDS != 0 {
        push_wire_i32(&mut out, rec.config.timeout_seconds)?;
    }
    if cfg_flags & CFG_BIT_EXTRA_INSTRUCTIONS != 0 {
        push_str_u16_wire(&mut out, &rec.config.extra_instructions)?;
    }

    if !rec.messages.is_empty() {
        push_wire_u32(&mut out, rec.messages.len() as u32)?;
        for msg in &rec.messages {
            write_stored_message_wire(&mut out, msg)?;
        }
    }
    Ok(out)
}

fn encode_child_record_json<F>(
    ints: &[i32],
    longs: &[i64],
    string_count: usize,
    visit_str: F,
) -> Result<Vec<u8>, i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    let mut c = EncodeCursor {
        ints,
        longs,
        ipos: 0,
        lpos: 0,
        spos: 0,
        string_count,
        visit_str,
    };

    let flags = c.next_int()?;
    let status_idx = (flags & 0x07) as usize;
    let approval_idx = ((flags >> CR_APPROVAL_SHIFT) & 0x03) as usize;
    let status_json = *SUBAGENT_STATUS_JSON
        .get(status_idx)
        .ok_or(STATUS_REQUEST_ERROR)?;
    let approval_json = *APPROVAL_MODE_JSON
        .get(approval_idx)
        .ok_or(STATUS_REQUEST_ERROR)?;
    let has_finished_at = flags & ENC_CR_FINISHED_AT_PRESENT != 0;

    let max_tool_rounds = c.next_int()?;
    let timeout_seconds = c.next_int()?;
    let allowed_tools_count = c.next_usize()?;
    let allowed_actions_count = c.next_usize()?;
    if allowed_tools_count > MAX_COLLECTION_ITEMS || allowed_actions_count > MAX_COLLECTION_ITEMS {
        return Err(STATUS_FALLBACK);
    }

    let mut action_lens = Vec::with_capacity(allowed_actions_count.min(32));
    for _ in 0..allowed_actions_count {
        let len = c.next_usize()?;
        if len > MAX_COLLECTION_ITEMS {
            return Err(STATUS_FALLBACK);
        }
        action_lens.push(len);
    }

    let created_at = c.next_long()?;
    let updated_at = c.next_long()?;
    let finished_at = if has_finished_at {
        Some(c.next_long()?)
    } else {
        None
    };

    // Fixed record strings: 0..13
    // 0:id, 1:parentChatId, 2:parentRunId, 3:name, 4:task, 5:context,
    // 6:liveText, 7:liveReasoning, 8:currentTool, 9:currentToolArgs, 10:statusLine, 11:result, 12:saveError
    // Fixed config strings: 13..20
    // 13:profileId, 14:profileName, 15:assistantId, 16:assistantName, 17:providerId, 18:model, 19:extraInstructions
    if string_count < 20 {
        return Err(STATUS_REQUEST_ERROR);
    }
    c.spos = 20;

    let mut out = Vec::with_capacity(1024);
    push_raw(&mut out, b"{\"id\":")?;
    c.write_req_str_at(&mut out, 0)?;
    push_raw(&mut out, b",\"parentChatId\":")?;
    c.write_req_str_at(&mut out, 1)?;
    push_raw(&mut out, b",\"parentRunId\":")?;
    c.write_req_str_at(&mut out, 2)?;
    push_raw(&mut out, b",\"name\":")?;
    c.write_req_str_at(&mut out, 3)?;
    push_raw(&mut out, b",\"task\":")?;
    c.write_req_str_at(&mut out, 4)?;
    push_raw(&mut out, b",\"context\":")?;
    c.write_req_str_at(&mut out, 5)?;

    push_raw(&mut out, b",\"config\":{\"profileId\":")?;
    c.write_req_str_at(&mut out, 13)?;
    push_raw(&mut out, b",\"profileName\":")?;
    c.write_req_str_at(&mut out, 14)?;
    push_raw(&mut out, b",\"assistantId\":")?;
    c.write_req_str_at(&mut out, 15)?;
    push_raw(&mut out, b",\"assistantName\":")?;
    c.write_req_str_at(&mut out, 16)?;
    push_raw(&mut out, b",\"providerId\":")?;
    c.write_req_str_at(&mut out, 17)?;
    push_raw(&mut out, b",\"model\":")?;
    c.write_req_str_at(&mut out, 18)?;
    push_raw(&mut out, b",\"approvalMode\":")?;
    push_raw(&mut out, approval_json)?;
    push_raw(&mut out, b",\"allowedTools\":[")?;
    for i in 0..allowed_tools_count {
        if i > 0 {
            push_raw(&mut out, b",")?;
        }
        c.write_next_req_str(&mut out)?;
    }
    push_raw(&mut out, b"],\"allowedActions\":{")?;
    for (i, &val_count) in action_lens.iter().enumerate() {
        if i > 0 {
            push_raw(&mut out, b",")?;
        }
        c.write_next_req_str(&mut out)?;
        push_raw(&mut out, b":[")?;
        for j in 0..val_count {
            if j > 0 {
                push_raw(&mut out, b",")?;
            }
            c.write_next_req_str(&mut out)?;
        }
        push_raw(&mut out, b"]")?;
    }
    push_raw(&mut out, b"},\"maxToolRounds\":")?;
    push_i64(&mut out, max_tool_rounds as i64)?;
    push_raw(&mut out, b",\"timeoutSeconds\":")?;
    push_i64(&mut out, timeout_seconds as i64)?;
    push_raw(&mut out, b",\"extraInstructions\":")?;
    c.write_req_str_at(&mut out, 19)?;
    push_raw(&mut out, b"}")?;

    push_raw(&mut out, b",\"status\":")?;
    push_raw(&mut out, status_json)?;
    push_raw(&mut out, b",\"messages\":")?;
    c.write_stored_message_array(&mut out)?;
    push_raw(&mut out, b",\"liveText\":")?;
    c.write_req_str_at(&mut out, 6)?;
    push_raw(&mut out, b",\"liveReasoning\":")?;
    c.write_req_str_at(&mut out, 7)?;
    push_raw(&mut out, b",\"currentTool\":")?;
    c.write_req_str_at(&mut out, 8)?;
    push_raw(&mut out, b",\"currentToolArgs\":")?;
    c.write_req_str_at(&mut out, 9)?;
    push_raw(&mut out, b",\"statusLine\":")?;
    c.write_req_str_at(&mut out, 10)?;
    push_raw(&mut out, b",\"result\":")?;
    c.write_req_str_at(&mut out, 11)?;
    push_raw(&mut out, b",\"createdAt\":")?;
    push_i64(&mut out, created_at)?;
    push_raw(&mut out, b",\"updatedAt\":")?;
    push_i64(&mut out, updated_at)?;
    push_raw(&mut out, b",\"finishedAt\":")?;
    match finished_at {
        Some(v) => push_i64(&mut out, v)?,
        None => push_raw(&mut out, b"null")?,
    }
    push_raw(&mut out, b",\"saveError\":")?;
    c.write_req_str_at(&mut out, 12)?;
    push_raw(&mut out, b"}")?;

    if c.ipos != ints.len() || c.lpos != longs.len() || c.spos != string_count {
        return Err(STATUS_REQUEST_ERROR);
    }
    Ok(out)
}

// ─── 2. ChatRepository: LiveDraft & List<StoredMessage> ─────────────────────

struct LiveDraftWire<'de> {
    chat_id: Cow<'de, str>,
    run_id: Cow<'de, str>,
    at: i64,
    text: Cow<'de, str>,
    reasoning: Option<Cow<'de, str>>,
    messages: Vec<StoredMessageWire<'de>>,
    message_snapshot: Option<Cow<'de, str>>,
    pending_prompt: Option<Cow<'de, str>>,
}

struct LiveDraftSeed;

impl<'de> DeserializeSeed<'de> for LiveDraftSeed {
    type Value = LiveDraftWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for LiveDraftSeed {
    type Value = LiveDraftWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("LiveDraft object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut chat_id: Option<Cow<'de, str>> = None;
        let mut run_id: Option<Cow<'de, str>> = None;
        let mut at: Option<i64> = None;
        let mut text: Option<Cow<'de, str>> = None;
        let mut reasoning: Option<Cow<'de, str>> = None;
        let mut messages: Vec<StoredMessageWire<'de>> = Vec::new();
        let mut message_snapshot: Option<Cow<'de, str>> = None;
        let mut pending_prompt: Option<Cow<'de, str>> = None;

        macro_rules! mark {
            ($bit:expr) => {{
                let mask: u8 = 1u8 << $bit;
                if seen & mask != 0 {
                    return Err(de::Error::custom("duplicate key"));
                }
                seen |= mask;
            }};
        }

        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "chatId" => {
                    mark!(0);
                    chat_id = Some(map.next_value_seed(CowStrSeed)?);
                }
                "runId" => {
                    mark!(1);
                    run_id = Some(map.next_value_seed(CowStrSeed)?);
                }
                "at" => {
                    mark!(2);
                    at = Some(map.next_value_seed(StrictI64Seed)?);
                }
                "text" => {
                    mark!(3);
                    text = Some(map.next_value_seed(CowStrSeed)?);
                }
                "reasoning" => {
                    mark!(4);
                    reasoning = map.next_value_seed(OptCowStrSeed)?;
                }
                "messages" => {
                    mark!(5);
                    messages = map.next_value_seed(StoredMessageListSeed)?;
                }
                "messageSnapshot" => {
                    mark!(6);
                    message_snapshot = map.next_value_seed(OptCowStrSeed)?;
                }
                "pendingPrompt" => {
                    mark!(7);
                    pending_prompt = map.next_value_seed(OptCowStrSeed)?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }

        Ok(LiveDraftWire {
            chat_id: chat_id.ok_or_else(|| de::Error::custom("missing chatId"))?,
            run_id: run_id.ok_or_else(|| de::Error::custom("missing runId"))?,
            at: at.ok_or_else(|| de::Error::custom("missing at"))?,
            text: text.ok_or_else(|| de::Error::custom("missing text"))?,
            reasoning,
            messages,
            message_snapshot,
            pending_prompt,
        })
    }
}

fn decode_live_draft_bytes(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    if bytes.is_empty() || bytes.len() > MAX_RECORD_FILE_BYTES {
        return Err(STATUS_FALLBACK);
    }
    if contains_surrogate_escape(bytes) {
        return Err(STATUS_FALLBACK);
    }
    let text = std::str::from_utf8(bytes).map_err(|_| STATUS_FALLBACK)?;
    let mut de = serde_json::Deserializer::from_str(text);
    let draft = LiveDraftSeed
        .deserialize(&mut de)
        .map_err(|_| STATUS_FALLBACK)?;
    if de.end().is_err() {
        return Err(STATUS_FALLBACK);
    }

    let mut flags = 0u32;
    if draft.reasoning.is_some() {
        flags |= LD_BIT_REASONING;
    }
    if !draft.messages.is_empty() {
        flags |= LD_BIT_MESSAGES;
    }
    if draft.message_snapshot.is_some() {
        flags |= LD_BIT_MESSAGE_SNAPSHOT;
    }
    if draft.pending_prompt.is_some() {
        flags |= LD_BIT_PENDING_PROMPT;
    }

    let mut out = Vec::with_capacity(bytes.len().saturating_mul(2).clamp(128, 256 * 1024));
    push_wire_u32(&mut out, MAGIC_LIVE_DRAFT)?;
    push_wire_u32(&mut out, flags)?;
    push_str_u16_wire(&mut out, &draft.chat_id)?;
    push_str_u16_wire(&mut out, &draft.run_id)?;
    push_wire_i64(&mut out, draft.at)?;
    push_str_u16_wire(&mut out, &draft.text)?;
    if let Some(ref v) = draft.reasoning {
        push_str_u16_wire(&mut out, v)?;
    }
    if let Some(ref v) = draft.message_snapshot {
        push_str_u16_wire(&mut out, v)?;
    }
    if let Some(ref v) = draft.pending_prompt {
        push_str_u16_wire(&mut out, v)?;
    }
    if !draft.messages.is_empty() {
        push_wire_u32(&mut out, draft.messages.len() as u32)?;
        for msg in &draft.messages {
            write_stored_message_wire(&mut out, msg)?;
        }
    }
    Ok(out)
}

fn encode_live_draft_json<F>(
    ints: &[i32],
    longs: &[i64],
    string_count: usize,
    visit_str: F,
) -> Result<Vec<u8>, i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    if string_count < 6 {
        return Err(STATUS_REQUEST_ERROR);
    }
    let mut c = EncodeCursor {
        ints,
        longs,
        ipos: 0,
        lpos: 0,
        spos: 6,
        string_count,
        visit_str,
    };
    let at = c.next_long()?;

    let mut out = Vec::with_capacity(512);
    push_raw(&mut out, b"{\"chatId\":")?;
    c.write_req_str_at(&mut out, 0)?;
    push_raw(&mut out, b",\"runId\":")?;
    c.write_req_str_at(&mut out, 1)?;
    push_raw(&mut out, b",\"at\":")?;
    push_i64(&mut out, at)?;
    push_raw(&mut out, b",\"text\":")?;
    c.write_req_str_at(&mut out, 2)?;
    push_raw(&mut out, b",\"reasoning\":")?;
    c.write_opt_str_at(&mut out, 3)?;
    push_raw(&mut out, b",\"messages\":")?;
    c.write_stored_message_array(&mut out)?;
    push_raw(&mut out, b",\"messageSnapshot\":")?;
    c.write_opt_str_at(&mut out, 4)?;
    push_raw(&mut out, b",\"pendingPrompt\":")?;
    c.write_opt_str_at(&mut out, 5)?;
    push_raw(&mut out, b"}")?;

    if c.ipos != ints.len() || c.lpos != longs.len() || c.spos != string_count {
        return Err(STATUS_REQUEST_ERROR);
    }
    Ok(out)
}

fn decode_message_list_bytes(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    if bytes.is_empty() || bytes.len() > MAX_RECORD_FILE_BYTES {
        return Err(STATUS_FALLBACK);
    }
    if contains_surrogate_escape(bytes) {
        return Err(STATUS_FALLBACK);
    }
    let text = std::str::from_utf8(bytes).map_err(|_| STATUS_FALLBACK)?;
    let mut de = serde_json::Deserializer::from_str(text);
    let msgs = StoredMessageListSeed
        .deserialize(&mut de)
        .map_err(|_| STATUS_FALLBACK)?;
    if de.end().is_err() {
        return Err(STATUS_FALLBACK);
    }

    let mut out = Vec::with_capacity(bytes.len().saturating_mul(2).clamp(64, 256 * 1024));
    push_wire_u32(&mut out, MAGIC_MSG_LIST)?;
    push_wire_u32(&mut out, msgs.len() as u32)?;
    for msg in &msgs {
        write_stored_message_wire(&mut out, msg)?;
    }
    Ok(out)
}

fn encode_message_list_json<F>(
    ints: &[i32],
    longs: &[i64],
    string_count: usize,
    visit_str: F,
) -> Result<Vec<u8>, i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    let mut c = EncodeCursor {
        ints,
        longs,
        ipos: 0,
        lpos: 0,
        spos: 0,
        string_count,
        visit_str,
    };
    let mut out = Vec::with_capacity(512);
    c.write_stored_message_array(&mut out)?;
    if c.ipos != ints.len() || c.lpos != longs.len() || c.spos != string_count {
        return Err(STATUS_REQUEST_ERROR);
    }
    Ok(out)
}

// ─── 3. TerminalSessionManager: List<TerminalInfo> ──────────────────────────

struct TerminalInfoWire<'de> {
    id: Cow<'de, str>,
    name: Cow<'de, str>,
    kind: Cow<'de, str>,
    shell: Cow<'de, str>,
    cwd: Cow<'de, str>,
    pid: Option<i32>,
    phase: Cow<'de, str>,
    owner_chat_id: Option<Cow<'de, str>>,
    exit_code: Option<i32>,
    note: Option<Cow<'de, str>>,
}

struct TerminalInfoSeed;

impl<'de> DeserializeSeed<'de> for TerminalInfoSeed {
    type Value = TerminalInfoWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for TerminalInfoSeed {
    type Value = TerminalInfoWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("TerminalInfo object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u16;
        let mut id: Option<Cow<'de, str>> = None;
        let mut name: Option<Cow<'de, str>> = None;
        let mut kind: Option<Cow<'de, str>> = None;
        let mut shell: Option<Cow<'de, str>> = None;
        let mut cwd: Option<Cow<'de, str>> = None;
        let mut pid: Option<i32> = None;
        let mut phase = Cow::Borrowed("running");
        let mut owner_chat_id: Option<Cow<'de, str>> = None;
        let mut exit_code: Option<i32> = None;
        let mut note: Option<Cow<'de, str>> = None;

        macro_rules! mark {
            ($bit:expr) => {{
                let mask: u16 = 1u16 << $bit;
                if seen & mask != 0 {
                    return Err(de::Error::custom("duplicate key"));
                }
                seen |= mask;
            }};
        }

        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "id" => {
                    mark!(0);
                    id = Some(map.next_value_seed(CowStrSeed)?);
                }
                "name" => {
                    mark!(1);
                    name = Some(map.next_value_seed(CowStrSeed)?);
                }
                "kind" => {
                    mark!(2);
                    kind = Some(map.next_value_seed(CowStrSeed)?);
                }
                "shell" => {
                    mark!(3);
                    shell = Some(map.next_value_seed(CowStrSeed)?);
                }
                "cwd" => {
                    mark!(4);
                    cwd = Some(map.next_value_seed(CowStrSeed)?);
                }
                "pid" => {
                    mark!(5);
                    pid = map.next_value_seed(OptI32Seed)?;
                }
                "phase" => {
                    mark!(6);
                    phase = map.next_value_seed(CowStrSeed)?;
                }
                "ownerChatId" => {
                    mark!(7);
                    owner_chat_id = map.next_value_seed(OptCowStrSeed)?;
                }
                "exitCode" => {
                    mark!(8);
                    exit_code = map.next_value_seed(OptI32Seed)?;
                }
                "note" => {
                    mark!(9);
                    note = map.next_value_seed(OptCowStrSeed)?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }

        Ok(TerminalInfoWire {
            id: id.ok_or_else(|| de::Error::custom("missing id"))?,
            name: name.ok_or_else(|| de::Error::custom("missing name"))?,
            kind: kind.ok_or_else(|| de::Error::custom("missing kind"))?,
            shell: shell.ok_or_else(|| de::Error::custom("missing shell"))?,
            cwd: cwd.ok_or_else(|| de::Error::custom("missing cwd"))?,
            pid,
            phase,
            owner_chat_id,
            exit_code,
            note,
        })
    }
}

struct TerminalInfoListSeed;

impl<'de> DeserializeSeed<'de> for TerminalInfoListSeed {
    type Value = Vec<TerminalInfoWire<'de>>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for TerminalInfoListSeed {
    type Value = Vec<TerminalInfoWire<'de>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("TerminalInfo array")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        let mut out = Vec::with_capacity(seq.size_hint().unwrap_or(0).min(16));
        while let Some(item) = seq.next_element_seed(TerminalInfoSeed)? {
            if out.len() >= MAX_COLLECTION_ITEMS {
                return Err(de::Error::custom("too many terminal sessions"));
            }
            out.push(item);
        }
        Ok(out)
    }
}

fn decode_terminal_list_bytes(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    if bytes.is_empty() || bytes.len() > MAX_RECORD_FILE_BYTES {
        return Err(STATUS_FALLBACK);
    }
    if contains_surrogate_escape(bytes) {
        return Err(STATUS_FALLBACK);
    }
    let text = std::str::from_utf8(bytes).map_err(|_| STATUS_FALLBACK)?;
    let mut de = serde_json::Deserializer::from_str(text);
    let items = TerminalInfoListSeed
        .deserialize(&mut de)
        .map_err(|_| STATUS_FALLBACK)?;
    if de.end().is_err() {
        return Err(STATUS_FALLBACK);
    }

    let mut out = Vec::with_capacity(bytes.len().saturating_mul(2).clamp(64, 64 * 1024));
    push_wire_u32(&mut out, MAGIC_TERMINAL_LIST)?;
    push_wire_u32(&mut out, items.len() as u32)?;
    for info in &items {
        let mut flags = 0u8;
        if info.pid.is_some() {
            flags |= TI_BIT_PID;
        }
        if info.phase.as_ref() != "running" {
            flags |= TI_BIT_PHASE_CUSTOM;
        }
        if info.owner_chat_id.is_some() {
            flags |= TI_BIT_OWNER_CHAT_ID;
        }
        if info.exit_code.is_some() {
            flags |= TI_BIT_EXIT_CODE;
        }
        if info.note.is_some() {
            flags |= TI_BIT_NOTE;
        }
        push_wire_u8(&mut out, flags)?;
        push_str_u16_wire(&mut out, &info.id)?;
        push_str_u16_wire(&mut out, &info.name)?;
        push_str_u16_wire(&mut out, &info.kind)?;
        push_str_u16_wire(&mut out, &info.shell)?;
        push_str_u16_wire(&mut out, &info.cwd)?;
        if let Some(pid) = info.pid {
            push_wire_i32(&mut out, pid)?;
        }
        if flags & TI_BIT_PHASE_CUSTOM != 0 {
            push_str_u16_wire(&mut out, &info.phase)?;
        }
        if let Some(ref owner) = info.owner_chat_id {
            push_str_u16_wire(&mut out, owner)?;
        }
        if let Some(code) = info.exit_code {
            push_wire_i32(&mut out, code)?;
        }
        if let Some(ref note) = info.note {
            push_str_u16_wire(&mut out, note)?;
        }
    }
    Ok(out)
}

/// Encodes `List<TerminalInfo>` matching `Json { ignoreUnknownKeys = true }` (`encodeDefaults = false`).
fn encode_terminal_list_json<F>(
    ints: &[i32],
    string_count: usize,
    mut visit_str: F,
) -> Result<Vec<u8>, i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    let mut ipos = 0usize;
    let next_int = |p: &mut usize| -> Result<i32, i32> {
        let v = *ints.get(*p).ok_or(STATUS_REQUEST_ERROR)?;
        *p += 1;
        Ok(v)
    };
    let count = usize::try_from(next_int(&mut ipos)?).map_err(|_| STATUS_REQUEST_ERROR)?;
    if count > MAX_COLLECTION_ITEMS {
        return Err(STATUS_FALLBACK);
    }
    if count.checked_mul(8) != Some(string_count) {
        return Err(STATUS_REQUEST_ERROR);
    }

    let mut out = Vec::with_capacity(count.saturating_mul(160).max(16));
    push_raw(&mut out, b"[")?;
    for i in 0..count {
        if i > 0 {
            push_raw(&mut out, b",")?;
        }
        let flags = next_int(&mut ipos)?;
        let pid = if flags & ENC_TI_HAS_PID != 0 {
            Some(next_int(&mut ipos)?)
        } else {
            None
        };
        let exit_code = if flags & ENC_TI_HAS_EXIT_CODE != 0 {
            Some(next_int(&mut ipos)?)
        } else {
            None
        };

        let sbase = i * 8;
        let write_req = |out: &mut Vec<u8>, idx: usize, visit: &mut F| -> Result<(), i32> {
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

        push_raw(&mut out, b"{\"id\":")?;
        write_req(&mut out, sbase, &mut visit_str)?;
        push_raw(&mut out, b",\"name\":")?;
        write_req(&mut out, sbase + 1, &mut visit_str)?;
        push_raw(&mut out, b",\"kind\":")?;
        write_req(&mut out, sbase + 2, &mut visit_str)?;
        push_raw(&mut out, b",\"shell\":")?;
        write_req(&mut out, sbase + 3, &mut visit_str)?;
        push_raw(&mut out, b",\"cwd\":")?;
        write_req(&mut out, sbase + 4, &mut visit_str)?;

        if let Some(p) = pid {
            push_raw(&mut out, b",\"pid\":")?;
            push_i64(&mut out, p as i64)?;
        }

        // `phase` default is "running": emit only when non-default.
        {
            let mut called = false;
            visit_str(sbase + 5, &mut |opt| {
                called = true;
                let units = opt.ok_or(STATUS_REQUEST_ERROR)?;
                if units != TERMINAL_DEFAULT_PHASE_U16 {
                    push_raw(&mut out, b",\"phase\":")?;
                    push_json_quoted_u16(&mut out, units)?;
                }
                Ok(())
            })?;
            if !called {
                return Err(STATUS_REQUEST_ERROR);
            }
        }

        // `ownerChatId` default is null: emit only when non-null.
        {
            let mut called = false;
            visit_str(sbase + 6, &mut |opt| {
                called = true;
                if let Some(units) = opt {
                    push_raw(&mut out, b",\"ownerChatId\":")?;
                    push_json_quoted_u16(&mut out, units)?;
                }
                Ok(())
            })?;
            if !called {
                return Err(STATUS_REQUEST_ERROR);
            }
        }

        if let Some(code) = exit_code {
            push_raw(&mut out, b",\"exitCode\":")?;
            push_i64(&mut out, code as i64)?;
        }

        // `note` default is null: emit only when non-null.
        {
            let mut called = false;
            visit_str(sbase + 7, &mut |opt| {
                called = true;
                if let Some(units) = opt {
                    push_raw(&mut out, b",\"note\":")?;
                    push_json_quoted_u16(&mut out, units)?;
                }
                Ok(())
            })?;
            if !called {
                return Err(STATUS_REQUEST_ERROR);
            }
        }
        push_raw(&mut out, b"}")?;
    }
    push_raw(&mut out, b"]")?;

    if ipos != ints.len() {
        return Err(STATUS_REQUEST_ERROR);
    }
    Ok(out)
}

// ─── 4. SlashCommand Parsing, JSON Object Arguments & Filtering ─────────────

/// Exact Kotlin JVM `Char.isWhitespace()` predicate (`Character.isWhitespace(c) || Character.isSpaceChar(c)`).
#[inline]
pub(crate) fn is_kotlin_whitespace_u16(u: u16) -> bool {
    matches!(
        u,
        0x0009..=0x000D
            | 0x001C..=0x0020
            | 0x00A0
            | 0x1680
            | 0x2000..=0x200A
            | 0x2028
            | 0x2029
            | 0x202F
            | 0x205F
            | 0x3000
    )
}

#[inline]
fn is_command_letter_u16(u: u16) -> bool {
    matches!(u, 0x41..=0x5A | 0x61..=0x7A)
}

#[inline]
fn is_command_body_u16(u: u16) -> bool {
    is_command_letter_u16(u) || matches!(u, 0x30..=0x39) || u == b'_' as u16
}

fn parse_slash_command_u16(units: &[u16]) -> Option<[i32; 4]> {
    let len = units.len();
    if len > i32::MAX as usize {
        return None;
    }
    let mut start = 0usize;
    while start < len && is_kotlin_whitespace_u16(units[start]) {
        start += 1;
    }
    if start + 1 >= len || units[start] != b'/' as u16 || !is_command_letter_u16(units[start + 1]) {
        return None;
    }
    let mut end = start + 2;
    while end < len {
        let u = units[end];
        if is_kotlin_whitespace_u16(u) {
            break;
        }
        if !is_command_body_u16(u) {
            return None;
        }
        end += 1;
    }
    let mut arg_start = end;
    while arg_start < len && is_kotlin_whitespace_u16(units[arg_start]) {
        arg_start += 1;
    }
    let mut arg_end = len;
    while arg_end > arg_start && is_kotlin_whitespace_u16(units[arg_end - 1]) {
        arg_end -= 1;
    }
    Some([
        start as i32,
        end as i32,
        arg_start as i32,
        arg_end as i32,
    ])
}

/// Zero-DOM streaming JSON object decoder emitting `NativeJsonTree.element` wire format.
struct SlashJsonState {
    out: Vec<u8>,
    nodes: usize,
}

impl SlashJsonState {
    fn bump(&mut self, depth: usize) -> Result<(), ()> {
        self.nodes += 1;
        if depth > MAX_SLASH_JSON_DEPTH || self.nodes > MAX_SLASH_JSON_NODES {
            Err(())
        } else {
            Ok(())
        }
    }
}

fn valid_json_number(s: &str) -> bool {
    let b = s.as_bytes();
    let mut i = usize::from(b.first() == Some(&b'-'));
    if i >= b.len() {
        return false;
    }
    if b[i] == b'0' {
        i += 1;
    } else if b[i].is_ascii_digit() {
        while i < b.len() && b[i].is_ascii_digit() {
            i += 1;
        }
    } else {
        return false;
    }
    if i < b.len() && b[i] == b'.' {
        i += 1;
        let start = i;
        while i < b.len() && b[i].is_ascii_digit() {
            i += 1;
        }
        if i == start {
            return false;
        }
    }
    if i < b.len() && (b[i] == b'e' || b[i] == b'E') {
        i += 1;
        if i < b.len() && (b[i] == b'+' || b[i] == b'-') {
            i += 1;
        }
        let start = i;
        while i < b.len() && b[i].is_ascii_digit() {
            i += 1;
        }
        if i == start {
            return false;
        }
    }
    i == b.len()
}

struct SlashJsonObjectSeed<'a> {
    state: &'a mut SlashJsonState,
    depth: usize,
}

impl<'de> DeserializeSeed<'de> for SlashJsonObjectSeed<'_> {
    type Value = ();

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        self.state
            .bump(self.depth)
            .map_err(|_| de::Error::custom("limits"))?;
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for SlashJsonObjectSeed<'_> {
    type Value = ();

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("JSON object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<(), A::Error> {
        push_wire_u8(&mut self.state.out, 6).map_err(|_| de::Error::custom("wire limit"))?;
        let count_pos = self.state.out.len();
        push_wire_u32(&mut self.state.out, 0).map_err(|_| de::Error::custom("wire limit"))?;
        let mut count = 0u32;
        let mut seen = HashSet::new();
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            if !seen.insert(key.clone()) {
                return Err(de::Error::custom("duplicate key"));
            }
            push_str_u16_wire(&mut self.state.out, &key)
                .map_err(|_| de::Error::custom("wire limit"))?;
            map.next_value_seed(SlashJsonValueSeed {
                state: self.state,
                depth: self.depth + 1,
            })?;
            count = count
                .checked_add(1)
                .ok_or_else(|| de::Error::custom("overflow"))?;
        }
        self.state.out[count_pos..count_pos + 4].copy_from_slice(&count.to_le_bytes());
        Ok(())
    }
}

struct SlashJsonValueSeed<'a> {
    state: &'a mut SlashJsonState,
    depth: usize,
}

impl<'de> DeserializeSeed<'de> for SlashJsonValueSeed<'_> {
    type Value = ();

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        self.state
            .bump(self.depth)
            .map_err(|_| de::Error::custom("limits"))?;
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for SlashJsonValueSeed<'_> {
    type Value = ();

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("JSON value")
    }

    fn visit_unit<E: de::Error>(self) -> Result<(), E> {
        push_wire_u8(&mut self.state.out, 0).map_err(|_| E::custom("wire limit"))
    }

    fn visit_bool<E: de::Error>(self, v: bool) -> Result<(), E> {
        push_wire_u8(&mut self.state.out, if v { 2 } else { 1 })
            .map_err(|_| E::custom("wire limit"))
    }

    fn visit_i64<E: de::Error>(self, v: i64) -> Result<(), E> {
        let s = v.to_string();
        push_wire_u8(&mut self.state.out, 4).map_err(|_| E::custom("wire limit"))?;
        push_str_u16_wire(&mut self.state.out, &s).map_err(|_| E::custom("wire limit"))
    }

    fn visit_u64<E: de::Error>(self, v: u64) -> Result<(), E> {
        let s = v.to_string();
        push_wire_u8(&mut self.state.out, 4).map_err(|_| E::custom("wire limit"))?;
        push_str_u16_wire(&mut self.state.out, &s).map_err(|_| E::custom("wire limit"))
    }

    fn visit_f64<E: de::Error>(self, v: f64) -> Result<(), E> {
        if !v.is_finite() {
            return Err(E::custom("non-finite float"));
        }
        let s = v.to_string();
        push_wire_u8(&mut self.state.out, 4).map_err(|_| E::custom("wire limit"))?;
        push_str_u16_wire(&mut self.state.out, &s).map_err(|_| E::custom("wire limit"))
    }

    fn visit_str<E: de::Error>(self, v: &str) -> Result<(), E> {
        push_wire_u8(&mut self.state.out, 3).map_err(|_| E::custom("wire limit"))?;
        push_str_u16_wire(&mut self.state.out, v).map_err(|_| E::custom("wire limit"))
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<(), A::Error> {
        push_wire_u8(&mut self.state.out, 5).map_err(|_| de::Error::custom("wire limit"))?;
        let count_pos = self.state.out.len();
        push_wire_u32(&mut self.state.out, 0).map_err(|_| de::Error::custom("wire limit"))?;
        let mut count = 0u32;
        while seq
            .next_element_seed(SlashJsonValueSeed {
                state: self.state,
                depth: self.depth + 1,
            })?
            .is_some()
        {
            count = count
                .checked_add(1)
                .ok_or_else(|| de::Error::custom("overflow"))?;
        }
        self.state.out[count_pos..count_pos + 4].copy_from_slice(&count.to_le_bytes());
        Ok(())
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<(), A::Error> {
        let Some(first_key) = map.next_key_seed(CowStrSeed)? else {
            push_wire_u8(&mut self.state.out, 6).map_err(|_| de::Error::custom("wire limit"))?;
            push_wire_u32(&mut self.state.out, 0).map_err(|_| de::Error::custom("wire limit"))?;
            return Ok(());
        };
        // With `serde_json`'s `arbitrary_precision`, numbers arrive as a 1-entry map
        // with key `$serde_json::private::Number`. Input was pre-checked to exclude that
        // literal substring, so this unambiguously identifies a raw JSON number token.
        if first_key.as_ref() == NUMBER_TOKEN_KEY {
            let lexeme = map.next_value_seed(CowStrSeed)?;
            if map.next_key_seed(CowStrSeed)?.is_some() || !valid_json_number(&lexeme) {
                return Err(de::Error::custom("invalid number token"));
            }
            push_wire_u8(&mut self.state.out, 4).map_err(|_| de::Error::custom("wire limit"))?;
            push_str_u16_wire(&mut self.state.out, &lexeme)
                .map_err(|_| de::Error::custom("wire limit"))?;
            return Ok(());
        }

        push_wire_u8(&mut self.state.out, 6).map_err(|_| de::Error::custom("wire limit"))?;
        let count_pos = self.state.out.len();
        push_wire_u32(&mut self.state.out, 0).map_err(|_| de::Error::custom("wire limit"))?;
        let mut count = 1u32;
        let mut seen = HashSet::new();
        seen.insert(first_key.clone());
        push_str_u16_wire(&mut self.state.out, &first_key)
            .map_err(|_| de::Error::custom("wire limit"))?;
        map.next_value_seed(SlashJsonValueSeed {
            state: self.state,
            depth: self.depth + 1,
        })?;
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            if !seen.insert(key.clone()) {
                return Err(de::Error::custom("duplicate key"));
            }
            push_str_u16_wire(&mut self.state.out, &key)
                .map_err(|_| de::Error::custom("wire limit"))?;
            map.next_value_seed(SlashJsonValueSeed {
                state: self.state,
                depth: self.depth + 1,
            })?;
            count = count
                .checked_add(1)
                .ok_or_else(|| de::Error::custom("overflow"))?;
        }
        self.state.out[count_pos..count_pos + 4].copy_from_slice(&count.to_le_bytes());
        Ok(())
    }
}

fn parse_slash_json_object_u16(units: &[u16]) -> Result<Vec<u8>, i32> {
    if units.is_empty() || units.len() > MAX_SLASH_JSON_UNITS {
        return Err(STATUS_FALLBACK);
    }
    let utf8 = if units.iter().all(|&u| u < 0x80) {
        let mut bytes = Vec::with_capacity(units.len());
        bytes.extend(units.iter().map(|&u| u as u8));
        // SAFETY: all units verified < 0x80.
        unsafe { String::from_utf8_unchecked(bytes) }
    } else {
        String::from_utf16(units).map_err(|_| STATUS_FALLBACK)?
    };
    if contains_surrogate_escape(utf8.as_bytes()) || utf8.contains(NUMBER_TOKEN_KEY) {
        return Err(STATUS_FALLBACK);
    }
    let mut state = SlashJsonState {
        out: Vec::with_capacity(utf8.len().saturating_mul(2).clamp(64, 64 * 1024)),
        nodes: 0,
    };
    push_wire_u32(&mut state.out, MAGIC_SLASH_JSON)?;
    let mut de = serde_json::Deserializer::from_str(&utf8);
    SlashJsonObjectSeed {
        state: &mut state,
        depth: 0,
    }
    .deserialize(&mut de)
    .map_err(|_| STATUS_FALLBACK)?;
    if de.end().is_err() {
        return Err(STATUS_FALLBACK);
    }
    Ok(state.out)
}

#[inline]
fn is_caseless_or_ascii_u16(u: u16) -> bool {
    u < 0x80 || char::from_u32(u32::from(u)).is_some_and(is_caseless_non_ascii)
}

#[inline]
fn ascii_icase_eq_u16(a: u16, b: u16) -> bool {
    a == b || (a < 0x80 && b < 0x80 && (a as u8).eq_ignore_ascii_case(&(b as u8)))
}

fn extract_slash_query_u16(text: &[u16]) -> Option<&[u16]> {
    let mut start = 0usize;
    while start < text.len() && is_kotlin_whitespace_u16(text[start]) {
        start += 1;
    }
    if start >= text.len() || text[start] != b'/' as u16 {
        return None;
    }
    let rest = &text[start + 1..];
    if rest.iter().any(|&u| is_kotlin_whitespace_u16(u)) {
        return None;
    }
    Some(rest)
}

/// Fuzzy match score: 0 = exact, 1 = prefix, 2 = substring, 3 = ordered subsequence, None = no match.
fn fuzzy_match_rank_u16(candidate: &[u16], query: &[u16]) -> Option<u8> {
    if query.is_empty() {
        return Some(if candidate.is_empty() { 0 } else { 1 });
    }
    if candidate.len() < query.len() {
        return None;
    }
    if candidate.len() == query.len()
        && candidate
            .iter()
            .zip(query)
            .all(|(&a, &b)| ascii_icase_eq_u16(a, b))
    {
        return Some(0);
    }
    if candidate[..query.len()]
        .iter()
        .zip(query)
        .all(|(&a, &b)| ascii_icase_eq_u16(a, b))
    {
        return Some(1);
    }
    // Contiguous substring check
    let limit = candidate.len() - query.len();
    for start in 1..=limit {
        if candidate[start..start + query.len()]
            .iter()
            .zip(query)
            .all(|(&a, &b)| ascii_icase_eq_u16(a, b))
        {
            return Some(2);
        }
    }
    // Ordered subsequence check
    let mut qi = 0usize;
    for &c in candidate {
        if ascii_icase_eq_u16(c, query[qi]) {
            qi += 1;
            if qi == query.len() {
                return Some(3);
            }
        }
    }
    None
}

fn filter_slash_commands_u16<F>(
    text: &[u16],
    count: usize,
    limit: usize,
    mode: i32,
    mut visit_str: F,
) -> Result<Vec<u8>, i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    if count > MAX_COLLECTION_ITEMS || (mode != SLASH_FILTER_PREFIX && mode != SLASH_FILTER_FUZZY) {
        return Err(STATUS_FALLBACK);
    }
    let Some(query) = extract_slash_query_u16(text) else {
        let mut out = Vec::with_capacity(8);
        push_wire_u32(&mut out, MAGIC_SLASH_FILTER)?;
        push_wire_u32(&mut out, 0)?;
        return Ok(out);
    };
    if limit == 0 || count == 0 {
        let mut out = Vec::with_capacity(8);
        push_wire_u32(&mut out, MAGIC_SLASH_FILTER)?;
        push_wire_u32(&mut out, 0)?;
        return Ok(out);
    }
    if !query.iter().copied().all(is_caseless_or_ascii_u16) {
        return Err(STATUS_FALLBACK);
    }

    let mut buckets: [Vec<u32>; 4] = [Vec::new(), Vec::new(), Vec::new(), Vec::new()];
    for i in 0..count {
        let mut called = false;
        visit_str(i, &mut |opt| {
            called = true;
            let cand = opt.ok_or(STATUS_REQUEST_ERROR)?;
            if !cand.iter().copied().all(is_caseless_or_ascii_u16) {
                return Err(STATUS_FALLBACK);
            }
            if mode == SLASH_FILTER_PREFIX {
                if cand.len() >= query.len()
                    && cand[..query.len()]
                        .iter()
                        .zip(query)
                        .all(|(&a, &b)| ascii_icase_eq_u16(a, b))
                {
                    let rank = usize::from(cand.len() != query.len());
                    buckets[rank].push(i as u32);
                }
            } else if let Some(rank) = fuzzy_match_rank_u16(cand, query) {
                buckets[rank as usize].push(i as u32);
            }
            Ok(())
        })?;
        if !called {
            return Err(STATUS_REQUEST_ERROR);
        }
    }

    let total: usize = buckets.iter().map(Vec::len).sum::<usize>().min(limit);
    let mut out = Vec::with_capacity(8 + total * 4);
    push_wire_u32(&mut out, MAGIC_SLASH_FILTER)?;
    push_wire_u32(&mut out, total as u32)?;
    let mut emitted = 0usize;
    for bucket in &buckets {
        for &idx in bucket {
            if emitted >= total {
                break;
            }
            push_wire_u32(&mut out, idx)?;
            emitted += 1;
        }
        if emitted >= total {
            break;
        }
    }
    Ok(out)
}

// ─── Shared C ABI Helpers ───────────────────────────────────────────────────

unsafe fn write_output_buffer(output: *mut SearchBuffer, bytes: Vec<u8>) {
    let owned = bytes.into_boxed_slice();
    let len = owned.len();
    let data = Box::into_raw(owned) as *mut u8;
    // SAFETY: caller guarantees `output` is a valid, aligned, writable SearchBuffer pointer.
    unsafe {
        output.write(SearchBuffer { data, len });
    }
}

unsafe fn reset_output_buffer(output: *mut SearchBuffer) -> Result<(), i32> {
    if output.is_null() {
        return Err(STATUS_REQUEST_ERROR);
    }
    // SAFETY: caller guarantees `output` is a valid, aligned, writable SearchBuffer pointer.
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        });
    }
    Ok(())
}

unsafe fn run_read_file_ffi(
    path_ptr: *const u8,
    path_len: usize,
    output: *mut SearchBuffer,
    decode: fn(&[u8]) -> Result<Vec<u8>, i32>,
) -> i32 {
    if unsafe { reset_output_buffer(output) }.is_err() {
        return STATUS_REQUEST_ERROR;
    }
    if path_ptr.is_null() || path_len == 0 || path_len > MAX_PATH_BYTES {
        return STATUS_FALLBACK;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: caller guarantees `path_ptr` points to `path_len` readable bytes.
        let path_bytes = unsafe { slice::from_raw_parts(path_ptr, path_len) };
        let path_str = std::str::from_utf8(path_bytes).map_err(|_| STATUS_FALLBACK)?;
        if path_str.contains('\0') {
            return Err(STATUS_FALLBACK);
        }
        let bytes = match read_bounded_file(Path::new(path_str), MAX_RECORD_FILE_BYTES) {
            ReadBounded::Missing => return Err(STATUS_MISSING),
            ReadBounded::Fallback => return Err(STATUS_FALLBACK),
            ReadBounded::Bytes(b) => b,
        };
        let wire = decode(&bytes)?;
        unsafe { write_output_buffer(output, wire) };
        Ok::<(), i32>(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

unsafe fn run_decode_bytes_ffi(
    bytes_ptr: *const u8,
    bytes_len: usize,
    output: *mut SearchBuffer,
    decode: fn(&[u8]) -> Result<Vec<u8>, i32>,
) -> i32 {
    if unsafe { reset_output_buffer(output) }.is_err() {
        return STATUS_REQUEST_ERROR;
    }
    if (bytes_len > 0 && bytes_ptr.is_null()) || bytes_len > MAX_RECORD_FILE_BYTES {
        return STATUS_FALLBACK;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: caller guarantees `bytes_ptr` points to `bytes_len` readable bytes when non-empty.
        let bytes = if bytes_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(bytes_ptr, bytes_len) }
        };
        let wire = decode(bytes)?;
        unsafe { write_output_buffer(output, wire) };
        Ok::<(), i32>(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

struct ConsumerBridge<'a> {
    handler: &'a mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>,
}

unsafe extern "C" fn string_consumer_trampoline(
    ctx: *mut c_void,
    ptr: *const u16,
    len: usize,
    is_null: bool,
) -> i32 {
    if ctx.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    // SAFETY: `ctx` is a valid `&mut ConsumerBridge` created on the current stack frame.
    let bridge = unsafe { &mut *(ctx as *mut ConsumerBridge<'_>) };
    let res = if is_null {
        (bridge.handler)(None)
    } else if len == 0 {
        (bridge.handler)(Some(&[]))
    } else if ptr.is_null() {
        Err(STATUS_REQUEST_ERROR)
    } else {
        // SAFETY: caller provides `len` readable UTF-16 code units for the duration of this call.
        let units = unsafe { slice::from_raw_parts(ptr, len) };
        (bridge.handler)(Some(units))
    };
    match res {
        Ok(()) => STATUS_OK,
        Err(code) => code,
    }
}

fn invoke_visit_string(
    visit_string: VisitStringFn,
    visit_ctx: *mut c_void,
    idx: usize,
    handler: &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>,
) -> Result<(), i32> {
    let mut bridge = ConsumerBridge { handler };
    // SAFETY: `visit_string` and `visit_ctx` satisfy the C ABI contract provided by JNI.
    let status = unsafe {
        visit_string(
            visit_ctx,
            idx,
            string_consumer_trampoline,
            (&mut bridge as *mut ConsumerBridge<'_>).cast::<c_void>(),
        )
    };
    if status == STATUS_OK {
        Ok(())
    } else {
        Err(status)
    }
}

// ─── C ABI Exports ──────────────────────────────────────────────────────────

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_runtime_read_child_record(
    path_ptr: *const u8,
    path_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    unsafe { run_read_file_ffi(path_ptr, path_len, output, decode_child_record_bytes) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_runtime_decode_child_record(
    bytes_ptr: *const u8,
    bytes_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    unsafe { run_decode_bytes_ffi(bytes_ptr, bytes_len, output, decode_child_record_bytes) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_runtime_encode_child_record(
    ints_ptr: *const i32,
    ints_len: usize,
    longs_ptr: *const i64,
    longs_len: usize,
    string_count: usize,
    visit_string: VisitStringFn,
    visit_ctx: *mut c_void,
    output: *mut SearchBuffer,
) -> i32 {
    if unsafe { reset_output_buffer(output) }.is_err() {
        return STATUS_REQUEST_ERROR;
    }
    if (ints_len > 0 && ints_ptr.is_null()) || (longs_len > 0 && longs_ptr.is_null()) {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let ints = if ints_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(ints_ptr, ints_len) }
        };
        let longs = if longs_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(longs_ptr, longs_len) }
        };
        let json_bytes = encode_child_record_json(ints, longs, string_count, |idx, cb| {
            invoke_visit_string(visit_string, visit_ctx, idx, cb)
        })?;
        unsafe { write_output_buffer(output, json_bytes) };
        Ok::<(), i32>(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_runtime_read_live_draft(
    path_ptr: *const u8,
    path_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    unsafe { run_read_file_ffi(path_ptr, path_len, output, decode_live_draft_bytes) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_runtime_decode_live_draft(
    bytes_ptr: *const u8,
    bytes_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    unsafe { run_decode_bytes_ffi(bytes_ptr, bytes_len, output, decode_live_draft_bytes) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_runtime_encode_live_draft(
    ints_ptr: *const i32,
    ints_len: usize,
    longs_ptr: *const i64,
    longs_len: usize,
    string_count: usize,
    visit_string: VisitStringFn,
    visit_ctx: *mut c_void,
    output: *mut SearchBuffer,
) -> i32 {
    if unsafe { reset_output_buffer(output) }.is_err() {
        return STATUS_REQUEST_ERROR;
    }
    if (ints_len > 0 && ints_ptr.is_null()) || (longs_len > 0 && longs_ptr.is_null()) {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let ints = if ints_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(ints_ptr, ints_len) }
        };
        let longs = if longs_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(longs_ptr, longs_len) }
        };
        let json_bytes = encode_live_draft_json(ints, longs, string_count, |idx, cb| {
            invoke_visit_string(visit_string, visit_ctx, idx, cb)
        })?;
        unsafe { write_output_buffer(output, json_bytes) };
        Ok::<(), i32>(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_runtime_read_message_list(
    path_ptr: *const u8,
    path_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    unsafe { run_read_file_ffi(path_ptr, path_len, output, decode_message_list_bytes) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_runtime_decode_message_list(
    bytes_ptr: *const u8,
    bytes_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    unsafe { run_decode_bytes_ffi(bytes_ptr, bytes_len, output, decode_message_list_bytes) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_runtime_encode_message_list(
    ints_ptr: *const i32,
    ints_len: usize,
    longs_ptr: *const i64,
    longs_len: usize,
    string_count: usize,
    visit_string: VisitStringFn,
    visit_ctx: *mut c_void,
    output: *mut SearchBuffer,
) -> i32 {
    if unsafe { reset_output_buffer(output) }.is_err() {
        return STATUS_REQUEST_ERROR;
    }
    if (ints_len > 0 && ints_ptr.is_null()) || (longs_len > 0 && longs_ptr.is_null()) {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let ints = if ints_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(ints_ptr, ints_len) }
        };
        let longs = if longs_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(longs_ptr, longs_len) }
        };
        let json_bytes = encode_message_list_json(ints, longs, string_count, |idx, cb| {
            invoke_visit_string(visit_string, visit_ctx, idx, cb)
        })?;
        unsafe { write_output_buffer(output, json_bytes) };
        Ok::<(), i32>(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_runtime_read_terminal_list(
    path_ptr: *const u8,
    path_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    unsafe { run_read_file_ffi(path_ptr, path_len, output, decode_terminal_list_bytes) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_runtime_decode_terminal_list(
    bytes_ptr: *const u8,
    bytes_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    unsafe { run_decode_bytes_ffi(bytes_ptr, bytes_len, output, decode_terminal_list_bytes) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_runtime_encode_terminal_list(
    ints_ptr: *const i32,
    ints_len: usize,
    string_count: usize,
    visit_string: VisitStringFn,
    visit_ctx: *mut c_void,
    output: *mut SearchBuffer,
) -> i32 {
    if unsafe { reset_output_buffer(output) }.is_err() {
        return STATUS_REQUEST_ERROR;
    }
    if ints_len > 0 && ints_ptr.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let ints = if ints_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(ints_ptr, ints_len) }
        };
        let json_bytes = encode_terminal_list_json(ints, string_count, |idx, cb| {
            invoke_visit_string(visit_string, visit_ctx, idx, cb)
        })?;
        unsafe { write_output_buffer(output, json_bytes) };
        Ok::<(), i32>(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_slash_parse_command_u16(
    text: *const u16,
    len: usize,
    out_ranges: *mut i32,
) -> i32 {
    if out_ranges.is_null() || (len > 0 && text.is_null()) {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let units = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(text, len) }
        };
        let Some(ranges) = parse_slash_command_u16(units) else {
            return STATUS_NOT_MATCH;
        };
        // SAFETY: caller provides writable buffer for 4 i32 elements.
        unsafe {
            ptr::copy_nonoverlapping(ranges.as_ptr(), out_ranges, 4);
        }
        STATUS_OK
    })) {
        Ok(status) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_slash_parse_json_object_u16(
    text: *const u16,
    len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if unsafe { reset_output_buffer(output) }.is_err() {
        return STATUS_REQUEST_ERROR;
    }
    if len > 0 && text.is_null() {
        return STATUS_FALLBACK;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let units = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(text, len) }
        };
        let wire = parse_slash_json_object_u16(units)?;
        unsafe { write_output_buffer(output, wire) };
        Ok::<(), i32>(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_slash_filter_commands_u16(
    text: *const u16,
    text_len: usize,
    count: usize,
    limit: usize,
    mode: i32,
    visit_string: VisitStringFn,
    visit_ctx: *mut c_void,
    output: *mut SearchBuffer,
) -> i32 {
    if unsafe { reset_output_buffer(output) }.is_err() {
        return STATUS_REQUEST_ERROR;
    }
    if text_len > 0 && text.is_null() {
        return STATUS_FALLBACK;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let units = if text_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(text, text_len) }
        };
        let wire = filter_slash_commands_u16(units, count, limit, mode, |idx, cb| {
            invoke_visit_string(visit_string, visit_ctx, idx, cb)
        })?;
        unsafe { write_output_buffer(output, wire) };
        Ok::<(), i32>(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

// ─── Unit Tests ─────────────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    use super::*;

    fn to_u16(s: &str) -> Vec<u16> {
        s.encode_utf16().collect()
    }

    fn visit_vec<'a>(
        strings: &'a [Option<Vec<u16>>],
    ) -> impl FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32> + 'a
    {
        move |idx, cb| {
            let slot = strings.get(idx).ok_or(STATUS_REQUEST_ERROR)?;
            cb(slot.as_deref())
        }
    }

    struct Reader<'a> {
        buf: &'a [u8],
        pos: usize,
    }

    impl<'a> Reader<'a> {
        fn new(buf: &'a [u8]) -> Self {
            Self { buf, pos: 0 }
        }
        fn u8(&mut self) -> u8 {
            let v = self.buf[self.pos];
            self.pos += 1;
            v
        }
        fn u32(&mut self) -> u32 {
            let v = u32::from_le_bytes(self.buf[self.pos..self.pos + 4].try_into().unwrap());
            self.pos += 4;
            v
        }
        fn i32(&mut self) -> i32 {
            let v = i32::from_le_bytes(self.buf[self.pos..self.pos + 4].try_into().unwrap());
            self.pos += 4;
            v
        }
        fn i64(&mut self) -> i64 {
            let v = i64::from_le_bytes(self.buf[self.pos..self.pos + 8].try_into().unwrap());
            self.pos += 8;
            v
        }
        fn str(&mut self) -> String {
            let units = self.u32() as usize;
            let mut v = Vec::with_capacity(units);
            for _ in 0..units {
                let u = u16::from_le_bytes(self.buf[self.pos..self.pos + 2].try_into().unwrap());
                self.pos += 2;
                v.push(u);
            }
            String::from_utf16(&v).unwrap()
        }
    }

    #[test]
    fn child_record_roundtrip_and_strict_fallback() {
        let json = concat!(
            r#"{"id":"agent_1","parentChatId":"chat_1","parentRunId":"run_1","#,
            r#""name":"分析器","task":"检查日志🚀","context":"ctx","#,
            r#""config":{"profileId":"p1","profileName":"自定义","assistantId":"a1","#,
            r#""assistantName":"助手A","providerId":"prov1","model":"m1","approvalMode":"DENY","#,
            r#""allowedTools":["read_file","grep"],"allowedActions":{"shell":["ls","cat"]},"#,
            r#""maxToolRounds":8,"timeoutSeconds":120,"extraInstructions":"仔细检查"},"#,
            r#""status":"COMPLETED","messages":[{"id":"m1","role":"assistant","text":"完成\n换行","#,
            r#""reasoning":"思考","toolName":null,"toolArgs":null,"toolOutput":null,"toolOk":null,"#,
            r#""toolCallId":null,"imageBase64":null,"imagesBase64":[],"toolCalls":[{"id":"tc1","name":"grep","arguments":"{\"q\":\"x\"}"}],"#,
            r#""runId":"r1","model":"m1","promptTokens":10,"completionTokens":20,"reasoningTokens":5,"cachedTokens":2,"#,
            r#""elapsedMs":300,"firstTokenMs":50,"edited":true,"traceNote":"note","steer":false,"timestamp":1700000000000,"#,
            r#""fileActivities":[{"path":"/a.txt","kind":"MODIFIED","addedLines":3,"removedLines":1,"sizeBytes":99,"description":"edit","previousPath":null}],"#,
            r#""runElapsedMs":450}],"liveText":"","liveReasoning":"","currentTool":"","currentToolArgs":"","#,
            r#""statusLine":"ok","result":"done","createdAt":1700000000000,"updatedAt":1700000005000,"finishedAt":1700000005000,"saveError":""}"#
        );

        let wire = decode_child_record_bytes(json.as_bytes()).expect("decode child record");
        let mut r = Reader::new(&wire);
        assert_eq!(r.u32(), MAGIC_CHILD_RECORD);
        let flags = r.u32();
        assert_eq!(flags & 0x07, 2); // COMPLETED
        assert_eq!((flags >> CR_APPROVAL_SHIFT) & 0x03, 2); // DENY
        assert_ne!(flags & CR_BIT_STATUS_LINE, 0);
        assert_ne!(flags & CR_BIT_RESULT, 0);
        assert_ne!(flags & CR_BIT_FINISHED_AT, 0);
        assert_ne!(flags & CR_BIT_MESSAGES, 0);
        assert_eq!(r.str(), "agent_1");
        assert_eq!(r.str(), "chat_1");
        assert_eq!(r.str(), "run_1");
        assert_eq!(r.str(), "分析器");
        assert_eq!(r.str(), "检查日志🚀");
        assert_eq!(r.str(), "ctx");
        assert_eq!(r.i64(), 1_700_000_000_000);
        assert_eq!(r.i64(), 1_700_000_005_000);
        assert_eq!(r.str(), "ok");
        assert_eq!(r.str(), "done");
        assert_eq!(r.i64(), 1_700_000_005_000);

        // Encode back and verify exact JSON equality
        let ints = vec![
            (2 | (2 << CR_APPROVAL_SHIFT) | ENC_CR_FINISHED_AT_PRESENT), // flags
            8,   // maxToolRounds
            120, // timeoutSeconds
            2,   // allowedTools.len
            1,   // allowedActions.len
            2,   // allowedActions["shell"].len
            1,   // messages.len
            ENC_MSG_EDITED | ENC_MSG_RUN_ELAPSED_PRESENT,
            10,
            20,
            5,
            2,
            0, // images
            1, // toolCalls
            1, // fileActivities
            1 | ENC_FA_ADDED_LINES | ENC_FA_REMOVED_LINES | ENC_FA_SIZE_BYTES,
            3,
            1,
        ];
        let longs = vec![
            1_700_000_000_000,
            1_700_000_005_000,
            1_700_000_005_000,
            300,
            50,
            1_700_000_000_000,
            450,
            99,
        ];
        let strings: Vec<Option<Vec<u16>>> = vec![
            // 13 record strings
            Some(to_u16("agent_1")),
            Some(to_u16("chat_1")),
            Some(to_u16("run_1")),
            Some(to_u16("分析器")),
            Some(to_u16("检查日志🚀")),
            Some(to_u16("ctx")),
            Some(to_u16("")),
            Some(to_u16("")),
            Some(to_u16("")),
            Some(to_u16("")),
            Some(to_u16("ok")),
            Some(to_u16("done")),
            Some(to_u16("")),
            // 7 config strings
            Some(to_u16("p1")),
            Some(to_u16("自定义")),
            Some(to_u16("a1")),
            Some(to_u16("助手A")),
            Some(to_u16("prov1")),
            Some(to_u16("m1")),
            Some(to_u16("仔细检查")),
            // allowedTools
            Some(to_u16("read_file")),
            Some(to_u16("grep")),
            // allowedActions
            Some(to_u16("shell")),
            Some(to_u16("ls")),
            Some(to_u16("cat")),
            // 12 message fixed strings
            Some(to_u16("m1")),
            Some(to_u16("assistant")),
            Some(to_u16("完成\n换行")),
            Some(to_u16("思考")),
            None,
            None,
            None,
            None,
            None,
            Some(to_u16("r1")),
            Some(to_u16("m1")),
            Some(to_u16("note")),
            // toolCall 0
            Some(to_u16("tc1")),
            Some(to_u16("grep")),
            Some(to_u16("{\"q\":\"x\"}")),
            // fileActivity 0
            Some(to_u16("/a.txt")),
            Some(to_u16("edit")),
            None,
        ];
        let encoded = encode_child_record_json(&ints, &longs, strings.len(), visit_vec(&strings))
            .expect("encode child record");
        assert_eq!(std::str::from_utf8(&encoded).unwrap(), json);

        // Missing createdAt -> fallback
        let missing_created = r#"{"id":"a","parentChatId":"c","parentRunId":"r","name":"n","task":"t","context":"x","config":{}}"#;
        assert_eq!(decode_child_record_bytes(missing_created.as_bytes()), Err(STATUS_FALLBACK));

        // Duplicate key -> fallback
        let dup = r#"{"id":"a","id":"b","parentChatId":"c","parentRunId":"r","name":"n","task":"t","context":"x","config":{},"createdAt":1}"#;
        assert_eq!(decode_child_record_bytes(dup.as_bytes()), Err(STATUS_FALLBACK));

        // Quoted numeric -> fallback
        let quoted_num = r#"{"id":"a","parentChatId":"c","parentRunId":"r","name":"n","task":"t","context":"x","config":{},"createdAt":"1"}"#;
        assert_eq!(decode_child_record_bytes(quoted_num.as_bytes()), Err(STATUS_FALLBACK));

        // Surrogate escape -> fallback
        let surr = r#"{"id":"a","parentChatId":"c","parentRunId":"r","name":"\ud83d\ude80","task":"t","context":"x","config":{},"createdAt":1}"#;
        assert_eq!(decode_child_record_bytes(surr.as_bytes()), Err(STATUS_FALLBACK));
    }

    #[test]
    fn live_draft_and_message_list_roundtrip() {
        let draft_json = r#"{"chatId":"c1","runId":"r1","at":1700000000000,"text":"第一行\n第二行","reasoning":"思考中","messages":[],"messageSnapshot":"c1.live-uuid.messages","pendingPrompt":"@prompt:目录"}"#;
        let wire = decode_live_draft_bytes(draft_json.as_bytes()).expect("decode live draft");
        let mut r = Reader::new(&wire);
        assert_eq!(r.u32(), MAGIC_LIVE_DRAFT);
        let flags = r.u32();
        assert_eq!(flags, LD_BIT_REASONING | LD_BIT_MESSAGE_SNAPSHOT | LD_BIT_PENDING_PROMPT);
        assert_eq!(r.str(), "c1");
        assert_eq!(r.str(), "r1");
        assert_eq!(r.i64(), 1_700_000_000_000);
        assert_eq!(r.str(), "第一行\n第二行");
        assert_eq!(r.str(), "思考中");
        assert_eq!(r.str(), "c1.live-uuid.messages");
        assert_eq!(r.str(), "@prompt:目录");
        assert_eq!(r.pos, wire.len());

        let strings: Vec<Option<Vec<u16>>> = vec![
            Some(to_u16("c1")),
            Some(to_u16("r1")),
            Some(to_u16("第一行\n第二行")),
            Some(to_u16("思考中")),
            Some(to_u16("c1.live-uuid.messages")),
            Some(to_u16("@prompt:目录")),
        ];
        let encoded = encode_live_draft_json(&[0], &[1_700_000_000_000], strings.len(), visit_vec(&strings))
            .expect("encode live draft");
        assert_eq!(std::str::from_utf8(&encoded).unwrap(), draft_json);

        // Empty message list
        let empty_wire = decode_message_list_bytes(b"[]").expect("decode empty msg list");
        let mut er = Reader::new(&empty_wire);
        assert_eq!(er.u32(), MAGIC_MSG_LIST);
        assert_eq!(er.u32(), 0);
        let encoded_empty = encode_message_list_json(&[0], &[], 0, visit_vec(&[]))
            .expect("encode empty msg list");
        assert_eq!(encoded_empty, b"[]");
    }

    #[test]
    fn terminal_list_roundtrip_omits_defaults_matching_kotlin() {
        let json = r#"[{"id":"t1","name":"bash","kind":"android","shell":"bash","cwd":"/data","pid":4242,"ownerChatId":"chat1"},{"id":"t2","name":"alpine","kind":"alpine","shell":"sh","cwd":"/root","phase":"exited","exitCode":0,"note":"done"}]"#;
        let wire = decode_terminal_list_bytes(json.as_bytes()).expect("decode terminal list");
        let mut r = Reader::new(&wire);
        assert_eq!(r.u32(), MAGIC_TERMINAL_LIST);
        assert_eq!(r.u32(), 2);
        let f0 = r.u8();
        assert_eq!(f0, TI_BIT_PID | TI_BIT_OWNER_CHAT_ID);
        assert_eq!(r.str(), "t1");
        assert_eq!(r.str(), "bash");
        assert_eq!(r.str(), "android");
        assert_eq!(r.str(), "bash");
        assert_eq!(r.str(), "/data");
        assert_eq!(r.i32(), 4242);
        assert_eq!(r.str(), "chat1");

        let f1 = r.u8();
        assert_eq!(f1, TI_BIT_PHASE_CUSTOM | TI_BIT_EXIT_CODE | TI_BIT_NOTE);
        assert_eq!(r.str(), "t2");
        assert_eq!(r.str(), "alpine");
        assert_eq!(r.str(), "alpine");
        assert_eq!(r.str(), "sh");
        assert_eq!(r.str(), "/root");
        assert_eq!(r.str(), "exited");
        assert_eq!(r.i32(), 0);
        assert_eq!(r.str(), "done");
        assert_eq!(r.pos, wire.len());

        let ints = vec![2, ENC_TI_HAS_PID, 4242, ENC_TI_HAS_EXIT_CODE, 0];
        let strings: Vec<Option<Vec<u16>>> = vec![
            Some(to_u16("t1")),
            Some(to_u16("bash")),
            Some(to_u16("android")),
            Some(to_u16("bash")),
            Some(to_u16("/data")),
            Some(to_u16("running")),
            Some(to_u16("chat1")),
            None,
            Some(to_u16("t2")),
            Some(to_u16("alpine")),
            Some(to_u16("alpine")),
            Some(to_u16("sh")),
            Some(to_u16("/root")),
            Some(to_u16("exited")),
            None,
            Some(to_u16("done")),
        ];
        let encoded = encode_terminal_list_json(&ints, strings.len(), visit_vec(&strings))
            .expect("encode terminal list");
        assert_eq!(std::str::from_utf8(&encoded).unwrap(), json);
    }

    #[test]
    fn slash_command_parse_json_and_filter_parity() {
        assert_eq!(
            parse_slash_command_u16(&to_u16("  /goal  finish the migration  ")),
            Some([2, 7, 9, 29])
        );
        assert_eq!(parse_slash_command_u16(&to_u16("/goal")), Some([0, 5, 5, 5]));
        assert_eq!(parse_slash_command_u16(&to_u16("/data/notes.md")), None);
        assert_eq!(parse_slash_command_u16(&to_u16("/")), None);
        assert_eq!(parse_slash_command_u16(&to_u16("hello /goal")), None);
        // Kotlin Char.isWhitespace() includes Character.isSpaceChar (\u00A0, \u2007, \u202F, \u3000)
        assert_eq!(parse_slash_command_u16(&to_u16("\u{00A0}/goal")), Some([1, 6, 6, 6]));
        assert_eq!(parse_slash_command_u16(&to_u16("\u{2007}/goal\u{202F}arg\u{00A0}")), Some([1, 6, 7, 10]));
        assert_eq!(parse_slash_command_u16(&to_u16("\u{3000}/Goal_1\u{3000}hi\u{3000}")), Some([1, 8, 9, 11]));

        // JSON object parsing
        let wire = parse_slash_json_object_u16(&to_u16(r#"{"query":"weather","limit":3,"ok":true,"empty":null,"arr":[1.5,-0.0]}"#))
            .expect("parse json object");
        let mut r = Reader::new(&wire);
        assert_eq!(r.u32(), MAGIC_SLASH_JSON);
        assert_eq!(r.u8(), 6); // object
        assert_eq!(r.u32(), 5);
        assert_eq!(r.str(), "query");
        assert_eq!(r.u8(), 3);
        assert_eq!(r.str(), "weather");
        assert_eq!(r.str(), "limit");
        assert_eq!(r.u8(), 4);
        assert_eq!(r.str(), "3");
        assert_eq!(r.str(), "ok");
        assert_eq!(r.u8(), 2);
        assert_eq!(r.str(), "empty");
        assert_eq!(r.u8(), 0);
        assert_eq!(r.str(), "arr");
        assert_eq!(r.u8(), 5);
        assert_eq!(r.u32(), 2);
        assert_eq!(r.u8(), 4);
        assert_eq!(r.str(), "1.5");
        assert_eq!(r.u8(), 4);
        assert_eq!(r.str(), "-0.0");
        assert_eq!(r.pos, wire.len());

        // Non-object root and duplicate keys fall back
        assert_eq!(parse_slash_json_object_u16(&to_u16("[1,2]")), Err(STATUS_FALLBACK));
        assert_eq!(parse_slash_json_object_u16(&to_u16(r#"{"a":1,"a":2}"#)), Err(STATUS_FALLBACK));

        // Prefix filter: exact match ranked first, preserving relative order
        let cmds: Vec<Option<Vec<u16>>> = vec![
            Some(to_u16("goal_read")),
            Some(to_u16("goal")),
            Some(to_u16("goal_resume")),
            Some(to_u16("web_search")),
        ];
        let filtered = filter_slash_commands_u16(
            &to_u16("/GOAL"),
            cmds.len(),
            5,
            SLASH_FILTER_PREFIX,
            visit_vec(&cmds),
        )
        .expect("filter prefix");
        let mut fr = Reader::new(&filtered);
        assert_eq!(fr.u32(), MAGIC_SLASH_FILTER);
        assert_eq!(fr.u32(), 3);
        assert_eq!(fr.u32(), 1); // "goal" exact match first
        assert_eq!(fr.u32(), 0); // "goal_read"
        assert_eq!(fr.u32(), 2); // "goal_resume"

        // Fuzzy filter
        let fuzzy = filter_slash_commands_u16(
            &to_u16("/ws"),
            cmds.len(),
            5,
            SLASH_FILTER_FUZZY,
            visit_vec(&cmds),
        )
        .expect("filter fuzzy");
        let mut zr = Reader::new(&fuzzy);
        assert_eq!(zr.u32(), MAGIC_SLASH_FILTER);
        assert_eq!(zr.u32(), 1);
        assert_eq!(zr.u32(), 3); // "web_search" subsequence match
    }

    #[test]
    fn defaults_unknown_keys_recursion_limits_and_file_reads() {
        // ChildRunRecord minimal defaults: updatedAt defaults to createdAt; config uses Kotlin defaults; unknown keys ignored.
        let minimal = r#"{"id":"a","parentChatId":"c","parentRunId":"r","name":"n","task":"t","context":"x","config":{"extraUnknown":{"nested":[1,2,3]}},"createdAt":12345,"unknownTop":true}"#;
        let wire = decode_child_record_bytes(minimal.as_bytes()).expect("decode minimal child record");
        let mut r = Reader::new(&wire);
        assert_eq!(r.u32(), MAGIC_CHILD_RECORD);
        let flags = r.u32();
        assert_eq!(flags & 0x07, 0); // QUEUED
        assert_eq!((flags >> CR_APPROVAL_SHIFT) & 0x03, 1); // ASK
        assert_eq!(r.str(), "a");
        assert_eq!(r.str(), "c");
        assert_eq!(r.str(), "r");
        assert_eq!(r.str(), "n");
        assert_eq!(r.str(), "t");
        assert_eq!(r.str(), "x");
        assert_eq!(r.i64(), 12345);
        assert_eq!(r.i64(), 12345); // updatedAt == createdAt
        assert_eq!(r.u32(), 0); // all ChildRunConfig defaults
        assert_eq!(r.pos, wire.len());

        // Trailing garbage -> STATUS_FALLBACK
        let trailing = format!("{minimal} {{}}");
        assert_eq!(decode_child_record_bytes(trailing.as_bytes()), Err(STATUS_FALLBACK));

        // Deep recursion > 128 -> STATUS_FALLBACK (never stack overflow)
        let deep = format!("{}{}", "{\"a\":".repeat(140), "1".to_string() + &"}".repeat(140));
        assert_eq!(parse_slash_json_object_u16(&to_u16(&deep)), Err(STATUS_FALLBACK));

        // Unpaired UTF-16 surrogates on encode map to '?' matching String.toByteArray(UTF_8)
        let bad_u16 = vec![b'A' as u16, 0xD800, b'B' as u16, 0xDC00, b'C' as u16];
        let mut out = Vec::new();
        push_json_quoted_u16(&mut out, &bad_u16).expect("encode unpaired surrogate");
        assert_eq!(out, br#""A?B?C""#);

        // Literal "$serde_json::private::Number" key in slash JSON object falls back cleanly
        assert_eq!(
            parse_slash_json_object_u16(&to_u16(r#"{"$serde_json::private::Number":"42"}"#)),
            Err(STATUS_FALLBACK)
        );

        // Bounded file read: missing file -> STATUS_MISSING, valid file -> STATUS_OK
        let nonce = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("sx-runtime-wire-{nonce}"));
        std::fs::create_dir_all(&dir).unwrap();
        let missing = dir.join("missing.json");
        let m_bytes = missing.to_string_lossy().as_bytes().to_vec();
        let mut buf = SearchBuffer { data: ptr::null_mut(), len: 0 };
        let st = unsafe { sx_runtime_read_terminal_list(m_bytes.as_ptr(), m_bytes.len(), &mut buf) };
        assert_eq!(st, STATUS_MISSING);
        assert!(buf.data.is_null());

        let valid = dir.join("sessions.json");
        std::fs::write(&valid, r#"[{"id":"1","name":"sh","kind":"android","shell":"sh","cwd":"/"}]"#).unwrap();
        let v_bytes = valid.to_string_lossy().as_bytes().to_vec();
        let st2 = unsafe { sx_runtime_read_terminal_list(v_bytes.as_ptr(), v_bytes.len(), &mut buf) };
        assert_eq!(st2, STATUS_OK);
        assert!(!buf.data.is_null());
        unsafe { crate::sx_search_free(buf.data, buf.len) };
        let _ = std::fs::remove_dir_all(&dir);
    }
}
