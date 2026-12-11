//! Safe Rust hot paths for MCP transport JSON-RPC framing, plain/fallback tool preview redaction,
//! voice dictation PCM/WAV/ASR extraction, Base64 screenshot encoding, and virtual screen status.
//!
//! All functions return `STATUS_FALLBACK` (4) on edge cases (recursion limits, unpaired surrogates,
//! surrogate JSON escapes, quoted numeric IDs, duplicate keys, or oversized inputs) so Kotlin makes
//! the authoritative decision with 100% parity.

use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer, java_whitespace};
use memchr::{memchr, memchr2, memchr_iter};
use serde::de::{self, DeserializeSeed, IgnoredAny, MapAccess, Visitor};
use serde_json::value::RawValue;
use std::borrow::Cow;
use std::fmt;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::{ptr, slice};

const STATUS_EMPTY: i32 = 1;
const STATUS_FALLBACK: i32 = 4;

const MAX_RPC_LINE_UNITS: usize = 1024 * 1024;
const MAX_PREVIEW_UNITS_IN: usize = 4 * 1024 * 1024;
const MAX_PREVIEW_UNITS_OUT: usize = 512;
const MAX_DICTATION_JSON_UNITS: usize = 4 * 1024 * 1024;
const MAX_PCM_SAMPLES: usize = 1_048_576;
const MAX_BASE64_INPUT_BYTES: usize = 16 * 1024 * 1024;
const MAX_WARNING_UNITS: usize = 64 * 1024;
const MAX_OUTPUT_BYTES: usize = 24 * 1024 * 1024;

// `sx_mcp_classify_rpc_line` action codes.
pub(crate) const RPC_ACTION_IGNORE: i32 = 0;
pub(crate) const RPC_ACTION_BROKEN_JSON: i32 = 1;
pub(crate) const RPC_ACTION_SERVER_REQUEST: i32 = 2;
pub(crate) const RPC_ACTION_RESPONSE: i32 = 3;

// `sx_mcp_match_http_response` action codes.
pub(crate) const HTTP_ACTION_SKIP: i32 = 0;
pub(crate) const HTTP_ACTION_INVALID_JSON: i32 = 1;
pub(crate) const HTTP_ACTION_MATCH: i32 = 2;

const LEVEL_SCALE: f64 = 5.0;

// ─── Shared helpers ──────────────────────────────────────────────────────────

fn init_output(output: *mut SearchBuffer) -> bool {
    if output.is_null() {
        return false;
    }
    // SAFETY: caller provides writable, aligned SearchBuffer storage.
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        });
    }
    true
}

fn write_output_bytes(output: *mut SearchBuffer, data: Vec<u8>) -> Result<(), i32> {
    if data.len() > MAX_OUTPUT_BYTES {
        return Err(STATUS_FALLBACK);
    }
    let owned = data.into_boxed_slice();
    let len = owned.len();
    let ptr = Box::into_raw(owned) as *mut u8;
    // SAFETY: output pointer was validated by `init_output`.
    unsafe {
        output.write(SearchBuffer { data: ptr, len });
    }
    Ok(())
}

#[inline]
fn is_kotlin_whitespace_u16(unit: u16) -> bool {
    if unit <= 0x20 {
        return unit == 0x20 || (0x09..=0x0d).contains(&unit) || (0x1c..=0x1f).contains(&unit);
    }
    if unit < 0x80 {
        return false;
    }
    char::from_u32(u32::from(unit)).is_some_and(java_whitespace)
}

#[inline]
fn is_json_ws_byte(b: u8) -> bool {
    matches!(b, b' ' | b'\t' | b'\n' | b'\r')
}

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

fn is_serde_fallback_error(err: &serde_json::Error) -> bool {
    let msg = err.to_string();
    msg.contains("recursion limit") || msg.contains("number out of range")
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

fn encode_utf16le_bytes(text: &str, max_units: Option<usize>) -> Vec<u8> {
    let cap_units = match max_units {
        Some(limit) => text.len().min(limit),
        None => text.len(),
    };
    let mut out = Vec::with_capacity(cap_units.saturating_mul(2));
    if let Some(limit) = max_units {
        for u in text.encode_utf16().take(limit) {
            out.extend_from_slice(&u.to_le_bytes());
        }
    } else {
        for u in text.encode_utf16() {
            out.extend_from_slice(&u.to_le_bytes());
        }
    }
    out
}

fn push_ascii_as_utf16le(out: &mut Vec<u8>, ascii: &[u8]) {
    out.reserve(ascii.len().saturating_mul(2));
    for &b in ascii {
        out.push(b);
        out.push(0);
    }
}

/// Appends a Kotlin `JsonPrimitive(String).toString()` escaped JSON string as UTF-16LE bytes.
fn push_kotlin_json_string_u16_as_utf16le(out: &mut Vec<u8>, units: &[u16]) {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    out.reserve(units.len().saturating_mul(2).saturating_add(4));
    out.push(b'"');
    out.push(0);
    for &u in units {
        match u {
            0x08 => push_ascii_as_utf16le(out, b"\\b"),
            0x09 => push_ascii_as_utf16le(out, b"\\t"),
            0x0A => push_ascii_as_utf16le(out, b"\\n"),
            0x0C => push_ascii_as_utf16le(out, b"\\f"),
            0x0D => push_ascii_as_utf16le(out, b"\\r"),
            0x22 => push_ascii_as_utf16le(out, b"\\\""),
            0x5C => push_ascii_as_utf16le(out, b"\\\\"),
            0x00..=0x1F => {
                let esc = [
                    b'\\',
                    b'u',
                    b'0',
                    b'0',
                    HEX[(u >> 4) as usize],
                    HEX[(u & 0xF) as usize],
                ];
                push_ascii_as_utf16le(out, &esc);
            }
            _ => out.extend_from_slice(&u.to_le_bytes()),
        }
    }
    out.push(b'"');
    out.push(0);
}

fn push_kotlin_json_str_as_utf16le(out: &mut Vec<u8>, s: &str) {
    let units: Vec<u16> = s.encode_utf16().collect();
    push_kotlin_json_string_u16_as_utf16le(out, &units);
}

/// True if `s` looks like a Kotlin `toLongOrNull()` candidate (optional `+`/`-` + ASCII digits).
fn looks_like_kotlin_long(s: &str) -> bool {
    let bytes = s.as_bytes();
    if bytes.is_empty() {
        return false;
    }
    let start = usize::from(matches!(bytes[0], b'+' | b'-'));
    start < bytes.len() && bytes[start..].iter().all(|b| b.is_ascii_digit())
}

// ─── 1A. MCP StdioTransport JSON-RPC line classifier ─────────────────────────

#[derive(Debug, PartialEq, Eq)]
pub(crate) enum RpcLineOutcome {
    Ignore,
    BrokenJson,
    ServerRequest(Vec<u8>), // UTF-16LE reply JSON
    Response(i64),
}

struct RpcTopLevel<'de> {
    has_method: bool,
    raw_id: Option<&'de RawValue>,
}

struct RpcTopLevelSeed<'a>(&'a mut ParseFlags);

impl<'de> DeserializeSeed<'de> for RpcTopLevelSeed<'_> {
    type Value = RpcTopLevel<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for RpcTopLevelSeed<'_> {
    type Value = RpcTopLevel<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("JSON-RPC object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut has_method = false;
        let mut raw_id: Option<&'de RawValue> = None;

        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "method" => {
                    if has_method {
                        return Err(self.0.request_fallback("duplicate method key"));
                    }
                    has_method = true;
                    let _: IgnoredAny = map.next_value()?;
                }
                "id" => {
                    if raw_id.is_some() {
                        return Err(self.0.request_fallback("duplicate id key"));
                    }
                    let val: &'de RawValue = map.next_value()?;
                    raw_id = Some(val);
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }

        Ok(RpcTopLevel { has_method, raw_id })
    }
}

