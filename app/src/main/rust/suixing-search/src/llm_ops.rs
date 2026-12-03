//! Fast LLM endpoint payload helpers (model catalog, API error extraction, JSON object probe).
//! Keeps exact Kotlin formatting, whitespace, error, and compatibility fallback semantics.

use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer, java_whitespace};
use serde::de::{self, DeserializeSeed, IgnoredAny, MapAccess, SeqAccess, Visitor};
use serde_json::Value;
use std::borrow::Cow;
use std::collections::HashSet;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use std::slice;

const STATUS_COMPATIBILITY: i32 = 4;
const STATUS_EMPTY: i32 = 10;
const STATUS_MISSING_FIELD: i32 = 11;
const STATUS_NO_MODELS: i32 = 12;

const MAX_OBJECT_UNITS: usize = 1024 * 1024;
const MAX_PAYLOAD_UNITS: usize = 4 * 1024 * 1024;
const MAX_OUTPUT_BYTES: usize = 16 * 1024 * 1024;

struct DepthProbe(u8);

impl<'de> DeserializeSeed<'de> for DepthProbe {
    type Value = ();

    fn deserialize<D: serde::Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        deserializer.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for DepthProbe {
    type Value = ();

    fn expecting(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str("any valid JSON value within recursion limit")
    }

    fn visit_bool<E>(self, _: bool) -> Result<(), E> {
        Ok(())
    }
    fn visit_i64<E>(self, _: i64) -> Result<(), E> {
        Ok(())
    }
    fn visit_u64<E>(self, _: u64) -> Result<(), E> {
        Ok(())
    }
    fn visit_f64<E>(self, _: f64) -> Result<(), E> {
        Ok(())
    }
    fn visit_str<E>(self, _: &str) -> Result<(), E> {
        Ok(())
    }
    fn visit_unit<E>(self) -> Result<(), E> {
        Ok(())
    }
    fn visit_none<E>(self) -> Result<(), E> {
        Ok(())
    }

    fn visit_some<D: serde::Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        self.deserialize(deserializer)
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<(), A::Error> {
        if self.0 >= 128 {
            return Err(de::Error::custom("recursion limit exceeded"));
        }
        let next = DepthProbe(self.0 + 1);
        while seq.next_element_seed(DepthProbe(next.0))?.is_some() {}
        Ok(())
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<(), A::Error> {
        if self.0 >= 128 {
            return Err(de::Error::custom("recursion limit exceeded"));
        }
        let next = self.0 + 1;
        while map.next_key::<IgnoredAny>()?.is_some() {
            map.next_value_seed(DepthProbe(next))?;
        }
        Ok(())
    }
}

fn trim_json_ws_units(mut units: &[u16]) -> &[u16] {
    while let Some((&first, rest)) = units.split_first() {
        if matches!(first, 0x20 | 0x09 | 0x0A | 0x0D) {
            units = rest;
        } else {
            break;
        }
    }
    while let Some((&last, rest)) = units.split_last() {
        if matches!(last, 0x20 | 0x09 | 0x0A | 0x0D) {
            units = rest;
        } else {
            break;
        }
    }
    units
}

/// Returns `1` for valid strict JSON objects, `0` when the input cannot be a JSON object,
/// and `STATUS_COMPATIBILITY` (`4`) when edge cases should fall back to Kotlin.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_llm_is_json_object(input: *const u16, len: usize) -> i32 {
    if len == 0 {
        return 0;
    }
    if input.is_null() || len > MAX_OBJECT_UNITS {
        return STATUS_COMPATIBILITY;
    }
    catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: JNI pins/copies the input UTF-16 slice for the synchronous call duration.
        let units = unsafe { slice::from_raw_parts(input, len) };
        let trimmed_units = trim_json_ws_units(units);
        if trimmed_units.is_empty() {
            return 0;
        }
        if trimmed_units.iter().all(|&u| u < 0x80) {
            if trimmed_units.first() != Some(&(b'{' as u16))
                || trimmed_units.last() != Some(&(b'}' as u16))
            {
                return 0;
            }
            let mut stack = [0u8; 512];
            if trimmed_units.len() <= stack.len() {
                for (dst, &u) in stack[..trimmed_units.len()].iter_mut().zip(trimmed_units) {
                    *dst = u as u8;
                }
                let Ok(trimmed) = std::str::from_utf8(&stack[..trimmed_units.len()]) else {
                    return STATUS_COMPATIBILITY;
                };
                let mut de = serde_json::Deserializer::from_str(trimmed);
                return match DepthProbe(0).deserialize(&mut de).and_then(|()| de.end()) {
                    Ok(()) => 1,
                    Err(_) => STATUS_COMPATIBILITY,
                };
            }
            let mut buf = Vec::with_capacity(trimmed_units.len());
            buf.extend(trimmed_units.iter().map(|&u| u as u8));
            let Ok(trimmed) = std::str::from_utf8(&buf) else {
                return STATUS_COMPATIBILITY;
            };
            let mut de = serde_json::Deserializer::from_str(trimmed);
            return match DepthProbe(0).deserialize(&mut de).and_then(|()| de.end()) {
                Ok(()) => 1,
                Err(_) => STATUS_COMPATIBILITY,
            };
        }
        let Ok(trimmed) = String::from_utf16(trimmed_units) else {
            return STATUS_COMPATIBILITY;
        };
        if !trimmed.starts_with('{') || !trimmed.ends_with('}') {
            return 0;
        }
        let mut de = serde_json::Deserializer::from_str(&trimmed);
        match DepthProbe(0).deserialize(&mut de).and_then(|()| de.end()) {
            Ok(()) => 1,
            Err(_) => STATUS_COMPATIBILITY,
        }
    }))
    .unwrap_or(STATUS_COMPATIBILITY)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_llm_parse_models(
    input: *const u16,
    len: usize,
    with_details: u8,
    output: *mut SearchBuffer,
) -> i32 {
    run_utf16_op(input, len, output, |units| {
        parse_models_units(units, with_details != 0)
    })
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_llm_extract_error(
    input: *const u16,
    len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_utf16_op(input, len, output, extract_error_units)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_llm_resolve_endpoint(
    base_url: *const u16,
    base_len: usize,
    protocol: *const u16,
    protocol_len: usize,
    kind: i32,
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
    if base_len > MAX_PAYLOAD_UNITS
        || protocol_len > 256
        || (base_len != 0 && base_url.is_null())
        || (protocol_len != 0 && protocol.is_null())
    {
        return STATUS_COMPATIBILITY;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let base = if base_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(base_url, base_len) }
        };
        let proto = if protocol_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(protocol, protocol_len) }
        };
        let bytes = resolve_endpoint_units(base, proto, kind)?;
        write_bytes_buffer(bytes, output)
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_llm_friendly_http(
    code: i32,
    body: *const u16,
    body_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    run_utf16_op(body, body_len, output, |units| {
        friendly_http_units(code, units)
    })
}

