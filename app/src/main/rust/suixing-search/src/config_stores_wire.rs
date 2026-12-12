//! Zero-DOM wire codecs and file readers for persistent JSON config stores:
//! - `McpStore` (`mcp.json`: `List<McpServerConfig>`, prettyPrint + encodeDefaults)
//! - `PluginStore`:
//!   - `state.json` (`PluginState`, snake_case, prettyPrint + encodeDefaults)
//!   - `.known_plugins.json` (`KnownPlugins`, snake_case, prettyPrint + encodeDefaults)
//!   - `env.json` (`Map<String, String>`, prettyPrint)
//! - `SkillStore`:
//!   - `skill-state.json` (`Set<String>`, prettyPrint)
//!   - `skill-origin.json` (`Map<String, SkillOrigin>`, prettyPrint, encodeDefaults = false)
//! - `UserProfile` (`profile.state.json`: `ProfileState`, compact + encodeDefaults)
//! - `DrawerOrderStore` (`drawer-order`: `DrawerOrder`, compact, encodeDefaults = false)
//! - `PerfMonitor` (`perf.json`: `List<PerfRecord>`, compact + encodeDefaults)
//!
//! Strict parity policy:
//! - Zero `unwrap()`/`expect()` panics on untrusted input.
//! - Any `serde_json` parse error, recursion-limit error, quoted primitive, `-0.0` for integer,
//!   out-of-range numeric, missing required field, duplicate key, invalid UTF-8, surrogate escape,
//!   or non-regular/oversized file returns `STATUS_FALLBACK` so Kotlin's `kotlinx.serialization`
//!   makes the authoritative parse vs corrupt/quarantine decision.
//! - On encode, unpaired UTF-16 surrogates return `STATUS_FALLBACK` so Kotlin handles
//!   platform-specific encoding cleanly; valid surrogate pairs encode directly to 4-byte UTF-8.

use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer};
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

const MAGIC_MCP: u32 = 0x3150_434D; // "MCP1"
const MAGIC_PLUGIN_STATE: u32 = 0x3153_5053; // "SPS1"
const MAGIC_KNOWN_PLUGINS: u32 = 0x314B_5053; // "SPK1"
const MAGIC_STRING_MAP: u32 = 0x314D_5353; // "SSM1"
const MAGIC_STRING_SET: u32 = 0x3153_5353; // "SSS1"
const MAGIC_SKILL_ORIGINS: u32 = 0x314F_4B53; // "SKO1"
const MAGIC_PROFILE_STATE: u32 = 0x3153_5055; // "UPS1"
const MAGIC_DRAWER_ORDER: u32 = 0x314F_4453; // "SDO1"
const MAGIC_PERF_RECORDS: u32 = 0x3146_5053; // "SPF1"

// McpServerConfig wire flags
const MCP_TRANSPORT_STDIO: u32 = 0;
const MCP_TRANSPORT_HTTP: u32 = 1;
const MCP_TRANSPORT_CUSTOM: u32 = 2;
const MCP_BIT_COMMAND: u32 = 1 << 2;
const MCP_BIT_URL: u32 = 1 << 3;
const MCP_BIT_ENV: u32 = 1 << 4;
const MCP_BIT_HEADERS: u32 = 1 << 5;
const MCP_BIT_DISABLED: u32 = 1 << 6;

// SkillOrigin wire flags
const SKILL_SRC_USER: u8 = 0;
const SKILL_SRC_DOWNLOADED: u8 = 1;
const SKILL_SRC_BUILTIN: u8 = 2;
const SKILL_SRC_CUSTOM: u8 = 3;
const SKILL_BIT_URL: u8 = 1 << 2;
const SKILL_BIT_AT: u8 = 1 << 3;

// PerfRecord wire flags
const PERF_BIT_AT: u32 = 1 << 0;
const PERF_BIT_CONVERSATION_ID: u32 = 1 << 1;
const PERF_BIT_TTFT_MS: u32 = 1 << 2;
const PERF_BIT_TOTAL_MS: u32 = 1 << 3;
const PERF_BIT_PROMPT_TOKENS: u32 = 1 << 4;
const PERF_BIT_COMPLETION_TOKENS: u32 = 1 << 5;
const PERF_BIT_CACHED_TOKENS: u32 = 1 << 6;
const PERF_BIT_TOOL_ROUNDS: u32 = 1 << 7;
const PERF_BIT_WIRE_CHARS: u32 = 1 << 8;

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

// ─── 1. McpStore (`List<McpServerConfig>`) Decode ───────────────────────────

struct McpServerWire<'de> {
    name: Cow<'de, str>,
    transport: Cow<'de, str>,
    command: Cow<'de, str>,
    url: Cow<'de, str>,
    env: Cow<'de, str>,
    headers: Cow<'de, str>,
    enabled: bool,
}

struct McpServerSeed;

impl<'de> DeserializeSeed<'de> for McpServerSeed {
    type Value = McpServerWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for McpServerSeed {
    type Value = McpServerWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("McpServerConfig object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut name: Option<Cow<'de, str>> = None;
        let mut transport: Cow<'de, str> = Cow::Borrowed("stdio");
        let mut command: Cow<'de, str> = Cow::Borrowed("");
        let mut url: Cow<'de, str> = Cow::Borrowed("");
        let mut env: Cow<'de, str> = Cow::Borrowed("");
        let mut headers: Cow<'de, str> = Cow::Borrowed("");
        let mut enabled = true;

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
                "name" => {
                    mark!(0);
                    name = Some(map.next_value_seed(CowStrSeed)?);
                }
                "transport" => {
                    mark!(1);
                    transport = map.next_value_seed(CowStrSeed)?;
                }
                "command" => {
                    mark!(2);
                    command = map.next_value_seed(CowStrSeed)?;
                }
                "url" => {
                    mark!(3);
                    url = map.next_value_seed(CowStrSeed)?;
                }
                "env" => {
                    mark!(4);
                    env = map.next_value_seed(CowStrSeed)?;
                }
                "headers" => {
                    mark!(5);
                    headers = map.next_value_seed(CowStrSeed)?;
                }
                "enabled" => {
                    mark!(6);
                    enabled = map.next_value_seed(StrictBoolSeed)?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }

        let Some(name) = name else {
            return Err(de::Error::custom("missing required McpServerConfig.name"));
        };
        Ok(McpServerWire {
            name,
            transport,
            command,
            url,
            env,
            headers,
            enabled,
        })
    }
}

struct McpListSeed;

impl<'de> DeserializeSeed<'de> for McpListSeed {
    type Value = Vec<McpServerWire<'de>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for McpListSeed {
    type Value = Vec<McpServerWire<'de>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("McpServerConfig array")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        let mut items = Vec::with_capacity(seq.size_hint().unwrap_or(0).min(16));
        while let Some(item) = seq.next_element_seed(McpServerSeed)? {
            if items.len() >= MAX_COLLECTION_ITEMS {
                return Err(de::Error::custom("mcp server list exceeds limit"));
            }
            items.push(item);
        }
        Ok(items)
    }
}

fn decode_mcp_bytes(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    if bytes.len() > MAX_STORE_FILE_BYTES || contains_surrogate_escape(bytes) {
        return Err(STATUS_FALLBACK);
    }
    let text = std::str::from_utf8(bytes).map_err(|_| STATUS_FALLBACK)?;
    let mut de = serde_json::Deserializer::from_str(text);
    let items = McpListSeed
        .deserialize(&mut de)
        .map_err(|_| STATUS_FALLBACK)?;
    de.end().map_err(|_| STATUS_FALLBACK)?;

    let mut out = Vec::with_capacity(8 + items.len().saturating_mul(96));
    push_wire_u32(&mut out, MAGIC_MCP)?;
    push_wire_u32(&mut out, items.len() as u32)?;
    for s in &items {
        let transport_code = match s.transport.as_ref() {
            "stdio" => MCP_TRANSPORT_STDIO,
            "http" => MCP_TRANSPORT_HTTP,
            _ => MCP_TRANSPORT_CUSTOM,
        };
        let mut flags = transport_code;
        if !s.command.is_empty() {
            flags |= MCP_BIT_COMMAND;
        }
        if !s.url.is_empty() {
            flags |= MCP_BIT_URL;
        }
        if !s.env.is_empty() {
            flags |= MCP_BIT_ENV;
        }
        if !s.headers.is_empty() {
            flags |= MCP_BIT_HEADERS;
        }
        if !s.enabled {
            flags |= MCP_BIT_DISABLED;
        }
        push_wire_u32(&mut out, flags)?;
        push_str_u16_wire(&mut out, s.name.as_ref())?;
        if transport_code == MCP_TRANSPORT_CUSTOM {
            push_str_u16_wire(&mut out, s.transport.as_ref())?;
        }
        if !s.command.is_empty() {
            push_str_u16_wire(&mut out, s.command.as_ref())?;
        }
        if !s.url.is_empty() {
            push_str_u16_wire(&mut out, s.url.as_ref())?;
        }
        if !s.env.is_empty() {
            push_str_u16_wire(&mut out, s.env.as_ref())?;
        }
        if !s.headers.is_empty() {
            push_str_u16_wire(&mut out, s.headers.as_ref())?;
        }
    }
    Ok(out)
}

fn read_mcp_file(path: &Path) -> Result<Vec<u8>, i32> {
    let bytes = match read_bounded_file(path, MAX_STORE_FILE_BYTES) {
        ReadBounded::Missing => return Err(STATUS_MISSING),
        ReadBounded::Fallback => return Err(STATUS_FALLBACK),
        ReadBounded::Bytes(b) => b,
    };
    decode_mcp_bytes(&bytes)
}

