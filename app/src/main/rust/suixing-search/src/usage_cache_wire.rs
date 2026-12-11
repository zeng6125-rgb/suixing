//! Zero-DOM `UsageSnapshot` (`usage.json`) and `DeletedUsageStore` (`deleted-usage/*.json`)
//! decode, encode, and single-JNI batch directory scan.
//!
//! - Decode: single-pass `serde::Deserialize` visitors directly into a compact little-endian
//!   binary wire buffer with a deduplicated UTF-16LE string pool (for borrowed `DirectByteBuffer`
//!   delivery to Kotlin), bypassing `serde_json::Value`, `NativeJsonTree`, `JsonElement`, and
//!   `kotlinx.serialization`.
//! - Encode: direct UTF-16 -> UTF-8 JSON encoders matching `kotlinx.serialization`
//!   (`encodeDefaults = true`, 4-space `prettyPrint = true` for `UsageSnapshot`, compact for
//!   `DeletedUsageEntry`) plus FIPS 180-4 SHA-256 hex filename generation for deleted records.

use crate::sha256::Sha256;
use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer, java_whitespace};
use memchr::memchr_iter;
use serde::de::{self, DeserializeSeed, IgnoredAny, MapAccess, Visitor};
use std::borrow::Cow;
use std::collections::{HashMap, HashSet};
use std::ffi::c_void;
use std::fmt;
use std::fs::{File, OpenOptions};
use std::io::{self, Read};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::Path;
use std::ptr;
use std::slice;

pub const STATUS_FALLBACK: i32 = 4;
pub const STATUS_SCHEMA_MISMATCH: i32 = 5;
pub const STATUS_MISSING: i32 = 6;
pub const STATUS_INVALID: i32 = 7;

const MAGIC_SNAPSHOT: u32 = 0x3153_5553; // "SUS1"
const MAGIC_DELETED_SCAN: u32 = 0x3144_5553; // "SUD1"

const CU_BIT_DAYS: u32 = 1 << 0;
const CU_BIT_MODELS: u32 = 1 << 1;
const CU_BIT_SCANNED: u32 = 1 << 2;
const CU_BIT_SCANNED_UP_TO: u32 = 1 << 3;
const CU_BIT_SCANNED_BYTES: u32 = 1 << 4;
const CU_BIT_SCANNED_GEN: u32 = 1 << 5;
const CU_BIT_DAILY_MODELS: u32 = 1 << 6;
const CU_BIT_SOURCE_STAMP: u32 = 1 << 7;
const CU_BIT_DELETED_AT: u32 = 1 << 8;

const MAX_PATH_BYTES: usize = 4096;
const MAX_SNAPSHOT_FILE_BYTES: usize = 32 * 1024 * 1024;
const MAX_DELETED_FILE_BYTES: usize = 8 * 1024 * 1024;
const MAX_DELETED_DIR_FILES: usize = 65_536;
const MAX_MAP_ENTRIES: usize = 262_144;
const MAX_WIRE_BYTES: usize = 64 * 1024 * 1024;
const MAX_ENCODE_OUTPUT_BYTES: usize = 64 * 1024 * 1024;
const SMALL_DEDUP_LIMIT: usize = 8;
const DELETED_FILENAME_LEN: usize = 69; // 64 lowercase hex chars + ".json"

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

fn is_kotlin_blank(s: &str) -> bool {
    s.chars().all(java_whitespace)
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
    NotRegular,
    TooLarge,
    IoError,
    Bytes(Vec<u8>),
}

fn read_bounded_file(path: &Path, max_bytes: usize) -> ReadBounded {
    let meta = match std::fs::metadata(path) {
        Ok(m) => m,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return ReadBounded::Missing,
        Err(_) => return ReadBounded::IoError,
    };
    if !meta.is_file() {
        return ReadBounded::NotRegular;
    }
    if meta.len() > max_bytes as u64 {
        return ReadBounded::TooLarge;
    }
    let mut file = match open_regular(path) {
        Ok(f) => f,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return ReadBounded::Missing,
        Err(_) => return ReadBounded::IoError,
    };
    match file.metadata() {
        Ok(m) if !m.is_file() => return ReadBounded::NotRegular,
        Ok(m) if m.len() > max_bytes as u64 => return ReadBounded::TooLarge,
        Err(_) => return ReadBounded::IoError,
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
                    return ReadBounded::TooLarge;
                }
            }
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(_) => return ReadBounded::IoError,
        }
    }
    ReadBounded::Bytes(bytes)
}

#[inline]
fn utf16_len(text: &str) -> usize {
    if text.is_ascii() {
        text.len()
    } else {
        text.encode_utf16().count()
    }
}

