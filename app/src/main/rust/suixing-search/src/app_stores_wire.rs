//! Zero-DOM wire codecs and file readers for persistent JSON app stores:
//! - `ConversationViewports` (`ViewportBookmark` single & batch decode, compact encode)
//! - `TodoStore` (`todos.json`: `List<TodoItem>` file/bytes decode, pretty encode)
//! - `GoalStore` (`goal.json`: `Goal` file/bytes decode, pretty encode)
//! - `ScheduleStore` (`schedules.json`: `List<Schedule>` file/bytes decode, pretty encode)
//!
//! Strict parity policy:
//! - Any `serde_json` parse error, recursion-limit error, quoted primitive, `-0.0` for integer,
//!   out-of-range numeric, missing required field, duplicate key, invalid UTF-8, surrogate escape,
//!   or non-regular/oversized file returns `STATUS_FALLBACK` so Kotlin's `kotlinx.serialization`
//!   makes the authoritative parse vs corrupt/quarantine decision.
//! - On encode, unpaired UTF-16 surrogates or non-finite floats return `STATUS_FALLBACK` so
//!   Kotlin handles platform-specific encoding cleanly; valid surrogate pairs encode directly to
//!   4-byte UTF-8.

use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer};
use memchr::memchr_iter;
use serde::de::{self, DeserializeSeed, IgnoredAny, MapAccess, SeqAccess, Visitor};
use serde_json::value::RawValue;
use std::borrow::Cow;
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

const MAGIC_VIEWPORT: u32 = 0x3150_5653; // "SVP1"
const MAGIC_VIEWPORT_BATCH: u32 = 0x3142_5653; // "SVB1"
const MAGIC_TODOS: u32 = 0x3144_5453; // "STD1"
const MAGIC_GOAL: u32 = 0x314C_4753; // "SGL1"
const MAGIC_SCHEDULES: u32 = 0x3143_5353; // "SSC1"

const BATCH_ENTRY_OK: u8 = 0;
const BATCH_ENTRY_FALLBACK: u8 = 1;

// ViewportBookmark decode wire flags
const VP_BIT_ROW_KEY: u32 = 1 << 0;
const VP_BIT_MESSAGE_ID: u32 = 1 << 1;
const VP_BIT_RUN_ID: u32 = 1 << 2;
const VP_BIT_NEARBY: u32 = 1 << 3;
const VP_BIT_OFFSET: u32 = 1 << 4;
const VP_BIT_FOLLOW_LATEST_FALSE: u32 = 1 << 5;
const VP_BIT_SHOWN_TURNS: u32 = 1 << 6;
const VP_BIT_TOTAL_TURNS: u32 = 1 << 7;
const VP_BIT_WIDTH: u32 = 1 << 8;
const VP_BIT_FONT_SCALE: u32 = 1 << 9;
const VP_BIT_TOP_ANCHORED_TRUE: u32 = 1 << 10;

// ViewportBookmark encode input flags
const ENC_VP_FOLLOW_LATEST: i32 = 1 << 0;
const ENC_VP_TOP_ANCHORED: i32 = 1 << 1;
const ENC_VP_HAS_FONT_SCALE: i32 = 1 << 2;

// TodoItem status wire codes
const TODO_STATUS_PENDING: u8 = 0;
const TODO_STATUS_IN_PROGRESS: u8 = 1;
const TODO_STATUS_COMPLETED: u8 = 2;
const TODO_STATUS_CUSTOM: u8 = 3;

// Goal decode wire flags
const GOAL_BIT_TEXT: u32 = 1 << 0;
const GOAL_BIT_UPDATED_AT: u32 = 1 << 1;
const GOAL_BIT_ID: u32 = 1 << 2;
const GOAL_BIT_CHAT_ID: u32 = 1 << 3;
const GOAL_STATUS_SHIFT: u32 = 4; // 2 bits: 0=ACTIVE, 1=PAUSED, 2=BLOCKED, 3=COMPLETED
const GOAL_BIT_PROGRESS: u32 = 1 << 6;
const GOAL_BIT_DETAIL: u32 = 1 << 7;
const GOAL_BIT_REVISION: u32 = 1 << 8;
const GOAL_BIT_WAKE_AT: u32 = 1 << 9;

const GOAL_STATUS_ACTIVE: u8 = 0;
const GOAL_STATUS_PAUSED: u8 = 1;
const GOAL_STATUS_BLOCKED: u8 = 2;
const GOAL_STATUS_COMPLETED: u8 = 3;
const GOAL_STATUS_JSON: [&[u8]; 4] = [
    b"\"ACTIVE\"",
    b"\"PAUSED\"",
    b"\"BLOCKED\"",
    b"\"COMPLETED\"",
];

// Schedule decode wire flags
const SCH_BIT_AT_MILLIS: u32 = 1 << 0;
const SCH_BIT_EVERY_SECONDS: u32 = 1 << 1;
const SCH_BIT_TIME_OF_DAY: u32 = 1 << 2;
const SCH_BIT_NEXT_AT: u32 = 1 << 3;
const SCH_BIT_DISABLED: u32 = 1 << 4;
const SCH_BIT_MISSED_AT: u32 = 1 << 5;
const SCH_KIND_SHIFT: u32 = 6; // 2 bits: 0="at", 1="every_seconds", 2="daily", 3=custom

const SCH_KIND_AT: u8 = 0;
const SCH_KIND_EVERY: u8 = 1;
const SCH_KIND_DAILY: u8 = 2;
const SCH_KIND_CUSTOM: u8 = 3;

const MAX_PATH_BYTES: usize = 4096;
const MAX_STORE_FILE_BYTES: usize = 16 * 1024 * 1024;
const MAX_COLLECTION_ITEMS: usize = 65_536;
const MAX_WIRE_BYTES: usize = 32 * 1024 * 1024;
const MAX_ENCODE_OUTPUT_BYTES: usize = 32 * 1024 * 1024;

pub type StringConsumerFn = unsafe extern "C" fn(*mut c_void, *const u16, usize, bool) -> i32;
pub type VisitStringFn =
    unsafe extern "C" fn(*mut c_void, usize, StringConsumerFn, *mut c_void) -> i32;

// ─── Shared Helpers ─────────────────────────────────────────────────────────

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

/// Convert UTF-16 code units into UTF-8 bytes in `out`. Returns `Err(STATUS_FALLBACK)` on any
/// unpaired surrogate or if the output would exceed `max_bytes`.
fn utf16_to_utf8_strict(units: &[u16], out: &mut Vec<u8>, max_bytes: usize) -> Result<(), i32> {
    out.clear();
    if units.len() > max_bytes {
        return Err(STATUS_FALLBACK);
    }
    let mut i = 0usize;
    while i < units.len() {
        let u = units[i];
        if u < 0x80 {
            let start = i;
            i += 1;
            while i < units.len() && units[i] < 0x80 {
                i += 1;
            }
            let run = &units[start..i];
            if out
                .len()
                .checked_add(run.len())
                .is_none_or(|n| n > max_bytes)
            {
                return Err(STATUS_FALLBACK);
            }
            out.reserve(run.len());
            out.extend(run.iter().map(|&c| c as u8));
            continue;
        }
        let (cp, step) = if (0xd800..=0xdbff).contains(&u) {
            if i + 1 < units.len() && (0xdc00..=0xdfff).contains(&units[i + 1]) {
                (
                    0x10000 + (((u as u32 - 0xd800) << 10) | (units[i + 1] as u32 - 0xdc00)),
                    2,
                )
            } else {
                return Err(STATUS_FALLBACK);
            }
        } else if (0xdc00..=0xdfff).contains(&u) {
            return Err(STATUS_FALLBACK);
        } else {
            (u as u32, 1)
        };
        let mut utf8 = [0u8; 4];
        let encoded = char::from_u32(cp)
            .ok_or(STATUS_FALLBACK)?
            .encode_utf8(&mut utf8);
        if out
            .len()
            .checked_add(encoded.len())
            .is_none_or(|n| n > max_bytes)
        {
            return Err(STATUS_FALLBACK);
        }
        out.extend_from_slice(encoded.as_bytes());
        i += step;
    }
    Ok(())
}

// ─── Strict Zero-DOM Serde Seeds ────────────────────────────────────────────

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

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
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
    fn visit_some<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        CowStrSeed.deserialize(deserializer).map(Some)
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

struct StringVecSeed;

impl<'de> DeserializeSeed<'de> for StringVecSeed {
    type Value = Vec<Cow<'de, str>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for StringVecSeed {
    type Value = Vec<Cow<'de, str>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("string array")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        let mut items = Vec::with_capacity(seq.size_hint().unwrap_or(0).min(16));
        while let Some(item) = seq.next_element_seed(CowStrSeed)? {
            if items.len() >= MAX_COLLECTION_ITEMS {
                return Err(de::Error::custom("string array exceeds limit"));
            }
            items.push(item);
        }
        Ok(items)
    }
}

fn parse_raw_finite_f32(raw: &RawValue) -> Option<f32> {
    let s = raw.get();
    let first = *s.as_bytes().first()?;
    if !matches!(first, b'-' | b'0'..=b'9') {
        return None;
    }
    let v = s.parse::<f32>().ok()?;
    if v.is_finite() { Some(v) } else { None }
}

// ─── 1. ViewportBookmark Decode ─────────────────────────────────────────────

struct ViewportWire<'de> {
    conversation_id: Cow<'de, str>,
    row_key: Option<Cow<'de, str>>,
    message_id: Option<Cow<'de, str>>,
    run_id: Option<Cow<'de, str>>,
    nearby_message_ids: Vec<Cow<'de, str>>,
    offset: i32,
    follow_latest: bool,
    shown_turns: i32,
    total_turns: i32,
    width: i32,
    font_scale: f32,
    top_anchored: bool,
}

struct ViewportSeed;

