//! Safe Rust CPU, regex-free matcher, and zero-DOM JSON hot paths for Track 4:
//! 1. `sx_estimate_tokens_u16`: UTF-16 CJK/ASCII/whitespace token estimator (`TokenEstimates.kt`)
//! 2. `sx_browser_page_result_u16`: zero-DOM WebView JSON string unpack + compact JSON encode (`BrowserOpenRequests.kt`)
//! 3. `sx_plugin_decode_manifest_u16`: zero-DOM `PluginSpec` manifest JSON decoder (`ManifestValidator.kt`)
//! 4. `sx_plugin_match_simple_hook_regex_u16`: linear-time zero-backtracking simple hook regex matcher (`PluginRuntime.kt`)
//!
//! Strict parity policy:
//! - Zero `unwrap()`/`expect()`/`panic!()` outside `#[cfg(test)]`; every `extern "C"` wraps in `catch_unwind`.
//! - Any parse error, trailing tokens, recursion > 128, duplicate key, quoted numeric/bool,
//!   out-of-range int, missing required field, surrogate escape (`\uD800`..`\uDFFF`), lone UTF-16
//!   surrogate, surrogate-pair truncation split, or unsupported regex construct returns
//!   `STATUS_FALLBACK` (4) so Kotlin handles it authoritatively.

use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer};
use memchr::memchr_iter;
use serde::de::{self, DeserializeSeed, IgnoredAny, MapAccess, SeqAccess, Visitor};
use std::borrow::Cow;
use std::collections::HashSet;
use std::fmt;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use std::slice;

pub const STATUS_FALLBACK: i32 = 4;
pub const STATUS_NOT_STRING: i32 = 5;

const MAGIC_PLUGIN_MANIFEST: u32 = 0x314D_5053; // "SPM1"

const MAX_TOKEN_UNITS: usize = 8 * 1024 * 1024;
const MAX_BROWSER_ADDR_UNITS: usize = 64 * 1024;
const MAX_BROWSER_TITLE_UNITS: usize = 64 * 1024;
const MAX_BROWSER_RESP_UNITS: usize = 1024 * 1024;
const BROWSER_TITLE_LIMIT_UNITS: usize = 512;
const BROWSER_TEXT_LIMIT_UNITS: usize = 12_000;
const MAX_MANIFEST_UNITS: usize = 4 * 1024 * 1024;
const MAX_WIRE_BYTES: usize = 16 * 1024 * 1024;
const MAX_JSON_DEPTH: usize = 128;
const MAX_JSON_NODES: usize = 131_072;
const MAX_COLLECTION_ITEMS: usize = 16_384;
const MAX_HOOK_PATTERN_UNITS: usize = 1024;
const MAX_HOOK_ARGS_UNITS: usize = 1_048_576;
const MAX_HOOK_BRANCHES: usize = 32;
const MAX_HOOK_ATOMS_PER_BRANCH: usize = 64;

const NUMBER_TOKEN_KEY: &str = "$serde_json::private::Number";

// ─── Shared FFI / Wire Helpers ──────────────────────────────────────────────

#[inline]
fn init_output(output: *mut SearchBuffer) -> bool {
    if output.is_null() {
        return false;
    }
    // SAFETY: Caller passes writable `SearchBuffer` storage per ABI contract.
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        });
    }
    true
}

fn finish_bytes_output(bytes: Vec<u8>, output: *mut SearchBuffer) -> i32 {
    if bytes.len() > MAX_WIRE_BYTES {
        return STATUS_FALLBACK;
    }
    if bytes.is_empty() {
        return STATUS_OK;
    }
    let owned = bytes.into_boxed_slice();
    let len = owned.len();
    let data = Box::into_raw(owned) as *mut u8;
    // SAFETY: `output` was validated non-null and initialized at entry.
    unsafe {
        output.write(SearchBuffer { data, len });
    }
    STATUS_OK
}

#[inline]
fn decode_utf16_strict(units: &[u16]) -> Result<String, i32> {
    if units.is_empty() {
        return Ok(String::new());
    }
    if units.iter().all(|&u| u < 0x80) {
        let mut bytes = Vec::with_capacity(units.len());
        bytes.extend(units.iter().map(|&u| u as u8));
        // SAFETY: Every unit was checked `< 0x80`, so all bytes are valid ASCII UTF-8.
        return Ok(unsafe { String::from_utf8_unchecked(bytes) });
    }
    String::from_utf16(units).map_err(|_| STATUS_FALLBACK)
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

#[inline]
fn push_wire_u8(out: &mut Vec<u8>, v: u8) -> Result<(), i32> {
    if out.len().checked_add(1).is_none_or(|n| n > MAX_WIRE_BYTES) {
        return Err(STATUS_FALLBACK);
    }
    out.push(v);
    Ok(())
}

#[inline]
fn push_wire_u32(out: &mut Vec<u8>, v: u32) -> Result<(), i32> {
    if out.len().checked_add(4).is_none_or(|n| n > MAX_WIRE_BYTES) {
        return Err(STATUS_FALLBACK);
    }
    out.extend_from_slice(&v.to_le_bytes());
    Ok(())
}

#[inline]
fn push_wire_i32(out: &mut Vec<u8>, v: i32) -> Result<(), i32> {
    push_wire_u32(out, v as u32)
}

#[inline]
fn push_wire_i64(out: &mut Vec<u8>, v: i64) -> Result<(), i32> {
    if out.len().checked_add(8).is_none_or(|n| n > MAX_WIRE_BYTES) {
        return Err(STATUS_FALLBACK);
    }
    out.extend_from_slice(&v.to_le_bytes());
    Ok(())
}

fn push_str_u16_wire(out: &mut Vec<u8>, text: &str) -> Result<(), i32> {
    if text.is_ascii() {
        let len_u32 = u32::try_from(text.len()).map_err(|_| STATUS_FALLBACK)?;
        let add = text
            .len()
            .checked_mul(2)
            .and_then(|n| n.checked_add(4))
            .ok_or(STATUS_FALLBACK)?;
        if out.len().checked_add(add).is_none_or(|n| n > MAX_WIRE_BYTES) {
            return Err(STATUS_FALLBACK);
        }
        out.extend_from_slice(&len_u32.to_le_bytes());
        out.reserve(text.len() * 2);
        for &b in text.as_bytes() {
            out.push(b);
            out.push(0);
        }
        return Ok(());
    }
    let len_pos = out.len();
    push_wire_u32(out, 0)?;
    let mut count = 0u32;
    for unit in text.encode_utf16() {
        if out.len().checked_add(2).is_none_or(|n| n > MAX_WIRE_BYTES) {
            return Err(STATUS_FALLBACK);
        }
        out.extend_from_slice(&unit.to_le_bytes());
        count = count.checked_add(1).ok_or(STATUS_FALLBACK)?;
    }
    out[len_pos..len_pos + 4].copy_from_slice(&count.to_le_bytes());
    Ok(())
}

#[inline]
fn push_opt_str_u16_wire(out: &mut Vec<u8>, text: Option<&str>) -> Result<(), i32> {
    match text {
        Some(s) => {
            push_wire_u8(out, 1)?;
            push_str_u16_wire(out, s)
        }
        None => push_wire_u8(out, 0),
    }
}

// ─── 1. UTF-16 Token Estimator (`TokenEstimates.kt`) ────────────────────────

/// 1 for every ASCII code point that is NOT Kotlin/Java whitespace, 0 for whitespace
/// (`0x09..=0x0D` and `0x1C..=0x20`).
const ASCII_NON_WS: [u8; 128] = {
    let mut table = [1u8; 128];
    table[0x09] = 0;
    table[0x0A] = 0;
    table[0x0B] = 0;
    table[0x0C] = 0;
    table[0x0D] = 0;
    table[0x1C] = 0;
    table[0x1D] = 0;
    table[0x1E] = 0;
    table[0x1F] = 0;
    table[0x20] = 0;
    table
};

/// Exact match for Kotlin JVM `Char.isWhitespace()` (`Character.isWhitespace || Character.isSpaceChar`)
/// for non-ASCII BMP UTF-16 units (`unit >= 0x80`).
#[inline]
fn is_kotlin_non_ascii_ws_u16(unit: u16) -> bool {
    matches!(
        unit,
        0x00A0 | 0x1680 | 0x2000..=0x200A | 0x2028 | 0x2029 | 0x202F | 0x205F | 0x3000
    )
}

#[inline]
fn is_cjk_token_unit(unit: u16) -> bool {
    (0x2E80..=0x9FFF).contains(&unit)
        || (0xF900..=0xFAFF).contains(&unit)
        || (0xFF00..=0xFFEF).contains(&unit)
}

/// Exact parity with `TokenEstimates.kt::tokensFor(text)` over raw UTF-16 code units,
/// including unpaired surrogates, supplementary pairs, and Kotlin `Int` wrapping arithmetic.
pub(crate) fn estimate_tokens_u16(units: &[u16]) -> i32 {
    if units.is_empty() {
        return 0;
    }
    let mut cjk = 0i32;
    let mut other = 0i32;

    let mut chunks = units.chunks_exact(8);
    for chunk in &mut chunks {
        let or_all = chunk[0]
            | chunk[1]
            | chunk[2]
            | chunk[3]
            | chunk[4]
            | chunk[5]
            | chunk[6]
            | chunk[7];
        if or_all < 0x80 {
            let acc = ASCII_NON_WS[chunk[0] as usize]
                + ASCII_NON_WS[chunk[1] as usize]
                + ASCII_NON_WS[chunk[2] as usize]
                + ASCII_NON_WS[chunk[3] as usize]
                + ASCII_NON_WS[chunk[4] as usize]
                + ASCII_NON_WS[chunk[5] as usize]
                + ASCII_NON_WS[chunk[6] as usize]
                + ASCII_NON_WS[chunk[7] as usize];
            other = other.wrapping_add(i32::from(acc));
        } else {
            for &u in chunk {
                if u < 0x80 {
                    other = other.wrapping_add(i32::from(ASCII_NON_WS[u as usize]));
                } else if !is_kotlin_non_ascii_ws_u16(u) {
                    other = other.wrapping_add(1);
                    if is_cjk_token_unit(u) {
                        cjk = cjk.wrapping_add(1);
                    }
                }
            }
        }
    }
    for &u in chunks.remainder() {
        if u < 0x80 {
            other = other.wrapping_add(i32::from(ASCII_NON_WS[u as usize]));
        } else if !is_kotlin_non_ascii_ws_u16(u) {
            other = other.wrapping_add(1);
            if is_cjk_token_unit(u) {
                cjk = cjk.wrapping_add(1);
            }
        }
    }

    let tenths = cjk
        .wrapping_mul(110)
        .wrapping_add(other.wrapping_sub(cjk).wrapping_mul(39));
    tenths.wrapping_add(99) / 100
}

/// # Safety
/// `text` must point to `len` readable UTF-16 units when `len > 0`; `out_tokens` must be writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_estimate_tokens_u16(
    text: *const u16,
    len: usize,
    out_tokens: *mut i32,
) -> i32 {
    if out_tokens.is_null() || (len != 0 && text.is_null()) {
        return STATUS_REQUEST_ERROR;
    }
    if len > MAX_TOKEN_UNITS {
        return STATUS_FALLBACK;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let units = if len == 0 {
            &[]
        } else {
            // SAFETY: Validated non-null when `len > 0` for this synchronous JNI call.
            unsafe { slice::from_raw_parts(text, len) }
        };
        let tokens = estimate_tokens_u16(units);
        // SAFETY: `out_tokens` validated non-null above.
        unsafe {
            out_tokens.write(tokens);
        }
    })) {
        Ok(()) => STATUS_OK,
        Err(_) => STATUS_PANIC,
    }
}