fn push_str_u16_bounded(output: &mut Vec<u8>, text: &str, max_bytes: usize) -> Result<(), i32> {
    let units = utf16_len(text);
    let added = units
        .checked_mul(2)
        .and_then(|n| n.checked_add(4))
        .ok_or(STATUS_FALLBACK)?;
    if output
        .len()
        .checked_add(added)
        .is_none_or(|n| n > max_bytes)
    {
        return Err(STATUS_FALLBACK);
    }
    output.extend_from_slice(&(units as u32).to_le_bytes());
    if text.is_ascii() {
        let start = output.len();
        output.resize(start + units * 2, 0);
        for (dst, &b) in output[start..].chunks_exact_mut(2).zip(text.as_bytes()) {
            dst[0] = b;
        }
        return Ok(());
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
    Ok(())
}

/// Deduplicated UTF-16LE string pool so repeated dates/models cross JNI once.
struct WireStringPool {
    map: HashMap<String, u32>,
    bytes: Vec<u8>,
    count: u32,
}

impl WireStringPool {
    fn new() -> Self {
        Self {
            map: HashMap::new(),
            bytes: Vec::with_capacity(512),
            count: 0,
        }
    }

    fn intern(&mut self, text: &str) -> Result<u32, i32> {
        if let Some(&idx) = self.map.get(text) {
            return Ok(idx);
        }
        if self.count as usize >= MAX_MAP_ENTRIES {
            return Err(STATUS_FALLBACK);
        }
        let idx = self.count;
        push_str_u16_bounded(&mut self.bytes, text, MAX_WIRE_BYTES)?;
        self.map.insert(text.to_owned(), idx);
        self.count += 1;
        Ok(idx)
    }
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

// ─── Single-pass zero-DOM Deserialize Visitors ──────────────────────────────

struct ParseState {
    fallback: bool,
    missing_required: bool,
}

impl ParseState {
    fn new() -> Self {
        Self {
            fallback: false,
            missing_required: false,
        }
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

#[derive(Clone, Copy, Default)]
struct TokenTallyWire {
    prompt: i64,
    completion: i64,
    reasoning: i64,
    cached: i64,
}

struct TokenTallySeed<'a>(&'a mut ParseState);

impl<'de> DeserializeSeed<'de> for TokenTallySeed<'_> {
    type Value = TokenTallyWire;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for TokenTallySeed<'_> {
    type Value = TokenTallyWire;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("TokenTally object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut out = TokenTallyWire::default();
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "prompt" => {
                    if seen & (1 << 0) != 0 {
                        self.0.fallback = true;
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 0;
                    out.prompt = map.next_value_seed(StrictI64Seed)?;
                }
                "completion" => {
                    if seen & (1 << 1) != 0 {
                        self.0.fallback = true;
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 1;
                    out.completion = map.next_value_seed(StrictI64Seed)?;
                }
                "reasoning" => {
                    if seen & (1 << 2) != 0 {
                        self.0.fallback = true;
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 2;
                    out.reasoning = map.next_value_seed(StrictI64Seed)?;
                }
                "cached" => {
                    if seen & (1 << 3) != 0 {
                        self.0.fallback = true;
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 3;
                    out.cached = map.next_value_seed(StrictI64Seed)?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }
        Ok(out)
    }
}

#[derive(Clone, Copy, Default)]
struct UsageBucketWire {
    tokens: TokenTallyWire,
    reported: i64,
    unreported: i64,
}

struct UsageBucketSeed<'a>(&'a mut ParseState);

impl<'de> DeserializeSeed<'de> for UsageBucketSeed<'_> {
    type Value = UsageBucketWire;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for UsageBucketSeed<'_> {
    type Value = UsageBucketWire;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("UsageBucket object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut out = UsageBucketWire::default();
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "tokens" => {
                    if seen & (1 << 0) != 0 {
                        self.0.fallback = true;
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 0;
                    out.tokens = map.next_value_seed(TokenTallySeed(self.0))?;
                }
                "reported" => {
                    if seen & (1 << 1) != 0 {
                        self.0.fallback = true;
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 1;
                    out.reported = map.next_value_seed(StrictI64Seed)?;
                }
                "unreported" => {
                    if seen & (1 << 2) != 0 {
                        self.0.fallback = true;
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 2;
                    out.unreported = map.next_value_seed(StrictI64Seed)?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }
        Ok(out)
    }
}

trait ValueSeedFactory<'de> {
    type Value;
    fn read_value<A: MapAccess<'de>>(
        map: &mut A,
        state: &mut ParseState,
    ) -> Result<Self::Value, A::Error>;
}

struct TallyMapVal;
impl<'de> ValueSeedFactory<'de> for TallyMapVal {
    type Value = TokenTallyWire;
    #[inline]
    fn read_value<A: MapAccess<'de>>(
        map: &mut A,
        state: &mut ParseState,
    ) -> Result<Self::Value, A::Error> {
        map.next_value_seed(TokenTallySeed(state))
    }
}

struct BucketMapVal;
impl<'de> ValueSeedFactory<'de> for BucketMapVal {
    type Value = UsageBucketWire;
    #[inline]
    fn read_value<A: MapAccess<'de>>(
        map: &mut A,
        state: &mut ParseState,
    ) -> Result<Self::Value, A::Error> {
        map.next_value_seed(UsageBucketSeed(state))
    }
}

struct ModelBucketsMapVal;
impl<'de> ValueSeedFactory<'de> for ModelBucketsMapVal {
    type Value = Vec<(Cow<'de, str>, UsageBucketWire)>;
    #[inline]
    fn read_value<A: MapAccess<'de>>(
        map: &mut A,
        state: &mut ParseState,
    ) -> Result<Self::Value, A::Error> {
        map.next_value_seed(OrderedMapSeed::<BucketMapVal>::new(state))
    }
}

struct ChatUsageMapVal;
impl<'de> ValueSeedFactory<'de> for ChatUsageMapVal {
    type Value = ChatUsageWire<'de>;
    #[inline]
    fn read_value<A: MapAccess<'de>>(
        map: &mut A,
        state: &mut ParseState,
    ) -> Result<Self::Value, A::Error> {
        map.next_value_seed(ChatUsageSeed(state))
    }
}

/// Ordered key-value map visitor that preserves exact JSON insertion order and flags
/// duplicate keys or oversized maps for compatibility fallback.
struct OrderedMapSeed<'a, F> {
    state: &'a mut ParseState,
    _marker: std::marker::PhantomData<F>,
}

impl<'a, F> OrderedMapSeed<'a, F> {
    #[inline]
    fn new(state: &'a mut ParseState) -> Self {
        Self {
            state,
            _marker: std::marker::PhantomData,
        }
    }
}

impl<'de, F: ValueSeedFactory<'de>> DeserializeSeed<'de> for OrderedMapSeed<'_, F> {
    type Value = Vec<(Cow<'de, str>, F::Value)>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de, F: ValueSeedFactory<'de>> Visitor<'de> for OrderedMapSeed<'_, F> {
    type Value = Vec<(Cow<'de, str>, F::Value)>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("JSON map object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut entries: Vec<(Cow<'de, str>, F::Value)> =
            Vec::with_capacity(map.size_hint().unwrap_or(0).min(16));
        let mut seen: Option<HashSet<Cow<'de, str>>> = None;

        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            if entries.len() >= MAX_MAP_ENTRIES {
                self.state.fallback = true;
                return Err(de::Error::custom("map exceeds limit"));
            }
            if let Some(set) = seen.as_mut() {
                if !set.insert(key.clone()) {
                    self.state.fallback = true;
                    return Err(de::Error::custom("duplicate map key"));
                }
            } else {
                if entries
                    .iter()
                    .any(|(existing, _)| existing.as_ref() == key.as_ref())
                {
                    self.state.fallback = true;
                    return Err(de::Error::custom("duplicate map key"));
                }
                if entries.len() >= SMALL_DEDUP_LIMIT {
                    let mut set = HashSet::with_capacity(entries.len() + 8);
                    for (existing, _) in &entries {
                        set.insert(existing.clone());
                    }
                    set.insert(key.clone());
                    seen = Some(set);
                }
            }
            let val = F::read_value(&mut map, self.state)?;
            entries.push((key, val));
        }
        Ok(entries)
    }
}

type DailyModelsWire<'de> = Vec<(Cow<'de, str>, Vec<(Cow<'de, str>, UsageBucketWire)>)>;

struct ChatUsageWire<'de> {
    days: Vec<(Cow<'de, str>, TokenTallyWire)>,
    models: Vec<(Cow<'de, str>, TokenTallyWire)>,
    scanned: i32,
    scanned_up_to: i64,
    scanned_bytes: i64,
    scanned_gen: i32,
    daily_models: DailyModelsWire<'de>,
    source_stamp: Cow<'de, str>,
    deleted_at: i64,
}

impl Default for ChatUsageWire<'_> {
    fn default() -> Self {
        Self {
            days: Vec::new(),
            models: Vec::new(),
            scanned: 0,
            scanned_up_to: 0,
            scanned_bytes: 0,
            scanned_gen: -1,
            daily_models: Vec::new(),
            source_stamp: Cow::Borrowed(""),
            deleted_at: 0,
        }
    }
}

struct ChatUsageSeed<'a>(&'a mut ParseState);

impl<'de> DeserializeSeed<'de> for ChatUsageSeed<'_> {
    type Value = ChatUsageWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ChatUsageSeed<'_> {
    type Value = ChatUsageWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ChatUsage object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u16;
        let mut out = ChatUsageWire::default();
        macro_rules! mark {
            ($bit:expr) => {{
                let mask: u16 = 1u16 << $bit;
                if seen & mask != 0 {
                    self.0.fallback = true;
                    return Err(de::Error::custom("duplicate key"));
                }
                seen |= mask;
            }};
        }
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "days" => {
                    mark!(0);
                    out.days = map.next_value_seed(OrderedMapSeed::<TallyMapVal>::new(self.0))?;
                }
                "models" => {
                    mark!(1);
                    out.models = map.next_value_seed(OrderedMapSeed::<TallyMapVal>::new(self.0))?;
                }
                "scanned" => {
                    mark!(2);
                    out.scanned = map.next_value_seed(StrictI32Seed)?;
                }
                "scannedUpTo" => {
                    mark!(3);
                    out.scanned_up_to = map.next_value_seed(StrictI64Seed)?;
                }
                "scannedBytes" => {
                    mark!(4);
                    out.scanned_bytes = map.next_value_seed(StrictI64Seed)?;
                }
                "scannedGen" => {
                    mark!(5);
                    out.scanned_gen = map.next_value_seed(StrictI32Seed)?;
                }
                "dailyModels" => {
                    mark!(6);
                    out.daily_models =
                        map.next_value_seed(OrderedMapSeed::<ModelBucketsMapVal>::new(self.0))?;
                }
                "sourceStamp" => {
                    mark!(7);
                    out.source_stamp = map.next_value_seed(CowStrSeed)?;
                }
                "deletedAt" => {
                    mark!(8);
                    out.deleted_at = map.next_value_seed(StrictI64Seed)?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }
        Ok(out)
    }
}

struct UsageSnapshotWire<'de> {
    schema_version: i32,
    chats: Vec<(Cow<'de, str>, ChatUsageWire<'de>)>,
    zone_id: Cow<'de, str>,
}

struct UsageSnapshotSeed<'a>(&'a mut ParseState);

impl<'de> DeserializeSeed<'de> for UsageSnapshotSeed<'_> {
    type Value = UsageSnapshotWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for UsageSnapshotSeed<'_> {
    type Value = UsageSnapshotWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("UsageSnapshot object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut schema_version = 0i32;
        let mut chats: Vec<(Cow<'de, str>, ChatUsageWire<'de>)> = Vec::new();
        let mut zone_id: Cow<'de, str> = Cow::Borrowed("");
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "schemaVersion" => {
                    if seen & (1 << 0) != 0 {
                        self.0.fallback = true;
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 0;
                    schema_version = map.next_value_seed(StrictI32Seed)?;
                }
                "chats" => {
                    if seen & (1 << 1) != 0 {
                        self.0.fallback = true;
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 1;
                    chats = map.next_value_seed(OrderedMapSeed::<ChatUsageMapVal>::new(self.0))?;
                }
                "zoneId" => {
                    if seen & (1 << 2) != 0 {
                        self.0.fallback = true;
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 2;
                    zone_id = map.next_value_seed(CowStrSeed)?;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }
        Ok(UsageSnapshotWire {
            schema_version,
            chats,
            zone_id,
        })
    }
}

struct DeletedUsageEntryWire<'de> {
    id: Cow<'de, str>,
    usage: ChatUsageWire<'de>,
}

struct DeletedUsageEntrySeed<'a>(&'a mut ParseState);