#[inline]
fn write_bytes_buffer(bytes: Vec<u8>, output: *mut SearchBuffer) -> Result<(), i32> {
    if bytes.len() > MAX_OUTPUT_BYTES {
        return Err(STATUS_COMPATIBILITY);
    }
    let owned = bytes.into_boxed_slice();
    let len = owned.len();
    let data = Box::into_raw(owned) as *mut u8;
    unsafe { output.write(SearchBuffer { data, len }) };
    Ok(())
}

fn run_utf16_op<F>(input: *const u16, len: usize, output: *mut SearchBuffer, op: F) -> i32
where
    F: FnOnce(&[u16]) -> Result<Vec<u8>, i32>,
{
    if output.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    // SAFETY: Caller passed writable SearchBuffer storage for out-parameter initialization.
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        });
    }
    if len > MAX_PAYLOAD_UNITS || (len != 0 && input.is_null()) {
        return STATUS_COMPATIBILITY;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: Non-empty `len` is validated non-null above for this synchronous JNI call.
        let units = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(input, len) }
        };
        let bytes = op(units)?;
        if bytes.len() > MAX_OUTPUT_BYTES {
            return Err(STATUS_COMPATIBILITY);
        }
        let owned = bytes.into_boxed_slice();
        let len = owned.len();
        let data = Box::into_raw(owned) as *mut u8;
        // SAFETY: Output storage remains writable until return; freed later via `sx_search_free`.
        unsafe { output.write(SearchBuffer { data, len }) };
        Ok(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

fn trim_java_units(units: &[u16]) -> &[u16] {
    let start = units
        .iter()
        .position(|&unit| unit > 0x20)
        .unwrap_or(units.len());
    let end = units
        .iter()
        .rposition(|&unit| unit > 0x20)
        .map_or(start, |index| index + 1);
    &units[start..end]
}

fn is_kotlin_blank(text: &str) -> Result<bool, i32> {
    if text.is_ascii() {
        return Ok(text.bytes().all(|b| matches!(b, 0x09..=0x0d | 0x1c..=0x20)));
    }
    for ch in text.chars() {
        if ch == '\u{180e}' {
            return Err(STATUS_COMPATIBILITY);
        }
        if !java_whitespace(ch) && !ch.is_whitespace() {
            return Ok(false);
        }
    }
    Ok(true)
}

fn primitive_str(value: Option<&Value>) -> Result<Option<Cow<'_, str>>, i32> {
    match value {
        Some(Value::String(s)) => Ok(Some(Cow::Borrowed(s.as_str()))),
        Some(Value::Bool(true)) => Ok(Some(Cow::Borrowed("true"))),
        Some(Value::Bool(false)) => Ok(Some(Cow::Borrowed("false"))),
        Some(Value::Number(_)) => Err(STATUS_COMPATIBILITY),
        _ => Ok(None),
    }
}

