//! Zero-DOM Safe Rust wire codec and startup secret scanner for `AppSettings` (`Settings.kt`):
//! 1. `sx_settings_has_plain_secret`: single-pass zero-DOM startup scanner detecting whether any
//!    credential (`apiKey`, `searchApiKey`, `asrApiKey`, `providers[*].apiKey`, `requestHeaders.*`)
//!    is non-blank and does not start with `enc1:`.
//! 2. `sx_settings_decode`: single-pass zero-DOM `serde::Deserialize` visitor decoding all 82
//!    `AppSettings` fields + nested `ProviderConfig`, `Assistant`, `SubagentProfile`,
//!    `SubagentModelSelection`, and `ApprovalMode` into a compact presence-bitmask binary wire
//!    buffer (UTF-16LE strings + little-endian primitives).
//! 3. `sx_settings_encode`: direct zero-DOM UTF-16 -> UTF-8 compact JSON encoder matching
//!    `SettingsRepository.json` (`encodeDefaults = true`, `explicitNulls = true`, exact field
//!    order, exact JVM float/double formatting via validated pre-formatted tokens).
//!
//! Strict parity policy:
//! - Zero `unwrap()` / `expect()` outside `#[cfg(test)]`; all `extern "C"` entries wrap in
//!   `catch_unwind`.
//! - Any parse error, trailing token, recursion > 128, duplicate key, missing required field,
//!   missing dynamic `Assistant.createdAt`, unknown enum value, `null` for non-nullable field,
//!   quoted numeric/boolean, `-0.0` / float for integer, out-of-range integer, non-finite float,
//!   unpaired UTF-16 surrogate, or `\uD800`..`\uDFFF` escape returns `STATUS_FALLBACK` so Kotlin's
//!   `kotlinx.serialization` handles `coerceInputValues = true` and dynamic defaults authoritatively.

use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer};
use memchr::memchr_iter;
use serde::de::{self, DeserializeSeed, MapAccess, SeqAccess, Visitor};
use serde_json::value::RawValue;
use std::borrow::Cow;
use std::collections::HashSet;
use std::ffi::c_void;
use std::fmt;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use std::slice;

pub const STATUS_FALLBACK: i32 = 4;

const SECRET_SCAN_NONE: i32 = 0;
const SECRET_SCAN_FOUND: i32 = 1;

const MAGIC_SETTINGS: u32 = 0x3141_5353; // "SSA1"

const MAX_INPUT_UNITS: usize = 8 * 1024 * 1024;
const MAX_INPUT_UTF8_BYTES: usize = 16 * 1024 * 1024;
const MAX_WIRE_BYTES: usize = 32 * 1024 * 1024;
const MAX_ENCODE_OUTPUT_BYTES: usize = 32 * 1024 * 1024;
const MAX_COLLECTION_ITEMS: usize = 65_536;

const SECRET_PREFIX: &str = "enc1:";

const DEFAULT_BASE_URL: &str = "https://api.deepseek.com/v1";
const DEFAULT_ASR_PATH: &str = "/audio/transcriptions";
const DEFAULT_ASSISTANT_NAME: &str = "新助手";
const DEFAULT_PROFILE_NAME: &str = "子任务模板";
const DEFAULT_SYSTEM_PROMPT: &str = concat!(
    "你是 JAgent，运行在用户安卓手机上的智能体。\n",
    "\n",
    "你可以通过工具真实地操作这台手机：读取与写入文件、执行 shell 命令、查看屏幕、点击与滑动、打开应用。\n",
    "\n",
    "工作方式：\n",
    "- 先想清楚要做什么，再调用工具，不要凭猜测描述手机状态。\n",
    "- 每一步只做必要的操作，拿到结果后再决定下一步。\n",
    "- 需要外部信息时用 web_fetch 或 web_search 查，不要凭记忆编造事实与链接。\n",
    "- 涉及删除、发送、支付、卸载等不可逆操作时，先向用户说明再执行。\n",
    "- 用简洁的中文回答，必要时用短列表。"
);

const APPROVAL_AUTO: u8 = 0;
const APPROVAL_ASK: u8 = 1;
const APPROVAL_DENY: u8 = 2;

const APPROVAL_MODE_JSON: [&[u8]; 3] = [b"\"AUTO\"", b"\"ASK\"", b"\"DENY\""];

// ProviderConfig wire flags (u16)
const PROV_BIT_NAME: u16 = 1 << 0;
const PROV_BIT_BASE_URL: u16 = 1 << 1;
const PROV_BIT_API_KEY: u16 = 1 << 2;
const PROV_BIT_MODELS: u16 = 1 << 3;
const PROV_BIT_ENABLED: u16 = 1 << 4;
const PROV_BIT_TEMPERATURE: u16 = 1 << 5;
const PROV_BIT_TOP_P: u16 = 1 << 6;
const PROV_BIT_MAX_TOKENS: u16 = 1 << 7;
const PROV_BIT_REASONING_EFFORT: u16 = 1 << 8;
const PROV_BIT_OWN_SAMPLING: u16 = 1 << 9;
const PROV_BIT_ALIASES: u16 = 1 << 10;
const PROV_BIT_PROTOCOL: u16 = 1 << 11;

// Assistant wire flags (u16)
const ASST_BIT_NAME: u16 = 1 << 0;
const ASST_BIT_AVATAR: u16 = 1 << 1;
const ASST_BIT_AVATAR_PATH: u16 = 1 << 2;
const ASST_BIT_DESCRIPTION: u16 = 1 << 3;
const ASST_BIT_SYSTEM_PROMPT: u16 = 1 << 4;
const ASST_BIT_PROVIDER_ID: u16 = 1 << 5;
const ASST_BIT_MODEL: u16 = 1 << 6;
const ASST_BIT_TEMPERATURE: u16 = 1 << 7;
const ASST_BIT_DISABLED_TOOLS: u16 = 1 << 8;

// SubagentProfile wire flags (u16)
const PROF_BIT_NAME: u16 = 1 << 0;
const PROF_BIT_ASSISTANT_ID: u16 = 1 << 1;
const PROF_BIT_MODEL: u16 = 1 << 2;
const PROF_BIT_APPROVAL_MODE: u16 = 1 << 3;
const PROF_BIT_ALLOWED_TOOLS: u16 = 1 << 4;
const PROF_BIT_ALLOWED_ACTIONS: u16 = 1 << 5;
const PROF_BIT_MAX_TOOL_ROUNDS: u16 = 1 << 6;
const PROF_BIT_TIMEOUT_SECONDS: u16 = 1 << 7;
const PROF_BIT_EXTRA_INSTRUCTIONS: u16 = 1 << 8;

// Encode input flags
const ENC_HEADER_INTS: usize = 32;
const ENC_PROF_HAS_MODEL: i32 = 1 << 0;
const ENC_PROF_HAS_APPROVAL: i32 = 1 << 1;
const ENC_PROF_APPROVAL_SHIFT: u32 = 2;
const ENC_PROF_HAS_ALLOWED_TOOLS: i32 = 1 << 4;
const ENC_PROF_HAS_MAX_TOOL_ROUNDS: i32 = 1 << 5;

const ENC_PROV_OWN_SAMPLING: i32 = 1 << 0;
const ENC_PROV_HAS_MAX_TOKENS: i32 = 1 << 1;
const ENC_PROV_HAS_TEMPERATURE: i32 = 1 << 2;
const ENC_PROV_HAS_TOP_P: i32 = 1 << 3;
const ENC_PROV_HAS_REASONING_EFFORT: i32 = 1 << 4;

const ENC_ASST_HAS_TEMPERATURE: i32 = 1 << 0;

pub type StringConsumerFn = unsafe extern "C" fn(*mut c_void, *const u16, usize, bool) -> i32;
pub type VisitStringFn =
    unsafe extern "C" fn(*mut c_void, usize, StringConsumerFn, *mut c_void) -> i32;

// ─── Shared UTF-16 / Wire / JSON Helpers ────────────────────────────────────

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

/// Convert UTF-16 code units into UTF-8 bytes. Returns `Err(STATUS_FALLBACK)` on any unpaired
/// surrogate or if the input/output exceeds bounds.
fn utf16_to_utf8_strict(units: &[u16], max_bytes: usize) -> Result<Vec<u8>, i32> {
    if units.len() > MAX_INPUT_UNITS || units.len() > max_bytes {
        return Err(STATUS_FALLBACK);
    }
    let mut out = Vec::with_capacity(units.len().min(max_bytes));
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
    Ok(out)
}

/// Exact Kotlin `Char.isWhitespace()` (`Character.isWhitespace(c) || Character.isSpaceChar(c)`).
/// Returns `Err(STATUS_FALLBACK)` on U+180E whose classification varies across Unicode versions.
#[inline]
fn is_kotlin_whitespace(ch: char) -> Result<bool, i32> {
    if ch == '\u{180E}' {
        return Err(STATUS_FALLBACK);
    }
    Ok(matches!(
        ch,
        '\u{0009}'..='\u{000D}'
            | '\u{001C}'..='\u{0020}'
            | '\u{00A0}'
            | '\u{1680}'
            | '\u{2000}'..='\u{200A}'
            | '\u{2028}'
            | '\u{2029}'
            | '\u{202F}'
            | '\u{205F}'
            | '\u{3000}'
    ))
}

#[inline]
fn is_plain_secret_str(value: &str) -> Result<bool, i32> {
    if value.starts_with(SECRET_PREFIX) {
        return Ok(false);
    }
    if value.is_ascii() {
        return Ok(value
            .as_bytes()
            .iter()
            .any(|&b| !matches!(b, 0x09..=0x0D | 0x1C..=0x20)));
    }
    for ch in value.chars() {
        if !is_kotlin_whitespace(ch)? {
            return Ok(true);
        }
    }
    Ok(false)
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
fn push_wire_u16(out: &mut Vec<u8>, v: u16) -> Result<(), i32> {
    push_wire_bytes(out, &v.to_le_bytes())
}

#[inline]
fn push_wire_u32(out: &mut Vec<u8>, v: u32) -> Result<(), i32> {
    push_wire_bytes(out, &v.to_le_bytes())
}

#[inline]
fn push_wire_u64(out: &mut Vec<u8>, v: u64) -> Result<(), i32> {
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

#[inline]
fn push_wire_f32(out: &mut Vec<u8>, v: f32) -> Result<(), i32> {
    push_wire_u32(out, v.to_bits())
}

#[inline]
fn push_wire_f64(out: &mut Vec<u8>, v: f64) -> Result<(), i32> {
    push_wire_u64(out, v.to_bits())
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

// ─── Strict Zero-DOM Serde Primitive Seeds ──────────────────────────────────

struct BoundedIgnoredSeed(usize);

impl<'de> DeserializeSeed<'de> for BoundedIgnoredSeed {
    type Value = ();

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for BoundedIgnoredSeed {
    type Value = ();

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("any JSON value")
    }

    #[inline]
    fn visit_bool<E: de::Error>(self, _: bool) -> Result<(), E> {
        Ok(())
    }

    #[inline]
    fn visit_i64<E: de::Error>(self, _: i64) -> Result<(), E> {
        Ok(())
    }

    #[inline]
    fn visit_u64<E: de::Error>(self, _: u64) -> Result<(), E> {
        Ok(())
    }

    #[inline]
    fn visit_f64<E: de::Error>(self, _: f64) -> Result<(), E> {
        Ok(())
    }

    #[inline]
    fn visit_str<E: de::Error>(self, _: &str) -> Result<(), E> {
        Ok(())
    }

    #[inline]
    fn visit_borrowed_str<E: de::Error>(self, _: &'de str) -> Result<(), E> {
        Ok(())
    }

    #[inline]
    fn visit_unit<E: de::Error>(self) -> Result<(), E> {
        Ok(())
    }

    #[inline]
    fn visit_none<E: de::Error>(self) -> Result<(), E> {
        Ok(())
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<(), A::Error> {
        if self.0 == 0 {
            return Err(de::Error::custom("recursion limit exceeded"));
        }
        while seq
            .next_element_seed(BoundedIgnoredSeed(self.0 - 1))?
            .is_some()
        {}
        Ok(())
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<(), A::Error> {
        if self.0 == 0 {
            return Err(de::Error::custom("recursion limit exceeded"));
        }
        while map.next_key_seed(CowStrSeed)?.is_some() {
            map.next_value_seed(BoundedIgnoredSeed(self.0 - 1))?;
        }
        Ok(())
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

struct OptStrictI32Seed;

impl<'de> DeserializeSeed<'de> for OptStrictI32Seed {
    type Value = Option<i32>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_option(self)
    }
}

impl<'de> Visitor<'de> for OptStrictI32Seed {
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

fn parse_raw_finite_f64(raw: &RawValue) -> Option<f64> {
    let s = raw.get();
    let first = *s.as_bytes().first()?;
    if !matches!(first, b'-' | b'0'..=b'9') {
        return None;
    }
    let v = s.parse::<f64>().ok()?;
    if v.is_finite() { Some(v) } else { None }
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

struct StrictF64Seed;

impl<'de> DeserializeSeed<'de> for StrictF64Seed {
    type Value = f64;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        let raw: &'de RawValue = serde::Deserialize::deserialize(deserializer)?;
        parse_raw_finite_f64(raw).ok_or_else(|| de::Error::custom("invalid f64"))
    }
}

struct OptStrictF64Seed;

impl<'de> DeserializeSeed<'de> for OptStrictF64Seed {
    type Value = Option<f64>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_option(self)
    }
}

impl<'de> Visitor<'de> for OptStrictF64Seed {
    type Value = Option<f64>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("optional f64")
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
        StrictF64Seed.deserialize(deserializer).map(Some)
    }
}

struct StrictF32Seed;

impl<'de> DeserializeSeed<'de> for StrictF32Seed {
    type Value = f32;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        let raw: &'de RawValue = serde::Deserialize::deserialize(deserializer)?;
        parse_raw_finite_f32(raw).ok_or_else(|| de::Error::custom("invalid f32"))
    }
}

struct OptStrictF32Seed;

impl<'de> DeserializeSeed<'de> for OptStrictF32Seed {
    type Value = Option<f32>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_option(self)
    }
}

impl<'de> Visitor<'de> for OptStrictF32Seed {
    type Value = Option<f32>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("optional f32")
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
        StrictF32Seed.deserialize(deserializer).map(Some)
    }
}

struct ApprovalModeSeed;

impl<'de> DeserializeSeed<'de> for ApprovalModeSeed {
    type Value = u8;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        let s = CowStrSeed.deserialize(deserializer)?;
        match s.as_ref() {
            "AUTO" => Ok(APPROVAL_AUTO),
            "ASK" => Ok(APPROVAL_ASK),
            "DENY" => Ok(APPROVAL_DENY),
            _ => Err(de::Error::custom("unknown ApprovalMode")),
        }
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
        ApprovalModeSeed.deserialize(deserializer).map(Some)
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

struct OptStringVecSeed;

impl<'de> DeserializeSeed<'de> for OptStringVecSeed {
    type Value = Option<Vec<Cow<'de, str>>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_option(self)
    }
}

impl<'de> Visitor<'de> for OptStringVecSeed {
    type Value = Option<Vec<Cow<'de, str>>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("optional string array")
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
        StringVecSeed.deserialize(deserializer).map(Some)
    }
}

struct StringMapSeed;

impl<'de> DeserializeSeed<'de> for StringMapSeed {
    type Value = Vec<(Cow<'de, str>, Cow<'de, str>)>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for StringMapSeed {
    type Value = Vec<(Cow<'de, str>, Cow<'de, str>)>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("string map")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let cap = map.size_hint().unwrap_or(0).min(16);
        let mut entries = Vec::with_capacity(cap);
        let mut seen: HashSet<Cow<'de, str>> = HashSet::with_capacity(cap);
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            if entries.len() >= MAX_COLLECTION_ITEMS {
                return Err(de::Error::custom("string map exceeds limit"));
            }
            if !seen.insert(key.clone()) {
                return Err(de::Error::custom("duplicate key"));
            }
            let value = map.next_value_seed(CowStrSeed)?;
            entries.push((key, value));
        }
        Ok(entries)
    }
}

struct StringIntMapSeed;