impl<'de> DeserializeSeed<'de> for ViewportSeed {
    type Value = ViewportWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ViewportSeed {
    type Value = ViewportWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ViewportBookmark object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u16;
        let mut conversation_id: Option<Cow<'de, str>> = None;
        let mut row_key: Option<Cow<'de, str>> = None;
        let mut message_id: Option<Cow<'de, str>> = None;
        let mut run_id: Option<Cow<'de, str>> = None;
        let mut nearby_message_ids: Vec<Cow<'de, str>> = Vec::new();
        let mut offset = 0i32;
        let mut follow_latest = true;
        let mut shown_turns = 12i32;
        let mut total_turns = 0i32;
        let mut width = 0i32;
        let mut font_scale = 1.0f32;
        let mut top_anchored = false;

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
                "conversationId" => {
                    mark!(0);
                    conversation_id = Some(map.next_value_seed(CowStrSeed)?);
                }
                "rowKey" => {
                    mark!(1);
                    row_key = map.next_value_seed(OptCowStrSeed)?;
                }
                "messageId" => {
                    mark!(2);
                    message_id = map.next_value_seed(OptCowStrSeed)?;
                }
                "runId" => {
                    mark!(3);
                    run_id = map.next_value_seed(OptCowStrSeed)?;
                }
                "nearbyMessageIds" => {
                    mark!(4);
                    nearby_message_ids = map.next_value_seed(StringVecSeed)?;
                }
                "offset" => {
                    mark!(5);
                    offset = map.next_value_seed(StrictI32Seed)?;
                }
                "followLatest" => {
                    mark!(6);
                    follow_latest = map.next_value_seed(StrictBoolSeed)?;
                }
                "shownTurns" => {
                    mark!(7);
                    shown_turns = map.next_value_seed(StrictI32Seed)?;
                }
                "totalTurns" => {
                    mark!(8);
                    total_turns = map.next_value_seed(StrictI32Seed)?;
                }
                "width" => {
                    mark!(9);
                    width = map.next_value_seed(StrictI32Seed)?;
                }
                "fontScale" => {
                    mark!(10);
                    let raw: &'de RawValue = map.next_value()?;
                    font_scale = parse_raw_finite_f32(raw)
                        .ok_or_else(|| de::Error::custom("invalid fontScale"))?;
                }
                "topAnchored" => {
                    mark!(11);
                    top_anchored = map.next_value_seed(StrictBoolSeed)?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }

        let Some(conversation_id) = conversation_id else {
            return Err(de::Error::custom("missing conversationId"));
        };
        Ok(ViewportWire {
            conversation_id,
            row_key,
            message_id,
            run_id,
            nearby_message_ids,
            offset,
            follow_latest,
            shown_turns,
            total_turns,
            width,
            font_scale,
            top_anchored,
        })
    }
}

fn write_viewport_record(out: &mut Vec<u8>, vp: &ViewportWire<'_>) -> Result<(), i32> {
    let mut flags = 0u32;
    if vp.row_key.is_some() {
        flags |= VP_BIT_ROW_KEY;
    }
    if vp.message_id.is_some() {
        flags |= VP_BIT_MESSAGE_ID;
    }
    if vp.run_id.is_some() {
        flags |= VP_BIT_RUN_ID;
    }
    if !vp.nearby_message_ids.is_empty() {
        flags |= VP_BIT_NEARBY;
    }
    if vp.offset != 0 {
        flags |= VP_BIT_OFFSET;
    }
    if !vp.follow_latest {
        flags |= VP_BIT_FOLLOW_LATEST_FALSE;
    }
    if vp.shown_turns != 12 {
        flags |= VP_BIT_SHOWN_TURNS;
    }
    if vp.total_turns != 0 {
        flags |= VP_BIT_TOTAL_TURNS;
    }
    if vp.width != 0 {
        flags |= VP_BIT_WIDTH;
    }
    if vp.font_scale.to_bits() != 1.0f32.to_bits() {
        flags |= VP_BIT_FONT_SCALE;
    }
    if vp.top_anchored {
        flags |= VP_BIT_TOP_ANCHORED_TRUE;
    }

    push_wire_u32(out, flags)?;
    push_str_u16_wire(out, vp.conversation_id.as_ref())?;
    if let Some(ref s) = vp.row_key {
        push_str_u16_wire(out, s.as_ref())?;
    }
    if let Some(ref s) = vp.message_id {
        push_str_u16_wire(out, s.as_ref())?;
    }
    if let Some(ref s) = vp.run_id {
        push_str_u16_wire(out, s.as_ref())?;
    }
    if !vp.nearby_message_ids.is_empty() {
        push_wire_u32(out, vp.nearby_message_ids.len() as u32)?;
        for id in &vp.nearby_message_ids {
            push_str_u16_wire(out, id.as_ref())?;
        }
    }
    if vp.offset != 0 {
        push_wire_i32(out, vp.offset)?;
    }
    if vp.shown_turns != 12 {
        push_wire_i32(out, vp.shown_turns)?;
    }
    if vp.total_turns != 0 {
        push_wire_i32(out, vp.total_turns)?;
    }
    if vp.width != 0 {
        push_wire_i32(out, vp.width)?;
    }
    if vp.font_scale.to_bits() != 1.0f32.to_bits() {
        push_wire_u32(out, vp.font_scale.to_bits())?;
    }
    Ok(())
}

fn parse_viewport_bytes<'a>(bytes: &'a [u8]) -> Result<ViewportWire<'a>, i32> {
    if bytes.len() > MAX_STORE_FILE_BYTES || contains_surrogate_escape(bytes) {
        return Err(STATUS_FALLBACK);
    }
    let text = std::str::from_utf8(bytes).map_err(|_| STATUS_FALLBACK)?;
    let mut de = serde_json::Deserializer::from_str(text);
    let parsed = ViewportSeed.deserialize(&mut de).map_err(|_| STATUS_FALLBACK)?;
    de.end().map_err(|_| STATUS_FALLBACK)?;
    Ok(parsed)
}

fn decode_viewport_bytes(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    let vp = parse_viewport_bytes(bytes)?;
    let mut out = Vec::with_capacity(128);
    push_wire_u32(&mut out, MAGIC_VIEWPORT)?;
    write_viewport_record(&mut out, &vp)?;
    Ok(out)
}

fn decode_viewport_batch_u16<F>(count: usize, mut visit: F) -> Result<Vec<u8>, i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    if count > MAX_COLLECTION_ITEMS {
        return Err(STATUS_FALLBACK);
    }
    let mut out = Vec::with_capacity(count.saturating_mul(96).clamp(16, 256 * 1024));
    push_wire_u32(&mut out, MAGIC_VIEWPORT_BATCH)?;
    push_wire_u32(&mut out, count as u32)?;
    let mut scratch = Vec::with_capacity(512);
    for idx in 0..count {
        let mut called = false;
        let mut is_valid_utf8 = false;
        visit(idx, &mut |opt| {
            called = true;
            let Some(units) = opt else {
                is_valid_utf8 = false;
                return Ok(());
            };
            is_valid_utf8 = utf16_to_utf8_strict(units, &mut scratch, MAX_STORE_FILE_BYTES).is_ok();
            Ok(())
        })?;
        if !called {
            return Err(STATUS_REQUEST_ERROR);
        }
        if is_valid_utf8 {
            if let Ok(vp) = parse_viewport_bytes(&scratch) {
                let mark = out.len();
                if push_wire_u8(&mut out, BATCH_ENTRY_OK).is_ok()
                    && write_viewport_record(&mut out, &vp).is_ok()
                {
                    continue;
                }
                out.truncate(mark);
                return Err(STATUS_FALLBACK);
            }
        }
        push_wire_u8(&mut out, BATCH_ENTRY_FALLBACK)?;
    }
    Ok(out)
}

// ─── 2. TodoStore (`List<TodoItem>`) Decode ─────────────────────────────────

struct TodoItemWire<'de> {
    id: Cow<'de, str>,
    subject: Cow<'de, str>,
    status: Cow<'de, str>,
}

struct TodoItemSeed;

impl<'de> DeserializeSeed<'de> for TodoItemSeed {
    type Value = TodoItemWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for TodoItemSeed {
    type Value = TodoItemWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("TodoItem object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut id: Option<Cow<'de, str>> = None;
        let mut subject: Option<Cow<'de, str>> = None;
        let mut status: Cow<'de, str> = Cow::Borrowed("pending");

        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "id" => {
                    if seen & (1 << 0) != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 0;
                    id = Some(map.next_value_seed(CowStrSeed)?);
                }
                "subject" => {
                    if seen & (1 << 1) != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 1;
                    subject = Some(map.next_value_seed(CowStrSeed)?);
                }
                "status" => {
                    if seen & (1 << 2) != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 2;
                    status = map.next_value_seed(CowStrSeed)?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }

        let (Some(id), Some(subject)) = (id, subject) else {
            return Err(de::Error::custom("missing required TodoItem field"));
        };
        Ok(TodoItemWire {
            id,
            subject,
            status,
        })
    }
}

struct TodoListSeed;

impl<'de> DeserializeSeed<'de> for TodoListSeed {
    type Value = Vec<TodoItemWire<'de>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for TodoListSeed {
    type Value = Vec<TodoItemWire<'de>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("TodoItem array")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        let mut items = Vec::with_capacity(seq.size_hint().unwrap_or(0).min(32));
        while let Some(item) = seq.next_element_seed(TodoItemSeed)? {
            if items.len() >= MAX_COLLECTION_ITEMS {
                return Err(de::Error::custom("todo list exceeds limit"));
            }
            items.push(item);
        }
        Ok(items)
    }
}

fn decode_todos_bytes(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    if bytes.len() > MAX_STORE_FILE_BYTES || contains_surrogate_escape(bytes) {
        return Err(STATUS_FALLBACK);
    }
    let text = std::str::from_utf8(bytes).map_err(|_| STATUS_FALLBACK)?;
    let mut de = serde_json::Deserializer::from_str(text);
    let items = TodoListSeed
        .deserialize(&mut de)
        .map_err(|_| STATUS_FALLBACK)?;
    de.end().map_err(|_| STATUS_FALLBACK)?;

    let mut out = Vec::with_capacity(8 + items.len().saturating_mul(64));
    push_wire_u32(&mut out, MAGIC_TODOS)?;
    push_wire_u32(&mut out, items.len() as u32)?;
    for item in &items {
        let status_code = match item.status.as_ref() {
            "pending" => TODO_STATUS_PENDING,
            "in_progress" => TODO_STATUS_IN_PROGRESS,
            "completed" => TODO_STATUS_COMPLETED,
            _ => TODO_STATUS_CUSTOM,
        };
        push_wire_u8(&mut out, status_code)?;
        push_str_u16_wire(&mut out, item.id.as_ref())?;
        push_str_u16_wire(&mut out, item.subject.as_ref())?;
        if status_code == TODO_STATUS_CUSTOM {
            push_str_u16_wire(&mut out, item.status.as_ref())?;
        }
    }
    Ok(out)
}

fn read_todos_file(path: &Path) -> Result<Vec<u8>, i32> {
    let bytes = match read_bounded_file(path, MAX_STORE_FILE_BYTES) {
        ReadBounded::Missing => return Err(STATUS_MISSING),
        ReadBounded::Fallback => return Err(STATUS_FALLBACK),
        ReadBounded::Bytes(b) => b,
    };
    decode_todos_bytes(&bytes)
}

// ─── 3. GoalStore (`Goal`) Decode ───────────────────────────────────────────

struct GoalWire<'de> {
    text: Cow<'de, str>,
    updated_at: i64,
    id: Cow<'de, str>,
    chat_id: Cow<'de, str>,
    status: u8,
    progress: Cow<'de, str>,
    detail: Cow<'de, str>,
    revision: i32,
    wake_at: i64,
}

