//! Batch `.meta` directory scan and zero-DOM `ConversationMeta` binary decode / JSON encode
//! for `ChatStore` / `ChatRepository`.
//!
//! - `sx_chat_meta_scan_dir`: scans `filesDir/chats/store/` in one native call, collecting
//!   `*.jsonl` filenames and stat+read+parsing every regular `*.meta` file into a compact
//!   little-endian binary buffer (UTF-16LE strings, raw primitives) with per-entry status
//!   (`OK` / `INVALID` / `FALLBACK`) so `ChatRepository.load()` preserves exact quarantine and
//!   cache semantics without per-file JVM NIO or `JsonElement` DOM overhead.
//! - `sx_chat_meta_decode`: single-pass zero-DOM `serde::Deserialize` visitor for one `.meta`
//!   byte slice (`ChatStore.readMetaFromFile`).
//! - `sx_chat_meta_encode`: single-pass zero-DOM UTF-16 -> UTF-8 JSON encoder emitting exact
//!   `encodeDefaults = true` JSON bytes matching `chatJson.encodeCoreBytes(ConversationMeta)`.
//! - `sx_chat_meta_stat`: single-syscall file stamp (`size`, `mtime_sec`, `mtime_nsec`, `dev`,
//!   `ino`) so `ChatStore.metaKey` matches scanned `MetaKey` identities with zero NIO objects.

use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer};
use memchr::memchr_iter;
use serde::de::{self, DeserializeSeed, IgnoredAny, MapAccess, SeqAccess, Visitor};
use std::borrow::Cow;
use std::collections::HashSet;
use std::ffi::c_void;
use std::fmt;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use std::slice;

const STATUS_COMPATIBILITY: i32 = 4;
const STATUS_NOT_FOUND: i32 = 5;
const STATUS_INVALID: i32 = 6;

const MAGIC_SCAN: u32 = 0x314D_5853; // "SXM1"
const MAGIC_ONE: u32 = 0x3143_5853; // "SXC1"

const ENTRY_STATUS_OK: u8 = 0;
const ENTRY_STATUS_INVALID: u8 = 1;
const ENTRY_STATUS_FALLBACK: u8 = 2;

const MAX_PATH_BYTES: usize = 4096;
const MAX_META_FILE_BYTES: usize = 4 * 1024 * 1024;
const MAX_SCAN_ENTRIES: usize = 100_000;
const MAX_SCAN_OUTPUT_BYTES: usize = 32 * 1024 * 1024;
const MAX_COLLECTION_ITEMS: usize = 65_536;
const MAX_ENCODE_OUTPUT_BYTES: usize = 16 * 1024 * 1024;

// Presence bitmask for binary `ConversationMeta` records.
const BIT_PINNED: u32 = 1 << 0;
const BIT_ARCHIVED: u32 = 1 << 1;
const BIT_ASSISTANT_ID: u32 = 1 << 2;
const BIT_ACTIVE_RUNS: u32 = 1 << 3;
const BIT_PROVIDER_ID: u32 = 1 << 4;
const BIT_MODEL: u32 = 1 << 5;
const BIT_REASONING_EFFORT: u32 = 1 << 6;
const BIT_APPROVAL_MODE: u32 = 1 << 7;
const APPROVAL_MODE_SHIFT: u32 = 8; // 2 bits: 0=AUTO, 1=ASK, 2=DENY
const BIT_CHECKPOINTS: u32 = 1 << 10;
const BIT_GEN: u32 = 1 << 11;
const BIT_LOG_BYTES: u32 = 1 << 12;
const BIT_MESSAGE_COUNT: u32 = 1 << 13;
const BIT_TURN_COUNT: u32 = 1 << 14;
const BIT_LAST_MESSAGE_ID: u32 = 1 << 15;
const BIT_TOTALS: u32 = 1 << 16;
const BIT_TOTALS_AT: u32 = 1 << 17;

// Presence bitmask for binary `ChatTotals` sub-records (15 fields).
const TB_TURNS: u16 = 1 << 0;
const TB_STEPS: u16 = 1 << 1;
const TB_PROMPT_TOKENS: u16 = 1 << 2;
const TB_COMPLETION_TOKENS: u16 = 1 << 3;
const TB_CACHED_TOKENS: u16 = 1 << 4;
const TB_ELAPSED_MS: u16 = 1 << 5;
const TB_FIRST_TOKEN_MS: u16 = 1 << 6;
const TB_CONTEXT_TOKENS: u16 = 1 << 7;
const TB_LONGEST_TURN_TOKENS: u16 = 1 << 8;
const TB_TRAILING_RUN_ID: u16 = 1 << 9;
const TB_TRAILING_RUN_PROMPT: u16 = 1 << 10;
const TB_TRAILING_RUN_COMPLETION: u16 = 1 << 11;
const TB_WALL_ELAPSED_MS: u16 = 1 << 12;
const TB_TRAILING_RUN_REQUEST_MS: u16 = 1 << 13;
const TB_TRAILING_RUN_WALL_MS: u16 = 1 << 14;

// Input flags for `sx_chat_meta_encode`.
const ENC_FLAG_PINNED: i32 = 1 << 0;
const ENC_FLAG_ARCHIVED: i32 = 1 << 1;
const ENC_FLAG_APPROVAL_PRESENT: i32 = 1 << 2;
const ENC_APPROVAL_SHIFT: u32 = 3; // 2 bits: 0=AUTO, 1=ASK, 2=DENY
const ENC_FLAG_WALL_ELAPSED_PRESENT: i32 = 1 << 5;
const ENC_FLAG_TRAILING_WALL_PRESENT: i32 = 1 << 6;

const APPROVAL_MODES: [&[u8]; 3] = [b"\"AUTO\"", b"\"ASK\"", b"\"DENY\""];

// ─── Decode helpers ─────────────────────────────────────────────────────────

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

#[derive(Default)]
struct ParseFlags {
    fallback: bool,
}

impl ParseFlags {
    #[inline]
    fn request_fallback<E: de::Error>(&mut self, msg: &'static str) -> E {
        self.fallback = true;
        E::custom(msg)
    }
}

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

struct StrictI32Seed<'a>(&'a mut ParseFlags);

impl<'de> DeserializeSeed<'de> for StrictI32Seed<'_> {
    type Value = i32;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_i32(self)
    }
}

impl Visitor<'_> for StrictI32Seed<'_> {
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

    #[inline]
    fn visit_f64<E: de::Error>(self, v: f64) -> Result<Self::Value, E> {
        if v == 0.0 && v.is_sign_negative() {
            return Err(self.0.request_fallback("negative zero"));
        }
        Err(E::custom("float for i32"))
    }
}

struct StrictI64Seed<'a>(&'a mut ParseFlags);

impl<'de> DeserializeSeed<'de> for StrictI64Seed<'_> {
    type Value = i64;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_i64(self)
    }
}

impl Visitor<'_> for StrictI64Seed<'_> {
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

    #[inline]
    fn visit_f64<E: de::Error>(self, v: f64) -> Result<Self::Value, E> {
        if v == 0.0 && v.is_sign_negative() {
            return Err(self.0.request_fallback("negative zero"));
        }
        Err(E::custom("float for i64"))
    }
}

struct OptI64Seed<'a>(&'a mut ParseFlags);

impl<'de> DeserializeSeed<'de> for OptI64Seed<'_> {
    type Value = Option<i64>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_option(self)
    }
}

impl<'de> Visitor<'de> for OptI64Seed<'_> {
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
        StrictI64Seed(self.0).deserialize(deserializer).map(Some)
    }
}

struct OptApprovalModeSeed;

impl<'de> DeserializeSeed<'de> for OptApprovalModeSeed {
    type Value = Option<u8>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_option(self)
    }
}

impl<'de> Visitor<'de> for OptApprovalModeSeed {
    type Value = Option<u8>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("optional ApprovalMode")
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
        let raw = CowStrSeed.deserialize(deserializer)?;
        let code = match raw.as_ref() {
            "AUTO" => 0,
            "ASK" => 1,
            "DENY" => 2,
            _ => return Err(de::Error::custom("unknown ApprovalMode")),
        };
        Ok(Some(code))
    }
}

struct ActiveRunsSeed<'a>(&'a mut ParseFlags);

impl<'de> DeserializeSeed<'de> for ActiveRunsSeed<'_> {
    type Value = Vec<(Cow<'de, str>, Cow<'de, str>)>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ActiveRunsSeed<'_> {
    type Value = Vec<(Cow<'de, str>, Cow<'de, str>)>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("activeRuns map")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut out: Vec<(Cow<'de, str>, Cow<'de, str>)> =
            Vec::with_capacity(map.size_hint().unwrap_or(0).min(16));
        let mut seen_large: Option<HashSet<String>> = None;
        while let Some(k) = map.next_key_seed(CowStrSeed)? {
            if out.len() >= MAX_COLLECTION_ITEMS {
                return Err(self.0.request_fallback("too many activeRuns"));
            }
            let duplicate = if let Some(set) = seen_large.as_mut() {
                !set.insert(k.as_ref().to_owned())
            } else {
                let dup = out.iter().any(|(existing, _)| existing.as_ref() == k.as_ref());
                if !dup && out.len() == 16 {
                    let mut set = HashSet::with_capacity(32);
                    for (existing, _) in &out {
                        set.insert(existing.as_ref().to_owned());
                    }
                    set.insert(k.as_ref().to_owned());
                    seen_large = Some(set);
                }
                dup
            };
            if duplicate {
                return Err(self.0.request_fallback("duplicate activeRuns key"));
            }
            let v = map.next_value_seed(CowStrSeed)?;
            out.push((k, v));
        }
        Ok(out)
    }
}

struct CheckpointWire<'de> {
    id: Cow<'de, str>,
    at: i64,
    from_message_id: Cow<'de, str>,
    to_message_id: Cow<'de, str>,
    summary: Cow<'de, str>,
    messages: i32,
    prompt_tokens: i32,
    anchor_id: Cow<'de, str>,
}

struct CheckpointSeed<'a>(&'a mut ParseFlags);