impl<'de> DeserializeSeed<'de> for StringIntMapSeed {
    type Value = Vec<(Cow<'de, str>, i32)>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for StringIntMapSeed {
    type Value = Vec<(Cow<'de, str>, i32)>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("string-to-int map")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let cap = map.size_hint().unwrap_or(0).min(16);
        let mut entries = Vec::with_capacity(cap);
        let mut seen: HashSet<Cow<'de, str>> = HashSet::with_capacity(cap);
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            if entries.len() >= MAX_COLLECTION_ITEMS {
                return Err(de::Error::custom("int map exceeds limit"));
            }
            if !seen.insert(key.clone()) {
                return Err(de::Error::custom("duplicate key"));
            }
            let value = map.next_value_seed(StrictI32Seed)?;
            entries.push((key, value));
        }
        Ok(entries)
    }
}

struct AllowedActionsMapSeed;

impl<'de> DeserializeSeed<'de> for AllowedActionsMapSeed {
    type Value = Vec<(Cow<'de, str>, Vec<Cow<'de, str>>)>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for AllowedActionsMapSeed {
    type Value = Vec<(Cow<'de, str>, Vec<Cow<'de, str>>)>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("string-to-string-list map")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let cap = map.size_hint().unwrap_or(0).min(16);
        let mut entries = Vec::with_capacity(cap);
        let mut seen: HashSet<Cow<'de, str>> = HashSet::with_capacity(cap);
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            if entries.len() >= MAX_COLLECTION_ITEMS {
                return Err(de::Error::custom("allowedActions map exceeds limit"));
            }
            if !seen.insert(key.clone()) {
                return Err(de::Error::custom("duplicate key"));
            }
            let value = map.next_value_seed(StringVecSeed)?;
            entries.push((key, value));
        }
        Ok(entries)
    }
}

// ─── 1. Startup Zero-DOM `hasPlainSecret` Scanner ───────────────────────────

struct SecretScanState {
    found_plain: bool,
    fallback: bool,
}

struct SecretHeaderMapSeed<'a> {
    state: &'a mut SecretScanState,
}

impl<'de> DeserializeSeed<'de> for SecretHeaderMapSeed<'_> {
    type Value = ();

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for SecretHeaderMapSeed<'_> {
    type Value = ();

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("requestHeaders map")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<(), A::Error> {
        let cap = map.size_hint().unwrap_or(0).min(16);
        let mut seen: HashSet<Cow<'de, str>> = HashSet::with_capacity(cap);
        let mut count = 0usize;
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            if count >= MAX_COLLECTION_ITEMS {
                return Err(de::Error::custom("requestHeaders exceeds limit"));
            }
            if !seen.insert(key) {
                return Err(de::Error::custom("duplicate requestHeaders key"));
            }
            count += 1;
            let value = map.next_value_seed(CowStrSeed)?;
            match is_plain_secret_str(value.as_ref()) {
                Ok(true) => self.state.found_plain = true,
                Ok(false) => {}
                Err(_) => self.state.fallback = true,
            }
        }
        Ok(())
    }
}

struct SecretProviderSeed<'a> {
    state: &'a mut SecretScanState,
}

impl<'de> DeserializeSeed<'de> for SecretProviderSeed<'_> {
    type Value = ();

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for SecretProviderSeed<'_> {
    type Value = ();

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ProviderConfig object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<(), A::Error> {
        let mut seen = 0u8;
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "apiKey" => {
                    if seen & 1 != 0 {
                        return Err(de::Error::custom("duplicate provider.apiKey"));
                    }
                    seen |= 1;
                    let value = map.next_value_seed(CowStrSeed)?;
                    match is_plain_secret_str(value.as_ref()) {
                        Ok(true) => self.state.found_plain = true,
                        Ok(false) => {}
                        Err(_) => self.state.fallback = true,
                    }
                }
                _ => {
                    map.next_value_seed(BoundedIgnoredSeed(128))?;
                }
            }
        }
        Ok(())
    }
}

struct SecretProvidersSeqSeed<'a> {
    state: &'a mut SecretScanState,
}

impl<'de> DeserializeSeed<'de> for SecretProvidersSeqSeed<'_> {
    type Value = ();

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for SecretProvidersSeqSeed<'_> {
    type Value = ();

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("providers array")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<(), A::Error> {
        let mut count = 0usize;
        while seq
            .next_element_seed(SecretProviderSeed { state: self.state })?
            .is_some()
        {
            count += 1;
            if count > MAX_COLLECTION_ITEMS {
                return Err(de::Error::custom("providers exceeds limit"));
            }
        }
        Ok(())
    }
}

struct HasPlainSecretSeed<'a> {
    state: &'a mut SecretScanState,
}

impl<'de> DeserializeSeed<'de> for HasPlainSecretSeed<'_> {
    type Value = ();

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for HasPlainSecretSeed<'_> {
    type Value = ();

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("AppSettings object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<(), A::Error> {
        let mut seen = 0u8;
        macro_rules! mark {
            ($bit:expr) => {{
                let mask = 1u8 << $bit;
                if seen & mask != 0 {
                    return Err(de::Error::custom("duplicate secret key"));
                }
                seen |= mask;
            }};
        }
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "apiKey" => {
                    mark!(0);
                    let value = map.next_value_seed(CowStrSeed)?;
                    match is_plain_secret_str(value.as_ref()) {
                        Ok(true) => self.state.found_plain = true,
                        Ok(false) => {}
                        Err(_) => self.state.fallback = true,
                    }
                }
                "searchApiKey" => {
                    mark!(1);
                    let value = map.next_value_seed(CowStrSeed)?;
                    match is_plain_secret_str(value.as_ref()) {
                        Ok(true) => self.state.found_plain = true,
                        Ok(false) => {}
                        Err(_) => self.state.fallback = true,
                    }
                }
                "asrApiKey" => {
                    mark!(2);
                    let value = map.next_value_seed(CowStrSeed)?;
                    match is_plain_secret_str(value.as_ref()) {
                        Ok(true) => self.state.found_plain = true,
                        Ok(false) => {}
                        Err(_) => self.state.fallback = true,
                    }
                }
                "requestHeaders" => {
                    mark!(3);
                    map.next_value_seed(SecretHeaderMapSeed { state: self.state })?;
                }
                "providers" => {
                    mark!(4);
                    map.next_value_seed(SecretProvidersSeqSeed { state: self.state })?;
                }
                _ => {
                    map.next_value_seed(BoundedIgnoredSeed(128))?;
                }
            }
        }
        Ok(())
    }
}

fn scan_has_plain_secret_utf8(bytes: &[u8]) -> i32 {
    if bytes.is_empty() || bytes.len() > MAX_INPUT_UTF8_BYTES || contains_surrogate_escape(bytes) {
        return STATUS_FALLBACK;
    }
    let Ok(text) = std::str::from_utf8(bytes) else {
        return STATUS_FALLBACK;
    };
    let mut state = SecretScanState {
        found_plain: false,
        fallback: false,
    };
    let mut de = serde_json::Deserializer::from_str(text);
    if (HasPlainSecretSeed { state: &mut state })
        .deserialize(&mut de)
        .is_err()
        || de.end().is_err()
    {
        return STATUS_FALLBACK;
    }
    if state.fallback {
        return STATUS_FALLBACK;
    }
    if !state.found_plain {
        // Guaranteed parity with Kotlin: all 5 secret fields are blank/encrypted (and defaults are
        // blank), so Kotlin returns `false` whether remaining fields succeed or fail deserialization.
        return SECRET_SCAN_NONE;
    }
    // A plain secret was found. Validate full `AppSettings` schema so malformed sibling fields
    // (where Kotlin's `decodeCoreObject` returns null -> `false`) or coerced enums fall back cleanly.
    let mut de_full = serde_json::Deserializer::from_str(text);
    if AppSettingsSeed.deserialize(&mut de_full).is_err() || de_full.end().is_err() {
        return STATUS_FALLBACK;
    }
    SECRET_SCAN_FOUND
}

// ─── 2. Full `AppSettings` Zero-DOM Decode ──────────────────────────────────

struct SubagentModelWire<'de> {
    provider_id: Cow<'de, str>,
    model: Cow<'de, str>,
}

struct SubagentModelSeed;

impl<'de> DeserializeSeed<'de> for SubagentModelSeed {
    type Value = SubagentModelWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for SubagentModelSeed {
    type Value = SubagentModelWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("SubagentModelSelection object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut provider_id: Option<Cow<'de, str>> = None;
        let mut model: Option<Cow<'de, str>> = None;
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "providerId" => {
                    if seen & 1 != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1;
                    provider_id = Some(map.next_value_seed(CowStrSeed)?);
                }
                "model" => {
                    if seen & 2 != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 2;
                    model = Some(map.next_value_seed(CowStrSeed)?);
                }
                _ => {
                    map.next_value_seed(BoundedIgnoredSeed(128))?;
                }
            }
        }
        let (Some(provider_id), Some(model)) = (provider_id, model) else {
            return Err(de::Error::custom("missing required SubagentModelSelection field"));
        };
        Ok(SubagentModelWire { provider_id, model })
    }
}

struct OptSubagentModelSeed;

impl<'de> DeserializeSeed<'de> for OptSubagentModelSeed {
    type Value = Option<SubagentModelWire<'de>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_option(self)
    }
}

impl<'de> Visitor<'de> for OptSubagentModelSeed {
    type Value = Option<SubagentModelWire<'de>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("optional SubagentModelSelection")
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
        SubagentModelSeed.deserialize(deserializer).map(Some)
    }
}

struct ProviderConfigWire<'de> {
    id: Cow<'de, str>,
    name: Cow<'de, str>,
    base_url: Cow<'de, str>,
    api_key: Cow<'de, str>,
    models: Vec<Cow<'de, str>>,
    enabled: Vec<Cow<'de, str>>,
    temperature: Option<f64>,
    top_p: Option<f32>,
    max_tokens: Option<i32>,
    reasoning_effort: Option<Cow<'de, str>>,
    own_sampling: bool,
    aliases: Vec<(Cow<'de, str>, Cow<'de, str>)>,
    protocol: Cow<'de, str>,
}

struct ProviderConfigSeed;

impl<'de> DeserializeSeed<'de> for ProviderConfigSeed {
    type Value = ProviderConfigWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ProviderConfigSeed {
    type Value = ProviderConfigWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ProviderConfig object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u16;
        let mut id: Option<Cow<'de, str>> = None;
        let mut name: Cow<'de, str> = Cow::Borrowed("");
        let mut base_url: Cow<'de, str> = Cow::Borrowed("");
        let mut api_key: Cow<'de, str> = Cow::Borrowed("");
        let mut models: Vec<Cow<'de, str>> = Vec::new();
        let mut enabled: Vec<Cow<'de, str>> = Vec::new();
        let mut temperature: Option<f64> = None;
        let mut top_p: Option<f32> = None;
        let mut max_tokens: Option<i32> = None;
        let mut reasoning_effort: Option<Cow<'de, str>> = None;
        let mut own_sampling = false;
        let mut aliases: Vec<(Cow<'de, str>, Cow<'de, str>)> = Vec::new();
        let mut protocol: Cow<'de, str> = Cow::Borrowed("");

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
                    name = map.next_value_seed(CowStrSeed)?;
                }
                "baseUrl" => {
                    mark!(2);
                    base_url = map.next_value_seed(CowStrSeed)?;
                }
                "apiKey" => {
                    mark!(3);
                    api_key = map.next_value_seed(CowStrSeed)?;
                }
                "models" => {
                    mark!(4);
                    models = map.next_value_seed(StringVecSeed)?;
                }
                "enabled" => {
                    mark!(5);
                    enabled = map.next_value_seed(StringVecSeed)?;
                }
                "temperature" => {
                    mark!(6);
                    temperature = map.next_value_seed(OptStrictF64Seed)?;
                }
                "topP" => {
                    mark!(7);
                    top_p = map.next_value_seed(OptStrictF32Seed)?;
                }
                "maxTokens" => {
                    mark!(8);
                    max_tokens = map.next_value_seed(OptStrictI32Seed)?;
                }
                "reasoningEffort" => {
                    mark!(9);
                    reasoning_effort = map.next_value_seed(OptCowStrSeed)?;
                }
                "ownSampling" => {
                    mark!(10);
                    own_sampling = map.next_value_seed(StrictBoolSeed)?;
                }
                "aliases" => {
                    mark!(11);
                    aliases = map.next_value_seed(StringMapSeed)?;
                }
                "protocol" => {
                    mark!(12);
                    protocol = map.next_value_seed(CowStrSeed)?;
                }
                _ => {
                    map.next_value_seed(BoundedIgnoredSeed(128))?;
                }
            }
        }

        let Some(id) = id else {
            return Err(de::Error::custom("missing required ProviderConfig.id"));
        };
        Ok(ProviderConfigWire {
            id,
            name,
            base_url,
            api_key,
            models,
            enabled,
            temperature,
            top_p,
            max_tokens,
            reasoning_effort,
            own_sampling,
            aliases,
            protocol,
        })
    }
}

struct ProviderListSeed;

impl<'de> DeserializeSeed<'de> for ProviderListSeed {
    type Value = Vec<ProviderConfigWire<'de>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for ProviderListSeed {
    type Value = Vec<ProviderConfigWire<'de>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ProviderConfig array")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        let mut items = Vec::with_capacity(seq.size_hint().unwrap_or(0).min(8));
        while let Some(item) = seq.next_element_seed(ProviderConfigSeed)? {
            if items.len() >= MAX_COLLECTION_ITEMS {
                return Err(de::Error::custom("providers exceeds limit"));
            }
            items.push(item);
        }
        Ok(items)
    }
}

struct AssistantWire<'de> {
    id: Cow<'de, str>,
    name: Cow<'de, str>,
    avatar: Cow<'de, str>,
    avatar_path: Cow<'de, str>,
    description: Cow<'de, str>,
    system_prompt: Cow<'de, str>,
    provider_id: Cow<'de, str>,
    model: Cow<'de, str>,
    temperature: Option<f64>,
    disabled_tools: Vec<Cow<'de, str>>,
    created_at: i64,
}

struct AssistantSeed;

impl<'de> DeserializeSeed<'de> for AssistantSeed {
    type Value = AssistantWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for AssistantSeed {
    type Value = AssistantWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("Assistant object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u16;
        let mut id: Option<Cow<'de, str>> = None;
        let mut name: Cow<'de, str> = Cow::Borrowed(DEFAULT_ASSISTANT_NAME);
        let mut avatar: Cow<'de, str> = Cow::Borrowed("");
        let mut avatar_path: Cow<'de, str> = Cow::Borrowed("");
        let mut description: Cow<'de, str> = Cow::Borrowed("");
        let mut system_prompt: Cow<'de, str> = Cow::Borrowed("");
        let mut provider_id: Cow<'de, str> = Cow::Borrowed("");
        let mut model: Cow<'de, str> = Cow::Borrowed("");
        let mut temperature: Option<f64> = None;
        let mut disabled_tools: Vec<Cow<'de, str>> = Vec::new();
        let mut created_at: Option<i64> = None;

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
                    name = map.next_value_seed(CowStrSeed)?;
                }
                "avatar" => {
                    mark!(2);
                    avatar = map.next_value_seed(CowStrSeed)?;
                }
                "avatarPath" => {
                    mark!(3);
                    avatar_path = map.next_value_seed(CowStrSeed)?;
                }
                "description" => {
                    mark!(4);
                    description = map.next_value_seed(CowStrSeed)?;
                }
                "systemPrompt" => {
                    mark!(5);
                    system_prompt = map.next_value_seed(CowStrSeed)?;
                }
                "providerId" => {
                    mark!(6);
                    provider_id = map.next_value_seed(CowStrSeed)?;
                }
                "model" => {
                    mark!(7);
                    model = map.next_value_seed(CowStrSeed)?;
                }
                "temperature" => {
                    mark!(8);
                    temperature = map.next_value_seed(OptStrictF64Seed)?;
                }
                "disabledTools" => {
                    mark!(9);
                    disabled_tools = map.next_value_seed(StringVecSeed)?;
                }
                "createdAt" => {
                    mark!(10);
                    created_at = Some(map.next_value_seed(StrictI64Seed)?);
                }
                _ => {
                    map.next_value_seed(BoundedIgnoredSeed(128))?;
                }
            }
        }

        let Some(id) = id else {
            return Err(de::Error::custom("missing required Assistant.id"));
        };
        // Assistant.createdAt defaults to System.currentTimeMillis() in Kotlin: must fall back when omitted.
        let Some(created_at) = created_at else {
            return Err(de::Error::custom("missing dynamic Assistant.createdAt"));
        };
        Ok(AssistantWire {
            id,
            name,
            avatar,
            avatar_path,
            description,
            system_prompt,
            provider_id,
            model,
            temperature,
            disabled_tools,
            created_at,
        })
    }
}