impl Default for GoalWire<'_> {
    fn default() -> Self {
        Self {
            text: Cow::Borrowed(""),
            updated_at: 0,
            id: Cow::Borrowed(""),
            chat_id: Cow::Borrowed(""),
            status: GOAL_STATUS_PAUSED,
            progress: Cow::Borrowed(""),
            detail: Cow::Borrowed(""),
            revision: 0,
            wake_at: 0,
        }
    }
}

struct GoalSeed;

impl<'de> DeserializeSeed<'de> for GoalSeed {
    type Value = GoalWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for GoalSeed {
    type Value = GoalWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("Goal object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u16;
        let mut out = GoalWire::default();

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
                "text" => {
                    mark!(0);
                    out.text = map.next_value_seed(CowStrSeed)?;
                }
                "updatedAt" => {
                    mark!(1);
                    out.updated_at = map.next_value_seed(StrictI64Seed)?;
                }
                "id" => {
                    mark!(2);
                    out.id = map.next_value_seed(CowStrSeed)?;
                }
                "chatId" => {
                    mark!(3);
                    out.chat_id = map.next_value_seed(CowStrSeed)?;
                }
                "status" => {
                    mark!(4);
                    let raw = map.next_value_seed(CowStrSeed)?;
                    out.status = match raw.as_ref() {
                        "ACTIVE" => GOAL_STATUS_ACTIVE,
                        "PAUSED" => GOAL_STATUS_PAUSED,
                        "BLOCKED" => GOAL_STATUS_BLOCKED,
                        "COMPLETED" => GOAL_STATUS_COMPLETED,
                        _ => return Err(de::Error::custom("unknown GoalStatus")),
                    };
                }
                "progress" => {
                    mark!(5);
                    out.progress = map.next_value_seed(CowStrSeed)?;
                }
                "detail" => {
                    mark!(6);
                    out.detail = map.next_value_seed(CowStrSeed)?;
                }
                "revision" => {
                    mark!(7);
                    out.revision = map.next_value_seed(StrictI32Seed)?;
                }
                "wakeAt" => {
                    mark!(8);
                    out.wake_at = map.next_value_seed(StrictI64Seed)?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }
        Ok(out)
    }
}

fn decode_goal_bytes(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    if bytes.len() > MAX_STORE_FILE_BYTES || contains_surrogate_escape(bytes) {
        return Err(STATUS_FALLBACK);
    }
    let text = std::str::from_utf8(bytes).map_err(|_| STATUS_FALLBACK)?;
    let mut de = serde_json::Deserializer::from_str(text);
    let goal = GoalSeed.deserialize(&mut de).map_err(|_| STATUS_FALLBACK)?;
    de.end().map_err(|_| STATUS_FALLBACK)?;

    let mut flags = u32::from(goal.status & 0x3) << GOAL_STATUS_SHIFT;
    if !goal.text.is_empty() {
        flags |= GOAL_BIT_TEXT;
    }
    if goal.updated_at != 0 {
        flags |= GOAL_BIT_UPDATED_AT;
    }
    if !goal.id.is_empty() {
        flags |= GOAL_BIT_ID;
    }
    if !goal.chat_id.is_empty() {
        flags |= GOAL_BIT_CHAT_ID;
    }
    if !goal.progress.is_empty() {
        flags |= GOAL_BIT_PROGRESS;
    }
    if !goal.detail.is_empty() {
        flags |= GOAL_BIT_DETAIL;
    }
    if goal.revision != 0 {
        flags |= GOAL_BIT_REVISION;
    }
    if goal.wake_at != 0 {
        flags |= GOAL_BIT_WAKE_AT;
    }

    let mut out = Vec::with_capacity(128);
    push_wire_u32(&mut out, MAGIC_GOAL)?;
    push_wire_u32(&mut out, flags)?;
    if !goal.text.is_empty() {
        push_str_u16_wire(&mut out, goal.text.as_ref())?;
    }
    if goal.updated_at != 0 {
        push_wire_i64(&mut out, goal.updated_at)?;
    }
    if !goal.id.is_empty() {
        push_str_u16_wire(&mut out, goal.id.as_ref())?;
    }
    if !goal.chat_id.is_empty() {
        push_str_u16_wire(&mut out, goal.chat_id.as_ref())?;
    }
    if !goal.progress.is_empty() {
        push_str_u16_wire(&mut out, goal.progress.as_ref())?;
    }
    if !goal.detail.is_empty() {
        push_str_u16_wire(&mut out, goal.detail.as_ref())?;
    }
    if goal.revision != 0 {
        push_wire_i32(&mut out, goal.revision)?;
    }
    if goal.wake_at != 0 {
        push_wire_i64(&mut out, goal.wake_at)?;
    }
    Ok(out)
}

fn read_goal_file(path: &Path) -> Result<Vec<u8>, i32> {
    let bytes = match read_bounded_file(path, MAX_STORE_FILE_BYTES) {
        ReadBounded::Missing => return Err(STATUS_MISSING),
        ReadBounded::Fallback => return Err(STATUS_FALLBACK),
        ReadBounded::Bytes(b) => b,
    };
    decode_goal_bytes(&bytes)
}

// ─── 4. ScheduleStore (`List<Schedule>`) Decode ─────────────────────────────

struct ScheduleWire<'de> {
    id: Cow<'de, str>,
    title: Cow<'de, str>,
    prompt: Cow<'de, str>,
    kind: Cow<'de, str>,
    at_millis: i64,
    every_seconds: i64,
    time_of_day: Cow<'de, str>,
    next_at: i64,
    enabled: bool,
    missed_at: i64,
}

struct ScheduleSeed;

impl<'de> DeserializeSeed<'de> for ScheduleSeed {
    type Value = ScheduleWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ScheduleSeed {
    type Value = ScheduleWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("Schedule object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u16;
        let mut id: Option<Cow<'de, str>> = None;
        let mut title: Option<Cow<'de, str>> = None;
        let mut prompt: Option<Cow<'de, str>> = None;
        let mut kind: Option<Cow<'de, str>> = None;
        let mut at_millis = 0i64;
        let mut every_seconds = 0i64;
        let mut time_of_day: Cow<'de, str> = Cow::Borrowed("");
        let mut next_at = 0i64;
        let mut enabled = true;
        let mut missed_at = 0i64;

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
                "title" => {
                    mark!(1);
                    title = Some(map.next_value_seed(CowStrSeed)?);
                }
                "prompt" => {
                    mark!(2);
                    prompt = Some(map.next_value_seed(CowStrSeed)?);
                }
                "kind" => {
                    mark!(3);
                    kind = Some(map.next_value_seed(CowStrSeed)?);
                }
                "atMillis" => {
                    mark!(4);
                    at_millis = map.next_value_seed(StrictI64Seed)?;
                }
                "everySeconds" => {
                    mark!(5);
                    every_seconds = map.next_value_seed(StrictI64Seed)?;
                }
                "timeOfDay" => {
                    mark!(6);
                    time_of_day = map.next_value_seed(CowStrSeed)?;
                }
                "nextAt" => {
                    mark!(7);
                    next_at = map.next_value_seed(StrictI64Seed)?;
                }
                "enabled" => {
                    mark!(8);
                    enabled = map.next_value_seed(StrictBoolSeed)?;
                }
                "missedAt" => {
                    mark!(9);
                    missed_at = map.next_value_seed(StrictI64Seed)?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }

        let (Some(id), Some(title), Some(prompt), Some(kind)) = (id, title, prompt, kind) else {
            return Err(de::Error::custom("missing required Schedule field"));
        };
        Ok(ScheduleWire {
            id,
            title,
            prompt,
            kind,
            at_millis,
            every_seconds,
            time_of_day,
            next_at,
            enabled,
            missed_at,
        })
    }
}

struct ScheduleListSeed;

impl<'de> DeserializeSeed<'de> for ScheduleListSeed {
    type Value = Vec<ScheduleWire<'de>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for ScheduleListSeed {
    type Value = Vec<ScheduleWire<'de>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("Schedule array")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        let mut items = Vec::with_capacity(seq.size_hint().unwrap_or(0).min(16));
        while let Some(item) = seq.next_element_seed(ScheduleSeed)? {
            if items.len() >= MAX_COLLECTION_ITEMS {
                return Err(de::Error::custom("schedule list exceeds limit"));
            }
            items.push(item);
        }
        Ok(items)
    }
}

fn decode_schedules_bytes(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    if bytes.len() > MAX_STORE_FILE_BYTES || contains_surrogate_escape(bytes) {
        return Err(STATUS_FALLBACK);
    }
    let text = std::str::from_utf8(bytes).map_err(|_| STATUS_FALLBACK)?;
    let mut de = serde_json::Deserializer::from_str(text);
    let items = ScheduleListSeed
        .deserialize(&mut de)
        .map_err(|_| STATUS_FALLBACK)?;
    de.end().map_err(|_| STATUS_FALLBACK)?;

    let mut out = Vec::with_capacity(8 + items.len().saturating_mul(128));
    push_wire_u32(&mut out, MAGIC_SCHEDULES)?;
    push_wire_u32(&mut out, items.len() as u32)?;
    for s in &items {
        let kind_code = match s.kind.as_ref() {
            "at" => SCH_KIND_AT,
            "every_seconds" => SCH_KIND_EVERY,
            "daily" => SCH_KIND_DAILY,
            _ => SCH_KIND_CUSTOM,
        };
        let mut flags = u32::from(kind_code) << SCH_KIND_SHIFT;
        if s.at_millis != 0 {
            flags |= SCH_BIT_AT_MILLIS;
        }
        if s.every_seconds != 0 {
            flags |= SCH_BIT_EVERY_SECONDS;
        }
        if !s.time_of_day.is_empty() {
            flags |= SCH_BIT_TIME_OF_DAY;
        }
        if s.next_at != 0 {
            flags |= SCH_BIT_NEXT_AT;
        }
        if !s.enabled {
            flags |= SCH_BIT_DISABLED;
        }
        if s.missed_at != 0 {
            flags |= SCH_BIT_MISSED_AT;
        }

        push_wire_u32(&mut out, flags)?;
        push_str_u16_wire(&mut out, s.id.as_ref())?;
        push_str_u16_wire(&mut out, s.title.as_ref())?;
        push_str_u16_wire(&mut out, s.prompt.as_ref())?;
        if kind_code == SCH_KIND_CUSTOM {
            push_str_u16_wire(&mut out, s.kind.as_ref())?;
        }
        if s.at_millis != 0 {
            push_wire_i64(&mut out, s.at_millis)?;
        }
        if s.every_seconds != 0 {
            push_wire_i64(&mut out, s.every_seconds)?;
        }
        if !s.time_of_day.is_empty() {
            push_str_u16_wire(&mut out, s.time_of_day.as_ref())?;
        }
        if s.next_at != 0 {
            push_wire_i64(&mut out, s.next_at)?;
        }
        if s.missed_at != 0 {
            push_wire_i64(&mut out, s.missed_at)?;
        }
    }
    Ok(out)
}