impl<'de> DeserializeSeed<'de> for CheckpointSeed<'_> {
    type Value = CheckpointWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for CheckpointSeed<'_> {
    type Value = CheckpointWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ContextCheckpoint object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut id: Option<Cow<'de, str>> = None;
        let mut at: Option<i64> = None;
        let mut from_message_id: Option<Cow<'de, str>> = None;
        let mut to_message_id: Option<Cow<'de, str>> = None;
        let mut summary: Option<Cow<'de, str>> = None;
        let mut messages: Option<i32> = None;
        let mut prompt_tokens: Option<i32> = None;
        let mut anchor_id: Cow<'de, str> = Cow::Borrowed("");

        macro_rules! mark {
            ($bit:expr) => {{
                let mask: u8 = 1u8 << $bit;
                if seen & mask != 0 {
                    return Err(self.0.request_fallback("duplicate checkpoint key"));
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
                "at" => {
                    mark!(1);
                    at = Some(map.next_value_seed(StrictI64Seed(self.0))?);
                }
                "fromMessageId" => {
                    mark!(2);
                    from_message_id = Some(map.next_value_seed(CowStrSeed)?);
                }
                "toMessageId" => {
                    mark!(3);
                    to_message_id = Some(map.next_value_seed(CowStrSeed)?);
                }
                "summary" => {
                    mark!(4);
                    summary = Some(map.next_value_seed(CowStrSeed)?);
                }
                "messages" => {
                    mark!(5);
                    messages = Some(map.next_value_seed(StrictI32Seed(self.0))?);
                }
                "promptTokens" => {
                    mark!(6);
                    prompt_tokens = Some(map.next_value_seed(StrictI32Seed(self.0))?);
                }
                "anchorId" => {
                    mark!(7);
                    anchor_id = map.next_value_seed(CowStrSeed)?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }

        Ok(CheckpointWire {
            id: id.ok_or_else(|| de::Error::custom("missing checkpoint.id"))?,
            at: at.ok_or_else(|| de::Error::custom("missing checkpoint.at"))?,
            from_message_id: from_message_id
                .ok_or_else(|| de::Error::custom("missing checkpoint.fromMessageId"))?,
            to_message_id: to_message_id
                .ok_or_else(|| de::Error::custom("missing checkpoint.toMessageId"))?,
            summary: summary.ok_or_else(|| de::Error::custom("missing checkpoint.summary"))?,
            messages: messages.ok_or_else(|| de::Error::custom("missing checkpoint.messages"))?,
            prompt_tokens: prompt_tokens
                .ok_or_else(|| de::Error::custom("missing checkpoint.promptTokens"))?,
            anchor_id,
        })
    }
}

struct CheckpointListSeed<'a>(&'a mut ParseFlags);

impl<'de> DeserializeSeed<'de> for CheckpointListSeed<'_> {
    type Value = Vec<CheckpointWire<'de>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for CheckpointListSeed<'_> {
    type Value = Vec<CheckpointWire<'de>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("checkpoints array")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        let mut out = Vec::with_capacity(seq.size_hint().unwrap_or(0).min(16));
        while let Some(item) = seq.next_element_seed(CheckpointSeed(self.0))? {
            if out.len() >= MAX_COLLECTION_ITEMS {
                return Err(self.0.request_fallback("too many checkpoints"));
            }
            out.push(item);
        }
        Ok(out)
    }
}

#[derive(Default)]
struct ChatTotalsWire<'de> {
    turns: i32,
    steps: i32,
    prompt_tokens: i32,
    completion_tokens: i32,
    cached_tokens: i32,
    elapsed_ms: i64,
    first_token_ms: i64,
    context_tokens: i32,
    longest_turn_tokens: i64,
    trailing_run_id: Option<Cow<'de, str>>,
    trailing_run_prompt_tokens: i64,
    trailing_run_completion_tokens: i64,
    wall_elapsed_ms: Option<i64>,
    trailing_run_request_ms: i64,
    trailing_run_wall_ms: Option<i64>,
}

impl ChatTotalsWire<'_> {
    fn presence_mask(&self) -> u16 {
        let mut mask = 0u16;
        if self.turns != 0 {
            mask |= TB_TURNS;
        }
        if self.steps != 0 {
            mask |= TB_STEPS;
        }
        if self.prompt_tokens != 0 {
            mask |= TB_PROMPT_TOKENS;
        }
        if self.completion_tokens != 0 {
            mask |= TB_COMPLETION_TOKENS;
        }
        if self.cached_tokens != 0 {
            mask |= TB_CACHED_TOKENS;
        }
        if self.elapsed_ms != 0 {
            mask |= TB_ELAPSED_MS;
        }
        if self.first_token_ms != 0 {
            mask |= TB_FIRST_TOKEN_MS;
        }
        if self.context_tokens != 0 {
            mask |= TB_CONTEXT_TOKENS;
        }
        if self.longest_turn_tokens != 0 {
            mask |= TB_LONGEST_TURN_TOKENS;
        }
        if self.trailing_run_id.is_some() {
            mask |= TB_TRAILING_RUN_ID;
        }
        if self.trailing_run_prompt_tokens != 0 {
            mask |= TB_TRAILING_RUN_PROMPT;
        }
        if self.trailing_run_completion_tokens != 0 {
            mask |= TB_TRAILING_RUN_COMPLETION;
        }
        if self.wall_elapsed_ms.is_some() {
            mask |= TB_WALL_ELAPSED_MS;
        }
        if self.trailing_run_request_ms != 0 {
            mask |= TB_TRAILING_RUN_REQUEST_MS;
        }
        if self.trailing_run_wall_ms.is_some() {
            mask |= TB_TRAILING_RUN_WALL_MS;
        }
        mask
    }
}

struct ChatTotalsSeed<'a>(&'a mut ParseFlags);

impl<'de> DeserializeSeed<'de> for ChatTotalsSeed<'_> {
    type Value = ChatTotalsWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ChatTotalsSeed<'_> {
    type Value = ChatTotalsWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ChatTotals object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u16;
        let mut t = ChatTotalsWire::default();

        macro_rules! mark {
            ($bit:expr) => {{
                let mask: u16 = 1u16 << $bit;
                if seen & mask != 0 {
                    return Err(self.0.request_fallback("duplicate totals key"));
                }
                seen |= mask;
            }};
        }

        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "turns" => {
                    mark!(0);
                    t.turns = map.next_value_seed(StrictI32Seed(self.0))?;
                }
                "steps" => {
                    mark!(1);
                    t.steps = map.next_value_seed(StrictI32Seed(self.0))?;
                }
                "promptTokens" => {
                    mark!(2);
                    t.prompt_tokens = map.next_value_seed(StrictI32Seed(self.0))?;
                }
                "completionTokens" => {
                    mark!(3);
                    t.completion_tokens = map.next_value_seed(StrictI32Seed(self.0))?;
                }
                "cachedTokens" => {
                    mark!(4);
                    t.cached_tokens = map.next_value_seed(StrictI32Seed(self.0))?;
                }
                "elapsedMs" => {
                    mark!(5);
                    t.elapsed_ms = map.next_value_seed(StrictI64Seed(self.0))?;
                }
                "firstTokenMs" => {
                    mark!(6);
                    t.first_token_ms = map.next_value_seed(StrictI64Seed(self.0))?;
                }
                "contextTokens" => {
                    mark!(7);
                    t.context_tokens = map.next_value_seed(StrictI32Seed(self.0))?;
                }
                "longestTurnTokens" => {
                    mark!(8);
                    t.longest_turn_tokens = map.next_value_seed(StrictI64Seed(self.0))?;
                }
                "trailingRunId" => {
                    mark!(9);
                    t.trailing_run_id = map.next_value_seed(OptCowStrSeed)?;
                }
                "trailingRunPromptTokens" => {
                    mark!(10);
                    t.trailing_run_prompt_tokens = map.next_value_seed(StrictI64Seed(self.0))?;
                }
                "trailingRunCompletionTokens" => {
                    mark!(11);
                    t.trailing_run_completion_tokens =
                        map.next_value_seed(StrictI64Seed(self.0))?;
                }
                "wallElapsedMs" => {
                    mark!(12);
                    t.wall_elapsed_ms = map.next_value_seed(OptI64Seed(self.0))?;
                }
                "trailingRunRequestMs" => {
                    mark!(13);
                    t.trailing_run_request_ms = map.next_value_seed(StrictI64Seed(self.0))?;
                }
                "trailingRunWallMs" => {
                    mark!(14);
                    t.trailing_run_wall_ms = map.next_value_seed(OptI64Seed(self.0))?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }
        Ok(t)
    }
}

struct ConversationMetaWire<'de> {
    id: Cow<'de, str>,
    title: Cow<'de, str>,
    created_at: i64,
    updated_at: i64,
    pinned: bool,
    archived: bool,
    assistant_id: Cow<'de, str>,
    active_runs: Vec<(Cow<'de, str>, Cow<'de, str>)>,
    provider_id: Option<Cow<'de, str>>,
    model: Option<Cow<'de, str>>,
    reasoning_effort: Option<Cow<'de, str>>,
    approval_mode: Option<u8>,
    checkpoints: Vec<CheckpointWire<'de>>,
    generation: i32,
    log_bytes: i64,
    message_count: i32,
    turn_count: i32,
    last_message_id: Cow<'de, str>,
    totals: ChatTotalsWire<'de>,
    totals_at: i32,
}

struct ConversationMetaSeed<'a>(&'a mut ParseFlags);