fn is_plain_json_integer(raw: &str) -> bool {
    let bytes = raw.as_bytes();
    if bytes.is_empty() {
        return false;
    }
    let start = usize::from(bytes[0] == b'-');
    start < bytes.len() && bytes[start..].iter().all(|b| b.is_ascii_digit())
}

fn build_method_not_supported_reply(raw_id: &str) -> Result<Vec<u8>, i32> {
    const PREFIX: &[u8] = br#"{"jsonrpc":"2.0","id":"#;
    const SUFFIX: &[u8] =
        br#","error":{"code":-32601,"message":"Client method not supported"}}"#;

    let mut out = Vec::with_capacity((PREFIX.len() + raw_id.len() + SUFFIX.len() + 4) * 2);
    push_ascii_as_utf16le(&mut out, PREFIX);
    if raw_id == "null"
        || raw_id == "true"
        || raw_id == "false"
        || is_plain_json_integer(raw_id)
    {
        push_ascii_as_utf16le(&mut out, raw_id.as_bytes());
    } else if raw_id.starts_with('"') {
        let Ok(decoded) = serde_json::from_str::<Cow<'_, str>>(raw_id) else {
            return Err(STATUS_FALLBACK);
        };
        push_kotlin_json_str_as_utf16le(&mut out, decoded.as_ref());
    } else {
        // Object, array, float/exponent id: defer to Kotlin `JsonObject.toString()`.
        return Err(STATUS_FALLBACK);
    }
    push_ascii_as_utf16le(&mut out, SUFFIX);
    Ok(out)
}

pub(crate) fn classify_rpc_line_u16(units: &[u16]) -> Result<RpcLineOutcome, i32> {
    let Some(first_non_ws) = units.iter().position(|&u| !is_kotlin_whitespace_u16(u)) else {
        return Ok(RpcLineOutcome::Ignore);
    };
    if units[first_non_ws] != b'{' as u16 {
        // Kotlin `parseToJsonElement(line).jsonObject` always throws on any line whose
        // `trimStart()` does not start with '{', and the catch block skips it.
        return Ok(RpcLineOutcome::Ignore);
    }
    let Ok(text) = String::from_utf16(units) else {
        return Err(STATUS_FALLBACK);
    };
    if contains_surrogate_escape(text.as_bytes()) {
        return Err(STATUS_FALLBACK);
    }

    let mut flags = ParseFlags::default();
    let mut de = serde_json::Deserializer::from_str(&text);
    let parsed = RpcTopLevelSeed(&mut flags).deserialize(&mut de);
    let top = match parsed {
        Ok(top) => {
            if let Err(err) = de.end() {
                if flags.fallback || is_serde_fallback_error(&err) {
                    return Err(STATUS_FALLBACK);
                }
                return Ok(RpcLineOutcome::BrokenJson);
            }
            top
        }
        Err(err) => {
            if flags.fallback || is_serde_fallback_error(&err) {
                return Err(STATUS_FALLBACK);
            }
            return Ok(RpcLineOutcome::BrokenJson);
        }
    };

    let Some(raw_id_val) = top.raw_id else {
        return Ok(RpcLineOutcome::Ignore);
    };
    let raw_id = raw_id_val.get();

    if top.has_method {
        let reply = build_method_not_supported_reply(raw_id)?;
        return Ok(RpcLineOutcome::ServerRequest(reply));
    }

    // Response path: mirrors `(message["id"] as? JsonPrimitive)?.content?.toLongOrNull() ?: continue`
    let first_byte = raw_id.as_bytes().first().copied().unwrap_or(0);
    if matches!(first_byte, b'{' | b'[') {
        return Ok(RpcLineOutcome::Ignore);
    }
    if raw_id == "null" || raw_id == "true" || raw_id == "false" {
        return Ok(RpcLineOutcome::Ignore);
    }
    if first_byte == b'"' {
        let Ok(decoded) = serde_json::from_str::<Cow<'_, str>>(raw_id) else {
            return Err(STATUS_FALLBACK);
        };
        if looks_like_kotlin_long(decoded.as_ref()) {
            // Quoted numeric ID edge case: defer to Kotlin for authoritative parity.
            return Err(STATUS_FALLBACK);
        }
        return Ok(RpcLineOutcome::Ignore);
    }
    if raw_id == "-0" {
        return Err(STATUS_FALLBACK);
    }
    if is_plain_json_integer(raw_id) {
        if let Ok(id) = raw_id.parse::<i64>() {
            return Ok(RpcLineOutcome::Response(id));
        }
    }
    // Float / scientific notation / out-of-i64-range integer -> Kotlin `toLongOrNull()` is null.
    Ok(RpcLineOutcome::Ignore)
}

// ─── 1B. MCP HttpTransport SSE event matcher ─────────────────────────────────

struct HttpEventTop<'de> {
    has_method: bool,
    has_result_or_error: bool,
    raw_id: Option<&'de RawValue>,
}

struct HttpEventSeed<'a>(&'a mut ParseFlags);

impl<'de> DeserializeSeed<'de> for HttpEventSeed<'_> {
    type Value = HttpEventTop<'de>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for HttpEventSeed<'_> {
    type Value = HttpEventTop<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("JSON-RPC HTTP response object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut has_method = false;
        let mut has_result = false;
        let mut has_error = false;
        let mut raw_id: Option<&'de RawValue> = None;

        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "method" => {
                    if has_method {
                        return Err(self.0.request_fallback("duplicate method key"));
                    }
                    has_method = true;
                    let _: IgnoredAny = map.next_value()?;
                }
                "result" => {
                    if has_result {
                        return Err(self.0.request_fallback("duplicate result key"));
                    }
                    has_result = true;
                    let _: IgnoredAny = map.next_value()?;
                }
                "error" => {
                    if has_error {
                        return Err(self.0.request_fallback("duplicate error key"));
                    }
                    has_error = true;
                    let _: IgnoredAny = map.next_value()?;
                }
                "id" => {
                    if raw_id.is_some() {
                        return Err(self.0.request_fallback("duplicate id key"));
                    }
                    let val: &'de RawValue = map.next_value()?;
                    raw_id = Some(val);
                }
                _ => {
                    let _: IgnoredAny = map.next_value()?;
                }
            }
        }

        Ok(HttpEventTop {
            has_method,
            has_result_or_error: has_result || has_error,
            raw_id,
        })
    }
}

pub(crate) fn match_http_sse_event_u16(units: &[u16], expected_id: i64) -> Result<i32, i32> {
    if units == [b'[' as u16, b'D' as u16, b'O' as u16, b'N' as u16, b'E' as u16, b']' as u16] {
        return Ok(HTTP_ACTION_SKIP);
    }
    let Ok(text) = String::from_utf16(units) else {
        return Err(STATUS_FALLBACK);
    };
    if contains_surrogate_escape(text.as_bytes()) {
        return Err(STATUS_FALLBACK);
    }

    let mut flags = ParseFlags::default();
    let mut de = serde_json::Deserializer::from_str(&text);
    let parsed = HttpEventSeed(&mut flags).deserialize(&mut de);
    let top = match parsed {
        Ok(top) => {
            if let Err(err) = de.end() {
                if flags.fallback || is_serde_fallback_error(&err) {
                    return Err(STATUS_FALLBACK);
                }
                return Ok(HTTP_ACTION_INVALID_JSON);
            }
            top
        }
        Err(err) => {
            if flags.fallback || is_serde_fallback_error(&err) {
                return Err(STATUS_FALLBACK);
            }
            return Ok(HTTP_ACTION_INVALID_JSON);
        }
    };

    if top.has_method || !top.has_result_or_error {
        return Ok(HTTP_ACTION_SKIP);
    }
    let Some(raw_id_val) = top.raw_id else {
        return Ok(HTTP_ACTION_SKIP);
    };
    let raw_id = raw_id_val.get();
    if raw_id == "-0" {
        return Err(STATUS_FALLBACK);
    }
    if raw_id.starts_with('"') {
        let Ok(decoded) = serde_json::from_str::<Cow<'_, str>>(raw_id) else {
            return Err(STATUS_FALLBACK);
        };
        if looks_like_kotlin_long(decoded.as_ref()) {
            return Err(STATUS_FALLBACK);
        }
        return Ok(HTTP_ACTION_SKIP);
    }
    if is_plain_json_integer(raw_id) && raw_id.parse::<i64>().ok() == Some(expected_id) {
        return Ok(HTTP_ACTION_MATCH);
    }
    Ok(HTTP_ACTION_SKIP)
}