fn read_schedules_file(path: &Path) -> Result<Vec<u8>, i32> {
    let bytes = match read_bounded_file(path, MAX_STORE_FILE_BYTES) {
        ReadBounded::Missing => return Err(STATUS_MISSING),
        ReadBounded::Fallback => return Err(STATUS_FALLBACK),
        ReadBounded::Bytes(b) => b,
    };
    decode_schedules_bytes(&bytes)
}

// ─── Direct Zero-DOM JSON Encoding ──────────────────────────────────────────

const INDENT_SPACES: [u8; 32] = [b' '; 32];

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

fn push_indent(out: &mut Vec<u8>, depth: usize) -> Result<(), i32> {
    let mut remaining = depth.saturating_mul(4);
    while remaining > 0 {
        let chunk = remaining.min(INDENT_SPACES.len());
        push_raw(out, &INDENT_SPACES[..chunk])?;
        remaining -= chunk;
    }
    Ok(())
}

#[inline]
fn push_item_prefix(out: &mut Vec<u8>, pretty: bool, depth: usize, first: bool) -> Result<(), i32> {
    if pretty {
        push_raw(out, if first { b"\n" } else { b",\n" })?;
        push_indent(out, depth)
    } else if !first {
        push_raw(out, b",")
    } else {
        Ok(())
    }
}

#[inline]
fn push_colon(out: &mut Vec<u8>, pretty: bool) -> Result<(), i32> {
    push_raw(out, if pretty { b": " } else { b":" })
}

#[inline]
fn push_close(
    out: &mut Vec<u8>,
    pretty: bool,
    depth: usize,
    non_empty: bool,
    closer: &[u8],
) -> Result<(), i32> {
    if pretty && non_empty {
        push_raw(out, b"\n")?;
        push_indent(out, depth)?;
    }
    push_raw(out, closer)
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

fn push_bool(out: &mut Vec<u8>, value: bool) -> Result<(), i32> {
    push_raw(out, if value { b"true" } else { b"false" })
}

/// Encode a UTF-16 string as a JSON string literal. Returns `Err(STATUS_FALLBACK)` if any
/// unpaired surrogate is encountered so Kotlin handles platform-exact encoding.
fn push_json_quoted_u16_strict(out: &mut Vec<u8>, units: &[u16]) -> Result<(), i32> {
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
                    return Err(STATUS_FALLBACK);
                }
            } else if (0xdc00..=0xdfff).contains(&unit) {
                return Err(STATUS_FALLBACK);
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

/// Validates RFC 8259 JSON number grammar on UTF-16 code units (for pre-formatted finite floats).
fn is_valid_json_number_u16(units: &[u16]) -> bool {
    if units.is_empty() || units.len() > 64 {
        return false;
    }
    let mut i = 0usize;
    if units[i] == b'-' as u16 {
        i += 1;
        if i >= units.len() {
            return false;
        }
    }
    if units[i] == b'0' as u16 {
        i += 1;
    } else if (b'1' as u16..=b'9' as u16).contains(&units[i]) {
        i += 1;
        while i < units.len() && (b'0' as u16..=b'9' as u16).contains(&units[i]) {
            i += 1;
        }
    } else {
        return false;
    }
    if i < units.len() && units[i] == b'.' as u16 {
        i += 1;
        let start = i;
        while i < units.len() && (b'0' as u16..=b'9' as u16).contains(&units[i]) {
            i += 1;
        }
        if i == start {
            return false;
        }
    }
    if i < units.len() && (units[i] == b'e' as u16 || units[i] == b'E' as u16) {
        i += 1;
        if i < units.len() && (units[i] == b'+' as u16 || units[i] == b'-' as u16) {
            i += 1;
        }
        let start = i;
        while i < units.len() && (b'0' as u16..=b'9' as u16).contains(&units[i]) {
            i += 1;
        }
        if i == start {
            return false;
        }
    }
    i == units.len()
}

fn write_req_str<F>(out: &mut Vec<u8>, idx: usize, visit: &mut F) -> Result<(), i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    let mut called = false;
    visit(idx, &mut |opt| {
        called = true;
        let units = opt.ok_or(STATUS_REQUEST_ERROR)?;
        push_json_quoted_u16_strict(out, units)
    })?;
    if !called {
        return Err(STATUS_REQUEST_ERROR);
    }
    Ok(())
}

fn write_opt_str_field<F>(
    out: &mut Vec<u8>,
    key_colon: &[u8],
    idx: usize,
    visit: &mut F,
) -> Result<(), i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    let mut called = false;
    visit(idx, &mut |opt| {
        called = true;
        let Some(units) = opt else {
            return Ok(());
        };
        push_raw(out, key_colon)?;
        push_json_quoted_u16_strict(out, units)
    })?;
    if !called {
        return Err(STATUS_REQUEST_ERROR);
    }
    Ok(())
}

// ─── 1. ViewportBookmark Encode (compact, encodeDefaults = false) ───────────

fn encode_viewport<F>(ints: &[i32], string_count: usize, mut visit: F) -> Result<Vec<u8>, i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    if ints.len() != 6 {
        return Err(STATUS_REQUEST_ERROR);
    }
    let flags = ints[0];
    let offset = ints[1];
    let shown_turns = ints[2];
    let total_turns = ints[3];
    let width = ints[4];
    let nearby_count = usize::try_from(ints[5]).map_err(|_| STATUS_REQUEST_ERROR)?;
    if nearby_count > MAX_COLLECTION_ITEMS || string_count != 5 + nearby_count {
        return Err(STATUS_REQUEST_ERROR);
    }

    let follow_latest = (flags & ENC_VP_FOLLOW_LATEST) != 0;
    let top_anchored = (flags & ENC_VP_TOP_ANCHORED) != 0;
    let has_font_scale = (flags & ENC_VP_HAS_FONT_SCALE) != 0;

    let mut out = Vec::with_capacity(128 + nearby_count.saturating_mul(24));
    push_raw(&mut out, b"{\"conversationId\":")?;
    write_req_str(&mut out, 0, &mut visit)?;

    write_opt_str_field(&mut out, b",\"rowKey\":", 1, &mut visit)?;
    write_opt_str_field(&mut out, b",\"messageId\":", 2, &mut visit)?;
    write_opt_str_field(&mut out, b",\"runId\":", 3, &mut visit)?;

    if nearby_count > 0 {
        push_raw(&mut out, b",\"nearbyMessageIds\":[")?;
        for i in 0..nearby_count {
            if i > 0 {
                push_raw(&mut out, b",")?;
            }
            write_req_str(&mut out, 5 + i, &mut visit)?;
        }
        push_raw(&mut out, b"]")?;
    }
    if offset != 0 {
        push_raw(&mut out, b",\"offset\":")?;
        push_i64(&mut out, i64::from(offset))?;
    }
    if !follow_latest {
        push_raw(&mut out, b",\"followLatest\":false")?;
    }
    if shown_turns != 12 {
        push_raw(&mut out, b",\"shownTurns\":")?;
        push_i64(&mut out, i64::from(shown_turns))?;
    }
    if total_turns != 0 {
        push_raw(&mut out, b",\"totalTurns\":")?;
        push_i64(&mut out, i64::from(total_turns))?;
    }
    if width != 0 {
        push_raw(&mut out, b",\"width\":")?;
        push_i64(&mut out, i64::from(width))?;
    }
    if has_font_scale {
        let mut called = false;
        visit(4, &mut |opt| {
            called = true;
            let units = opt.ok_or(STATUS_REQUEST_ERROR)?;
            if !is_valid_json_number_u16(units) {
                return Err(STATUS_FALLBACK);
            }
            push_raw(&mut out, b",\"fontScale\":")?;
            if out
                .len()
                .checked_add(units.len())
                .is_none_or(|n| n > MAX_ENCODE_OUTPUT_BYTES)
            {
                return Err(STATUS_FALLBACK);
            }
            out.reserve(units.len());
            out.extend(units.iter().map(|&u| u as u8));
            Ok(())
        })?;
        if !called {
            return Err(STATUS_REQUEST_ERROR);
        }
    }
    if top_anchored {
        push_raw(&mut out, b",\"topAnchored\":true")?;
    }
    push_raw(&mut out, b"}")?;
    Ok(out)
}

// ─── 2. TodoStore Encode (encodeDefaults = true, prettyPrint = true) ────────

fn encode_todos<F>(
    count: usize,
    string_count: usize,
    pretty: bool,
    mut visit: F,
) -> Result<Vec<u8>, i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    if count > MAX_COLLECTION_ITEMS || count.checked_mul(3) != Some(string_count) {
        return Err(STATUS_REQUEST_ERROR);
    }
    if count == 0 {
        return Ok(b"[]".to_vec());
    }
    let mut out = Vec::with_capacity(count.saturating_mul(96).clamp(64, 256 * 1024));
    push_raw(&mut out, b"[")?;
    for i in 0..count {
        let base = i * 3;
        push_item_prefix(&mut out, pretty, 1, i == 0)?;
        push_raw(&mut out, b"{")?;

        push_item_prefix(&mut out, pretty, 2, true)?;
        push_raw(&mut out, b"\"id\"")?;
        push_colon(&mut out, pretty)?;
        write_req_str(&mut out, base, &mut visit)?;

        push_item_prefix(&mut out, pretty, 2, false)?;
        push_raw(&mut out, b"\"subject\"")?;
        push_colon(&mut out, pretty)?;
        write_req_str(&mut out, base + 1, &mut visit)?;

        push_item_prefix(&mut out, pretty, 2, false)?;
        push_raw(&mut out, b"\"status\"")?;
        push_colon(&mut out, pretty)?;
        write_req_str(&mut out, base + 2, &mut visit)?;

        push_close(&mut out, pretty, 1, true, b"}")?;
    }
    push_close(&mut out, pretty, 0, true, b"]")?;
    Ok(out)
}

// ─── 3. GoalStore Encode (encodeDefaults = true, prettyPrint = true) ────────