// ─── 2. Zero-DOM Browser Page Result Codec (`BrowserOpenRequests.kt`) ───────

#[inline]
fn is_plain_json_ascii(b: u8) -> bool {
    b >= 0x20 && b < 0x80 && b != b'"' && b != b'\\'
}

fn push_json_escaped_str(out: &mut Vec<u8>, text: &str) -> Result<(), i32> {
    const HEX_LOWER: &[u8; 16] = b"0123456789abcdef";
    if out.len().checked_add(2).is_none_or(|n| n > MAX_WIRE_BYTES) {
        return Err(STATUS_FALLBACK);
    }
    out.push(b'"');
    let bytes = text.as_bytes();
    let mut idx = 0usize;
    while idx < bytes.len() {
        let start = idx;
        while idx < bytes.len() && (is_plain_json_ascii(bytes[idx]) || bytes[idx] >= 0x80) {
            idx += 1;
        }
        if idx > start {
            let slice = &bytes[start..idx];
            if out
                .len()
                .checked_add(slice.len())
                .is_none_or(|n| n > MAX_WIRE_BYTES)
            {
                return Err(STATUS_FALLBACK);
            }
            out.extend_from_slice(slice);
        }
        if idx >= bytes.len() {
            break;
        }
        let b = bytes[idx];
        idx += 1;
        let esc: &[u8] = match b {
            0x08 => b"\\b",
            0x09 => b"\\t",
            0x0A => b"\\n",
            0x0C => b"\\f",
            0x0D => b"\\r",
            b'"' => b"\\\"",
            b'\\' => b"\\\\",
            c if c < 0x20 => {
                if out.len().checked_add(6).is_none_or(|n| n > MAX_WIRE_BYTES) {
                    return Err(STATUS_FALLBACK);
                }
                out.extend_from_slice(&[
                    b'\\',
                    b'u',
                    b'0',
                    b'0',
                    HEX_LOWER[(c >> 4) as usize],
                    HEX_LOWER[(c & 0x0F) as usize],
                ]);
                continue;
            }
            _ => continue,
        };
        if out
            .len()
            .checked_add(esc.len())
            .is_none_or(|n| n > MAX_WIRE_BYTES)
        {
            return Err(STATUS_FALLBACK);
        }
        out.extend_from_slice(esc);
    }
    if out.len().checked_add(1).is_none_or(|n| n > MAX_WIRE_BYTES) {
        return Err(STATUS_FALLBACK);
    }
    out.push(b'"');
    Ok(())
}

/// Slice `text` to at most `limit_units` UTF-16 code units, returning `(prefix, was_truncated)`.
/// Returns `Err(STATUS_FALLBACK)` if `limit_units` splits a supplementary UTF-16 surrogate pair
/// (preserving Kotlin's exact `String.take(limit)` code-unit behavior).
fn slice_utf16_limit(text: &str, limit_units: usize) -> Result<(&str, bool), i32> {
    if text.is_ascii() {
        if text.len() <= limit_units {
            return Ok((text, false));
        }
        return Ok((&text[..limit_units], true));
    }
    let mut units = 0usize;
    let mut cut_byte: Option<usize> = None;
    for (byte_idx, ch) in text.char_indices() {
        let step = ch.len_utf16();
        let next = units + step;
        if units < limit_units && next > limit_units {
            return Err(STATUS_FALLBACK);
        }
        units = next;
        if units == limit_units && cut_byte.is_none() {
            cut_byte = Some(byte_idx + ch.len_utf8());
        }
    }
    if units <= limit_units {
        Ok((text, false))
    } else {
        let cut = cut_byte.ok_or(STATUS_FALLBACK)?;
        Ok((&text[..cut], true))
    }
}

#[inline]
fn is_rfc8259_ws(b: u8) -> bool {
    matches!(b, b' ' | b'\t' | b'\n' | b'\r')
}

fn trim_rfc8259_ws(bytes: &[u8]) -> &[u8] {
    let mut s = 0usize;
    let mut e = bytes.len();
    while s < e && is_rfc8259_ws(bytes[s]) {
        s += 1;
    }
    while e > s && is_rfc8259_ws(bytes[e - 1]) {
        e -= 1;
    }
    &bytes[s..e]
}

fn browser_page_result_units(
    addr_units: &[u16],
    title_units: &[u16],
    resp_units: &[u16],
) -> Result<Vec<u8>, i32> {
    if addr_units.len() > MAX_BROWSER_ADDR_UNITS
        || title_units.len() > MAX_BROWSER_TITLE_UNITS
        || resp_units.len() > MAX_BROWSER_RESP_UNITS
    {
        return Err(STATUS_FALLBACK);
    }
    let address = decode_utf16_strict(addr_units)?;
    let title = decode_utf16_strict(title_units)?;
    let response = decode_utf16_strict(resp_units)?;

    let trimmed = trim_rfc8259_ws(response.as_bytes());
    if trimmed == b"null" {
        return Err(STATUS_NOT_STRING);
    }
    if trimmed.len() < 2 || trimmed[0] != b'"' || trimmed[trimmed.len() - 1] != b'"' {
        return Err(STATUS_FALLBACK);
    }
    if contains_surrogate_escape(trimmed) {
        return Err(STATUS_FALLBACK);
    }

    let mut de = serde_json::Deserializer::from_slice(trimmed);
    let page_text = CowStrSeed.deserialize(&mut de).map_err(|_| STATUS_FALLBACK)?;
    if de.end().is_err() {
        return Err(STATUS_FALLBACK);
    }

    let (title_prefix, _) = slice_utf16_limit(&title, BROWSER_TITLE_LIMIT_UNITS)?;
    let (text_prefix, truncated) = slice_utf16_limit(&page_text, BROWSER_TEXT_LIMIT_UNITS)?;

    let cap = 64usize
        .saturating_add(address.len())
        .saturating_add(title_prefix.len())
        .saturating_add(text_prefix.len())
        .min(MAX_WIRE_BYTES);
    let mut out = Vec::with_capacity(cap);
    out.extend_from_slice(b"{\"url\":");
    push_json_escaped_str(&mut out, &address)?;
    out.extend_from_slice(b",\"title\":");
    push_json_escaped_str(&mut out, title_prefix)?;
    out.extend_from_slice(b",\"text\":");
    push_json_escaped_str(&mut out, text_prefix)?;
    out.extend_from_slice(if truncated {
        b",\"truncated\":true}"
    } else {
        b",\"truncated\":false}"
    });
    Ok(out)
}

/// # Safety
/// Input pointers must be readable for their respective UTF-16 lengths when non-zero; `output`
/// must point to writable `SearchBuffer` storage.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_browser_page_result_u16(
    addr: *const u16,
    addr_len: usize,
    title: *const u16,
    title_len: usize,
    resp: *const u16,
    resp_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if !init_output(output) {
        return STATUS_REQUEST_ERROR;
    }
    if (addr_len != 0 && addr.is_null())
        || (title_len != 0 && title.is_null())
        || (resp_len != 0 && resp.is_null())
    {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let addr_units = if addr_len == 0 {
            &[]
        } else {
            // SAFETY: Validated non-null when non-empty for this synchronous JNI call.
            unsafe { slice::from_raw_parts(addr, addr_len) }
        };
        let title_units = if title_len == 0 {
            &[]
        } else {
            // SAFETY: Validated non-null when non-empty for this synchronous JNI call.
            unsafe { slice::from_raw_parts(title, title_len) }
        };
        let resp_units = if resp_len == 0 {
            &[]
        } else {
            // SAFETY: Validated non-null when non-empty for this synchronous JNI call.
            unsafe { slice::from_raw_parts(resp, resp_len) }
        };
        let bytes = browser_page_result_units(addr_units, title_units, resp_units)?;
        Ok::<i32, i32>(finish_bytes_output(bytes, output))
    })) {
        Ok(Ok(status)) => status,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

// ─── 3. Zero-DOM `PluginSpec` Manifest Decoder (`ManifestValidator.kt`) ─────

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
        f.write_str("optional i32")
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
        f.write_str("optional i64")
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

fn valid_json_number(number: &str) -> bool {
    let bytes = number.as_bytes();
    let mut index = usize::from(bytes.first() == Some(&b'-'));
    if index >= bytes.len() {
        return false;
    }
    if bytes[index] == b'0' {
        index += 1;
    } else if matches!(bytes[index], b'1'..=b'9') {
        index += 1;
        while index < bytes.len() && bytes[index].is_ascii_digit() {
            index += 1;
        }
    } else {
        return false;
    }
    if index < bytes.len() && bytes[index] == b'.' {
        index += 1;
        let start = index;
        while index < bytes.len() && bytes[index].is_ascii_digit() {
            index += 1;
        }
        if start == index {
            return false;
        }
    }
    if index < bytes.len() && matches!(bytes[index], b'e' | b'E') {
        index += 1;
        if index < bytes.len() && matches!(bytes[index], b'+' | b'-') {
            index += 1;
        }
        let start = index;
        while index < bytes.len() && bytes[index].is_ascii_digit() {
            index += 1;
        }
        if start == index {
            return false;
        }
    }
    index == bytes.len()
}

struct JsonWireBuf {
    out: Vec<u8>,
    nodes: usize,
}

impl JsonWireBuf {
    fn bump(&mut self, depth: usize) -> Result<(), i32> {
        if depth > MAX_JSON_DEPTH || self.nodes >= MAX_JSON_NODES {
            return Err(STATUS_FALLBACK);
        }
        self.nodes += 1;
        Ok(())
    }
}

struct JsonElementWireSeed<'a> {
    state: &'a mut JsonWireBuf,
    depth: usize,
}