// ─── 2. ToolPreview plain/fallback text redaction ────────────────────────────

#[inline]
fn is_ascii_word(b: u8) -> bool {
    b.is_ascii_alphanumeric() || b == b'_'
}

#[inline]
fn is_java_regex_ws_byte(b: u8) -> bool {
    matches!(b, b' ' | b'\t' | b'\n' | 0x0B | 0x0C | b'\r')
}

#[inline]
fn is_bearer_token_byte(b: u8) -> bool {
    b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'~' | b'+' | b'/' | b'=' | b'-')
}

fn mask_url_credentials(input: &str) -> Cow<'_, str> {
    let bytes = input.as_bytes();
    if memchr(b'@', bytes).is_none() || !input.contains("://") {
        return Cow::Borrowed(input);
    }
    let mut out: Option<String> = None;
    let mut last = 0usize;
    let mut i = 0usize;
    while i < bytes.len() {
        let boundary = i == 0 || !is_ascii_word(bytes[i - 1]);
        if boundary && bytes[i].is_ascii_alphabetic() {
            let mut s = i + 1;
            while s < bytes.len()
                && (bytes[s].is_ascii_alphanumeric() || matches!(bytes[s], b'+' | b'.' | b'-'))
            {
                s += 1;
            }
            if s + 3 < bytes.len() && &bytes[s..s + 3] == b"://" {
                let cred_start = s + 3;
                let mut c = cred_start;
                while c < bytes.len()
                    && bytes[c] != b'/'
                    && !is_java_regex_ws_byte(bytes[c])
                    && bytes[c] != b'@'
                {
                    c += 1;
                }
                if c > cred_start && c < bytes.len() && bytes[c] == b'@' {
                    let buf = out.get_or_insert_with(|| String::with_capacity(input.len()));
                    buf.push_str(&input[last..cred_start]);
                    buf.push_str("•••@");
                    i = c + 1;
                    last = i;
                    continue;
                }
            }
        }
        i += 1;
    }
    match out {
        None => Cow::Borrowed(input),
        Some(mut buf) => {
            buf.push_str(&input[last..]);
            Cow::Owned(buf)
        }
    }
}

fn mask_bearer(input: &str) -> Cow<'_, str> {
    let bytes = input.as_bytes();
    let mut out: Option<String> = None;
    let mut last = 0usize;
    let mut i = 0usize;
    while let Some(rel) = memchr2(b'b', b'B', &bytes[i..]) {
        i += rel;
        let boundary = i == 0 || !is_ascii_word(bytes[i - 1]);
        let kw_len = if boundary
            && bytes
                .get(i..i + 6)
                .is_some_and(|w| w.eq_ignore_ascii_case(b"bearer"))
        {
            6
        } else if boundary
            && bytes
                .get(i..i + 5)
                .is_some_and(|w| w.eq_ignore_ascii_case(b"basic"))
        {
            5
        } else {
            0
        };
        if kw_len > 0 {
            let mut p = i + kw_len;
            let ws_start = p;
            while p < bytes.len() && is_java_regex_ws_byte(bytes[p]) {
                p += 1;
            }
            if p > ws_start {
                let tok_start = p;
                while p < bytes.len() && is_bearer_token_byte(bytes[p]) {
                    p += 1;
                }
                if p > tok_start {
                    let buf = out.get_or_insert_with(|| String::with_capacity(input.len()));
                    buf.push_str(&input[last..i + kw_len]);
                    buf.push_str(" •••");
                    i = p;
                    last = i;
                    continue;
                }
            }
        }
        i += 1;
    }
    match out {
        None => Cow::Borrowed(input),
        Some(mut buf) => {
            buf.push_str(&input[last..]);
            Cow::Owned(buf)
        }
    }
}

fn ends_with_assignment_keyword(ident: &[u8]) -> bool {
    const KEYWORDS: &[&[u8]] = &[
        b"api_key",
        b"api-key",
        b"apikey",
        b"token",
        b"password",
        b"secret",
    ];
    if ident.len() < 5
        || !matches!(
            ident[ident.len() - 1],
            b'y' | b'Y' | b'n' | b'N' | b'd' | b'D' | b't' | b'T'
        )
    {
        return false;
    }
    KEYWORDS.iter().any(|kw| {
        ident.len() >= kw.len() && ident[ident.len() - kw.len()..].eq_ignore_ascii_case(kw)
    })
}

fn mask_assignment(input: &str) -> Cow<'_, str> {
    let bytes = input.as_bytes();
    if memchr2(b'=', b':', bytes).is_none() {
        return Cow::Borrowed(input);
    }
    let mut out: Option<String> = None;
    let mut last = 0usize;
    let mut i = 0usize;
    while i < bytes.len() {
        if is_ascii_word(bytes[i]) || bytes[i] == b'-' {
            let start = i;
            while i < bytes.len() && (is_ascii_word(bytes[i]) || bytes[i] == b'-') {
                i += 1;
            }
            if ends_with_assignment_keyword(&bytes[start..i]) {
                let mut p = i;
                while p < bytes.len() && is_java_regex_ws_byte(bytes[p]) {
                    p += 1;
                }
                if p < bytes.len() && matches!(bytes[p], b'=' | b':') {
                    p += 1;
                    while p < bytes.len() && is_java_regex_ws_byte(bytes[p]) {
                        p += 1;
                    }
                    let prefix_end = p;
                    let val_end = if p < bytes.len() && bytes[p] == b'"' {
                        let mut k = p + 1;
                        while k < bytes.len() && bytes[k] != b'"' {
                            k += 1;
                        }
                        if k < bytes.len() { Some(k + 1) } else { None }
                    } else if p < bytes.len() && bytes[p] == b'\'' {
                        let mut k = p + 1;
                        while k < bytes.len() && bytes[k] != b'\'' {
                            k += 1;
                        }
                        if k < bytes.len() { Some(k + 1) } else { None }
                    } else {
                        None
                    };
                    let val_end = val_end.or_else(|| {
                        let mut k = p;
                        while k < bytes.len()
                            && !is_java_regex_ws_byte(bytes[k])
                            && !matches!(bytes[k], b',' | b';' | b'&' | b'}')
                        {
                            k += 1;
                        }
                        (k > p).then_some(k)
                    });
                    if let Some(end) = val_end {
                        let buf = out.get_or_insert_with(|| String::with_capacity(input.len()));
                        buf.push_str(&input[last..prefix_end]);
                        buf.push_str("•••");
                        i = end;
                        last = i;
                        continue;
                    }
                }
            }
            continue;
        }
        i += 1;
    }
    match out {
        None => Cow::Borrowed(input),
        Some(mut buf) => {
            buf.push_str(&input[last..]);
            Cow::Owned(buf)
        }
    }
}