// ─── 2. PluginStore (`PluginState`, `KnownPlugins`, `env.json`) Decode ──────

struct PluginStateWire {
    enabled: bool,
    installed_at: i64,
}

struct PluginStateSeed;

impl<'de> DeserializeSeed<'de> for PluginStateSeed {
    type Value = PluginStateWire;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for PluginStateSeed {
    type Value = PluginStateWire;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("PluginState object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut enabled = false;
        let mut installed_at = 0i64;
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "enabled" => {
                    if seen & (1 << 0) != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 0;
                    enabled = map.next_value_seed(StrictBoolSeed)?;
                }
                "installed_at" => {
                    if seen & (1 << 1) != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 1;
                    installed_at = map.next_value_seed(StrictI64Seed)?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }
        Ok(PluginStateWire {
            enabled,
            installed_at,
        })
    }
}

fn decode_plugin_state_bytes(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    if bytes.len() > MAX_STORE_FILE_BYTES || contains_surrogate_escape(bytes) {
        return Err(STATUS_FALLBACK);
    }
    let text = std::str::from_utf8(bytes).map_err(|_| STATUS_FALLBACK)?;
    let mut de = serde_json::Deserializer::from_str(text);
    let state = PluginStateSeed
        .deserialize(&mut de)
        .map_err(|_| STATUS_FALLBACK)?;
    de.end().map_err(|_| STATUS_FALLBACK)?;

    let mut out = Vec::with_capacity(13);
    push_wire_u32(&mut out, MAGIC_PLUGIN_STATE)?;
    push_wire_u8(&mut out, u8::from(state.enabled))?;
    push_wire_i64(&mut out, state.installed_at)?;
    Ok(out)
}

fn read_plugin_state_file(path: &Path) -> Result<Vec<u8>, i32> {
    let bytes = match read_bounded_file(path, MAX_STORE_FILE_BYTES) {
        ReadBounded::Missing => return Err(STATUS_MISSING),
        ReadBounded::Fallback => return Err(STATUS_FALLBACK),
        ReadBounded::Bytes(b) => b,
    };
    decode_plugin_state_bytes(&bytes)
}

struct KnownPluginsWire<'de> {
    ids: Vec<Cow<'de, str>>,
    updated_at: i64,
}

struct KnownPluginsSeed;

impl<'de> DeserializeSeed<'de> for KnownPluginsSeed {
    type Value = KnownPluginsWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for KnownPluginsSeed {
    type Value = KnownPluginsWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("KnownPlugins object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut ids: Vec<Cow<'de, str>> = Vec::new();
        let mut updated_at = 0i64;
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "ids" => {
                    if seen & (1 << 0) != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 0;
                    ids = map.next_value_seed(StringVecSeed)?;
                }
                "updated_at" => {
                    if seen & (1 << 1) != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 1;
                    updated_at = map.next_value_seed(StrictI64Seed)?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }
        Ok(KnownPluginsWire { ids, updated_at })
    }
}

fn decode_known_plugins_bytes(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    if bytes.len() > MAX_STORE_FILE_BYTES || contains_surrogate_escape(bytes) {
        return Err(STATUS_FALLBACK);
    }
    let text = std::str::from_utf8(bytes).map_err(|_| STATUS_FALLBACK)?;
    let mut de = serde_json::Deserializer::from_str(text);
    let known = KnownPluginsSeed
        .deserialize(&mut de)
        .map_err(|_| STATUS_FALLBACK)?;
    de.end().map_err(|_| STATUS_FALLBACK)?;

    let mut out = Vec::with_capacity(16 + known.ids.len().saturating_mul(32));
    push_wire_u32(&mut out, MAGIC_KNOWN_PLUGINS)?;
    push_wire_i64(&mut out, known.updated_at)?;
    push_wire_u32(&mut out, known.ids.len() as u32)?;
    for id in &known.ids {
        push_str_u16_wire(&mut out, id.as_ref())?;
    }
    Ok(out)
}

fn read_known_plugins_file(path: &Path) -> Result<Vec<u8>, i32> {
    let bytes = match read_bounded_file(path, MAX_STORE_FILE_BYTES) {
        ReadBounded::Missing => return Err(STATUS_MISSING),
        ReadBounded::Fallback => return Err(STATUS_FALLBACK),
        ReadBounded::Bytes(b) => b,
    };
    decode_known_plugins_bytes(&bytes)
}

fn decode_string_map_bytes(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    if bytes.len() > MAX_STORE_FILE_BYTES || contains_surrogate_escape(bytes) {
        return Err(STATUS_FALLBACK);
    }
    let text = std::str::from_utf8(bytes).map_err(|_| STATUS_FALLBACK)?;
    let mut de = serde_json::Deserializer::from_str(text);
    let entries = StringMapSeed
        .deserialize(&mut de)
        .map_err(|_| STATUS_FALLBACK)?;
    de.end().map_err(|_| STATUS_FALLBACK)?;

    let mut out = Vec::with_capacity(8 + entries.len().saturating_mul(64));
    push_wire_u32(&mut out, MAGIC_STRING_MAP)?;
    push_wire_u32(&mut out, entries.len() as u32)?;
    for (k, v) in &entries {
        push_str_u16_wire(&mut out, k.as_ref())?;
        push_str_u16_wire(&mut out, v.as_ref())?;
    }
    Ok(out)
}

fn read_string_map_file(path: &Path) -> Result<Vec<u8>, i32> {
    let bytes = match read_bounded_file(path, MAX_STORE_FILE_BYTES) {
        ReadBounded::Missing => return Err(STATUS_MISSING),
        ReadBounded::Fallback => return Err(STATUS_FALLBACK),
        ReadBounded::Bytes(b) => b,
    };
    decode_string_map_bytes(&bytes)
}

// ─── 3. SkillStore (`Set<String>`, `Map<String, SkillOrigin>`) Decode ───────

fn decode_string_set_bytes(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    if bytes.len() > MAX_STORE_FILE_BYTES || contains_surrogate_escape(bytes) {
        return Err(STATUS_FALLBACK);
    }
    let text = std::str::from_utf8(bytes).map_err(|_| STATUS_FALLBACK)?;
    let mut de = serde_json::Deserializer::from_str(text);
    let items = StringVecSeed
        .deserialize(&mut de)
        .map_err(|_| STATUS_FALLBACK)?;
    de.end().map_err(|_| STATUS_FALLBACK)?;

    let mut out = Vec::with_capacity(8 + items.len().saturating_mul(32));
    push_wire_u32(&mut out, MAGIC_STRING_SET)?;
    push_wire_u32(&mut out, items.len() as u32)?;
    for item in &items {
        push_str_u16_wire(&mut out, item.as_ref())?;
    }
    Ok(out)
}

fn read_string_set_file(path: &Path) -> Result<Vec<u8>, i32> {
    let bytes = match read_bounded_file(path, MAX_STORE_FILE_BYTES) {
        ReadBounded::Missing => return Err(STATUS_MISSING),
        ReadBounded::Fallback => return Err(STATUS_FALLBACK),
        ReadBounded::Bytes(b) => b,
    };
    decode_string_set_bytes(&bytes)
}

struct SkillOriginWire<'de> {
    source: Cow<'de, str>,
    url: Cow<'de, str>,
    at: i64,
}

struct SkillOriginSeed;

impl<'de> DeserializeSeed<'de> for SkillOriginSeed {
    type Value = SkillOriginWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for SkillOriginSeed {
    type Value = SkillOriginWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("SkillOrigin object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut source: Cow<'de, str> = Cow::Borrowed("user");
        let mut url: Cow<'de, str> = Cow::Borrowed("");
        let mut at = 0i64;
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "source" => {
                    if seen & (1 << 0) != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 0;
                    source = map.next_value_seed(CowStrSeed)?;
                }
                "url" => {
                    if seen & (1 << 1) != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 1;
                    url = map.next_value_seed(CowStrSeed)?;
                }
                "at" => {
                    if seen & (1 << 2) != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 2;
                    at = map.next_value_seed(StrictI64Seed)?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }
        Ok(SkillOriginWire { source, url, at })
    }
}

struct SkillOriginsMapSeed;

impl<'de> DeserializeSeed<'de> for SkillOriginsMapSeed {
    type Value = Vec<(Cow<'de, str>, SkillOriginWire<'de>)>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for SkillOriginsMapSeed {
    type Value = Vec<(Cow<'de, str>, SkillOriginWire<'de>)>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("SkillOrigin map")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let cap = map.size_hint().unwrap_or(0).min(16);
        let mut entries = Vec::with_capacity(cap);
        let mut seen: HashSet<Cow<'de, str>> = HashSet::with_capacity(cap);
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            if entries.len() >= MAX_COLLECTION_ITEMS {
                return Err(de::Error::custom("skill origins map exceeds limit"));
            }
            if !seen.insert(key.clone()) {
                return Err(de::Error::custom("duplicate key"));
            }
            let origin = map.next_value_seed(SkillOriginSeed)?;
            entries.push((key, origin));
        }
        Ok(entries)
    }
}