impl<'de> DeserializeSeed<'de> for JsonElementWireSeed<'_> {
    type Value = ();

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        self.state
            .bump(self.depth)
            .map_err(|_| de::Error::custom("limits"))?;
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for JsonElementWireSeed<'_> {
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
            .next_element_seed(JsonElementWireSeed {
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
        map.next_value_seed(JsonElementWireSeed {
            state: self.state,
            depth: self.depth + 1,
        })?;
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            if key.as_ref() == NUMBER_TOKEN_KEY || !seen.insert(key.clone()) {
                return Err(de::Error::custom("duplicate or invalid key"));
            }
            push_str_u16_wire(&mut self.state.out, &key)
                .map_err(|_| de::Error::custom("wire limit"))?;
            map.next_value_seed(JsonElementWireSeed {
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

struct JsonObjectOnlyWireSeed;

impl<'de> DeserializeSeed<'de> for JsonObjectOnlyWireSeed {
    type Value = Vec<u8>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for JsonObjectOnlyWireSeed {
    type Value = Vec<u8>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("JSON object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut state = JsonWireBuf {
            out: Vec::with_capacity(64),
            nodes: 1,
        };
        push_wire_u8(&mut state.out, 6).map_err(|_| de::Error::custom("wire limit"))?;
        let count_pos = state.out.len();
        push_wire_u32(&mut state.out, 0).map_err(|_| de::Error::custom("wire limit"))?;
        let mut count = 0u32;
        let mut seen = HashSet::new();
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            if key.as_ref() == NUMBER_TOKEN_KEY || !seen.insert(key.clone()) {
                return Err(de::Error::custom("duplicate or invalid key"));
            }
            push_str_u16_wire(&mut state.out, &key)
                .map_err(|_| de::Error::custom("wire limit"))?;
            map.next_value_seed(JsonElementWireSeed {
                state: &mut state,
                depth: 1,
            })?;
            count = count
                .checked_add(1)
                .ok_or_else(|| de::Error::custom("overflow"))?;
        }
        state.out[count_pos..count_pos + 4].copy_from_slice(&count.to_le_bytes());
        Ok(state.out)
    }
}

struct OptJsonObjectWireSeed;

impl<'de> DeserializeSeed<'de> for OptJsonObjectWireSeed {
    type Value = Option<Vec<u8>>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_option(self)
    }
}

impl<'de> Visitor<'de> for OptJsonObjectWireSeed {
    type Value = Option<Vec<u8>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("optional JSON object")
    }

    fn visit_none<E: de::Error>(self) -> Result<Self::Value, E> {
        Ok(None)
    }

    fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
        Ok(None)
    }

    fn visit_some<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        JsonObjectOnlyWireSeed.deserialize(deserializer).map(Some)
    }
}

struct TriggerListWireSeed;

impl<'de> DeserializeSeed<'de> for TriggerListWireSeed {
    type Value = Vec<Vec<u8>>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_seq(self)
    }
}

impl<'de> Visitor<'de> for TriggerListWireSeed {
    type Value = Vec<Vec<u8>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("JSON array")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        let mut items = Vec::new();
        while let Some(()) = {
            let mut state = JsonWireBuf {
                out: Vec::new(),
                nodes: 0,
            };
            let has = seq.next_element_seed(JsonElementWireSeed {
                state: &mut state,
                depth: 0,
            })?;
            if has.is_some() {
                if items.len() >= MAX_COLLECTION_ITEMS {
                    return Err(de::Error::custom("too many triggers"));
                }
                items.push(state.out);
                Some(())
            } else {
                None
            }
        } {}
        Ok(items)
    }
}

struct StringMapSeed;

impl<'de> DeserializeSeed<'de> for StringMapSeed {
    type Value = Vec<(Cow<'de, str>, Cow<'de, str>)>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for StringMapSeed {
    type Value = Vec<(Cow<'de, str>, Cow<'de, str>)>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("string map")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut entries = Vec::new();
        let mut seen = HashSet::new();
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            if !seen.insert(key.clone()) || entries.len() >= MAX_COLLECTION_ITEMS {
                return Err(de::Error::custom("duplicate or oversized map"));
            }
            let val = map.next_value_seed(CowStrSeed)?;
            entries.push((key, val));
        }
        Ok(entries)
    }
}

struct ParsedI18n<'de> {
    zh: Cow<'de, str>,
    en: Option<Cow<'de, str>>,
}

struct I18nSeed;

impl<'de> DeserializeSeed<'de> for I18nSeed {
    type Value = ParsedI18n<'de>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for I18nSeed {
    type Value = ParsedI18n<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("I18nText object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut zh = None;
        let mut en = None;
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "zh" => {
                    if (seen & 1) != 0 {
                        return Err(de::Error::custom("dup zh"));
                    }
                    seen |= 1;
                    zh = Some(map.next_value_seed(CowStrSeed)?);
                }
                "en" => {
                    if (seen & 2) != 0 {
                        return Err(de::Error::custom("dup en"));
                    }
                    seen |= 2;
                    en = map.next_value_seed(OptCowStrSeed)?;
                }
                _ => {
                    let _ = map.next_value::<IgnoredAny>()?;
                }
            }
        }
        let zh = zh.ok_or_else(|| de::Error::custom("missing zh"))?;
        Ok(ParsedI18n { zh, en })
    }
}

struct ParsedEnv<'de> {
    name: Cow<'de, str>,
    required: bool,
    default_value: Option<Cow<'de, str>>,
    secret: bool,
    description: Option<Cow<'de, str>>,
}

struct EnvSeed;

impl<'de> DeserializeSeed<'de> for EnvSeed {
    type Value = ParsedEnv<'de>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for EnvSeed {
    type Value = ParsedEnv<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("EnvDecl object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut name = None;
        let mut required = false;
        let mut default_value = None;
        let mut secret = true;
        let mut description = None;
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "name" => {
                    if (seen & (1 << 0)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 0;
                    name = Some(map.next_value_seed(CowStrSeed)?);
                }
                "required" => {
                    if (seen & (1 << 1)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 1;
                    required = map.next_value_seed(StrictBoolSeed)?;
                }
                "default_value" => {
                    if (seen & (1 << 2)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 2;
                    default_value = map.next_value_seed(OptCowStrSeed)?;
                }
                "secret" => {
                    if (seen & (1 << 3)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 3;
                    secret = map.next_value_seed(StrictBoolSeed)?;
                }
                "description" => {
                    if (seen & (1 << 4)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 4;
                    description = map.next_value_seed(OptCowStrSeed)?;
                }
                _ => {
                    let _ = map.next_value::<IgnoredAny>()?;
                }
            }
        }
        Ok(ParsedEnv {
            name: name.ok_or_else(|| de::Error::custom("missing name"))?,
            required,
            default_value,
            secret,
            description,
        })
    }
}

struct ParsedResponse<'de> {
    format: Cow<'de, str>,
    pick: Option<Cow<'de, str>>,
    max_chars: i32,
}

struct ResponseSeed;

impl<'de> DeserializeSeed<'de> for ResponseSeed {
    type Value = ParsedResponse<'de>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ResponseSeed {
    type Value = ParsedResponse<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ResponseDecl object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut format = Cow::Borrowed("json");
        let mut pick = None;
        let mut max_chars = 8000i32;
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "format" => {
                    if (seen & 1) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1;
                    format = map.next_value_seed(CowStrSeed)?;
                }
                "pick" => {
                    if (seen & 2) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 2;
                    pick = map.next_value_seed(OptCowStrSeed)?;
                }
                "max_chars" => {
                    if (seen & 4) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 4;
                    max_chars = map.next_value_seed(StrictI32Seed)?;
                }
                _ => {
                    let _ = map.next_value::<IgnoredAny>()?;
                }
            }
        }
        Ok(ParsedResponse {
            format,
            pick,
            max_chars,
        })
    }
}

struct OptResponseSeed;

impl<'de> DeserializeSeed<'de> for OptResponseSeed {
    type Value = Option<ParsedResponse<'de>>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_option(self)
    }
}

impl<'de> Visitor<'de> for OptResponseSeed {
    type Value = Option<ParsedResponse<'de>>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("optional ResponseDecl")
    }

    fn visit_none<E: de::Error>(self) -> Result<Self::Value, E> {
        Ok(None)
    }

    fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
        Ok(None)
    }

    fn visit_some<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        ResponseSeed.deserialize(deserializer).map(Some)
    }
}

struct ParsedExec<'de> {
    exec_type: Cow<'de, str>,
    method: Option<Cow<'de, str>>,
    url: Option<Cow<'de, str>>,
    headers: Vec<(Cow<'de, str>, Cow<'de, str>)>,
    body: Option<Cow<'de, str>>,
    timeout_seconds: i32,
    response: Option<ParsedResponse<'de>>,
    command: Option<Cow<'de, str>>,
    cwd: Option<Cow<'de, str>>,
    needs_root: bool,
    shell: Option<Cow<'de, str>>,
}

struct ExecSeed;