struct AssistantListSeed;

impl<'de> DeserializeSeed<'de> for AssistantListSeed {
    type Value = Vec<AssistantWire<'de>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for AssistantListSeed {
    type Value = Vec<AssistantWire<'de>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("Assistant array")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        let mut items = Vec::with_capacity(seq.size_hint().unwrap_or(0).min(8));
        while let Some(item) = seq.next_element_seed(AssistantSeed)? {
            if items.len() >= MAX_COLLECTION_ITEMS {
                return Err(de::Error::custom("assistants exceeds limit"));
            }
            items.push(item);
        }
        Ok(items)
    }
}

struct SubagentProfileWire<'de> {
    id: Cow<'de, str>,
    name: Cow<'de, str>,
    assistant_id: Cow<'de, str>,
    model: Option<SubagentModelWire<'de>>,
    approval_mode: Option<u8>,
    allowed_tools: Option<Vec<Cow<'de, str>>>,
    allowed_actions: Vec<(Cow<'de, str>, Vec<Cow<'de, str>>)>,
    max_tool_rounds: Option<i32>,
    timeout_seconds: i32,
    extra_instructions: Cow<'de, str>,
}

struct SubagentProfileSeed;

impl<'de> DeserializeSeed<'de> for SubagentProfileSeed {
    type Value = SubagentProfileWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for SubagentProfileSeed {
    type Value = SubagentProfileWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("SubagentProfile object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u16;
        let mut id: Option<Cow<'de, str>> = None;
        let mut name: Cow<'de, str> = Cow::Borrowed(DEFAULT_PROFILE_NAME);
        let mut assistant_id: Cow<'de, str> = Cow::Borrowed("");
        let mut model: Option<SubagentModelWire<'de>> = None;
        let mut approval_mode: Option<u8> = None;
        let mut allowed_tools: Option<Vec<Cow<'de, str>>> = None;
        let mut allowed_actions: Vec<(Cow<'de, str>, Vec<Cow<'de, str>>)> = Vec::new();
        let mut max_tool_rounds: Option<i32> = None;
        let mut timeout_seconds = 0i32;
        let mut extra_instructions: Cow<'de, str> = Cow::Borrowed("");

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
                    name = map.next_value_seed(CowStrSeed)?;
                }
                "assistantId" => {
                    mark!(2);
                    assistant_id = map.next_value_seed(CowStrSeed)?;
                }
                "model" => {
                    mark!(3);
                    model = map.next_value_seed(OptSubagentModelSeed)?;
                }
                "approvalMode" => {
                    mark!(4);
                    approval_mode = map.next_value_seed(OptApprovalModeSeed)?;
                }
                "allowedTools" => {
                    mark!(5);
                    allowed_tools = map.next_value_seed(OptStringVecSeed)?;
                }
                "allowedActions" => {
                    mark!(6);
                    allowed_actions = map.next_value_seed(AllowedActionsMapSeed)?;
                }
                "maxToolRounds" => {
                    mark!(7);
                    max_tool_rounds = map.next_value_seed(OptStrictI32Seed)?;
                }
                "timeoutSeconds" => {
                    mark!(8);
                    timeout_seconds = map.next_value_seed(StrictI32Seed)?;
                }
                "extraInstructions" => {
                    mark!(9);
                    extra_instructions = map.next_value_seed(CowStrSeed)?;
                }
                _ => {
                    map.next_value_seed(BoundedIgnoredSeed(128))?;
                }
            }
        }

        let Some(id) = id else {
            return Err(de::Error::custom("missing required SubagentProfile.id"));
        };
        Ok(SubagentProfileWire {
            id,
            name,
            assistant_id,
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

struct SubagentProfileListSeed;

impl<'de> DeserializeSeed<'de> for SubagentProfileListSeed {
    type Value = Vec<SubagentProfileWire<'de>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for SubagentProfileListSeed {
    type Value = Vec<SubagentProfileWire<'de>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("SubagentProfile array")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        let mut items = Vec::with_capacity(seq.size_hint().unwrap_or(0).min(8));
        while let Some(item) = seq.next_element_seed(SubagentProfileSeed)? {
            if items.len() >= MAX_COLLECTION_ITEMS {
                return Err(de::Error::custom("subagentProfiles exceeds limit"));
            }
            items.push(item);
        }
        Ok(items)
    }
}

struct AppSettingsWire<'de> {
    base_url: Cow<'de, str>,
    api_key: Cow<'de, str>,
    model: Cow<'de, str>,
    temperature: f64,
    send_temperature: bool,
    send_top_p: bool,
    max_tokens: i32,
    top_p: f32,
    reasoning_effort: Cow<'de, str>,
    protocol: Cow<'de, str>,
    model_contexts: Vec<(Cow<'de, str>, i32)>,
    model_max_tokens: Vec<(Cow<'de, str>, i32)>,
    request_headers: Vec<(Cow<'de, str>, Cow<'de, str>)>,
    max_tool_rounds: i32,
    tool_parallel: i32,
    subagents_enabled: bool,
    subagent_parallelism: i32,
    subagent_model: Option<SubagentModelWire<'de>>,
    subagent_profiles: Vec<SubagentProfileWire<'de>>,
    default_subagent_profile_id: Cow<'de, str>,
    steer_mode: i32,
    auto_compress: bool,
    inject_memory: bool,
    inject_profile: bool,
    retry_on_failure: bool,
    retry_max_attempts: i32,
    retry_delay_seconds: i32,
    approval_mode: u8,
    system_prompt: Cow<'de, str>,
    ui_theme: i32,
    miuix_glass: bool,
    palette_mode: i32,
    theme_mode: i32,
    keep_screen_on: bool,
    image_input: bool,
    allow_insecure_tls: bool,
    search_endpoint: Cow<'de, str>,
    search_api_key: Cow<'de, str>,
    speak_replies: bool,
    voice_input: bool,
    asr_model: Cow<'de, str>,
    asr_base_url: Cow<'de, str>,
    asr_api_key: Cow<'de, str>,
    asr_path: Cow<'de, str>,
    show_reasoning: bool,
    banner_seconds: i32,
    providers: Vec<ProviderConfigWire<'de>>,
    providers_initialized: bool,
    assistants: Vec<AssistantWire<'de>>,
    active_assistant_id: Cow<'de, str>,
    root_available: bool,
    root_checked_at: i64,
    always_allowed_tools: Vec<Cow<'de, str>>,
    always_denied_tools: Vec<Cow<'de, str>>,
    auto_follow: bool,
    floating_console: bool,
    console_while_running: bool,
    console_width_dp: i32,
    console_height_dp: i32,
    font_preset: i32,
    font_scale: i32,
    bubble_width: i32,
    assistant_card: bool,
    flat_padding: i32,
    corner_scale: i32,
    show_timestamps: bool,
    edge_light: bool,
    edge_light_in_foreground: bool,
    ui_automation_prompt: bool,
    ui_automation_prompt_in_foreground: bool,
    typewriter: bool,
    onboarding_seen: bool,
    expand_tools: bool,
    expand_reasoning: bool,
    reasoning_height: i32,
    preferred_capability: Cow<'de, str>,
    compress_at_percent: i32,
    auto_profile: bool,
    profile_every_turns: i32,
    follow_reasoning: bool,
    enter_key_sends: bool,
    work_step_detail: i32,
}

impl Default for AppSettingsWire<'_> {
    fn default() -> Self {
        Self {
            base_url: Cow::Borrowed(DEFAULT_BASE_URL),
            api_key: Cow::Borrowed(""),
            model: Cow::Borrowed(""),
            temperature: 0.6,
            send_temperature: false,
            send_top_p: false,
            max_tokens: 0,
            top_p: 1.0,
            reasoning_effort: Cow::Borrowed(""),
            protocol: Cow::Borrowed(""),
            model_contexts: Vec::new(),
            model_max_tokens: Vec::new(),
            request_headers: Vec::new(),
            max_tool_rounds: 0,
            tool_parallel: 1,
            subagents_enabled: true,
            subagent_parallelism: 2,
            subagent_model: None,
            subagent_profiles: Vec::new(),
            default_subagent_profile_id: Cow::Borrowed(""),
            steer_mode: 0,
            auto_compress: true,
            inject_memory: true,
            inject_profile: true,
            retry_on_failure: true,
            retry_max_attempts: 2,
            retry_delay_seconds: 5,
            approval_mode: APPROVAL_ASK,
            system_prompt: Cow::Borrowed(DEFAULT_SYSTEM_PROMPT),
            ui_theme: 0,
            miuix_glass: false,
            palette_mode: 2,
            theme_mode: 0,
            keep_screen_on: false,
            image_input: false,
            allow_insecure_tls: false,
            search_endpoint: Cow::Borrowed(""),
            search_api_key: Cow::Borrowed(""),
            speak_replies: false,
            voice_input: false,
            asr_model: Cow::Borrowed(""),
            asr_base_url: Cow::Borrowed(""),
            asr_api_key: Cow::Borrowed(""),
            asr_path: Cow::Borrowed(DEFAULT_ASR_PATH),
            show_reasoning: true,
            banner_seconds: 10,
            providers: Vec::new(),
            providers_initialized: false,
            assistants: Vec::new(),
            active_assistant_id: Cow::Borrowed(""),
            root_available: false,
            root_checked_at: 0,
            always_allowed_tools: Vec::new(),
            always_denied_tools: Vec::new(),
            auto_follow: true,
            floating_console: false,
            console_while_running: true,
            console_width_dp: 0,
            console_height_dp: 0,
            font_preset: 1,
            font_scale: 1,
            bubble_width: 1,
            assistant_card: false,
            flat_padding: 0,
            corner_scale: 1,
            show_timestamps: true,
            edge_light: true,
            edge_light_in_foreground: true,
            ui_automation_prompt: true,
            ui_automation_prompt_in_foreground: true,
            typewriter: true,
            onboarding_seen: false,
            expand_tools: false,
            expand_reasoning: false,
            reasoning_height: 180,
            preferred_capability: Cow::Borrowed(""),
            compress_at_percent: 80,
            auto_profile: true,
            profile_every_turns: 8,
            follow_reasoning: true,
            enter_key_sends: true,
            work_step_detail: 1,
        }
    }
}

struct AppSettingsSeed;

impl<'de> DeserializeSeed<'de> for AppSettingsSeed {
    type Value = AppSettingsWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for AppSettingsSeed {
    type Value = AppSettingsWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("AppSettings object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u128;
        let mut s = AppSettingsWire::default();

        macro_rules! mark {
            ($bit:expr) => {{
                let mask: u128 = 1u128 << $bit;
                if seen & mask != 0 {
                    return Err(de::Error::custom("duplicate key"));
                }
                seen |= mask;
            }};
        }

        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "baseUrl" => {
                    mark!(0);
                    s.base_url = map.next_value_seed(CowStrSeed)?;
                }
                "apiKey" => {
                    mark!(1);
                    s.api_key = map.next_value_seed(CowStrSeed)?;
                }
                "model" => {
                    mark!(2);
                    s.model = map.next_value_seed(CowStrSeed)?;
                }
                "temperature" => {
                    mark!(3);
                    s.temperature = map.next_value_seed(StrictF64Seed)?;
                }
                "sendTemperature" => {
                    mark!(4);
                    s.send_temperature = map.next_value_seed(StrictBoolSeed)?;
                }
                "sendTopP" => {
                    mark!(5);
                    s.send_top_p = map.next_value_seed(StrictBoolSeed)?;
                }
                "maxTokens" => {
                    mark!(6);
                    s.max_tokens = map.next_value_seed(StrictI32Seed)?;
                }
                "topP" => {
                    mark!(7);
                    s.top_p = map.next_value_seed(StrictF32Seed)?;
                }
                "reasoningEffort" => {
                    mark!(8);
                    s.reasoning_effort = map.next_value_seed(CowStrSeed)?;
                }
                "protocol" => {
                    mark!(9);
                    s.protocol = map.next_value_seed(CowStrSeed)?;
                }
                "modelContexts" => {
                    mark!(10);
                    s.model_contexts = map.next_value_seed(StringIntMapSeed)?;
                }
                "modelMaxTokens" => {
                    mark!(11);
                    s.model_max_tokens = map.next_value_seed(StringIntMapSeed)?;
                }
                "requestHeaders" => {
                    mark!(12);
                    s.request_headers = map.next_value_seed(StringMapSeed)?;
                }
                "maxToolRounds" => {
                    mark!(13);
                    s.max_tool_rounds = map.next_value_seed(StrictI32Seed)?;
                }
                "toolParallel" => {
                    mark!(14);
                    s.tool_parallel = map.next_value_seed(StrictI32Seed)?;
                }
                "subagentsEnabled" => {
                    mark!(15);
                    s.subagents_enabled = map.next_value_seed(StrictBoolSeed)?;
                }
                "subagentParallelism" => {
                    mark!(16);
                    s.subagent_parallelism = map.next_value_seed(StrictI32Seed)?;
                }
                "subagentModel" => {
                    mark!(17);
                    s.subagent_model = map.next_value_seed(OptSubagentModelSeed)?;
                }
                "subagentProfiles" => {
                    mark!(18);
                    s.subagent_profiles = map.next_value_seed(SubagentProfileListSeed)?;
                }
                "defaultSubagentProfileId" => {
                    mark!(19);
                    s.default_subagent_profile_id = map.next_value_seed(CowStrSeed)?;
                }
                "steerMode" => {
                    mark!(20);
                    s.steer_mode = map.next_value_seed(StrictI32Seed)?;
                }
                "autoCompress" => {
                    mark!(21);
                    s.auto_compress = map.next_value_seed(StrictBoolSeed)?;
                }
                "injectMemory" => {
                    mark!(22);
                    s.inject_memory = map.next_value_seed(StrictBoolSeed)?;
                }
                "injectProfile" => {
                    mark!(23);
                    s.inject_profile = map.next_value_seed(StrictBoolSeed)?;
                }
                "retryOnFailure" => {
                    mark!(24);
                    s.retry_on_failure = map.next_value_seed(StrictBoolSeed)?;
                }
                "retryMaxAttempts" => {
                    mark!(25);
                    s.retry_max_attempts = map.next_value_seed(StrictI32Seed)?;
                }
                "retryDelaySeconds" => {
                    mark!(26);
                    s.retry_delay_seconds = map.next_value_seed(StrictI32Seed)?;
                }
                "approvalMode" => {
                    mark!(27);
                    s.approval_mode = map.next_value_seed(ApprovalModeSeed)?;
                }
                "systemPrompt" => {
                    mark!(28);
                    s.system_prompt = map.next_value_seed(CowStrSeed)?;
                }
                "uiTheme" => {
                    mark!(29);
                    s.ui_theme = map.next_value_seed(StrictI32Seed)?;
                }
                "miuixGlass" => {
                    mark!(30);
                    s.miuix_glass = map.next_value_seed(StrictBoolSeed)?;
                }
                "paletteMode" => {
                    mark!(31);
                    s.palette_mode = map.next_value_seed(StrictI32Seed)?;
                }
                "themeMode" => {
                    mark!(32);
                    s.theme_mode = map.next_value_seed(StrictI32Seed)?;
                }
                "keepScreenOn" => {
                    mark!(33);
                    s.keep_screen_on = map.next_value_seed(StrictBoolSeed)?;
                }
                "imageInput" => {
                    mark!(34);
                    s.image_input = map.next_value_seed(StrictBoolSeed)?;
                }
                "allowInsecureTls" => {
                    mark!(35);
                    s.allow_insecure_tls = map.next_value_seed(StrictBoolSeed)?;
                }
                "searchEndpoint" => {
                    mark!(36);
                    s.search_endpoint = map.next_value_seed(CowStrSeed)?;
                }
                "searchApiKey" => {
                    mark!(37);
                    s.search_api_key = map.next_value_seed(CowStrSeed)?;
                }
                "speakReplies" => {
                    mark!(38);
                    s.speak_replies = map.next_value_seed(StrictBoolSeed)?;
                }
                "voiceInput" => {
                    mark!(39);
                    s.voice_input = map.next_value_seed(StrictBoolSeed)?;
                }
                "asrModel" => {
                    mark!(40);
                    s.asr_model = map.next_value_seed(CowStrSeed)?;
                }
                "asrBaseUrl" => {
                    mark!(41);
                    s.asr_base_url = map.next_value_seed(CowStrSeed)?;
                }
                "asrApiKey" => {
                    mark!(42);
                    s.asr_api_key = map.next_value_seed(CowStrSeed)?;
                }
                "asrPath" => {
                    mark!(43);
                    s.asr_path = map.next_value_seed(CowStrSeed)?;
                }
                "showReasoning" => {
                    mark!(44);
                    s.show_reasoning = map.next_value_seed(StrictBoolSeed)?;
                }
                "bannerSeconds" => {
                    mark!(45);
                    s.banner_seconds = map.next_value_seed(StrictI32Seed)?;
                }
                "providers" => {
                    mark!(46);
                    s.providers = map.next_value_seed(ProviderListSeed)?;
                }
                "providersInitialized" => {
                    mark!(47);
                    s.providers_initialized = map.next_value_seed(StrictBoolSeed)?;
                }
                "assistants" => {
                    mark!(48);
                    s.assistants = map.next_value_seed(AssistantListSeed)?;
                }
                "activeAssistantId" => {
                    mark!(49);
                    s.active_assistant_id = map.next_value_seed(CowStrSeed)?;
                }
                "rootAvailable" => {
                    mark!(50);
                    s.root_available = map.next_value_seed(StrictBoolSeed)?;
                }
                "rootCheckedAt" => {
                    mark!(51);
                    s.root_checked_at = map.next_value_seed(StrictI64Seed)?;
                }
                "alwaysAllowedTools" => {
                    mark!(52);
                    s.always_allowed_tools = map.next_value_seed(StringVecSeed)?;
                }
                "alwaysDeniedTools" => {
                    mark!(53);
                    s.always_denied_tools = map.next_value_seed(StringVecSeed)?;
                }
                "autoFollow" => {
                    mark!(54);
                    s.auto_follow = map.next_value_seed(StrictBoolSeed)?;
                }
                "floatingConsole" => {
                    mark!(55);
                    s.floating_console = map.next_value_seed(StrictBoolSeed)?;
                }
                "consoleWhileRunning" => {
                    mark!(56);
                    s.console_while_running = map.next_value_seed(StrictBoolSeed)?;
                }
                "consoleWidthDp" => {
                    mark!(57);
                    s.console_width_dp = map.next_value_seed(StrictI32Seed)?;
                }
                "consoleHeightDp" => {
                    mark!(58);
                    s.console_height_dp = map.next_value_seed(StrictI32Seed)?;
                }
                "fontPreset" => {
                    mark!(59);
                    s.font_preset = map.next_value_seed(StrictI32Seed)?;
                }
                "fontScale" => {
                    mark!(60);
                    s.font_scale = map.next_value_seed(StrictI32Seed)?;
                }
                "bubbleWidth" => {
                    mark!(61);
                    s.bubble_width = map.next_value_seed(StrictI32Seed)?;
                }
                "assistantCard" => {
                    mark!(62);
                    s.assistant_card = map.next_value_seed(StrictBoolSeed)?;
                }
                "flatPadding" => {
                    mark!(63);
                    s.flat_padding = map.next_value_seed(StrictI32Seed)?;
                }
                "cornerScale" => {
                    mark!(64);
                    s.corner_scale = map.next_value_seed(StrictI32Seed)?;
                }
                "showTimestamps" => {
                    mark!(65);
                    s.show_timestamps = map.next_value_seed(StrictBoolSeed)?;
                }
                "edgeLight" => {
                    mark!(66);
                    s.edge_light = map.next_value_seed(StrictBoolSeed)?;
                }
                "edgeLightInForeground" => {
                    mark!(67);
                    s.edge_light_in_foreground = map.next_value_seed(StrictBoolSeed)?;
                }
                "uiAutomationPrompt" => {
                    mark!(68);
                    s.ui_automation_prompt = map.next_value_seed(StrictBoolSeed)?;
                }
                "uiAutomationPromptInForeground" => {
                    mark!(69);
                    s.ui_automation_prompt_in_foreground = map.next_value_seed(StrictBoolSeed)?;
                }
                "typewriter" => {
                    mark!(70);
                    s.typewriter = map.next_value_seed(StrictBoolSeed)?;
                }
                "onboardingSeen" => {
                    mark!(71);
                    s.onboarding_seen = map.next_value_seed(StrictBoolSeed)?;
                }
                "expandTools" => {
                    mark!(72);
                    s.expand_tools = map.next_value_seed(StrictBoolSeed)?;
                }
                "expandReasoning" => {
                    mark!(73);
                    s.expand_reasoning = map.next_value_seed(StrictBoolSeed)?;
                }
                "reasoningHeight" => {
                    mark!(74);
                    s.reasoning_height = map.next_value_seed(StrictI32Seed)?;
                }
                "preferredCapability" => {
                    mark!(75);
                    s.preferred_capability = map.next_value_seed(CowStrSeed)?;
                }
                "compressAtPercent" => {
                    mark!(76);
                    s.compress_at_percent = map.next_value_seed(StrictI32Seed)?;
                }
                "autoProfile" => {
                    mark!(77);
                    s.auto_profile = map.next_value_seed(StrictBoolSeed)?;
                }
                "profileEveryTurns" => {
                    mark!(78);
                    s.profile_every_turns = map.next_value_seed(StrictI32Seed)?;
                }
                "followReasoning" => {
                    mark!(79);
                    s.follow_reasoning = map.next_value_seed(StrictBoolSeed)?;
                }
                "enterKeySends" => {
                    mark!(80);
                    s.enter_key_sends = map.next_value_seed(StrictBoolSeed)?;
                }
                "workStepDetail" => {
                    mark!(81);
                    s.work_step_detail = map.next_value_seed(StrictI32Seed)?;
                }
                _ => {
                    map.next_value_seed(BoundedIgnoredSeed(128))?;
                }
            }
        }

        Ok(s)
    }
}