fn first_non_blank_trimmed_line(text: &str) -> Option<&str> {
    for raw_line in text.split('\n') {
        let stripped_cr = raw_line.strip_suffix('\r').unwrap_or(raw_line);
        let trimmed = stripped_cr.trim_matches(java_whitespace);
        if !trimmed.is_empty() {
            return Some(trimmed);
        }
    }
    None
}

/// Returns true only when `kotlinx.serialization.json.Json { isLenient = true }.parseToJsonElement`
/// is guaranteed to throw on `text`, so `structured` equals `text` unchanged.
pub(crate) fn is_provably_not_lenient_json(text: &str) -> bool {
    let bytes = text.as_bytes();
    let mut start = 0usize;
    let mut end = bytes.len();
    while start < end && is_json_ws_byte(bytes[start]) {
        start += 1;
    }
    while end > start && is_json_ws_byte(bytes[end - 1]) {
        end -= 1;
    }
    if start == end {
        return true;
    }
    let slice = &bytes[start..end];
    let first = slice[0];
    let last = slice[slice.len() - 1];
    match first {
        b'{' => last != b'}',
        b'[' => last != b']',
        b'"' => slice.len() < 2 || last != b'"',
        b'}' | b']' | b':' | b',' => true,
        _ => {
            // An unquoted lenient JSON primitive stops at any JSON whitespace or structural char.
            // If any such byte appears before `end`, trailing tokens remain and `parseToJsonElement`
            // is guaranteed to fail with `Expected EOF`.
            slice.iter().any(|&b| {
                is_json_ws_byte(b) || matches!(b, b'{' | b'}' | b'[' | b']' | b':' | b',' | b'"')
            })
        }
    }
}

pub(crate) fn redact_preview_text_u16(
    units: &[u16],
    require_non_lenient_json: bool,
) -> Result<Option<Vec<u8>>, i32> {
    if units.is_empty() {
        return Ok(None);
    }
    let Ok(text) = String::from_utf16(units) else {
        return Err(STATUS_FALLBACK);
    };
    if require_non_lenient_json && !is_provably_not_lenient_json(&text) {
        return Err(STATUS_FALLBACK);
    }
    let url_masked = mask_url_credentials(&text);
    let bearer_masked = mask_bearer(&url_masked);
    let assigned_masked = mask_assignment(&bearer_masked);
    let Some(line) = first_non_blank_trimmed_line(&assigned_masked) else {
        return Ok(None);
    };
    if line == "{}" {
        return Ok(None);
    }
    let out = encode_utf16le_bytes(line, Some(MAX_PREVIEW_UNITS_OUT));
    if out.is_empty() {
        Ok(None)
    } else {
        Ok(Some(out))
    }
}

// ─── 3. Voice Dictation PCM, WAV header, and ASR JSON text extraction ────────

pub(crate) fn process_pcm_chunk(samples: &[i16], out_le: &mut [u8]) -> Result<(f64, f32), i32> {
    if samples.is_empty() || samples.len() > MAX_PCM_SAMPLES {
        return Err(STATUS_REQUEST_ERROR);
    }
    if out_le.len() < samples.len().saturating_mul(2) {
        return Err(STATUS_REQUEST_ERROR);
    }
    // `samples.len() <= 1_048_576`, so max sum of squares is 1_048_576 * 32768^2 = 2^50 < 2^53.
    // Exact integer accumulation converted to f64 is bit-identical to IEEE-754 f64 summation.
    let mut sum_sq: u64 = 0;
    for (dst, &sample) in out_le.chunks_exact_mut(2).zip(samples.iter()) {
        let v = i64::from(sample);
        sum_sq += (v * v) as u64;
        let le = sample.to_le_bytes();
        dst[0] = le[0];
        dst[1] = le[1];
    }
    let rms = ((sum_sq as f64) / (samples.len() as f64)).sqrt();
    let raw_level = ((rms / f64::from(i16::MAX)) * LEVEL_SCALE) as f32;
    let level = if raw_level.is_nan() {
        0.0
    } else {
        raw_level.clamp(0.0, 1.0)
    };
    Ok((rms, level))
}

pub(crate) fn build_wav_header(
    sample_rate: u32,
    channels: u16,
    bits_per_sample: u16,
    data_bytes: u32,
) -> Result<[u8; 44], i32> {
    if sample_rate == 0 || channels == 0 || bits_per_sample == 0 || bits_per_sample % 8 != 0 {
        return Err(STATUS_REQUEST_ERROR);
    }
    let bytes_per_sample = u32::from(bits_per_sample / 8);
    let block_align_u32 = u32::from(channels)
        .checked_mul(bytes_per_sample)
        .ok_or(STATUS_REQUEST_ERROR)?;
    let block_align = u16::try_from(block_align_u32).map_err(|_| STATUS_REQUEST_ERROR)?;
    let byte_rate = sample_rate
        .checked_mul(block_align_u32)
        .ok_or(STATUS_REQUEST_ERROR)?;
    let riff_size = data_bytes.wrapping_add(36);

    let mut header = [0u8; 44];
    header[0..4].copy_from_slice(b"RIFF");
    header[4..8].copy_from_slice(&riff_size.to_le_bytes());
    header[8..12].copy_from_slice(b"WAVE");
    header[12..16].copy_from_slice(b"fmt ");
    header[16..20].copy_from_slice(&16u32.to_le_bytes());
    header[20..22].copy_from_slice(&1u16.to_le_bytes());
    header[22..24].copy_from_slice(&channels.to_le_bytes());
    header[24..28].copy_from_slice(&sample_rate.to_le_bytes());
    header[28..32].copy_from_slice(&byte_rate.to_le_bytes());
    header[32..34].copy_from_slice(&block_align.to_le_bytes());
    header[34..36].copy_from_slice(&bits_per_sample.to_le_bytes());
    header[36..40].copy_from_slice(b"data");
    header[40..44].copy_from_slice(&data_bytes.to_le_bytes());
    Ok(header)
}

struct DictationTextSeed<'a>(&'a mut ParseFlags);

impl<'de> DeserializeSeed<'de> for DictationTextSeed<'_> {
    type Value = Option<Cow<'de, str>>;

    fn deserialize<D: de::Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for DictationTextSeed<'_> {
    type Value = Option<Cow<'de, str>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("transcription response object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut text: Option<Cow<'de, str>> = None;
        let mut saw_text = false;
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            if key.as_ref() == "text" {
                if saw_text {
                    return Err(self.0.request_fallback("duplicate text key"));
                }
                saw_text = true;
                // Only decode string values natively; null/number/bool/object/array defer to
                // Kotlin so `JsonNull.content == "null"` and exact exception types match.
                let val: &'de RawValue = map.next_value()?;
                if !val.get().starts_with('"') {
                    return Err(self.0.request_fallback("non-string text value"));
                }
                let decoded = serde_json::from_str::<Cow<'de, str>>(val.get())
                    .map_err(|_| self.0.request_fallback("string decode failed"))?;
                text = Some(decoded);
            } else {
                let _: IgnoredAny = map.next_value()?;
            }
        }
        Ok(text)
    }
}

pub(crate) fn extract_dictation_text_u16(units: &[u16]) -> Result<Option<Vec<u8>>, i32> {
    let Ok(raw) = String::from_utf16(units) else {
        return Err(STATUS_FALLBACK);
    };
    if contains_surrogate_escape(raw.as_bytes()) {
        return Err(STATUS_FALLBACK);
    }
    let mut flags = ParseFlags::default();
    let mut de = serde_json::Deserializer::from_str(&raw);
    let parsed = match DictationTextSeed(&mut flags).deserialize(&mut de) {
        Ok(value) => {
            if de.end().is_err() {
                return Err(STATUS_FALLBACK);
            }
            value
        }
        Err(_) => {
            // Defer invalid JSON / non-object / non-string `"text"` to Kotlin so the exact
            // exception message is preserved inside `runCatching`.
            return Err(STATUS_FALLBACK);
        }
    };
    let Some(text) = parsed else {
        return Ok(None);
    };
    let trimmed = text.trim_matches(java_whitespace);
    if trimmed.is_empty() {
        return Ok(None);
    }
    Ok(Some(encode_utf16le_bytes(trimmed, None)))
}