impl<'de> DeserializeSeed<'de> for ExecSeed {
    type Value = ParsedExec<'de>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ExecSeed {
    type Value = ParsedExec<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ExecDecl object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u16;
        let mut exec_type = None;
        let mut method = None;
        let mut url = None;
        let mut headers = Vec::new();
        let mut body = None;
        let mut timeout_seconds = 15i32;
        let mut response = None;
        let mut command = None;
        let mut cwd = None;
        let mut needs_root = false;
        let mut shell = None;
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "type" => {
                    if (seen & (1 << 0)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 0;
                    exec_type = Some(map.next_value_seed(CowStrSeed)?);
                }
                "method" => {
                    if (seen & (1 << 1)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 1;
                    method = map.next_value_seed(OptCowStrSeed)?;
                }
                "url" => {
                    if (seen & (1 << 2)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 2;
                    url = map.next_value_seed(OptCowStrSeed)?;
                }
                "headers" => {
                    if (seen & (1 << 3)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 3;
                    headers = map.next_value_seed(StringMapSeed)?;
                }
                "body" => {
                    if (seen & (1 << 4)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 4;
                    body = map.next_value_seed(OptCowStrSeed)?;
                }
                "timeout_seconds" => {
                    if (seen & (1 << 5)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 5;
                    timeout_seconds = map.next_value_seed(StrictI32Seed)?;
                }
                "response" => {
                    if (seen & (1 << 6)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 6;
                    response = map.next_value_seed(OptResponseSeed)?;
                }
                "command" => {
                    if (seen & (1 << 7)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 7;
                    command = map.next_value_seed(OptCowStrSeed)?;
                }
                "cwd" => {
                    if (seen & (1 << 8)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 8;
                    cwd = map.next_value_seed(OptCowStrSeed)?;
                }
                "needs_root" => {
                    if (seen & (1 << 9)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 9;
                    needs_root = map.next_value_seed(StrictBoolSeed)?;
                }
                "shell" => {
                    if (seen & (1 << 10)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 10;
                    shell = map.next_value_seed(OptCowStrSeed)?;
                }
                _ => {
                    let _ = map.next_value::<IgnoredAny>()?;
                }
            }
        }
        Ok(ParsedExec {
            exec_type: exec_type.ok_or_else(|| de::Error::custom("missing exec.type"))?,
            method,
            url,
            headers,
            body,
            timeout_seconds,
            response,
            command,
            cwd,
            needs_root,
            shell,
        })
    }
}

struct ParsedTool<'de> {
    name: Cow<'de, str>,
    description: Cow<'de, str>,
    parameters_wire: Option<Vec<u8>>,
    risk: Option<Cow<'de, str>>,
    exec: ParsedExec<'de>,
}

struct ToolSeed;

impl<'de> DeserializeSeed<'de> for ToolSeed {
    type Value = ParsedTool<'de>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ToolSeed {
    type Value = ParsedTool<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ToolDecl object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut name = None;
        let mut description = None;
        let mut parameters_wire = None;
        let mut risk = None;
        let mut exec = None;
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "name" => {
                    if (seen & (1 << 0)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 0;
                    name = Some(map.next_value_seed(CowStrSeed)?);
                }
                "description" => {
                    if (seen & (1 << 1)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 1;
                    description = Some(map.next_value_seed(CowStrSeed)?);
                }
                "parameters" => {
                    if (seen & (1 << 2)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 2;
                    parameters_wire = map.next_value_seed(OptJsonObjectWireSeed)?;
                }
                "risk" => {
                    if (seen & (1 << 3)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 3;
                    risk = map.next_value_seed(OptCowStrSeed)?;
                }
                "exec" => {
                    if (seen & (1 << 4)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 4;
                    exec = Some(map.next_value_seed(ExecSeed)?);
                }
                _ => {
                    let _ = map.next_value::<IgnoredAny>()?;
                }
            }
        }
        Ok(ParsedTool {
            name: name.ok_or_else(|| de::Error::custom("missing tool.name"))?,
            description: description.ok_or_else(|| de::Error::custom("missing tool.description"))?,
            parameters_wire,
            risk,
            exec: exec.ok_or_else(|| de::Error::custom("missing tool.exec"))?,
        })
    }
}

struct ParsedWhen<'de> {
    tool: Option<Cow<'de, str>>,
    regex: Option<Cow<'de, str>>,
    min_risk: Option<Cow<'de, str>>,
}

struct WhenSeed;

impl<'de> DeserializeSeed<'de> for WhenSeed {
    type Value = ParsedWhen<'de>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for WhenSeed {
    type Value = ParsedWhen<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("WhenDecl object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut tool = None;
        let mut regex = None;
        let mut min_risk = None;
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "tool" => {
                    if (seen & 1) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1;
                    tool = map.next_value_seed(OptCowStrSeed)?;
                }
                "regex" => {
                    if (seen & 2) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 2;
                    regex = map.next_value_seed(OptCowStrSeed)?;
                }
                "min_risk" => {
                    if (seen & 4) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 4;
                    min_risk = map.next_value_seed(OptCowStrSeed)?;
                }
                _ => {
                    let _ = map.next_value::<IgnoredAny>()?;
                }
            }
        }
        Ok(ParsedWhen {
            tool,
            regex,
            min_risk,
        })
    }
}

struct ParsedHook<'de> {
    on: Cow<'de, str>,
    when: ParsedWhen<'de>,
    action: Cow<'de, str>,
    message: Option<Cow<'de, str>>,
}

struct HookSeed;

impl<'de> DeserializeSeed<'de> for HookSeed {
    type Value = ParsedHook<'de>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for HookSeed {
    type Value = ParsedHook<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("HookDecl object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut on = None;
        let mut when = None;
        let mut action = None;
        let mut message = None;
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "on" => {
                    if (seen & 1) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1;
                    on = Some(map.next_value_seed(CowStrSeed)?);
                }
                "when" => {
                    if (seen & 2) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 2;
                    when = Some(map.next_value_seed(WhenSeed)?);
                }
                "action" => {
                    if (seen & 4) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 4;
                    action = Some(map.next_value_seed(CowStrSeed)?);
                }
                "message" => {
                    if (seen & 8) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 8;
                    message = map.next_value_seed(OptCowStrSeed)?;
                }
                _ => {
                    let _ = map.next_value::<IgnoredAny>()?;
                }
            }
        }
        Ok(ParsedHook {
            on: on.ok_or_else(|| de::Error::custom("missing hook.on"))?,
            when: when.ok_or_else(|| de::Error::custom("missing hook.when"))?,
            action: action.ok_or_else(|| de::Error::custom("missing hook.action"))?,
            message,
        })
    }
}

struct ParsedContextWhen {
    min_battery: Option<i32>,
}

struct ContextWhenSeed;

impl<'de> DeserializeSeed<'de> for ContextWhenSeed {
    type Value = ParsedContextWhen;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ContextWhenSeed {
    type Value = ParsedContextWhen;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ContextWhen object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = false;
        let mut min_battery = None;
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "min_battery" => {
                    if seen {
                        return Err(de::Error::custom("dup"));
                    }
                    seen = true;
                    min_battery = map.next_value_seed(OptI32Seed)?;
                }
                _ => {
                    let _ = map.next_value::<IgnoredAny>()?;
                }
            }
        }
        Ok(ParsedContextWhen { min_battery })
    }
}

struct OptContextWhenSeed;

impl<'de> DeserializeSeed<'de> for OptContextWhenSeed {
    type Value = Option<ParsedContextWhen>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_option(self)
    }
}

impl<'de> Visitor<'de> for OptContextWhenSeed {
    type Value = Option<ParsedContextWhen>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("optional ContextWhen")
    }

    fn visit_none<E: de::Error>(self) -> Result<Self::Value, E> {
        Ok(None)
    }

    fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
        Ok(None)
    }

    fn visit_some<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        ContextWhenSeed.deserialize(deserializer).map(Some)
    }
}

struct ParsedContext<'de> {
    source: Cow<'de, str>,
    content: Cow<'de, str>,
    when: Option<ParsedContextWhen>,
}

struct ContextSeed;

impl<'de> DeserializeSeed<'de> for ContextSeed {
    type Value = ParsedContext<'de>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ContextSeed {
    type Value = ParsedContext<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ContextDecl object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut source = None;
        let mut content = None;
        let mut when = None;
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "source" => {
                    if (seen & 1) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1;
                    source = Some(map.next_value_seed(CowStrSeed)?);
                }
                "content" => {
                    if (seen & 2) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 2;
                    content = Some(map.next_value_seed(CowStrSeed)?);
                }
                "when" => {
                    if (seen & 4) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 4;
                    when = map.next_value_seed(OptContextWhenSeed)?;
                }
                _ => {
                    let _ = map.next_value::<IgnoredAny>()?;
                }
            }
        }
        Ok(ParsedContext {
            source: source.ok_or_else(|| de::Error::custom("missing context.source"))?,
            content: content.ok_or_else(|| de::Error::custom("missing context.content"))?,
            when,
        })
    }
}

struct ParsedDep<'de> {
    id: Cow<'de, str>,
    url: Cow<'de, str>,
    sha256: Cow<'de, str>,
    size_bytes: Option<i64>,
    install: Cow<'de, str>,
    remove: Option<Cow<'de, str>>,
}

struct DepSeed;