impl<'de> DeserializeSeed<'de> for ConversationMetaSeed<'_> {
    type Value = ConversationMetaWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ConversationMetaSeed<'_> {
    type Value = ConversationMetaWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ConversationMeta object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u32;
        let mut id: Option<Cow<'de, str>> = None;
        let mut title: Option<Cow<'de, str>> = None;
        let mut created_at: Option<i64> = None;
        let mut updated_at: Option<i64> = None;
        let mut pinned = false;
        let mut archived = false;
        let mut assistant_id: Cow<'de, str> = Cow::Borrowed("");
        let mut active_runs: Vec<(Cow<'de, str>, Cow<'de, str>)> = Vec::new();
        let mut provider_id: Option<Cow<'de, str>> = None;
        let mut model: Option<Cow<'de, str>> = None;
        let mut reasoning_effort: Option<Cow<'de, str>> = None;
        let mut approval_mode: Option<u8> = None;
        let mut checkpoints: Vec<CheckpointWire<'de>> = Vec::new();
        let mut generation = 0i32;
        let mut log_bytes = 0i64;
        let mut message_count = 0i32;
        let mut turn_count = 0i32;
        let mut last_message_id: Cow<'de, str> = Cow::Borrowed("");
        let mut totals = ChatTotalsWire::default();
        let mut totals_at = -1i32;

        macro_rules! mark {
            ($bit:expr) => {{
                let mask: u32 = 1u32 << $bit;
                if seen & mask != 0 {
                    return Err(self.0.request_fallback("duplicate meta key"));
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
                "createdAt" => {
                    mark!(2);
                    created_at = Some(map.next_value_seed(StrictI64Seed(self.0))?);
                }
                "updatedAt" => {
                    mark!(3);
                    updated_at = Some(map.next_value_seed(StrictI64Seed(self.0))?);
                }
                "pinned" => {
                    mark!(4);
                    pinned = map.next_value_seed(StrictBoolSeed)?;
                }
                "archived" => {
                    mark!(5);
                    archived = map.next_value_seed(StrictBoolSeed)?;
                }
                "assistantId" => {
                    mark!(6);
                    assistant_id = map.next_value_seed(CowStrSeed)?;
                }
                "activeRuns" => {
                    mark!(7);
                    active_runs = map.next_value_seed(ActiveRunsSeed(self.0))?;
                }
                "providerId" => {
                    mark!(8);
                    provider_id = map.next_value_seed(OptCowStrSeed)?;
                }
                "model" => {
                    mark!(9);
                    model = map.next_value_seed(OptCowStrSeed)?;
                }
                "reasoningEffort" => {
                    mark!(10);
                    reasoning_effort = map.next_value_seed(OptCowStrSeed)?;
                }
                "approvalMode" => {
                    mark!(11);
                    approval_mode = map.next_value_seed(OptApprovalModeSeed)?;
                }
                "checkpoints" => {
                    mark!(12);
                    checkpoints = map.next_value_seed(CheckpointListSeed(self.0))?;
                }
                "gen" => {
                    mark!(13);
                    generation = map.next_value_seed(StrictI32Seed(self.0))?;
                }
                "logBytes" => {
                    mark!(14);
                    log_bytes = map.next_value_seed(StrictI64Seed(self.0))?;
                }
                "messageCount" => {
                    mark!(15);
                    message_count = map.next_value_seed(StrictI32Seed(self.0))?;
                }
                "turnCount" => {
                    mark!(16);
                    turn_count = map.next_value_seed(StrictI32Seed(self.0))?;
                }
                "lastMessageId" => {
                    mark!(17);
                    last_message_id = map.next_value_seed(CowStrSeed)?;
                }
                "totals" => {
                    mark!(18);
                    totals = map.next_value_seed(ChatTotalsSeed(self.0))?;
                }
                "totalsAt" => {
                    mark!(19);
                    totals_at = map.next_value_seed(StrictI32Seed(self.0))?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }

        Ok(ConversationMetaWire {
            id: id.ok_or_else(|| de::Error::custom("missing id"))?,
            title: title.ok_or_else(|| de::Error::custom("missing title"))?,
            created_at: created_at.ok_or_else(|| de::Error::custom("missing createdAt"))?,
            updated_at: updated_at.ok_or_else(|| de::Error::custom("missing updatedAt"))?,
            pinned,
            archived,
            assistant_id,
            active_runs,
            provider_id,
            model,
            reasoning_effort,
            approval_mode,
            checkpoints,
            generation,
            log_bytes,
            message_count,
            turn_count,
            last_message_id,
            totals,
            totals_at,
        })
    }
}

// ─── Binary serializer for decoded `ConversationMeta` ───────────────────────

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

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ParseOutcome {
    Ok,
    Invalid,
    Fallback,
}

fn write_meta_binary(
    meta: &ConversationMetaWire<'_>,
    output: &mut Vec<u8>,
    limit_end: usize,
) -> bool {
    let totals_mask = meta.totals.presence_mask();
    let mut presence = 0u32;
    if meta.pinned {
        presence |= BIT_PINNED;
    }
    if meta.archived {
        presence |= BIT_ARCHIVED;
    }
    if !meta.assistant_id.is_empty() {
        presence |= BIT_ASSISTANT_ID;
    }
    if !meta.active_runs.is_empty() {
        presence |= BIT_ACTIVE_RUNS;
    }
    if meta.provider_id.is_some() {
        presence |= BIT_PROVIDER_ID;
    }
    if meta.model.is_some() {
        presence |= BIT_MODEL;
    }
    if meta.reasoning_effort.is_some() {
        presence |= BIT_REASONING_EFFORT;
    }
    if let Some(code) = meta.approval_mode {
        presence |= BIT_APPROVAL_MODE | (u32::from(code & 0x03) << APPROVAL_MODE_SHIFT);
    }
    if !meta.checkpoints.is_empty() {
        presence |= BIT_CHECKPOINTS;
    }
    if meta.generation != 0 {
        presence |= BIT_GEN;
    }
    if meta.log_bytes != 0 {
        presence |= BIT_LOG_BYTES;
    }
    if meta.message_count != 0 {
        presence |= BIT_MESSAGE_COUNT;
    }
    if meta.turn_count != 0 {
        presence |= BIT_TURN_COUNT;
    }
    if !meta.last_message_id.is_empty() {
        presence |= BIT_LAST_MESSAGE_ID;
    }
    if totals_mask != 0 {
        presence |= BIT_TOTALS;
    }
    if meta.totals_at != -1 {
        presence |= BIT_TOTALS_AT;
    }

    if !push_bytes_bounded(output, &presence.to_le_bytes(), limit_end)
        || !push_str_u16(output, &meta.id, limit_end)
        || !push_str_u16(output, &meta.title, limit_end)
        || !push_bytes_bounded(output, &meta.created_at.to_le_bytes(), limit_end)
        || !push_bytes_bounded(output, &meta.updated_at.to_le_bytes(), limit_end)
    {
        return false;
    }
    if !meta.assistant_id.is_empty() && !push_str_u16(output, &meta.assistant_id, limit_end) {
        return false;
    }
    if !meta.active_runs.is_empty() {
        if !push_bytes_bounded(
            output,
            &(meta.active_runs.len() as u32).to_le_bytes(),
            limit_end,
        ) {
            return false;
        }
        for (k, v) in &meta.active_runs {
            if !push_str_u16(output, k, limit_end) || !push_str_u16(output, v, limit_end) {
                return false;
            }
        }
    }
    if let Some(v) = meta.provider_id.as_deref()
        && !push_str_u16(output, v, limit_end)
    {
        return false;
    }
    if let Some(v) = meta.model.as_deref()
        && !push_str_u16(output, v, limit_end)
    {
        return false;
    }
    if let Some(v) = meta.reasoning_effort.as_deref()
        && !push_str_u16(output, v, limit_end)
    {
        return false;
    }
    if !meta.checkpoints.is_empty() {
        if !push_bytes_bounded(
            output,
            &(meta.checkpoints.len() as u32).to_le_bytes(),
            limit_end,
        ) {
            return false;
        }
        for cp in &meta.checkpoints {
            let cp_flags = u8::from(!cp.anchor_id.is_empty());
            if !push_bytes_bounded(output, &[cp_flags], limit_end)
                || !push_str_u16(output, &cp.id, limit_end)
                || !push_bytes_bounded(output, &cp.at.to_le_bytes(), limit_end)
                || !push_str_u16(output, &cp.from_message_id, limit_end)
                || !push_str_u16(output, &cp.to_message_id, limit_end)
                || !push_str_u16(output, &cp.summary, limit_end)
                || !push_bytes_bounded(output, &cp.messages.to_le_bytes(), limit_end)
                || !push_bytes_bounded(output, &cp.prompt_tokens.to_le_bytes(), limit_end)
            {
                return false;
            }
            if cp_flags != 0 && !push_str_u16(output, &cp.anchor_id, limit_end) {
                return false;
            }
        }
    }
    if meta.generation != 0
        && !push_bytes_bounded(output, &meta.generation.to_le_bytes(), limit_end)
    {
        return false;
    }
    if meta.log_bytes != 0 && !push_bytes_bounded(output, &meta.log_bytes.to_le_bytes(), limit_end)
    {
        return false;
    }
    if meta.message_count != 0
        && !push_bytes_bounded(output, &meta.message_count.to_le_bytes(), limit_end)
    {
        return false;
    }
    if meta.turn_count != 0
        && !push_bytes_bounded(output, &meta.turn_count.to_le_bytes(), limit_end)
    {
        return false;
    }
    if !meta.last_message_id.is_empty()
        && !push_str_u16(output, &meta.last_message_id, limit_end)
    {
        return false;
    }
    if totals_mask != 0 {
        let t = &meta.totals;
        if !push_bytes_bounded(output, &totals_mask.to_le_bytes(), limit_end) {
            return false;
        }
        if t.turns != 0 && !push_bytes_bounded(output, &t.turns.to_le_bytes(), limit_end) {
            return false;
        }
        if t.steps != 0 && !push_bytes_bounded(output, &t.steps.to_le_bytes(), limit_end) {
            return false;
        }
        if t.prompt_tokens != 0
            && !push_bytes_bounded(output, &t.prompt_tokens.to_le_bytes(), limit_end)
        {
            return false;
        }
        if t.completion_tokens != 0
            && !push_bytes_bounded(output, &t.completion_tokens.to_le_bytes(), limit_end)
        {
            return false;
        }
        if t.cached_tokens != 0
            && !push_bytes_bounded(output, &t.cached_tokens.to_le_bytes(), limit_end)
        {
            return false;
        }
        if t.elapsed_ms != 0 && !push_bytes_bounded(output, &t.elapsed_ms.to_le_bytes(), limit_end)
        {
            return false;
        }
        if t.first_token_ms != 0
            && !push_bytes_bounded(output, &t.first_token_ms.to_le_bytes(), limit_end)
        {
            return false;
        }
        if t.context_tokens != 0
            && !push_bytes_bounded(output, &t.context_tokens.to_le_bytes(), limit_end)
        {
            return false;
        }
        if t.longest_turn_tokens != 0
            && !push_bytes_bounded(output, &t.longest_turn_tokens.to_le_bytes(), limit_end)
        {
            return false;
        }
        if let Some(v) = t.trailing_run_id.as_deref()
            && !push_str_u16(output, v, limit_end)
        {
            return false;
        }
        if t.trailing_run_prompt_tokens != 0
            && !push_bytes_bounded(
                output,
                &t.trailing_run_prompt_tokens.to_le_bytes(),
                limit_end,
            )
        {
            return false;
        }
        if t.trailing_run_completion_tokens != 0
            && !push_bytes_bounded(
                output,
                &t.trailing_run_completion_tokens.to_le_bytes(),
                limit_end,
            )
        {
            return false;
        }
        if let Some(v) = t.wall_elapsed_ms
            && !push_bytes_bounded(output, &v.to_le_bytes(), limit_end)
        {
            return false;
        }
        if t.trailing_run_request_ms != 0
            && !push_bytes_bounded(output, &t.trailing_run_request_ms.to_le_bytes(), limit_end)
        {
            return false;
        }
        if let Some(v) = t.trailing_run_wall_ms
            && !push_bytes_bounded(output, &v.to_le_bytes(), limit_end)
        {
            return false;
        }
    }
    if meta.totals_at != -1
        && !push_bytes_bounded(output, &meta.totals_at.to_le_bytes(), limit_end)
    {
        return false;
    }
    true
}

fn decode_meta_bytes_into(
    bytes: &[u8],
    output: &mut Vec<u8>,
    limit_end: usize,
) -> ParseOutcome {
    if bytes.len() > MAX_META_FILE_BYTES {
        return ParseOutcome::Fallback;
    }
    if bytes.starts_with(&[0xEF, 0xBB, 0xBF]) {
        return ParseOutcome::Fallback;
    }
    let Ok(text) = std::str::from_utf8(bytes) else {
        return ParseOutcome::Fallback;
    };
    if contains_surrogate_escape(bytes) {
        return ParseOutcome::Fallback;
    }
    let mut flags = ParseFlags::default();
    let mut de = serde_json::Deserializer::from_str(text);
    let parsed = ConversationMetaSeed(&mut flags).deserialize(&mut de);
    if flags.fallback {
        return ParseOutcome::Fallback;
    }
    let meta = match parsed {
        Ok(value) => match de.end() {
            Ok(()) => value,
            Err(_) => return ParseOutcome::Invalid,
        },
        Err(err) => {
            let msg = err.to_string();
            if msg.contains("recursion limit")
                || msg.contains("control character")
                || msg.contains("invalid type: string")
            {
                return ParseOutcome::Fallback;
            }
            return ParseOutcome::Invalid;
        }
    };
    let start = output.len();
    if !write_meta_binary(&meta, output, limit_end) {
        output.truncate(start);
        return ParseOutcome::Fallback;
    }
    ParseOutcome::Ok
}

// ─── Stat + directory scan ──────────────────────────────────────────────────

#[derive(Clone, Copy)]
struct FileStamp {
    size: i64,
    mtime_sec: i64,
    mtime_nsec: i32,
    dev: i64,
    ino: i64,
    has_identity: u8,
}

#[cfg(unix)]
fn stamp_from_libc_stat(st: &libc::stat) -> FileStamp {
    FileStamp {
        size: (st.st_size as i64).max(0),
        mtime_sec: st.st_mtime as i64,
        mtime_nsec: (st.st_mtime_nsec as i64).clamp(0, 999_999_999) as i32,
        dev: (st.st_dev as u64) as i64,
        ino: (st.st_ino as u64) as i64,
        has_identity: 1,
    }
}

#[cfg(not(unix))]
fn stamp_from_std_meta(meta: &std::fs::Metadata) -> FileStamp {
    use std::time::UNIX_EPOCH;
    let (mtime_sec, mtime_nsec) = match meta.modified() {
        Ok(t) => match t.duration_since(UNIX_EPOCH) {
            Ok(d) => (d.as_secs() as i64, d.subsec_nanos() as i32),
            Err(e) => {
                let d = e.duration();
                let secs = d.as_secs() as i64;
                let nanos = d.subsec_nanos() as i32;
                if nanos == 0 {
                    (-secs, 0)
                } else {
                    (-secs - 1, 1_000_000_000 - nanos)
                }
            }
        },
        Err(_) => (0, 0),
    };
    FileStamp {
        size: meta.len().min(i64::MAX as u64) as i64,
        mtime_sec,
        mtime_nsec,
        dev: 0,
        ino: 0,
        has_identity: 0,
    }
}

#[cfg(unix)]
fn stat_regular_file(path: &str) -> Result<FileStamp, i32> {
    use std::ffi::CString;

    let c_path = CString::new(path).map_err(|_| STATUS_COMPATIBILITY)?;
    let mut st: libc::stat = unsafe { std::mem::zeroed() };
    // SAFETY: `c_path` is NUL-terminated; `stat` follows symlinks like `Files.readAttributes`.
    if unsafe { libc::stat(c_path.as_ptr(), &mut st) } != 0 {
        return Err(STATUS_NOT_FOUND);
    }
    if ((st.st_mode as u32) & (libc::S_IFMT as u32)) != (libc::S_IFREG as u32) {
        return Err(STATUS_NOT_FOUND);
    }
    Ok(stamp_from_libc_stat(&st))
}

#[cfg(not(unix))]
fn stat_regular_file(path: &str) -> Result<FileStamp, i32> {
    let meta = std::fs::metadata(path).map_err(|_| STATUS_NOT_FOUND)?;
    if !meta.is_file() {
        return Err(STATUS_NOT_FOUND);
    }
    Ok(stamp_from_std_meta(&meta))
}

#[cfg(unix)]
struct DirGuard(*mut libc::DIR);

#[cfg(unix)]
impl Drop for DirGuard {
    fn drop(&mut self) {
        if !self.0.is_null() {
            unsafe { libc::closedir(self.0) };
        }
    }
}

#[cfg(unix)]
struct FdGuard(libc::c_int);

#[cfg(unix)]
impl Drop for FdGuard {
    fn drop(&mut self) {
        if self.0 >= 0 {
            unsafe { libc::close(self.0) };
        }
    }
}

#[cfg(unix)]
fn read_fd_all_bounded(fd: libc::c_int, buf: &mut Vec<u8>, max_bytes: usize) -> std::io::Result<bool> {
    buf.clear();
    let mut chunk = [0u8; 8192];
    loop {
        let remaining = max_bytes + 1 - buf.len();
        let want = remaining.min(chunk.len());
        let n = unsafe { libc::read(fd, chunk.as_mut_ptr().cast::<c_void>(), want) };
        if n == 0 {
            return Ok(true);
        }
        if n < 0 {
            let err = std::io::Error::last_os_error();
            if err.kind() == std::io::ErrorKind::Interrupted {
                continue;
            }
            return Err(err);
        }
        buf.extend_from_slice(&chunk[..n as usize]);
        if buf.len() > max_bytes {
            return Ok(false);
        }
    }
}

fn push_scan_meta_header(
    out: &mut Vec<u8>,
    status: u8,
    stamp: FileStamp,
    file_name: &str,
) -> Result<(), i32> {
    if !push_bytes_bounded(out, &[status, stamp.has_identity], MAX_SCAN_OUTPUT_BYTES)
        || !push_bytes_bounded(out, &stamp.size.to_le_bytes(), MAX_SCAN_OUTPUT_BYTES)
        || !push_bytes_bounded(out, &stamp.mtime_sec.to_le_bytes(), MAX_SCAN_OUTPUT_BYTES)
        || !push_bytes_bounded(out, &stamp.mtime_nsec.to_le_bytes(), MAX_SCAN_OUTPUT_BYTES)
        || !push_bytes_bounded(out, &stamp.dev.to_le_bytes(), MAX_SCAN_OUTPUT_BYTES)
        || !push_bytes_bounded(out, &stamp.ino.to_le_bytes(), MAX_SCAN_OUTPUT_BYTES)
        || !push_str_u16(out, file_name, MAX_SCAN_OUTPUT_BYTES)
    {
        return Err(STATUS_COMPATIBILITY);
    }
    Ok(())
}

#[cfg(unix)]
fn scan_meta_dir(dir_path: &str) -> Result<Vec<u8>, i32> {
    use std::ffi::{CStr, CString};

    let c_path = CString::new(dir_path).map_err(|_| STATUS_COMPATIBILITY)?;
    let raw_dir = unsafe { libc::opendir(c_path.as_ptr()) };
    if raw_dir.is_null() {
        let errno = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
        if errno == libc::ENOENT || errno == libc::ENOTDIR {
            return Err(STATUS_NOT_FOUND);
        }
        return Err(STATUS_COMPATIBILITY);
    }
    let dir = DirGuard(raw_dir);
    let dirfd = unsafe { libc::dirfd(dir.0) };
    if dirfd < 0 {
        return Err(STATUS_COMPATIBILITY);
    }

    let mut out = Vec::with_capacity(4096);
    out.extend_from_slice(&MAGIC_SCAN.to_le_bytes());
    out.extend_from_slice(&0u32.to_le_bytes()); // meta_count placeholder
    out.extend_from_slice(&0u32.to_le_bytes()); // log_count placeholder

    let mut meta_count = 0u32;
    let mut log_names: Vec<String> = Vec::new();
    let mut seen = 0usize;
    let mut file_buf = Vec::with_capacity(4096);
    let mut payload_buf = Vec::with_capacity(2048);

    loop {
        let dent = unsafe { libc::readdir(dir.0) };
        if dent.is_null() {
            break;
        }
        let name_cstr = unsafe { CStr::from_ptr((*dent).d_name.as_ptr()) };
        let name_bytes = name_cstr.to_bytes();
        if name_bytes == b"." || name_bytes == b".." {
            continue;
        }
        let Ok(name) = std::str::from_utf8(name_bytes) else {
            return Err(STATUS_COMPATIBILITY);
        };
        seen += 1;
        if seen > MAX_SCAN_ENTRIES {
            return Err(STATUS_COMPATIBILITY);
        }

        if name.ends_with(".meta") {
            let raw_fd = unsafe {
                libc::openat(
                    dirfd,
                    (*dent).d_name.as_ptr(),
                    libc::O_RDONLY | libc::O_NONBLOCK | libc::O_CLOEXEC,
                )
            };
            if raw_fd < 0 {
                let errno = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
                if matches!(
                    errno,
                    libc::ENOENT | libc::EISDIR | libc::ELOOP | libc::ENOTDIR | libc::ENXIO
                ) {
                    continue;
                }
                let mut st: libc::stat = unsafe { std::mem::zeroed() };
                if unsafe { libc::fstatat(dirfd, (*dent).d_name.as_ptr(), &mut st, 0) } != 0
                    || ((st.st_mode as u32) & (libc::S_IFMT as u32)) != (libc::S_IFREG as u32)
                {
                    continue;
                }
                push_scan_meta_header(
                    &mut out,
                    ENTRY_STATUS_FALLBACK,
                    stamp_from_libc_stat(&st),
                    name,
                )?;
                meta_count += 1;
                continue;
            }
            let fd = FdGuard(raw_fd);
            let mut st: libc::stat = unsafe { std::mem::zeroed() };
            if unsafe { libc::fstat(fd.0, &mut st) } != 0
                || ((st.st_mode as u32) & (libc::S_IFMT as u32)) != (libc::S_IFREG as u32)
            {
                continue;
            }
            let stamp = stamp_from_libc_stat(&st);
            if stamp.size > MAX_META_FILE_BYTES as i64 {
                push_scan_meta_header(&mut out, ENTRY_STATUS_FALLBACK, stamp, name)?;
                meta_count += 1;
                continue;
            }
            let read_ok = match read_fd_all_bounded(fd.0, &mut file_buf, MAX_META_FILE_BYTES) {
                Ok(within_bound) => within_bound && file_buf.len() as i64 == stamp.size,
                Err(_) => false,
            };
            if !read_ok {
                push_scan_meta_header(&mut out, ENTRY_STATUS_FALLBACK, stamp, name)?;
                meta_count += 1;
                continue;
            }
            payload_buf.clear();
            let outcome = decode_meta_bytes_into(&file_buf, &mut payload_buf, MAX_META_FILE_BYTES * 2);
            match outcome {
                ParseOutcome::Ok => {
                    push_scan_meta_header(&mut out, ENTRY_STATUS_OK, stamp, name)?;
                    if !push_bytes_bounded(
                        &mut out,
                        &(payload_buf.len() as u32).to_le_bytes(),
                        MAX_SCAN_OUTPUT_BYTES,
                    ) || !push_bytes_bounded(&mut out, &payload_buf, MAX_SCAN_OUTPUT_BYTES)
                    {
                        return Err(STATUS_COMPATIBILITY);
                    }
                }
                ParseOutcome::Invalid => {
                    push_scan_meta_header(&mut out, ENTRY_STATUS_INVALID, stamp, name)?;
                }
                ParseOutcome::Fallback => {
                    push_scan_meta_header(&mut out, ENTRY_STATUS_FALLBACK, stamp, name)?;
                }
            }
            meta_count += 1;
        } else if name.ends_with(".jsonl") {
            log_names.push(name.to_owned());
        }
    }

    for log_name in &log_names {
        if !push_str_u16(&mut out, log_name, MAX_SCAN_OUTPUT_BYTES) {
            return Err(STATUS_COMPATIBILITY);
        }
    }
    out[4..8].copy_from_slice(&meta_count.to_le_bytes());
    out[8..12].copy_from_slice(&(log_names.len() as u32).to_le_bytes());
    Ok(out)
}

#[cfg(not(unix))]
fn scan_meta_dir(dir_path: &str) -> Result<Vec<u8>, i32> {
    use std::fs;
    use std::io::{ErrorKind, Read};
    use std::path::Path;

    let read_dir = match fs::read_dir(Path::new(dir_path)) {
        Ok(rd) => rd,
        Err(err)
            if matches!(
                err.kind(),
                ErrorKind::NotFound | ErrorKind::NotADirectory
            ) =>
        {
            return Err(STATUS_NOT_FOUND);
        }
        Err(_) => return Err(STATUS_COMPATIBILITY),
    };

    let mut out = Vec::with_capacity(4096);
    out.extend_from_slice(&MAGIC_SCAN.to_le_bytes());
    out.extend_from_slice(&0u32.to_le_bytes());
    out.extend_from_slice(&0u32.to_le_bytes());

    let mut meta_count = 0u32;
    let mut log_names: Vec<String> = Vec::new();
    let mut seen = 0usize;
    let mut file_buf = Vec::with_capacity(4096);
    let mut payload_buf = Vec::with_capacity(2048);

    for item in read_dir {
        let Ok(entry) = item else {
            return Err(STATUS_COMPATIBILITY);
        };
        let os_name = entry.file_name();
        let Some(name) = os_name.to_str() else {
            return Err(STATUS_COMPATIBILITY);
        };
        seen += 1;
        if seen > MAX_SCAN_ENTRIES {
            return Err(STATUS_COMPATIBILITY);
        }

        if name.ends_with(".meta") {
            let path = entry.path();
            let Ok(mut file) = fs::File::open(&path) else {
                match fs::metadata(&path) {
                    Ok(m) if m.is_file() => {
                        push_scan_meta_header(
                            &mut out,
                            ENTRY_STATUS_FALLBACK,
                            stamp_from_std_meta(&m),
                            name,
                        )?;
                        meta_count += 1;
                    }
                    _ => {}
                }
                continue;
            };
            let Ok(fs_meta) = file.metadata() else {
                continue;
            };
            if !fs_meta.is_file() {
                continue;
            }
            let stamp = stamp_from_std_meta(&fs_meta);
            if stamp.size > MAX_META_FILE_BYTES as i64 {
                push_scan_meta_header(&mut out, ENTRY_STATUS_FALLBACK, stamp, name)?;
                meta_count += 1;
                continue;
            }
            file_buf.clear();
            let read_ok = file
                .by_ref()
                .take((MAX_META_FILE_BYTES + 1) as u64)
                .read_to_end(&mut file_buf)
                .is_ok()
                && file_buf.len() <= MAX_META_FILE_BYTES
                && file_buf.len() as i64 == stamp.size;
            if !read_ok {
                push_scan_meta_header(&mut out, ENTRY_STATUS_FALLBACK, stamp, name)?;
                meta_count += 1;
                continue;
            }
            payload_buf.clear();
            let outcome =
                decode_meta_bytes_into(&file_buf, &mut payload_buf, MAX_META_FILE_BYTES * 2);
            match outcome {
                ParseOutcome::Ok => {
                    push_scan_meta_header(&mut out, ENTRY_STATUS_OK, stamp, name)?;
                    if !push_bytes_bounded(
                        &mut out,
                        &(payload_buf.len() as u32).to_le_bytes(),
                        MAX_SCAN_OUTPUT_BYTES,
                    ) || !push_bytes_bounded(&mut out, &payload_buf, MAX_SCAN_OUTPUT_BYTES)
                    {
                        return Err(STATUS_COMPATIBILITY);
                    }
                }
                ParseOutcome::Invalid => {
                    push_scan_meta_header(&mut out, ENTRY_STATUS_INVALID, stamp, name)?;
                }
                ParseOutcome::Fallback => {
                    push_scan_meta_header(&mut out, ENTRY_STATUS_FALLBACK, stamp, name)?;
                }
            }
            meta_count += 1;
        } else if name.ends_with(".jsonl") {
            log_names.push(name.to_owned());
        }
    }

    for log_name in &log_names {
        if !push_str_u16(&mut out, log_name, MAX_SCAN_OUTPUT_BYTES) {
            return Err(STATUS_COMPATIBILITY);
        }
    }
    out[4..8].copy_from_slice(&meta_count.to_le_bytes());
    out[8..12].copy_from_slice(&(log_names.len() as u32).to_le_bytes());
    Ok(out)
}

// ─── Zero-DOM JSON encoder ──────────────────────────────────────────────────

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
        return Err(STATUS_COMPATIBILITY);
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

/// Encodes a UTF-16 slice as a JSON string literal. Returns `Err(STATUS_COMPATIBILITY)` if any
/// unpaired surrogate is encountered so Kotlin uses its exact JVM fallback path.
fn push_json_quoted_u16_strict(out: &mut Vec<u8>, units: &[u16]) -> Result<(), i32> {
    if out.len().saturating_add(2) > MAX_ENCODE_OUTPUT_BYTES {
        return Err(STATUS_COMPATIBILITY);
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
                return Err(STATUS_COMPATIBILITY);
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
                return Err(STATUS_COMPATIBILITY);
            }
            out.extend_from_slice(&[b'\\', ch]);
            index += 1;
        } else if unit < 32 {
            const HEX: &[u8; 16] = b"0123456789abcdef";
            if out.len().saturating_add(6) > MAX_ENCODE_OUTPUT_BYTES {
                return Err(STATUS_COMPATIBILITY);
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
                    return Err(STATUS_COMPATIBILITY);
                }
            } else if (0xdc00..=0xdfff).contains(&unit) {
                return Err(STATUS_COMPATIBILITY);
            } else {
                (unit as u32, 1)
            };
            let mut utf8 = [0u8; 4];
            let encoded = char::from_u32(cp)
                .ok_or(STATUS_COMPATIBILITY)?
                .encode_utf8(&mut utf8);
            if out.len().saturating_add(encoded.len()) > MAX_ENCODE_OUTPUT_BYTES {
                return Err(STATUS_COMPATIBILITY);
            }
            out.extend_from_slice(encoded.as_bytes());
            index += count;
        }
    }
    if out.len().saturating_add(1) > MAX_ENCODE_OUTPUT_BYTES {
        return Err(STATUS_COMPATIBILITY);
    }
    out.push(b'"');
    Ok(())
}