fn encode_goal<F>(
    ints: &[i32],
    longs: &[i64],
    string_count: usize,
    pretty: bool,
    mut visit: F,
) -> Result<Vec<u8>, i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    if ints.len() != 2 || longs.len() != 2 || string_count != 5 {
        return Err(STATUS_REQUEST_ERROR);
    }
    let status_idx = usize::try_from(ints[0]).map_err(|_| STATUS_REQUEST_ERROR)?;
    let status_json = *GOAL_STATUS_JSON
        .get(status_idx)
        .ok_or(STATUS_REQUEST_ERROR)?;
    let revision = ints[1];
    let updated_at = longs[0];
    let wake_at = longs[1];

    let mut out = Vec::with_capacity(256);
    push_raw(&mut out, b"{")?;

    push_item_prefix(&mut out, pretty, 1, true)?;
    push_raw(&mut out, b"\"text\"")?;
    push_colon(&mut out, pretty)?;
    write_req_str(&mut out, 0, &mut visit)?;

    push_item_prefix(&mut out, pretty, 1, false)?;
    push_raw(&mut out, b"\"updatedAt\"")?;
    push_colon(&mut out, pretty)?;
    push_i64(&mut out, updated_at)?;

    push_item_prefix(&mut out, pretty, 1, false)?;
    push_raw(&mut out, b"\"id\"")?;
    push_colon(&mut out, pretty)?;
    write_req_str(&mut out, 1, &mut visit)?;

    push_item_prefix(&mut out, pretty, 1, false)?;
    push_raw(&mut out, b"\"chatId\"")?;
    push_colon(&mut out, pretty)?;
    write_req_str(&mut out, 2, &mut visit)?;

    push_item_prefix(&mut out, pretty, 1, false)?;
    push_raw(&mut out, b"\"status\"")?;
    push_colon(&mut out, pretty)?;
    push_raw(&mut out, status_json)?;

    push_item_prefix(&mut out, pretty, 1, false)?;
    push_raw(&mut out, b"\"progress\"")?;
    push_colon(&mut out, pretty)?;
    write_req_str(&mut out, 3, &mut visit)?;

    push_item_prefix(&mut out, pretty, 1, false)?;
    push_raw(&mut out, b"\"detail\"")?;
    push_colon(&mut out, pretty)?;
    write_req_str(&mut out, 4, &mut visit)?;

    push_item_prefix(&mut out, pretty, 1, false)?;
    push_raw(&mut out, b"\"revision\"")?;
    push_colon(&mut out, pretty)?;
    push_i64(&mut out, i64::from(revision))?;

    push_item_prefix(&mut out, pretty, 1, false)?;
    push_raw(&mut out, b"\"wakeAt\"")?;
    push_colon(&mut out, pretty)?;
    push_i64(&mut out, wake_at)?;

    push_close(&mut out, pretty, 0, true, b"}")?;
    Ok(out)
}

// ─── 4. ScheduleStore Encode (encodeDefaults = true, prettyPrint = true) ────

fn encode_schedules<F>(
    enabled_flags: &[i32],
    longs: &[i64],
    string_count: usize,
    pretty: bool,
    mut visit: F,
) -> Result<Vec<u8>, i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    let count = enabled_flags.len();
    if count > MAX_COLLECTION_ITEMS
        || count.checked_mul(4) != Some(longs.len())
        || count.checked_mul(5) != Some(string_count)
    {
        return Err(STATUS_REQUEST_ERROR);
    }
    if count == 0 {
        return Ok(b"[]".to_vec());
    }

    let mut out = Vec::with_capacity(count.saturating_mul(256).clamp(128, 512 * 1024));
    push_raw(&mut out, b"[")?;
    for i in 0..count {
        let sbase = i * 5;
        let lbase = i * 4;
        let enabled = enabled_flags[i] != 0;

        push_item_prefix(&mut out, pretty, 1, i == 0)?;
        push_raw(&mut out, b"{")?;

        push_item_prefix(&mut out, pretty, 2, true)?;
        push_raw(&mut out, b"\"id\"")?;
        push_colon(&mut out, pretty)?;
        write_req_str(&mut out, sbase, &mut visit)?;

        push_item_prefix(&mut out, pretty, 2, false)?;
        push_raw(&mut out, b"\"title\"")?;
        push_colon(&mut out, pretty)?;
        write_req_str(&mut out, sbase + 1, &mut visit)?;

        push_item_prefix(&mut out, pretty, 2, false)?;
        push_raw(&mut out, b"\"prompt\"")?;
        push_colon(&mut out, pretty)?;
        write_req_str(&mut out, sbase + 2, &mut visit)?;

        push_item_prefix(&mut out, pretty, 2, false)?;
        push_raw(&mut out, b"\"kind\"")?;
        push_colon(&mut out, pretty)?;
        write_req_str(&mut out, sbase + 3, &mut visit)?;

        push_item_prefix(&mut out, pretty, 2, false)?;
        push_raw(&mut out, b"\"atMillis\"")?;
        push_colon(&mut out, pretty)?;
        push_i64(&mut out, longs[lbase])?;

        push_item_prefix(&mut out, pretty, 2, false)?;
        push_raw(&mut out, b"\"everySeconds\"")?;
        push_colon(&mut out, pretty)?;
        push_i64(&mut out, longs[lbase + 1])?;

        push_item_prefix(&mut out, pretty, 2, false)?;
        push_raw(&mut out, b"\"timeOfDay\"")?;
        push_colon(&mut out, pretty)?;
        write_req_str(&mut out, sbase + 4, &mut visit)?;

        push_item_prefix(&mut out, pretty, 2, false)?;
        push_raw(&mut out, b"\"nextAt\"")?;
        push_colon(&mut out, pretty)?;
        push_i64(&mut out, longs[lbase + 2])?;

        push_item_prefix(&mut out, pretty, 2, false)?;
        push_raw(&mut out, b"\"enabled\"")?;
        push_colon(&mut out, pretty)?;
        push_bool(&mut out, enabled)?;

        push_item_prefix(&mut out, pretty, 2, false)?;
        push_raw(&mut out, b"\"missedAt\"")?;
        push_colon(&mut out, pretty)?;
        push_i64(&mut out, longs[lbase + 3])?;

        push_close(&mut out, pretty, 1, true, b"}")?;
    }
    push_close(&mut out, pretty, 0, true, b"]")?;
    Ok(out)
}

// ─── FFI Plumbing & Entry Points ────────────────────────────────────────────

fn write_search_buffer(bytes: Vec<u8>, output: *mut SearchBuffer) {
    let owned = bytes.into_boxed_slice();
    let len = owned.len();
    let data = Box::into_raw(owned) as *mut u8;
    // SAFETY: caller validated non-null aligned writable output pointer.
    unsafe {
        output.write(SearchBuffer { data, len });
    }
}

fn reset_output(output: *mut SearchBuffer) -> Result<(), i32> {
    if output.is_null() {
        return Err(STATUS_REQUEST_ERROR);
    }
    // SAFETY: caller owns aligned writable output storage for this call.
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        });
    }
    Ok(())
}

struct CallbackState<'a> {
    func: &'a mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>,
    err: Option<i32>,
}