impl<'de> DeserializeSeed<'de> for DepSeed {
    type Value = ParsedDep<'de>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for DepSeed {
    type Value = ParsedDep<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("DepDecl object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u8;
        let mut id = None;
        let mut url = None;
        let mut sha256 = None;
        let mut size_bytes = None;
        let mut install = None;
        let mut remove = None;
        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "id" => {
                    if (seen & (1 << 0)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 0;
                    id = Some(map.next_value_seed(CowStrSeed)?);
                }
                "url" => {
                    if (seen & (1 << 1)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 1;
                    url = Some(map.next_value_seed(CowStrSeed)?);
                }
                "sha256" => {
                    if (seen & (1 << 2)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 2;
                    sha256 = Some(map.next_value_seed(CowStrSeed)?);
                }
                "size_bytes" => {
                    if (seen & (1 << 3)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 3;
                    size_bytes = map.next_value_seed(OptI64Seed)?;
                }
                "install" => {
                    if (seen & (1 << 4)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 4;
                    install = Some(map.next_value_seed(CowStrSeed)?);
                }
                "remove" => {
                    if (seen & (1 << 5)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 5;
                    remove = map.next_value_seed(OptCowStrSeed)?;
                }
                _ => {
                    let _ = map.next_value::<IgnoredAny>()?;
                }
            }
        }
        Ok(ParsedDep {
            id: id.ok_or_else(|| de::Error::custom("missing dep.id"))?,
            url: url.ok_or_else(|| de::Error::custom("missing dep.url"))?,
            sha256: sha256.ok_or_else(|| de::Error::custom("missing dep.sha256"))?,
            size_bytes,
            install: install.ok_or_else(|| de::Error::custom("missing dep.install"))?,
            remove,
        })
    }
}

struct VecSeed<S>(S);

impl<'de, S> DeserializeSeed<'de> for VecSeed<S>
where
    S: Copy + DeserializeSeed<'de>,
{
    type Value = Vec<S::Value>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_seq(self)
    }
}

impl<'de, S> Visitor<'de> for VecSeed<S>
where
    S: Copy + DeserializeSeed<'de>,
{
    type Value = Vec<S::Value>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("JSON array")
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
        let mut out = Vec::new();
        while let Some(item) = seq.next_element_seed(self.0)? {
            if out.len() >= MAX_COLLECTION_ITEMS {
                return Err(de::Error::custom("collection too large"));
            }
            out.push(item);
        }
        Ok(out)
    }
}

impl Copy for EnvSeed {}
impl Clone for EnvSeed {
    fn clone(&self) -> Self {
        *self
    }
}
impl Copy for ToolSeed {}
impl Clone for ToolSeed {
    fn clone(&self) -> Self {
        *self
    }
}
impl Copy for HookSeed {}
impl Clone for HookSeed {
    fn clone(&self) -> Self {
        *self
    }
}
impl Copy for ContextSeed {}
impl Clone for ContextSeed {
    fn clone(&self) -> Self {
        *self
    }
}
impl Copy for DepSeed {}
impl Clone for DepSeed {
    fn clone(&self) -> Self {
        *self
    }
}

struct ParsedManifest<'de> {
    schema_version: i32,
    id: Cow<'de, str>,
    version: Cow<'de, str>,
    api_version: i32,
    display_name: ParsedI18n<'de>,
    description: ParsedI18n<'de>,
    author: Option<Cow<'de, str>>,
    homepage: Option<Cow<'de, str>>,
    enabled_by_default: bool,
    env: Vec<ParsedEnv<'de>>,
    tools: Vec<ParsedTool<'de>>,
    hooks: Vec<ParsedHook<'de>>,
    context: Vec<ParsedContext<'de>>,
    triggers: Vec<Vec<u8>>,
    deps: Vec<ParsedDep<'de>>,
}

struct ManifestSeed;

impl<'de> DeserializeSeed<'de> for ManifestSeed {
    type Value = ParsedManifest<'de>;

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for ManifestSeed {
    type Value = ParsedManifest<'de>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("PluginSpec JSON object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut seen = 0u32;
        let mut schema_version = None;
        let mut id = None;
        let mut version = None;
        let mut api_version = None;
        let mut display_name = None;
        let mut description = None;
        let mut author = None;
        let mut homepage = None;
        let mut enabled_by_default = false;
        let mut env = Vec::new();
        let mut tools = None;
        let mut hooks = Vec::new();
        let mut context = Vec::new();
        let mut triggers = Vec::new();
        let mut deps = Vec::new();

        while let Some(key) = map.next_key_seed(CowStrSeed)? {
            match key.as_ref() {
                "schema_version" => {
                    if (seen & (1 << 0)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 0;
                    schema_version = Some(map.next_value_seed(StrictI32Seed)?);
                }
                "id" => {
                    if (seen & (1 << 1)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 1;
                    id = Some(map.next_value_seed(CowStrSeed)?);
                }
                "version" => {
                    if (seen & (1 << 2)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 2;
                    version = Some(map.next_value_seed(CowStrSeed)?);
                }
                "api_version" => {
                    if (seen & (1 << 3)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 3;
                    api_version = Some(map.next_value_seed(StrictI32Seed)?);
                }
                "display_name" => {
                    if (seen & (1 << 4)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 4;
                    display_name = Some(map.next_value_seed(I18nSeed)?);
                }
                "description" => {
                    if (seen & (1 << 5)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 5;
                    description = Some(map.next_value_seed(I18nSeed)?);
                }
                "author" => {
                    if (seen & (1 << 6)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 6;
                    author = map.next_value_seed(OptCowStrSeed)?;
                }
                "homepage" => {
                    if (seen & (1 << 7)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 7;
                    homepage = map.next_value_seed(OptCowStrSeed)?;
                }
                "enabled_by_default" => {
                    if (seen & (1 << 8)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 8;
                    enabled_by_default = map.next_value_seed(StrictBoolSeed)?;
                }
                "env" => {
                    if (seen & (1 << 9)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 9;
                    env = map.next_value_seed(VecSeed(EnvSeed))?;
                }
                "tools" => {
                    if (seen & (1 << 10)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 10;
                    tools = Some(map.next_value_seed(VecSeed(ToolSeed))?);
                }
                "hooks" => {
                    if (seen & (1 << 11)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 11;
                    hooks = map.next_value_seed(VecSeed(HookSeed))?;
                }
                "context" => {
                    if (seen & (1 << 12)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 12;
                    context = map.next_value_seed(VecSeed(ContextSeed))?;
                }
                "triggers" => {
                    if (seen & (1 << 13)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 13;
                    triggers = map.next_value_seed(TriggerListWireSeed)?;
                }
                "deps" => {
                    if (seen & (1 << 14)) != 0 {
                        return Err(de::Error::custom("dup"));
                    }
                    seen |= 1 << 14;
                    deps = map.next_value_seed(VecSeed(DepSeed))?;
                }
                _ => {
                    let _ = map.next_value::<IgnoredAny>()?;
                }
            }
        }

        Ok(ParsedManifest {
            schema_version: schema_version.ok_or_else(|| de::Error::custom("missing schema_version"))?,
            id: id.ok_or_else(|| de::Error::custom("missing id"))?,
            version: version.ok_or_else(|| de::Error::custom("missing version"))?,
            api_version: api_version.ok_or_else(|| de::Error::custom("missing api_version"))?,
            display_name: display_name.ok_or_else(|| de::Error::custom("missing display_name"))?,
            description: description.ok_or_else(|| de::Error::custom("missing description"))?,
            author,
            homepage,
            enabled_by_default,
            env,
            tools: tools.ok_or_else(|| de::Error::custom("missing tools"))?,
            hooks,
            context,
            triggers,
            deps,
        })
    }
}

fn encode_manifest_wire(spec: &ParsedManifest<'_>) -> Result<Vec<u8>, i32> {
    let mut out = Vec::with_capacity(512);
    push_wire_u32(&mut out, MAGIC_PLUGIN_MANIFEST)?;
    push_wire_i32(&mut out, spec.schema_version)?;
    push_str_u16_wire(&mut out, &spec.id)?;
    push_str_u16_wire(&mut out, &spec.version)?;
    push_wire_i32(&mut out, spec.api_version)?;
    push_str_u16_wire(&mut out, &spec.display_name.zh)?;
    push_opt_str_u16_wire(&mut out, spec.display_name.en.as_deref())?;
    push_str_u16_wire(&mut out, &spec.description.zh)?;
    push_opt_str_u16_wire(&mut out, spec.description.en.as_deref())?;
    push_opt_str_u16_wire(&mut out, spec.author.as_deref())?;
    push_opt_str_u16_wire(&mut out, spec.homepage.as_deref())?;
    push_wire_u8(&mut out, u8::from(spec.enabled_by_default))?;

    push_wire_u32(&mut out, u32::try_from(spec.env.len()).map_err(|_| STATUS_FALLBACK)?)?;
    for env in &spec.env {
        push_str_u16_wire(&mut out, &env.name)?;
        push_wire_u8(&mut out, u8::from(env.required))?;
        push_opt_str_u16_wire(&mut out, env.default_value.as_deref())?;
        push_wire_u8(&mut out, u8::from(env.secret))?;
        push_opt_str_u16_wire(&mut out, env.description.as_deref())?;
    }

    push_wire_u32(&mut out, u32::try_from(spec.tools.len()).map_err(|_| STATUS_FALLBACK)?)?;
    for tool in &spec.tools {
        push_str_u16_wire(&mut out, &tool.name)?;
        push_str_u16_wire(&mut out, &tool.description)?;
        match &tool.parameters_wire {
            Some(wire) => {
                push_wire_u8(&mut out, 1)?;
                if out
                    .len()
                    .checked_add(wire.len())
                    .is_none_or(|n| n > MAX_WIRE_BYTES)
                {
                    return Err(STATUS_FALLBACK);
                }
                out.extend_from_slice(wire);
            }
            None => push_wire_u8(&mut out, 0)?,
        }
        push_opt_str_u16_wire(&mut out, tool.risk.as_deref())?;

        let exec = &tool.exec;
        push_str_u16_wire(&mut out, &exec.exec_type)?;
        push_opt_str_u16_wire(&mut out, exec.method.as_deref())?;
        push_opt_str_u16_wire(&mut out, exec.url.as_deref())?;
        push_wire_u32(
            &mut out,
            u32::try_from(exec.headers.len()).map_err(|_| STATUS_FALLBACK)?,
        )?;
        for (k, v) in &exec.headers {
            push_str_u16_wire(&mut out, k)?;
            push_str_u16_wire(&mut out, v)?;
        }
        push_opt_str_u16_wire(&mut out, exec.body.as_deref())?;
        push_wire_i32(&mut out, exec.timeout_seconds)?;
        match &exec.response {
            Some(resp) => {
                push_wire_u8(&mut out, 1)?;
                push_str_u16_wire(&mut out, &resp.format)?;
                push_opt_str_u16_wire(&mut out, resp.pick.as_deref())?;
                push_wire_i32(&mut out, resp.max_chars)?;
            }
            None => push_wire_u8(&mut out, 0)?,
        }
        push_opt_str_u16_wire(&mut out, exec.command.as_deref())?;
        push_opt_str_u16_wire(&mut out, exec.cwd.as_deref())?;
        push_wire_u8(&mut out, u8::from(exec.needs_root))?;
        push_opt_str_u16_wire(&mut out, exec.shell.as_deref())?;
    }

    push_wire_u32(&mut out, u32::try_from(spec.hooks.len()).map_err(|_| STATUS_FALLBACK)?)?;
    for hook in &spec.hooks {
        push_str_u16_wire(&mut out, &hook.on)?;
        push_opt_str_u16_wire(&mut out, hook.when.tool.as_deref())?;
        push_opt_str_u16_wire(&mut out, hook.when.regex.as_deref())?;
        push_opt_str_u16_wire(&mut out, hook.when.min_risk.as_deref())?;
        push_str_u16_wire(&mut out, &hook.action)?;
        push_opt_str_u16_wire(&mut out, hook.message.as_deref())?;
    }

    push_wire_u32(&mut out, u32::try_from(spec.context.len()).map_err(|_| STATUS_FALLBACK)?)?;
    for ctx in &spec.context {
        push_str_u16_wire(&mut out, &ctx.source)?;
        push_str_u16_wire(&mut out, &ctx.content)?;
        match &ctx.when {
            Some(w) => {
                push_wire_u8(&mut out, 1)?;
                match w.min_battery {
                    Some(b) => {
                        push_wire_u8(&mut out, 1)?;
                        push_wire_i32(&mut out, b)?;
                    }
                    None => push_wire_u8(&mut out, 0)?,
                }
            }
            None => push_wire_u8(&mut out, 0)?,
        }
    }

    push_wire_u32(
        &mut out,
        u32::try_from(spec.triggers.len()).map_err(|_| STATUS_FALLBACK)?,
    )?;
    for trig in &spec.triggers {
        if out
            .len()
            .checked_add(trig.len())
            .is_none_or(|n| n > MAX_WIRE_BYTES)
        {
            return Err(STATUS_FALLBACK);
        }
        out.extend_from_slice(trig);
    }

    push_wire_u32(&mut out, u32::try_from(spec.deps.len()).map_err(|_| STATUS_FALLBACK)?)?;
    for dep in &spec.deps {
        push_str_u16_wire(&mut out, &dep.id)?;
        push_str_u16_wire(&mut out, &dep.url)?;
        push_str_u16_wire(&mut out, &dep.sha256)?;
        match dep.size_bytes {
            Some(sz) => {
                push_wire_u8(&mut out, 1)?;
                push_wire_i64(&mut out, sz)?;
            }
            None => push_wire_u8(&mut out, 0)?,
        }
        push_str_u16_wire(&mut out, &dep.install)?;
        push_opt_str_u16_wire(&mut out, dep.remove.as_deref())?;
    }

    Ok(out)
}

fn decode_manifest_units(units: &[u16]) -> Result<Vec<u8>, i32> {
    if units.is_empty() || units.len() > MAX_MANIFEST_UNITS {
        return Err(STATUS_FALLBACK);
    }
    let utf8 = decode_utf16_strict(units)?;
    if contains_surrogate_escape(utf8.as_bytes()) || utf8.contains(NUMBER_TOKEN_KEY) {
        return Err(STATUS_FALLBACK);
    }
    let mut de = serde_json::Deserializer::from_str(&utf8);
    let parsed = ManifestSeed
        .deserialize(&mut de)
        .map_err(|_| STATUS_FALLBACK)?;
    if de.end().is_err() {
        return Err(STATUS_FALLBACK);
    }
    encode_manifest_wire(&parsed)
}

/// # Safety
/// `input` must be readable for `len` UTF-16 units when `len > 0`; `output` must be writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_plugin_decode_manifest_u16(
    input: *const u16,
    len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if !init_output(output) {
        return STATUS_REQUEST_ERROR;
    }
    if len != 0 && input.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let units = if len == 0 {
            &[]
        } else {
            // SAFETY: Validated non-null when `len > 0` for this synchronous JNI call.
            unsafe { slice::from_raw_parts(input, len) }
        };
        let bytes = decode_manifest_units(units)?;
        Ok::<i32, i32>(finish_bytes_output(bytes, output))
    })) {
        Ok(Ok(status)) => status,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

// ─── 4. Linear-Time Simple Hook Regex Matcher (`PluginRuntime.kt`) ──────────

#[derive(Debug, Clone, PartialEq, Eq)]
enum HookAtom {
    Literal(Vec<u8>),
    WsOne,
    WsPlus,
    WsStar,
    WordBoundary,
}

#[inline]
fn is_java_regex_ws(u: u16) -> bool {
    matches!(u, 0x0009 | 0x000A | 0x000B | 0x000C | 0x000D | 0x0020)
}

#[inline]
fn is_java_regex_word(u: u16) -> bool {
    matches!(u, 0x0030..=0x0039 | 0x0041..=0x005A | 0x005F | 0x0061..=0x007A)
}

#[inline]
fn is_word_boundary_u16(u: &[u16], idx: usize) -> bool {
    let before = idx > 0 && is_java_regex_word(u[idx - 1]);
    let after = idx < u.len() && is_java_regex_word(u[idx]);
    before != after
}

#[inline]
fn is_safe_literal_ascii(b: u8) -> bool {
    b < 0x80
        && !matches!(
            b,
            b'^' | b'$'
                | b'.'
                | b'*'
                | b'+'
                | b'?'
                | b'('
                | b')'
                | b'['
                | b']'
                | b'{'
                | b'}'
                | b'\\'
                | b'|'
        )
}

#[inline]
fn is_safe_escaped_punct(b: u8) -> bool {
    matches!(b, b'.' | b'-' | b'/' | b'_' | b' ' | b':' | b'"' | b'\'')
}

/// Compile a strictly linear, zero-backtracking ASCII hook pattern subset into branches of atoms.
/// Returns `None` for any complex, non-ASCII, empty-branch, or invalid regex construct so the
/// caller falls back to Java `Regex` + `HookMatchBudget`.
fn compile_simple_hook_pattern(pattern: &[u16]) -> Option<Vec<Vec<HookAtom>>> {
    if pattern.is_empty() {
        return Some(vec![Vec::new()]);
    }
    let mut branches: Vec<Vec<HookAtom>> = Vec::new();
    let mut cur: Vec<HookAtom> = Vec::new();
    let mut lit: Vec<u8> = Vec::new();
    let mut i = 0usize;

    let flush_lit = |lit: &mut Vec<u8>, cur: &mut Vec<HookAtom>| {
        if !lit.is_empty() {
            cur.push(HookAtom::Literal(std::mem::take(lit)));
        }
    };

    while i < pattern.len() {
        let u = pattern[i];
        if u >= 0x80 {
            return None;
        }
        let b = u as u8;
        if b == b'|' {
            flush_lit(&mut lit, &mut cur);
            if cur.is_empty() || branches.len() >= MAX_HOOK_BRANCHES {
                return None;
            }
            branches.push(std::mem::take(&mut cur));
            i += 1;
            continue;
        }
        if b == b'\\' {
            if i + 1 >= pattern.len() || pattern[i + 1] >= 0x80 {
                return None;
            }
            let next = pattern[i + 1] as u8;
            match next {
                b's' => {
                    flush_lit(&mut lit, &mut cur);
                    if cur.len() >= MAX_HOOK_ATOMS_PER_BRANCH {
                        return None;
                    }
                    let mut step = 2usize;
                    let atom = if i + 2 < pattern.len() {
                        match pattern[i + 2] {
                            0x2B => {
                                // Reject possessive/lazy modifiers (`++`, `+?`) via fallback.
                                if i + 3 < pattern.len()
                                    && matches!(pattern[i + 3], 0x2B | 0x3F | 0x2A | 0x7B)
                                {
                                    return None;
                                }
                                step = 3;
                                HookAtom::WsPlus
                            }
                            0x2A => {
                                if i + 3 < pattern.len()
                                    && matches!(pattern[i + 3], 0x2B | 0x3F | 0x2A | 0x7B)
                                {
                                    return None;
                                }
                                step = 3;
                                HookAtom::WsStar
                            }
                            0x3F | 0x7B => return None,
                            _ => HookAtom::WsOne,
                        }
                    } else {
                        HookAtom::WsOne
                    };
                    cur.push(atom);
                    i += step;
                }
                b'b' => {
                    flush_lit(&mut lit, &mut cur);
                    if cur.len() >= MAX_HOOK_ATOMS_PER_BRANCH {
                        return None;
                    }
                    if i + 2 < pattern.len()
                        && matches!(pattern[i + 2], 0x2B | 0x2A | 0x3F | 0x7B)
                    {
                        return None;
                    }
                    cur.push(HookAtom::WordBoundary);
                    i += 2;
                }
                c if is_safe_escaped_punct(c) => {
                    if i + 2 < pattern.len()
                        && matches!(pattern[i + 2], 0x2B | 0x2A | 0x3F | 0x7B)
                    {
                        return None;
                    }
                    lit.push(c);
                    i += 2;
                }
                _ => return None,
            }
            continue;
        }
        if !is_safe_literal_ascii(b) {
            return None;
        }
        // If followed by a quantifier (`+`, `*`, `?`, `{`), defer to Java Regex.
        if i + 1 < pattern.len() && matches!(pattern[i + 1], 0x2B | 0x2A | 0x3F | 0x7B) {
            return None;
        }
        lit.push(b);
        i += 1;
    }

    flush_lit(&mut lit, &mut cur);
    if cur.is_empty() || branches.len() >= MAX_HOOK_BRANCHES {
        return None;
    }
    branches.push(cur);

    // Guarantee strict O(N) zero-backtracking determinism:
    // 1. Every non-empty branch starts with a literal (optionally preceded by `\b`).
    // 2. At most 4 variable-length whitespace runs (`\s+`/`\s*`) per branch.
    // 3. Never allow `WsPlus`/`WsStar` to be followed by whitespace, another `\s*`/`\s+`/`\s`,
    //    or `\b`.
    for branch in &branches {
        if !branch.is_empty() {
            let starts_with_lit = matches!(branch.first(), Some(HookAtom::Literal(_)))
                || matches!(
                    (branch.first(), branch.get(1)),
                    (Some(HookAtom::WordBoundary), Some(HookAtom::Literal(_)))
                );
            if !starts_with_lit {
                return None;
            }
        }
        let mut var_ws = 0usize;
        for atom in branch {
            if matches!(atom, HookAtom::WsPlus | HookAtom::WsStar) {
                var_ws += 1;
                if var_ws > 4 {
                    return None;
                }
            }
        }
        for win in branch.windows(2) {
            if matches!(win[0], HookAtom::WsPlus | HookAtom::WsStar) {
                match &win[1] {
                    HookAtom::Literal(bytes) => {
                        if bytes.first().is_none_or(|&c| is_java_regex_ws(u16::from(c))) {
                            return None;
                        }
                    }
                    HookAtom::WsOne | HookAtom::WsPlus | HookAtom::WsStar | HookAtom::WordBoundary => {
                        return None;
                    }
                }
            }
        }
    }
    Some(branches)
}

#[inline]
fn starts_with_ascii_u16(hay: &[u16], pos: usize, needle: &[u8]) -> bool {
    let Some(slice) = hay.get(pos..pos + needle.len()) else {
        return false;
    };
    slice
        .iter()
        .zip(needle.iter())
        .all(|(&u, &b)| u == u16::from(b))
}

fn match_branch_at(hay: &[u16], mut pos: usize, atoms: &[HookAtom]) -> bool {
    for atom in atoms {
        match atom {
            HookAtom::Literal(bytes) => {
                if !starts_with_ascii_u16(hay, pos, bytes) {
                    return false;
                }
                pos += bytes.len();
            }
            HookAtom::WsOne => {
                if pos >= hay.len() || !is_java_regex_ws(hay[pos]) {
                    return false;
                }
                pos += 1;
            }
            HookAtom::WsPlus => {
                if pos >= hay.len() || !is_java_regex_ws(hay[pos]) {
                    return false;
                }
                pos += 1;
                while pos < hay.len() && is_java_regex_ws(hay[pos]) {
                    pos += 1;
                }
            }
            HookAtom::WsStar => {
                while pos < hay.len() && is_java_regex_ws(hay[pos]) {
                    pos += 1;
                }
            }
            HookAtom::WordBoundary => {
                if !is_word_boundary_u16(hay, pos) {
                    return false;
                }
            }
        }
    }
    true
}

fn match_branch(hay: &[u16], atoms: &[HookAtom]) -> bool {
    if atoms.is_empty() {
        return true;
    }
    // Fast path: branch starts with a literal (or `\b` + literal) -> scan for first u16 directly.
    match &atoms[0] {
        HookAtom::Literal(bytes) => {
            let Some(&first_b) = bytes.first() else {
                return true;
            };
            let first = u16::from(first_b);
            let mut idx = 0usize;
            while idx + bytes.len() <= hay.len() {
                let Some(rel) = hay[idx..].iter().position(|&u| u == first) else {
                    return false;
                };
                let at = idx + rel;
                if match_branch_at(hay, at, atoms) {
                    return true;
                }
                idx = at + 1;
            }
            false
        }
        HookAtom::WordBoundary if atoms.len() >= 2 => {
            if let HookAtom::Literal(bytes) = &atoms[1]
                && let Some(&first_b) = bytes.first()
            {
                let first = u16::from(first_b);
                let mut idx = 0usize;
                while idx + bytes.len() <= hay.len() {
                    let Some(rel) = hay[idx..].iter().position(|&u| u == first) else {
                        return false;
                    };
                    let at = idx + rel;
                    if match_branch_at(hay, at, atoms) {
                        return true;
                    }
                    idx = at + 1;
                }
                return false;
            }
            (0..=hay.len()).any(|at| match_branch_at(hay, at, atoms))
        }
        _ => (0..=hay.len()).any(|at| match_branch_at(hay, at, atoms)),
    }
}

pub(crate) fn match_simple_hook_regex_u16(pattern: &[u16], args: &[u16]) -> i32 {
    if pattern.len() > MAX_HOOK_PATTERN_UNITS || args.len() > MAX_HOOK_ARGS_UNITS {
        return STATUS_FALLBACK;
    }
    if let Some(branches) = compile_simple_hook_pattern(pattern) {
        // Java `Pattern` / Android ICU `\b` treats non-ASCII Unicode letters, digits, and combining
        // marks as word characters even without UNICODE_CHARACTER_CLASS. Fall back whenever any branch
        // uses `\b` and `args` contains any non-ASCII code unit.
        let uses_word_boundary = branches
            .iter()
            .any(|b| b.iter().any(|atom| matches!(atom, HookAtom::WordBoundary)));
        if uses_word_boundary && args.iter().any(|&u| u >= 0x80) {
            return STATUS_FALLBACK;
        }
        // Pure ASCII single-literal fast path via memchr when args is also ASCII.
        if branches.len() == 1
            && branches[0].len() == 1
            && let HookAtom::Literal(ref needle) = branches[0][0]
            && let Some(&first_b) = needle.first()
            && needle.len() == 1
        {
            return i32::from(args.contains(&u16::from(first_b)));
        }
        for branch in &branches {
            if match_branch(args, branch) {
                return 1;
            }
        }
        return 0;
    }
    // General regex fallback via linear-time ReDoS-proof Thompson NFA (`grep_regex`).
    let Ok(pat_str) = String::from_utf16(pattern) else {
        return STATUS_FALLBACK;
    };
    let Ok(args_str) = String::from_utf16(args) else {
        return STATUS_FALLBACK;
    };
    // Java Pattern without MULTILINE allows `$` before a single trailing `\n`; bail to JVM there.
    if args_str.ends_with('\n') && pat_str.contains('$') {
        return STATUS_FALLBACK;
    }
    let Ok(compiled) = crate::grep_regex::GrepRegex::compile(&pat_str, false) else {
        return STATUS_FALLBACK;
    };
    if compiled.needs_ascii_text() && !args_str.is_ascii() {
        return STATUS_FALLBACK;
    }
    let mut scratch = crate::grep_regex::NfaScratch::new(compiled.num_states());
    i32::from(compiled.is_match(&args_str, &mut scratch))
}

/// # Safety
/// `pattern` and `args` must be readable for their respective UTF-16 lengths when non-zero.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_plugin_match_simple_hook_regex_u16(
    pattern: *const u16,
    pattern_len: usize,
    args: *const u16,
    args_len: usize,
) -> i32 {
    if (pattern_len != 0 && pattern.is_null()) || (args_len != 0 && args.is_null()) {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let p_units = if pattern_len == 0 {
            &[]
        } else {
            // SAFETY: Validated non-null when non-empty for this synchronous JNI call.
            unsafe { slice::from_raw_parts(pattern, pattern_len) }
        };
        let a_units = if args_len == 0 {
            &[]
        } else {
            // SAFETY: Validated non-null when non-empty for this synchronous JNI call.
            unsafe { slice::from_raw_parts(args, args_len) }
        };
        match_simple_hook_regex_u16(p_units, a_units)
    })) {
        Ok(status) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn u16s(s: &str) -> Vec<u16> {
        s.encode_utf16().collect()
    }

    #[test]
    fn estimate_tokens_matches_kotlin_formula_and_edge_cases() {
        assert_eq!(estimate_tokens_u16(&[]), 0);
        assert_eq!(estimate_tokens_u16(&u16s("   \t\r\n\u{00A0}\u{3000}")), 0);
        assert_eq!(estimate_tokens_u16(&u16s("abc")), 2);
        assert_eq!(estimate_tokens_u16(&u16s("  a b c  ")), 2);
        assert_eq!(estimate_tokens_u16(&u16s("abcdefghi")), 4);
        assert_eq!(estimate_tokens_u16(&u16s("测试测试测试测试")), 9);
        assert_eq!(estimate_tokens_u16(&u16s("这是一个用来测试的中文句子")), 15);
        // Long ASCII string exercises 8-wide SIMD-friendly chunk loop + remainder.
        let long_ascii = "abcdefgh ".repeat(300) + "xyz";
        let non_ws = 300 * 8 + 3;
        assert_eq!(
            estimate_tokens_u16(&u16s(&long_ascii)),
            (non_ws * 39 + 99) / 100
        );
        // Supplementary emoji counts as 2 UTF-16 code units, matching Kotlin `for (ch in text)`.
        assert_eq!(estimate_tokens_u16(&u16s("😀")), (2 * 39 + 99) / 100);
        // Unpaired lone surrogate is counted as 1 non-CJK non-ws unit.
        assert_eq!(estimate_tokens_u16(&[0xD800]), 1);
    }

    #[test]
    fn browser_page_result_decodes_truncates_and_encodes_exact_json() {
        let resp = format!("\"{}\"", "文".repeat(12_001));
        let out = browser_page_result_units(
            &u16s("/workspace/网页.html#section"),
            &u16s("网页"),
            &u16s(&resp),
        )
        .unwrap();
        let json = String::from_utf8(out).unwrap();
        let parsed: serde_json::Value = serde_json::from_str(&json).unwrap();
        assert_eq!(parsed["url"], "/workspace/网页.html#section");
        assert_eq!(parsed["title"], "网页");
        assert_eq!(parsed["text"].as_str().unwrap().chars().count(), 12_000);
        assert_eq!(parsed["truncated"], true);

        // `null` returns STATUS_NOT_STRING.
        assert_eq!(
            browser_page_result_units(&u16s("https://x"), &u16s(""), &u16s("  null \n")),
            Err(STATUS_NOT_STRING)
        );

        // Control chars and quotes/backslashes match kotlinx.serialization escaping.
        let esc_out = browser_page_result_units(
            &u16s("https://a/b"),
            &u16s("t\u{0007}\""),
            &u16s("\"a\\nb\\tc\\u0001\\\"\\\\/\\b\\f\\r\""),
        )
        .unwrap();
        assert_eq!(
            String::from_utf8(esc_out).unwrap(),
            r#"{"url":"https://a/b","title":"t\u0007\"","text":"a\nb\tc\u0001\"\\/\b\f\r","truncated":false}"#
        );

        // Surrogate pair split at title limit 512 falls back cleanly.
        let split_title = format!("{}😀", "a".repeat(511));
        assert_eq!(
            browser_page_result_units(&u16s("https://x"), &u16s(&split_title), &u16s("\"ok\"")),
            Err(STATUS_FALLBACK)
        );
        // Surrogate escape in response falls back cleanly.
        assert_eq!(
            browser_page_result_units(&u16s("https://x"), &u16s(""), &u16s("\"\\uD83D\\uDE00\"")),
            Err(STATUS_FALLBACK)
        );
    }

    #[test]
    fn manifest_decode_wire_handles_full_spec_and_strict_fallbacks() {
        let json = r#"{
            "schema_version": 1,
            "id": "github",
            "version": "1.2.3",
            "api_version": 1,
            "display_name": {"zh": "GitHub 搜索", "en": "GitHub"},
            "description": {"zh": "搜仓库"},
            "author": "suixing",
            "homepage": "https://example.com",
            "enabled_by_default": true,
            "unknown_extra": {"nested": [1, 2, 3]},
            "env": [{"name": "GITHUB_TOKEN", "required": true, "default_value": "abc", "secret": false, "description": "tok"}],
            "tools": [{
                "name": "repo_search",
                "description": "search",
                "parameters": {"type": "object", "properties": {"q": {"type": "string"}, "limit": {"type": "number", "default": 1.00}}},
                "risk": "medium",
                "exec": {
                    "type": "http",
                    "method": "POST",
                    "url": "https://api.github.com/q={{q}}",
                    "headers": {"Accept": "application/json"},
                    "body": "{}",
                    "timeout_seconds": 30,
                    "response": {"format": "json", "pick": "items.0", "max_chars": 4096},
                    "needs_root": false,
                    "shell": "sh"
                }
            }],
            "hooks": [{"on": "tools/pre-execute", "when": {"tool": "run_shell", "regex": "rm\\s+-rf", "min_risk": "high"}, "action": "deny", "message": "no"}],
            "context": [{"source": "template", "content": "{{time.now}}", "when": {"min_battery": 20}}],
            "triggers": [{"on": "message", "weight": 2.50}],
            "deps": [{"id": "git", "url": "https://x/y", "sha256": "deadbeef", "size_bytes": 123456789012, "install": "unzip {{src}}", "remove": "rm -rf {{plugin_dir}}"}]
        }"#;
        let wire = decode_manifest_units(&u16s(json)).unwrap();
        assert_eq!(&wire[0..4], &MAGIC_PLUGIN_MANIFEST.to_le_bytes());

        // Duplicate key -> fallback.
        let dup = r#"{"schema_version":1,"schema_version":1,"id":"a","version":"1","api_version":1,"display_name":{"zh":"a"},"description":{"zh":"b"},"tools":[]}"#;
        assert_eq!(decode_manifest_units(&u16s(dup)), Err(STATUS_FALLBACK));

        // Quoted integer -> fallback.
        let quoted_int = r#"{"schema_version":"1","id":"a","version":"1","api_version":1,"display_name":{"zh":"a"},"description":{"zh":"b"},"tools":[]}"#;
        assert_eq!(decode_manifest_units(&u16s(quoted_int)), Err(STATUS_FALLBACK));

        // Surrogate escape -> fallback.
        let surr = r#"{"schema_version":1,"id":"a","version":"\uD83D\uDE00","api_version":1,"display_name":{"zh":"a"},"description":{"zh":"b"},"tools":[]}"#;
        assert_eq!(decode_manifest_units(&u16s(surr)), Err(STATUS_FALLBACK));

        // -0.0 / float / out-of-range int / quoted bool / null non-nullable / number-for-object / trailing tokens -> fallback.
        for bad in [
            r#"{"schema_version":-0.0,"id":"a","version":"1","api_version":1,"display_name":{"zh":"a"},"description":{"zh":"b"},"tools":[]}"#,
            r#"{"schema_version":2147483648,"id":"a","version":"1","api_version":1,"display_name":{"zh":"a"},"description":{"zh":"b"},"tools":[]}"#,
            r#"{"schema_version":1,"id":"a","version":"1","api_version":1,"display_name":{"zh":"a"},"description":{"zh":"b"},"enabled_by_default":"true","tools":[]}"#,
            r#"{"schema_version":1,"id":"a","version":"1","api_version":1,"display_name":{"zh":"a"},"description":{"zh":"b"},"env":null,"tools":[]}"#,
            r#"{"schema_version":1,"id":"a","version":"1","api_version":1,"display_name":{"zh":"a"},"description":{"zh":"b"},"tools":[{"name":"t","description":"d","parameters":123,"exec":{"type":"shell","command":"ls"}}]}"#,
            r#"{"schema_version":1,"id":"a","version":"1","api_version":1,"display_name":{"zh":"a"},"description":{"zh":"b"},"tools":[]} trailing"#,
        ] {
            assert_eq!(decode_manifest_units(&u16s(bad)), Err(STATUS_FALLBACK), "{bad}");
        }
    }

    #[test]
    fn ffi_entry_points_handle_null_pointers_and_happy_paths() {
        let mut tokens = -1i32;
        assert_eq!(
            unsafe { sx_estimate_tokens_u16(ptr::null(), 1, &mut tokens) },
            STATUS_REQUEST_ERROR
        );
        assert_eq!(
            unsafe { sx_estimate_tokens_u16(ptr::null(), 0, ptr::null_mut()) },
            STATUS_REQUEST_ERROR
        );
        let sample = u16s("测试abc");
        assert_eq!(
            unsafe { sx_estimate_tokens_u16(sample.as_ptr(), sample.len(), &mut tokens) },
            STATUS_OK
        );
        assert_eq!(tokens, (2 * 110 + 3 * 39 + 99) / 100);

        let mut buf = SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        };
        let addr = u16s("https://example.com");
        let title = u16s("Title");
        let resp = u16s("\"hello\"");
        assert_eq!(
            unsafe {
                sx_browser_page_result_u16(
                    addr.as_ptr(),
                    addr.len(),
                    title.as_ptr(),
                    title.len(),
                    resp.as_ptr(),
                    resp.len(),
                    &mut buf,
                )
            },
            STATUS_OK
        );
        assert!(!buf.data.is_null() && buf.len > 0);
        unsafe { crate::sx_search_free(buf.data, buf.len) };

        assert_eq!(
            unsafe { sx_plugin_match_simple_hook_regex_u16(ptr::null(), 1, ptr::null(), 0) },
            STATUS_REQUEST_ERROR
        );
        let pat = u16s(r"\s+leading");
        let args = u16s("   leading");
        assert_eq!(
            unsafe {
                sx_plugin_match_simple_hook_regex_u16(
                    pat.as_ptr(),
                    pat.len(),
                    args.as_ptr(),
                    args.len(),
                )
            },
            1
        );
        let lookaround = u16s(r"(?=lead)leading");
        assert_eq!(
            unsafe {
                sx_plugin_match_simple_hook_regex_u16(
                    lookaround.as_ptr(),
                    lookaround.len(),
                    args.as_ptr(),
                    args.len(),
                )
            },
            STATUS_FALLBACK
        );
    }

    #[test]
    fn simple_hook_regex_matcher_parity_and_fallback() {
        assert_eq!(
            match_simple_hook_regex_u16(&u16s("protected-tail"), &u16s("xxxprotected-tail")),
            1
        );
        assert_eq!(
            match_simple_hook_regex_u16(&u16s("protected-tail"), &u16s("xxxprotected-head")),
            0
        );
        assert_eq!(
            match_simple_hook_regex_u16(&u16s(r"rm\s+-rf"), &u16s(r#"{"command":"rm   -rf /sdcard"}"#)),
            1
        );
        assert_eq!(
            match_simple_hook_regex_u16(&u16s(r"rm\s+-rf"), &u16s(r#"{"command":"rm-rf /sdcard"}"#)),
            0
        );
        assert_eq!(
            match_simple_hook_regex_u16(&u16s(r"pm\s+clear|\bmkfs\b"), &u16s("mkfs.ext4 /dev/x")),
            1
        );
        assert_eq!(
            match_simple_hook_regex_u16(&u16s(r"\bmkfs\b"), &u16s("amkfs")),
            0
        );
        assert_eq!(
            match_simple_hook_regex_u16(&u16s(""), &u16s("anything")),
            1
        );
        // General regexes run natively on linear-time Thompson NFA (`grep_regex`), immune to ReDoS.
        assert_eq!(
            match_simple_hook_regex_u16(&u16s("(a+)+b"), &u16s("aaaaab")),
            1
        );
        assert_eq!(
            match_simple_hook_regex_u16(&u16s("(a+)+b"), &u16s("aaaaaaaaaaaaaaaaaaaaaaaaaac")),
            0
        );
        assert_eq!(
            match_simple_hook_regex_u16(&u16s("secret$"), &u16s("my secret")),
            1
        );
        assert_eq!(
            match_simple_hook_regex_u16(&u16s("secret$"), &u16s("my secret\n")),
            STATUS_FALLBACK
        );
        assert_eq!(
            match_simple_hook_regex_u16(&u16s(r"rm\s+ -rf"), &u16s("rm  -rf")),
            1
        );
        assert_eq!(
            match_simple_hook_regex_u16(&u16s(r"rm\s+-[rf]+"), &u16s("rm -rf /tmp")),
            1
        );
        assert_eq!(
            match_simple_hook_regex_u16(&u16s(r"(?:curl|wget).*https?://"), &u16s("curl -s https://x")),
            1
        );
        // Invalid or lookaround/backref patterns still fall back to Java Regex cleanly.
        assert_eq!(
            match_simple_hook_regex_u16(&u16s("([unclosed"), &u16s("{}")),
            STATUS_FALLBACK
        );
        assert_eq!(
            match_simple_hook_regex_u16(&u16s("(?=foo)bar"), &u16s("foobar")),
            STATUS_FALLBACK
        );
        // `\b` with non-ASCII args falls back to Java/Android Unicode word-boundary semantics.
        assert_eq!(
            match_simple_hook_regex_u16(&u16s(r"\brm\b"), &u16s("中文rm中文")),
            STATUS_FALLBACK
        );
        assert_eq!(
            match_simple_hook_regex_u16(&u16s(r"\brm\b"), &u16s("érmé")),
            STATUS_FALLBACK
        );
        assert_eq!(
            match_simple_hook_regex_u16(&u16s(r"\brm\b"), &u16s("rm\u{0301}")),
            STATUS_FALLBACK
        );
    }
}