fn encode_meta_json<F>(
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

    let flags = read_int(&mut ipos)?;
    let active_runs_count =
        usize::try_from(read_int(&mut ipos)?).map_err(|_| STATUS_REQUEST_ERROR)?;
    let checkpoints_count =
        usize::try_from(read_int(&mut ipos)?).map_err(|_| STATUS_REQUEST_ERROR)?;
    if active_runs_count > MAX_COLLECTION_ITEMS || checkpoints_count > MAX_COLLECTION_ITEMS {
        return Err(STATUS_COMPATIBILITY);
    }
    let generation = read_int(&mut ipos)?;
    let message_count = read_int(&mut ipos)?;
    let turn_count = read_int(&mut ipos)?;
    let totals_turns = read_int(&mut ipos)?;
    let totals_steps = read_int(&mut ipos)?;
    let totals_prompt_tokens = read_int(&mut ipos)?;
    let totals_completion_tokens = read_int(&mut ipos)?;
    let totals_cached_tokens = read_int(&mut ipos)?;
    let totals_context_tokens = read_int(&mut ipos)?;
    let totals_at = read_int(&mut ipos)?;

    let created_at = read_long(&mut lpos)?;
    let updated_at = read_long(&mut lpos)?;
    let log_bytes = read_long(&mut lpos)?;
    let totals_elapsed_ms = read_long(&mut lpos)?;
    let totals_first_token_ms = read_long(&mut lpos)?;
    let totals_longest_turn_tokens = read_long(&mut lpos)?;
    let totals_trailing_prompt = read_long(&mut lpos)?;
    let totals_trailing_completion = read_long(&mut lpos)?;
    let totals_trailing_request_ms = read_long(&mut lpos)?;
    let totals_wall_elapsed_ms = if flags & ENC_FLAG_WALL_ELAPSED_PRESENT != 0 {
        Some(read_long(&mut lpos)?)
    } else {
        None
    };
    let totals_trailing_wall_ms = if flags & ENC_FLAG_TRAILING_WALL_PRESENT != 0 {
        Some(read_long(&mut lpos)?)
    } else {
        None
    };

    // Fixed string slots:
    // 0:id, 1:title, 2:assistantId, 3:providerId, 4:model, 5:reasoningEffort,
    // 6:lastMessageId, 7:totals.trailingRunId
    let active_runs_start = 8usize;
    let checkpoints_start = active_runs_count
        .checked_mul(2)
        .and_then(|n| active_runs_start.checked_add(n))
        .ok_or(STATUS_REQUEST_ERROR)?;
    let expected_strings = checkpoints_count
        .checked_mul(5)
        .and_then(|n| checkpoints_start.checked_add(n))
        .ok_or(STATUS_REQUEST_ERROR)?;
    if expected_strings != string_count {
        return Err(STATUS_REQUEST_ERROR);
    }

    let write_req_str = |out: &mut Vec<u8>, idx: usize, visit: &mut F| -> Result<(), i32> {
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
    };

    let write_opt_str = |out: &mut Vec<u8>, idx: usize, visit: &mut F| -> Result<(), i32> {
        let mut called = false;
        visit(idx, &mut |opt| {
            called = true;
            match opt {
                Some(units) => push_json_quoted_u16_strict(out, units),
                None => push_raw(out, b"null"),
            }
        })?;
        if !called {
            return Err(STATUS_REQUEST_ERROR);
        }
        Ok(())
    };

    let mut out = Vec::with_capacity(
        512 + active_runs_count.saturating_mul(48) + checkpoints_count.saturating_mul(256),
    );

    push_raw(&mut out, b"{\"id\":")?;
    write_req_str(&mut out, 0, &mut visit_str)?;
    push_raw(&mut out, b",\"title\":")?;
    write_req_str(&mut out, 1, &mut visit_str)?;
    push_raw(&mut out, b",\"createdAt\":")?;
    push_i64(&mut out, created_at)?;
    push_raw(&mut out, b",\"updatedAt\":")?;
    push_i64(&mut out, updated_at)?;
    push_raw(&mut out, b",\"pinned\":")?;
    push_bool(&mut out, flags & ENC_FLAG_PINNED != 0)?;
    push_raw(&mut out, b",\"archived\":")?;
    push_bool(&mut out, flags & ENC_FLAG_ARCHIVED != 0)?;
    push_raw(&mut out, b",\"assistantId\":")?;
    write_req_str(&mut out, 2, &mut visit_str)?;

    push_raw(&mut out, b",\"activeRuns\":{")?;
    for i in 0..active_runs_count {
        if i > 0 {
            push_raw(&mut out, b",")?;
        }
        let s = active_runs_start + i * 2;
        write_req_str(&mut out, s, &mut visit_str)?;
        push_raw(&mut out, b":")?;
        write_req_str(&mut out, s + 1, &mut visit_str)?;
    }
    push_raw(&mut out, b"},\"providerId\":")?;
    write_opt_str(&mut out, 3, &mut visit_str)?;
    push_raw(&mut out, b",\"model\":")?;
    write_opt_str(&mut out, 4, &mut visit_str)?;
    push_raw(&mut out, b",\"reasoningEffort\":")?;
    write_opt_str(&mut out, 5, &mut visit_str)?;
    push_raw(&mut out, b",\"approvalMode\":")?;
    if flags & ENC_FLAG_APPROVAL_PRESENT != 0 {
        let code = ((flags >> ENC_APPROVAL_SHIFT) & 0x03) as usize;
        let literal = *APPROVAL_MODES.get(code).ok_or(STATUS_REQUEST_ERROR)?;
        push_raw(&mut out, literal)?;
    } else {
        push_raw(&mut out, b"null")?;
    }

    push_raw(&mut out, b",\"checkpoints\":[")?;
    for i in 0..checkpoints_count {
        if i > 0 {
            push_raw(&mut out, b",")?;
        }
        let cp_messages = read_int(&mut ipos)?;
        let cp_prompt_tokens = read_int(&mut ipos)?;
        let cp_at = read_long(&mut lpos)?;
        let s = checkpoints_start + i * 5;
        push_raw(&mut out, b"{\"id\":")?;
        write_req_str(&mut out, s, &mut visit_str)?;
        push_raw(&mut out, b",\"at\":")?;
        push_i64(&mut out, cp_at)?;
        push_raw(&mut out, b",\"fromMessageId\":")?;
        write_req_str(&mut out, s + 1, &mut visit_str)?;
        push_raw(&mut out, b",\"toMessageId\":")?;
        write_req_str(&mut out, s + 2, &mut visit_str)?;
        push_raw(&mut out, b",\"summary\":")?;
        write_req_str(&mut out, s + 3, &mut visit_str)?;
        push_raw(&mut out, b",\"messages\":")?;
        push_i64(&mut out, i64::from(cp_messages))?;
        push_raw(&mut out, b",\"promptTokens\":")?;
        push_i64(&mut out, i64::from(cp_prompt_tokens))?;
        push_raw(&mut out, b",\"anchorId\":")?;
        write_req_str(&mut out, s + 4, &mut visit_str)?;
        push_raw(&mut out, b"}")?;
    }

    push_raw(&mut out, b"],\"gen\":")?;
    push_i64(&mut out, i64::from(generation))?;
    push_raw(&mut out, b",\"logBytes\":")?;
    push_i64(&mut out, log_bytes)?;
    push_raw(&mut out, b",\"messageCount\":")?;
    push_i64(&mut out, i64::from(message_count))?;
    push_raw(&mut out, b",\"turnCount\":")?;
    push_i64(&mut out, i64::from(turn_count))?;
    push_raw(&mut out, b",\"lastMessageId\":")?;
    write_req_str(&mut out, 6, &mut visit_str)?;

    push_raw(&mut out, b",\"totals\":{\"turns\":")?;
    push_i64(&mut out, i64::from(totals_turns))?;
    push_raw(&mut out, b",\"steps\":")?;
    push_i64(&mut out, i64::from(totals_steps))?;
    push_raw(&mut out, b",\"promptTokens\":")?;
    push_i64(&mut out, i64::from(totals_prompt_tokens))?;
    push_raw(&mut out, b",\"completionTokens\":")?;
    push_i64(&mut out, i64::from(totals_completion_tokens))?;
    push_raw(&mut out, b",\"cachedTokens\":")?;
    push_i64(&mut out, i64::from(totals_cached_tokens))?;
    push_raw(&mut out, b",\"elapsedMs\":")?;
    push_i64(&mut out, totals_elapsed_ms)?;
    push_raw(&mut out, b",\"firstTokenMs\":")?;
    push_i64(&mut out, totals_first_token_ms)?;
    push_raw(&mut out, b",\"contextTokens\":")?;
    push_i64(&mut out, i64::from(totals_context_tokens))?;
    push_raw(&mut out, b",\"longestTurnTokens\":")?;
    push_i64(&mut out, totals_longest_turn_tokens)?;
    push_raw(&mut out, b",\"trailingRunId\":")?;
    write_opt_str(&mut out, 7, &mut visit_str)?;
    push_raw(&mut out, b",\"trailingRunPromptTokens\":")?;
    push_i64(&mut out, totals_trailing_prompt)?;
    push_raw(&mut out, b",\"trailingRunCompletionTokens\":")?;
    push_i64(&mut out, totals_trailing_completion)?;
    push_raw(&mut out, b",\"wallElapsedMs\":")?;
    match totals_wall_elapsed_ms {
        Some(v) => push_i64(&mut out, v)?,
        None => push_raw(&mut out, b"null")?,
    }
    push_raw(&mut out, b",\"trailingRunRequestMs\":")?;
    push_i64(&mut out, totals_trailing_request_ms)?;
    push_raw(&mut out, b",\"trailingRunWallMs\":")?;
    match totals_trailing_wall_ms {
        Some(v) => push_i64(&mut out, v)?,
        None => push_raw(&mut out, b"null")?,
    }
    push_raw(&mut out, b"},\"totalsAt\":")?;
    push_i64(&mut out, i64::from(totals_at))?;
    push_raw(&mut out, b"}")?;

    if ipos != ints.len() || lpos != longs.len() {
        return Err(STATUS_REQUEST_ERROR);
    }
    Ok(out)
}