fn push_string_list_wire(out: &mut Vec<u8>, items: &[Cow<'_, str>]) -> Result<(), i32> {
    push_wire_u32(out, items.len() as u32)?;
    for item in items {
        push_str_u16_wire(out, item.as_ref())?;
    }
    Ok(())
}

fn push_string_map_wire(
    out: &mut Vec<u8>,
    entries: &[(Cow<'_, str>, Cow<'_, str>)],
) -> Result<(), i32> {
    push_wire_u32(out, entries.len() as u32)?;
    for (k, v) in entries {
        push_str_u16_wire(out, k.as_ref())?;
        push_str_u16_wire(out, v.as_ref())?;
    }
    Ok(())
}

fn push_string_int_map_wire(out: &mut Vec<u8>, entries: &[(Cow<'_, str>, i32)]) -> Result<(), i32> {
    push_wire_u32(out, entries.len() as u32)?;
    for (k, v) in entries {
        push_str_u16_wire(out, k.as_ref())?;
        push_wire_i32(out, *v)?;
    }
    Ok(())
}

fn push_provider_wire(out: &mut Vec<u8>, p: &ProviderConfigWire<'_>) -> Result<(), i32> {
    let mut flags = 0u16;
    if !p.name.is_empty() {
        flags |= PROV_BIT_NAME;
    }
    if !p.base_url.is_empty() {
        flags |= PROV_BIT_BASE_URL;
    }
    if !p.api_key.is_empty() {
        flags |= PROV_BIT_API_KEY;
    }
    if !p.models.is_empty() {
        flags |= PROV_BIT_MODELS;
    }
    if !p.enabled.is_empty() {
        flags |= PROV_BIT_ENABLED;
    }
    if p.temperature.is_some() {
        flags |= PROV_BIT_TEMPERATURE;
    }
    if p.top_p.is_some() {
        flags |= PROV_BIT_TOP_P;
    }
    if p.max_tokens.is_some() {
        flags |= PROV_BIT_MAX_TOKENS;
    }
    if p.reasoning_effort.is_some() {
        flags |= PROV_BIT_REASONING_EFFORT;
    }
    if p.own_sampling {
        flags |= PROV_BIT_OWN_SAMPLING;
    }
    if !p.aliases.is_empty() {
        flags |= PROV_BIT_ALIASES;
    }
    if !p.protocol.is_empty() {
        flags |= PROV_BIT_PROTOCOL;
    }
    push_wire_u16(out, flags)?;
    push_str_u16_wire(out, p.id.as_ref())?;
    if flags & PROV_BIT_NAME != 0 {
        push_str_u16_wire(out, p.name.as_ref())?;
    }
    if flags & PROV_BIT_BASE_URL != 0 {
        push_str_u16_wire(out, p.base_url.as_ref())?;
    }
    if flags & PROV_BIT_API_KEY != 0 {
        push_str_u16_wire(out, p.api_key.as_ref())?;
    }
    if flags & PROV_BIT_MODELS != 0 {
        push_string_list_wire(out, &p.models)?;
    }
    if flags & PROV_BIT_ENABLED != 0 {
        push_string_list_wire(out, &p.enabled)?;
    }
    if let Some(t) = p.temperature {
        push_wire_f64(out, t)?;
    }
    if let Some(tp) = p.top_p {
        push_wire_f32(out, tp)?;
    }
    if let Some(mt) = p.max_tokens {
        push_wire_i32(out, mt)?;
    }
    if let Some(re) = &p.reasoning_effort {
        push_str_u16_wire(out, re.as_ref())?;
    }
    if flags & PROV_BIT_ALIASES != 0 {
        push_string_map_wire(out, &p.aliases)?;
    }
    if flags & PROV_BIT_PROTOCOL != 0 {
        push_str_u16_wire(out, p.protocol.as_ref())?;
    }
    Ok(())
}

fn push_assistant_wire(out: &mut Vec<u8>, a: &AssistantWire<'_>) -> Result<(), i32> {
    let mut flags = 0u16;
    if a.name.as_ref() != DEFAULT_ASSISTANT_NAME {
        flags |= ASST_BIT_NAME;
    }
    if !a.avatar.is_empty() {
        flags |= ASST_BIT_AVATAR;
    }
    if !a.avatar_path.is_empty() {
        flags |= ASST_BIT_AVATAR_PATH;
    }
    if !a.description.is_empty() {
        flags |= ASST_BIT_DESCRIPTION;
    }
    if !a.system_prompt.is_empty() {
        flags |= ASST_BIT_SYSTEM_PROMPT;
    }
    if !a.provider_id.is_empty() {
        flags |= ASST_BIT_PROVIDER_ID;
    }
    if !a.model.is_empty() {
        flags |= ASST_BIT_MODEL;
    }
    if a.temperature.is_some() {
        flags |= ASST_BIT_TEMPERATURE;
    }
    if !a.disabled_tools.is_empty() {
        flags |= ASST_BIT_DISABLED_TOOLS;
    }
    push_wire_u16(out, flags)?;
    push_str_u16_wire(out, a.id.as_ref())?;
    push_wire_i64(out, a.created_at)?;
    if flags & ASST_BIT_NAME != 0 {
        push_str_u16_wire(out, a.name.as_ref())?;
    }
    if flags & ASST_BIT_AVATAR != 0 {
        push_str_u16_wire(out, a.avatar.as_ref())?;
    }
    if flags & ASST_BIT_AVATAR_PATH != 0 {
        push_str_u16_wire(out, a.avatar_path.as_ref())?;
    }
    if flags & ASST_BIT_DESCRIPTION != 0 {
        push_str_u16_wire(out, a.description.as_ref())?;
    }
    if flags & ASST_BIT_SYSTEM_PROMPT != 0 {
        push_str_u16_wire(out, a.system_prompt.as_ref())?;
    }
    if flags & ASST_BIT_PROVIDER_ID != 0 {
        push_str_u16_wire(out, a.provider_id.as_ref())?;
    }
    if flags & ASST_BIT_MODEL != 0 {
        push_str_u16_wire(out, a.model.as_ref())?;
    }
    if let Some(t) = a.temperature {
        push_wire_f64(out, t)?;
    }
    if flags & ASST_BIT_DISABLED_TOOLS != 0 {
        push_string_list_wire(out, &a.disabled_tools)?;
    }
    Ok(())
}

fn push_subagent_profile_wire(out: &mut Vec<u8>, p: &SubagentProfileWire<'_>) -> Result<(), i32> {
    let mut flags = 0u16;
    if p.name.as_ref() != DEFAULT_PROFILE_NAME {
        flags |= PROF_BIT_NAME;
    }
    if !p.assistant_id.is_empty() {
        flags |= PROF_BIT_ASSISTANT_ID;
    }
    if p.model.is_some() {
        flags |= PROF_BIT_MODEL;
    }
    if p.approval_mode.is_some() {
        flags |= PROF_BIT_APPROVAL_MODE;
    }
    if p.allowed_tools.is_some() {
        flags |= PROF_BIT_ALLOWED_TOOLS;
    }
    if !p.allowed_actions.is_empty() {
        flags |= PROF_BIT_ALLOWED_ACTIONS;
    }
    if p.max_tool_rounds.is_some() {
        flags |= PROF_BIT_MAX_TOOL_ROUNDS;
    }
    if p.timeout_seconds != 0 {
        flags |= PROF_BIT_TIMEOUT_SECONDS;
    }
    if !p.extra_instructions.is_empty() {
        flags |= PROF_BIT_EXTRA_INSTRUCTIONS;
    }
    push_wire_u16(out, flags)?;
    push_str_u16_wire(out, p.id.as_ref())?;
    if flags & PROF_BIT_NAME != 0 {
        push_str_u16_wire(out, p.name.as_ref())?;
    }
    if flags & PROF_BIT_ASSISTANT_ID != 0 {
        push_str_u16_wire(out, p.assistant_id.as_ref())?;
    }
    if let Some(m) = &p.model {
        push_str_u16_wire(out, m.provider_id.as_ref())?;
        push_str_u16_wire(out, m.model.as_ref())?;
    }
    if let Some(mode) = p.approval_mode {
        push_wire_u8(out, mode)?;
    }
    if let Some(tools) = &p.allowed_tools {
        push_string_list_wire(out, tools)?;
    }
    if flags & PROF_BIT_ALLOWED_ACTIONS != 0 {
        push_wire_u32(out, p.allowed_actions.len() as u32)?;
        for (k, actions) in &p.allowed_actions {
            push_str_u16_wire(out, k.as_ref())?;
            push_string_list_wire(out, actions)?;
        }
    }
    if let Some(rounds) = p.max_tool_rounds {
        push_wire_i32(out, rounds)?;
    }
    if flags & PROF_BIT_TIMEOUT_SECONDS != 0 {
        push_wire_i32(out, p.timeout_seconds)?;
    }
    if flags & PROF_BIT_EXTRA_INSTRUCTIONS != 0 {
        push_str_u16_wire(out, p.extra_instructions.as_ref())?;
    }
    Ok(())
}

fn decode_settings_utf8(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    if bytes.is_empty() || bytes.len() > MAX_INPUT_UTF8_BYTES || contains_surrogate_escape(bytes) {
        return Err(STATUS_FALLBACK);
    }
    let text = std::str::from_utf8(bytes).map_err(|_| STATUS_FALLBACK)?;
    let mut de = serde_json::Deserializer::from_str(text);
    let s = AppSettingsSeed
        .deserialize(&mut de)
        .map_err(|_| STATUS_FALLBACK)?;
    de.end().map_err(|_| STATUS_FALLBACK)?;

    let mut lo = 0u64;
    let mut hi = 0u64;
    if s.base_url.as_ref() != DEFAULT_BASE_URL {
        lo |= 1 << 0;
    }
    if !s.api_key.is_empty() {
        lo |= 1 << 1;
    }
    if !s.model.is_empty() {
        lo |= 1 << 2;
    }
    if s.temperature.to_bits() != 0.6f64.to_bits() {
        lo |= 1 << 3;
    }
    if s.send_temperature {
        lo |= 1 << 4;
    }
    if s.send_top_p {
        lo |= 1 << 5;
    }
    if s.max_tokens != 0 {
        lo |= 1 << 6;
    }
    if s.top_p.to_bits() != 1.0f32.to_bits() {
        lo |= 1 << 7;
    }
    if !s.reasoning_effort.is_empty() {
        lo |= 1 << 8;
    }
    if !s.protocol.is_empty() {
        lo |= 1 << 9;
    }
    if !s.model_contexts.is_empty() {
        lo |= 1 << 10;
    }
    if !s.model_max_tokens.is_empty() {
        lo |= 1 << 11;
    }
    if !s.request_headers.is_empty() {
        lo |= 1 << 12;
    }
    if s.max_tool_rounds != 0 {
        lo |= 1 << 13;
    }
    if s.tool_parallel != 1 {
        lo |= 1 << 14;
    }
    if !s.subagents_enabled {
        lo |= 1 << 15;
    }
    if s.subagent_parallelism != 2 {
        lo |= 1 << 16;
    }
    if s.subagent_model.is_some() {
        lo |= 1 << 17;
    }
    if !s.subagent_profiles.is_empty() {
        lo |= 1 << 18;
    }
    if !s.default_subagent_profile_id.is_empty() {
        lo |= 1 << 19;
    }
    if s.steer_mode != 0 {
        lo |= 1 << 20;
    }
    if !s.auto_compress {
        lo |= 1 << 21;
    }
    if !s.inject_memory {
        lo |= 1 << 22;
    }
    if !s.inject_profile {
        lo |= 1 << 23;
    }
    if !s.retry_on_failure {
        lo |= 1 << 24;
    }
    if s.retry_max_attempts != 2 {
        lo |= 1 << 25;
    }
    if s.retry_delay_seconds != 5 {
        lo |= 1 << 26;
    }
    if s.approval_mode != APPROVAL_ASK {
        lo |= 1 << 27;
    }
    if s.system_prompt.as_ref() != DEFAULT_SYSTEM_PROMPT {
        lo |= 1 << 28;
    }
    if s.ui_theme != 0 {
        lo |= 1 << 29;
    }
    if s.miuix_glass {
        lo |= 1 << 30;
    }
    if s.palette_mode != 2 {
        lo |= 1 << 31;
    }
    if s.theme_mode != 0 {
        lo |= 1 << 32;
    }
    if s.keep_screen_on {
        lo |= 1 << 33;
    }
    if s.image_input {
        lo |= 1 << 34;
    }
    if s.allow_insecure_tls {
        lo |= 1 << 35;
    }
    if !s.search_endpoint.is_empty() {
        lo |= 1 << 36;
    }
    if !s.search_api_key.is_empty() {
        lo |= 1 << 37;
    }
    if s.speak_replies {
        lo |= 1 << 38;
    }
    if s.voice_input {
        lo |= 1 << 39;
    }
    if !s.asr_model.is_empty() {
        lo |= 1 << 40;
    }
    if !s.asr_base_url.is_empty() {
        lo |= 1 << 41;
    }
    if !s.asr_api_key.is_empty() {
        lo |= 1 << 42;
    }
    if s.asr_path.as_ref() != DEFAULT_ASR_PATH {
        lo |= 1 << 43;
    }
    if !s.show_reasoning {
        lo |= 1 << 44;
    }
    if s.banner_seconds != 10 {
        lo |= 1 << 45;
    }
    if !s.providers.is_empty() {
        lo |= 1 << 46;
    }
    if s.providers_initialized {
        lo |= 1 << 47;
    }
    if !s.assistants.is_empty() {
        lo |= 1 << 48;
    }
    if !s.active_assistant_id.is_empty() {
        lo |= 1 << 49;
    }
    if s.root_available {
        lo |= 1 << 50;
    }
    if s.root_checked_at != 0 {
        lo |= 1 << 51;
    }
    if !s.always_allowed_tools.is_empty() {
        lo |= 1 << 52;
    }
    if !s.always_denied_tools.is_empty() {
        lo |= 1 << 53;
    }
    if !s.auto_follow {
        lo |= 1 << 54;
    }
    if s.floating_console {
        lo |= 1 << 55;
    }
    if !s.console_while_running {
        lo |= 1 << 56;
    }
    if s.console_width_dp != 0 {
        lo |= 1 << 57;
    }
    if s.console_height_dp != 0 {
        lo |= 1 << 58;
    }
    if s.font_preset != 1 {
        lo |= 1 << 59;
    }
    if s.font_scale != 1 {
        lo |= 1 << 60;
    }
    if s.bubble_width != 1 {
        lo |= 1 << 61;
    }
    if s.assistant_card {
        lo |= 1 << 62;
    }
    if s.flat_padding != 0 {
        lo |= 1 << 63;
    }

    if s.corner_scale != 1 {
        hi |= 1 << 0;
    }
    if !s.show_timestamps {
        hi |= 1 << 1;
    }
    if !s.edge_light {
        hi |= 1 << 2;
    }
    if !s.edge_light_in_foreground {
        hi |= 1 << 3;
    }
    if !s.ui_automation_prompt {
        hi |= 1 << 4;
    }
    if !s.ui_automation_prompt_in_foreground {
        hi |= 1 << 5;
    }
    if !s.typewriter {
        hi |= 1 << 6;
    }
    if s.onboarding_seen {
        hi |= 1 << 7;
    }
    if s.expand_tools {
        hi |= 1 << 8;
    }
    if s.expand_reasoning {
        hi |= 1 << 9;
    }
    if s.reasoning_height != 180 {
        hi |= 1 << 10;
    }
    if !s.preferred_capability.is_empty() {
        hi |= 1 << 11;
    }
    if s.compress_at_percent != 80 {
        hi |= 1 << 12;
    }
    if !s.auto_profile {
        hi |= 1 << 13;
    }
    if s.profile_every_turns != 8 {
        hi |= 1 << 14;
    }
    if !s.follow_reasoning {
        hi |= 1 << 15;
    }
    if !s.enter_key_sends {
        hi |= 1 << 16;
    }
    if s.work_step_detail != 1 {
        hi |= 1 << 17;
    }

    let mut out = Vec::with_capacity((bytes.len().min(65_536)).max(64));
    push_wire_u32(&mut out, MAGIC_SETTINGS)?;
    push_wire_u64(&mut out, lo)?;
    push_wire_u64(&mut out, hi)?;

    if lo & (1 << 0) != 0 {
        push_str_u16_wire(&mut out, s.base_url.as_ref())?;
    }
    if lo & (1 << 1) != 0 {
        push_str_u16_wire(&mut out, s.api_key.as_ref())?;
    }
    if lo & (1 << 2) != 0 {
        push_str_u16_wire(&mut out, s.model.as_ref())?;
    }
    if lo & (1 << 3) != 0 {
        push_wire_f64(&mut out, s.temperature)?;
    }
    if lo & (1 << 6) != 0 {
        push_wire_i32(&mut out, s.max_tokens)?;
    }
    if lo & (1 << 7) != 0 {
        push_wire_f32(&mut out, s.top_p)?;
    }
    if lo & (1 << 8) != 0 {
        push_str_u16_wire(&mut out, s.reasoning_effort.as_ref())?;
    }
    if lo & (1 << 9) != 0 {
        push_str_u16_wire(&mut out, s.protocol.as_ref())?;
    }
    if lo & (1 << 10) != 0 {
        push_string_int_map_wire(&mut out, &s.model_contexts)?;
    }
    if lo & (1 << 11) != 0 {
        push_string_int_map_wire(&mut out, &s.model_max_tokens)?;
    }
    if lo & (1 << 12) != 0 {
        push_string_map_wire(&mut out, &s.request_headers)?;
    }
    if lo & (1 << 13) != 0 {
        push_wire_i32(&mut out, s.max_tool_rounds)?;
    }
    if lo & (1 << 14) != 0 {
        push_wire_i32(&mut out, s.tool_parallel)?;
    }
    if lo & (1 << 16) != 0 {
        push_wire_i32(&mut out, s.subagent_parallelism)?;
    }
    if let Some(sel) = &s.subagent_model {
        push_str_u16_wire(&mut out, sel.provider_id.as_ref())?;
        push_str_u16_wire(&mut out, sel.model.as_ref())?;
    }
    if lo & (1 << 18) != 0 {
        push_wire_u32(&mut out, s.subagent_profiles.len() as u32)?;
        for profile in &s.subagent_profiles {
            push_subagent_profile_wire(&mut out, profile)?;
        }
    }
    if lo & (1 << 19) != 0 {
        push_str_u16_wire(&mut out, s.default_subagent_profile_id.as_ref())?;
    }
    if lo & (1 << 20) != 0 {
        push_wire_i32(&mut out, s.steer_mode)?;
    }
    if lo & (1 << 25) != 0 {
        push_wire_i32(&mut out, s.retry_max_attempts)?;
    }
    if lo & (1 << 26) != 0 {
        push_wire_i32(&mut out, s.retry_delay_seconds)?;
    }
    if lo & (1 << 27) != 0 {
        push_wire_u8(&mut out, s.approval_mode)?;
    }
    if lo & (1 << 28) != 0 {
        push_str_u16_wire(&mut out, s.system_prompt.as_ref())?;
    }
    if lo & (1 << 29) != 0 {
        push_wire_i32(&mut out, s.ui_theme)?;
    }
    if lo & (1 << 31) != 0 {
        push_wire_i32(&mut out, s.palette_mode)?;
    }
    if lo & (1 << 32) != 0 {
        push_wire_i32(&mut out, s.theme_mode)?;
    }
    if lo & (1 << 36) != 0 {
        push_str_u16_wire(&mut out, s.search_endpoint.as_ref())?;
    }
    if lo & (1 << 37) != 0 {
        push_str_u16_wire(&mut out, s.search_api_key.as_ref())?;
    }
    if lo & (1 << 40) != 0 {
        push_str_u16_wire(&mut out, s.asr_model.as_ref())?;
    }
    if lo & (1 << 41) != 0 {
        push_str_u16_wire(&mut out, s.asr_base_url.as_ref())?;
    }
    if lo & (1 << 42) != 0 {
        push_str_u16_wire(&mut out, s.asr_api_key.as_ref())?;
    }
    if lo & (1 << 43) != 0 {
        push_str_u16_wire(&mut out, s.asr_path.as_ref())?;
    }
    if lo & (1 << 45) != 0 {
        push_wire_i32(&mut out, s.banner_seconds)?;
    }
    if lo & (1 << 46) != 0 {
        push_wire_u32(&mut out, s.providers.len() as u32)?;
        for provider in &s.providers {
            push_provider_wire(&mut out, provider)?;
        }
    }
    if lo & (1 << 48) != 0 {
        push_wire_u32(&mut out, s.assistants.len() as u32)?;
        for assistant in &s.assistants {
            push_assistant_wire(&mut out, assistant)?;
        }
    }
    if lo & (1 << 49) != 0 {
        push_str_u16_wire(&mut out, s.active_assistant_id.as_ref())?;
    }
    if lo & (1 << 51) != 0 {
        push_wire_i64(&mut out, s.root_checked_at)?;
    }
    if lo & (1 << 52) != 0 {
        push_string_list_wire(&mut out, &s.always_allowed_tools)?;
    }
    if lo & (1 << 53) != 0 {
        push_string_list_wire(&mut out, &s.always_denied_tools)?;
    }
    if lo & (1 << 57) != 0 {
        push_wire_i32(&mut out, s.console_width_dp)?;
    }
    if lo & (1 << 58) != 0 {
        push_wire_i32(&mut out, s.console_height_dp)?;
    }
    if lo & (1 << 59) != 0 {
        push_wire_i32(&mut out, s.font_preset)?;
    }
    if lo & (1 << 60) != 0 {
        push_wire_i32(&mut out, s.font_scale)?;
    }
    if lo & (1 << 61) != 0 {
        push_wire_i32(&mut out, s.bubble_width)?;
    }
    if lo & (1 << 63) != 0 {
        push_wire_i32(&mut out, s.flat_padding)?;
    }

    if hi & (1 << 0) != 0 {
        push_wire_i32(&mut out, s.corner_scale)?;
    }
    if hi & (1 << 10) != 0 {
        push_wire_i32(&mut out, s.reasoning_height)?;
    }
    if hi & (1 << 11) != 0 {
        push_str_u16_wire(&mut out, s.preferred_capability.as_ref())?;
    }
    if hi & (1 << 12) != 0 {
        push_wire_i32(&mut out, s.compress_at_percent)?;
    }
    if hi & (1 << 14) != 0 {
        push_wire_i32(&mut out, s.profile_every_turns)?;
    }
    if hi & (1 << 17) != 0 {
        push_wire_i32(&mut out, s.work_step_detail)?;
    }

    Ok(out)
}

// ─── 3. Direct Zero-DOM UTF-16 -> UTF-8 JSON Encoder ────────────────────────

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

/// Encode UTF-16 code units as a JSON string literal. Returns `Err(STATUS_FALLBACK)` on any
/// unpaired surrogate so Kotlin handles exact platform encoding.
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

/// Validates RFC 8259 JSON number grammar on UTF-16 code units (for finite JVM floats/doubles).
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

fn write_req_number<F>(out: &mut Vec<u8>, idx: usize, visit: &mut F) -> Result<(), i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    let mut called = false;
    visit(idx, &mut |opt| {
        called = true;
        let units = opt.ok_or(STATUS_REQUEST_ERROR)?;
        if !is_valid_json_number_u16(units) {
            return Err(STATUS_FALLBACK);
        }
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
    Ok(())
}

fn write_string_array<F>(
    out: &mut Vec<u8>,
    count: usize,
    str_cursor: &mut usize,
    string_count: usize,
    visit: &mut F,
) -> Result<(), i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    if count > MAX_COLLECTION_ITEMS
        || str_cursor
            .checked_add(count)
            .is_none_or(|end| end > string_count)
    {
        return Err(STATUS_REQUEST_ERROR);
    }
    push_raw(out, b"[")?;
    for i in 0..count {
        if i > 0 {
            push_raw(out, b",")?;
        }
        let idx = *str_cursor;
        *str_cursor += 1;
        write_req_str(out, idx, visit)?;
    }
    push_raw(out, b"]")
}

#[inline]
fn next_i32(ints: &[i32], cursor: &mut usize) -> Result<i32, i32> {
    let val = *ints.get(*cursor).ok_or(STATUS_REQUEST_ERROR)?;
    *cursor += 1;
    Ok(val)
}

#[inline]
fn next_count(ints: &[i32], cursor: &mut usize) -> Result<usize, i32> {
    let v = next_i32(ints, cursor)?;
    let n = usize::try_from(v).map_err(|_| STATUS_REQUEST_ERROR)?;
    if n > MAX_COLLECTION_ITEMS {
        return Err(STATUS_REQUEST_ERROR);
    }
    Ok(n)
}

#[inline]
fn next_str_idx(str_cursor: &mut usize, string_count: usize) -> Result<usize, i32> {
    let idx = *str_cursor;
    if idx >= string_count {
        return Err(STATUS_REQUEST_ERROR);
    }
    *str_cursor = idx + 1;
    Ok(idx)
}

fn encode_settings<F>(
    ints: &[i32],
    longs: &[i64],
    string_count: usize,
    mut visit: F,
) -> Result<Vec<u8>, i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    if ints.len() < ENC_HEADER_INTS || longs.is_empty() || string_count < 17 {
        return Err(STATUS_REQUEST_ERROR);
    }

    let bools = ints[0] as u32;
    let mode_and_sub = ints[1];
    let approval_code = (mode_and_sub & 0x3) as usize;
    if approval_code >= APPROVAL_MODE_JSON.len() || (mode_and_sub & !0x7) != 0 {
        return Err(STATUS_REQUEST_ERROR);
    }
    let has_subagent_model = (mode_and_sub & (1 << 2)) != 0;

    let max_tokens = ints[2];
    let max_tool_rounds = ints[3];
    let tool_parallel = ints[4];
    let subagent_parallelism = ints[5];
    let steer_mode = ints[6];
    let retry_max_attempts = ints[7];
    let retry_delay_seconds = ints[8];
    let ui_theme = ints[9];
    let palette_mode = ints[10];
    let theme_mode = ints[11];
    let banner_seconds = ints[12];
    let console_width_dp = ints[13];
    let console_height_dp = ints[14];
    let font_preset = ints[15];
    let font_scale = ints[16];
    let bubble_width = ints[17];
    let flat_padding = ints[18];
    let corner_scale = ints[19];
    let reasoning_height = ints[20];
    let compress_at_percent = ints[21];
    let profile_every_turns = ints[22];

    let mut hdr_cur = 23usize;
    let model_contexts_count = next_count(ints, &mut hdr_cur)?;
    let model_max_tokens_count = next_count(ints, &mut hdr_cur)?;
    let request_headers_count = next_count(ints, &mut hdr_cur)?;
    let subagent_profiles_count = next_count(ints, &mut hdr_cur)?;
    let providers_count = next_count(ints, &mut hdr_cur)?;
    let assistants_count = next_count(ints, &mut hdr_cur)?;
    let always_allowed_count = next_count(ints, &mut hdr_cur)?;
    let always_denied_count = next_count(ints, &mut hdr_cur)?;

    if longs.len() != 1 + assistants_count {
        return Err(STATUS_REQUEST_ERROR);
    }

    let mut int_cur = ENC_HEADER_INTS;
    // Fixed strings occupy indices 0..17, variable strings start at 17.
    let mut str_cur = 17usize;

    let mut out = Vec::with_capacity(
        2048usize
            .saturating_add(providers_count.saturating_mul(256))
            .saturating_add(assistants_count.saturating_mul(256))
            .min(512 * 1024),
    );

    // 1..10
    push_raw(&mut out, b"{\"baseUrl\":")?;
    write_req_str(&mut out, 0, &mut visit)?;
    push_raw(&mut out, b",\"apiKey\":")?;
    write_req_str(&mut out, 1, &mut visit)?;
    push_raw(&mut out, b",\"model\":")?;
    write_req_str(&mut out, 2, &mut visit)?;
    push_raw(&mut out, b",\"temperature\":")?;
    write_req_number(&mut out, 3, &mut visit)?;
    push_raw(&mut out, b",\"sendTemperature\":")?;
    push_bool(&mut out, (bools & (1 << 0)) != 0)?;
    push_raw(&mut out, b",\"sendTopP\":")?;
    push_bool(&mut out, (bools & (1 << 1)) != 0)?;
    push_raw(&mut out, b",\"maxTokens\":")?;
    push_i64(&mut out, i64::from(max_tokens))?;
    push_raw(&mut out, b",\"topP\":")?;
    write_req_number(&mut out, 4, &mut visit)?;
    push_raw(&mut out, b",\"reasoningEffort\":")?;
    write_req_str(&mut out, 5, &mut visit)?;
    push_raw(&mut out, b",\"protocol\":")?;
    write_req_str(&mut out, 6, &mut visit)?;

    // 11. modelContexts
    push_raw(&mut out, b",\"modelContexts\":{")?;
    for i in 0..model_contexts_count {
        if i > 0 {
            push_raw(&mut out, b",")?;
        }
        let key_idx = next_str_idx(&mut str_cur, string_count)?;
        let val = next_i32(ints, &mut int_cur)?;
        write_req_str(&mut out, key_idx, &mut visit)?;
        push_raw(&mut out, b":")?;
        push_i64(&mut out, i64::from(val))?;
    }
    push_raw(&mut out, b"}")?;

    // 12. modelMaxTokens
    push_raw(&mut out, b",\"modelMaxTokens\":{")?;
    for i in 0..model_max_tokens_count {
        if i > 0 {
            push_raw(&mut out, b",")?;
        }
        let key_idx = next_str_idx(&mut str_cur, string_count)?;
        let val = next_i32(ints, &mut int_cur)?;
        write_req_str(&mut out, key_idx, &mut visit)?;
        push_raw(&mut out, b":")?;
        push_i64(&mut out, i64::from(val))?;
    }
    push_raw(&mut out, b"}")?;

    // 13. requestHeaders
    push_raw(&mut out, b",\"requestHeaders\":{")?;
    for i in 0..request_headers_count {
        if i > 0 {
            push_raw(&mut out, b",")?;
        }
        let k_idx = next_str_idx(&mut str_cur, string_count)?;
        let v_idx = next_str_idx(&mut str_cur, string_count)?;
        write_req_str(&mut out, k_idx, &mut visit)?;
        push_raw(&mut out, b":")?;
        write_req_str(&mut out, v_idx, &mut visit)?;
    }
    push_raw(&mut out, b"}")?;

    // 14..18
    push_raw(&mut out, b",\"maxToolRounds\":")?;
    push_i64(&mut out, i64::from(max_tool_rounds))?;
    push_raw(&mut out, b",\"toolParallel\":")?;
    push_i64(&mut out, i64::from(tool_parallel))?;
    push_raw(&mut out, b",\"subagentsEnabled\":")?;
    push_bool(&mut out, (bools & (1 << 2)) != 0)?;
    push_raw(&mut out, b",\"subagentParallelism\":")?;
    push_i64(&mut out, i64::from(subagent_parallelism))?;
    push_raw(&mut out, b",\"subagentModel\":")?;
    if has_subagent_model {
        let p_idx = next_str_idx(&mut str_cur, string_count)?;
        let m_idx = next_str_idx(&mut str_cur, string_count)?;
        push_raw(&mut out, b"{\"providerId\":")?;
        write_req_str(&mut out, p_idx, &mut visit)?;
        push_raw(&mut out, b",\"model\":")?;
        write_req_str(&mut out, m_idx, &mut visit)?;
        push_raw(&mut out, b"}")?;
    } else {
        push_raw(&mut out, b"null")?;
    }

    // 19. subagentProfiles
    push_raw(&mut out, b",\"subagentProfiles\":[")?;
    for i in 0..subagent_profiles_count {
        if i > 0 {
            push_raw(&mut out, b",")?;
        }
        let p_flags = next_i32(ints, &mut int_cur)?;
        if (p_flags & !0x3F) != 0 {
            return Err(STATUS_REQUEST_ERROR);
        }
        let allowed_tools_count = next_count(ints, &mut int_cur)?;
        let allowed_actions_count = next_count(ints, &mut int_cur)?;
        let prof_max_rounds = next_i32(ints, &mut int_cur)?;
        let prof_timeout = next_i32(ints, &mut int_cur)?;

        let id_idx = next_str_idx(&mut str_cur, string_count)?;
        let name_idx = next_str_idx(&mut str_cur, string_count)?;
        let asst_idx = next_str_idx(&mut str_cur, string_count)?;

        push_raw(&mut out, b"{\"id\":")?;
        write_req_str(&mut out, id_idx, &mut visit)?;
        push_raw(&mut out, b",\"name\":")?;
        write_req_str(&mut out, name_idx, &mut visit)?;
        push_raw(&mut out, b",\"assistantId\":")?;
        write_req_str(&mut out, asst_idx, &mut visit)?;

        push_raw(&mut out, b",\"model\":")?;
        if (p_flags & ENC_PROF_HAS_MODEL) != 0 {
            let mp_idx = next_str_idx(&mut str_cur, string_count)?;
            let mm_idx = next_str_idx(&mut str_cur, string_count)?;
            push_raw(&mut out, b"{\"providerId\":")?;
            write_req_str(&mut out, mp_idx, &mut visit)?;
            push_raw(&mut out, b",\"model\":")?;
            write_req_str(&mut out, mm_idx, &mut visit)?;
            push_raw(&mut out, b"}")?;
        } else {
            push_raw(&mut out, b"null")?;
        }

        push_raw(&mut out, b",\"approvalMode\":")?;
        if (p_flags & ENC_PROF_HAS_APPROVAL) != 0 {
            let code = ((p_flags >> ENC_PROF_APPROVAL_SHIFT) & 0x3) as usize;
            let token = APPROVAL_MODE_JSON.get(code).ok_or(STATUS_REQUEST_ERROR)?;
            push_raw(&mut out, token)?;
        } else {
            push_raw(&mut out, b"null")?;
        }

        push_raw(&mut out, b",\"allowedTools\":")?;
        if (p_flags & ENC_PROF_HAS_ALLOWED_TOOLS) != 0 {
            write_string_array(
                &mut out,
                allowed_tools_count,
                &mut str_cur,
                string_count,
                &mut visit,
            )?;
        } else {
            if allowed_tools_count != 0 {
                return Err(STATUS_REQUEST_ERROR);
            }
            push_raw(&mut out, b"null")?;
        }

        push_raw(&mut out, b",\"allowedActions\":{")?;
        for j in 0..allowed_actions_count {
            if j > 0 {
                push_raw(&mut out, b",")?;
            }
            let act_len = next_count(ints, &mut int_cur)?;
            let ak_idx = next_str_idx(&mut str_cur, string_count)?;
            write_req_str(&mut out, ak_idx, &mut visit)?;
            push_raw(&mut out, b":")?;
            write_string_array(&mut out, act_len, &mut str_cur, string_count, &mut visit)?;
        }
        push_raw(&mut out, b"}")?;

        push_raw(&mut out, b",\"maxToolRounds\":")?;
        if (p_flags & ENC_PROF_HAS_MAX_TOOL_ROUNDS) != 0 {
            push_i64(&mut out, i64::from(prof_max_rounds))?;
        } else {
            push_raw(&mut out, b"null")?;
        }

        push_raw(&mut out, b",\"timeoutSeconds\":")?;
        push_i64(&mut out, i64::from(prof_timeout))?;

        let extra_idx = next_str_idx(&mut str_cur, string_count)?;
        push_raw(&mut out, b",\"extraInstructions\":")?;
        write_req_str(&mut out, extra_idx, &mut visit)?;
        push_raw(&mut out, b"}")?;
    }
    push_raw(&mut out, b"]")?;

    // 20..46
    push_raw(&mut out, b",\"defaultSubagentProfileId\":")?;
    write_req_str(&mut out, 7, &mut visit)?;
    push_raw(&mut out, b",\"steerMode\":")?;
    push_i64(&mut out, i64::from(steer_mode))?;
    push_raw(&mut out, b",\"autoCompress\":")?;
    push_bool(&mut out, (bools & (1 << 3)) != 0)?;
    push_raw(&mut out, b",\"injectMemory\":")?;
    push_bool(&mut out, (bools & (1 << 4)) != 0)?;
    push_raw(&mut out, b",\"injectProfile\":")?;
    push_bool(&mut out, (bools & (1 << 5)) != 0)?;
    push_raw(&mut out, b",\"retryOnFailure\":")?;
    push_bool(&mut out, (bools & (1 << 6)) != 0)?;
    push_raw(&mut out, b",\"retryMaxAttempts\":")?;
    push_i64(&mut out, i64::from(retry_max_attempts))?;
    push_raw(&mut out, b",\"retryDelaySeconds\":")?;
    push_i64(&mut out, i64::from(retry_delay_seconds))?;
    push_raw(&mut out, b",\"approvalMode\":")?;
    push_raw(&mut out, APPROVAL_MODE_JSON[approval_code])?;
    push_raw(&mut out, b",\"systemPrompt\":")?;
    write_req_str(&mut out, 8, &mut visit)?;
    push_raw(&mut out, b",\"uiTheme\":")?;
    push_i64(&mut out, i64::from(ui_theme))?;
    push_raw(&mut out, b",\"miuixGlass\":")?;
    push_bool(&mut out, (bools & (1 << 7)) != 0)?;
    push_raw(&mut out, b",\"paletteMode\":")?;
    push_i64(&mut out, i64::from(palette_mode))?;
    push_raw(&mut out, b",\"themeMode\":")?;
    push_i64(&mut out, i64::from(theme_mode))?;
    push_raw(&mut out, b",\"keepScreenOn\":")?;
    push_bool(&mut out, (bools & (1 << 8)) != 0)?;
    push_raw(&mut out, b",\"imageInput\":")?;
    push_bool(&mut out, (bools & (1 << 9)) != 0)?;
    push_raw(&mut out, b",\"allowInsecureTls\":")?;
    push_bool(&mut out, (bools & (1 << 10)) != 0)?;
    push_raw(&mut out, b",\"searchEndpoint\":")?;
    write_req_str(&mut out, 9, &mut visit)?;
    push_raw(&mut out, b",\"searchApiKey\":")?;
    write_req_str(&mut out, 10, &mut visit)?;
    push_raw(&mut out, b",\"speakReplies\":")?;
    push_bool(&mut out, (bools & (1 << 11)) != 0)?;
    push_raw(&mut out, b",\"voiceInput\":")?;
    push_bool(&mut out, (bools & (1 << 12)) != 0)?;
    push_raw(&mut out, b",\"asrModel\":")?;
    write_req_str(&mut out, 11, &mut visit)?;
    push_raw(&mut out, b",\"asrBaseUrl\":")?;
    write_req_str(&mut out, 12, &mut visit)?;
    push_raw(&mut out, b",\"asrApiKey\":")?;
    write_req_str(&mut out, 13, &mut visit)?;
    push_raw(&mut out, b",\"asrPath\":")?;
    write_req_str(&mut out, 14, &mut visit)?;
    push_raw(&mut out, b",\"showReasoning\":")?;
    push_bool(&mut out, (bools & (1 << 13)) != 0)?;
    push_raw(&mut out, b",\"bannerSeconds\":")?;
    push_i64(&mut out, i64::from(banner_seconds))?;

    // 47. providers
    push_raw(&mut out, b",\"providers\":[")?;
    for i in 0..providers_count {
        if i > 0 {
            push_raw(&mut out, b",")?;
        }
        let p_flags = next_i32(ints, &mut int_cur)?;
        if (p_flags & !0x1F) != 0 {
            return Err(STATUS_REQUEST_ERROR);
        }
        let prov_max_tokens = next_i32(ints, &mut int_cur)?;
        let models_count = next_count(ints, &mut int_cur)?;
        let enabled_count = next_count(ints, &mut int_cur)?;
        let aliases_count = next_count(ints, &mut int_cur)?;

        let id_idx = next_str_idx(&mut str_cur, string_count)?;
        let name_idx = next_str_idx(&mut str_cur, string_count)?;
        let url_idx = next_str_idx(&mut str_cur, string_count)?;
        let key_idx = next_str_idx(&mut str_cur, string_count)?;

        push_raw(&mut out, b"{\"id\":")?;
        write_req_str(&mut out, id_idx, &mut visit)?;
        push_raw(&mut out, b",\"name\":")?;
        write_req_str(&mut out, name_idx, &mut visit)?;
        push_raw(&mut out, b",\"baseUrl\":")?;
        write_req_str(&mut out, url_idx, &mut visit)?;
        push_raw(&mut out, b",\"apiKey\":")?;
        write_req_str(&mut out, key_idx, &mut visit)?;
        push_raw(&mut out, b",\"models\":")?;
        write_string_array(&mut out, models_count, &mut str_cur, string_count, &mut visit)?;
        push_raw(&mut out, b",\"enabled\":")?;
        write_string_array(&mut out, enabled_count, &mut str_cur, string_count, &mut visit)?;

        push_raw(&mut out, b",\"temperature\":")?;
        if (p_flags & ENC_PROV_HAS_TEMPERATURE) != 0 {
            let t_idx = next_str_idx(&mut str_cur, string_count)?;
            write_req_number(&mut out, t_idx, &mut visit)?;
        } else {
            push_raw(&mut out, b"null")?;
        }

        push_raw(&mut out, b",\"topP\":")?;
        if (p_flags & ENC_PROV_HAS_TOP_P) != 0 {
            let tp_idx = next_str_idx(&mut str_cur, string_count)?;
            write_req_number(&mut out, tp_idx, &mut visit)?;
        } else {
            push_raw(&mut out, b"null")?;
        }

        push_raw(&mut out, b",\"maxTokens\":")?;
        if (p_flags & ENC_PROV_HAS_MAX_TOKENS) != 0 {
            push_i64(&mut out, i64::from(prov_max_tokens))?;
        } else {
            push_raw(&mut out, b"null")?;
        }

        push_raw(&mut out, b",\"reasoningEffort\":")?;
        if (p_flags & ENC_PROV_HAS_REASONING_EFFORT) != 0 {
            let re_idx = next_str_idx(&mut str_cur, string_count)?;
            write_req_str(&mut out, re_idx, &mut visit)?;
        } else {
            push_raw(&mut out, b"null")?;
        }

        push_raw(&mut out, b",\"ownSampling\":")?;
        push_bool(&mut out, (p_flags & ENC_PROV_OWN_SAMPLING) != 0)?;

        push_raw(&mut out, b",\"aliases\":{")?;
        for j in 0..aliases_count {
            if j > 0 {
                push_raw(&mut out, b",")?;
            }
            let ak_idx = next_str_idx(&mut str_cur, string_count)?;
            let av_idx = next_str_idx(&mut str_cur, string_count)?;
            write_req_str(&mut out, ak_idx, &mut visit)?;
            push_raw(&mut out, b":")?;
            write_req_str(&mut out, av_idx, &mut visit)?;
        }
        push_raw(&mut out, b"}")?;

        let proto_idx = next_str_idx(&mut str_cur, string_count)?;
        push_raw(&mut out, b",\"protocol\":")?;
        write_req_str(&mut out, proto_idx, &mut visit)?;
        push_raw(&mut out, b"}")?;
    }
    push_raw(&mut out, b"]")?;

    // 48. providersInitialized
    push_raw(&mut out, b",\"providersInitialized\":")?;
    push_bool(&mut out, (bools & (1 << 14)) != 0)?;

    // 49. assistants
    push_raw(&mut out, b",\"assistants\":[")?;
    for i in 0..assistants_count {
        if i > 0 {
            push_raw(&mut out, b",")?;
        }
        let a_flags = next_i32(ints, &mut int_cur)?;
        if (a_flags & !0x1) != 0 {
            return Err(STATUS_REQUEST_ERROR);
        }
        let disabled_count = next_count(ints, &mut int_cur)?;

        let id_idx = next_str_idx(&mut str_cur, string_count)?;
        let name_idx = next_str_idx(&mut str_cur, string_count)?;
        let avatar_idx = next_str_idx(&mut str_cur, string_count)?;
        let avatar_path_idx = next_str_idx(&mut str_cur, string_count)?;
        let desc_idx = next_str_idx(&mut str_cur, string_count)?;
        let prompt_idx = next_str_idx(&mut str_cur, string_count)?;
        let prov_idx = next_str_idx(&mut str_cur, string_count)?;
        let model_idx = next_str_idx(&mut str_cur, string_count)?;

        push_raw(&mut out, b"{\"id\":")?;
        write_req_str(&mut out, id_idx, &mut visit)?;
        push_raw(&mut out, b",\"name\":")?;
        write_req_str(&mut out, name_idx, &mut visit)?;
        push_raw(&mut out, b",\"avatar\":")?;
        write_req_str(&mut out, avatar_idx, &mut visit)?;
        push_raw(&mut out, b",\"avatarPath\":")?;
        write_req_str(&mut out, avatar_path_idx, &mut visit)?;
        push_raw(&mut out, b",\"description\":")?;
        write_req_str(&mut out, desc_idx, &mut visit)?;
        push_raw(&mut out, b",\"systemPrompt\":")?;
        write_req_str(&mut out, prompt_idx, &mut visit)?;
        push_raw(&mut out, b",\"providerId\":")?;
        write_req_str(&mut out, prov_idx, &mut visit)?;
        push_raw(&mut out, b",\"model\":")?;
        write_req_str(&mut out, model_idx, &mut visit)?;

        push_raw(&mut out, b",\"temperature\":")?;
        if (a_flags & ENC_ASST_HAS_TEMPERATURE) != 0 {
            let t_idx = next_str_idx(&mut str_cur, string_count)?;
            write_req_number(&mut out, t_idx, &mut visit)?;
        } else {
            push_raw(&mut out, b"null")?;
        }

        push_raw(&mut out, b",\"disabledTools\":")?;
        write_string_array(
            &mut out,
            disabled_count,
            &mut str_cur,
            string_count,
            &mut visit,
        )?;
        push_raw(&mut out, b",\"createdAt\":")?;
        push_i64(&mut out, longs[1 + i])?;
        push_raw(&mut out, b"}")?;
    }
    push_raw(&mut out, b"]")?;

    // 50..82
    push_raw(&mut out, b",\"activeAssistantId\":")?;
    write_req_str(&mut out, 15, &mut visit)?;
    push_raw(&mut out, b",\"rootAvailable\":")?;
    push_bool(&mut out, (bools & (1 << 15)) != 0)?;
    push_raw(&mut out, b",\"rootCheckedAt\":")?;
    push_i64(&mut out, longs[0])?;
    push_raw(&mut out, b",\"alwaysAllowedTools\":")?;
    write_string_array(
        &mut out,
        always_allowed_count,
        &mut str_cur,
        string_count,
        &mut visit,
    )?;
    push_raw(&mut out, b",\"alwaysDeniedTools\":")?;
    write_string_array(
        &mut out,
        always_denied_count,
        &mut str_cur,
        string_count,
        &mut visit,
    )?;
    push_raw(&mut out, b",\"autoFollow\":")?;
    push_bool(&mut out, (bools & (1 << 16)) != 0)?;
    push_raw(&mut out, b",\"floatingConsole\":")?;
    push_bool(&mut out, (bools & (1 << 17)) != 0)?;
    push_raw(&mut out, b",\"consoleWhileRunning\":")?;
    push_bool(&mut out, (bools & (1 << 18)) != 0)?;
    push_raw(&mut out, b",\"consoleWidthDp\":")?;
    push_i64(&mut out, i64::from(console_width_dp))?;
    push_raw(&mut out, b",\"consoleHeightDp\":")?;
    push_i64(&mut out, i64::from(console_height_dp))?;
    push_raw(&mut out, b",\"fontPreset\":")?;
    push_i64(&mut out, i64::from(font_preset))?;
    push_raw(&mut out, b",\"fontScale\":")?;
    push_i64(&mut out, i64::from(font_scale))?;
    push_raw(&mut out, b",\"bubbleWidth\":")?;
    push_i64(&mut out, i64::from(bubble_width))?;
    push_raw(&mut out, b",\"assistantCard\":")?;
    push_bool(&mut out, (bools & (1 << 19)) != 0)?;
    push_raw(&mut out, b",\"flatPadding\":")?;
    push_i64(&mut out, i64::from(flat_padding))?;
    push_raw(&mut out, b",\"cornerScale\":")?;
    push_i64(&mut out, i64::from(corner_scale))?;
    push_raw(&mut out, b",\"showTimestamps\":")?;
    push_bool(&mut out, (bools & (1 << 20)) != 0)?;
    push_raw(&mut out, b",\"edgeLight\":")?;
    push_bool(&mut out, (bools & (1 << 21)) != 0)?;
    push_raw(&mut out, b",\"edgeLightInForeground\":")?;
    push_bool(&mut out, (bools & (1 << 22)) != 0)?;
    push_raw(&mut out, b",\"uiAutomationPrompt\":")?;
    push_bool(&mut out, (bools & (1 << 23)) != 0)?;
    push_raw(&mut out, b",\"uiAutomationPromptInForeground\":")?;
    push_bool(&mut out, (bools & (1 << 24)) != 0)?;
    push_raw(&mut out, b",\"typewriter\":")?;
    push_bool(&mut out, (bools & (1 << 25)) != 0)?;
    push_raw(&mut out, b",\"onboardingSeen\":")?;
    push_bool(&mut out, (bools & (1 << 26)) != 0)?;
    push_raw(&mut out, b",\"expandTools\":")?;
    push_bool(&mut out, (bools & (1 << 27)) != 0)?;
    push_raw(&mut out, b",\"expandReasoning\":")?;
    push_bool(&mut out, (bools & (1 << 28)) != 0)?;
    push_raw(&mut out, b",\"reasoningHeight\":")?;
    push_i64(&mut out, i64::from(reasoning_height))?;
    push_raw(&mut out, b",\"preferredCapability\":")?;
    write_req_str(&mut out, 16, &mut visit)?;
    push_raw(&mut out, b",\"compressAtPercent\":")?;
    push_i64(&mut out, i64::from(compress_at_percent))?;
    push_raw(&mut out, b",\"autoProfile\":")?;
    push_bool(&mut out, (bools & (1 << 29)) != 0)?;
    push_raw(&mut out, b",\"profileEveryTurns\":")?;
    push_i64(&mut out, i64::from(profile_every_turns))?;
    push_raw(&mut out, b",\"followReasoning\":")?;
    push_bool(&mut out, (bools & (1 << 30)) != 0)?;
    push_raw(&mut out, b",\"enterKeySends\":")?;
    push_bool(&mut out, (bools & (1 << 31)) != 0)?;
    push_raw(&mut out, b",\"workStepDetail\":")?;
    push_i64(&mut out, i64::from(ints[31]))?;
    push_raw(&mut out, b"}")?;

    if int_cur != ints.len() || str_cur != string_count {
        return Err(STATUS_REQUEST_ERROR);
    }

    Ok(out)
}

// ─── C ABI FFI Exports ──────────────────────────────────────────────────────

unsafe fn write_output(output: *mut SearchBuffer, data: Vec<u8>) {
    let owned = data.into_boxed_slice();
    let len = owned.len();
    let ptr = Box::into_raw(owned) as *mut u8;
    // SAFETY: caller provides valid writable SearchBuffer pointer per ABI contract.
    unsafe { output.write(SearchBuffer { data: ptr, len }) };
}

unsafe fn reset_output(output: *mut SearchBuffer) -> bool {
    if output.is_null() {
        return false;
    }
    // SAFETY: caller provides valid writable SearchBuffer pointer per ABI contract.
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        });
    }
    true
}