fn non_blank_primitive(value: Option<&Value>) -> Result<Option<Cow<'_, str>>, i32> {
    let Some(text) = primitive_str(value)? else {
        return Ok(None);
    };
    if is_kotlin_blank(&text)? {
        Ok(None)
    } else {
        Ok(Some(text))
    }
}

fn positive_i32_from_value(value: Option<&Value>) -> Result<Option<i32>, i32> {
    match value {
        Some(Value::Number(num)) => {
            if let Some(int) = num.as_i64() {
                Ok((int > 0 && int <= i32::MAX as i64).then_some(int as i32))
            } else {
                Ok(None)
            }
        }
        Some(Value::String(text)) => {
            if !text.is_ascii() {
                return Err(STATUS_COMPATIBILITY);
            }
            Ok(text.parse::<i32>().ok().filter(|&v| v > 0))
        }
        _ => Ok(None),
    }
}

fn first_positive_i32(candidates: &[Option<&Value>]) -> Result<Option<i32>, i32> {
    for &candidate in candidates {
        if let Some(len) = positive_i32_from_value(candidate)? {
            return Ok(Some(len));
        }
    }
    Ok(None)
}

fn context_length_of(obj: &serde_json::Map<String, Value>) -> Result<Option<i32>, i32> {
    let top_provider_len = obj
        .get("top_provider")
        .and_then(Value::as_object)
        .and_then(|tp| tp.get("context_length"));
    first_positive_i32(&[
        obj.get("context_window"),
        obj.get("context_length"),
        top_provider_len,
        obj.get("max_context_length"),
        obj.get("max_model_len"),
        obj.get("max_input_tokens"),
    ])
}

fn max_output_tokens_of(obj: &serde_json::Map<String, Value>) -> Result<Option<i32>, i32> {
    let top_provider = obj.get("top_provider").and_then(Value::as_object);
    let top_completion = top_provider.and_then(|tp| tp.get("max_completion_tokens"));
    let top_output = top_provider.and_then(|tp| tp.get("max_output_tokens"));
    first_positive_i32(&[
        obj.get("max_output_tokens"),
        obj.get("max_completion_tokens"),
        top_completion,
        top_output,
        obj.get("output_token_limit"),
        obj.get("outputTokenLimit"),
    ])
}