fn decode_skill_origins_bytes(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    if bytes.len() > MAX_STORE_FILE_BYTES || contains_surrogate_escape(bytes) {
        return Err(STATUS_FALLBACK);
    }
    let text = std::str::from_utf8(bytes).map_err(|_| STATUS_FALLBACK)?;
    let mut de = serde_json::Deserializer::from_str(text);
    let entries = SkillOriginsMapSeed
        .deserialize(&mut de)
        .map_err(|_| STATUS_FALLBACK)?;
    de.end().map_err(|_| STATUS_FALLBACK)?;

    let mut out = Vec::with_capacity(8 + entries.len().saturating_mul(64));
    push_wire_u32(&mut out, MAGIC_SKILL_ORIGINS)?;
    push_wire_u32(&mut out, entries.len() as u32)?;
    for (id, origin) in &entries {
        let src_code = match origin.source.as_ref() {
            "user" => SKILL_SRC_USER,
            "downloaded" => SKILL_SRC_DOWNLOADED,
            "builtin" => SKILL_SRC_BUILTIN,
            _ => SKILL_SRC_CUSTOM,
        };
        let mut flags = src_code;
        if !origin.url.is_empty() {
            flags |= SKILL_BIT_URL;
        }
        if origin.at != 0 {
            flags |= SKILL_BIT_AT;
        }
        push_wire_u8(&mut out, flags)?;
        push_str_u16_wire(&mut out, id.as_ref())?;
        if src_code == SKILL_SRC_CUSTOM {
            push_str_u16_wire(&mut out, origin.source.as_ref())?;
        }
        if !origin.url.is_empty() {
            push_str_u16_wire(&mut out, origin.url.as_ref())?;
        }
        if origin.at != 0 {
            push_wire_i64(&mut out, origin.at)?;
        }
    }
    Ok(out)
}

fn read_skill_origins_file(path: &Path) -> Result<Vec<u8>, i32> {
    let bytes = match read_bounded_file(path, MAX_STORE_FILE_BYTES) {
        ReadBounded::Missing => return Err(STATUS_MISSING),
        ReadBounded::Fallback => return Err(STATUS_FALLBACK),
        ReadBounded::Bytes(b) => b,
    };
    decode_skill_origins_bytes(&bytes)
}

// ─── 4. UserProfile (`ProfileState`) Decode ─────────────────────────────────

struct ProfileStateWire {
    last_profile_at: i64,
    profile_turn_mark: i32,
}

struct ProfileStateSeed;

impl<'de> DeserializeSeed<'de> for ProfileStateSeed {
    type Value = ProfileStateWire;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ProfileStateSeed {
    type Value = ProfileStateWire;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ProfileState object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut last_profile_at = 0i64;
        let mut profile_turn_mark = 0i32;
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "lastProfileAt" => {
                    if seen & (1 << 0) != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 0;
                    last_profile_at = map.next_value_seed(StrictI64Seed)?;
                }
                "profileTurnMark" => {
                    if seen & (1 << 1) != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 1;
                    profile_turn_mark = map.next_value_seed(StrictI32Seed)?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }
        Ok(ProfileStateWire {
            last_profile_at,
            profile_turn_mark,
        })
    }
}

fn decode_profile_state_bytes(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    if bytes.len() > MAX_STORE_FILE_BYTES || contains_surrogate_escape(bytes) {
        return Err(STATUS_FALLBACK);
    }
    let text = std::str::from_utf8(bytes).map_err(|_| STATUS_FALLBACK)?;
    let mut de = serde_json::Deserializer::from_str(text);
    let state = ProfileStateSeed
        .deserialize(&mut de)
        .map_err(|_| STATUS_FALLBACK)?;
    de.end().map_err(|_| STATUS_FALLBACK)?;

    let mut out = Vec::with_capacity(16);
    push_wire_u32(&mut out, MAGIC_PROFILE_STATE)?;
    push_wire_i64(&mut out, state.last_profile_at)?;
    push_wire_i32(&mut out, state.profile_turn_mark)?;
    Ok(out)
}

fn read_profile_state_file(path: &Path) -> Result<Vec<u8>, i32> {
    let bytes = match read_bounded_file(path, MAX_STORE_FILE_BYTES) {
        ReadBounded::Missing => return Err(STATUS_MISSING),
        ReadBounded::Fallback => return Err(STATUS_FALLBACK),
        ReadBounded::Bytes(b) => b,
    };
    decode_profile_state_bytes(&bytes)
}

// ─── 5. DrawerOrderStore (`DrawerOrder`) Decode ─────────────────────────────

struct DrawerOrderWire<'de> {
    pinned: Vec<Cow<'de, str>>,
    normal: Vec<Cow<'de, str>>,
}

struct DrawerOrderSeed;

impl<'de> DeserializeSeed<'de> for DrawerOrderSeed {
    type Value = DrawerOrderWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for DrawerOrderSeed {
    type Value = DrawerOrderWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("DrawerOrder object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut pinned: Vec<Cow<'de, str>> = Vec::new();
        let mut normal: Vec<Cow<'de, str>> = Vec::new();
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "pinned" => {
                    if seen & (1 << 0) != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 0;
                    pinned = map.next_value_seed(StringVecSeed)?;
                }
                "normal" => {
                    if seen & (1 << 1) != 0 {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 1;
                    normal = map.next_value_seed(StringVecSeed)?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }
        Ok(DrawerOrderWire { pinned, normal })
    }
}

fn decode_drawer_order_bytes(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    if bytes.len() > MAX_STORE_FILE_BYTES || contains_surrogate_escape(bytes) {
        return Err(STATUS_FALLBACK);
    }
    let text = std::str::from_utf8(bytes).map_err(|_| STATUS_FALLBACK)?;
    let mut de = serde_json::Deserializer::from_str(text);
    let order = DrawerOrderSeed
        .deserialize(&mut de)
        .map_err(|_| STATUS_FALLBACK)?;
    de.end().map_err(|_| STATUS_FALLBACK)?;

    let total = order.pinned.len().saturating_add(order.normal.len());
    let mut out = Vec::with_capacity(12 + total.saturating_mul(32));
    push_wire_u32(&mut out, MAGIC_DRAWER_ORDER)?;
    push_wire_u32(&mut out, order.pinned.len() as u32)?;
    push_wire_u32(&mut out, order.normal.len() as u32)?;
    for id in &order.pinned {
        push_str_u16_wire(&mut out, id.as_ref())?;
    }
    for id in &order.normal {
        push_str_u16_wire(&mut out, id.as_ref())?;
    }
    Ok(out)
}

fn read_drawer_order_file(path: &Path) -> Result<Vec<u8>, i32> {
    let bytes = match read_bounded_file(path, MAX_STORE_FILE_BYTES) {
        ReadBounded::Missing => return Err(STATUS_MISSING),
        ReadBounded::Fallback => return Err(STATUS_FALLBACK),
        ReadBounded::Bytes(b) => b,
    };
    decode_drawer_order_bytes(&bytes)
}

// ─── 6. PerfMonitor (`List<PerfRecord>`) Decode ─────────────────────────────

struct PerfRecordWire<'de> {
    at: i64,
    conversation_id: Cow<'de, str>,
    ttft_ms: i64,
    total_ms: i64,
    prompt_tokens: i32,
    completion_tokens: i32,
    cached_tokens: i32,
    tool_rounds: i32,
    wire_chars: i32,
}

impl Default for PerfRecordWire<'_> {
    fn default() -> Self {
        Self {
            at: 0,
            conversation_id: Cow::Borrowed(""),
            ttft_ms: 0,
            total_ms: 0,
            prompt_tokens: 0,
            completion_tokens: 0,
            cached_tokens: 0,
            tool_rounds: 0,
            wire_chars: 0,
        }
    }
}

struct PerfRecordSeed;

impl<'de> DeserializeSeed<'de> for PerfRecordSeed {
    type Value = PerfRecordWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for PerfRecordSeed {
    type Value = PerfRecordWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("PerfRecord object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u16;
        let mut out = PerfRecordWire::default();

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
                "at" => {
                    mark!(0);
                    out.at = map.next_value_seed(StrictI64Seed)?;
                }
                "conversationId" => {
                    mark!(1);
                    out.conversation_id = map.next_value_seed(CowStrSeed)?;
                }
                "ttftMs" => {
                    mark!(2);
                    out.ttft_ms = map.next_value_seed(StrictI64Seed)?;
                }
                "totalMs" => {
                    mark!(3);
                    out.total_ms = map.next_value_seed(StrictI64Seed)?;
                }
                "promptTokens" => {
                    mark!(4);
                    out.prompt_tokens = map.next_value_seed(StrictI32Seed)?;
                }
                "completionTokens" => {
                    mark!(5);
                    out.completion_tokens = map.next_value_seed(StrictI32Seed)?;
                }
                "cachedTokens" => {
                    mark!(6);
                    out.cached_tokens = map.next_value_seed(StrictI32Seed)?;
                }
                "toolRounds" => {
                    mark!(7);
                    out.tool_rounds = map.next_value_seed(StrictI32Seed)?;
                }
                "wireChars" => {
                    mark!(8);
                    out.wire_chars = map.next_value_seed(StrictI32Seed)?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }
        Ok(out)
    }
}

struct PerfRecordListSeed;

impl<'de> DeserializeSeed<'de> for PerfRecordListSeed {
    type Value = Vec<PerfRecordWire<'de>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for PerfRecordListSeed {
    type Value = Vec<PerfRecordWire<'de>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("PerfRecord array")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        let mut items = Vec::with_capacity(seq.size_hint().unwrap_or(0).min(64));
        while let Some(item) = seq.next_element_seed(PerfRecordSeed)? {
            if items.len() >= MAX_COLLECTION_ITEMS {
                return Err(de::Error::custom("perf record list exceeds limit"));
            }
            items.push(item);
        }
        Ok(items)
    }
}