unsafe extern "C" fn string_trampoline(
    ctx: *mut c_void,
    ptr: *const u16,
    len: usize,
    is_null: bool,
) -> i32 {
    // SAFETY: ctx points to live CallbackState on caller's stack for this synchronous visit.
    let state = unsafe { &mut *(ctx as *mut CallbackState<'_>) };
    let slice = if is_null {
        None
    } else if len == 0 {
        Some(&[][..])
    } else if ptr.is_null() {
        state.err = Some(STATUS_REQUEST_ERROR);
        return STATUS_REQUEST_ERROR;
    } else {
        // SAFETY: visitor promises `len` readable UTF-16 code units during callback.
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

fn invoke_visit_string(
    visit_string: Option<VisitStringFn>,
    visit_ctx: *mut c_void,
    idx: usize,
    cb: &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>,
) -> Result<(), i32> {
    let Some(visit) = visit_string else {
        return Err(STATUS_REQUEST_ERROR);
    };
    let mut state = CallbackState {
        func: cb,
        err: None,
    };
    // SAFETY: visit_string synchronously calls string_trampoline with our stack state.
    let status = unsafe {
        visit(
            visit_ctx,
            idx,
            string_trampoline,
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
}

fn run_file_ffi<F>(
    path: *const u8,
    path_len: usize,
    output: *mut SearchBuffer,
    f: F,
) -> i32
where
    F: FnOnce(&Path) -> Result<Vec<u8>, i32>,
{
    if let Err(code) = reset_output(output) {
        return code;
    }
    if path.is_null() || path_len == 0 || path_len > MAX_PATH_BYTES {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: caller owns readable path bytes for this synchronous call.
        let path_bytes = unsafe { slice::from_raw_parts(path, path_len) };
        let path_str = std::str::from_utf8(path_bytes).map_err(|_| STATUS_FALLBACK)?;
        if path_str.contains('\0') {
            return Err(STATUS_REQUEST_ERROR);
        }
        let wire = f(Path::new(path_str))?;
        write_search_buffer(wire, output);
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

fn run_bytes_ffi<F>(
    bytes: *const u8,
    bytes_len: usize,
    output: *mut SearchBuffer,
    f: F,
) -> i32
where
    F: FnOnce(&[u8]) -> Result<Vec<u8>, i32>,
{
    if let Err(code) = reset_output(output) {
        return code;
    }
    if bytes_len != 0 && bytes.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let slice = if bytes_len == 0 {
            &[]
        } else {
            // SAFETY: caller owns readable bytes for this synchronous call.
            unsafe { slice::from_raw_parts(bytes, bytes_len) }
        };
        let wire = f(slice)?;
        write_search_buffer(wire, output);
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

/// Decode one `ViewportBookmark` JSON byte slice into binary wire format (`MAGIC_VIEWPORT`).
///
/// # Safety
/// `bytes` (`bytes_len` readable bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_viewport_decode(
    bytes: *const u8,
    bytes_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_bytes_ffi(bytes, bytes_len, output, decode_viewport_bytes)
}

/// Batch-decode UTF-16 `ViewportBookmark` JSON strings in one native call (`MAGIC_VIEWPORT_BATCH`).
///
/// # Safety
/// `visit_string` must synchronously invoke its consumer with readable UTF-16 slices for each
/// index `0..count`; `output` must be aligned and writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_viewport_decode_batch_u16(
    count: usize,
    visit_string: Option<VisitStringFn>,
    visit_ctx: *mut c_void,
    output: *mut SearchBuffer,
) -> i32 {
    if let Err(code) = reset_output(output) {
        return code;
    }
    if count != 0 && visit_string.is_none() {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let wire = decode_viewport_batch_u16(count, |idx, cb| {
            invoke_visit_string(visit_string, visit_ctx, idx, cb)
        })?;
        write_search_buffer(wire, output);
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

/// Encode `ViewportBookmark` directly to compact UTF-8 JSON bytes (`encodeDefaults = false`).
///
/// # Safety
/// `ints` (6 elements) and `output` must remain valid for this synchronous call; `visit_string`
/// must invoke its consumer synchronously for indices `0..string_count`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_viewport_encode(
    ints: *const i32,
    ints_len: usize,
    string_count: usize,
    visit_string: Option<VisitStringFn>,
    visit_ctx: *mut c_void,
    output: *mut SearchBuffer,
) -> i32 {
    if let Err(code) = reset_output(output) {
        return code;
    }
    if ints.is_null() || ints_len != 6 || string_count < 5 || visit_string.is_none() {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: caller owns 6 readable i32s for this synchronous call.
        let ints_slice = unsafe { slice::from_raw_parts(ints, ints_len) };
        let bytes = encode_viewport(ints_slice, string_count, |idx, cb| {
            invoke_visit_string(visit_string, visit_ctx, idx, cb)
        })?;
        write_search_buffer(bytes, output);
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

/// Read `todos.json` from disk and decode directly into binary wire format (`MAGIC_TODOS`).
///
/// # Safety
/// `path` (`path_len` UTF-8 bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_todos_read_file(
    path: *const u8,
    path_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_file_ffi(path, path_len, output, read_todos_file)
}

/// Decode `todos.json` bytes directly into binary wire format (`MAGIC_TODOS`).
///
/// # Safety
/// `bytes` (`bytes_len` readable bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_todos_decode(
    bytes: *const u8,
    bytes_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_bytes_ffi(bytes, bytes_len, output, decode_todos_bytes)
}

/// Encode `List<TodoItem>` directly to UTF-8 JSON bytes (`encodeDefaults = true`).
///
/// # Safety
/// `output` must remain valid for this synchronous call; when `count > 0`, `visit_string` must
/// invoke its consumer synchronously for indices `0..(count * 3)`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_todos_encode(
    count: usize,
    string_count: usize,
    pretty: bool,
    visit_string: Option<VisitStringFn>,
    visit_ctx: *mut c_void,
    output: *mut SearchBuffer,
) -> i32 {
    if let Err(code) = reset_output(output) {
        return code;
    }
    if count != 0 && visit_string.is_none() {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let bytes = encode_todos(count, string_count, pretty, |idx, cb| {
            invoke_visit_string(visit_string, visit_ctx, idx, cb)
        })?;
        write_search_buffer(bytes, output);
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

/// Read `goal.json` from disk and decode directly into binary wire format (`MAGIC_GOAL`).
///
/// # Safety
/// `path` (`path_len` UTF-8 bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_goal_read_file(
    path: *const u8,
    path_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_file_ffi(path, path_len, output, read_goal_file)
}

/// Decode `goal.json` bytes directly into binary wire format (`MAGIC_GOAL`).
///
/// # Safety
/// `bytes` (`bytes_len` readable bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_goal_decode(
    bytes: *const u8,
    bytes_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_bytes_ffi(bytes, bytes_len, output, decode_goal_bytes)
}

/// Encode `Goal` directly to UTF-8 JSON bytes (`encodeDefaults = true`).
///
/// # Safety
/// `ints` (2), `longs` (2), and `output` must remain valid for this synchronous call;
/// `visit_string` must invoke its consumer synchronously for indices `0..5`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_goal_encode(
    ints: *const i32,
    ints_len: usize,
    longs: *const i64,
    longs_len: usize,
    string_count: usize,
    pretty: bool,
    visit_string: Option<VisitStringFn>,
    visit_ctx: *mut c_void,
    output: *mut SearchBuffer,
) -> i32 {
    if let Err(code) = reset_output(output) {
        return code;
    }
    if ints.is_null()
        || ints_len != 2
        || longs.is_null()
        || longs_len != 2
        || string_count != 5
        || visit_string.is_none()
    {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: caller owns readable primitive arrays for this synchronous call.
        let ints_slice = unsafe { slice::from_raw_parts(ints, ints_len) };
        let longs_slice = unsafe { slice::from_raw_parts(longs, longs_len) };
        let bytes = encode_goal(ints_slice, longs_slice, string_count, pretty, |idx, cb| {
            invoke_visit_string(visit_string, visit_ctx, idx, cb)
        })?;
        write_search_buffer(bytes, output);
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

/// Read `schedules.json` from disk and decode directly into binary wire format (`MAGIC_SCHEDULES`).
///
/// # Safety
/// `path` (`path_len` UTF-8 bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_schedules_read_file(
    path: *const u8,
    path_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_file_ffi(path, path_len, output, read_schedules_file)
}

/// Decode `schedules.json` bytes directly into binary wire format (`MAGIC_SCHEDULES`).
///
/// # Safety
/// `bytes` (`bytes_len` readable bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_schedules_decode(
    bytes: *const u8,
    bytes_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_bytes_ffi(bytes, bytes_len, output, decode_schedules_bytes)
}

/// Encode `List<Schedule>` directly to UTF-8 JSON bytes (`encodeDefaults = true`).
///
/// # Safety
/// `enabled_flags`, `longs`, and `output` must remain valid for this synchronous call; when
/// `enabled_len > 0`, `visit_string` must invoke its consumer synchronously for `0..string_count`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_schedules_encode(
    enabled_flags: *const i32,
    enabled_len: usize,
    longs: *const i64,
    longs_len: usize,
    string_count: usize,
    pretty: bool,
    visit_string: Option<VisitStringFn>,
    visit_ctx: *mut c_void,
    output: *mut SearchBuffer,
) -> i32 {
    if let Err(code) = reset_output(output) {
        return code;
    }
    if (enabled_len != 0 && enabled_flags.is_null())
        || (longs_len != 0 && longs.is_null())
        || (string_count != 0 && visit_string.is_none())
    {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let enabled_slice = if enabled_len == 0 {
            &[]
        } else {
            // SAFETY: non-null when enabled_len > 0.
            unsafe { slice::from_raw_parts(enabled_flags, enabled_len) }
        };
        let longs_slice = if longs_len == 0 {
            &[]
        } else {
            // SAFETY: non-null when longs_len > 0.
            unsafe { slice::from_raw_parts(longs, longs_len) }
        };
        let bytes = encode_schedules(
            enabled_slice,
            longs_slice,
            string_count,
            pretty,
            |idx, cb| invoke_visit_string(visit_string, visit_ctx, idx, cb),
        )?;
        write_search_buffer(bytes, output);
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

    fn temp_test_dir(tag: &str) -> std::path::PathBuf {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!(
            "sx-app-stores-{tag}-{}-{nonce}",
            std::process::id()
        ));
        std::fs::create_dir_all(&dir).expect("create temp dir");
        dir
    }

    fn u16s(s: &str) -> Option<Vec<u16>> {
        Some(s.encode_utf16().collect())
    }

    struct WireReader<'a> {
        buf: &'a [u8],
        pos: usize,
    }

    impl<'a> WireReader<'a> {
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
            self.u32() as i32
        }
        fn i64(&mut self) -> i64 {
            let v = i64::from_le_bytes(self.buf[self.pos..self.pos + 8].try_into().unwrap());
            self.pos += 8;
            v
        }
        fn str16(&mut self) -> String {
            let units = self.u32() as usize;
            let mut raw = Vec::with_capacity(units);
            for _ in 0..units {
                raw.push(u16::from_le_bytes(
                    self.buf[self.pos..self.pos + 2].try_into().unwrap(),
                ));
                self.pos += 2;
            }
            String::from_utf16(&raw).unwrap()
        }
    }

    #[derive(Debug, PartialEq)]
    struct DecodedViewport {
        conversation_id: String,
        row_key: Option<String>,
        message_id: Option<String>,
        run_id: Option<String>,
        nearby: Vec<String>,
        offset: i32,
        follow_latest: bool,
        shown_turns: i32,
        total_turns: i32,
        width: i32,
        font_scale_bits: u32,
        top_anchored: bool,
    }

    fn read_viewport(r: &mut WireReader<'_>) -> DecodedViewport {
        let flags = r.u32();
        let conversation_id = r.str16();
        let row_key = (flags & VP_BIT_ROW_KEY != 0).then(|| r.str16());
        let message_id = (flags & VP_BIT_MESSAGE_ID != 0).then(|| r.str16());
        let run_id = (flags & VP_BIT_RUN_ID != 0).then(|| r.str16());
        let nearby = if flags & VP_BIT_NEARBY != 0 {
            let n = r.u32() as usize;
            (0..n).map(|_| r.str16()).collect()
        } else {
            Vec::new()
        };
        let offset = if flags & VP_BIT_OFFSET != 0 { r.i32() } else { 0 };
        let follow_latest = (flags & VP_BIT_FOLLOW_LATEST_FALSE) == 0;
        let shown_turns = if flags & VP_BIT_SHOWN_TURNS != 0 {
            r.i32()
        } else {
            12
        };
        let total_turns = if flags & VP_BIT_TOTAL_TURNS != 0 {
            r.i32()
        } else {
            0
        };
        let width = if flags & VP_BIT_WIDTH != 0 { r.i32() } else { 0 };
        let font_scale_bits = if flags & VP_BIT_FONT_SCALE != 0 {
            r.u32()
        } else {
            1.0f32.to_bits()
        };
        let top_anchored = (flags & VP_BIT_TOP_ANCHORED_TRUE) != 0;
        DecodedViewport {
            conversation_id,
            row_key,
            message_id,
            run_id,
            nearby,
            offset,
            follow_latest,
            shown_turns,
            total_turns,
            width,
            font_scale_bits,
            top_anchored,
        }
    }

    fn deep_unknown_object(depth: usize) -> String {
        let mut s = String::new();
        for _ in 0..depth {
            s.push_str("{\"a\":");
        }
        s.push('1');
        for _ in 0..depth {
            s.push('}');
        }
        s
    }

    #[test]
    fn viewport_roundtrip_defaults_nulls_escapes_and_batch() {
        // 1. Minimal defaults (encodeDefaults = false omits all defaults)
        let min_strings: Vec<Option<Vec<u16>>> = vec![u16s("c1"), None, None, None, None];
        let min_ints = [ENC_VP_FOLLOW_LATEST, 0, 12, 0, 0, 0];
        let min_json = encode_viewport(&min_ints, min_strings.len(), |idx, cb| {
            cb(min_strings[idx].as_deref())
        })
        .unwrap();
        assert_eq!(std::str::from_utf8(&min_json).unwrap(), r#"{"conversationId":"c1"}"#);

        let wire = decode_viewport_bytes(&min_json).unwrap();
        let mut r = WireReader::new(&wire);
        assert_eq!(r.u32(), MAGIC_VIEWPORT);
        let decoded = read_viewport(&mut r);
        assert_eq!(r.pos, wire.len());
        assert_eq!(
            decoded,
            DecodedViewport {
                conversation_id: "c1".into(),
                row_key: None,
                message_id: None,
                run_id: None,
                nearby: vec![],
                offset: 0,
                follow_latest: true,
                shown_turns: 12,
                total_turns: 0,
                width: 0,
                font_scale_bits: 1.0f32.to_bits(),
                top_anchored: false,
            }
        );

        // 2. All non-default fields with CJK, emoji, escapes, negative offset, non-1 fontScale
        let full_strings: Vec<Option<Vec<u16>>> = vec![
            u16s("chat-中文🚀"),
            u16s("row\"\\\n\t\x07"),
            u16s("msg-1"),
            u16s("run-2"),
            u16s("1.25"),
            u16s("m0"),
            u16s("m1-你好"),
        ];
        let full_ints = [
            ENC_VP_TOP_ANCHORED | ENC_VP_HAS_FONT_SCALE, // followLatest=false, topAnchored=true
            -48,
            24,
            100,
            1080,
            2,
        ];
        let full_json = encode_viewport(&full_ints, full_strings.len(), |idx, cb| {
            cb(full_strings[idx].as_deref())
        })
        .unwrap();
        assert_eq!(
            std::str::from_utf8(&full_json).unwrap(),
            concat!(
                r#"{"conversationId":"chat-中文🚀","rowKey":"row\"\\\n\t\u0007","#,
                r#""messageId":"msg-1","runId":"run-2","nearbyMessageIds":["m0","m1-你好"],"#,
                r#""offset":-48,"followLatest":false,"shownTurns":24,"totalTurns":100,"#,
                r#""width":1080,"fontScale":1.25,"topAnchored":true}"#,
            )
        );

        let wire = decode_viewport_bytes(&full_json).unwrap();
        let mut r = WireReader::new(&wire);
        assert_eq!(r.u32(), MAGIC_VIEWPORT);
        let decoded = read_viewport(&mut r);
        assert_eq!(r.pos, wire.len());
        assert_eq!(decoded.conversation_id, "chat-中文🚀");
        assert_eq!(decoded.row_key.as_deref(), Some("row\"\\\n\t\x07"));
        assert_eq!(decoded.nearby, vec!["m0", "m1-你好"]);
        assert_eq!(decoded.offset, -48);
        assert!(!decoded.follow_latest);
        assert_eq!(decoded.shown_turns, 24);
        assert_eq!(decoded.total_turns, 100);
        assert_eq!(decoded.width, 1080);
        assert_eq!(decoded.font_scale_bits, 1.25f32.to_bits());
        assert!(decoded.top_anchored);

        // 3. Explicit nulls and unknown keys + negative zero fontScale
        let with_nulls = br#"{"conversationId":"c2","rowKey":null,"messageId":null,"runId":null,"fontScale":-0.0,"unknown":[1,2,{"k":true}]}"#;
        let wire = decode_viewport_bytes(with_nulls).unwrap();
        let mut r = WireReader::new(&wire);
        assert_eq!(r.u32(), MAGIC_VIEWPORT);
        let d = read_viewport(&mut r);
        assert_eq!(r.pos, wire.len());
        assert_eq!(d.row_key, None);
        assert_eq!(d.font_scale_bits, (-0.0f32).to_bits());

        // 4. Batch decode mixes valid, malformed, and lone-surrogate UTF-16 strings
        let mut lone_surrogate: Vec<u16> = r#"{"conversationId":""#.encode_utf16().collect();
        lone_surrogate.push(0xD800);
        lone_surrogate.extend(r#""}"#.encode_utf16());
        let batch_inputs: Vec<Vec<u16>> = vec![
            std::str::from_utf8(&full_json).unwrap().encode_utf16().collect(),
            "{broken".encode_utf16().collect(),
            lone_surrogate,
            std::str::from_utf8(&min_json).unwrap().encode_utf16().collect(),
        ];
        let batch_wire = decode_viewport_batch_u16(batch_inputs.len(), |idx, cb| {
            cb(Some(&batch_inputs[idx]))
        })
        .unwrap();
        let mut r = WireReader::new(&batch_wire);
        assert_eq!(r.u32(), MAGIC_VIEWPORT_BATCH);
        assert_eq!(r.u32(), 4);
        assert_eq!(r.u8(), BATCH_ENTRY_OK);
        assert_eq!(read_viewport(&mut r).conversation_id, "chat-中文🚀");
        assert_eq!(r.u8(), BATCH_ENTRY_FALLBACK);
        assert_eq!(r.u8(), BATCH_ENTRY_FALLBACK);
        assert_eq!(r.u8(), BATCH_ENTRY_OK);
        assert_eq!(read_viewport(&mut r).conversation_id, "c1");
        assert_eq!(r.pos, batch_wire.len());
    }

    #[test]
    fn todos_roundtrip_defaults_custom_status_and_file() {
        // Empty list
        let empty = encode_todos(0, 0, true, |_, _| unreachable!()).unwrap();
        assert_eq!(std::str::from_utf8(&empty).unwrap(), "[]");
        let empty_wire = decode_todos_bytes(&empty).unwrap();
        let mut r = WireReader::new(&empty_wire);
        assert_eq!(r.u32(), MAGIC_TODOS);
        assert_eq!(r.u32(), 0);
        assert_eq!(r.pos, empty_wire.len());

        // Non-empty list with all statuses including custom string + CJK + escapes
        let strings: Vec<Vec<u16>> = vec![
            "t1", "读契约\n\"quoted\"", "completed",
            "t2", "写工具🚀", "in_progress",
            "t3", "待办", "pending",
            "t4", "自定义状态", "blocked_waiting",
        ]
        .into_iter()
        .map(|s| s.encode_utf16().collect())
        .collect();
        let encoded = encode_todos(4, strings.len(), true, |idx, cb| cb(Some(&strings[idx]))).unwrap();
        let json = std::str::from_utf8(&encoded).unwrap();
        assert!(json.starts_with("[\n    {\n        \"id\": \"t1\",\n"));
        assert!(json.ends_with("        \"status\": \"blocked_waiting\"\n    }\n]"));

        let dir = temp_test_dir("todos");
        let file = dir.join("todos.json");
        std::fs::write(&file, &encoded).unwrap();
        let wire = read_todos_file(&file).unwrap();
        let mut r = WireReader::new(&wire);
        assert_eq!(r.u32(), MAGIC_TODOS);
        assert_eq!(r.u32(), 4);
        assert_eq!((r.u8(), r.str16(), r.str16()), (TODO_STATUS_COMPLETED, "t1".into(), "读契约\n\"quoted\"".into()));
        assert_eq!((r.u8(), r.str16(), r.str16()), (TODO_STATUS_IN_PROGRESS, "t2".into(), "写工具🚀".into()));
        assert_eq!((r.u8(), r.str16(), r.str16()), (TODO_STATUS_PENDING, "t3".into(), "待办".into()));
        assert_eq!(
            (r.u8(), r.str16(), r.str16(), r.str16()),
            (TODO_STATUS_CUSTOM, "t4".into(), "自定义状态".into(), "blocked_waiting".into())
        );
        assert_eq!(r.pos, wire.len());

        // Default status when omitted + unknown keys ignored
        let default_status = br#"[{"id":"x","subject":"s","extra":123}]"#;
        let wire = decode_todos_bytes(default_status).unwrap();
        let mut r = WireReader::new(&wire);
        assert_eq!(r.u32(), MAGIC_TODOS);
        assert_eq!(r.u32(), 1);
        assert_eq!(r.u8(), TODO_STATUS_PENDING);
        assert_eq!(r.str16(), "x");
        assert_eq!(r.str16(), "s");
        assert_eq!(r.pos, wire.len());

        // Missing file -> STATUS_MISSING; directory -> STATUS_FALLBACK
        assert_eq!(read_todos_file(&dir.join("absent.json")), Err(STATUS_MISSING));
        assert_eq!(read_todos_file(&dir), Err(STATUS_FALLBACK));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn goal_roundtrip_defaults_all_statuses_and_file() {
        let strings: Vec<Vec<u16>> = vec![
            "完成 Rust 迁移🚀",
            "goal-uuid-1",
            "chat-owner",
            "阶段 1/2\t完成",
            "上次执行已中断",
        ]
        .into_iter()
        .map(|s| s.encode_utf16().collect())
        .collect();
        let ints = [GOAL_STATUS_BLOCKED as i32, 7];
        let longs = [1_772_400_000_000i64, 1_772_400_060_000i64];
        let encoded = encode_goal(&ints, &longs, strings.len(), true, |idx, cb| {
            cb(Some(&strings[idx]))
        })
        .unwrap();
        let expected = concat!(
            "{\n",
            "    \"text\": \"完成 Rust 迁移🚀\",\n",
            "    \"updatedAt\": 1772400000000,\n",
            "    \"id\": \"goal-uuid-1\",\n",
            "    \"chatId\": \"chat-owner\",\n",
            "    \"status\": \"BLOCKED\",\n",
            "    \"progress\": \"阶段 1/2\\t完成\",\n",
            "    \"detail\": \"上次执行已中断\",\n",
            "    \"revision\": 7,\n",
            "    \"wakeAt\": 1772400060000\n",
            "}"
        );
        assert_eq!(std::str::from_utf8(&encoded).unwrap(), expected);

        let dir = temp_test_dir("goal");
        let file = dir.join("goal.json");
        std::fs::write(&file, &encoded).unwrap();
        let wire = read_goal_file(&file).unwrap();
        let mut r = WireReader::new(&wire);
        assert_eq!(r.u32(), MAGIC_GOAL);
        let flags = r.u32();
        assert_eq!((flags >> GOAL_STATUS_SHIFT) & 0x3, GOAL_STATUS_BLOCKED as u32);
        assert_eq!(r.str16(), "完成 Rust 迁移🚀");
        assert_eq!(r.i64(), 1_772_400_000_000);
        assert_eq!(r.str16(), "goal-uuid-1");
        assert_eq!(r.str16(), "chat-owner");
        assert_eq!(r.str16(), "阶段 1/2\t完成");
        assert_eq!(r.str16(), "上次执行已中断");
        assert_eq!(r.i32(), 7);
        assert_eq!(r.i64(), 1_772_400_060_000);
        assert_eq!(r.pos, wire.len());

        // Empty object {} fills exact Kotlin defaults (notably status = PAUSED!)
        let wire = decode_goal_bytes(br#"{"future":true}"#).unwrap();
        let mut r = WireReader::new(&wire);
        assert_eq!(r.u32(), MAGIC_GOAL);
        let flags = r.u32();
        assert_eq!(flags, (GOAL_STATUS_PAUSED as u32) << GOAL_STATUS_SHIFT);
        assert_eq!(r.pos, wire.len());

        assert_eq!(read_goal_file(&dir.join("missing.json")), Err(STATUS_MISSING));
        assert_eq!(read_goal_file(&dir), Err(STATUS_FALLBACK));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn schedules_roundtrip_defaults_kinds_and_file() {
        let empty = encode_schedules(&[], &[], 0, true, |_, _| unreachable!()).unwrap();
        assert_eq!(std::str::from_utf8(&empty).unwrap(), "[]");

        let enabled = [1i32, 0i32, 1i32, 1i32];
        let longs = [
            1_772_500_000_000i64, 0, 1_772_500_000_000, 0, // at
            0, 600, 1_772_500_600_000, 1_772_499_000_000, // every_seconds, disabled + missedAt
            0, 0, 1_772_510_000_000, 0, // daily
            0, 0, 0, 0, // custom kind
        ];
        let strings: Vec<Vec<u16>> = vec![
            "s1", "开会", "提醒我\"开会\"", "at", "",
            "s2", "喝水", "喝一口水🚀", "every_seconds", "",
            "s3", "日报", "总结今日进度", "daily", "21:30:00",
            "s4", "扩展", "future", "weekly", "09:00",
        ]
        .into_iter()
        .map(|s| s.encode_utf16().collect())
        .collect();

        let encoded = encode_schedules(&enabled, &longs, strings.len(), true, |idx, cb| {
            cb(Some(&strings[idx]))
        })
        .unwrap();
        let json = std::str::from_utf8(&encoded).unwrap();
        assert!(json.starts_with("[\n    {\n        \"id\": \"s1\",\n"));
        assert!(json.contains("\"enabled\": false"));
        assert!(json.contains("\"timeOfDay\": \"21:30:00\""));
        assert!(json.ends_with("        \"missedAt\": 0\n    }\n]"));

        let dir = temp_test_dir("schedules");
        let file = dir.join("schedules.json");
        std::fs::write(&file, &encoded).unwrap();
        let wire = read_schedules_file(&file).unwrap();
        let mut r = WireReader::new(&wire);
        assert_eq!(r.u32(), MAGIC_SCHEDULES);
        assert_eq!(r.u32(), 4);

        // s1: at
        let f0 = r.u32();
        assert_eq!((f0 >> SCH_KIND_SHIFT) & 0x3, SCH_KIND_AT as u32);
        assert_eq!(f0 & SCH_BIT_DISABLED, 0);
        assert_eq!((r.str16(), r.str16(), r.str16()), ("s1".into(), "开会".into(), "提醒我\"开会\"".into()));
        assert_eq!(r.i64(), 1_772_500_000_000);
        assert_eq!(r.i64(), 1_772_500_000_000);

        // s2: every_seconds, disabled
        let f1 = r.u32();
        assert_eq!((f1 >> SCH_KIND_SHIFT) & 0x3, SCH_KIND_EVERY as u32);
        assert_ne!(f1 & SCH_BIT_DISABLED, 0);
        assert_eq!((r.str16(), r.str16(), r.str16()), ("s2".into(), "喝水".into(), "喝一口水🚀".into()));
        assert_eq!(r.i64(), 600);
        assert_eq!(r.i64(), 1_772_500_600_000);
        assert_eq!(r.i64(), 1_772_499_000_000);

        // s3: daily
        let f2 = r.u32();
        assert_eq!((f2 >> SCH_KIND_SHIFT) & 0x3, SCH_KIND_DAILY as u32);
        assert_eq!((r.str16(), r.str16(), r.str16()), ("s3".into(), "日报".into(), "总结今日进度".into()));
        assert_eq!(r.str16(), "21:30:00");
        assert_eq!(r.i64(), 1_772_510_000_000);

        // s4: custom kind
        let f3 = r.u32();
        assert_eq!((f3 >> SCH_KIND_SHIFT) & 0x3, SCH_KIND_CUSTOM as u32);
        assert_eq!(
            (r.str16(), r.str16(), r.str16(), r.str16(), r.str16()),
            ("s4".into(), "扩展".into(), "future".into(), "weekly".into(), "09:00".into())
        );
        assert_eq!(r.pos, wire.len());

        // Minimal schedule defaults enabled = true
        let min = br#"[{"id":"m","title":"t","prompt":"p","kind":"at","unknown":{"x":1}}]"#;
        let wire = decode_schedules_bytes(min).unwrap();
        let mut r = WireReader::new(&wire);
        assert_eq!(r.u32(), MAGIC_SCHEDULES);
        assert_eq!(r.u32(), 1);
        let flags = r.u32();
        assert_eq!(flags, (SCH_KIND_AT as u32) << SCH_KIND_SHIFT);
        assert_eq!((r.str16(), r.str16(), r.str16()), ("m".into(), "t".into(), "p".into()));
        assert_eq!(r.pos, wire.len());

        assert_eq!(read_schedules_file(&dir.join("missing.json")), Err(STATUS_MISSING));
        assert_eq!(read_schedules_file(&dir), Err(STATUS_FALLBACK));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn strict_fallbacks_on_depth200_quoted_numerics_duplicates_surrogates_and_malformed() {
        let deep = deep_unknown_object(200);

        // Depth-200 unknown key (object & array) either parses cleanly via iterative IgnoredAny
        // or returns STATUS_FALLBACK — it must NEVER fail with any other status.
        let deep_arr = format!("{}{}", "[".repeat(200), "]".repeat(200));
        for deep_val in [&deep, &deep_arr] {
            let vp_res = decode_viewport_bytes(
                format!(r#"{{"conversationId":"c","x":{deep_val}}}"#).as_bytes(),
            );
            assert!(vp_res.is_ok() || vp_res == Err(STATUS_FALLBACK));
            let td_res = decode_todos_bytes(
                format!(r#"[{{"id":"1","subject":"s","x":{deep_val}}}]"#).as_bytes(),
            );
            assert!(td_res.is_ok() || td_res == Err(STATUS_FALLBACK));
            let g_res = decode_goal_bytes(format!(r#"{{"text":"g","x":{deep_val}}}"#).as_bytes());
            assert!(g_res.is_ok() || g_res == Err(STATUS_FALLBACK));
            let sc_res = decode_schedules_bytes(
                format!(r#"[{{"id":"1","title":"t","prompt":"p","kind":"at","x":{deep_val}}}]"#)
                    .as_bytes(),
            );
            assert!(sc_res.is_ok() || sc_res == Err(STATUS_FALLBACK));
        }
        // Truncated depth-200 unknown key -> STATUS_FALLBACK across all 4 stores
        let bad_deep = &deep[..deep.len() - 1];
        assert_eq!(
            decode_viewport_bytes(
                format!(r#"{{"conversationId":"c","x":{bad_deep}}}"#).as_bytes()
            ),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_todos_bytes(
                format!(r#"[{{"id":"1","subject":"s","x":{bad_deep}}}]"#).as_bytes()
            ),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_goal_bytes(format!(r#"{{"text":"g","x":{bad_deep}}}"#).as_bytes()),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_schedules_bytes(
                format!(r#"[{{"id":"1","title":"t","prompt":"p","kind":"at","x":{bad_deep}}}]"#)
                    .as_bytes()
            ),
            Err(STATUS_FALLBACK)
        );

        // Quoted numerics / booleans / -0.0 ints / out-of-range -> STATUS_FALLBACK
        for bad_vp in [
            br#"{"conversationId":"c","offset":"10"}"# as &[u8],
            br#"{"conversationId":"c","offset":-0.0}"#,
            br#"{"conversationId":"c","fontScale":"1.5"}"#,
            br#"{"conversationId":"c","fontScale":1e50}"#,
            br#"{"conversationId":"c","followLatest":"false"}"#,
            br#"{"conversationId":"c","conversationId":"c2"}"#,
            br#"{"conversationId":"\uD800"}"#,
            br#"{"conversationId":"\uD83D\uDE00"}"#,
            br#"{"rowKey":"missing-id"}"#,
            b"{not json",
            br#"{"conversationId":"c"} trailing"#,
            b"{\"conversationId\":\"\xff\"}",
        ] {
            assert_eq!(decode_viewport_bytes(bad_vp), Err(STATUS_FALLBACK));
        }

        for bad_todo in [
            br#"[{"id":"1","id":"2","subject":"s"}]"# as &[u8],
            br#"[{"id":"1","subject":"\uD800"}]"#,
            br#"[{"id":"1"}]"#,
            br#"[{"id":1,"subject":"s"}]"#,
            b"{not array}",
            b"[truncated",
        ] {
            assert_eq!(decode_todos_bytes(bad_todo), Err(STATUS_FALLBACK));
        }

        for bad_goal in [
            br#"{"updatedAt":"123"}"# as &[u8],
            br#"{"revision":"1"}"#,
            br#"{"revision":-0.0}"#,
            br#"{"status":"UNKNOWN"}"#,
            br#"{"text":"a","text":"b"}"#,
            br#"{"text":"\uDC00"}"#,
            b"{broken",
            br#"{} extra"#,
        ] {
            assert_eq!(decode_goal_bytes(bad_goal), Err(STATUS_FALLBACK));
        }

        for bad_sch in [
            br#"[{"id":"1","title":"t","prompt":"p","kind":"at","atMillis":"100"}]"# as &[u8],
            br#"[{"id":"1","title":"t","prompt":"p","kind":"at","enabled":"true"}]"#,
            br#"[{"id":"1","title":"t","prompt":"p","kind":"at","atMillis":-0.0}]"#,
            br#"[{"id":"1","id":"2","title":"t","prompt":"p","kind":"at"}]"#,
            br#"[{"id":"1","title":"\uD83D","prompt":"p","kind":"at"}]"#,
            br#"[{"id":"1","title":"t","prompt":"p"}]"#,
            b"[broken",
        ] {
            assert_eq!(decode_schedules_bytes(bad_sch), Err(STATUS_FALLBACK));
        }

        // Encode unpaired surrogates -> STATUS_FALLBACK across all 4 encoders
        let lone_hi = vec![b'a' as u16, 0xD800, b'b' as u16];
        let lone_lo = vec![b'a' as u16, 0xDC00];
        for bad in [&lone_hi, &lone_lo] {
            let vp_strs: Vec<Option<Vec<u16>>> = vec![Some(bad.clone()), None, None, None, None];
            assert_eq!(
                encode_viewport(&[ENC_VP_FOLLOW_LATEST, 0, 12, 0, 0, 0], 5, |i, cb| cb(
                    vp_strs[i].as_deref()
                )),
                Err(STATUS_FALLBACK)
            );
            let td_strs = [bad.clone(), vec![b's' as u16], vec![b'p' as u16]];
            assert_eq!(
                encode_todos(1, 3, true, |i, cb| cb(Some(&td_strs[i]))),
                Err(STATUS_FALLBACK)
            );
            let g_strs = [bad.clone(), vec![], vec![], vec![], vec![]];
            assert_eq!(
                encode_goal(&[1, 0], &[0, 0], 5, true, |i, cb| cb(Some(&g_strs[i]))),
                Err(STATUS_FALLBACK)
            );
            let sc_strs = [bad.clone(), vec![], vec![], vec![], vec![]];
            assert_eq!(
                encode_schedules(&[1], &[0, 0, 0, 0], 5, true, |i, cb| cb(Some(&sc_strs[i]))),
                Err(STATUS_FALLBACK)
            );
        }

        // Invalid fontScale string on encode (injection / NaN) -> STATUS_FALLBACK
        let bad_fs: Vec<Option<Vec<u16>>> = vec![u16s("c1"), None, None, None, u16s("NaN")];
        assert_eq!(
            encode_viewport(
                &[ENC_VP_FOLLOW_LATEST | ENC_VP_HAS_FONT_SCALE, 0, 12, 0, 0, 0],
                5,
                |i, cb| cb(bad_fs[i].as_deref()),
            ),
            Err(STATUS_FALLBACK)
        );
    }
}