unsafe extern "C" fn string_consumer_trampoline(
    ctx: *mut c_void,
    units: *const u16,
    len: usize,
    is_null: bool,
) -> i32 {
    if ctx.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: `ctx` points to the active `&mut dyn FnMut(...)` on the caller stack.
        let callback =
            unsafe { &mut *(ctx as *mut &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) };
        let opt = if is_null {
            None
        } else if len == 0 {
            Some(&[][..])
        } else if units.is_null() {
            return Err(STATUS_REQUEST_ERROR);
        } else {
            // SAFETY: caller guarantees `units` points to `len` valid u16 code units for this call.
            Some(unsafe { slice::from_raw_parts(units, len) })
        };
        callback(opt)
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

fn invoke_visit(
    visit_string: VisitStringFn,
    visit_ctx: *mut c_void,
    idx: usize,
    cb: &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>,
) -> Result<(), i32> {
    let mut cb_ref: &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32> = cb;
    let status = unsafe {
        visit_string(
            visit_ctx,
            idx,
            string_consumer_trampoline,
            (&mut cb_ref as *mut &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>).cast(),
        )
    };
    if status == STATUS_OK {
        Ok(())
    } else {
        Err(status)
    }
}

/// Zero-DOM single-pass startup scanner returning:
/// - `0`: no plain secret (all encrypted or blank)
/// - `1`: at least one plain secret found in valid `AppSettings` JSON
/// - `STATUS_FALLBACK` (`4`): fall back to Kotlin `secretMigrationJson`
///
/// # Safety
/// If `len > 0`, `units` must point to `len` readable `u16` code units for the duration of the call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_settings_has_plain_secret(units: *const u16, len: usize) -> i32 {
    if len == 0 {
        return STATUS_FALLBACK;
    }
    if units.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: caller guarantees `units` has `len` readable u16 units.
        let slice = unsafe { slice::from_raw_parts(units, len) };
        let Ok(utf8) = utf16_to_utf8_strict(slice, MAX_INPUT_UTF8_BYTES) else {
            return STATUS_FALLBACK;
        };
        scan_has_plain_secret_utf8(&utf8)
    }))
    .unwrap_or(STATUS_PANIC)
}