impl<'de> DeserializeSeed<'de> for DeletedUsageEntrySeed<'_> {
    type Value = DeletedUsageEntryWire<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for DeletedUsageEntrySeed<'_> {
    type Value = DeletedUsageEntryWire<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("DeletedUsageEntry object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut id: Option<Cow<'de, str>> = None;
        let mut usage: Option<ChatUsageWire<'de>> = None;
        let mut has_zone_id = false;
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "id" => {
                    if seen & (1 << 0) != 0 {
                        self.0.fallback = true;
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 0;
                    id = Some(map.next_value_seed(CowStrSeed)?);
                }
                "usage" => {
                    if seen & (1 << 1) != 0 {
                        self.0.fallback = true;
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 1;
                    usage = Some(map.next_value_seed(ChatUsageSeed(self.0))?);
                }
                "zoneId" => {
                    if seen & (1 << 2) != 0 {
                        self.0.fallback = true;
                        return Err(de::Error::custom("duplicate key"));
                    }
                    seen |= 1 << 2;
                    let _zone_id = map.next_value_seed(CowStrSeed)?;
                    has_zone_id = true;
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }
        if !has_zone_id || id.is_none() || usage.is_none() {
            self.0.missing_required = true;
            return Err(de::Error::custom("missing required field"));
        }
        Ok(DeletedUsageEntryWire {
            id: id.unwrap(),
            usage: usage.unwrap(),
        })
    }
}

// ─── Binary Wire Serialization (for DirectByteBuffer delivery) ──────────────

fn write_tally_wire(out: &mut Vec<u8>, t: TokenTallyWire) -> Result<(), i32> {
    let mut buf = [0u8; 32];
    buf[0..8].copy_from_slice(&t.prompt.to_le_bytes());
    buf[8..16].copy_from_slice(&t.completion.to_le_bytes());
    buf[16..24].copy_from_slice(&t.reasoning.to_le_bytes());
    buf[24..32].copy_from_slice(&t.cached.to_le_bytes());
    push_wire_bytes(out, &buf)
}

fn write_bucket_wire(out: &mut Vec<u8>, b: UsageBucketWire) -> Result<(), i32> {
    let mut buf = [0u8; 48];
    buf[0..8].copy_from_slice(&b.tokens.prompt.to_le_bytes());
    buf[8..16].copy_from_slice(&b.tokens.completion.to_le_bytes());
    buf[16..24].copy_from_slice(&b.tokens.reasoning.to_le_bytes());
    buf[24..32].copy_from_slice(&b.tokens.cached.to_le_bytes());
    buf[32..40].copy_from_slice(&b.reported.to_le_bytes());
    buf[40..48].copy_from_slice(&b.unreported.to_le_bytes());
    push_wire_bytes(out, &buf)
}

fn write_chat_usage_wire(
    out: &mut Vec<u8>,
    pool: &mut WireStringPool,
    usage: &ChatUsageWire<'_>,
) -> Result<(), i32> {
    let mut flags = 0u32;
    if !usage.days.is_empty() {
        flags |= CU_BIT_DAYS;
    }
    if !usage.models.is_empty() {
        flags |= CU_BIT_MODELS;
    }
    if usage.scanned != 0 {
        flags |= CU_BIT_SCANNED;
    }
    if usage.scanned_up_to != 0 {
        flags |= CU_BIT_SCANNED_UP_TO;
    }
    if usage.scanned_bytes != 0 {
        flags |= CU_BIT_SCANNED_BYTES;
    }
    if usage.scanned_gen != -1 {
        flags |= CU_BIT_SCANNED_GEN;
    }
    if !usage.daily_models.is_empty() {
        flags |= CU_BIT_DAILY_MODELS;
    }
    if !usage.source_stamp.is_empty() {
        flags |= CU_BIT_SOURCE_STAMP;
    }
    if usage.deleted_at != 0 {
        flags |= CU_BIT_DELETED_AT;
    }
    push_wire_bytes(out, &flags.to_le_bytes())?;

    if !usage.days.is_empty() {
        push_wire_bytes(out, &(usage.days.len() as u32).to_le_bytes())?;
        for (date, tally) in &usage.days {
            let idx = pool.intern(date.as_ref())?;
            push_wire_bytes(out, &idx.to_le_bytes())?;
            write_tally_wire(out, *tally)?;
        }
    }
    if !usage.models.is_empty() {
        push_wire_bytes(out, &(usage.models.len() as u32).to_le_bytes())?;
        for (model, tally) in &usage.models {
            let idx = pool.intern(model.as_ref())?;
            push_wire_bytes(out, &idx.to_le_bytes())?;
            write_tally_wire(out, *tally)?;
        }
    }
    if usage.scanned != 0 {
        push_wire_bytes(out, &usage.scanned.to_le_bytes())?;
    }
    if usage.scanned_up_to != 0 {
        push_wire_bytes(out, &usage.scanned_up_to.to_le_bytes())?;
    }
    if usage.scanned_bytes != 0 {
        push_wire_bytes(out, &usage.scanned_bytes.to_le_bytes())?;
    }
    if usage.scanned_gen != -1 {
        push_wire_bytes(out, &usage.scanned_gen.to_le_bytes())?;
    }
    if !usage.daily_models.is_empty() {
        push_wire_bytes(out, &(usage.daily_models.len() as u32).to_le_bytes())?;
        for (date, by_model) in &usage.daily_models {
            let date_idx = pool.intern(date.as_ref())?;
            push_wire_bytes(out, &date_idx.to_le_bytes())?;
            push_wire_bytes(out, &(by_model.len() as u32).to_le_bytes())?;
            for (model, bucket) in by_model {
                let model_idx = pool.intern(model.as_ref())?;
                push_wire_bytes(out, &model_idx.to_le_bytes())?;
                write_bucket_wire(out, *bucket)?;
            }
        }
    }
    if !usage.source_stamp.is_empty() {
        let idx = pool.intern(usage.source_stamp.as_ref())?;
        push_wire_bytes(out, &idx.to_le_bytes())?;
    }
    if usage.deleted_at != 0 {
        push_wire_bytes(out, &usage.deleted_at.to_le_bytes())?;
    }
    Ok(())
}

fn is_recursion_limit_err(err: &serde_json::Error) -> bool {
    err.to_string().contains("recursion limit")
}

fn decode_usage_snapshot_bytes(
    bytes: &[u8],
    expected_schema_version: i32,
) -> Result<Vec<u8>, i32> {
    if bytes.len() > MAX_SNAPSHOT_FILE_BYTES {
        return Err(STATUS_FALLBACK);
    }
    if contains_surrogate_escape(bytes) {
        return Err(STATUS_FALLBACK);
    }
    let text = std::str::from_utf8(bytes).map_err(|_| STATUS_FALLBACK)?;
    let mut state = ParseState::new();
    let mut de = serde_json::Deserializer::from_str(text);
    let parsed = match UsageSnapshotSeed(&mut state).deserialize(&mut de) {
        Ok(value) => match de.end() {
            Ok(()) => value,
            Err(_) => return Err(STATUS_INVALID),
        },
        Err(err) => {
            if state.fallback || is_recursion_limit_err(&err) || err.is_data() {
                return Err(STATUS_FALLBACK);
            }
            return Err(STATUS_INVALID);
        }
    };
    if expected_schema_version >= 0 && parsed.schema_version != expected_schema_version {
        return Err(STATUS_SCHEMA_MISMATCH);
    }

    let mut pool = WireStringPool::new();
    let mut body = Vec::with_capacity(256);
    push_wire_bytes(&mut body, &parsed.schema_version.to_le_bytes())?;
    let zone_idx = pool.intern(parsed.zone_id.as_ref())?;
    push_wire_bytes(&mut body, &zone_idx.to_le_bytes())?;
    push_wire_bytes(&mut body, &(parsed.chats.len() as u32).to_le_bytes())?;
    for (chat_id, chat_usage) in &parsed.chats {
        let id_idx = pool.intern(chat_id.as_ref())?;
        push_wire_bytes(&mut body, &id_idx.to_le_bytes())?;
        write_chat_usage_wire(&mut body, &mut pool, chat_usage)?;
    }

    let total = 8usize
        .checked_add(pool.bytes.len())
        .and_then(|n| n.checked_add(body.len()))
        .ok_or(STATUS_FALLBACK)?;
    if total > MAX_WIRE_BYTES {
        return Err(STATUS_FALLBACK);
    }
    let mut out = Vec::with_capacity(total);
    out.extend_from_slice(&MAGIC_SNAPSHOT.to_le_bytes());
    out.extend_from_slice(&pool.count.to_le_bytes());
    out.extend_from_slice(&pool.bytes);
    out.extend_from_slice(&body);
    Ok(out)
}

fn read_usage_snapshot_file(
    path: &Path,
    expected_schema_version: i32,
) -> Result<Vec<u8>, i32> {
    let bytes = match read_bounded_file(path, MAX_SNAPSHOT_FILE_BYTES) {
        ReadBounded::Missing | ReadBounded::NotRegular => return Err(STATUS_MISSING),
        ReadBounded::TooLarge | ReadBounded::IoError => return Err(STATUS_FALLBACK),
        ReadBounded::Bytes(b) => b,
    };
    decode_usage_snapshot_bytes(&bytes, expected_schema_version)
}

fn scan_deleted_usage_dir(dir: &Path) -> Result<Vec<u8>, i32> {
    let read_dir = match std::fs::read_dir(dir) {
        Ok(rd) => rd,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Err(STATUS_MISSING),
        Err(_) => return Err(STATUS_FALLBACK),
    };

    let mut pool = WireStringPool::new();
    let mut entries_body = Vec::with_capacity(256);
    let mut entry_count = 0u32;
    let mut corrupt_count = 0u32;
    let mut total_json_files = 0usize;

    for item in read_dir {
        let dir_entry = match item {
            Ok(e) => e,
            Err(_) => return Err(STATUS_FALLBACK),
        };
        let file_name = dir_entry.file_name();
        let Some(name_str) = file_name.to_str() else {
            // Non-UTF-8 filename: check raw bytes on unix or defer to fallback if ends in .json
            return Err(STATUS_FALLBACK);
        };
        // Exact equivalent of Kotlin `file.extension == "json"`:
        // `substringAfterLast('.', "") == "json"` iff `ends_with(".json")`.
        if !name_str.ends_with(".json") {
            continue;
        }
        total_json_files += 1;
        if total_json_files > MAX_DELETED_DIR_FILES {
            return Err(STATUS_FALLBACK);
        }

        let path = dir_entry.path();
        let bytes = match read_bounded_file(&path, MAX_DELETED_FILE_BYTES) {
            ReadBounded::TooLarge => return Err(STATUS_FALLBACK),
            ReadBounded::Missing | ReadBounded::NotRegular | ReadBounded::IoError => {
                corrupt_count += 1;
                continue;
            }
            ReadBounded::Bytes(b) => b,
        };
        if contains_surrogate_escape(&bytes) {
            return Err(STATUS_FALLBACK);
        }
        let text = match std::str::from_utf8(&bytes) {
            Ok(t) => t,
            Err(_) => return Err(STATUS_FALLBACK),
        };

        let mut state = ParseState::new();
        let mut de = serde_json::Deserializer::from_str(text);
        let entry = match DeletedUsageEntrySeed(&mut state).deserialize(&mut de) {
            Ok(value) => match de.end() {
                Ok(()) => value,
                Err(_) => {
                    corrupt_count += 1;
                    continue;
                }
            },
            Err(err) => {
                if state.missing_required {
                    corrupt_count += 1;
                    continue;
                }
                if state.fallback || is_recursion_limit_err(&err) || err.is_data() {
                    return Err(STATUS_FALLBACK);
                }
                corrupt_count += 1;
                continue;
            }
        };

        if is_kotlin_blank(entry.id.as_ref()) || entry.usage.deleted_at <= 0 {
            corrupt_count += 1;
            continue;
        }

        let id_idx = pool.intern(entry.id.as_ref())?;
        push_wire_bytes(&mut entries_body, &id_idx.to_le_bytes())?;
        write_chat_usage_wire(&mut entries_body, &mut pool, &entry.usage)?;
        entry_count += 1;
    }

    let total = 16usize
        .checked_add(pool.bytes.len())
        .and_then(|n| n.checked_add(entries_body.len()))
        .ok_or(STATUS_FALLBACK)?;
    if total > MAX_WIRE_BYTES {
        return Err(STATUS_FALLBACK);
    }
    let mut out = Vec::with_capacity(total);
    out.extend_from_slice(&MAGIC_DELETED_SCAN.to_le_bytes());
    out.extend_from_slice(&corrupt_count.to_le_bytes());
    out.extend_from_slice(&pool.count.to_le_bytes());
    out.extend_from_slice(&pool.bytes);
    out.extend_from_slice(&entry_count.to_le_bytes());
    out.extend_from_slice(&entries_body);
    Ok(out)
}

// ─── Direct Zero-DOM JSON Encoding ──────────────────────────────────────────

const INDENT_SPACES: [u8; 64] = [b' '; 64];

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
        return Err(STATUS_REQUEST_ERROR);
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
fn push_obj_end(out: &mut Vec<u8>, pretty: bool, depth: usize, non_empty: bool) -> Result<(), i32> {
    if pretty && non_empty {
        push_raw(out, b"\n")?;
        push_indent(out, depth)?;
    }
    push_raw(out, b"}")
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

/// Stream UTF-16 code units as Java `Charsets.UTF_8` bytes (unpaired surrogates -> `?`)
/// directly into SHA-256 and format as `<64 lowercase hex>.json`.
fn sha256_deleted_filename(units: &[u16]) -> [u8; DELETED_FILENAME_LEN] {
    let mut hasher = Sha256::new();
    let mut chunk = [0u8; 256];
    let mut chunk_len = 0usize;
    let mut i = 0usize;
    while i < units.len() {
        let u = units[i];
        if u < 0x80 {
            if chunk_len == chunk.len() {
                hasher.update(&chunk[..chunk_len]);
                chunk_len = 0;
            }
            chunk[chunk_len] = u as u8;
            chunk_len += 1;
            i += 1;
            continue;
        }
        let (cp, step) = if (0xd800..=0xdbff).contains(&u) {
            if i + 1 < units.len() && (0xdc00..=0xdfff).contains(&units[i + 1]) {
                (
                    0x10000 + (((u as u32 - 0xd800) << 10) | (units[i + 1] as u32 - 0xdc00)),
                    2,
                )
            } else {
                (b'?' as u32, 1)
            }
        } else if (0xdc00..=0xdfff).contains(&u) {
            (b'?' as u32, 1)
        } else {
            (u as u32, 1)
        };
        let mut utf8 = [0u8; 4];
        let encoded = char::from_u32(cp).unwrap_or('?').encode_utf8(&mut utf8);
        let bytes = encoded.as_bytes();
        if chunk_len + bytes.len() > chunk.len() {
            hasher.update(&chunk[..chunk_len]);
            chunk_len = 0;
        }
        chunk[chunk_len..chunk_len + bytes.len()].copy_from_slice(bytes);
        chunk_len += bytes.len();
        i += step;
    }
    if chunk_len > 0 {
        hasher.update(&chunk[..chunk_len]);
    }
    let digest = hasher.finalize();
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut name = [0u8; DELETED_FILENAME_LEN];
    for (idx, &byte) in digest.iter().enumerate() {
        name[idx * 2] = HEX[(byte >> 4) as usize];
        name[idx * 2 + 1] = HEX[(byte & 0x0f) as usize];
    }
    name[64..69].copy_from_slice(b".json");
    name
}

struct PackCursor<'a> {
    ints: &'a [i32],
    longs: &'a [i64],
    ipos: usize,
    lpos: usize,
    spos: usize,
    string_count: usize,
}

impl<'a> PackCursor<'a> {
    fn new(ints: &'a [i32], longs: &'a [i64], string_count: usize) -> Self {
        Self {
            ints,
            longs,
            ipos: 0,
            lpos: 0,
            spos: 0,
            string_count,
        }
    }

    #[inline]
    fn read_int(&mut self) -> Result<i32, i32> {
        let v = *self.ints.get(self.ipos).ok_or(STATUS_REQUEST_ERROR)?;
        self.ipos += 1;
        Ok(v)
    }

    #[inline]
    fn read_count(&mut self) -> Result<usize, i32> {
        let n = usize::try_from(self.read_int()?).map_err(|_| STATUS_REQUEST_ERROR)?;
        if n > MAX_MAP_ENTRIES {
            return Err(STATUS_REQUEST_ERROR);
        }
        Ok(n)
    }

    #[inline]
    fn read_long(&mut self) -> Result<i64, i32> {
        let v = *self.longs.get(self.lpos).ok_or(STATUS_REQUEST_ERROR)?;
        self.lpos += 1;
        Ok(v)
    }

    #[inline]
    fn next_string_idx(&mut self) -> Result<usize, i32> {
        if self.spos >= self.string_count {
            return Err(STATUS_REQUEST_ERROR);
        }
        let idx = self.spos;
        self.spos += 1;
        Ok(idx)
    }

    fn verify_done(&self) -> Result<(), i32> {
        if self.ipos != self.ints.len()
            || self.lpos != self.longs.len()
            || self.spos != self.string_count
        {
            return Err(STATUS_REQUEST_ERROR);
        }
        Ok(())
    }
}

fn write_req_str<F>(
    out: &mut Vec<u8>,
    idx: usize,
    visit: &mut F,
) -> Result<(), i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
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
}