fn decode_perf_records_bytes(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    if bytes.len() > MAX_STORE_FILE_BYTES || contains_surrogate_escape(bytes) {
        return Err(STATUS_FALLBACK);
    }
    let text = std::str::from_utf8(bytes).map_err(|_| STATUS_FALLBACK)?;
    let mut de = serde_json::Deserializer::from_str(text);
    let items = PerfRecordListSeed
        .deserialize(&mut de)
        .map_err(|_| STATUS_FALLBACK)?;
    de.end().map_err(|_| STATUS_FALLBACK)?;

    let mut out = Vec::with_capacity(8 + items.len().saturating_mul(64));
    push_wire_u32(&mut out, MAGIC_PERF_RECORDS)?;
    push_wire_u32(&mut out, items.len() as u32)?;
    for r in &items {
        let mut flags = 0u32;
        if r.at != 0 {
            flags |= PERF_BIT_AT;
        }
        if !r.conversation_id.is_empty() {
            flags |= PERF_BIT_CONVERSATION_ID;
        }
        if r.ttft_ms != 0 {
            flags |= PERF_BIT_TTFT_MS;
        }
        if r.total_ms != 0 {
            flags |= PERF_BIT_TOTAL_MS;
        }
        if r.prompt_tokens != 0 {
            flags |= PERF_BIT_PROMPT_TOKENS;
        }
        if r.completion_tokens != 0 {
            flags |= PERF_BIT_COMPLETION_TOKENS;
        }
        if r.cached_tokens != 0 {
            flags |= PERF_BIT_CACHED_TOKENS;
        }
        if r.tool_rounds != 0 {
            flags |= PERF_BIT_TOOL_ROUNDS;
        }
        if r.wire_chars != 0 {
            flags |= PERF_BIT_WIRE_CHARS;
        }
        push_wire_u32(&mut out, flags)?;
        if r.at != 0 {
            push_wire_i64(&mut out, r.at)?;
        }
        if !r.conversation_id.is_empty() {
            push_str_u16_wire(&mut out, r.conversation_id.as_ref())?;
        }
        if r.ttft_ms != 0 {
            push_wire_i64(&mut out, r.ttft_ms)?;
        }
        if r.total_ms != 0 {
            push_wire_i64(&mut out, r.total_ms)?;
        }
        if r.prompt_tokens != 0 {
            push_wire_i32(&mut out, r.prompt_tokens)?;
        }
        if r.completion_tokens != 0 {
            push_wire_i32(&mut out, r.completion_tokens)?;
        }
        if r.cached_tokens != 0 {
            push_wire_i32(&mut out, r.cached_tokens)?;
        }
        if r.tool_rounds != 0 {
            push_wire_i32(&mut out, r.tool_rounds)?;
        }
        if r.wire_chars != 0 {
            push_wire_i32(&mut out, r.wire_chars)?;
        }
    }
    Ok(out)
}

fn read_perf_records_file(path: &Path) -> Result<Vec<u8>, i32> {
    let bytes = match read_bounded_file(path, MAX_STORE_FILE_BYTES) {
        ReadBounded::Missing => return Err(STATUS_MISSING),
        ReadBounded::Fallback => return Err(STATUS_FALLBACK),
        ReadBounded::Bytes(b) => b,
    };
    decode_perf_records_bytes(&bytes)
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

fn write_opt_keyed_str<F>(
    out: &mut Vec<u8>,
    pretty: bool,
    depth: usize,
    any_field: &mut bool,
    key_quoted: &[u8],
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
        push_item_prefix(out, pretty, depth, !*any_field)?;
        push_raw(out, key_quoted)?;
        push_colon(out, pretty)?;
        push_json_quoted_u16_strict(out, units)?;
        *any_field = true;
        Ok(())
    })?;
    if !called {
        return Err(STATUS_REQUEST_ERROR);
    }
    Ok(())
}

// ─── 1. McpStore Encode (`encodeDefaults = true`, `prettyPrint = true`) ─────

fn encode_mcp_servers<F>(
    enabled_flags: &[i32],
    string_count: usize,
    pretty: bool,
    mut visit: F,
) -> Result<Vec<u8>, i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    let count = enabled_flags.len();
    if count > MAX_COLLECTION_ITEMS || count.checked_mul(6) != Some(string_count) {
        return Err(STATUS_REQUEST_ERROR);
    }
    if count == 0 {
        return Ok(b"[]".to_vec());
    }
    let mut out = Vec::with_capacity(count.saturating_mul(192).clamp(128, 512 * 1024));
    push_raw(&mut out, b"[")?;
    for (i, &flag) in enabled_flags.iter().enumerate() {
        let base = i * 6;
        push_item_prefix(&mut out, pretty, 1, i == 0)?;
        push_raw(&mut out, b"{")?;

        push_item_prefix(&mut out, pretty, 2, true)?;
        push_raw(&mut out, b"\"name\"")?;
        push_colon(&mut out, pretty)?;
        write_req_str(&mut out, base, &mut visit)?;

        push_item_prefix(&mut out, pretty, 2, false)?;
        push_raw(&mut out, b"\"transport\"")?;
        push_colon(&mut out, pretty)?;
        write_req_str(&mut out, base + 1, &mut visit)?;

        push_item_prefix(&mut out, pretty, 2, false)?;
        push_raw(&mut out, b"\"command\"")?;
        push_colon(&mut out, pretty)?;
        write_req_str(&mut out, base + 2, &mut visit)?;

        push_item_prefix(&mut out, pretty, 2, false)?;
        push_raw(&mut out, b"\"url\"")?;
        push_colon(&mut out, pretty)?;
        write_req_str(&mut out, base + 3, &mut visit)?;

        push_item_prefix(&mut out, pretty, 2, false)?;
        push_raw(&mut out, b"\"env\"")?;
        push_colon(&mut out, pretty)?;
        write_req_str(&mut out, base + 4, &mut visit)?;

        push_item_prefix(&mut out, pretty, 2, false)?;
        push_raw(&mut out, b"\"headers\"")?;
        push_colon(&mut out, pretty)?;
        write_req_str(&mut out, base + 5, &mut visit)?;

        push_item_prefix(&mut out, pretty, 2, false)?;
        push_raw(&mut out, b"\"enabled\"")?;
        push_colon(&mut out, pretty)?;
        push_bool(&mut out, flag != 0)?;

        push_close(&mut out, pretty, 1, true, b"}")?;
    }
    push_close(&mut out, pretty, 0, true, b"]")?;
    Ok(out)
}

// ─── 2. PluginStore Encode (`PluginState`, `KnownPlugins`, `StringMap`) ─────

fn encode_plugin_state(enabled: bool, installed_at: i64, pretty: bool) -> Result<Vec<u8>, i32> {
    let mut out = Vec::with_capacity(64);
    push_raw(&mut out, b"{")?;
    push_item_prefix(&mut out, pretty, 1, true)?;
    push_raw(&mut out, b"\"enabled\"")?;
    push_colon(&mut out, pretty)?;
    push_bool(&mut out, enabled)?;

    push_item_prefix(&mut out, pretty, 1, false)?;
    push_raw(&mut out, b"\"installed_at\"")?;
    push_colon(&mut out, pretty)?;
    push_i64(&mut out, installed_at)?;

    push_close(&mut out, pretty, 0, true, b"}")?;
    Ok(out)
}

fn encode_known_plugins<F>(
    id_count: usize,
    updated_at: i64,
    pretty: bool,
    mut visit: F,
) -> Result<Vec<u8>, i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    if id_count > MAX_COLLECTION_ITEMS {
        return Err(STATUS_REQUEST_ERROR);
    }
    let mut out = Vec::with_capacity(64 + id_count.saturating_mul(24));
    push_raw(&mut out, b"{")?;

    push_item_prefix(&mut out, pretty, 1, true)?;
    push_raw(&mut out, b"\"ids\"")?;
    push_colon(&mut out, pretty)?;
    push_raw(&mut out, b"[")?;
    for i in 0..id_count {
        push_item_prefix(&mut out, pretty, 2, i == 0)?;
        write_req_str(&mut out, i, &mut visit)?;
    }
    push_close(&mut out, pretty, 1, id_count > 0, b"]")?;

    push_item_prefix(&mut out, pretty, 1, false)?;
    push_raw(&mut out, b"\"updated_at\"")?;
    push_colon(&mut out, pretty)?;
    push_i64(&mut out, updated_at)?;

    push_close(&mut out, pretty, 0, true, b"}")?;
    Ok(out)
}

fn encode_string_map<F>(
    pair_count: usize,
    string_count: usize,
    pretty: bool,
    mut visit: F,
) -> Result<Vec<u8>, i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    if pair_count > MAX_COLLECTION_ITEMS || pair_count.checked_mul(2) != Some(string_count) {
        return Err(STATUS_REQUEST_ERROR);
    }
    if pair_count == 0 {
        return Ok(b"{}".to_vec());
    }
    let mut out = Vec::with_capacity(pair_count.saturating_mul(48).clamp(32, 256 * 1024));
    push_raw(&mut out, b"{")?;
    for i in 0..pair_count {
        let base = i * 2;
        push_item_prefix(&mut out, pretty, 1, i == 0)?;
        write_req_str(&mut out, base, &mut visit)?;
        push_colon(&mut out, pretty)?;
        write_req_str(&mut out, base + 1, &mut visit)?;
    }
    push_close(&mut out, pretty, 0, true, b"}")?;
    Ok(out)
}

// ─── 3. SkillStore Encode (`Set<String>`, `Map<String, SkillOrigin>`) ───────