fn parse_models_units(units: &[u16], with_details: bool) -> Result<Vec<u8>, i32> {
    let trimmed_units = trim_java_units(units);
    if trimmed_units.is_empty() {
        return Err(STATUS_EMPTY);
    }
    let Ok(trimmed) = String::from_utf16(trimmed_units) else {
        return Err(STATUS_COMPATIBILITY);
    };
    if !matches!(trimmed.as_bytes().first(), Some(b'{' | b'[')) {
        return Err(STATUS_COMPATIBILITY);
    }
    let Ok(root) = serde_json::from_str::<Value>(&trimmed) else {
        return Err(STATUS_COMPATIBILITY);
    };
    let array = match &root {
        Value::Array(items) => items.as_slice(),
        Value::Object(map) => map
            .get("data")
            .and_then(Value::as_array)
            .or_else(|| map.get("models").and_then(Value::as_array))
            .or_else(|| map.get("result").and_then(Value::as_array))
            .map(Vec::as_slice)
            .ok_or(STATUS_MISSING_FIELD)?,
        _ => return Err(STATUS_COMPATIBILITY),
    };

    let mut seen = HashSet::with_capacity(array.len().min(512));
    let mut models: Vec<(String, i32, i32, usize)> = Vec::with_capacity(array.len().min(512));
    let mut total_utf16 = 0usize;

    for item in array {
        match item {
            Value::Object(obj) => {
                let field = obj
                    .get("id")
                    .or_else(|| obj.get("name"))
                    .or_else(|| obj.get("model"));
                let Some(id) = non_blank_primitive(field)? else {
                    continue;
                };
                if seen.contains(id.as_ref()) {
                    continue;
                }
                let (ctx, max_out) = if with_details {
                    (
                        context_length_of(obj)?.unwrap_or(-1),
                        max_output_tokens_of(obj)?.unwrap_or(-1),
                    )
                } else {
                    (-1, -1)
                };
                let owned = id.into_owned();
                let unit_len = utf16_unit_len(&owned);
                total_utf16 = total_utf16.saturating_add(unit_len);
                seen.insert(owned.clone());
                models.push((owned, ctx, max_out, unit_len));
            }
            primitive => {
                let Some(id) = non_blank_primitive(Some(primitive))? else {
                    continue;
                };
                if seen.contains(id.as_ref()) {
                    continue;
                }
                let owned = id.into_owned();
                let unit_len = utf16_unit_len(&owned);
                total_utf16 = total_utf16.saturating_add(unit_len);
                seen.insert(owned.clone());
                models.push((owned, -1, -1, unit_len));
            }
        }
    }

    if models.is_empty() {
        return Err(STATUS_NO_MODELS);
    }

    let per_entry_header = if with_details { 12usize } else { 8usize };
    let byte_len = 4usize
        .checked_add(models.len().saturating_mul(per_entry_header))
        .and_then(|n| n.checked_add(total_utf16.saturating_mul(2)))
        .ok_or(STATUS_COMPATIBILITY)?;
    if byte_len > MAX_OUTPUT_BYTES {
        return Err(STATUS_COMPATIBILITY);
    }

    let mut out = Vec::with_capacity(byte_len);
    out.extend_from_slice(&(models.len() as u32).to_le_bytes());
    for (id, ctx, max_out, unit_len) in models {
        out.extend_from_slice(&ctx.to_le_bytes());
        if with_details {
            out.extend_from_slice(&max_out.to_le_bytes());
        }
        out.extend_from_slice(&(unit_len as u32).to_le_bytes());
        push_utf16_str(&mut out, &id);
    }
    Ok(out)
}