// ─── 4. Base64 NO_WRAP encoder (UiTools & VirtualScreenTools screenshots) ────

/// Encodes `input` as RFC 4648 standard Base64 without line wraps, plus a trailing NUL byte
/// so JNI can hand the buffer straight to `NewStringUTF` with zero extra copies.
pub(crate) fn encode_base64_no_wrap_cstr(input: &[u8]) -> Result<Vec<u8>, i32> {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    if input.len() > MAX_BASE64_INPUT_BYTES {
        return Err(STATUS_FALLBACK);
    }
    let out_len = input
        .len()
        .checked_add(2)
        .map(|n| (n / 3).saturating_mul(4))
        .ok_or(STATUS_FALLBACK)?;
    let total = out_len.checked_add(1).ok_or(STATUS_FALLBACK)?;
    if total > MAX_OUTPUT_BYTES {
        return Err(STATUS_FALLBACK);
    }
    let mut out = Vec::with_capacity(total);
    let mut chunks = input.chunks_exact(3);
    for chunk in &mut chunks {
        let n = (u32::from(chunk[0]) << 16) | (u32::from(chunk[1]) << 8) | u32::from(chunk[2]);
        out.push(TABLE[((n >> 18) & 0x3F) as usize]);
        out.push(TABLE[((n >> 12) & 0x3F) as usize]);
        out.push(TABLE[((n >> 6) & 0x3F) as usize]);
        out.push(TABLE[(n & 0x3F) as usize]);
    }
    let rem = chunks.remainder();
    match rem.len() {
        1 => {
            let n = u32::from(rem[0]) << 16;
            out.push(TABLE[((n >> 18) & 0x3F) as usize]);
            out.push(TABLE[((n >> 12) & 0x3F) as usize]);
            out.push(b'=');
            out.push(b'=');
        }
        2 => {
            let n = (u32::from(rem[0]) << 16) | (u32::from(rem[1]) << 8);
            out.push(TABLE[((n >> 18) & 0x3F) as usize]);
            out.push(TABLE[((n >> 12) & 0x3F) as usize]);
            out.push(TABLE[((n >> 6) & 0x3F) as usize]);
            out.push(b'=');
        }
        _ => {}
    }
    out.push(0);
    Ok(out)
}

// ─── 5. VirtualScreenTools status JSON encoder ───────────────────────────────

fn push_bool_utf16le(out: &mut Vec<u8>, value: bool) {
    push_ascii_as_utf16le(out, if value { b"true" } else { b"false" });
}

fn push_i32_utf16le(out: &mut Vec<u8>, value: i32) {
    let mut buf = [0u8; 16];
    let mut n: i64 = i64::from(value);
    let negative = n < 0;
    if negative {
        n = -n;
    }
    let mut pos = buf.len();
    if n == 0 {
        pos -= 1;
        buf[pos] = b'0';
    } else {
        while n > 0 {
            pos -= 1;
            buf[pos] = b'0' + (n % 10) as u8;
            n /= 10;
        }
    }
    if negative {
        pos -= 1;
        buf[pos] = b'-';
    }
    push_ascii_as_utf16le(out, &buf[pos..]);
}