fn write_tally_json(
    out: &mut Vec<u8>,
    cur: &mut PackCursor<'_>,
    pretty: bool,
    depth: usize,
) -> Result<(), i32> {
    let prompt = cur.read_long()?;
    let completion = cur.read_long()?;
    let reasoning = cur.read_long()?;
    let cached = cur.read_long()?;
    let inner = depth + 1;
    push_raw(out, b"{")?;
    push_item_prefix(out, pretty, inner, true)?;
    push_raw(out, b"\"prompt\"")?;
    push_colon(out, pretty)?;
    push_i64(out, prompt)?;
    push_item_prefix(out, pretty, inner, false)?;
    push_raw(out, b"\"completion\"")?;
    push_colon(out, pretty)?;
    push_i64(out, completion)?;
    push_item_prefix(out, pretty, inner, false)?;
    push_raw(out, b"\"reasoning\"")?;
    push_colon(out, pretty)?;
    push_i64(out, reasoning)?;
    push_item_prefix(out, pretty, inner, false)?;
    push_raw(out, b"\"cached\"")?;
    push_colon(out, pretty)?;
    push_i64(out, cached)?;
    push_obj_end(out, pretty, depth, true)
}

fn write_bucket_json(
    out: &mut Vec<u8>,
    cur: &mut PackCursor<'_>,
    pretty: bool,
    depth: usize,
) -> Result<(), i32> {
    let inner = depth + 1;
    push_raw(out, b"{")?;
    push_item_prefix(out, pretty, inner, true)?;
    push_raw(out, b"\"tokens\"")?;
    push_colon(out, pretty)?;
    write_tally_json(out, cur, pretty, inner)?;
    let reported = cur.read_long()?;
    let unreported = cur.read_long()?;
    push_item_prefix(out, pretty, inner, false)?;
    push_raw(out, b"\"reported\"")?;
    push_colon(out, pretty)?;
    push_i64(out, reported)?;
    push_item_prefix(out, pretty, inner, false)?;
    push_raw(out, b"\"unreported\"")?;
    push_colon(out, pretty)?;
    push_i64(out, unreported)?;
    push_obj_end(out, pretty, depth, true)
}