fn extract_error_units(units: &[u16]) -> Result<Vec<u8>, i32> {
    let trimmed_units = trim_java_units(units);
    if trimmed_units.is_empty() {
        return Ok(Vec::new());
    }
    if let Ok(trimmed) = String::from_utf16(trimmed_units)
        && trimmed.as_bytes().first() == Some(&b'{')
        && let Ok(Value::Object(parsed)) = serde_json::from_str::<Value>(&trimmed)
    {
        let error = parsed.get("error");
        let message = match error {
            Some(Value::Object(envelope)) => non_blank_primitive(envelope.get("message"))?,
            other => non_blank_primitive(other)?,
        }
        .or(non_blank_primitive(parsed.get("message"))?)
        .or(non_blank_primitive(parsed.get("detail"))?)
        .or(non_blank_primitive(parsed.get("msg"))?);

        if let Some(message) = message {
            let mut out_units = Vec::with_capacity(384);
            for unit in message.encode_utf16().take(300) {
                out_units.extend_from_slice(&unit.to_le_bytes());
            }
            if let Some(Value::Object(envelope)) = error {
                if let Some(param) = non_blank_primitive(envelope.get("param"))? {
                    push_utf16_str(&mut out_units, "；param=");
                    push_utf16_str(&mut out_units, &param);
                }
                if let Some(code) = non_blank_primitive(envelope.get("code"))? {
                    push_utf16_str(&mut out_units, "；code=");
                    push_utf16_str(&mut out_units, &code);
                }
            }
            return Ok(out_units);
        }
    }

    let prefix = &trimmed_units[..trimmed_units.len().min(200)];
    let mut collapsed = Vec::with_capacity(prefix.len() * 2);
    let mut in_space = false;
    for &unit in prefix {
        if matches!(unit, 0x20 | 0x09..=0x0d) {
            if !in_space {
                collapsed.extend_from_slice(&0x0020u16.to_le_bytes());
                in_space = true;
            }
        } else {
            in_space = false;
            collapsed.extend_from_slice(&unit.to_le_bytes());
        }
    }
    Ok(collapsed)
}

fn utf16_unit_len(s: &str) -> usize {
    if s.is_ascii() {
        s.len()
    } else {
        s.encode_utf16().count()
    }
}

fn push_utf16_str(out: &mut Vec<u8>, s: &str) {
    if s.is_ascii() {
        let start = out.len();
        out.resize(start + s.len() * 2, 0);
        for (dst, &b) in out[start..].chunks_exact_mut(2).zip(s.as_bytes()) {
            dst[0] = b;
        }
        return;
    }
    for unit in s.encode_utf16() {
        out.extend_from_slice(&unit.to_le_bytes());
    }
}

#[inline]
fn push_u16_slice(out: &mut Vec<u8>, units: &[u16]) {
    let start = out.len();
    out.resize(start + units.len() * 2, 0);
    for (dst, &u) in out[start..].chunks_exact_mut(2).zip(units) {
        dst.copy_from_slice(&u.to_le_bytes());
    }
}

#[inline]
fn trim_kotlin_units(mut units: &[u16]) -> Result<&[u16], i32> {
    while let Some((&first, rest)) = units.split_first() {
        if first == 0x180e || (0xd800..=0xdfff).contains(&first) {
            if first == 0x180e {
                return Err(STATUS_COMPATIBILITY);
            }
            break;
        }
        if first <= 0x20 {
            if matches!(first, 0x09..=0x0d | 0x1c..=0x20) {
                units = rest;
                continue;
            }
            break;
        }
        if char::from_u32(u32::from(first)).is_some_and(java_whitespace) {
            units = rest;
        } else {
            break;
        }
    }
    while let Some((&last, rest)) = units.split_last() {
        if last == 0x180e {
            return Err(STATUS_COMPATIBILITY);
        }
        if last <= 0x20 {
            if matches!(last, 0x09..=0x0d | 0x1c..=0x20) {
                units = rest;
                continue;
            }
            break;
        }
        if char::from_u32(u32::from(last)).is_some_and(java_whitespace) {
            units = rest;
        } else {
            break;
        }
    }
    Ok(units)
}

#[inline]
fn ends_with_ascii_u16(units: &[u16], suffix: &[u8]) -> bool {
    units.len() >= suffix.len()
        && units[units.len() - suffix.len()..]
            .iter()
            .zip(suffix)
            .all(|(&u, &b)| u == u16::from(b))
}

#[inline]
fn eq_ascii_u16(units: &[u16], ascii: &[u8]) -> bool {
    units.len() == ascii.len() && ends_with_ascii_u16(units, ascii)
}