/// Zero-DOM single-pass `AppSettings` decoder writing a compact binary wire buffer to `output`.
///
/// # Safety
/// `output` must be writable and aligned for `SearchBuffer`. If `len > 0`, `units` must point to
/// `len` readable `u16` code units.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_settings_decode(
    units: *const u16,
    len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if !unsafe { reset_output(output) } {
        return STATUS_REQUEST_ERROR;
    }
    if len == 0 {
        return STATUS_FALLBACK;
    }
    if units.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: caller guarantees `units` has `len` readable u16 units.
        let slice = unsafe { slice::from_raw_parts(units, len) };
        let utf8 = utf16_to_utf8_strict(slice, MAX_INPUT_UTF8_BYTES)?;
        let wire = decode_settings_utf8(&utf8)?;
        // SAFETY: `output` is valid for the duration of this call.
        unsafe { write_output(output, wire) };
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

/// Zero-DOM UTF-16 -> UTF-8 compact JSON encoder for `AppSettings`.
///
/// # Safety
/// `output` must be writable and aligned for `SearchBuffer`. `ints`/`longs` must be valid for their
/// respective lengths when non-zero, and `visit_string` must be callable with `visit_ctx`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_settings_encode(
    ints: *const i32,
    ints_len: usize,
    longs: *const i64,
    longs_len: usize,
    string_count: usize,
    visit_string: VisitStringFn,
    visit_ctx: *mut c_void,
    output: *mut SearchBuffer,
) -> i32 {
    if !unsafe { reset_output(output) } {
        return STATUS_REQUEST_ERROR;
    }
    if (ints_len > 0 && ints.is_null()) || (longs_len > 0 && longs.is_null()) {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let int_slice = if ints_len == 0 {
            &[]
        } else {
            // SAFETY: caller guarantees `ints` has `ints_len` readable i32 values.
            unsafe { slice::from_raw_parts(ints, ints_len) }
        };
        let long_slice = if longs_len == 0 {
            &[]
        } else {
            // SAFETY: caller guarantees `longs` has `longs_len` readable i64 values.
            unsafe { slice::from_raw_parts(longs, longs_len) }
        };
        let json = encode_settings(int_slice, long_slice, string_count, |idx, cb| {
            invoke_visit(visit_string, visit_ctx, idx, cb)
        })?;
        // SAFETY: `output` is valid for the duration of this call.
        unsafe { write_output(output, json) };
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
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

    fn scan_str(json: &str) -> i32 {
        let units = to_u16(json);
        unsafe { sx_settings_has_plain_secret(units.as_ptr(), units.len()) }
    }

    #[test]
    fn has_plain_secret_detects_all_five_locations_and_fast_paths_encrypted() {
        assert_eq!(scan_str("{}"), SECRET_SCAN_NONE);
        assert_eq!(
            scan_str(r#"{"apiKey":"enc1:aaa","searchApiKey":"enc1:bbb","asrApiKey":"enc1:ccc","requestHeaders":{"Authorization":"enc1:ddd"},"providers":[{"id":"p1","apiKey":"enc1:eee"}]}"#),
            SECRET_SCAN_NONE
        );
        assert_eq!(
            scan_str(r#"{"apiKey":"   \t\n\u3000","searchApiKey":"","asrApiKey":"enc1:"}"#),
            SECRET_SCAN_NONE
        );

        assert_eq!(scan_str(r#"{"apiKey":"sk-plain"}"#), SECRET_SCAN_FOUND);
        assert_eq!(
            scan_str(r#"{"searchApiKey":"search-only"}"#),
            SECRET_SCAN_FOUND
        );
        assert_eq!(scan_str(r#"{"asrApiKey":"asr-plain"}"#), SECRET_SCAN_FOUND);
        assert_eq!(
            scan_str(r#"{"requestHeaders":{"Authorization":"Bearer private"}}"#),
            SECRET_SCAN_FOUND
        );
        assert_eq!(
            scan_str(r#"{"providers":[{"id":"p1","apiKey":"enc1:ok"},{"id":"p2","apiKey":"plain-p2"}]}"#),
            SECRET_SCAN_FOUND
        );
        // Leading whitespace before enc1: is NOT encrypted
        assert_eq!(
            scan_str(r#"{"apiKey":" enc1:not-at-start"}"#),
            SECRET_SCAN_FOUND
        );
    }

    #[test]
    fn has_plain_secret_falls_back_on_edge_cases() {
        // Malformed sibling field with plain secret -> fallback so Kotlin decides (returns false)
        assert_eq!(
            scan_str(r#"{"apiKey":"plain","themeMode":"bad"}"#),
            STATUS_FALLBACK
        );
        // Unknown enum with plain secret -> fallback so coerceInputValues runs
        assert_eq!(
            scan_str(r#"{"apiKey":"plain","approvalMode":"FUTURE"}"#),
            STATUS_FALLBACK
        );
        // Duplicate secret key -> fallback
        assert_eq!(
            scan_str(r#"{"apiKey":"plain","apiKey":"enc1:ok"}"#),
            STATUS_FALLBACK
        );
        // Duplicate requestHeaders key -> fallback
        assert_eq!(
            scan_str(r#"{"requestHeaders":{"X":"plain","X":"enc1:ok"}}"#),
            STATUS_FALLBACK
        );
        // Non-string secret -> fallback
        assert_eq!(scan_str(r#"{"apiKey":null}"#), STATUS_FALLBACK);
        assert_eq!(scan_str(r#"{"apiKey":123}"#), STATUS_FALLBACK);
        // Surrogate escape -> fallback
        assert_eq!(
            scan_str(r#"{"apiKey":"\uD83D\uDE80"}"#),
            STATUS_FALLBACK
        );
        // Invalid JSON -> fallback
        assert_eq!(scan_str("{broken"), STATUS_FALLBACK);
        // Trailing token -> fallback
        assert_eq!(scan_str("{} {}"), STATUS_FALLBACK);
        // U+180E whitespace ambiguity -> fallback
        assert_eq!(scan_str("{\"apiKey\":\"\u{180E}\"}"), STATUS_FALLBACK);
        // Deep recursion > 128 -> fallback
        let deep = format!("{{\"unknown\":{}{}}}", "[".repeat(140), "]".repeat(140));
        assert_eq!(scan_str(&deep), STATUS_FALLBACK);
        // Unpaired surrogate in UTF-16 input -> fallback
        let unpaired = [b'{' as u16, 0xD800, b'}' as u16];
        assert_eq!(
            unsafe { sx_settings_has_plain_secret(unpaired.as_ptr(), unpaired.len()) },
            STATUS_FALLBACK
        );
    }

    #[test]
    fn decode_empty_object_produces_compact_20_byte_default_wire() {
        let wire = decode_settings_utf8(b"{}").unwrap();
        assert_eq!(wire.len(), 20);
        assert_eq!(
            u32::from_le_bytes(wire[0..4].try_into().unwrap()),
            MAGIC_SETTINGS
        );
        assert_eq!(u64::from_le_bytes(wire[4..12].try_into().unwrap()), 0);
        assert_eq!(u64::from_le_bytes(wire[12..20].try_into().unwrap()), 0);
    }

    #[test]
    fn decode_enforces_strict_parity_fallbacks() {
        // Unknown ApprovalMode -> coerceInputValues fallback
        assert_eq!(
            decode_settings_utf8(br#"{"approvalMode":"FUTURE"}"#),
            Err(STATUS_FALLBACK)
        );
        // Null for non-nullable field -> coerceInputValues fallback
        assert_eq!(
            decode_settings_utf8(br#"{"baseUrl":null}"#),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_settings_utf8(br#"{"themeMode":null}"#),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_settings_utf8(br#"{"temperature":null}"#),
            Err(STATUS_FALLBACK)
        );
        // Assistant missing dynamic createdAt -> fallback
        assert_eq!(
            decode_settings_utf8(br#"{"assistants":[{"id":"a1","name":"Bot"}]}"#),
            Err(STATUS_FALLBACK)
        );
        // Assistant with createdAt -> succeeds
        assert!(
            decode_settings_utf8(br#"{"assistants":[{"id":"a1","createdAt":1700000000000}]}"#)
                .is_ok()
        );
        // Missing required ProviderConfig.id -> fallback
        assert_eq!(
            decode_settings_utf8(br#"{"providers":[{"name":"NoId"}]}"#),
            Err(STATUS_FALLBACK)
        );
        // Missing required SubagentProfile.id -> fallback
        assert_eq!(
            decode_settings_utf8(br#"{"subagentProfiles":[{"name":"NoId"}]}"#),
            Err(STATUS_FALLBACK)
        );
        // Missing required SubagentModelSelection.model -> fallback
        assert_eq!(
            decode_settings_utf8(br#"{"subagentModel":{"providerId":"p1"}}"#),
            Err(STATUS_FALLBACK)
        );
        // Unknown SubagentProfile.approvalMode -> fallback
        assert_eq!(
            decode_settings_utf8(
                br#"{"subagentProfiles":[{"id":"sp1","approvalMode":"UNKNOWN"}]}"#
            ),
            Err(STATUS_FALLBACK)
        );
        // Quoted primitives -> fallback
        assert_eq!(
            decode_settings_utf8(br#"{"themeMode":"1"}"#),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_settings_utf8(br#"{"miuixGlass":"true"}"#),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_settings_utf8(br#"{"temperature":"0.7"}"#),
            Err(STATUS_FALLBACK)
        );
        // Float / -0.0 for integer -> fallback
        assert_eq!(
            decode_settings_utf8(br#"{"maxTokens":-0.0}"#),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_settings_utf8(br#"{"maxTokens":1.0}"#),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_settings_utf8(br#"{"maxTokens":1e2}"#),
            Err(STATUS_FALLBACK)
        );
        // Out-of-range integer -> fallback
        assert_eq!(
            decode_settings_utf8(br#"{"maxTokens":2147483648}"#),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_settings_utf8(br#"{"rootCheckedAt":9223372036854775808}"#),
            Err(STATUS_FALLBACK)
        );
        // Non-finite float overflow -> fallback
        assert_eq!(
            decode_settings_utf8(br#"{"temperature":1e400}"#),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_settings_utf8(br#"{"topP":1e50}"#),
            Err(STATUS_FALLBACK)
        );
        // Duplicate key -> fallback
        assert_eq!(
            decode_settings_utf8(br#"{"themeMode":1,"themeMode":2}"#),
            Err(STATUS_FALLBACK)
        );
        // Surrogate escape -> fallback
        assert_eq!(
            decode_settings_utf8(br#"{"model":"\uD83D\uDE80"}"#),
            Err(STATUS_FALLBACK)
        );
        // Deep recursion > 128 -> fallback
        let deep = format!("{{\"unknown\":{}{}}}", "[".repeat(140), "]".repeat(140));
        assert_eq!(decode_settings_utf8(deep.as_bytes()), Err(STATUS_FALLBACK));
    }

    #[test]
    fn encode_and_decode_roundtrip_default_and_full() {
        // Default AppSettings encode via encode_settings
        let default_bools: u32 = (1 << 2) // subagentsEnabled
            | (1 << 3) // autoCompress
            | (1 << 4) // injectMemory
            | (1 << 5) // injectProfile
            | (1 << 6) // retryOnFailure
            | (1 << 13) // showReasoning
            | (1 << 16) // autoFollow
            | (1 << 18) // consoleWhileRunning
            | (1 << 20) // showTimestamps
            | (1 << 21) // edgeLight
            | (1 << 22) // edgeLightInForeground
            | (1 << 23) // uiAutomationPrompt
            | (1 << 24) // uiAutomationPromptInForeground
            | (1 << 25) // typewriter
            | (1 << 29) // autoProfile
            | (1 << 30) // followReasoning
            | (1 << 31); // enterKeySends
        let ints = vec![
            default_bools as i32,
            1, // ASK, no subagentModel
            0, // maxTokens
            0, // maxToolRounds
            1, // toolParallel
            2, // subagentParallelism
            0, // steerMode
            2, // retryMaxAttempts
            5, // retryDelaySeconds
            0, // uiTheme
            2, // paletteMode
            0, // themeMode
            10, // bannerSeconds
            0, // consoleWidthDp
            0, // consoleHeightDp
            1, // fontPreset
            1, // fontScale
            1, // bubbleWidth
            0, // flatPadding
            1, // cornerScale
            180, // reasoningHeight
            80, // compressAtPercent
            8, // profileEveryTurns
            0, 0, 0, 0, 0, 0, 0, 0, // 8 empty counts
            1, // workStepDetail
        ];
        let longs = vec![0i64];
        let strs: Vec<Vec<u16>> = vec![
            to_u16(DEFAULT_BASE_URL),
            to_u16(""),
            to_u16(""),
            to_u16("0.6"),
            to_u16("1.0"),
            to_u16(""),
            to_u16(""),
            to_u16(""),
            to_u16(DEFAULT_SYSTEM_PROMPT),
            to_u16(""),
            to_u16(""),
            to_u16(""),
            to_u16(""),
            to_u16(""),
            to_u16(DEFAULT_ASR_PATH),
            to_u16(""),
            to_u16(""),
        ];
        let encoded = encode_settings(&ints, &longs, strs.len(), |idx, cb| {
            cb(Some(&strs[idx]))
        })
        .unwrap();
        let json_str = std::str::from_utf8(&encoded).unwrap();
        assert!(json_str.starts_with("{\"baseUrl\":\"https://api.deepseek.com/v1\",\"apiKey\":\"\""));
        assert!(json_str.contains("\"subagentModel\":null"));
        assert!(json_str.ends_with("\"followReasoning\":true,\"enterKeySends\":true,\"workStepDetail\":1}"));

        // Decoding the encoded default JSON must collapse back to the 20-byte all-defaults wire!
        let wire = decode_settings_utf8(&encoded).unwrap();
        assert_eq!(wire.len(), 20);
        assert_eq!(u64::from_le_bytes(wire[4..12].try_into().unwrap()), 0);
        assert_eq!(u64::from_le_bytes(wire[12..20].try_into().unwrap()), 0);
    }

    #[test]
    fn encode_rejects_unpaired_surrogates_and_non_finite_floats() {
        let mut strs: Vec<Vec<u16>> = (0..17).map(|_| Vec::new()).collect();
        strs[3] = to_u16("NaN");
        strs[4] = to_u16("1.0");
        let ints = vec![0i32; ENC_HEADER_INTS];
        let longs = vec![0i64];
        assert_eq!(
            encode_settings(&ints, &longs, strs.len(), |idx, cb| cb(Some(&strs[idx]))),
            Err(STATUS_FALLBACK)
        );

        strs[3] = to_u16("0.6");
        strs[1] = vec![0xD800]; // unpaired high surrogate in apiKey
        assert_eq!(
            encode_settings(&ints, &longs, strs.len(), |idx, cb| cb(Some(&strs[idx]))),
            Err(STATUS_FALLBACK)
        );
    }

    #[test]
    fn full_non_default_encode_and_decode_ffi_roundtrip() {
        // Every boolean flipped from default
        let all_flipped_bools: u32 = (1 << 0) // sendTemperature=true
            | (1 << 1) // sendTopP=true
            | (1 << 7) // miuixGlass=true
            | (1 << 8) // keepScreenOn=true
            | (1 << 9) // imageInput=true
            | (1 << 10) // allowInsecureTls=true
            | (1 << 11) // speakReplies=true
            | (1 << 12) // voiceInput=true
            | (1 << 14) // providersInitialized=true
            | (1 << 15) // rootAvailable=true
            | (1 << 17) // floatingConsole=true
            | (1 << 19) // assistantCard=true
            | (1 << 26) // onboardingSeen=true
            | (1 << 27) // expandTools=true
            | (1 << 28); // expandReasoning=true
        let mut ints = vec![
            all_flipped_bools as i32,
            APPROVAL_AUTO as i32 | (1 << 2), // AUTO + hasSubagentModel
            4096, // maxTokens
            25,   // maxToolRounds
            4,    // toolParallel
            6,    // subagentParallelism
            1,    // steerMode
            5,    // retryMaxAttempts
            15,   // retryDelaySeconds
            1,    // uiTheme
            4,    // paletteMode
            2,    // themeMode
            0,    // bannerSeconds
            360,  // consoleWidthDp
            280,  // consoleHeightDp
            0,    // fontPreset
            3,    // fontScale
            2,    // bubbleWidth
            2,    // flatPadding
            2,    // cornerScale
            320,  // reasoningHeight
            65,   // compressAtPercent
            12,   // profileEveryTurns
            1,    // modelContexts.size
            1,    // modelMaxTokens.size
            1,    // requestHeaders.size
            2,    // subagentProfiles.size
            1,    // providers.size
            1,    // assistants.size
            2,    // alwaysAllowedTools.size
            1,    // alwaysDeniedTools.size
            2,    // workStepDetail
        ];
        // modelContexts values
        ints.push(512_000);
        // modelMaxTokens values
        ints.push(64_000);
        // subagentProfiles[0]: full
        ints.extend_from_slice(&[
            ENC_PROF_HAS_MODEL
                | ENC_PROF_HAS_APPROVAL
                | ((APPROVAL_DENY as i32) << ENC_PROF_APPROVAL_SHIFT)
                | ENC_PROF_HAS_ALLOWED_TOOLS
                | ENC_PROF_HAS_MAX_TOOL_ROUNDS,
            2, // allowedTools.size
            1, // allowedActions.size
            8, // maxToolRounds
            120, // timeoutSeconds
            2, // allowedActions["shell"].size
        ]);
        // subagentProfiles[1]: allowedTools = emptyList() (non-null), rest null/default
        ints.extend_from_slice(&[
            ENC_PROF_HAS_ALLOWED_TOOLS,
            0, // allowedTools.size = 0 (emptyList, not null!)
            0, // allowedActions.size
            0, // maxToolRounds (unused)
            0, // timeoutSeconds
        ]);
        // providers[0]
        ints.extend_from_slice(&[
            ENC_PROV_OWN_SAMPLING
                | ENC_PROV_HAS_MAX_TOKENS
                | ENC_PROV_HAS_TEMPERATURE
                | ENC_PROV_HAS_TOP_P
                | ENC_PROV_HAS_REASONING_EFFORT,
            8192, // maxTokens
            2,    // models.size
            1,    // enabled.size
            1,    // aliases.size
        ]);
        // assistants[0]
        ints.extend_from_slice(&[
            ENC_ASST_HAS_TEMPERATURE,
            1, // disabledTools.size
        ]);

        let longs = vec![1_772_500_000_000i64, 1_772_400_000_000i64];
        let strs: Vec<Vec<u16>> = vec![
            // 0..16 fixed strings
            to_u16("https://proxy.example.com/v1"),
            to_u16("enc1:top"),
            to_u16("openai/gpt-5"),
            to_u16("0.85"),
            to_u16("0.92"),
            to_u16("high"),
            to_u16("openai-responses"),
            to_u16("prof-1"),
            to_u16("自定义提示词🚀"),
            to_u16("https://search.example.com"),
            to_u16("enc1:search"),
            to_u16("whisper-large-v3"),
            to_u16("https://asr.example.com"),
            to_u16("enc1:asr"),
            to_u16("/v2/asr"),
            to_u16("asst-1"),
            to_u16("root"),
            // modelContexts key
            to_u16("openai/gpt-5"),
            // modelMaxTokens key
            to_u16("openai/gpt-5"),
            // requestHeaders k, v
            to_u16("X-Key"),
            to_u16("enc1:hdr"),
            // subagentModel
            to_u16("p1"),
            to_u16("openai/gpt-5"),
            // subagentProfiles[0]
            to_u16("prof-1"),
            to_u16("代码审查"),
            to_u16("asst-1"),
            to_u16("p1"),
            to_u16("openai/gpt-5"),
            to_u16("read_file"),
            to_u16("grep"),
            to_u16("shell"),
            to_u16("git"),
            to_u16("rg"),
            to_u16("只读分析🚀"),
            // subagentProfiles[1]
            to_u16("prof-2"),
            to_u16(DEFAULT_PROFILE_NAME),
            to_u16(""),
            to_u16(""),
            // providers[0]
            to_u16("p1"),
            to_u16("主代理"),
            to_u16("https://proxy.example.com/v1"),
            to_u16("enc1:prov"),
            to_u16("openai/gpt-5"),
            to_u16("deepseek/chat"),
            to_u16("openai/gpt-5"),
            to_u16("0.3"),
            to_u16("0.8"),
            to_u16("medium"),
            to_u16("openai/gpt-5"),
            to_u16("GPT-5 🚀"),
            to_u16("openai-responses"),
            // assistants[0]
            to_u16("asst-1"),
            to_u16("架构师"),
            to_u16("🧠"),
            to_u16("assistants/a1.png"),
            to_u16("设计"),
            to_u16("系统提示"),
            to_u16("p1"),
            to_u16("openai/gpt-5"),
            to_u16("0.25"),
            to_u16("shell_exec"),
            // alwaysAllowedTools
            to_u16("read_file"),
            to_u16("list_dir"),
            // alwaysDeniedTools
            to_u16("reboot"),
        ];

        let encoded = encode_settings(&ints, &longs, strs.len(), |idx, cb| {
            cb(Some(&strs[idx]))
        })
        .unwrap();
        let json_text = std::str::from_utf8(&encoded).unwrap();
        // Verify valid JSON with all 82 root keys and nested structures
        let parsed: serde_json::Value = serde_json::from_str(json_text).unwrap();
        assert_eq!(parsed.as_object().unwrap().len(), 82);
        assert_eq!(parsed["workStepDetail"], 2);
        assert_eq!(parsed["subagentProfiles"][1]["allowedTools"], serde_json::json!([]));
        assert_eq!(parsed["subagentProfiles"][1]["approvalMode"], serde_json::Value::Null);

        // All secrets are enc1:-prefixed -> scanner must return SECRET_SCAN_NONE
        assert_eq!(scan_str(json_text), SECRET_SCAN_NONE);

        // Decode via FFI sx_settings_decode and verify all 82 presence bits are set!
        let utf16 = to_u16(json_text);
        let mut buf = SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        };
        let status = unsafe { sx_settings_decode(utf16.as_ptr(), utf16.len(), &mut buf) };
        assert_eq!(status, STATUS_OK);
        assert!(!buf.data.is_null() && buf.len > 20);
        let wire = unsafe { slice::from_raw_parts(buf.data, buf.len) };
        assert_eq!(
            u32::from_le_bytes(wire[0..4].try_into().unwrap()),
            MAGIC_SETTINGS
        );
        assert_eq!(u64::from_le_bytes(wire[4..12].try_into().unwrap()), u64::MAX);
        assert_eq!(
            u64::from_le_bytes(wire[12..20].try_into().unwrap()),
            (1u64 << 18) - 1
        );
        unsafe { crate::sx_search_free(buf.data, buf.len) };
    }
}