fn encode_string_set<F>(count: usize, pretty: bool, mut visit: F) -> Result<Vec<u8>, i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    if count > MAX_COLLECTION_ITEMS {
        return Err(STATUS_REQUEST_ERROR);
    }
    if count == 0 {
        return Ok(b"[]".to_vec());
    }
    let mut out = Vec::with_capacity(count.saturating_mul(24).clamp(32, 256 * 1024));
    push_raw(&mut out, b"[")?;
    for i in 0..count {
        push_item_prefix(&mut out, pretty, 1, i == 0)?;
        write_req_str(&mut out, i, &mut visit)?;
    }
    push_close(&mut out, pretty, 0, true, b"]")?;
    Ok(out)
}

/// Encode `Map<String, SkillOrigin>` with `encodeDefaults = false` (matches `SkillStore.json`).
/// String layout per entry `i`:
/// - `i * 3 + 0`: map key `id` (required non-null)
/// - `i * 3 + 1`: `source` (null when equal to default `"user"`)
/// - `i * 3 + 2`: `url` (null when equal to default `""`)
/// `ats[i]`: `at` (`0` omitted).
fn encode_skill_origins<F>(
    ats: &[i64],
    string_count: usize,
    pretty: bool,
    mut visit: F,
) -> Result<Vec<u8>, i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    let count = ats.len();
    if count > MAX_COLLECTION_ITEMS || count.checked_mul(3) != Some(string_count) {
        return Err(STATUS_REQUEST_ERROR);
    }
    if count == 0 {
        return Ok(b"{}".to_vec());
    }
    let mut out = Vec::with_capacity(count.saturating_mul(96).clamp(64, 512 * 1024));
    push_raw(&mut out, b"{")?;
    for (i, &at) in ats.iter().enumerate() {
        let base = i * 3;
        push_item_prefix(&mut out, pretty, 1, i == 0)?;
        write_req_str(&mut out, base, &mut visit)?;
        push_colon(&mut out, pretty)?;
        push_raw(&mut out, b"{")?;

        let mut any_field = false;
        write_opt_keyed_str(
            &mut out,
            pretty,
            2,
            &mut any_field,
            b"\"source\"",
            base + 1,
            &mut visit,
        )?;
        write_opt_keyed_str(
            &mut out,
            pretty,
            2,
            &mut any_field,
            b"\"url\"",
            base + 2,
            &mut visit,
        )?;
        if at != 0 {
            push_item_prefix(&mut out, pretty, 2, !any_field)?;
            push_raw(&mut out, b"\"at\"")?;
            push_colon(&mut out, pretty)?;
            push_i64(&mut out, at)?;
            any_field = true;
        }
        push_close(&mut out, pretty, 1, any_field, b"}")?;
    }
    push_close(&mut out, pretty, 0, true, b"}")?;
    Ok(out)
}

// ─── 4. UserProfile Encode (`ProfileState`: compact + encodeDefaults) ───────

fn encode_profile_state(last_profile_at: i64, profile_turn_mark: i32) -> Result<Vec<u8>, i32> {
    let mut out = Vec::with_capacity(64);
    push_raw(&mut out, b"{\"lastProfileAt\":")?;
    push_i64(&mut out, last_profile_at)?;
    push_raw(&mut out, b",\"profileTurnMark\":")?;
    push_i64(&mut out, i64::from(profile_turn_mark))?;
    push_raw(&mut out, b"}")?;
    Ok(out)
}

// ─── 5. DrawerOrderStore Encode (compact, encodeDefaults = false) ───────────

fn encode_drawer_order<F>(
    pinned_count: usize,
    normal_count: usize,
    string_count: usize,
    mut visit: F,
) -> Result<Vec<u8>, i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    if pinned_count > MAX_COLLECTION_ITEMS
        || normal_count > MAX_COLLECTION_ITEMS
        || pinned_count.checked_add(normal_count) != Some(string_count)
    {
        return Err(STATUS_REQUEST_ERROR);
    }
    if pinned_count == 0 && normal_count == 0 {
        return Ok(b"{}".to_vec());
    }
    let mut out = Vec::with_capacity(32 + string_count.saturating_mul(24));
    push_raw(&mut out, b"{")?;
    let mut first = true;
    if pinned_count > 0 {
        push_raw(&mut out, b"\"pinned\":[")?;
        for i in 0..pinned_count {
            if i > 0 {
                push_raw(&mut out, b",")?;
            }
            write_req_str(&mut out, i, &mut visit)?;
        }
        push_raw(&mut out, b"]")?;
        first = false;
    }
    if normal_count > 0 {
        if !first {
            push_raw(&mut out, b",")?;
        }
        push_raw(&mut out, b"\"normal\":[")?;
        for i in 0..normal_count {
            if i > 0 {
                push_raw(&mut out, b",")?;
            }
            write_req_str(&mut out, pinned_count + i, &mut visit)?;
        }
        push_raw(&mut out, b"]")?;
    }
    push_raw(&mut out, b"}")?;
    Ok(out)
}

// ─── 6. PerfMonitor Encode (`List<PerfRecord>`: compact + encodeDefaults) ───

fn encode_perf_records<F>(
    longs: &[i64],
    ints: &[i32],
    string_count: usize,
    mut visit: F,
) -> Result<Vec<u8>, i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    let count = string_count;
    if count > MAX_COLLECTION_ITEMS
        || count.checked_mul(3) != Some(longs.len())
        || count.checked_mul(5) != Some(ints.len())
    {
        return Err(STATUS_REQUEST_ERROR);
    }
    if count == 0 {
        return Ok(b"[]".to_vec());
    }
    let mut out = Vec::with_capacity(count.saturating_mul(176).clamp(128, 512 * 1024));
    push_raw(&mut out, b"[")?;
    for i in 0..count {
        let lbase = i * 3;
        let ibase = i * 5;
        if i > 0 {
            push_raw(&mut out, b",")?;
        }
        push_raw(&mut out, b"{\"at\":")?;
        push_i64(&mut out, longs[lbase])?;
        push_raw(&mut out, b",\"conversationId\":")?;
        write_req_str(&mut out, i, &mut visit)?;
        push_raw(&mut out, b",\"ttftMs\":")?;
        push_i64(&mut out, longs[lbase + 1])?;
        push_raw(&mut out, b",\"totalMs\":")?;
        push_i64(&mut out, longs[lbase + 2])?;
        push_raw(&mut out, b",\"promptTokens\":")?;
        push_i64(&mut out, i64::from(ints[ibase]))?;
        push_raw(&mut out, b",\"completionTokens\":")?;
        push_i64(&mut out, i64::from(ints[ibase + 1]))?;
        push_raw(&mut out, b",\"cachedTokens\":")?;
        push_i64(&mut out, i64::from(ints[ibase + 2]))?;
        push_raw(&mut out, b",\"toolRounds\":")?;
        push_i64(&mut out, i64::from(ints[ibase + 3]))?;
        push_raw(&mut out, b",\"wireChars\":")?;
        push_i64(&mut out, i64::from(ints[ibase + 4]))?;
        push_raw(&mut out, b"}")?;
    }
    push_raw(&mut out, b"]")?;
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

// ─── 1. McpStore FFI ────────────────────────────────────────────────────────

/// # Safety
/// `path` (`path_len` UTF-8 bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_mcp_read_file(
    path: *const u8,
    path_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_file_ffi(path, path_len, output, read_mcp_file)
}

/// # Safety
/// `bytes` (`bytes_len` readable bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_mcp_decode(
    bytes: *const u8,
    bytes_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_bytes_ffi(bytes, bytes_len, output, decode_mcp_bytes)
}

/// # Safety
/// `enabled_flags` and `output` must remain valid; when `string_count > 0`, `visit_string` must
/// synchronously visit indices `0..string_count`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_mcp_encode(
    enabled_flags: *const i32,
    enabled_len: usize,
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
        let bytes = encode_mcp_servers(enabled_slice, string_count, pretty, |idx, cb| {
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

// ─── 2. PluginStore FFI ─────────────────────────────────────────────────────

/// # Safety
/// `path` (`path_len` UTF-8 bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_plugin_state_read_file(
    path: *const u8,
    path_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_file_ffi(path, path_len, output, read_plugin_state_file)
}

/// # Safety
/// `bytes` (`bytes_len` readable bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_plugin_state_decode(
    bytes: *const u8,
    bytes_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_bytes_ffi(bytes, bytes_len, output, decode_plugin_state_bytes)
}

/// # Safety
/// `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_plugin_state_encode(
    enabled: bool,
    installed_at: i64,
    pretty: bool,
    output: *mut SearchBuffer,
) -> i32 {
    if let Err(code) = reset_output(output) {
        return code;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let bytes = encode_plugin_state(enabled, installed_at, pretty)?;
        write_search_buffer(bytes, output);
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

/// # Safety
/// `path` (`path_len` UTF-8 bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_known_plugins_read_file(
    path: *const u8,
    path_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_file_ffi(path, path_len, output, read_known_plugins_file)
}

/// # Safety
/// `bytes` (`bytes_len` readable bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_known_plugins_decode(
    bytes: *const u8,
    bytes_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_bytes_ffi(bytes, bytes_len, output, decode_known_plugins_bytes)
}