#[allow(clippy::too_many_arguments)]
pub(crate) fn encode_virtual_screen_status_u16(
    running: bool,
    display_id: i32,
    width: i32,
    height: i32,
    preview_visible: bool,
    has_frame: bool,
    root_available: bool,
    warning: Option<&[u16]>,
) -> Vec<u8> {
    let extra = warning.map_or(0, |w| w.len().saturating_mul(2) + 32);
    let mut out = Vec::with_capacity(280 + extra);
    push_ascii_as_utf16le(&mut out, br#"{"running":"#);
    push_bool_utf16le(&mut out, running);
    push_ascii_as_utf16le(&mut out, br#","display_id":"#);
    push_i32_utf16le(&mut out, display_id);
    push_ascii_as_utf16le(&mut out, br#","width":"#);
    push_i32_utf16le(&mut out, width);
    push_ascii_as_utf16le(&mut out, br#","height":"#);
    push_i32_utf16le(&mut out, height);
    push_ascii_as_utf16le(&mut out, br#","preview_visible":"#);
    push_bool_utf16le(&mut out, preview_visible);
    push_ascii_as_utf16le(&mut out, br#","has_frame":"#);
    push_bool_utf16le(&mut out, has_frame);
    push_ascii_as_utf16le(&mut out, br#","root_available":"#);
    push_bool_utf16le(&mut out, root_available);
    if let Some(warn_units) = warning {
        push_ascii_as_utf16le(&mut out, br#","warning":"#);
        push_kotlin_json_string_u16_as_utf16le(&mut out, warn_units);
    }
    push_ascii_as_utf16le(&mut out, b"}");
    out
}

// ─── C ABI exports ───────────────────────────────────────────────────────────

/// # Safety
/// Non-empty `input` must point to `len` readable UTF-16 units; `out_action`, `out_id`, and
/// `output` must be valid writable pointers.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_mcp_classify_rpc_line(
    input: *const u16,
    len: usize,
    out_action: *mut i32,
    out_id: *mut i64,
    output: *mut SearchBuffer,
) -> i32 {
    if !init_output(output) || out_action.is_null() || out_id.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    // SAFETY: validated non-null writable pointers above.
    unsafe {
        out_action.write(RPC_ACTION_IGNORE);
        out_id.write(0);
    }
    if len > MAX_RPC_LINE_UNITS {
        return STATUS_FALLBACK;
    }
    if len > 0 && input.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let units = if len == 0 {
            &[]
        } else {
            // SAFETY: caller guarantees `len` readable UTF-16 units.
            unsafe { slice::from_raw_parts(input, len) }
        };
        match classify_rpc_line_u16(units)? {
            RpcLineOutcome::Ignore => {
                unsafe { out_action.write(RPC_ACTION_IGNORE) };
            }
            RpcLineOutcome::BrokenJson => {
                unsafe { out_action.write(RPC_ACTION_BROKEN_JSON) };
            }
            RpcLineOutcome::ServerRequest(reply_bytes) => {
                write_output_bytes(output, reply_bytes)?;
                unsafe { out_action.write(RPC_ACTION_SERVER_REQUEST) };
            }
            RpcLineOutcome::Response(id) => {
                unsafe {
                    out_id.write(id);
                    out_action.write(RPC_ACTION_RESPONSE);
                }
            }
        }
        Ok::<(), i32>(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

/// # Safety
/// Non-empty `input` must point to `len` readable UTF-16 units; `out_action` must be writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_mcp_match_http_response(
    input: *const u16,
    len: usize,
    expected_id: i64,
    out_action: *mut i32,
) -> i32 {
    if out_action.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    // SAFETY: validated non-null writable pointer.
    unsafe { out_action.write(HTTP_ACTION_SKIP) };
    if len > MAX_RPC_LINE_UNITS {
        return STATUS_FALLBACK;
    }
    if len > 0 && input.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let units = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(input, len) }
        };
        let action = match_http_sse_event_u16(units, expected_id)?;
        unsafe { out_action.write(action) };
        Ok::<(), i32>(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

/// # Safety
/// Non-empty `input` must point to `len` readable UTF-16 units; `output` must be writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_tool_preview_redact_text(
    input: *const u16,
    len: usize,
    require_non_lenient_json: bool,
    output: *mut SearchBuffer,
) -> i32 {
    if !init_output(output) {
        return STATUS_REQUEST_ERROR;
    }
    if len > MAX_PREVIEW_UNITS_IN {
        return STATUS_FALLBACK;
    }
    if len > 0 && input.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    if len == 0 {
        return STATUS_EMPTY;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let units = unsafe { slice::from_raw_parts(input, len) };
        match redact_preview_text_u16(units, require_non_lenient_json)? {
            Some(bytes) => {
                write_output_bytes(output, bytes)?;
                Ok(STATUS_OK)
            }
            None => Ok(STATUS_EMPTY),
        }
    })) {
        Ok(Ok(code)) => code,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

/// # Safety
/// `samples` must point to `count` readable `i16` values; `out_le` must point to `count * 2`
/// writable bytes; `out_rms` and `out_level` must be writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_dictation_process_pcm_chunk(
    samples: *const i16,
    count: usize,
    out_le: *mut u8,
    out_rms: *mut f64,
    out_level: *mut f32,
) -> i32 {
    if samples.is_null()
        || out_le.is_null()
        || out_rms.is_null()
        || out_level.is_null()
        || count == 0
        || count > MAX_PCM_SAMPLES
    {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let sample_slice = unsafe { slice::from_raw_parts(samples, count) };
        let byte_slice = unsafe { slice::from_raw_parts_mut(out_le, count * 2) };
        let (rms, level) = process_pcm_chunk(sample_slice, byte_slice)?;
        unsafe {
            out_rms.write(rms);
            out_level.write(level);
        }
        Ok::<(), i32>(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

/// # Safety
/// `out_header` must point to 44 writable bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_dictation_wav_header(
    sample_rate: u32,
    channels: u16,
    bits_per_sample: u16,
    data_bytes: u32,
    out_header: *mut u8,
) -> i32 {
    if out_header.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let header = build_wav_header(sample_rate, channels, bits_per_sample, data_bytes)?;
        unsafe {
            ptr::copy_nonoverlapping(header.as_ptr(), out_header, 44);
        }
        Ok::<(), i32>(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

/// # Safety
/// Non-empty `input` must point to `len` readable UTF-16 units; `output` must be writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_dictation_extract_text(
    input: *const u16,
    len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if !init_output(output) {
        return STATUS_REQUEST_ERROR;
    }
    if len > MAX_DICTATION_JSON_UNITS {
        return STATUS_FALLBACK;
    }
    if len > 0 && input.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let units = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(input, len) }
        };
        match extract_dictation_text_u16(units)? {
            Some(bytes) => {
                write_output_bytes(output, bytes)?;
                Ok(STATUS_OK)
            }
            None => Ok(STATUS_EMPTY),
        }
    })) {
        Ok(Ok(code)) => code,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

/// # Safety
/// Non-empty `input` must point to `len` readable bytes; `output` must be writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_base64_encode_no_wrap(
    input: *const u8,
    len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if !init_output(output) {
        return STATUS_REQUEST_ERROR;
    }
    if len > MAX_BASE64_INPUT_BYTES {
        return STATUS_FALLBACK;
    }
    if len > 0 && input.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let bytes = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(input, len) }
        };
        let encoded = encode_base64_no_wrap_cstr(bytes)?;
        write_output_bytes(output, encoded)
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

/// # Safety
/// When `has_warning` is true and `warning_len > 0`, `warning` must point to `warning_len`
/// readable UTF-16 units; `output` must be writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_virtual_screen_status_json(
    running: bool,
    display_id: i32,
    width: i32,
    height: i32,
    preview_visible: bool,
    has_frame: bool,
    root_available: bool,
    has_warning: bool,
    warning: *const u16,
    warning_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if !init_output(output) {
        return STATUS_REQUEST_ERROR;
    }
    if has_warning && warning_len > MAX_WARNING_UNITS {
        return STATUS_FALLBACK;
    }
    if has_warning && warning_len > 0 && warning.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let warn_slice = if has_warning {
            if warning_len == 0 {
                Some(&[][..])
            } else {
                Some(unsafe { slice::from_raw_parts(warning, warning_len) })
            }
        } else {
            None
        };
        let encoded = encode_virtual_screen_status_u16(
            running,
            display_id,
            width,
            height,
            preview_visible,
            has_frame,
            root_available,
            warn_slice,
        );
        write_output_bytes(output, encoded)
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn u16s(s: &str) -> Vec<u16> {
        s.encode_utf16().collect()
    }

    fn decode_utf16le(bytes: &[u8]) -> String {
        assert_eq!(bytes.len() % 2, 0);
        let units: Vec<u16> = bytes
            .chunks_exact(2)
            .map(|c| u16::from_le_bytes([c[0], c[1]]))
            .collect();
        String::from_utf16(&units).unwrap()
    }

    #[test]
    fn rpc_line_classifier_handles_startup_broken_requests_notifications_and_responses() {
        assert_eq!(classify_rpc_line_u16(&u16s("")), Ok(RpcLineOutcome::Ignore));
        assert_eq!(
            classify_rpc_line_u16(&u16s("  \t\u{3000}\u{00a0}  ")),
            Ok(RpcLineOutcome::Ignore)
        );
        assert_eq!(
            classify_rpc_line_u16(&u16s("Server listening on stdio...")),
            Ok(RpcLineOutcome::Ignore)
        );
        assert_eq!(
            classify_rpc_line_u16(&u16s("[1, 2, 3]")),
            Ok(RpcLineOutcome::Ignore)
        );
        assert_eq!(
            classify_rpc_line_u16(&u16s("42")),
            Ok(RpcLineOutcome::Ignore)
        );

        // Broken JSON starting with '{' (including after Unicode whitespace).
        assert_eq!(
            classify_rpc_line_u16(&u16s("  {broken")),
            Ok(RpcLineOutcome::BrokenJson)
        );
        assert_eq!(
            classify_rpc_line_u16(&u16s("\u{3000}{\"id\":1}")),
            Ok(RpcLineOutcome::BrokenJson)
        );
        assert_eq!(
            classify_rpc_line_u16(&u16s("{\"id\":1} trailing")),
            Ok(RpcLineOutcome::BrokenJson)
        );

        // Notification (method without id) -> Ignore.
        assert_eq!(
            classify_rpc_line_u16(&u16s(
                r#"{"jsonrpc":"2.0","method":"notifications/progress","params":{"p":1}}"#
            )),
            Ok(RpcLineOutcome::Ignore)
        );

        // Server-initiated request -> exact -32601 reply bytes.
        let req_int = r#"{"jsonrpc":"2.0","id":42,"method":"sampling/createMessage","params":{}}"#;
        let Ok(RpcLineOutcome::ServerRequest(reply_int)) = classify_rpc_line_u16(&u16s(req_int))
        else {
            panic!("expected ServerRequest");
        };
        assert_eq!(
            decode_utf16le(&reply_int),
            r#"{"jsonrpc":"2.0","id":42,"error":{"code":-32601,"message":"Client method not supported"}}"#
        );

        let req_str = r#"{"jsonrpc":"2.0","id":"req-\"1\"","method":"ping"}"#;
        let Ok(RpcLineOutcome::ServerRequest(reply_str)) = classify_rpc_line_u16(&u16s(req_str))
        else {
            panic!("expected ServerRequest for string id");
        };
        assert_eq!(
            decode_utf16le(&reply_str),
            r#"{"jsonrpc":"2.0","id":"req-\"1\"","error":{"code":-32601,"message":"Client method not supported"}}"#
        );

        let req_null_method = r#"{"jsonrpc":"2.0","id":null,"method":null}"#;
        let Ok(RpcLineOutcome::ServerRequest(reply_null)) =
            classify_rpc_line_u16(&u16s(req_null_method))
        else {
            panic!("expected ServerRequest when both method and id keys are present even if null");
        };
        assert_eq!(
            decode_utf16le(&reply_null),
            r#"{"jsonrpc":"2.0","id":null,"error":{"code":-32601,"message":"Client method not supported"}}"#
        );

        // Standard response -> Response(id), including huge nested numbers via arbitrary_precision.
        assert_eq!(
            classify_rpc_line_u16(&u16s(
                r#"{"jsonrpc":"2.0","id":7,"result":{"big":1e99999,"nested":{"method":"x","id":99}}}"#
            )),
            Ok(RpcLineOutcome::Response(7))
        );
        assert_eq!(
            classify_rpc_line_u16(&u16s(r#"{"jsonrpc":"2.0","id":-9,"error":{"code":-1}}"#)),
            Ok(RpcLineOutcome::Response(-9))
        );
        // Non-numeric string id, null id, object id, float id, or i64-overflow id -> Ignore.
        assert_eq!(
            classify_rpc_line_u16(&u16s(r#"{"jsonrpc":"2.0","id":"abc","result":{}}"#)),
            Ok(RpcLineOutcome::Ignore)
        );
        assert_eq!(
            classify_rpc_line_u16(&u16s(r#"{"jsonrpc":"2.0","id":null,"result":{}}"#)),
            Ok(RpcLineOutcome::Ignore)
        );
        assert_eq!(
            classify_rpc_line_u16(&u16s(r#"{"jsonrpc":"2.0","id":{"a":1},"result":{}}"#)),
            Ok(RpcLineOutcome::Ignore)
        );
        assert_eq!(
            classify_rpc_line_u16(&u16s(r#"{"jsonrpc":"2.0","id":1.5,"result":{}}"#)),
            Ok(RpcLineOutcome::Ignore)
        );
        assert_eq!(
            classify_rpc_line_u16(&u16s(
                r#"{"jsonrpc":"2.0","id":99999999999999999999999,"result":{}}"#
            )),
            Ok(RpcLineOutcome::Ignore)
        );
    }

    #[test]
    fn rpc_line_classifier_falls_back_on_edge_cases() {
        // Quoted numeric id -> fallback.
        assert_eq!(
            classify_rpc_line_u16(&u16s(r#"{"jsonrpc":"2.0","id":"7","result":{}}"#)),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            classify_rpc_line_u16(&u16s(r#"{"jsonrpc":"2.0","id":"+7","result":{}}"#)),
            Err(STATUS_FALLBACK)
        );
        // -0 id -> fallback.
        assert_eq!(
            classify_rpc_line_u16(&u16s(r#"{"jsonrpc":"2.0","id":-0,"result":{}}"#)),
            Err(STATUS_FALLBACK)
        );
        // Duplicate top-level key -> fallback.
        assert_eq!(
            classify_rpc_line_u16(&u16s(r#"{"jsonrpc":"2.0","id":1,"id":2,"result":{}}"#)),
            Err(STATUS_FALLBACK)
        );
        // Surrogate escape -> fallback.
        assert_eq!(
            classify_rpc_line_u16(&u16s(r#"{"jsonrpc":"2.0","id":1,"result":"\uD83D\uDE00"}"#)),
            Err(STATUS_FALLBACK)
        );
        // Unpaired UTF-16 surrogate -> fallback.
        let mut bad_u16 = u16s(r#"{"id":1,"x":""#);
        bad_u16.push(0xD800);
        bad_u16.extend(u16s(r#""}"#));
        assert_eq!(classify_rpc_line_u16(&bad_u16), Err(STATUS_FALLBACK));
        // Deep nesting (200 levels): either parsed iteratively with exact parity or falls back,
        // never misclassified as BrokenJson; and `is_serde_fallback_error` catches recursion limits.
        let deep = format!(
            "{{\"id\":1,\"a\":{}{}}}",
            "[".repeat(200),
            "]".repeat(200)
        );
        assert!(matches!(
            classify_rpc_line_u16(&u16s(&deep)),
            Ok(RpcLineOutcome::Response(1)) | Err(STATUS_FALLBACK)
        ));
        let rec_err = serde_json::from_str::<serde_json::Value>(&deep).unwrap_err();
        assert!(is_serde_fallback_error(&rec_err));
        // Server request with object id -> fallback.
        assert_eq!(
            classify_rpc_line_u16(&u16s(r#"{"id":{"k":1},"method":"ping"}"#)),
            Err(STATUS_FALLBACK)
        );
    }

    #[test]
    fn http_sse_matcher_skips_notifications_wrong_ids_and_matches_target() {
        assert_eq!(
            match_http_sse_event_u16(&u16s("[DONE]"), 7),
            Ok(HTTP_ACTION_SKIP)
        );
        assert_eq!(
            match_http_sse_event_u16(
                &u16s(r#"{"jsonrpc":"2.0","method":"notifications/progress"}"#),
                7
            ),
            Ok(HTTP_ACTION_SKIP)
        );
        assert_eq!(
            match_http_sse_event_u16(&u16s(r#"{"jsonrpc":"2.0","id":8,"result":{}}"#), 7),
            Ok(HTTP_ACTION_SKIP)
        );
        assert_eq!(
            match_http_sse_event_u16(
                &u16s(r#"{"jsonrpc":"2.0","id":7,"method":"ping","result":{}}"#),
                7
            ),
            Ok(HTTP_ACTION_SKIP)
        );
        assert_eq!(
            match_http_sse_event_u16(&u16s(r#"{"jsonrpc":"2.0","id":7}"#), 7),
            Ok(HTTP_ACTION_SKIP)
        );
        assert_eq!(
            match_http_sse_event_u16(
                &u16s("{\"jsonrpc\":\"2.0\",\"id\":7,\n \"result\":{\"tools\":[]}}"),
                7
            ),
            Ok(HTTP_ACTION_MATCH)
        );
        assert_eq!(
            match_http_sse_event_u16(
                &u16s(r#"{"jsonrpc":"2.0","id":7,"error":{"code":-32000}}"#),
                7
            ),
            Ok(HTTP_ACTION_MATCH)
        );
        assert_eq!(
            match_http_sse_event_u16(&u16s("[1,2,3]"), 7),
            Ok(HTTP_ACTION_INVALID_JSON)
        );
        assert_eq!(
            match_http_sse_event_u16(&u16s("{bad"), 7),
            Ok(HTTP_ACTION_INVALID_JSON)
        );
        assert_eq!(
            match_http_sse_event_u16(&u16s(r#"{"jsonrpc":"2.0","id":"7","result":{}}"#), 7),
            Err(STATUS_FALLBACK)
        );
    }

    #[test]
    fn tool_preview_plain_and_fallback_redaction_matches_kotlin() {
        let shell = "curl -H 'Authorization: Bearer abc123' 'https://alice:user-password@example.test/?token=token-value&x=1' API_KEY=secret-value";
        assert!(is_provably_not_lenient_json(shell));
        let out = decode_utf16le(&redact_preview_text_u16(&u16s(shell), true).unwrap().unwrap());
        for s in ["abc123", "token-value", "secret-value", "alice", "user-password"] {
            assert!(!out.contains(s), "leaked {s} in {out}");
        }
        assert!(out.contains("example.test"));
        assert!(out.contains("Bearer •••"));
        assert!(out.contains("https://•••@example.test"));
        assert!(out.contains("API_KEY=•••"));

        // Partial streaming JSON object -> handled natively without exception.
        let streaming = r#"{"command":"curl -H 'Authorization: Bearer stream-secret"#;
        assert!(is_provably_not_lenient_json(streaming));
        let s_out =
            decode_utf16le(&redact_preview_text_u16(&u16s(streaming), true).unwrap().unwrap());
        assert!(!s_out.contains("stream-secret"));
        assert!(s_out.contains("Bearer •••"));

        // Single unquoted token or complete lenient object -> fallback when `require_non_lenient_json`.
        assert!(!is_provably_not_lenient_json("hello"));
        assert!(!is_provably_not_lenient_json("{api_key: secret}"));
        assert_eq!(
            redact_preview_text_u16(&u16s("hello"), true),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            decode_utf16le(&redact_preview_text_u16(&u16s("\n\u{3000}  ok \r\n"), false).unwrap().unwrap()),
            "ok"
        );
        assert_eq!(redact_preview_text_u16(&u16s("  {}  "), false), Ok(None));
    }

    #[test]
    fn dictation_pcm_wav_and_json_text_extraction_match_kotlin() {
        let samples: [i16; 4] = [0, 16384, -16384, 32767];
        let mut le = [0u8; 8];
        let (rms, level) = process_pcm_chunk(&samples, &mut le).unwrap();
        assert_eq!(le, [0x00, 0x00, 0x00, 0x40, 0x00, 0xC0, 0xFF, 0x7F]);
        let expected_sum: f64 = samples.iter().map(|&s| f64::from(s) * f64::from(s)).sum();
        let expected_rms = (expected_sum / 4.0).sqrt();
        let expected_level = ((expected_rms / f64::from(i16::MAX)) * 5.0) as f32;
        assert_eq!(rms, expected_rms);
        assert_eq!(level, expected_level.clamp(0.0, 1.0));

        let hdr = build_wav_header(16_000, 1, 16, 3200).unwrap();
        assert_eq!(&hdr[0..4], b"RIFF");
        assert_eq!(u32::from_le_bytes(hdr[4..8].try_into().unwrap()), 3236);
        assert_eq!(&hdr[8..12], b"WAVE");
        assert_eq!(&hdr[12..16], b"fmt ");
        assert_eq!(u32::from_le_bytes(hdr[16..20].try_into().unwrap()), 16);
        assert_eq!(u16::from_le_bytes(hdr[20..22].try_into().unwrap()), 1);
        assert_eq!(u16::from_le_bytes(hdr[22..24].try_into().unwrap()), 1);
        assert_eq!(u32::from_le_bytes(hdr[24..28].try_into().unwrap()), 16_000);
        assert_eq!(u32::from_le_bytes(hdr[28..32].try_into().unwrap()), 32_000);
        assert_eq!(u16::from_le_bytes(hdr[32..34].try_into().unwrap()), 2);
        assert_eq!(u16::from_le_bytes(hdr[34..36].try_into().unwrap()), 16);
        assert_eq!(&hdr[36..40], b"data");
        assert_eq!(u32::from_le_bytes(hdr[40..44].try_into().unwrap()), 3200);

        let verbose = r#"{"task":"transcribe","segments":[{"id":0,"tokens":[1,2,3]}],"text":"  你好，世界 \u3000"}"#;
        let extracted = decode_utf16le(&extract_dictation_text_u16(&u16s(verbose)).unwrap().unwrap());
        assert_eq!(extracted, "你好，世界");
        assert_eq!(
            extract_dictation_text_u16(&u16s(r#"{"text":"   "}"#)),
            Ok(None)
        );
        assert_eq!(
            extract_dictation_text_u16(&u16s(r#"{"segments":[]}"#)),
            Ok(None)
        );
        // Non-string `"text"` (e.g. null -> JsonNull.content == "null") falls back to Kotlin.
        assert_eq!(
            extract_dictation_text_u16(&u16s(r#"{"text":null}"#)),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            extract_dictation_text_u16(&u16s(r#"{"text":123}"#)),
            Err(STATUS_FALLBACK)
        );
        assert_eq!(
            extract_dictation_text_u16(&u16s("not json")),
            Err(STATUS_FALLBACK)
        );
    }

    #[test]
    fn base64_no_wrap_and_virtual_screen_status_json_match_spec() {
        let enc = |b: &[u8]| {
            let v = encode_base64_no_wrap_cstr(b).unwrap();
            assert_eq!(v.last(), Some(&0));
            String::from_utf8(v[..v.len() - 1].to_vec()).unwrap()
        };
        assert_eq!(enc(b""), "");
        assert_eq!(enc(b"f"), "Zg==");
        assert_eq!(enc(b"fo"), "Zm8=");
        assert_eq!(enc(b"foo"), "Zm9v");
        assert_eq!(enc(b"foob"), "Zm9vYg==");
        assert_eq!(enc(b"fooba"), "Zm9vYmE=");
        assert_eq!(enc(b"foobar"), "Zm9vYmFy");
        assert_eq!(enc(&[0, 1, 2, 253, 254, 255]), "AAEC/f7/");

        let no_warn = decode_utf16le(&encode_virtual_screen_status_u16(
            true, 3, 1080, 1920, false, true, false, None,
        ));
        assert_eq!(
            no_warn,
            r#"{"running":true,"display_id":3,"width":1080,"height":1920,"preview_visible":false,"has_frame":true,"root_available":false}"#
        );

        let warn = u16s("虚拟屏\"警告\"\n第二行\u{0007}");
        let with_warn = decode_utf16le(&encode_virtual_screen_status_u16(
            false,
            -1,
            0,
            0,
            false,
            false,
            true,
            Some(&warn),
        ));
        assert_eq!(
            with_warn,
            r#"{"running":false,"display_id":-1,"width":0,"height":0,"preview_visible":false,"has_frame":false,"root_available":true,"warning":"虚拟屏\"警告\"\n第二行\u0007"}"#
        );
    }

    #[test]
    fn ffi_entry_points_handle_nulls_and_roundtrip_cleanly() {
        let line = u16s(r#"{"jsonrpc":"2.0","id":9,"method":"ping"}"#);
        let mut action = -1i32;
        let mut id = -1i64;
        let mut out = SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        };
        let status = unsafe {
            sx_mcp_classify_rpc_line(line.as_ptr(), line.len(), &mut action, &mut id, &mut out)
        };
        assert_eq!(status, STATUS_OK);
        assert_eq!(action, RPC_ACTION_SERVER_REQUEST);
        assert!(!out.data.is_null());
        let bytes = unsafe { slice::from_raw_parts(out.data, out.len) };
        assert_eq!(
            decode_utf16le(bytes),
            r#"{"jsonrpc":"2.0","id":9,"error":{"code":-32601,"message":"Client method not supported"}}"#
        );
        unsafe { crate::sx_search_free(out.data, out.len) };

        // Base64 FFI roundtrip.
        let payload = b"hello world!";
        let mut b64_out = SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        };
        assert_eq!(
            unsafe { sx_base64_encode_no_wrap(payload.as_ptr(), payload.len(), &mut b64_out) },
            STATUS_OK
        );
        let b64_bytes = unsafe { slice::from_raw_parts(b64_out.data, b64_out.len) };
        assert_eq!(b64_bytes, b"aGVsbG8gd29ybGQh\0");
        unsafe { crate::sx_search_free(b64_out.data, b64_out.len) };

        // Null pointer guards never panic.
        assert_eq!(
            unsafe { sx_mcp_classify_rpc_line(ptr::null(), 1, &mut action, &mut id, &mut out) },
            STATUS_REQUEST_ERROR
        );
        assert_eq!(
            unsafe { sx_dictation_wav_header(16000, 1, 16, 0, ptr::null_mut()) },
            STATUS_REQUEST_ERROR
        );
    }
}