// ─── C FFI exports ──────────────────────────────────────────────────────────

pub type StringConsumerFn = unsafe extern "C" fn(*mut c_void, *const u16, usize, bool) -> i32;
pub type VisitStringFn =
    unsafe extern "C" fn(*mut c_void, usize, StringConsumerFn, *mut c_void) -> i32;

/// Scan `filesDir/chats/store/` in one native call. Release non-null output with `sx_search_free`.
///
/// # Safety
/// `dir_path` must point to `dir_len` readable UTF-8 bytes and `output` must be writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_chat_meta_scan_dir(
    dir_path: *const u8,
    dir_len: usize,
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
    if dir_path.is_null() || dir_len == 0 || dir_len > MAX_PATH_BYTES {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let raw = unsafe { slice::from_raw_parts(dir_path, dir_len) };
        let path = std::str::from_utf8(raw).map_err(|_| STATUS_COMPATIBILITY)?;
        if path.contains('\0') {
            return Err(STATUS_COMPATIBILITY);
        }
        let bytes = scan_meta_dir(path)?;
        let owned = bytes.into_boxed_slice();
        let len = owned.len();
        let data = Box::into_raw(owned) as *mut u8;
        unsafe { output.write(SearchBuffer { data, len }) };
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

/// Stat a single regular `.meta` file into 6 `i64` fields:
/// `[size, mtime_sec, mtime_nsec, dev, ino, has_identity]`.
///
/// # Safety
/// `path` must point to `path_len` readable UTF-8 bytes and `out_fields` to 6 writable `i64`s.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_chat_meta_stat(
    path: *const u8,
    path_len: usize,
    out_fields: *mut i64,
) -> i32 {
    if out_fields.is_null() || path.is_null() || path_len == 0 || path_len > MAX_PATH_BYTES {
        return STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let raw = unsafe { slice::from_raw_parts(path, path_len) };
        let path_str = std::str::from_utf8(raw).map_err(|_| STATUS_COMPATIBILITY)?;
        if path_str.contains('\0') {
            return Err(STATUS_COMPATIBILITY);
        }
        let stamp = stat_regular_file(path_str)?;
        let out = unsafe { slice::from_raw_parts_mut(out_fields, 6) };
        out[0] = stamp.size;
        out[1] = stamp.mtime_sec;
        out[2] = i64::from(stamp.mtime_nsec);
        out[3] = stamp.dev;
        out[4] = stamp.ino;
        out[5] = i64::from(stamp.has_identity);
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

/// Single-pass zero-DOM decode of one `.meta` byte slice into the compact binary wire record
/// prefixed with `MAGIC_ONE`. Release non-null output with `sx_search_free`.
///
/// # Safety
/// `input` (`input_len` bytes when non-empty) and `output` must be valid for the call duration.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_chat_meta_decode(
    input: *const u8,
    input_len: usize,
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
    if (input_len != 0 && input.is_null()) || input_len > MAX_META_FILE_BYTES {
        return STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let raw = if input_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(input, input_len) }
        };
        let mut out = Vec::with_capacity(input_len.min(4096) + 32);
        out.extend_from_slice(&MAGIC_ONE.to_le_bytes());
        match decode_meta_bytes_into(raw, &mut out, MAX_META_FILE_BYTES * 2 + 4) {
            ParseOutcome::Ok => {
                let owned = out.into_boxed_slice();
                let len = owned.len();
                let data = Box::into_raw(owned) as *mut u8;
                unsafe { output.write(SearchBuffer { data, len }) };
                Ok(())
            }
            ParseOutcome::Invalid => Err(STATUS_INVALID),
            ParseOutcome::Fallback => Err(STATUS_COMPATIBILITY),
        }
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

/// Single-pass zero-DOM JSON encoder for one `ConversationMeta`. Release output with
/// `sx_search_free`. Returns `STATUS_COMPATIBILITY` on unpaired surrogates for exact JVM fallback.
///
/// # Safety
/// `ints`, `longs`, and `output` must be valid for the call duration; `visit_string` must invoke
/// its consumer synchronously with either `is_null = true` or `len` readable UTF-16 code units.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_chat_meta_encode(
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
        || ints_len < 13
        || longs.is_null()
        || longs_len < 9
        || string_count < 8
        || visit_string.is_none()
    {
        return STATUS_REQUEST_ERROR;
    }

    let result = catch_unwind(AssertUnwindSafe(|| {
        let ints_slice = unsafe { slice::from_raw_parts(ints, ints_len) };
        let longs_slice = unsafe { slice::from_raw_parts(longs, longs_len) };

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

        let bytes = encode_meta_json(ints_slice, longs_slice, string_count, |idx, cb| {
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
        unsafe { output.write(SearchBuffer { data, len }) };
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
    use std::fs;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn read_u8(buf: &[u8], pos: &mut usize) -> u8 {
        let v = buf[*pos];
        *pos += 1;
        v
    }

    fn read_u16(buf: &[u8], pos: &mut usize) -> u16 {
        let v = u16::from_le_bytes(buf[*pos..*pos + 2].try_into().unwrap());
        *pos += 2;
        v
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
            raw.push(read_u16(buf, pos));
        }
        String::from_utf16(&raw).unwrap()
    }

    fn u16s(s: &str) -> Option<Vec<u16>> {
        Some(s.encode_utf16().collect())
    }

    fn temp_dir(tag: &str) -> std::path::PathBuf {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("sx-chat-meta-{tag}-{nonce}"));
        fs::create_dir_all(&dir).expect("create temp dir");
        dir
    }

    #[test]
    fn roundtrips_full_conversation_meta_with_all_fields_cjk_emoji_and_escapes() {
        let strings: Vec<Option<Vec<u16>>> = vec![
            u16s("chat-1"),                                      // 0: id
            u16s("你好\n\"世界\"\\🚀\t\x01"),                     // 1: title
            u16s("persona-中文"),                                // 2: assistantId
            u16s("provider-openai"),                             // 3: providerId
            u16s("gpt-5.4"),                                     // 4: model
            u16s("high"),                                        // 5: reasoningEffort
            u16s("msg-99"),                                      // 6: lastMessageId
            u16s("run-tail-7"),                                  // 7: totals.trailingRunId
            // activeRuns (2 entries)
            u16s("u-1"),
            u16s("r-1"),
            u16s("u-2"),
            u16s("r-2🙂"),
            // checkpoints (2 entries: first with anchorId, second with empty anchorId)
            u16s("cp-1"),
            u16s("u-1"),
            u16s("a-4"),
            u16s("折叠摘要\r\n\"引号\"\\路径 🦖"),
            u16s("a-5"),
            u16s("cp-2"),
            u16s("u-6"),
            u16s("a-9"),
            u16s("第二段"),
            u16s(""),
        ];
        let flags = ENC_FLAG_PINNED
            | ENC_FLAG_ARCHIVED
            | ENC_FLAG_APPROVAL_PRESENT
            | (2 << ENC_APPROVAL_SHIFT) // DENY
            | ENC_FLAG_WALL_ELAPSED_PRESENT
            | ENC_FLAG_TRAILING_WALL_PRESENT;
        let ints = vec![
            flags,
            2,    // activeRuns count
            2,    // checkpoints count
            3,    // gen
            42,   // messageCount
            11,   // turnCount
            11,   // totals.turns
            7,    // totals.steps
            5000, // totals.promptTokens
            1800, // totals.completionTokens
            1200, // totals.cachedTokens
            3400, // totals.contextTokens
            42,   // totalsAt
            // cp 0
            6,
            900,
            // cp 1
            4,
            750,
        ];
        let longs = vec![
            1_735_000_000_001, // createdAt
            1_735_000_999_999, // updatedAt
            128_456,           // logBytes
            15_200,            // totals.elapsedMs
            1_350,             // totals.firstTokenMs
            4_100,             // totals.longestTurnTokens
            2_900,             // totals.trailingRunPromptTokens
            600,               // totals.trailingRunCompletionTokens
            2_100,             // totals.trailingRunRequestMs
            48_000,            // totals.wallElapsedMs
            9_500,             // totals.trailingRunWallMs
            // cp 0 at, cp 1 at
            1_735_000_100_000,
            1_735_000_200_000,
        ];

        let encoded = encode_meta_json(&ints, &longs, strings.len(), |idx, cb| {
            cb(strings[idx].as_deref())
        })
        .unwrap();
        let json = std::str::from_utf8(&encoded).unwrap();
        assert!(json.starts_with(r#"{"id":"chat-1","title":"你好\n\"世界\"\\🚀\t\u0001","#));
        assert!(json.contains(r#""approvalMode":"DENY""#));
        assert!(json.contains(r#""wallElapsedMs":48000"#));
        assert!(json.contains(r#""trailingRunWallMs":9500"#));
        assert!(json.ends_with(r#""totalsAt":42}"#));

        // Decode through `decode_meta_bytes_into` and verify every single binary field!
        let mut wire = Vec::new();
        assert_eq!(
            decode_meta_bytes_into(&encoded, &mut wire, 1024 * 1024),
            ParseOutcome::Ok
        );
        let mut pos = 0usize;
        let presence = read_u32(&wire, &mut pos);
        assert_ne!(presence & BIT_PINNED, 0);
        assert_ne!(presence & BIT_ARCHIVED, 0);
        assert_ne!(presence & BIT_APPROVAL_MODE, 0);
        assert_eq!((presence >> APPROVAL_MODE_SHIFT) & 0x03, 2);
        assert_eq!(read_u16_str(&wire, &mut pos), "chat-1");
        assert_eq!(read_u16_str(&wire, &mut pos), "你好\n\"世界\"\\🚀\t\x01");
        assert_eq!(read_i64(&wire, &mut pos), 1_735_000_000_001);
        assert_eq!(read_i64(&wire, &mut pos), 1_735_000_999_999);
        assert_eq!(read_u16_str(&wire, &mut pos), "persona-中文");
        assert_eq!(read_u32(&wire, &mut pos), 2);
        assert_eq!(read_u16_str(&wire, &mut pos), "u-1");
        assert_eq!(read_u16_str(&wire, &mut pos), "r-1");
        assert_eq!(read_u16_str(&wire, &mut pos), "u-2");
        assert_eq!(read_u16_str(&wire, &mut pos), "r-2🙂");
        assert_eq!(read_u16_str(&wire, &mut pos), "provider-openai");
        assert_eq!(read_u16_str(&wire, &mut pos), "gpt-5.4");
        assert_eq!(read_u16_str(&wire, &mut pos), "high");
        assert_eq!(read_u32(&wire, &mut pos), 2);
        // cp 0
        assert_eq!(read_u8(&wire, &mut pos), 1);
        assert_eq!(read_u16_str(&wire, &mut pos), "cp-1");
        assert_eq!(read_i64(&wire, &mut pos), 1_735_000_100_000);
        assert_eq!(read_u16_str(&wire, &mut pos), "u-1");
        assert_eq!(read_u16_str(&wire, &mut pos), "a-4");
        assert_eq!(read_u16_str(&wire, &mut pos), "折叠摘要\r\n\"引号\"\\路径 🦖");
        assert_eq!(read_i32(&wire, &mut pos), 6);
        assert_eq!(read_i32(&wire, &mut pos), 900);
        assert_eq!(read_u16_str(&wire, &mut pos), "a-5");
        // cp 1
        assert_eq!(read_u8(&wire, &mut pos), 0);
        assert_eq!(read_u16_str(&wire, &mut pos), "cp-2");
        assert_eq!(read_i64(&wire, &mut pos), 1_735_000_200_000);
        assert_eq!(read_u16_str(&wire, &mut pos), "u-6");
        assert_eq!(read_u16_str(&wire, &mut pos), "a-9");
        assert_eq!(read_u16_str(&wire, &mut pos), "第二段");
        assert_eq!(read_i32(&wire, &mut pos), 4);
        assert_eq!(read_i32(&wire, &mut pos), 750);
        // watermarks
        assert_eq!(read_i32(&wire, &mut pos), 3);
        assert_eq!(read_i64(&wire, &mut pos), 128_456);
        assert_eq!(read_i32(&wire, &mut pos), 42);
        assert_eq!(read_i32(&wire, &mut pos), 11);
        assert_eq!(read_u16_str(&wire, &mut pos), "msg-99");
        // totals (all 15 fields set)
        let tmask = read_u16(&wire, &mut pos);
        assert_eq!(tmask, (1u16 << 15) - 1);
        assert_eq!(read_i32(&wire, &mut pos), 11);
        assert_eq!(read_i32(&wire, &mut pos), 7);
        assert_eq!(read_i32(&wire, &mut pos), 5000);
        assert_eq!(read_i32(&wire, &mut pos), 1800);
        assert_eq!(read_i32(&wire, &mut pos), 1200);
        assert_eq!(read_i64(&wire, &mut pos), 15_200);
        assert_eq!(read_i64(&wire, &mut pos), 1_350);
        assert_eq!(read_i32(&wire, &mut pos), 3400);
        assert_eq!(read_i64(&wire, &mut pos), 4_100);
        assert_eq!(read_u16_str(&wire, &mut pos), "run-tail-7");
        assert_eq!(read_i64(&wire, &mut pos), 2_900);
        assert_eq!(read_i64(&wire, &mut pos), 600);
        assert_eq!(read_i64(&wire, &mut pos), 48_000);
        assert_eq!(read_i64(&wire, &mut pos), 2_100);
        assert_eq!(read_i64(&wire, &mut pos), 9_500);
        assert_eq!(read_i32(&wire, &mut pos), 42);
        assert_eq!(pos, wire.len());
    }

    #[test]
    fn decodes_minimal_defaults_nulls_and_ignores_unknown_keys() {
        let minimal = br#"{"id":"m1","title":"t1","createdAt":10,"updatedAt":20,"future":{"a":[1,null,true]}}"#;
        let mut wire = Vec::new();
        assert_eq!(
            decode_meta_bytes_into(minimal, &mut wire, 65536),
            ParseOutcome::Ok
        );
        let mut pos = 0usize;
        assert_eq!(read_u32(&wire, &mut pos), 0); // all optional fields at default
        assert_eq!(read_u16_str(&wire, &mut pos), "m1");
        assert_eq!(read_u16_str(&wire, &mut pos), "t1");
        assert_eq!(read_i64(&wire, &mut pos), 10);
        assert_eq!(read_i64(&wire, &mut pos), 20);
        assert_eq!(pos, wire.len());

        // Encode minimal defaults and check exact null/default output.
        let strings: Vec<Option<Vec<u16>>> = vec![
            u16s("m1"),
            u16s("t1"),
            u16s(""),
            None,
            None,
            None,
            u16s(""),
            None,
        ];
        let ints = vec![0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1];
        let longs = vec![10, 20, 0, 0, 0, 0, 0, 0, 0];
        let encoded = encode_meta_json(&ints, &longs, strings.len(), |idx, cb| {
            cb(strings[idx].as_deref())
        })
        .unwrap();
        let expected = concat!(
            r#"{"id":"m1","title":"t1","createdAt":10,"updatedAt":20,"pinned":false,"archived":false,"#,
            r#""assistantId":"","activeRuns":{},"providerId":null,"model":null,"reasoningEffort":null,"#,
            r#""approvalMode":null,"checkpoints":[],"gen":0,"logBytes":0,"messageCount":0,"turnCount":0,"#,
            r#""lastMessageId":"","totals":{"turns":0,"steps":0,"promptTokens":0,"completionTokens":0,"#,
            r#""cachedTokens":0,"elapsedMs":0,"firstTokenMs":0,"contextTokens":0,"longestTurnTokens":0,"#,
            r#""trailingRunId":null,"trailingRunPromptTokens":0,"trailingRunCompletionTokens":0,"#,
            r#""wallElapsedMs":null,"trailingRunRequestMs":0,"trailingRunWallMs":null},"totalsAt":-1}"#
        );
        assert_eq!(std::str::from_utf8(&encoded).unwrap(), expected);
    }

    #[test]
    fn distinguishes_invalid_corrupt_json_from_conservative_fallback() {
        for invalid in [
            b"" as &[u8],
            b"{ not json",
            b"[]",
            b"null",
            br#"{"id":"a","title":"b","createdAt":1}"#, // missing updatedAt
            br#"{"id":"a","title":"b","createdAt":1,"updatedAt":2,"gen":true}"#,
            br#"{"id":"a","title":"b","createdAt":1,"updatedAt":2,"gen":2147483648}"#,
            br#"{"id":"a","title":"b","createdAt":1,"updatedAt":2,"approvalMode":"BOGUS"}"#,
            br#"{"id":"a","title":"b","createdAt":1,"updatedAt":2,"totals":null}"#,
            br#"{"id":"a","title":"b","createdAt":1,"updatedAt":2,"checkpoints":[{"id":"c"}]}"#,
            br#"{"id":"a","title":"b","createdAt":1,"updatedAt":2} trailing"#,
        ] {
            let mut wire = Vec::new();
            assert_eq!(
                decode_meta_bytes_into(invalid, &mut wire, 65536),
                ParseOutcome::Invalid,
                "expected Invalid for {:?}",
                String::from_utf8_lossy(invalid)
            );
            assert!(wire.is_empty());
        }

        for fallback in [
            // Surrogate escape (paired or unpaired)
            br#"{"id":"a","title":"\uD83D\uDE00","createdAt":1,"updatedAt":2}"# as &[u8],
            br#"{"id":"a","title":"\uD800","createdAt":1,"updatedAt":2}"#,
            // Duplicate keys (top-level, totals, activeRuns, checkpoint)
            br#"{"id":"a","id":"b","title":"t","createdAt":1,"updatedAt":2}"#,
            br#"{"id":"a","title":"t","createdAt":1,"updatedAt":2,"totals":{"turns":1,"turns":2}}"#,
            br#"{"id":"a","title":"t","createdAt":1,"updatedAt":2,"activeRuns":{"u":"1","u":"2"}}"#,
            br#"{"id":"a","title":"t","createdAt":1,"updatedAt":2,"checkpoints":[{"id":"c","id":"d","at":1,"fromMessageId":"a","toMessageId":"b","summary":"s","messages":1,"promptTokens":1}]}"#,
            // Invalid UTF-8 bytes
            b"{\"id\":\"a\",\"title\":\"\xFF\",\"createdAt\":1,\"updatedAt\":2}",
            // Quoted numeric -> conservative fallback
            br#"{"id":"a","title":"t","createdAt":"1","updatedAt":2}"#,
            // Raw control char inside string -> conservative fallback
            b"{\"id\":\"a\",\"title\":\"a\tb\",\"createdAt\":1,\"updatedAt\":2}",
        ] {
            let mut wire = Vec::new();
            assert_eq!(
                decode_meta_bytes_into(fallback, &mut wire, 65536),
                ParseOutcome::Fallback,
                "expected Fallback for {:?}",
                String::from_utf8_lossy(fallback)
            );
            assert!(wire.is_empty());
        }

        // Deeply nested unknown field (>128 depth) must never be misclassified as INVALID.
        let deep = format!(
            r#"{{"id":"a","title":"t","createdAt":1,"updatedAt":2,"extra":{}1{}}}"#,
            r#"{"k":"#.repeat(200),
            "}".repeat(200),
        );
        let mut wire = Vec::new();
        let deep_outcome = decode_meta_bytes_into(deep.as_bytes(), &mut wire, 65536);
        assert_ne!(deep_outcome, ParseOutcome::Invalid);
    }

    #[test]
    fn encoder_falls_back_on_unpaired_surrogates_and_encodes_valid_surrogate_pairs() {
        let mut lone_high: Vec<u16> = "a".encode_utf16().collect();
        lone_high.push(0xD800);
        lone_high.push(b'b' as u16);

        let mut lone_low: Vec<u16> = "a".encode_utf16().collect();
        lone_low.push(0xDC00);

        let ints = vec![0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1];
        let longs = vec![1, 2, 0, 0, 0, 0, 0, 0, 0];

        for bad in [lone_high, lone_low] {
            let strings: Vec<Option<Vec<u16>>> = vec![
                u16s("id1"),
                Some(bad),
                u16s(""),
                None,
                None,
                None,
                u16s(""),
                None,
            ];
            let res = encode_meta_json(&ints, &longs, strings.len(), |idx, cb| {
                cb(strings[idx].as_deref())
            });
            assert_eq!(res, Err(STATUS_COMPATIBILITY));
        }

        // Valid surrogate pair U+1F680 (🚀) succeeds.
        let valid_pair = vec![0xD83D, 0xDE80];
        let strings: Vec<Option<Vec<u16>>> = vec![
            u16s("id1"),
            Some(valid_pair),
            u16s(""),
            None,
            None,
            None,
            u16s(""),
            None,
        ];
        let ok = encode_meta_json(&ints, &longs, strings.len(), |idx, cb| {
            cb(strings[idx].as_deref())
        })
        .unwrap();
        assert!(std::str::from_utf8(&ok).unwrap().contains("\"title\":\"🚀\""));
    }

    #[test]
    fn scan_dir_handles_valid_corrupt_fallback_jsonl_and_subdirectories() {
        let dir = temp_dir("scan");
        fs::write(
            dir.join("good.meta"),
            r#"{"id":"good","title":"好会话","createdAt":100,"updatedAt":200,"gen":2,"approvalMode":"AUTO"}"#,
        )
        .unwrap();
        fs::write(dir.join("broken.meta"), "{ not json").unwrap();
        fs::write(
            dir.join("surrogate.meta"),
            r#"{"id":"surrogate","title":"\uD83D\uDE00","createdAt":1,"updatedAt":2}"#,
        )
        .unwrap();
        fs::write(dir.join("good.2.jsonl"), "{\"id\":\"m1\"}\n").unwrap();
        fs::write(dir.join("good.1.jsonl"), "{\"id\":\"old\"}\n").unwrap();
        fs::write(dir.join("ignore.tmp"), "tmp").unwrap();
        fs::create_dir(dir.join("dir.meta")).unwrap();

        let bytes = scan_meta_dir(dir.to_str().unwrap()).unwrap();
        let mut pos = 0usize;
        assert_eq!(read_u32(&bytes, &mut pos), MAGIC_SCAN);
        let meta_count = read_u32(&bytes, &mut pos);
        let log_count = read_u32(&bytes, &mut pos);
        assert_eq!(meta_count, 3);
        assert_eq!(log_count, 2);

        let mut seen_metas = std::collections::HashMap::new();
        for _ in 0..meta_count {
            let status = read_u8(&bytes, &mut pos);
            let _has_id = read_u8(&bytes, &mut pos);
            let size = read_i64(&bytes, &mut pos);
            let _mtime_sec = read_i64(&bytes, &mut pos);
            let _mtime_nsec = read_i32(&bytes, &mut pos);
            let _dev = read_i64(&bytes, &mut pos);
            let _ino = read_i64(&bytes, &mut pos);
            let name = read_u16_str(&bytes, &mut pos);
            let mut decoded_title = None;
            if status == ENTRY_STATUS_OK {
                let payload_len = read_u32(&bytes, &mut pos) as usize;
                let end = pos + payload_len;
                let presence = read_u32(&bytes, &mut pos);
                assert_ne!(presence & BIT_APPROVAL_MODE, 0);
                assert_eq!((presence >> APPROVAL_MODE_SHIFT) & 0x03, 0); // AUTO
                assert_eq!(read_u16_str(&bytes, &mut pos), "good");
                decoded_title = Some(read_u16_str(&bytes, &mut pos));
                pos = end;
            }
            assert!(size > 0);
            seen_metas.insert(name, (status, decoded_title));
        }

        let mut logs = Vec::new();
        for _ in 0..log_count {
            logs.push(read_u16_str(&bytes, &mut pos));
        }
        assert_eq!(pos, bytes.len());
        logs.sort();
        assert_eq!(logs, vec!["good.1.jsonl", "good.2.jsonl"]);
        assert_eq!(
            seen_metas.get("good.meta"),
            Some(&(ENTRY_STATUS_OK, Some("好会话".to_string())))
        );
        assert_eq!(
            seen_metas.get("broken.meta"),
            Some(&(ENTRY_STATUS_INVALID, None))
        );
        assert_eq!(
            seen_metas.get("surrogate.meta"),
            Some(&(ENTRY_STATUS_FALLBACK, None))
        );

        // Missing directory returns STATUS_NOT_FOUND.
        let missing = dir.join("does-not-exist");
        assert_eq!(scan_meta_dir(missing.to_str().unwrap()), Err(STATUS_NOT_FOUND));

        // Single-file stat matches regular file and rejects directory/missing.
        let good_path = dir.join("good.meta");
        let stamp = stat_regular_file(good_path.to_str().unwrap()).unwrap();
        assert_eq!(stamp.size, fs::metadata(&good_path).unwrap().len() as i64);
        assert_eq!(
            stat_regular_file(dir.join("dir.meta").to_str().unwrap()).err(),
            Some(STATUS_NOT_FOUND)
        );
        assert_eq!(
            stat_regular_file(missing.to_str().unwrap()).err(),
            Some(STATUS_NOT_FOUND)
        );

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn ffi_decode_and_scan_roundtrip_and_free_cleanly() {
        let raw = br#"{"id":"ffi-1","title":"FFI","createdAt":7,"updatedAt":9}"#;
        let mut out = SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        };
        let status = unsafe { sx_chat_meta_decode(raw.as_ptr(), raw.len(), &mut out) };
        assert_eq!(status, STATUS_OK);
        assert!(!out.data.is_null());
        let buf = unsafe { slice::from_raw_parts(out.data, out.len) };
        let mut pos = 0usize;
        assert_eq!(read_u32(buf, &mut pos), MAGIC_ONE);
        assert_eq!(read_u32(buf, &mut pos), 0);
        assert_eq!(read_u16_str(buf, &mut pos), "ffi-1");
        assert_eq!(read_u16_str(buf, &mut pos), "FFI");
        assert_eq!(read_i64(buf, &mut pos), 7);
        assert_eq!(read_i64(buf, &mut pos), 9);
        assert_eq!(pos, buf.len());
        unsafe { crate::sx_search_free(out.data, out.len) };
    }
}