pub(crate) fn resolve_endpoint_units(
    base_url: &[u16],
    protocol: &[u16],
    kind: i32,
) -> Result<Vec<u8>, i32> {
    if kind != 0 && kind != 1 {
        return Err(STATUS_REQUEST_ERROR);
    }
    let mut trimmed = trim_kotlin_units(base_url)?;
    while let Some((&last, rest)) = trimmed.split_last() {
        if last == u16::from(b'/') {
            trimmed = rest;
        } else {
            break;
        }
    }
    if trimmed.is_empty() {
        return Err(STATUS_EMPTY);
    }
    let is_anthropic = eq_ascii_u16(protocol, b"anthropic");
    let is_responses = eq_ascii_u16(protocol, b"openai-responses");

    let (base_slice, suffix): (&[u16], &[u8]) = if kind == 0 {
        if is_anthropic {
            if ends_with_ascii_u16(trimmed, b"/messages") {
                (trimmed, b"")
            } else if ends_with_ascii_u16(trimmed, b"/v1") {
                (trimmed, b"/messages")
            } else {
                (trimmed, b"/v1/messages")
            }
        } else if is_responses {
            if ends_with_ascii_u16(trimmed, b"/responses") {
                (trimmed, b"")
            } else {
                (trimmed, b"/responses")
            }
        } else if ends_with_ascii_u16(trimmed, b"/chat/completions") {
            (trimmed, b"")
        } else {
            (trimmed, b"/chat/completions")
        }
    } else if is_anthropic {
        if ends_with_ascii_u16(trimmed, b"/messages") {
            (&trimmed[..trimmed.len() - b"/messages".len()], b"/models")
        } else if ends_with_ascii_u16(trimmed, b"/v1") {
            (trimmed, b"/models")
        } else {
            (trimmed, b"/v1/models")
        }
    } else if ends_with_ascii_u16(trimmed, b"/models") {
        (trimmed, b"")
    } else if ends_with_ascii_u16(trimmed, b"/chat/completions") {
        (
            &trimmed[..trimmed.len() - b"/chat/completions".len()],
            b"/models",
        )
    } else if ends_with_ascii_u16(trimmed, b"/responses") {
        (&trimmed[..trimmed.len() - b"/responses".len()], b"/models")
    } else {
        (trimmed, b"/models")
    };

    let mut out = Vec::with_capacity((base_slice.len() + suffix.len()) * 2);
    push_u16_slice(&mut out, base_slice);
    push_utf16_str(&mut out, std::str::from_utf8(suffix).unwrap_or(""));
    Ok(out)
}

pub(crate) fn friendly_http_units(code: i32, body_units: &[u16]) -> Result<Vec<u8>, i32> {
    let hint = match code {
        400 => "服务器说请求格式不对",
        401 => "API Key 不对或已失效",
        403 => "服务器拒绝了这个 Key（可能是地区或权限限制）",
        404 => "路径不对：接口地址要以 /v1 结尾，而不是完整的 /chat/completions",
        408 => "服务器等超时了",
        413 => "请求体太大（多半是截图太多）",
        429 => "请求太频繁或额度用完，稍后再试",
        500..=599 => "服务器内部出错",
        _ => "请求失败",
    };
    let detail_bytes = extract_error_units(body_units)?;
    let detail_non_blank = detail_bytes.chunks_exact(2).any(|c| {
        let u = u16::from_le_bytes([c[0], c[1]]);
        char::from_u32(u32::from(u)).is_none_or(|ch| !java_whitespace(ch))
    });

    let mut code_buf = [0u8; 16];
    let code_bytes = format_i32_ascii(code, &mut code_buf);
    let mut out = Vec::with_capacity(128 + detail_bytes.len());
    push_utf16_str(&mut out, hint);
    push_utf16_str(&mut out, "（HTTP ");
    for &b in code_bytes {
        out.extend_from_slice(&u16::from(b).to_le_bytes());
    }
    push_utf16_str(&mut out, "）");
    if detail_non_blank {
        push_utf16_str(&mut out, "：");
        out.extend_from_slice(&detail_bytes);
    }
    Ok(out)
}