fn write_chat_usage_json<F>(
    out: &mut Vec<u8>,
    cur: &mut PackCursor<'_>,
    visit: &mut F,
    pretty: bool,
    depth: usize,
) -> Result<(), i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    let scanned = cur.read_int()?;
    let scanned_gen = cur.read_int()?;
    let days_count = cur.read_count()?;
    let models_count = cur.read_count()?;
    let daily_count = cur.read_count()?;

    let scanned_up_to = cur.read_long()?;
    let scanned_bytes = cur.read_long()?;
    let deleted_at = cur.read_long()?;

    let source_stamp_idx = cur.next_string_idx()?;

    let inner = depth + 1;
    push_raw(out, b"{")?;

    // "days"
    push_item_prefix(out, pretty, inner, true)?;
    push_raw(out, b"\"days\"")?;
    push_colon(out, pretty)?;
    push_raw(out, b"{")?;
    for i in 0..days_count {
        push_item_prefix(out, pretty, inner + 1, i == 0)?;
        let key_idx = cur.next_string_idx()?;
        write_req_str(out, key_idx, visit)?;
        push_colon(out, pretty)?;
        write_tally_json(out, cur, pretty, inner + 1)?;
    }
    push_obj_end(out, pretty, inner, days_count > 0)?;

    // "models"
    push_item_prefix(out, pretty, inner, false)?;
    push_raw(out, b"\"models\"")?;
    push_colon(out, pretty)?;
    push_raw(out, b"{")?;
    for i in 0..models_count {
        push_item_prefix(out, pretty, inner + 1, i == 0)?;
        let key_idx = cur.next_string_idx()?;
        write_req_str(out, key_idx, visit)?;
        push_colon(out, pretty)?;
        write_tally_json(out, cur, pretty, inner + 1)?;
    }
    push_obj_end(out, pretty, inner, models_count > 0)?;

    // "scanned"
    push_item_prefix(out, pretty, inner, false)?;
    push_raw(out, b"\"scanned\"")?;
    push_colon(out, pretty)?;
    push_i64(out, i64::from(scanned))?;

    // "scannedUpTo"
    push_item_prefix(out, pretty, inner, false)?;
    push_raw(out, b"\"scannedUpTo\"")?;
    push_colon(out, pretty)?;
    push_i64(out, scanned_up_to)?;

    // "scannedBytes"
    push_item_prefix(out, pretty, inner, false)?;
    push_raw(out, b"\"scannedBytes\"")?;
    push_colon(out, pretty)?;
    push_i64(out, scanned_bytes)?;

    // "scannedGen"
    push_item_prefix(out, pretty, inner, false)?;
    push_raw(out, b"\"scannedGen\"")?;
    push_colon(out, pretty)?;
    push_i64(out, i64::from(scanned_gen))?;

    // "dailyModels"
    push_item_prefix(out, pretty, inner, false)?;
    push_raw(out, b"\"dailyModels\"")?;
    push_colon(out, pretty)?;
    push_raw(out, b"{")?;
    for i in 0..daily_count {
        push_item_prefix(out, pretty, inner + 1, i == 0)?;
        let date_idx = cur.next_string_idx()?;
        write_req_str(out, date_idx, visit)?;
        push_colon(out, pretty)?;
        let by_model_count = cur.read_count()?;
        push_raw(out, b"{")?;
        for j in 0..by_model_count {
            push_item_prefix(out, pretty, inner + 2, j == 0)?;
            let model_idx = cur.next_string_idx()?;
            write_req_str(out, model_idx, visit)?;
            push_colon(out, pretty)?;
            write_bucket_json(out, cur, pretty, inner + 2)?;
        }
        push_obj_end(out, pretty, inner + 1, by_model_count > 0)?;
    }
    push_obj_end(out, pretty, inner, daily_count > 0)?;

    // "sourceStamp"
    push_item_prefix(out, pretty, inner, false)?;
    push_raw(out, b"\"sourceStamp\"")?;
    push_colon(out, pretty)?;
    write_req_str(out, source_stamp_idx, visit)?;

    // "deletedAt"
    push_item_prefix(out, pretty, inner, false)?;
    push_raw(out, b"\"deletedAt\"")?;
    push_colon(out, pretty)?;
    push_i64(out, deleted_at)?;

    push_obj_end(out, pretty, depth, true)
}

fn encode_usage_snapshot<F>(
    ints: &[i32],
    longs: &[i64],
    string_count: usize,
    pretty: bool,
    mut visit: F,
) -> Result<Vec<u8>, i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    let mut cur = PackCursor::new(ints, longs, string_count);
    let schema_version = cur.read_int()?;
    let chats_count = cur.read_count()?;
    let zone_idx = cur.next_string_idx()?;

    let mut out = Vec::with_capacity(chats_count.saturating_mul(512).clamp(128, 512 * 1024));
    push_raw(&mut out, b"{")?;

    push_item_prefix(&mut out, pretty, 1, true)?;
    push_raw(&mut out, b"\"schemaVersion\"")?;
    push_colon(&mut out, pretty)?;
    push_i64(&mut out, i64::from(schema_version))?;

    push_item_prefix(&mut out, pretty, 1, false)?;
    push_raw(&mut out, b"\"chats\"")?;
    push_colon(&mut out, pretty)?;
    push_raw(&mut out, b"{")?;
    for i in 0..chats_count {
        push_item_prefix(&mut out, pretty, 2, i == 0)?;
        let chat_id_idx = cur.next_string_idx()?;
        write_req_str(&mut out, chat_id_idx, &mut visit)?;
        push_colon(&mut out, pretty)?;
        write_chat_usage_json(&mut out, &mut cur, &mut visit, pretty, 2)?;
    }
    push_obj_end(&mut out, pretty, 1, chats_count > 0)?;

    push_item_prefix(&mut out, pretty, 1, false)?;
    push_raw(&mut out, b"\"zoneId\"")?;
    push_colon(&mut out, pretty)?;
    write_req_str(&mut out, zone_idx, &mut visit)?;

    push_obj_end(&mut out, pretty, 0, true)?;
    cur.verify_done()?;
    Ok(out)
}

fn encode_deleted_usage<F>(
    ints: &[i32],
    longs: &[i64],
    string_count: usize,
    mut visit: F,
) -> Result<([u8; DELETED_FILENAME_LEN], Vec<u8>), i32>
where
    F: FnMut(usize, &mut dyn FnMut(Option<&[u16]>) -> Result<(), i32>) -> Result<(), i32>,
{
    let mut cur = PackCursor::new(ints, longs, string_count);
    let id_idx = cur.next_string_idx()?;
    let zone_idx = cur.next_string_idx()?;

    let mut out = Vec::with_capacity(512);
    push_raw(&mut out, b"{\"id\":")?;
    let mut filename = [0u8; DELETED_FILENAME_LEN];
    let mut called = false;
    visit(id_idx, &mut |opt| {
        called = true;
        let units = opt.ok_or(STATUS_REQUEST_ERROR)?;
        filename = sha256_deleted_filename(units);
        push_json_quoted_u16(&mut out, units)
    })?;
    if !called {
        return Err(STATUS_REQUEST_ERROR);
    }

    push_raw(&mut out, b",\"usage\":")?;
    write_chat_usage_json(&mut out, &mut cur, &mut visit, false, 0)?;
    push_raw(&mut out, b",\"zoneId\":")?;
    write_req_str(&mut out, zone_idx, &mut visit)?;
    push_raw(&mut out, b"}")?;
    cur.verify_done()?;
    Ok((filename, out))
}

// ─── FFI Entry Points ───────────────────────────────────────────────────────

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