/// # Safety
/// `output` must remain valid; when `id_count > 0`, `visit_string` must synchronously visit
/// indices `0..id_count`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_known_plugins_encode(
    id_count: usize,
    updated_at: i64,
    pretty: bool,
    visit_string: Option<VisitStringFn>,
    visit_ctx: *mut c_void,
    output: *mut SearchBuffer,
) -> i32 {
    if let Err(code) = reset_output(output) {
        return code;
    }
    if id_count != 0 && visit_string.is_none() {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let bytes = encode_known_plugins(id_count, updated_at, pretty, |idx, cb| {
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

/// # Safety
/// `path` (`path_len` UTF-8 bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_string_map_read_file(
    path: *const u8,
    path_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_file_ffi(path, path_len, output, read_string_map_file)
}

/// # Safety
/// `bytes` (`bytes_len` readable bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_string_map_decode(
    bytes: *const u8,
    bytes_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_bytes_ffi(bytes, bytes_len, output, decode_string_map_bytes)
}

/// # Safety
/// `output` must remain valid; when `string_count > 0`, `visit_string` must synchronously visit
/// indices `0..string_count`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_string_map_encode(
    pair_count: usize,
    string_count: usize,
    pretty: bool,
    visit_string: Option<VisitStringFn>,
    visit_ctx: *mut c_void,
    output: *mut SearchBuffer,
) -> i32 {
    if let Err(code) = reset_output(output) {
        return code;
    }
    if string_count != 0 && visit_string.is_none() {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let bytes = encode_string_map(pair_count, string_count, pretty, |idx, cb| {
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

// ─── 3. SkillStore FFI ──────────────────────────────────────────────────────

/// # Safety
/// `path` (`path_len` UTF-8 bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_string_set_read_file(
    path: *const u8,
    path_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_file_ffi(path, path_len, output, read_string_set_file)
}

/// # Safety
/// `bytes` (`bytes_len` readable bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_string_set_decode(
    bytes: *const u8,
    bytes_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_bytes_ffi(bytes, bytes_len, output, decode_string_set_bytes)
}

/// # Safety
/// `output` must remain valid; when `count > 0`, `visit_string` must synchronously visit
/// indices `0..count`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_string_set_encode(
    count: usize,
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
        let bytes = encode_string_set(count, pretty, |idx, cb| {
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

/// # Safety
/// `path` (`path_len` UTF-8 bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_skill_origins_read_file(
    path: *const u8,
    path_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_file_ffi(path, path_len, output, read_skill_origins_file)
}

/// # Safety
/// `bytes` (`bytes_len` readable bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_skill_origins_decode(
    bytes: *const u8,
    bytes_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_bytes_ffi(bytes, bytes_len, output, decode_skill_origins_bytes)
}

/// # Safety
/// `ats` and `output` must remain valid; when `string_count > 0`, `visit_string` must synchronously
/// visit indices `0..string_count`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_skill_origins_encode(
    ats: *const i64,
    ats_len: usize,
    string_count: usize,
    pretty: bool,
    visit_string: Option<VisitStringFn>,
    visit_ctx: *mut c_void,
    output: *mut SearchBuffer,
) -> i32 {
    if let Err(code) = reset_output(output) {
        return code;
    }
    if (ats_len != 0 && ats.is_null()) || (string_count != 0 && visit_string.is_none()) {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let ats_slice = if ats_len == 0 {
            &[]
        } else {
            // SAFETY: non-null when ats_len > 0.
            unsafe { slice::from_raw_parts(ats, ats_len) }
        };
        let bytes = encode_skill_origins(ats_slice, string_count, pretty, |idx, cb| {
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

// ─── 4. UserProfile FFI ─────────────────────────────────────────────────────

/// # Safety
/// `path` (`path_len` UTF-8 bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_profile_state_read_file(
    path: *const u8,
    path_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_file_ffi(path, path_len, output, read_profile_state_file)
}

/// # Safety
/// `bytes` (`bytes_len` readable bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_profile_state_decode(
    bytes: *const u8,
    bytes_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_bytes_ffi(bytes, bytes_len, output, decode_profile_state_bytes)
}

/// # Safety
/// `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_profile_state_encode(
    last_profile_at: i64,
    profile_turn_mark: i32,
    output: *mut SearchBuffer,
) -> i32 {
    if let Err(code) = reset_output(output) {
        return code;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let bytes = encode_profile_state(last_profile_at, profile_turn_mark)?;
        write_search_buffer(bytes, output);
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

// ─── 5. DrawerOrderStore FFI ────────────────────────────────────────────────

/// # Safety
/// `path` (`path_len` UTF-8 bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_drawer_order_read_file(
    path: *const u8,
    path_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_file_ffi(path, path_len, output, read_drawer_order_file)
}

/// # Safety
/// `bytes` (`bytes_len` readable bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_drawer_order_decode(
    bytes: *const u8,
    bytes_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_bytes_ffi(bytes, bytes_len, output, decode_drawer_order_bytes)
}

/// # Safety
/// `output` must remain valid; when `string_count > 0`, `visit_string` must synchronously visit
/// indices `0..string_count`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_drawer_order_encode(
    pinned_count: usize,
    normal_count: usize,
    string_count: usize,
    visit_string: Option<VisitStringFn>,
    visit_ctx: *mut c_void,
    output: *mut SearchBuffer,
) -> i32 {
    if let Err(code) = reset_output(output) {
        return code;
    }
    if string_count != 0 && visit_string.is_none() {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let bytes = encode_drawer_order(pinned_count, normal_count, string_count, |idx, cb| {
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

// ─── 6. PerfMonitor FFI ─────────────────────────────────────────────────────

/// # Safety
/// `path` (`path_len` UTF-8 bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_perf_records_read_file(
    path: *const u8,
    path_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_file_ffi(path, path_len, output, read_perf_records_file)
}

/// # Safety
/// `bytes` (`bytes_len` readable bytes) and `output` must remain valid for this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_perf_records_decode(
    bytes: *const u8,
    bytes_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_bytes_ffi(bytes, bytes_len, output, decode_perf_records_bytes)
}

/// # Safety
/// `longs`, `ints`, and `output` must remain valid; when `string_count > 0`, `visit_string` must
/// synchronously visit indices `0..string_count`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_perf_records_encode(
    longs: *const i64,
    longs_len: usize,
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
    if (longs_len != 0 && longs.is_null())
        || (ints_len != 0 && ints.is_null())
        || (string_count != 0 && visit_string.is_none())
    {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let longs_slice = if longs_len == 0 {
            &[]
        } else {
            // SAFETY: non-null when longs_len > 0.
            unsafe { slice::from_raw_parts(longs, longs_len) }
        };
        let ints_slice = if ints_len == 0 {
            &[]
        } else {
            // SAFETY: non-null when ints_len > 0.
            unsafe { slice::from_raw_parts(ints, ints_len) }
        };
        let bytes = encode_perf_records(longs_slice, ints_slice, string_count, |idx, cb| {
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

// ─── Unit Tests ─────────────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    struct WireReader<'a> {
        bytes: &'a [u8],
        pos: usize,
    }

    impl<'a> WireReader<'a> {
        fn new(bytes: &'a [u8]) -> Self {
            Self { bytes, pos: 0 }
        }
        fn u8(&mut self) -> u8 {
            let v = self.bytes[self.pos];
            self.pos += 1;
            v
        }
        fn u32(&mut self) -> u32 {
            let v = u32::from_le_bytes(self.bytes[self.pos..self.pos + 4].try_into().unwrap());
            self.pos += 4;
            v
        }
        fn i32(&mut self) -> i32 {
            let v = i32::from_le_bytes(self.bytes[self.pos..self.pos + 4].try_into().unwrap());
            self.pos += 4;
            v
        }
        fn i64(&mut self) -> i64 {
            let v = i64::from_le_bytes(self.bytes[self.pos..self.pos + 8].try_into().unwrap());
            self.pos += 8;
            v
        }
        fn str(&mut self) -> String {
            let len = self.u32() as usize;
            let mut units = Vec::with_capacity(len);
            for _ in 0..len {
                let u =
                    u16::from_le_bytes(self.bytes[self.pos..self.pos + 2].try_into().unwrap());
                self.pos += 2;
                units.push(u);
            }
            String::from_utf16(&units).unwrap()
        }
        fn assert_eof(&self) {
            assert_eq!(self.pos, self.bytes.len(), "unexpected trailing wire bytes");
        }
    }

    fn vec_u16_visitor(
        items: &[Option<Vec<u16>>],
    ) -> impl FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32> + '_
    {
        move |idx, cb| match items.get(idx) {
            Some(Some(units)) => cb(Some(units.as_slice())),
            Some(None) => cb(None),
            None => Err(STATUS_REQUEST_ERROR),
        }
    }

    fn u16_opt(s: Option<&str>) -> Option<Vec<u16>> {
        s.map(|v| v.encode_utf16().collect())
    }

    fn temp_dir(tag: &str) -> std::path::PathBuf {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("sx-cfg-stores-{tag}-{nonce}"));
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn mcp_encode_decode_roundtrip_and_strict_fallback() {
        assert_eq!(
            encode_mcp_servers(&[], 0, true, vec_u16_visitor(&[])).unwrap(),
            b"[]"
        );
        let strings = vec![
            u16_opt(Some("github")),
            u16_opt(Some("http")),
            u16_opt(Some("")),
            u16_opt(Some("https://api.example.com/mcp")),
            u16_opt(Some("")),
            u16_opt(Some("Authorization: Bearer 🚀")),
            u16_opt(Some("local")),
            u16_opt(Some("custom-wire")),
            u16_opt(Some("npx -y \"srv\"\n")),
            u16_opt(Some("")),
            u16_opt(Some("TOKEN=1\t2")),
            u16_opt(Some("")),
        ];
        let encoded = encode_mcp_servers(&[1, 0], strings.len(), true, vec_u16_visitor(&strings))
            .unwrap();
        let expected = concat!(
            "[\n",
            "    {\n",
            "        \"name\": \"github\",\n",
            "        \"transport\": \"http\",\n",
            "        \"command\": \"\",\n",
            "        \"url\": \"https://api.example.com/mcp\",\n",
            "        \"env\": \"\",\n",
            "        \"headers\": \"Authorization: Bearer 🚀\",\n",
            "        \"enabled\": true\n",
            "    },\n",
            "    {\n",
            "        \"name\": \"local\",\n",
            "        \"transport\": \"custom-wire\",\n",
            "        \"command\": \"npx -y \\\"srv\\\"\\n\",\n",
            "        \"url\": \"\",\n",
            "        \"env\": \"TOKEN=1\\t2\",\n",
            "        \"headers\": \"\",\n",
            "        \"enabled\": false\n",
            "    }\n",
            "]"
        );
        assert_eq!(std::str::from_utf8(&encoded).unwrap(), expected);

        let wire = decode_mcp_bytes(&encoded).unwrap();
        let mut r = WireReader::new(&wire);
        assert_eq!(r.u32(), MAGIC_MCP);
        assert_eq!(r.u32(), 2);
        let f0 = r.u32();
        assert_eq!(f0, MCP_TRANSPORT_HTTP | MCP_BIT_URL | MCP_BIT_HEADERS);
        assert_eq!(r.str(), "github");
        assert_eq!(r.str(), "https://api.example.com/mcp");
        assert_eq!(r.str(), "Authorization: Bearer 🚀");
        let f1 = r.u32();
        assert_eq!(
            f1,
            MCP_TRANSPORT_CUSTOM | MCP_BIT_COMMAND | MCP_BIT_ENV | MCP_BIT_DISABLED
        );
        assert_eq!(r.str(), "local");
        assert_eq!(r.str(), "custom-wire");
        assert_eq!(r.str(), "npx -y \"srv\"\n");
        assert_eq!(r.str(), "TOKEN=1\t2");
        r.assert_eof();

        // Unknown keys ignored, defaults preserved
        let minimal = decode_mcp_bytes(br#"[{"name":"only","future":{"nested":[1,2]}}]"#).unwrap();
        let mut mr = WireReader::new(&minimal);
        assert_eq!(mr.u32(), MAGIC_MCP);
        assert_eq!(mr.u32(), 1);
        assert_eq!(mr.u32(), MCP_TRANSPORT_STDIO);
        assert_eq!(mr.str(), "only");
        mr.assert_eof();

        // Strict fallback cases
        assert_eq!(decode_mcp_bytes(br#"[{}]"#), Err(STATUS_FALLBACK)); // missing name
        assert_eq!(
            decode_mcp_bytes(br#"[{"name":"a","name":"b"}]"#),
            Err(STATUS_FALLBACK)
        ); // duplicate key
        assert_eq!(
            decode_mcp_bytes(br#"[{"name":"a","enabled":"true"}]"#),
            Err(STATUS_FALLBACK)
        ); // quoted bool
        assert_eq!(
            decode_mcp_bytes(br#"[{"name":"\uD83D\uDE80"}]"#),
            Err(STATUS_FALLBACK)
        ); // surrogate escape
        assert_eq!(decode_mcp_bytes(b"[not json"), Err(STATUS_FALLBACK));
    }

    #[test]
    fn plugin_state_known_and_env_roundtrip_and_strict_fallback() {
        // PluginState (snake_case, prettyPrint + encodeDefaults)
        let st = encode_plugin_state(true, 1_772_400_000_000, true).unwrap();
        assert_eq!(
            std::str::from_utf8(&st).unwrap(),
            "{\n    \"enabled\": true,\n    \"installed_at\": 1772400000000\n}"
        );
        let st_wire = decode_plugin_state_bytes(&st).unwrap();
        let mut r = WireReader::new(&st_wire);
        assert_eq!(r.u32(), MAGIC_PLUGIN_STATE);
        assert_eq!(r.u8(), 1);
        assert_eq!(r.i64(), 1_772_400_000_000);
        r.assert_eof();
        // Defaults when empty object
        let st_def = decode_plugin_state_bytes(b"{}").unwrap();
        let mut r = WireReader::new(&st_def);
        assert_eq!(r.u32(), MAGIC_PLUGIN_STATE);
        assert_eq!(r.u8(), 0);
        assert_eq!(r.i64(), 0);
        r.assert_eof();
        // Strict fallbacks
        assert_eq!(
            decode_plugin_state_bytes(br#"{"installed_at":"123"}"#),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_plugin_state_bytes(br#"{"installed_at":-0.0}"#),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_plugin_state_bytes(br#"{"enabled":true,"enabled":false}"#),
            Err(STATUS_FALLBACK)
        );

        // KnownPlugins (snake_case, empty and non-empty ids)
        let kp_empty = encode_known_plugins(0, 0, true, vec_u16_visitor(&[])).unwrap();
        assert_eq!(
            std::str::from_utf8(&kp_empty).unwrap(),
            "{\n    \"ids\": [],\n    \"updated_at\": 0\n}"
        );
        let kp_ids = vec![u16_opt(Some("alpha")), u16_opt(Some("插件🚀"))];
        let kp = encode_known_plugins(2, 99, true, vec_u16_visitor(&kp_ids)).unwrap();
        assert_eq!(
            std::str::from_utf8(&kp).unwrap(),
            "{\n    \"ids\": [\n        \"alpha\",\n        \"插件🚀\"\n    ],\n    \"updated_at\": 99\n}"
        );
        let kp_wire = decode_known_plugins_bytes(&kp).unwrap();
        let mut r = WireReader::new(&kp_wire);
        assert_eq!(r.u32(), MAGIC_KNOWN_PLUGINS);
        assert_eq!(r.i64(), 99);
        assert_eq!(r.u32(), 2);
        assert_eq!(r.str(), "alpha");
        assert_eq!(r.str(), "插件🚀");
        r.assert_eof();

        // StringMap (env.json)
        assert_eq!(
            encode_string_map(0, 0, true, vec_u16_visitor(&[])).unwrap(),
            b"{}"
        );
        let env_pairs = vec![
            u16_opt(Some("API_KEY")),
            u16_opt(Some("enc1:abc")),
            u16_opt(Some("HOST")),
            u16_opt(Some("https://x")),
        ];
        let env_json =
            encode_string_map(2, env_pairs.len(), true, vec_u16_visitor(&env_pairs)).unwrap();
        assert_eq!(
            std::str::from_utf8(&env_json).unwrap(),
            "{\n    \"API_KEY\": \"enc1:abc\",\n    \"HOST\": \"https://x\"\n}"
        );
        let env_wire = decode_string_map_bytes(&env_json).unwrap();
        let mut r = WireReader::new(&env_wire);
        assert_eq!(r.u32(), MAGIC_STRING_MAP);
        assert_eq!(r.u32(), 2);
        assert_eq!(r.str(), "API_KEY");
        assert_eq!(r.str(), "enc1:abc");
        assert_eq!(r.str(), "HOST");
        assert_eq!(r.str(), "https://x");
        r.assert_eof();
        // Duplicate key in env.json must fall back
        assert_eq!(
            decode_string_map_bytes(br#"{"A":"1","A":"2"}"#),
            Err(STATUS_FALLBACK)
        );
    }

    #[test]
    fn skill_state_and_origins_roundtrip_and_encode_defaults_false() {
        // StringSet
        assert_eq!(
            encode_string_set(0, true, vec_u16_visitor(&[])).unwrap(),
            b"[]"
        );
        let disabled = vec![u16_opt(Some("skill-a")), u16_opt(Some("技能🚀"))];
        let set_json = encode_string_set(2, true, vec_u16_visitor(&disabled)).unwrap();
        assert_eq!(
            std::str::from_utf8(&set_json).unwrap(),
            "[\n    \"skill-a\",\n    \"技能🚀\"\n]"
        );
        let set_wire = decode_string_set_bytes(&set_json).unwrap();
        let mut r = WireReader::new(&set_wire);
        assert_eq!(r.u32(), MAGIC_STRING_SET);
        assert_eq!(r.u32(), 2);
        assert_eq!(r.str(), "skill-a");
        assert_eq!(r.str(), "技能🚀");
        r.assert_eof();

        // SkillOrigins (prettyPrint = true, encodeDefaults = false)
        assert_eq!(
            encode_skill_origins(&[], 0, true, vec_u16_visitor(&[])).unwrap(),
            b"{}"
        );
        let origin_strs = vec![
            // Entry 0: all defaults -> {}
            u16_opt(Some("local-default")),
            None,
            None,
            // Entry 1: downloaded with url + at
            u16_opt(Some("dl")),
            u16_opt(Some("downloaded")),
            u16_opt(Some("https://e.com/a.md")),
            // Entry 2: custom source, no url, at = 0
            u16_opt(Some("ext")),
            u16_opt(Some("custom")),
            None,
        ];
        let orig_json = encode_skill_origins(
            &[0, 12345, 0],
            origin_strs.len(),
            true,
            vec_u16_visitor(&origin_strs),
        )
        .unwrap();
        let expected = concat!(
            "{\n",
            "    \"local-default\": {},\n",
            "    \"dl\": {\n",
            "        \"source\": \"downloaded\",\n",
            "        \"url\": \"https://e.com/a.md\",\n",
            "        \"at\": 12345\n",
            "    },\n",
            "    \"ext\": {\n",
            "        \"source\": \"custom\"\n",
            "    }\n",
            "}"
        );
        assert_eq!(std::str::from_utf8(&orig_json).unwrap(), expected);

        let orig_wire = decode_skill_origins_bytes(&orig_json).unwrap();
        let mut r = WireReader::new(&orig_wire);
        assert_eq!(r.u32(), MAGIC_SKILL_ORIGINS);
        assert_eq!(r.u32(), 3);
        assert_eq!(r.u8(), SKILL_SRC_USER);
        assert_eq!(r.str(), "local-default");
        assert_eq!(r.u8(), SKILL_SRC_DOWNLOADED | SKILL_BIT_URL | SKILL_BIT_AT);
        assert_eq!(r.str(), "dl");
        assert_eq!(r.str(), "https://e.com/a.md");
        assert_eq!(r.i64(), 12345);
        assert_eq!(r.u8(), SKILL_SRC_CUSTOM);
        assert_eq!(r.str(), "ext");
        assert_eq!(r.str(), "custom");
        r.assert_eof();

        // Duplicate outer key or duplicate inner key must fall back
        assert_eq!(
            decode_skill_origins_bytes(br#"{"a":{},"a":{}}"#),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_skill_origins_bytes(br#"{"a":{"at":1,"at":2}}"#),
            Err(STATUS_FALLBACK)
        );
    }

    #[test]
    fn profile_state_drawer_order_and_perf_records_roundtrip() {
        // ProfileState (compact + encodeDefaults)
        let ps = encode_profile_state(1_772_400_000_000, 7).unwrap();
        assert_eq!(
            std::str::from_utf8(&ps).unwrap(),
            r#"{"lastProfileAt":1772400000000,"profileTurnMark":7}"#
        );
        let ps_wire = decode_profile_state_bytes(&ps).unwrap();
        let mut r = WireReader::new(&ps_wire);
        assert_eq!(r.u32(), MAGIC_PROFILE_STATE);
        assert_eq!(r.i64(), 1_772_400_000_000);
        assert_eq!(r.i32(), 7);
        r.assert_eof();
        assert_eq!(
            decode_profile_state_bytes(br#"{"profileTurnMark":999999999999}"#),
            Err(STATUS_FALLBACK)
        );

        // DrawerOrder (compact, encodeDefaults = false)
        assert_eq!(
            encode_drawer_order(0, 0, 0, vec_u16_visitor(&[])).unwrap(),
            b"{}"
        );
        let only_normal = vec![u16_opt(Some("n1"))];
        assert_eq!(
            encode_drawer_order(0, 1, 1, vec_u16_visitor(&only_normal)).unwrap(),
            br#"{"normal":["n1"]}"#
        );
        let both = vec![u16_opt(Some("p1")), u16_opt(Some("p2")), u16_opt(Some("n1"))];
        let do_json = encode_drawer_order(2, 1, 3, vec_u16_visitor(&both)).unwrap();
        assert_eq!(
            std::str::from_utf8(&do_json).unwrap(),
            r#"{"pinned":["p1","p2"],"normal":["n1"]}"#
        );
        let do_wire = decode_drawer_order_bytes(&do_json).unwrap();
        let mut r = WireReader::new(&do_wire);
        assert_eq!(r.u32(), MAGIC_DRAWER_ORDER);
        assert_eq!(r.u32(), 2);
        assert_eq!(r.u32(), 1);
        assert_eq!(r.str(), "p1");
        assert_eq!(r.str(), "p2");
        assert_eq!(r.str(), "n1");
        r.assert_eof();

        // PerfRecords (compact + encodeDefaults)
        assert_eq!(
            encode_perf_records(&[], &[], 0, vec_u16_visitor(&[])).unwrap(),
            b"[]"
        );
        let cids = vec![u16_opt(Some("chat-1")), u16_opt(Some(""))];
        let longs = [1000i64, 120, 950, 0, 0, 0];
        let ints = [500i32, 80, 200, 2, 4096, 0, 0, 0, 0, 0];
        let pr_json = encode_perf_records(&longs, &ints, 2, vec_u16_visitor(&cids)).unwrap();
        assert_eq!(
            std::str::from_utf8(&pr_json).unwrap(),
            concat!(
                r#"[{"at":1000,"conversationId":"chat-1","ttftMs":120,"totalMs":950,"#,
                r#""promptTokens":500,"completionTokens":80,"cachedTokens":200,"toolRounds":2,"wireChars":4096},"#,
                r#"{"at":0,"conversationId":"","ttftMs":0,"totalMs":0,"#,
                r#""promptTokens":0,"completionTokens":0,"cachedTokens":0,"toolRounds":0,"wireChars":0}]"#
            )
        );
        let pr_wire = decode_perf_records_bytes(&pr_json).unwrap();
        let mut r = WireReader::new(&pr_wire);
        assert_eq!(r.u32(), MAGIC_PERF_RECORDS);
        assert_eq!(r.u32(), 2);
        let all_bits = PERF_BIT_AT
            | PERF_BIT_CONVERSATION_ID
            | PERF_BIT_TTFT_MS
            | PERF_BIT_TOTAL_MS
            | PERF_BIT_PROMPT_TOKENS
            | PERF_BIT_COMPLETION_TOKENS
            | PERF_BIT_CACHED_TOKENS
            | PERF_BIT_TOOL_ROUNDS
            | PERF_BIT_WIRE_CHARS;
        assert_eq!(r.u32(), all_bits);
        assert_eq!(r.i64(), 1000);
        assert_eq!(r.str(), "chat-1");
        assert_eq!(r.i64(), 120);
        assert_eq!(r.i64(), 950);
        assert_eq!(r.i32(), 500);
        assert_eq!(r.i32(), 80);
        assert_eq!(r.i32(), 200);
        assert_eq!(r.i32(), 2);
        assert_eq!(r.i32(), 4096);
        assert_eq!(r.u32(), 0);
        r.assert_eof();
    }

    #[test]
    fn unpaired_surrogate_on_encode_and_deep_nesting_on_decode_fallback() {
        let unpaired_hi = vec![Some(vec![0xD800u16, 0x0041u16])];
        assert_eq!(
            encode_string_set(1, true, vec_u16_visitor(&unpaired_hi)),
            Err(STATUS_FALLBACK)
        );
        let unpaired_lo = vec![Some(vec![0xDC00u16])];
        assert_eq!(
            encode_string_set(1, true, vec_u16_visitor(&unpaired_lo)),
            Err(STATUS_FALLBACK)
        );

        // Depth-200 unknown key (object & array) either parses cleanly via iterative IgnoredAny
        // or returns STATUS_FALLBACK — never panics or returns another status.
        let mut deep_obj = String::new();
        for _ in 0..200 {
            deep_obj.push_str(r#"{"a":"#);
        }
        deep_obj.push('1');
        for _ in 0..200 {
            deep_obj.push('}');
        }
        let deep_arr = format!("{}{}", "[".repeat(200), "]".repeat(200));
        for deep_val in [&deep_obj, &deep_arr] {
            let ps_res = decode_profile_state_bytes(
                format!(r#"{{"lastProfileAt":1,"extra":{deep_val}}}"#).as_bytes(),
            );
            assert!(ps_res.is_ok() || ps_res == Err(STATUS_FALLBACK));
            let mcp_res = decode_mcp_bytes(
                format!(r#"[{{"name":"x","extra":{deep_val}}}]"#).as_bytes(),
            );
            assert!(mcp_res.is_ok() || mcp_res == Err(STATUS_FALLBACK));
            let perf_res = decode_perf_records_bytes(
                format!(r#"[{{"at":1,"extra":{deep_val}}}]"#).as_bytes(),
            );
            assert!(perf_res.is_ok() || perf_res == Err(STATUS_FALLBACK));
        }
        // Truncated depth-200 unknown key must return STATUS_FALLBACK.
        let bad_deep = &deep_obj[..deep_obj.len() - 1];
        assert_eq!(
            decode_profile_state_bytes(
                format!(r#"{{"lastProfileAt":1,"extra":{bad_deep}}}"#).as_bytes()
            ),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_mcp_bytes(format!(r#"[{{"name":"x","extra":{bad_deep}}}]"#).as_bytes()),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_perf_records_bytes(format!(r#"[{{"at":1,"extra":{bad_deep}}}]"#).as_bytes()),
            Err(STATUS_FALLBACK)
        );

        // Invalid UTF-8, trailing bytes, quoted numbers, -0.0 ints across stores -> STATUS_FALLBACK
        assert_eq!(
            decode_perf_records_bytes(br#"[{"at":"10"}]"#),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_perf_records_bytes(br#"[{"promptTokens":-0.0}]"#),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_perf_records_bytes(br#"[{"at":1,"at":2}]"#),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_drawer_order_bytes(br#"{"pinned":[],"pinned":[]}"#),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_drawer_order_bytes(br#"{"pinned":["\uD800"]}"#),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_string_set_bytes(b"[\"\xff\"]"),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_known_plugins_bytes(br#"{"updated_at":1} trailing"#),
            Err(STATUS_FALLBACK)
        );
    }

    #[test]
    fn bounded_file_reader_distinguishes_missing_directory_and_valid() {
        let dir = temp_dir("files");
        let missing = dir.join("nope.json");
        assert_eq!(read_profile_state_file(&missing), Err(STATUS_MISSING));
        // Directory is non-regular -> STATUS_FALLBACK
        assert_eq!(read_profile_state_file(&dir), Err(STATUS_FALLBACK));
        let valid = dir.join("profile.state.json");
        std::fs::write(&valid, br#"{"lastProfileAt":42,"profileTurnMark":3}"#).unwrap();
        let wire = read_profile_state_file(&valid).unwrap();
        let mut r = WireReader::new(&wire);
        assert_eq!(r.u32(), MAGIC_PROFILE_STATE);
        assert_eq!(r.i64(), 42);
        assert_eq!(r.i32(), 3);
        r.assert_eof();
        let _ = std::fs::remove_dir_all(&dir);
    }
}