#[inline]
fn format_i32_ascii(value: i32, buf: &mut [u8; 16]) -> &[u8] {
    let neg = value < 0;
    let mut rem = value.unsigned_abs();
    let mut pos = buf.len();
    if rem == 0 {
        pos -= 1;
        buf[pos] = b'0';
    } else {
        while rem > 0 {
            pos -= 1;
            buf[pos] = b'0' + (rem % 10) as u8;
            rem /= 10;
        }
    }
    if neg {
        pos -= 1;
        buf[pos] = b'-';
    }
    &buf[pos..]
}

#[cfg(test)]
mod tests {
    use super::*;

    fn to_units(s: &str) -> Vec<u16> {
        s.encode_utf16().collect()
    }

    fn decode_models_blob(bytes: &[u8]) -> Vec<(String, i32, i32)> {
        let count = u32::from_le_bytes(bytes[0..4].try_into().unwrap()) as usize;
        let mut at = 4usize;
        let mut out = Vec::with_capacity(count);
        for _ in 0..count {
            let ctx = i32::from_le_bytes(bytes[at..at + 4].try_into().unwrap());
            at += 4;
            let max_out = i32::from_le_bytes(bytes[at..at + 4].try_into().unwrap());
            at += 4;
            let len = u32::from_le_bytes(bytes[at..at + 4].try_into().unwrap()) as usize;
            at += 4;
            let units: Vec<u16> = (0..len)
                .map(|i| u16::from_le_bytes(bytes[at + i * 2..at + i * 2 + 2].try_into().unwrap()))
                .collect();
            at += len * 2;
            out.push((String::from_utf16(&units).unwrap(), ctx, max_out));
        }
        assert_eq!(at, bytes.len());
        out
    }

    fn decode_utf16(bytes: &[u8]) -> String {
        let units: Vec<u16> = bytes
            .chunks_exact(2)
            .map(|c| u16::from_le_bytes([c[0], c[1]]))
            .collect();
        String::from_utf16(&units).unwrap()
    }