/// Read `usage.json` from disk and decode directly into the compact binary wire buffer.
///
/// # Safety
/// `path` (`path_len` UTF-8 bytes) must be readable and `output` must be aligned and writable
/// for this synchronous call. Successful buffers must be released once with `sx_search_free`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_usage_snapshot_read_file(
    path: *const u8,
    path_len: usize,
    expected_schema_version: i32,
    output: *mut SearchBuffer,
) -> i32 {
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
        let wire = read_usage_snapshot_file(Path::new(path_str), expected_schema_version)?;
        write_search_buffer(wire, output);
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

/// Decode raw `usage.json` bytes directly into the compact binary wire buffer.
///
/// # Safety
/// `bytes` (`bytes_len` readable bytes) and `output` must remain valid for this synchronous call.
/// Successful buffers must be released once with `sx_search_free`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_usage_snapshot_decode(
    bytes: *const u8,
    bytes_len: usize,
    expected_schema_version: i32,
    output: *mut SearchBuffer,
) -> i32 {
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
        let wire = decode_usage_snapshot_bytes(slice, expected_schema_version)?;
        write_search_buffer(wire, output);
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

/// Single-JNI batch scan and zero-DOM decode of `deleted-usage/*.json`.
///
/// # Safety
/// `dir_path` (`dir_len` UTF-8 bytes) and `output` must remain valid for this synchronous call.
/// Successful buffers must be released once with `sx_search_free`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_deleted_usage_scan_dir(
    dir_path: *const u8,
    dir_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if let Err(code) = reset_output(output) {
        return code;
    }
    if dir_path.is_null() || dir_len == 0 || dir_len > MAX_PATH_BYTES {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: caller owns readable path bytes for this synchronous call.
        let path_bytes = unsafe { slice::from_raw_parts(dir_path, dir_len) };
        let path_str = std::str::from_utf8(path_bytes).map_err(|_| STATUS_FALLBACK)?;
        if path_str.contains('\0') {
            return Err(STATUS_REQUEST_ERROR);
        }
        let wire = scan_deleted_usage_dir(Path::new(path_str))?;
        write_search_buffer(wire, output);
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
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

/// Encode `UsageSnapshot` directly to UTF-8 JSON bytes (`pretty = true` uses 4-space indent).
///
/// # Safety
/// `ints`, `longs`, and `output` must be valid for the call duration; `visit_string` must invoke
/// its consumer callback synchronously. Release successful output with `sx_search_free`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_usage_snapshot_encode(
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
        || ints_len < 2
        || (longs_len != 0 && longs.is_null())
        || (string_count != 0 && visit_string.is_none())
    {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: caller owns readable primitive arrays for this synchronous call.
        let ints_slice = unsafe { slice::from_raw_parts(ints, ints_len) };
        let longs_slice = if longs_len == 0 {
            &[]
        } else {
            // SAFETY: longs is non-null when longs_len > 0.
            unsafe { slice::from_raw_parts(longs, longs_len) }
        };
        let bytes = encode_usage_snapshot(
            ints_slice,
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

/// Encode `DeletedUsageEntry(id, usage, zoneId)` directly to compact UTF-8 JSON bytes and
/// write its 69-byte ASCII `<sha256_hex>.json` filename to `out_name`.
///
/// # Safety
/// `ints`, `longs`, `out_name` (at least 69 writable bytes), and `output` must be valid for the
/// call duration; `visit_string` must invoke its consumer synchronously. Release output with
/// `sx_search_free`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_deleted_usage_encode(
    ints: *const i32,
    ints_len: usize,
    longs: *const i64,
    longs_len: usize,
    string_count: usize,
    visit_string: Option<VisitStringFn>,
    visit_ctx: *mut c_void,
    out_name: *mut u8,
    out_name_cap: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if let Err(code) = reset_output(output) {
        return code;
    }
    if ints.is_null()
        || ints_len < 5
        || (longs_len != 0 && longs.is_null())
        || string_count < 3
        || visit_string.is_none()
        || out_name.is_null()
        || out_name_cap < DELETED_FILENAME_LEN
    {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: caller owns readable primitive arrays for this synchronous call.
        let ints_slice = unsafe { slice::from_raw_parts(ints, ints_len) };
        let longs_slice = if longs_len == 0 {
            &[]
        } else {
            // SAFETY: longs is non-null when longs_len > 0.
            unsafe { slice::from_raw_parts(longs, longs_len) }
        };
        let (filename, bytes) = encode_deleted_usage(
            ints_slice,
            longs_slice,
            string_count,
            |idx, cb| invoke_visit_string(visit_string, visit_ctx, idx, cb),
        )?;
        // SAFETY: caller guarantees at least DELETED_FILENAME_LEN writable bytes in out_name.
        let name_dst = unsafe { slice::from_raw_parts_mut(out_name, DELETED_FILENAME_LEN) };
        name_dst.copy_from_slice(&filename);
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
            "sx-usage-cache-{tag}-{}-{nonce}",
            std::process::id()
        ));
        std::fs::create_dir_all(&dir).expect("create temp dir");
        dir
    }

    struct WireReader<'a> {
        buf: &'a [u8],
        pos: usize,
    }

    impl<'a> WireReader<'a> {
        fn new(buf: &'a [u8]) -> Self {
            Self { buf, pos: 0 }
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
        fn u16_str(&mut self) -> String {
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
        fn pool(&mut self) -> Vec<String> {
            let n = self.u32() as usize;
            (0..n).map(|_| self.u16_str()).collect()
        }
        fn tally(&mut self) -> (i64, i64, i64, i64) {
            (self.i64(), self.i64(), self.i64(), self.i64())
        }
        fn bucket(&mut self) -> ((i64, i64, i64, i64), i64, i64) {
            (self.tally(), self.i64(), self.i64())
        }
    }

    #[derive(Debug, PartialEq)]
    struct DecodedChatUsage {
        days: Vec<(String, (i64, i64, i64, i64))>,
        models: Vec<(String, (i64, i64, i64, i64))>,
        scanned: i32,
        scanned_up_to: i64,
        scanned_bytes: i64,
        scanned_gen: i32,
        daily_models: Vec<(String, Vec<(String, ((i64, i64, i64, i64), i64, i64))>)>,
        source_stamp: String,
        deleted_at: i64,
    }

    fn read_decoded_chat_usage(r: &mut WireReader<'_>, pool: &[String]) -> DecodedChatUsage {
        let flags = r.u32();
        let days = if flags & CU_BIT_DAYS != 0 {
            let n = r.u32() as usize;
            (0..n)
                .map(|_| (pool[r.u32() as usize].clone(), r.tally()))
                .collect()
        } else {
            Vec::new()
        };
        let models = if flags & CU_BIT_MODELS != 0 {
            let n = r.u32() as usize;
            (0..n)
                .map(|_| (pool[r.u32() as usize].clone(), r.tally()))
                .collect()
        } else {
            Vec::new()
        };
        let scanned = if flags & CU_BIT_SCANNED != 0 {
            r.i32()
        } else {
            0
        };
        let scanned_up_to = if flags & CU_BIT_SCANNED_UP_TO != 0 {
            r.i64()
        } else {
            0
        };
        let scanned_bytes = if flags & CU_BIT_SCANNED_BYTES != 0 {
            r.i64()
        } else {
            0
        };
        let scanned_gen = if flags & CU_BIT_SCANNED_GEN != 0 {
            r.i32()
        } else {
            -1
        };
        let daily_models = if flags & CU_BIT_DAILY_MODELS != 0 {
            let d = r.u32() as usize;
            (0..d)
                .map(|_| {
                    let date = pool[r.u32() as usize].clone();
                    let m = r.u32() as usize;
                    let by_model = (0..m)
                        .map(|_| (pool[r.u32() as usize].clone(), r.bucket()))
                        .collect();
                    (date, by_model)
                })
                .collect()
        } else {
            Vec::new()
        };
        let source_stamp = if flags & CU_BIT_SOURCE_STAMP != 0 {
            pool[r.u32() as usize].clone()
        } else {
            String::new()
        };
        let deleted_at = if flags & CU_BIT_DELETED_AT != 0 {
            r.i64()
        } else {
            0
        };
        DecodedChatUsage {
            days,
            models,
            scanned,
            scanned_up_to,
            scanned_bytes,
            scanned_gen,
            daily_models,
            source_stamp,
            deleted_at,
        }
    }

    #[test]
    fn roundtrips_full_usage_snapshot_with_cjk_models_order_and_pretty_print() {
        let strings: Vec<Vec<u16>> = vec![
            "Asia/Shanghai", // 0: zoneId
            // chat 0
            "chat-中文-1", // 1: chatId
            "stamp:v1\"ok\\n", // 2: sourceStamp
            "2026-03-02", // 3: days[0]
            "2026-03-01", // 4: days[1] (non-sorted insertion order preserved)
            "历史/未知", // 5: models[0]
            "深度思考-R1🚀", // 6: models[1]
            "2026-03-02", // 7: dailyModels date 0
            "深度思考-R1🚀", // 8: dailyModels[0] model 0
            "历史/未知", // 9: dailyModels[0] model 1
            "2026-03-01", // 10: dailyModels date 1 (empty inner map)
            // chat 1 (mostly defaults)
            "chat-empty", // 11: chatId
            "",           // 12: sourceStamp
        ]
        .into_iter()
        .map(|s| s.encode_utf16().collect())
        .collect();

        let ints = vec![
            3, // schemaVersion
            2, // chats count
            // chat 0
            14, // scanned
            5,  // scannedGen
            2,  // days count
            2,  // models count
            2,  // dailyModels count
            2,  // dailyModels[0] inner count
            0,  // dailyModels[1] inner count (empty map survives roundtrip)
            // chat 1
            0,  // scanned
            -1, // scannedGen (default)
            0,  // days count
            0,  // models count
            0,  // dailyModels count
        ];
        let longs = vec![
            // chat 0
            1_772_400_000_000, // scannedUpTo
            8192,              // scannedBytes
            0,                 // deletedAt
            // days[0]
            1000, 400, 50, 200,
            // days[1]
            500, 100, 0, 25,
            // models[0]
            500, 100, 0, 25,
            // models[1]
            1000, 400, 50, 200,
            // dailyModels[0][0]
            1000, 400, 50, 200, 3, 1,
            // dailyModels[0][1]
            0, 0, 0, 0, 0, 2,
            // chat 1
            0, 0, 1_772_500_000_000,
        ];

        let encoded = encode_usage_snapshot(&ints, &longs, strings.len(), true, |idx, cb| {
            cb(Some(&strings[idx]))
        })
        .unwrap();
        let json = std::str::from_utf8(&encoded).unwrap();
        assert!(json.starts_with("{\n    \"schemaVersion\": 3,\n    \"chats\": {\n"));
        assert!(json.contains("\"2026-03-01\": {}"));
        assert!(json.contains("\"scannedGen\": -1"));
        assert!(json.ends_with("    \"zoneId\": \"Asia/Shanghai\"\n}"));

        // Write to temp file and read via file API
        let dir = temp_test_dir("snapshot-rt");
        let file = dir.join("usage.json");
        std::fs::write(&file, &encoded).unwrap();

        let wire = read_usage_snapshot_file(&file, 3).unwrap();
        let mut r = WireReader::new(&wire);
        assert_eq!(r.u32(), MAGIC_SNAPSHOT);
        let pool = r.pool();
        assert_eq!(r.i32(), 3);
        assert_eq!(pool[r.u32() as usize], "Asia/Shanghai");
        assert_eq!(r.u32(), 2);

        // chat 0
        assert_eq!(pool[r.u32() as usize], "chat-中文-1");
        let c0 = read_decoded_chat_usage(&mut r, &pool);
        assert_eq!(
            c0,
            DecodedChatUsage {
                days: vec![
                    ("2026-03-02".into(), (1000, 400, 50, 200)),
                    ("2026-03-01".into(), (500, 100, 0, 25)),
                ],
                models: vec![
                    ("历史/未知".into(), (500, 100, 0, 25)),
                    ("深度思考-R1🚀".into(), (1000, 400, 50, 200)),
                ],
                scanned: 14,
                scanned_up_to: 1_772_400_000_000,
                scanned_bytes: 8192,
                scanned_gen: 5,
                daily_models: vec![
                    (
                        "2026-03-02".into(),
                        vec![
                            ("深度思考-R1🚀".into(), ((1000, 400, 50, 200), 3, 1)),
                            ("历史/未知".into(), ((0, 0, 0, 0), 0, 2)),
                        ]
                    ),
                    ("2026-03-01".into(), vec![]),
                ],
                source_stamp: "stamp:v1\"ok\\n".into(),
                deleted_at: 0,
            }
        );

        // chat 1
        assert_eq!(pool[r.u32() as usize], "chat-empty");
        let c1 = read_decoded_chat_usage(&mut r, &pool);
        assert_eq!(
            c1,
            DecodedChatUsage {
                days: vec![],
                models: vec![],
                scanned: 0,
                scanned_up_to: 0,
                scanned_bytes: 0,
                scanned_gen: -1,
                daily_models: vec![],
                source_stamp: String::new(),
                deleted_at: 1_772_500_000_000,
            }
        );
        assert_eq!(r.pos, wire.len());

        // Schema mismatch check
        assert_eq!(
            read_usage_snapshot_file(&file, 4),
            Err(STATUS_SCHEMA_MISMATCH)
        );
        // Missing file check
        assert_eq!(
            read_usage_snapshot_file(&dir.join("missing.json"), 3),
            Err(STATUS_MISSING)
        );
        // Directory as file check
        assert_eq!(read_usage_snapshot_file(&dir, 3), Err(STATUS_MISSING));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn usage_snapshot_defaults_unknown_keys_and_edge_fallbacks() {
        // Legacy flat cache with unknown keys & missing schemaVersion -> schemaVersion=0 mismatch
        let legacy = br#"{"days":{"2026-03-01":{"prompt":100}},"lastScanned":{"c1":123}}"#;
        assert_eq!(
            decode_usage_snapshot_bytes(legacy, 3),
            Err(STATUS_SCHEMA_MISMATCH)
        );
        // Same legacy cache accepted when expected_schema_version == -1
        let wire = decode_usage_snapshot_bytes(legacy, -1).unwrap();
        let mut r = WireReader::new(&wire);
        assert_eq!(r.u32(), MAGIC_SNAPSHOT);
        let pool = r.pool();
        assert_eq!(r.i32(), 0); // schemaVersion default 0
        assert_eq!(pool[r.u32() as usize], "");
        assert_eq!(r.u32(), 0); // empty chats
        assert_eq!(r.pos, wire.len());

        // Partial ChatUsage fills exact Kotlin defaults (notably scannedGen = -1!)
        let minimal = br#"{"schemaVersion":3,"chats":{"c1":{"future":[1,true,null]}}}"#;
        let wire = decode_usage_snapshot_bytes(minimal, 3).unwrap();
        let mut r = WireReader::new(&wire);
        assert_eq!(r.u32(), MAGIC_SNAPSHOT);
        let pool = r.pool();
        assert_eq!(r.i32(), 3);
        assert_eq!(pool[r.u32() as usize], "");
        assert_eq!(r.u32(), 1);
        assert_eq!(pool[r.u32() as usize], "c1");
        let cu = read_decoded_chat_usage(&mut r, &pool);
        assert_eq!(cu.scanned_gen, -1);
        assert_eq!(cu.scanned, 0);
        assert_eq!(cu.deleted_at, 0);
        assert_eq!(r.pos, wire.len());

        // Compatibility fallbacks: surrogate escape, duplicate keys (struct & map), invalid UTF-8
        assert_eq!(
            decode_usage_snapshot_bytes(
                br#"{"schemaVersion":3,"zoneId":"\uD83D\uDE00"}"#,
                3
            ),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_usage_snapshot_bytes(
                br#"{"schemaVersion":3,"schemaVersion":3}"#,
                3
            ),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_usage_snapshot_bytes(
                br#"{"schemaVersion":3,"chats":{"a":{},"a":{}}}"#,
                3
            ),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_usage_snapshot_bytes(b"{\"schemaVersion\":3,\"zoneId\":\"\xff\"}", 3),
            Err(STATUS_FALLBACK)
        );

        // Deep unknown nesting (>128) either parses cleanly via IgnoredAny or falls back;
        // it must NEVER be rejected as STATUS_INVALID.
        let deep_unknown_arr = format!(
            "{{\"schemaVersion\":3,\"extra\":{}{}}}",
            "[".repeat(200),
            "]".repeat(200)
        );
        let deep_unknown_obj = format!(
            "{{\"schemaVersion\":3,\"extra\":{}1{}}}",
            "{\"a\":".repeat(200),
            "}".repeat(200)
        );
        for deep in [deep_unknown_arr.as_bytes(), deep_unknown_obj.as_bytes()] {
            let res = decode_usage_snapshot_bytes(deep, 3);
            assert!(
                res.is_ok() || res == Err(STATUS_FALLBACK),
                "deep unknown must succeed or fall back, got {res:?}"
            );
        }

        // Data/type mismatches defer to STATUS_FALLBACK so Kotlin's exact decoder decides
        // (e.g. decodeCoreObject accepts quoted numerics).
        for fallback_case in [
            &b"[]"[..],
            &b"{\"schemaVersion\":\"3\"}"[..],
            &b"{\"schemaVersion\":3.0}"[..],
            &b"{\"schemaVersion\":2147483648}"[..],
            &b"{\"schemaVersion\":3,\"chats\":{\"c1\":{\"scanned\":null}}}"[..],
        ] {
            assert_eq!(
                decode_usage_snapshot_bytes(fallback_case, 3),
                Err(STATUS_FALLBACK),
                "expected FALLBACK for {:?}",
                std::str::from_utf8(fallback_case)
            );
        }

        // Definite JSON syntax / EOF / trailing-token errors return STATUS_INVALID.
        for invalid in [
            &b"{ truncated"[..],
            &b"{\"schemaVersion\":3} trailing"[..],
            &b""[..],
        ] {
            assert_eq!(
                decode_usage_snapshot_bytes(invalid, 3),
                Err(STATUS_INVALID),
                "expected INVALID for {:?}",
                std::str::from_utf8(invalid)
            );
        }
    }

    #[test]
    fn deleted_usage_encode_sha256_and_batch_dir_scan() {
        let dir = temp_test_dir("deleted-scan");

        // Missing subdir returns STATUS_MISSING
        assert_eq!(
            scan_deleted_usage_dir(&dir.join("absent")),
            Err(STATUS_MISSING)
        );

        // Encode a DeletedUsageEntry with CJK id & verify SHA-256 hex filename
        let id = "chat/中文-1";
        let expected_digest = crate::sha256::hash_bytes(id.as_bytes());
        let expected_hex: String = expected_digest.iter().map(|b| format!("{b:02x}")).collect();
        let expected_name = format!("{expected_hex}.json");

        let strings: Vec<Vec<u16>> = vec![
            id,
            "Asia/Shanghai",
            "live:7",
            "2026-03-01",
            "模型甲",
            "2026-03-01",
            "模型甲",
        ]
        .into_iter()
        .map(|s| s.encode_utf16().collect())
        .collect();
        let ints = vec![
            2,  // scanned
            -2, // scannedGen
            1,  // days
            1,  // models
            1,  // dailyModels
            1,  // dailyModels[0] inner
        ];
        let longs = vec![
            1000, // scannedUpTo
            256,  // scannedBytes
            9999, // deletedAt
            100, 40, 10, 5, // days[0]
            100, 40, 10, 5, // models[0]
            100, 40, 10, 5, 1, 0, // dailyModels[0][0]
        ];
        let (fname_bytes, json_bytes) =
            encode_deleted_usage(&ints, &longs, strings.len(), |idx, cb| {
                cb(Some(&strings[idx]))
            })
            .unwrap();
        assert_eq!(std::str::from_utf8(&fname_bytes).unwrap(), expected_name);
        let json_str = std::str::from_utf8(&json_bytes).unwrap();
        assert!(json_str.starts_with("{\"id\":\"chat/中文-1\",\"usage\":{"));
        assert!(json_str.ends_with(",\"zoneId\":\"Asia/Shanghai\"}"));

        // Populate deleted-usage dir with:
        // 1. valid encoded record
        std::fs::write(dir.join(&expected_name), &json_bytes).unwrap();
        // 2. legacy record with unknown fields + defaults
        std::fs::write(
            dir.join("legacy.json"),
            r#"{"id":"legacy-chat","zoneId":"UTC","usage":{"deletedAt":99,"dailyModels":{"2026-03-01":{"m":{"reported":1,"tokens":{"prompt":5,"completion":7}}}}},"futureField":{"a":[true,null]}}"#,
        )
        .unwrap();
        // 3. corrupt truncated JSON -> issue #1
        std::fs::write(dir.join("corrupt.json"), "{ truncated").unwrap();
        // 4. blank id (including Unicode whitespace \u3000) -> issue #2
        std::fs::write(
            dir.join("blank_id.json"),
            "{\"id\":\"  \u{3000}\\t\",\"zoneId\":\"UTC\",\"usage\":{\"deletedAt\":50}}",
        )
        .unwrap();
        // 5. deletedAt == 0 -> issue #3
        std::fs::write(
            dir.join("zero_deleted.json"),
            r#"{"id":"not-deleted","zoneId":"UTC","usage":{"deletedAt":0}}"#,
        )
        .unwrap();
        // 6. missing required zoneId -> issue #4
        std::fs::write(
            dir.join("missing_zone.json"),
            r#"{"id":"no-zone","usage":{"deletedAt":10}}"#,
        )
        .unwrap();
        // 7. subdirectory ending with .json -> issue #5
        std::fs::create_dir(dir.join("subdir.json")).unwrap();
        // 8. non-.json files MUST be ignored (no issue, not parsed)
        std::fs::write(dir.join("temp.json.tmp"), "{ broken tmp").unwrap();
        std::fs::write(dir.join("README.txt"), "ignored").unwrap();
        std::fs::write(dir.join("UPPER.JSON"), "ignored").unwrap();

        let wire = scan_deleted_usage_dir(&dir).unwrap();
        let mut r = WireReader::new(&wire);
        assert_eq!(r.u32(), MAGIC_DELETED_SCAN);
        assert_eq!(r.u32(), 5); // exact 5 corrupt/invalid .json entries
        let pool = r.pool();
        let count = r.u32();
        assert_eq!(count, 2);
        let mut by_id = HashMap::new();
        for _ in 0..count {
            let entry_id = pool[r.u32() as usize].clone();
            let usage = read_decoded_chat_usage(&mut r, &pool);
            by_id.insert(entry_id, usage);
        }
        assert_eq!(r.pos, wire.len());
        assert_eq!(by_id[id].deleted_at, 9999);
        assert_eq!(by_id[id].scanned_gen, -2);
        assert_eq!(by_id[id].source_stamp, "live:7");
        assert_eq!(by_id["legacy-chat"].deleted_at, 99);
        assert_eq!(by_id["legacy-chat"].scanned_gen, -1);

        // Adding a surrogate-escape file triggers STATUS_FALLBACK for the whole dir
        std::fs::write(
            dir.join("surrogate.json"),
            r#"{"id":"\uD83D\uDE00","zoneId":"UTC","usage":{"deletedAt":5}}"#,
        )
        .unwrap();
        assert_eq!(scan_deleted_usage_dir(&dir), Err(STATUS_FALLBACK));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn deleted_usage_encode_handles_unpaired_surrogates_like_java_utf8() {
        let mut bad_id: Vec<u16> = "a".encode_utf16().collect();
        bad_id.push(0xD800);
        bad_id.push(b'b' as u16);
        bad_id.push(0xDC00);
        let expected_hash = crate::sha256::hash_bytes(b"a?b?");
        let expected_hex: String = expected_hash.iter().map(|b| format!("{b:02x}")).collect();
        let strings: Vec<Vec<u16>> = vec![bad_id, "UTC".encode_utf16().collect(), Vec::new()];
        let ints = vec![0, -1, 0, 0, 0];
        let longs = vec![0, 0, 42];
        let (fname, json) = encode_deleted_usage(&ints, &longs, strings.len(), |idx, cb| {
            cb(Some(&strings[idx]))
        })
        .unwrap();
        assert_eq!(
            std::str::from_utf8(&fname).unwrap(),
            format!("{expected_hex}.json")
        );
        assert!(
            std::str::from_utf8(&json)
                .unwrap()
                .starts_with(r#"{"id":"a?b?","usage":"#)
        );
    }

    #[test]
    fn pretty_print_matches_kotlinx_serialization_exact_bytes_and_ffi_roundtrip() {
        // Empty UsageSnapshot()
        let empty_strings: Vec<Vec<u16>> = vec![Vec::new()];
        let empty_ints = vec![0, 0];
        let empty_out =
            encode_usage_snapshot(&empty_ints, &[], empty_strings.len(), true, |idx, cb| {
                cb(Some(&empty_strings[idx]))
            })
            .unwrap();
        assert_eq!(
            std::str::from_utf8(&empty_out).unwrap(),
            "{\n    \"schemaVersion\": 0,\n    \"chats\": {},\n    \"zoneId\": \"\"\n}"
        );

        // Populated UsageSnapshot with empty inner dailyModels map
        let strings: Vec<Vec<u16>> = vec!["UTC", "c1", "", "2026-03-01", "2026-03-01"]
            .into_iter()
            .map(|s| s.encode_utf16().collect())
            .collect();
        let ints = vec![3, 1, 0, -1, 1, 0, 1, 0];
        let longs = vec![0, 0, 0, 1, 2, 3, 4];
        let out = encode_usage_snapshot(&ints, &longs, strings.len(), true, |idx, cb| {
            cb(Some(&strings[idx]))
        })
        .unwrap();
        let expected = "{\n    \"schemaVersion\": 3,\n    \"chats\": {\n        \"c1\": {\n            \"days\": {\n                \"2026-03-01\": {\n                    \"prompt\": 1,\n                    \"completion\": 2,\n                    \"reasoning\": 3,\n                    \"cached\": 4\n                }\n            },\n            \"models\": {},\n            \"scanned\": 0,\n            \"scannedUpTo\": 0,\n            \"scannedBytes\": 0,\n            \"scannedGen\": -1,\n            \"dailyModels\": {\n                \"2026-03-01\": {}\n            },\n            \"sourceStamp\": \"\",\n            \"deletedAt\": 0\n        }\n    },\n    \"zoneId\": \"UTC\"\n}";
        assert_eq!(std::str::from_utf8(&out).unwrap(), expected);

        // Verify extern "C" FFI decode + free roundtrip
        let mut buf = SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        };
        let status = unsafe { sx_usage_snapshot_decode(out.as_ptr(), out.len(), 3, &mut buf) };
        assert_eq!(status, STATUS_OK);
        assert!(!buf.data.is_null());
        assert!(buf.len > 8);
        unsafe { crate::sx_search_free(buf.data, buf.len) };

        // Verify duplicate detection across > SMALL_DEDUP_LIMIT (HashSet promotion)
        let mut big = String::from(r#"{"schemaVersion":3,"chats":{"#);
        for i in 0..12 {
            if i > 0 {
                big.push(',');
            }
            big.push_str(&format!("\"c{i}\":{{}}"));
        }
        big.push_str(r#","c0":{}}}"#);
        assert_eq!(
            decode_usage_snapshot_bytes(big.as_bytes(), 3),
            Err(STATUS_FALLBACK)
        );
    }
}