    #[test]
    fn parses_model_details_and_dedups_matching_kotlin_rules() {
        let json = r#"{
            "data": [
                {"id": "gpt-4o", "context_window": 128000},
                {"id": "gpt-4o", "context_window": 64000},
                {"id": null, "name": "skip-null-id"},
                {"name": "claude-3", "top_provider": {"context_length": "200000", "max_completion_tokens": 64000}},
                {"model": "float-ctx", "context_window": 8192.0, "max_input_tokens": 4096, "max_output_tokens": 16384},
                {"id": "zero-ctx", "max_model_len": 0, "output_token_limit": 32000},
                "bare-model"
            ]
        }"#;
        let bytes = parse_models_units(&to_units(json), true).unwrap();
        let parsed = decode_models_blob(&bytes);
        assert_eq!(
            parsed,
            vec![
                ("gpt-4o".into(), 128000, -1),
                ("claude-3".into(), 200000, 64000),
                ("float-ctx".into(), 4096, 16384),
                ("zero-ctx".into(), -1, 32000),
                ("bare-model".into(), -1, -1),
            ]
        );
    }

    #[test]
    fn extracts_api_error_envelope_and_collapses_non_json_whitespace() {
        let json = r#"{"error":{"message":"Invalid request parameters","param":"reasoning_effort","code":"unsupported_parameter"}}"#;
        let msg = decode_utf16(&extract_error_units(&to_units(json)).unwrap());
        assert_eq!(
            msg,
            "Invalid request parameters；param=reasoning_effort；code=unsupported_parameter"
        );

        let raw = "  upstream\n\t error \u{00a0}  502   ";
        let plain = decode_utf16(&extract_error_units(&to_units(raw)).unwrap());
        assert_eq!(plain, "upstream error \u{00a0} 502");
    }

    #[test]
    fn checks_json_object_fast_and_safely() {
        fn ref_is_obj(units: &[u16]) -> i32 {
            if units.is_empty() {
                return 0;
            }
            let Ok(payload) = String::from_utf16(units) else {
                return STATUS_COMPATIBILITY;
            };
            let trimmed = payload.trim_matches(|ch| matches!(ch, ' ' | '\t' | '\n' | '\r'));
            if !trimmed.starts_with('{') || !trimmed.ends_with('}') {
                return 0;
            }
            match serde_json::from_str::<Value>(trimmed) {
                Ok(Value::Object(_)) => 1,
                Ok(_) => 0,
                Err(_) => STATUS_COMPATIBILITY,
            }
        }

        let cases = [
            "",
            "   \t\n\r ",
            "{}",
            r#"  {"path":"/a","offset":1}  "#,
            r#"{"a":1,"a":2}"#,
            r#"{"big":1e99999,"neg":-0.0,"u":"\u4e2d\u6587😀"}"#,
            "{}{}",
            "{bad}",
            r#"{"unterminated":1"#,
            "[1, 2]",
            "hello",
            " \u{00a0}{}",
        ];
        for s in cases {
            let u = to_units(s);
            assert_eq!(
                unsafe { sx_llm_is_json_object(u.as_ptr(), u.len()) },
                ref_is_obj(&u),
                "case={s:?}"
            );
        }

        // Unpaired UTF-16 surrogates (inside `{...}` and plain text) and deep recursion past limit.
        let bad_surrogate = [b'{' as u16, 0xD800, b'}' as u16];
        assert_eq!(
            unsafe { sx_llm_is_json_object(bad_surrogate.as_ptr(), bad_surrogate.len()) },
            ref_is_obj(&bad_surrogate)
        );
        let bad_plain = [b'h' as u16, 0xD800, b'i' as u16];
        assert_eq!(
            unsafe { sx_llm_is_json_object(bad_plain.as_ptr(), bad_plain.len()) },
            ref_is_obj(&bad_plain)
        );
        for depth in [125usize, 126, 127, 128, 129, 130, 160] {
            let deep = to_units(&format!(
                "{}0{}",
                r#"{"a":"#.repeat(depth),
                "}".repeat(depth)
            ));
            assert_eq!(
                unsafe { sx_llm_is_json_object(deep.as_ptr(), deep.len()) },
                ref_is_obj(&deep),
                "depth={depth}"
            );
        }
    }

    #[test]
    fn resolves_endpoints_and_formats_friendly_http() {
        let ep = |base: &str, proto: &str, kind: i32| -> Result<String, i32> {
            resolve_endpoint_units(&to_units(base), &to_units(proto), kind)
                .map(|b| decode_utf16(&b))
        };
        assert_eq!(
            ep("  https://api.example.com/v1/ ", "openai", 0),
            Ok("https://api.example.com/v1/chat/completions".into())
        );
        assert_eq!(
            ep("https://api.example.com/v1/chat/completions/", "openai", 0),
            Ok("https://api.example.com/v1/chat/completions".into())
        );
        assert_eq!(
            ep("https://api.example.com", "anthropic", 0),
            Ok("https://api.example.com/v1/messages".into())
        );
        assert_eq!(
            ep("https://api.example.com/v1/", "anthropic", 0),
            Ok("https://api.example.com/v1/messages".into())
        );
        assert_eq!(
            ep("https://api.example.com/v1/messages", "anthropic", 1),
            Ok("https://api.example.com/v1/models".into())
        );
        assert_eq!(
            ep(
                "https://api.example.com/v1/responses/",
                "openai-responses",
                1
            ),
            Ok("https://api.example.com/v1/models".into())
        );
        assert_eq!(ep("  ///  ", "openai", 0), Err(STATUS_EMPTY));

        let msg_429 = decode_utf16(
            &friendly_http_units(429, &to_units(r#"{"error":{"message":"slow down"}}"#)).unwrap(),
        );
        assert_eq!(
            msg_429,
            "请求太频繁或额度用完，稍后再试（HTTP 429）：slow down"
        );
        let msg_401_blank = decode_utf16(&friendly_http_units(401, &to_units("   ")).unwrap());
        assert_eq!(msg_401_blank, "API Key 不对或已失效（HTTP 401）");
    }
}
