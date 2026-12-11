//! Zero-DOM streaming wire encoder for OpenAI Chat Completions, Anthropic Messages,
//! and OpenAI Responses requests.
//!
//! Reads a compact binary descriptor plus a borrowed JVM String pool (one `jstring` at a time),
//! measures exact `(byte_len, char_len)` and streams 32 KiB UTF-8 JSON chunks with exact
//! Kotlin `JsonPrimitive` / `JsonStreamingBody` parity.

use crate::json_encode::Write;
use crate::{STATUS_CANCELLED, STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR};
use serde_json::Value;
use std::collections::HashSet;
use std::ffi::c_void;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::slice;

const MAGIC: u32 = 0x3152_4C53; // "SLR1"
const COMPATIBILITY: i32 = 4;
const CALLBACK_FAILED: i32 = 5;

const HEADER_BYTES: usize = 40;
const MAX_DESCRIPTOR: usize = 4 * 1024 * 1024;
const MAX_STRINGS: usize = 131_072;
const MAX_MESSAGES: usize = 65_536;
const MAX_TOOLS: usize = 4_096;
const MAX_IMAGES_PER_MSG: usize = 4_096;
const MAX_CALLS_PER_MSG: usize = 4_096;
const MAX_JSON_DEPTH: usize = 128;
const DEFAULT_ANTHROPIC_MAX_TOKENS: i32 = 4096;
const NONE_IDX: u32 = u32::MAX;
const CHUNK: usize = 32 * 1024;

const PROTO_OPENAI: u8 = 0;
const PROTO_ANTHROPIC: u8 = 1;
const PROTO_RESPONSES: u8 = 2;

const FLAG_SEND_TEMPERATURE: u8 = 1 << 0;
const FLAG_SEND_TOP_P: u8 = 1 << 1;
const FLAG_HAS_REASONING_EFFORT: u8 = 1 << 2;
const FLAGS_KNOWN_MASK: u8 = FLAG_SEND_TEMPERATURE | FLAG_SEND_TOP_P | FLAG_HAS_REASONING_EFFORT;

const ROLE_SYSTEM: u8 = 0;
const ROLE_USER: u8 = 1;
const ROLE_ASSISTANT: u8 = 2;
const ROLE_TOOL: u8 = 3;
const ROLE_CUSTOM: u8 = 4;

const MSG_FLAG_TEXT_NON_EMPTY: u8 = 1 << 0;
const MSG_FLAG_TEXT_NON_BLANK: u8 = 1 << 1;
const MSG_FLAG_HAS_TOOL_CALL_ID: u8 = 1 << 2;
const MSG_FLAGS_KNOWN_MASK: u8 =
    MSG_FLAG_TEXT_NON_EMPTY | MSG_FLAG_TEXT_NON_BLANK | MSG_FLAG_HAS_TOOL_CALL_ID;

type Consume = unsafe extern "C" fn(*mut c_void, *const u16, usize) -> i32;
type Resolve = unsafe extern "C" fn(*mut c_void, u32, Consume, *mut c_void) -> i32;

const ESCAPE_LUT: [u8; 128] = {
    let mut lut = [0u8; 128];
    let mut i = 0usize;
    while i < 32 {
        lut[i] = 1;
        i += 1;
    }
    lut[8] = b'b';
    lut[9] = b't';
    lut[10] = b'n';
    lut[12] = b'f';
    lut[13] = b'r';
    lut[34] = b'"';
    lut[92] = b'\\';
    lut
};
const HEX: &[u8; 16] = b"0123456789abcdef";

#[inline(always)]
fn is_plain_ascii<const ESCAPING: bool>(unit: u16) -> bool {
    if ESCAPING {
        (32..128).contains(&unit) && unit != 34 && unit != 92
    } else {
        unit < 128
    }
}

/// Exact Kotlin `Char.isWhitespace()` (`Character.isWhitespace(c) || Character.isSpaceChar(c)`)
/// check for BMP code units. Returns `Err(COMPATIBILITY)` on U+180E whose classification varies
/// across Unicode versions.
#[inline]
fn is_kotlin_char_whitespace(unit: u16) -> Result<bool, i32> {
    if unit == 0x180E {
        return Err(COMPATIBILITY);
    }
    Ok(matches!(
        unit,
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
    ))
}

#[inline(always)]
fn read_u32_le(bytes: &[u8]) -> u32 {
    u32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]])
}

struct Cursor<'a> {
    rest: &'a [u8],
}

impl<'a> Cursor<'a> {
    #[inline(always)]
    fn u8(&mut self) -> Result<u8, i32> {
        let (&v, tail) = self.rest.split_first().ok_or(STATUS_REQUEST_ERROR)?;
        self.rest = tail;
        Ok(v)
    }

    #[inline(always)]
    fn u16(&mut self) -> Result<u16, i32> {
        if self.rest.len() < 2 {
            return Err(STATUS_REQUEST_ERROR);
        }
        let (head, tail) = self.rest.split_at(2);
        self.rest = tail;
        Ok(u16::from_le_bytes([head[0], head[1]]))
    }

    #[inline(always)]
    fn u32(&mut self) -> Result<u32, i32> {
        if self.rest.len() < 4 {
            return Err(STATUS_REQUEST_ERROR);
        }
        let (head, tail) = self.rest.split_at(4);
        self.rest = tail;
        Ok(read_u32_le(head))
    }

    #[inline(always)]
    fn i32(&mut self) -> Result<i32, i32> {
        Ok(self.u32()? as i32)
    }

    #[inline(always)]
    fn string_ref(&mut self, pool: u32) -> Result<u32, i32> {
        let idx = self.u32()?;
        if idx >= pool {
            return Err(STATUS_REQUEST_ERROR);
        }
        Ok(idx)
    }

    #[inline(always)]
    fn opt_string_ref(&mut self, pool: u32, present: bool) -> Result<u32, i32> {
        let idx = self.u32()?;
        if present {
            if idx >= pool {
                return Err(STATUS_REQUEST_ERROR);
            }
        } else if idx != NONE_IDX {
            return Err(STATUS_REQUEST_ERROR);
        }
        Ok(idx)
    }

    #[inline(always)]
    fn take_bytes(&mut self, count: usize) -> Result<&'a [u8], i32> {
        if self.rest.len() < count {
            return Err(STATUS_REQUEST_ERROR);
        }
        let (head, tail) = self.rest.split_at(count);
        self.rest = tail;
        Ok(head)
    }
}

struct MessageDesc<'a> {
    role_kind: u8,
    msg_flags: u8,
    role_idx: u32,
    text_idx: u32,
    tool_call_id_idx: u32,
    images_bytes: &'a [u8],     // image_count * 4 bytes (u32 LE pool indices)
    tool_calls_bytes: &'a [u8], // tool_call_count * 12 bytes (id, name, args u32 LE)
}

impl<'a> MessageDesc<'a> {
    #[inline(always)]
    fn text_non_empty(&self) -> bool {
        self.msg_flags & MSG_FLAG_TEXT_NON_EMPTY != 0
    }

    #[inline(always)]
    fn text_non_blank(&self) -> bool {
        self.msg_flags & MSG_FLAG_TEXT_NON_BLANK != 0
    }

    #[inline(always)]
    fn has_tool_call_id(&self) -> bool {
        self.msg_flags & MSG_FLAG_HAS_TOOL_CALL_ID != 0
    }

    #[inline(always)]
    fn image_count(&self) -> usize {
        self.images_bytes.len() / 4
    }

    #[inline(always)]
    fn tool_call_count(&self) -> usize {
        self.tool_calls_bytes.len() / 12
    }

    #[inline(always)]
    fn images(&self) -> impl Iterator<Item = u32> + 'a {
        self.images_bytes.chunks_exact(4).map(read_u32_le)
    }

    #[inline(always)]
    fn tool_calls(&self) -> impl Iterator<Item = (u32, u32, u32)> + 'a {
        self.tool_calls_bytes.chunks_exact(12).map(|chunk| {
            (
                read_u32_le(&chunk[0..4]),
                read_u32_le(&chunk[4..8]),
                read_u32_le(&chunk[8..12]),
            )
        })
    }
}

struct RequestDesc<'a> {
    protocol: u8,
    flags: u8,
    model_idx: u32,
    max_tokens: i32,
    temperature_idx: u32,
    top_p_idx: u32,
    reasoning_effort_idx: u32,
    tools_bytes: &'a [u8], // tool_count * 4 bytes (u32 LE pool indices)
    messages: Vec<MessageDesc<'a>>,
}

impl<'a> RequestDesc<'a> {
    #[inline(always)]
    fn send_temperature(&self) -> bool {
        self.flags & FLAG_SEND_TEMPERATURE != 0
    }

    #[inline(always)]
    fn send_top_p(&self) -> bool {
        self.flags & FLAG_SEND_TOP_P != 0
    }

    #[inline(always)]
    fn has_reasoning_effort(&self) -> bool {
        self.flags & FLAG_HAS_REASONING_EFFORT != 0
    }

    #[inline(always)]
    fn tool_count(&self) -> usize {
        self.tools_bytes.len() / 4
    }

    #[inline(always)]
    fn tools(&self) -> impl Iterator<Item = u32> + 'a {
        self.tools_bytes.chunks_exact(4).map(read_u32_le)
    }
}

fn parse_descriptor<'a>(bytes: &'a [u8], pool_count: u32) -> Result<RequestDesc<'a>, i32> {
    if bytes.len() > MAX_DESCRIPTOR || (pool_count as usize) > MAX_STRINGS {
        return Err(COMPATIBILITY);
    }
    if bytes.len() < HEADER_BYTES {
        return Err(STATUS_REQUEST_ERROR);
    }
    let mut cursor = Cursor { rest: bytes };
    if cursor.u32()? != MAGIC || cursor.u32()? != pool_count {
        return Err(STATUS_REQUEST_ERROR);
    }
    let protocol = cursor.u8()?;
    if protocol > PROTO_RESPONSES {
        return Err(STATUS_REQUEST_ERROR);
    }
    let flags = cursor.u8()?;
    if flags & !FLAGS_KNOWN_MASK != 0 {
        return Err(STATUS_REQUEST_ERROR);
    }
    if cursor.u16()? != 0 {
        return Err(STATUS_REQUEST_ERROR);
    }
    let model_idx = cursor.string_ref(pool_count)?;
    let max_tokens = cursor.i32()?;
    let temperature_idx = cursor.opt_string_ref(pool_count, flags & FLAG_SEND_TEMPERATURE != 0)?;
    let top_p_idx = cursor.opt_string_ref(pool_count, flags & FLAG_SEND_TOP_P != 0)?;
    let reasoning_effort_idx =
        cursor.opt_string_ref(pool_count, flags & FLAG_HAS_REASONING_EFFORT != 0)?;
    let tool_count = cursor.u32()? as usize;
    if tool_count > MAX_TOOLS {
        return Err(COMPATIBILITY);
    }
    let message_count = cursor.u32()? as usize;
    if message_count > MAX_MESSAGES {
        return Err(COMPATIBILITY);
    }

    let tools_byte_len = tool_count.checked_mul(4).ok_or(STATUS_REQUEST_ERROR)?;
    let tools_bytes = cursor.take_bytes(tools_byte_len)?;
    for chunk in tools_bytes.chunks_exact(4) {
        if read_u32_le(chunk) >= pool_count {
            return Err(STATUS_REQUEST_ERROR);
        }
    }

    let mut messages = Vec::with_capacity(message_count);
    for _ in 0..message_count {
        let role_kind = cursor.u8()?;
        if role_kind > ROLE_CUSTOM {
            return Err(STATUS_REQUEST_ERROR);
        }
        let msg_flags = cursor.u8()?;
        if msg_flags & !MSG_FLAGS_KNOWN_MASK != 0 {
            return Err(STATUS_REQUEST_ERROR);
        }
        if cursor.u16()? != 0 {
            return Err(STATUS_REQUEST_ERROR);
        }
        let role_idx = cursor.opt_string_ref(pool_count, role_kind == ROLE_CUSTOM)?;
        let text_idx =
            cursor.opt_string_ref(pool_count, msg_flags & MSG_FLAG_TEXT_NON_EMPTY != 0)?;
        let tool_call_id_idx =
            cursor.opt_string_ref(pool_count, msg_flags & MSG_FLAG_HAS_TOOL_CALL_ID != 0)?;
        let image_count = cursor.u32()? as usize;
        if image_count > MAX_IMAGES_PER_MSG {
            return Err(COMPATIBILITY);
        }
        let tool_call_count = cursor.u32()? as usize;
        if tool_call_count > MAX_CALLS_PER_MSG {
            return Err(COMPATIBILITY);
        }

        let images_byte_len = image_count.checked_mul(4).ok_or(STATUS_REQUEST_ERROR)?;
        let images_bytes = cursor.take_bytes(images_byte_len)?;
        for chunk in images_bytes.chunks_exact(4) {
            if read_u32_le(chunk) >= pool_count {
                return Err(STATUS_REQUEST_ERROR);
            }
        }

        let calls_byte_len = tool_call_count
            .checked_mul(12)
            .ok_or(STATUS_REQUEST_ERROR)?;
        let tool_calls_bytes = cursor.take_bytes(calls_byte_len)?;
        for chunk in tool_calls_bytes.chunks_exact(12) {
            if read_u32_le(&chunk[0..4]) >= pool_count
                || read_u32_le(&chunk[4..8]) >= pool_count
                || read_u32_le(&chunk[8..12]) >= pool_count
            {
                return Err(STATUS_REQUEST_ERROR);
            }
        }

        messages.push(MessageDesc {
            role_kind,
            msg_flags,
            role_idx,
            text_idx,
            tool_call_id_idx,
            images_bytes,
            tool_calls_bytes,
        });
    }

    if !cursor.rest.is_empty() {
        return Err(STATUS_REQUEST_ERROR);
    }

    Ok(RequestDesc {
        protocol,
        flags,
        model_idx,
        max_tokens,
        temperature_idx,
        top_p_idx,
        reasoning_effort_idx,
        tools_bytes,
        messages,
    })
}

trait JsonSink {
    fn ascii(&mut self, byte: u8) -> Result<(), i32>;
    fn ascii_bytes(&mut self, bytes: &[u8]) -> Result<(), i32>;
    fn string(&mut self, units: &[u16], quoted: bool, escaping: bool) -> Result<(), i32>;
    fn utf8_escaped_str(&mut self, text: &str) -> Result<(), i32>;

    fn i32_decimal(&mut self, value: i32) -> Result<(), i32> {
        let mut buf = [0u8; 16];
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
        self.ascii_bytes(&buf[pos..])
    }
}

struct MeasureCounter {
    bytes: u64,
    chars: u64,
}

impl MeasureCounter {
    #[inline(always)]
    fn add(&mut self, bytes: u64, chars: u64) -> Result<(), i32> {
        self.bytes = self.bytes.checked_add(bytes).ok_or(STATUS_REQUEST_ERROR)?;
        self.chars = self.chars.checked_add(chars).ok_or(STATUS_REQUEST_ERROR)?;
        Ok(())
    }

    fn count_string<const ESCAPING: bool>(
        &mut self,
        units: &[u16],
        quoted: bool,
    ) -> Result<(), i32> {
        let mut extra_bytes = if quoted { 2u64 } else { 0u64 };
        let mut extra_chars = extra_bytes;
        let len = units.len();
        let mut index = 0usize;

        while index < len {
            let start = index;
            while index + 4 <= len
                && is_plain_ascii::<ESCAPING>(units[index])
                && is_plain_ascii::<ESCAPING>(units[index + 1])
                && is_plain_ascii::<ESCAPING>(units[index + 2])
                && is_plain_ascii::<ESCAPING>(units[index + 3])
            {
                index += 4;
            }
            while index < len && is_plain_ascii::<ESCAPING>(units[index]) {
                index += 1;
            }
            if index > start {
                let run = (index - start) as u64;
                extra_bytes = extra_bytes.checked_add(run).ok_or(STATUS_REQUEST_ERROR)?;
                extra_chars = extra_chars.checked_add(run).ok_or(STATUS_REQUEST_ERROR)?;
                continue;
            }

            let unit = units[index];
            if ESCAPING && unit < 128 {
                let n = if ESCAPE_LUT[unit as usize] > 1 {
                    2u64
                } else {
                    6u64
                };
                extra_bytes = extra_bytes.checked_add(n).ok_or(STATUS_REQUEST_ERROR)?;
                extra_chars = extra_chars.checked_add(n).ok_or(STATUS_REQUEST_ERROR)?;
                index += 1;
            } else if (0xD800..=0xDBFF).contains(&unit) {
                if index + 1 < len && (0xDC00..=0xDFFF).contains(&units[index + 1]) {
                    extra_bytes = extra_bytes.checked_add(4).ok_or(STATUS_REQUEST_ERROR)?;
                    extra_chars = extra_chars.checked_add(2).ok_or(STATUS_REQUEST_ERROR)?;
                    index += 2;
                } else {
                    extra_bytes = extra_bytes.checked_add(1).ok_or(STATUS_REQUEST_ERROR)?;
                    extra_chars = extra_chars.checked_add(1).ok_or(STATUS_REQUEST_ERROR)?;
                    index += 1;
                }
            } else if (0xDC00..=0xDFFF).contains(&unit) {
                extra_bytes = extra_bytes.checked_add(1).ok_or(STATUS_REQUEST_ERROR)?;
                extra_chars = extra_chars.checked_add(1).ok_or(STATUS_REQUEST_ERROR)?;
                index += 1;
            } else if unit < 0x0800 {
                extra_bytes = extra_bytes.checked_add(2).ok_or(STATUS_REQUEST_ERROR)?;
                extra_chars = extra_chars.checked_add(1).ok_or(STATUS_REQUEST_ERROR)?;
                index += 1;
            } else {
                extra_bytes = extra_bytes.checked_add(3).ok_or(STATUS_REQUEST_ERROR)?;
                extra_chars = extra_chars.checked_add(1).ok_or(STATUS_REQUEST_ERROR)?;
                index += 1;
            }
        }

        self.add(extra_bytes, extra_chars)
    }
}

impl JsonSink for MeasureCounter {
    #[inline(always)]
    fn ascii(&mut self, _byte: u8) -> Result<(), i32> {
        self.add(1, 1)
    }

    #[inline(always)]
    fn ascii_bytes(&mut self, bytes: &[u8]) -> Result<(), i32> {
        let len = bytes.len() as u64;
        self.add(len, len)
    }

    #[inline(always)]
    fn string(&mut self, units: &[u16], quoted: bool, escaping: bool) -> Result<(), i32> {
        if escaping {
            self.count_string::<true>(units, quoted)
        } else {
            self.count_string::<false>(units, quoted)
        }
    }

    fn utf8_escaped_str(&mut self, text: &str) -> Result<(), i32> {
        let mut extra_bytes = 2u64; // quotes
        let mut extra_chars = 2u64;
        for ch in text.chars() {
            let cp = ch as u32;
            if cp < 128 {
                let code = ESCAPE_LUT[cp as usize];
                let n = if code == 0 {
                    1u64
                } else if code > 1 {
                    2u64
                } else {
                    6u64
                };
                extra_bytes = extra_bytes.checked_add(n).ok_or(STATUS_REQUEST_ERROR)?;
                extra_chars = extra_chars.checked_add(n).ok_or(STATUS_REQUEST_ERROR)?;
            } else {
                extra_bytes = extra_bytes
                    .checked_add(ch.len_utf8() as u64)
                    .ok_or(STATUS_REQUEST_ERROR)?;
                extra_chars = extra_chars
                    .checked_add(ch.len_utf16() as u64)
                    .ok_or(STATUS_REQUEST_ERROR)?;
            }
        }
        self.add(extra_bytes, extra_chars)
    }
}

struct ChunkWriter {
    callback: Write,
    context: *mut c_void,
    buffer: Vec<u8>,
    bytes: u64,
    chars: u64,
}

impl ChunkWriter {
    fn new(callback: Write, context: *mut c_void, expected_bytes: u64) -> Self {
        let cap = usize::try_from(expected_bytes)
            .unwrap_or(CHUNK)
            .clamp(64, CHUNK);
        Self {
            callback,
            context,
            buffer: Vec::with_capacity(cap),
            bytes: 0,
            chars: 0,
        }
    }

    fn flush(&mut self) -> Result<(), i32> {
        if !self.buffer.is_empty()
            && !unsafe { (self.callback)(self.context, self.buffer.as_ptr(), self.buffer.len()) }
        {
            return Err(STATUS_CANCELLED);
        }
        self.buffer.clear();
        Ok(())
    }

    #[inline(always)]
    fn emit(&mut self, token: &[u8], chars: usize) -> Result<(), i32> {
        self.bytes = self
            .bytes
            .checked_add(token.len() as u64)
            .ok_or(STATUS_REQUEST_ERROR)?;
        self.chars = self
            .chars
            .checked_add(chars as u64)
            .ok_or(STATUS_REQUEST_ERROR)?;
        if self.buffer.len() + token.len() > CHUNK {
            self.flush()?;
        }
        self.buffer.extend_from_slice(token);
        Ok(())
    }

    fn emit_ascii_run<const ESCAPING: bool>(&mut self, units: &[u16]) -> Result<usize, i32> {
        let mut index = 0usize;
        let len = units.len();
        while index < len && is_plain_ascii::<ESCAPING>(units[index]) {
            if self.buffer.len() == CHUNK {
                self.flush()?;
            }
            let limit = (index + CHUNK - self.buffer.len()).min(len);
            let start = index;
            index += 1;
            while index + 4 <= limit
                && is_plain_ascii::<ESCAPING>(units[index])
                && is_plain_ascii::<ESCAPING>(units[index + 1])
                && is_plain_ascii::<ESCAPING>(units[index + 2])
                && is_plain_ascii::<ESCAPING>(units[index + 3])
            {
                index += 4;
            }
            while index < limit && is_plain_ascii::<ESCAPING>(units[index]) {
                index += 1;
            }
            let run = &units[start..index];
            self.bytes = self
                .bytes
                .checked_add(run.len() as u64)
                .ok_or(STATUS_REQUEST_ERROR)?;
            self.chars = self
                .chars
                .checked_add(run.len() as u64)
                .ok_or(STATUS_REQUEST_ERROR)?;
            self.buffer.reserve(run.len());
            let buf_start = self.buffer.len();
            // SAFETY: `reserve(run.len())` guarantees capacity for `run.len()` bytes
            // and every byte in `buf_start..buf_start + run.len()` is written before `set_len`.
            unsafe {
                let dst = self.buffer.as_mut_ptr().add(buf_start);
                for (offset, &unit) in run.iter().enumerate() {
                    *dst.add(offset) = unit as u8;
                }
                self.buffer.set_len(buf_start + run.len());
            }
        }
        Ok(index)
    }

    fn write_string<const ESCAPING: bool>(
        &mut self,
        units: &[u16],
        quoted: bool,
    ) -> Result<(), i32> {
        if quoted {
            self.ascii(b'"')?;
        }
        let mut index = 0usize;
        let len = units.len();
        while index < len {
            let unit = units[index];
            if is_plain_ascii::<ESCAPING>(unit) {
                index += self.emit_ascii_run::<ESCAPING>(&units[index..])?;
                continue;
            }
            if ESCAPING && unit < 128 {
                let code = ESCAPE_LUT[unit as usize];
                if code > 1 {
                    self.emit(&[b'\\', code], 2)?;
                } else {
                    self.emit(
                        &[
                            b'\\',
                            b'u',
                            b'0',
                            b'0',
                            HEX[(unit >> 4) as usize],
                            HEX[(unit & 15) as usize],
                        ],
                        6,
                    )?;
                }
                index += 1;
            } else if (0xD800..=0xDBFF).contains(&unit) {
                if index + 1 < len && (0xDC00..=0xDFFF).contains(&units[index + 1]) {
                    let cp = 0x10000
                        + (((unit as u32 - 0xD800) << 10) | (units[index + 1] as u32 - 0xDC00));
                    let utf8 = [
                        0xF0 | (cp >> 18) as u8,
                        0x80 | ((cp >> 12) & 0x3F) as u8,
                        0x80 | ((cp >> 6) & 0x3F) as u8,
                        0x80 | (cp & 0x3F) as u8,
                    ];
                    self.emit(&utf8, 2)?;
                    index += 2;
                } else {
                    self.ascii(b'?')?;
                    index += 1;
                }
            } else if (0xDC00..=0xDFFF).contains(&unit) {
                self.ascii(b'?')?;
                index += 1;
            } else if unit < 0x0800 {
                let utf8 = [0xC0 | (unit >> 6) as u8, 0x80 | (unit & 0x3F) as u8];
                self.emit(&utf8, 1)?;
                index += 1;
            } else {
                let utf8 = [
                    0xE0 | (unit >> 12) as u8,
                    0x80 | ((unit >> 6) & 0x3F) as u8,
                    0x80 | (unit & 0x3F) as u8,
                ];
                self.emit(&utf8, 1)?;
                index += 1;
            }
        }
        if quoted {
            self.ascii(b'"')?;
        }
        Ok(())
    }

    fn finish(mut self) -> Result<(u64, u64), i32> {
        self.flush()?;
        Ok((self.bytes, self.chars))
    }
}

impl JsonSink for ChunkWriter {
    #[inline(always)]
    fn ascii(&mut self, byte: u8) -> Result<(), i32> {
        self.bytes = self.bytes.checked_add(1).ok_or(STATUS_REQUEST_ERROR)?;
        self.chars = self.chars.checked_add(1).ok_or(STATUS_REQUEST_ERROR)?;
        if self.buffer.len() == CHUNK {
            self.flush()?;
        }
        self.buffer.push(byte);
        Ok(())
    }

    fn ascii_bytes(&mut self, mut bytes: &[u8]) -> Result<(), i32> {
        while !bytes.is_empty() {
            if self.buffer.len() == CHUNK {
                self.flush()?;
            }
            let space = CHUNK - self.buffer.len();
            let take = bytes.len().min(space);
            let (head, tail) = bytes.split_at(take);
            self.bytes = self
                .bytes
                .checked_add(take as u64)
                .ok_or(STATUS_REQUEST_ERROR)?;
            self.chars = self
                .chars
                .checked_add(take as u64)
                .ok_or(STATUS_REQUEST_ERROR)?;
            self.buffer.extend_from_slice(head);
            bytes = tail;
        }
        Ok(())
    }

    #[inline(always)]
    fn string(&mut self, units: &[u16], quoted: bool, escaping: bool) -> Result<(), i32> {
        if escaping {
            self.write_string::<true>(units, quoted)
        } else {
            self.write_string::<false>(units, quoted)
        }
    }

    fn utf8_escaped_str(&mut self, text: &str) -> Result<(), i32> {
        self.ascii(b'"')?;
        let raw = text.as_bytes();
        let mut i = 0usize;
        while i < raw.len() {
            let start = i;
            while i < raw.len() {
                let b = raw[i];
                if b >= 128 || ESCAPE_LUT[b as usize] != 0 {
                    break;
                }
                i += 1;
            }
            if i > start {
                self.ascii_bytes(&raw[start..i])?;
                if i == raw.len() {
                    break;
                }
            }
            let b = raw[i];
            if b < 128 {
                let code = ESCAPE_LUT[b as usize];
                if code > 1 {
                    self.emit(&[b'\\', code], 2)?;
                } else {
                    self.emit(
                        &[
                            b'\\',
                            b'u',
                            b'0',
                            b'0',
                            HEX[(b >> 4) as usize],
                            HEX[(b & 15) as usize],
                        ],
                        6,
                    )?;
                }
                i += 1;
            } else {
                let ch = text[i..].chars().next().ok_or(STATUS_REQUEST_ERROR)?;
                let utf8_len = ch.len_utf8();
                self.emit(&raw[i..i + utf8_len], ch.len_utf16())?;
                i += utf8_len;
            }
        }
        self.ascii(b'"')
    }
}

struct PoolResolver {
    resolve: Resolve,
    context: *mut c_void,
}

impl PoolResolver {
    #[inline]
    fn with_units<F>(&self, index: u32, mut f: F) -> Result<(), i32>
    where
        F: FnMut(&[u16]) -> Result<(), i32>,
    {
        unsafe extern "C" fn trampoline<F: FnMut(&[u16]) -> Result<(), i32>>(
            ctx: *mut c_void,
            units: *const u16,
            len: usize,
        ) -> i32 {
            if ctx.is_null()
                || (units.is_null() && len != 0)
                || len > i32::MAX as usize
                || len > isize::MAX as usize / 2
            {
                return STATUS_REQUEST_ERROR;
            }
            let result = catch_unwind(AssertUnwindSafe(|| {
                let cb = unsafe { &mut *ctx.cast::<F>() };
                let slice = if len == 0 {
                    &[]
                } else {
                    unsafe { slice::from_raw_parts(units, len) }
                };
                cb(slice)
            }));
            match result {
                Ok(Ok(())) => STATUS_OK,
                Ok(Err(status)) => status,
                Err(_) => STATUS_PANIC,
            }
        }

        let status = unsafe {
            (self.resolve)(
                self.context,
                index,
                trampoline::<F>,
                (&mut f as *mut F).cast(),
            )
        };
        if status == STATUS_OK {
            Ok(())
        } else {
            Err(if status < 0 { CALLBACK_FAILED } else { status })
        }
    }

    #[inline(always)]
    fn emit_string<S: JsonSink>(
        &self,
        sink: &mut S,
        index: u32,
        quoted: bool,
        escaping: bool,
    ) -> Result<(), i32> {
        self.with_units(index, |units| sink.string(units, quoted, escaping))
    }
}

// ---------------------------------------------------------------------------
// Strict RFC 8259 JSON object validator + zero-DOM compact re-emitter over &[u16]
// ---------------------------------------------------------------------------

#[derive(Copy, Clone, Eq, PartialEq)]
enum JsonObjectStatus {
    Invalid,
    ValidDirect,
    ValidNeedsDedup,
}

struct JsonScanner<'a> {
    units: &'a [u16],
    pos: usize,
    needs_dedup: bool,
}

impl<'a> JsonScanner<'a> {
    #[inline(always)]
    fn skip_ws(&mut self) {
        while self.pos < self.units.len()
            && matches!(self.units[self.pos], 0x20 | 0x09 | 0x0A | 0x0D)
        {
            self.pos += 1;
        }
    }

    #[inline(always)]
    fn peek(&self) -> Option<u16> {
        self.units.get(self.pos).copied()
    }

    fn scan_string(&mut self) -> Result<(usize, usize, bool), ()> {
        if self.peek() != Some(b'"' as u16) {
            return Err(());
        }
        self.pos += 1;
        let inner_start = self.pos;
        let mut has_escape = false;
        while self.pos < self.units.len() {
            let u = self.units[self.pos];
            if u == b'"' as u16 {
                let inner_end = self.pos;
                self.pos += 1;
                return Ok((inner_start, inner_end, has_escape));
            }
            if u < 0x20 {
                return Err(());
            }
            if u == b'\\' as u16 {
                has_escape = true;
                self.pos += 1;
                let esc = self.peek().ok_or(())?;
                self.pos += 1;
                match esc {
                    0x22 | 0x5C | 0x2F | 0x62 | 0x66 | 0x6E | 0x72 | 0x74 => {}
                    0x75 => {
                        if self.pos + 4 > self.units.len() {
                            return Err(());
                        }
                        for &h in &self.units[self.pos..self.pos + 4] {
                            if !is_hex_u16(h) {
                                return Err(());
                            }
                        }
                        self.pos += 4;
                    }
                    _ => return Err(()),
                }
            } else {
                self.pos += 1;
            }
        }
        Err(())
    }

    fn scan_number(&mut self) -> Result<(usize, usize), ()> {
        let start = self.pos;
        if self.peek() == Some(b'-' as u16) {
            self.pos += 1;
        }
        match self.peek() {
            Some(0x30) => {
                self.pos += 1;
            }
            Some(0x31..=0x39) => {
                self.pos += 1;
                while matches!(self.peek(), Some(0x30..=0x39)) {
                    self.pos += 1;
                }
            }
            _ => return Err(()),
        }
        if self.peek() == Some(b'.' as u16) {
            self.pos += 1;
            if !matches!(self.peek(), Some(0x30..=0x39)) {
                return Err(());
            }
            while matches!(self.peek(), Some(0x30..=0x39)) {
                self.pos += 1;
            }
        }
        if matches!(self.peek(), Some(0x65 | 0x45)) {
            self.pos += 1;
            if matches!(self.peek(), Some(0x2B | 0x2D)) {
                self.pos += 1;
            }
            if !matches!(self.peek(), Some(0x30..=0x39)) {
                return Err(());
            }
            while matches!(self.peek(), Some(0x30..=0x39)) {
                self.pos += 1;
            }
        }
        Ok((start, self.pos))
    }

    fn expect_ascii(&mut self, expected: &[u8]) -> Result<(), ()> {
        if self.pos + expected.len() > self.units.len() {
            return Err(());
        }
        for (&u, &b) in self.units[self.pos..self.pos + expected.len()]
            .iter()
            .zip(expected)
        {
            if u != u16::from(b) {
                return Err(());
            }
        }
        self.pos += expected.len();
        Ok(())
    }

    fn scan_value<const CHECK_DUPS: bool>(&mut self, depth: usize) -> Result<(), i32> {
        self.skip_ws();
        match self.peek() {
            Some(0x7B) => self.scan_object::<CHECK_DUPS>(depth + 1),
            Some(0x5B) => self.scan_array::<CHECK_DUPS>(depth + 1),
            Some(0x22) => self.scan_string().map(|_| ()).map_err(|()| 0),
            Some(0x74) => self.expect_ascii(b"true").map_err(|()| 0),
            Some(0x66) => self.expect_ascii(b"false").map_err(|()| 0),
            Some(0x6E) => self.expect_ascii(b"null").map_err(|()| 0),
            Some(0x2D | 0x30..=0x39) => self.scan_number().map(|_| ()).map_err(|()| 0),
            _ => Err(0),
        }
    }

    fn scan_array<const CHECK_DUPS: bool>(&mut self, depth: usize) -> Result<(), i32> {
        if depth > MAX_JSON_DEPTH {
            return Err(COMPATIBILITY);
        }
        if self.peek() != Some(b'[' as u16) {
            return Err(0);
        }
        self.pos += 1;
        self.skip_ws();
        if self.peek() == Some(b']' as u16) {
            self.pos += 1;
            return Ok(());
        }
        loop {
            self.scan_value::<CHECK_DUPS>(depth)?;
            self.skip_ws();
            match self.peek() {
                Some(0x2C) => {
                    self.pos += 1;
                }
                Some(0x5D) => {
                    self.pos += 1;
                    return Ok(());
                }
                _ => return Err(0),
            }
        }
    }

    fn scan_object<const CHECK_DUPS: bool>(&mut self, depth: usize) -> Result<(), i32> {
        if depth > MAX_JSON_DEPTH {
            return Err(COMPATIBILITY);
        }
        if self.peek() != Some(b'{' as u16) {
            return Err(0);
        }
        self.pos += 1;
        self.skip_ws();
        if self.peek() == Some(b'}' as u16) {
            self.pos += 1;
            return Ok(());
        }
        let mut small_keys: [(usize, usize); 16] = [(0, 0); 16];
        let mut key_count = 0usize;
        let mut large_keys: Option<HashSet<&'a [u16]>> = None;
        let mut saw_escaped_key = false;

        loop {
            self.skip_ws();
            let (ks, ke, escaped) = self.scan_string().map_err(|()| 0)?;
            if CHECK_DUPS && !self.needs_dedup {
                if escaped {
                    saw_escaped_key = true;
                }
                if saw_escaped_key {
                    if key_count >= 1 {
                        self.needs_dedup = true;
                    }
                } else {
                    let key_slice = &self.units[ks..ke];
                    if let Some(set) = large_keys.as_mut() {
                        if !set.insert(key_slice) {
                            self.needs_dedup = true;
                        }
                    } else if key_count < small_keys.len() {
                        for &(prev_s, prev_e) in &small_keys[..key_count] {
                            if &self.units[prev_s..prev_e] == key_slice {
                                self.needs_dedup = true;
                                break;
                            }
                        }
                        small_keys[key_count] = (ks, ke);
                    } else {
                        let mut set = HashSet::with_capacity(32);
                        for &(prev_s, prev_e) in &small_keys {
                            set.insert(&self.units[prev_s..prev_e]);
                        }
                        if !set.insert(key_slice) {
                            self.needs_dedup = true;
                        }
                        large_keys = Some(set);
                    }
                }
                key_count += 1;
            }
            self.skip_ws();
            if self.peek() != Some(b':' as u16) {
                return Err(0);
            }
            self.pos += 1;
            self.scan_value::<CHECK_DUPS>(depth)?;
            self.skip_ws();
            match self.peek() {
                Some(0x2C) => {
                    self.pos += 1;
                }
                Some(0x7D) => {
                    self.pos += 1;
                    return Ok(());
                }
                _ => return Err(0),
            }
        }
    }
}

#[inline(always)]
fn is_hex_u16(u: u16) -> bool {
    matches!(u, 0x30..=0x39 | 0x41..=0x46 | 0x61..=0x66)
}

#[inline(always)]
fn hex_val_u16(u: u16) -> Result<u16, i32> {
    match u {
        0x30..=0x39 => Ok(u - 0x30),
        0x41..=0x46 => Ok(u - 0x41 + 10),
        0x61..=0x66 => Ok(u - 0x61 + 10),
        _ => Err(STATUS_REQUEST_ERROR),
    }
}

#[inline(always)]
fn parse_hex4(quad: &[u16]) -> Result<u16, i32> {
    if quad.len() < 4 {
        return Err(STATUS_REQUEST_ERROR);
    }
    Ok((hex_val_u16(quad[0])? << 12)
        | (hex_val_u16(quad[1])? << 8)
        | (hex_val_u16(quad[2])? << 4)
        | hex_val_u16(quad[3])?)
}

fn inspect_json_object_u16<const CHECK_DUPS: bool>(
    units: &[u16],
) -> Result<JsonObjectStatus, i32> {
    if units == [b'{' as u16, b'}' as u16] {
        return Ok(JsonObjectStatus::ValidDirect);
    }
    let mut start = 0usize;
    while start < units.len() && matches!(units[start], 0x20 | 0x09 | 0x0A | 0x0D) {
        start += 1;
    }
    let mut end = units.len();
    while end > start && matches!(units[end - 1], 0x20 | 0x09 | 0x0A | 0x0D) {
        end -= 1;
    }
    let trimmed = &units[start..end];
    if trimmed.is_empty()
        || trimmed.first() != Some(&(b'{' as u16))
        || trimmed.last() != Some(&(b'}' as u16))
    {
        return Ok(JsonObjectStatus::Invalid);
    }
    let mut scanner = JsonScanner {
        units: trimmed,
        pos: 0,
        needs_dedup: false,
    };
    match scanner.scan_object::<CHECK_DUPS>(1) {
        Ok(()) => {}
        Err(_) => return Err(COMPATIBILITY),
    }
    scanner.skip_ws();
    if scanner.pos != trimmed.len() {
        return Err(COMPATIBILITY);
    }
    if scanner.needs_dedup {
        Ok(JsonObjectStatus::ValidNeedsDedup)
    } else {
        Ok(JsonObjectStatus::ValidDirect)
    }
}

fn emit_json_string_inner_u16<S: JsonSink>(sink: &mut S, inner: &[u16]) -> Result<(), i32> {
    sink.ascii(b'"')?;
    let len = inner.len();
    let mut i = 0usize;
    let mut pending_hi: Option<u16> = None;

    while i < len {
        if pending_hi.is_none() {
            let start = i;
            while i < len {
                let u = inner[i];
                if u == b'\\' as u16 || (0xD800..=0xDBFF).contains(&u) {
                    break;
                }
                i += 1;
            }
            if i > start {
                sink.string(&inner[start..i], false, true)?;
                if i == len {
                    break;
                }
            }
        }

        let unit = if inner[i] == b'\\' as u16 {
            i += 1;
            if i >= len {
                return Err(STATUS_REQUEST_ERROR);
            }
            let esc = inner[i];
            i += 1;
            match esc {
                0x22 => b'"' as u16,
                0x5C => b'\\' as u16,
                0x2F => b'/' as u16,
                0x62 => 0x0008,
                0x66 => 0x000C,
                0x6E => 0x000A,
                0x72 => 0x000D,
                0x74 => 0x0009,
                0x75 => {
                    if i + 4 > len {
                        return Err(STATUS_REQUEST_ERROR);
                    }
                    let val = parse_hex4(&inner[i..i + 4])?;
                    i += 4;
                    val
                }
                _ => return Err(STATUS_REQUEST_ERROR),
            }
        } else {
            let u = inner[i];
            i += 1;
            u
        };

        if let Some(hi) = pending_hi.take() {
            if (0xDC00..=0xDFFF).contains(&unit) {
                sink.string(&[hi, unit], false, true)?;
                continue;
            } else {
                sink.string(&[hi], false, true)?;
            }
        }

        if (0xD800..=0xDBFF).contains(&unit) {
            pending_hi = Some(unit);
        } else {
            sink.string(&[unit], false, true)?;
        }
    }

    if let Some(hi) = pending_hi {
        sink.string(&[hi], false, true)?;
    }
    sink.ascii(b'"')
}

fn stream_compact_json_value<S: JsonSink>(
    scanner: &mut JsonScanner<'_>,
    sink: &mut S,
) -> Result<(), i32> {
    scanner.skip_ws();
    match scanner.peek() {
        Some(0x7B) => stream_compact_json_object(scanner, sink),
        Some(0x5B) => {
            scanner.pos += 1;
            sink.ascii(b'[')?;
            scanner.skip_ws();
            if scanner.peek() == Some(b']' as u16) {
                scanner.pos += 1;
                return sink.ascii(b']');
            }
            let mut first = true;
            loop {
                if !first {
                    sink.ascii(b',')?;
                }
                first = false;
                stream_compact_json_value(scanner, sink)?;
                scanner.skip_ws();
                match scanner.peek() {
                    Some(0x2C) => {
                        scanner.pos += 1;
                    }
                    Some(0x5D) => {
                        scanner.pos += 1;
                        return sink.ascii(b']');
                    }
                    _ => return Err(STATUS_REQUEST_ERROR),
                }
            }
        }
        Some(0x22) => {
            let (s, e, _) = scanner.scan_string().map_err(|()| STATUS_REQUEST_ERROR)?;
            emit_json_string_inner_u16(sink, &scanner.units[s..e])
        }
        Some(0x74) => {
            scanner
                .expect_ascii(b"true")
                .map_err(|()| STATUS_REQUEST_ERROR)?;
            sink.ascii_bytes(b"true")
        }
        Some(0x66) => {
            scanner
                .expect_ascii(b"false")
                .map_err(|()| STATUS_REQUEST_ERROR)?;
            sink.ascii_bytes(b"false")
        }
        Some(0x6E) => {
            scanner
                .expect_ascii(b"null")
                .map_err(|()| STATUS_REQUEST_ERROR)?;
            sink.ascii_bytes(b"null")
        }
        Some(0x2D | 0x30..=0x39) => {
            let (s, e) = scanner.scan_number().map_err(|()| STATUS_REQUEST_ERROR)?;
            sink.string(&scanner.units[s..e], false, false)
        }
        _ => Err(STATUS_REQUEST_ERROR),
    }
}

fn stream_compact_json_object<S: JsonSink>(
    scanner: &mut JsonScanner<'_>,
    sink: &mut S,
) -> Result<(), i32> {
    if scanner.peek() != Some(b'{' as u16) {
        return Err(STATUS_REQUEST_ERROR);
    }
    scanner.pos += 1;
    sink.ascii(b'{')?;
    scanner.skip_ws();
    if scanner.peek() == Some(b'}' as u16) {
        scanner.pos += 1;
        return sink.ascii(b'}');
    }
    let mut first = true;
    loop {
        if !first {
            sink.ascii(b',')?;
        }
        first = false;
        scanner.skip_ws();
        let (ks, ke, _) = scanner.scan_string().map_err(|()| STATUS_REQUEST_ERROR)?;
        emit_json_string_inner_u16(sink, &scanner.units[ks..ke])?;
        scanner.skip_ws();
        if scanner.peek() != Some(b':' as u16) {
            return Err(STATUS_REQUEST_ERROR);
        }
        scanner.pos += 1;
        sink.ascii(b':')?;
        stream_compact_json_value(scanner, sink)?;
        scanner.skip_ws();
        match scanner.peek() {
            Some(0x2C) => {
                scanner.pos += 1;
            }
            Some(0x7D) => {
                scanner.pos += 1;
                return sink.ascii(b'}');
            }
            _ => return Err(STATUS_REQUEST_ERROR),
        }
    }
}

fn emit_serde_value<S: JsonSink>(value: &Value, sink: &mut S) -> Result<(), i32> {
    match value {
        Value::Null => sink.ascii_bytes(b"null"),
        Value::Bool(true) => sink.ascii_bytes(b"true"),
        Value::Bool(false) => sink.ascii_bytes(b"false"),
        Value::Number(num) => sink.ascii_bytes(num.as_str().as_bytes()),
        Value::String(s) => sink.utf8_escaped_str(s),
        Value::Array(items) => {
            sink.ascii(b'[')?;
            for (idx, item) in items.iter().enumerate() {
                if idx > 0 {
                    sink.ascii(b',')?;
                }
                emit_serde_value(item, sink)?;
            }
            sink.ascii(b']')
        }
        Value::Object(map) => {
            sink.ascii(b'{')?;
            for (idx, (k, v)) in map.iter().enumerate() {
                if idx > 0 {
                    sink.ascii(b',')?;
                }
                sink.utf8_escaped_str(k)?;
                sink.ascii(b':')?;
                emit_serde_value(v, sink)?;
            }
            sink.ascii(b'}')
        }
    }
}

/// Emit `call.arguments.toJsonObjectArgumentsOrEmpty()` as a JSON string value.
fn emit_tool_arguments_string<S: JsonSink>(
    sink: &mut S,
    resolver: &PoolResolver,
    args_idx: u32,
) -> Result<(), i32> {
    resolver.with_units(args_idx, |units| {
        if units == [b'{' as u16, b'}' as u16] {
            return sink.ascii_bytes(b"\"{}\"");
        }
        match inspect_json_object_u16::<false>(units)? {
            JsonObjectStatus::Invalid => sink.ascii_bytes(b"\"{}\""),
            JsonObjectStatus::ValidDirect | JsonObjectStatus::ValidNeedsDedup => {
                sink.string(units, true, true)
            }
        }
    })
}

/// Emit `call.arguments.toJsonObjectOrEmpty()` as a compact JSON object value (Anthropic `input`).
fn emit_anthropic_tool_input<S: JsonSink>(
    sink: &mut S,
    resolver: &PoolResolver,
    args_idx: u32,
) -> Result<(), i32> {
    resolver.with_units(args_idx, |units| {
        if units == [b'{' as u16, b'}' as u16] {
            return sink.ascii_bytes(b"{}");
        }
        match inspect_json_object_u16::<true>(units)? {
            JsonObjectStatus::Invalid => sink.ascii_bytes(b"{}"),
            JsonObjectStatus::ValidDirect => {
                let mut scanner = JsonScanner {
                    units,
                    pos: 0,
                    needs_dedup: false,
                };
                scanner.skip_ws();
                stream_compact_json_object(&mut scanner, sink)
            }
            JsonObjectStatus::ValidNeedsDedup => {
                let Ok(utf8) = String::from_utf16(units) else {
                    return Err(COMPATIBILITY);
                };
                let Ok(val) = serde_json::from_str::<Value>(&utf8) else {
                    return Err(COMPATIBILITY);
                };
                if !val.is_object() {
                    return sink.ascii_bytes(b"{}");
                }
                emit_serde_value(&val, sink)
            }
        }
    })
}

// ---------------------------------------------------------------------------
// Shared protocol emission helpers
// ---------------------------------------------------------------------------

fn emit_role<S: JsonSink>(
    sink: &mut S,
    resolver: &PoolResolver,
    msg: &MessageDesc<'_>,
) -> Result<(), i32> {
    match msg.role_kind {
        ROLE_SYSTEM => sink.ascii_bytes(b"\"system\""),
        ROLE_USER => sink.ascii_bytes(b"\"user\""),
        ROLE_ASSISTANT => sink.ascii_bytes(b"\"assistant\""),
        ROLE_TOOL => sink.ascii_bytes(b"\"tool\""),
        ROLE_CUSTOM => resolver.emit_string(sink, msg.role_idx, true, true),
        _ => Err(STATUS_REQUEST_ERROR),
    }
}

fn emit_message_text<S: JsonSink>(
    sink: &mut S,
    resolver: &PoolResolver,
    msg: &MessageDesc<'_>,
) -> Result<(), i32> {
    if !msg.text_non_empty() {
        sink.ascii_bytes(b"\"\"")
    } else {
        resolver.emit_string(sink, msg.text_idx, true, true)
    }
}

fn emit_sampling_fields<S: JsonSink>(
    desc: &RequestDesc<'_>,
    sink: &mut S,
    resolver: &PoolResolver,
) -> Result<(), i32> {
    if desc.send_temperature() {
        sink.ascii_bytes(b",\"temperature\":")?;
        resolver.emit_string(sink, desc.temperature_idx, false, false)?;
    }
    if desc.send_top_p() {
        sink.ascii_bytes(b",\"top_p\":")?;
        resolver.emit_string(sink, desc.top_p_idx, false, false)?;
    }
    Ok(())
}

fn emit_tools_array<S: JsonSink>(
    desc: &RequestDesc<'_>,
    sink: &mut S,
    resolver: &PoolResolver,
) -> Result<(), i32> {
    sink.ascii_bytes(b",\"tools\":[")?;
    for (idx, tool_idx) in desc.tools().enumerate() {
        if idx > 0 {
            sink.ascii(b',')?;
        }
        resolver.emit_string(sink, tool_idx, false, false)?;
    }
    sink.ascii(b']')
}

/// Emit `collectSystemText(messages)` under `field_prefix` (e.g. `b",\"system\":"` or `b",\"instructions\":"`),
/// omitting the field entirely if the trimmed system text is empty.
fn emit_system_field<S: JsonSink>(
    desc: &RequestDesc<'_>,
    field_prefix: &[u8],
    sink: &mut S,
    resolver: &PoolResolver,
) -> Result<(), i32> {
    let mut sys_indices: Vec<usize> = Vec::new();
    for (idx, msg) in desc.messages.iter().enumerate() {
        if msg.role_kind == ROLE_SYSTEM {
            sys_indices.push(idx);
        }
    }
    if sys_indices.is_empty() {
        return Ok(());
    }

    // Fast path for the common 1-system-message case: single JNI string lookup.
    if sys_indices.len() == 1 {
        let msg = &desc.messages[sys_indices[0]];
        if !msg.text_non_empty() {
            return Ok(());
        }
        return resolver.with_units(msg.text_idx, |units| {
            let (start, end) = trim_java_ws_bounds(units)?;
            if start >= end {
                return Ok(());
            }
            sink.ascii_bytes(field_prefix)?;
            sink.string(&units[start..end], true, true)
        });
    }

    // Multi-system-message case: find first and last non-whitespace unit across messages.
    let mut first: Option<(usize, usize)> = None;
    let mut last: Option<(usize, usize)> = None;

    for (pos_in_sys, &msg_idx) in sys_indices.iter().enumerate() {
        let msg = &desc.messages[msg_idx];
        if !msg.text_non_empty() {
            continue;
        }
        resolver.with_units(msg.text_idx, |units| {
            if first.is_none() {
                let mut s = 0usize;
                while s < units.len() && is_kotlin_char_whitespace(units[s])? {
                    s += 1;
                }
                if s < units.len() {
                    first = Some((pos_in_sys, s));
                    let mut e = units.len();
                    while e > s && is_kotlin_char_whitespace(units[e - 1])? {
                        e -= 1;
                    }
                    last = Some((pos_in_sys, e));
                }
            } else {
                let mut e = units.len();
                while e > 0 && is_kotlin_char_whitespace(units[e - 1])? {
                    e -= 1;
                }
                if e > 0 {
                    last = Some((pos_in_sys, e));
                }
            }
            Ok(())
        })?;
    }

    let (Some((first_sys, first_unit)), Some((last_sys, last_unit))) = (first, last) else {
        return Ok(());
    };

    sink.ascii_bytes(field_prefix)?;
    sink.ascii(b'"')?;
    for pos_in_sys in first_sys..=last_sys {
        if pos_in_sys > first_sys {
            sink.ascii_bytes(b"\\n\\n")?;
        }
        let msg = &desc.messages[sys_indices[pos_in_sys]];
        if !msg.text_non_empty() {
            continue;
        }
        let slice_start = if pos_in_sys == first_sys {
            first_unit
        } else {
            0
        };
        let is_last = pos_in_sys == last_sys;
        resolver.with_units(msg.text_idx, |units| {
            let slice_end = if is_last { last_unit } else { units.len() };
            if slice_start < slice_end {
                sink.string(&units[slice_start..slice_end], false, true)?;
            }
            Ok(())
        })?;
    }
    sink.ascii(b'"')
}

fn trim_java_ws_bounds(units: &[u16]) -> Result<(usize, usize), i32> {
    let mut start = 0usize;
    while start < units.len() && is_kotlin_char_whitespace(units[start])? {
        start += 1;
    }
    if start == units.len() {
        return Ok((start, start));
    }
    let mut end = units.len();
    while end > start && is_kotlin_char_whitespace(units[end - 1])? {
        end -= 1;
    }
    Ok((start, end))
}

// ---------------------------------------------------------------------------
// Protocol 1: OpenAI Chat Completions
// ---------------------------------------------------------------------------

fn emit_openai_chat<S: JsonSink>(
    desc: &RequestDesc<'_>,
    sink: &mut S,
    resolver: &PoolResolver,
) -> Result<(), i32> {
    sink.ascii_bytes(b"{\"model\":")?;
    resolver.emit_string(sink, desc.model_idx, true, true)?;
    sink.ascii_bytes(b",\"messages\":[")?;

    for (msg_idx, msg) in desc.messages.iter().enumerate() {
        if msg_idx > 0 {
            sink.ascii(b',')?;
        }
        sink.ascii_bytes(b"{\"role\":")?;
        emit_role(sink, resolver, msg)?;
        sink.ascii_bytes(b",\"content\":")?;
        if msg.image_count() > 0 {
            sink.ascii(b'[')?;
            let mut first_part = true;
            if msg.text_non_blank() {
                sink.ascii_bytes(b"{\"type\":\"text\",\"text\":")?;
                emit_message_text(sink, resolver, msg)?;
                sink.ascii(b'}')?;
                first_part = false;
            }
            for img_idx in msg.images() {
                if !first_part {
                    sink.ascii(b',')?;
                }
                first_part = false;
                sink.ascii_bytes(
                    b"{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/jpeg;base64,",
                )?;
                resolver.emit_string(sink, img_idx, false, true)?;
                sink.ascii_bytes(b"\"}}")?;
            }
            sink.ascii(b']')?;
        } else {
            emit_message_text(sink, resolver, msg)?;
        }

        if msg.has_tool_call_id() {
            sink.ascii_bytes(b",\"tool_call_id\":")?;
            resolver.emit_string(sink, msg.tool_call_id_idx, true, true)?;
        }

        if msg.tool_call_count() > 0 {
            sink.ascii_bytes(b",\"tool_calls\":[")?;
            for (ci, (id_idx, name_idx, args_idx)) in msg.tool_calls().enumerate() {
                if ci > 0 {
                    sink.ascii(b',')?;
                }
                sink.ascii_bytes(b"{\"id\":")?;
                resolver.emit_string(sink, id_idx, true, true)?;
                sink.ascii_bytes(b",\"type\":\"function\",\"function\":{\"name\":")?;
                resolver.emit_string(sink, name_idx, true, true)?;
                sink.ascii_bytes(b",\"arguments\":")?;
                emit_tool_arguments_string(sink, resolver, args_idx)?;
                sink.ascii_bytes(b"}}")?;
            }
            sink.ascii(b']')?;
        }
        sink.ascii(b'}')?;
    }

    sink.ascii_bytes(b"],\"stream\":true")?;
    emit_sampling_fields(desc, sink, resolver)?;
    sink.ascii_bytes(b",\"stream_options\":{\"include_usage\":true}")?;
    if desc.max_tokens > 0 {
        sink.ascii_bytes(b",\"max_tokens\":")?;
        sink.i32_decimal(desc.max_tokens)?;
    }
    if desc.has_reasoning_effort() {
        sink.ascii_bytes(b",\"reasoning_effort\":")?;
        resolver.emit_string(sink, desc.reasoning_effort_idx, true, true)?;
    }
    if desc.tool_count() > 0 {
        emit_tools_array(desc, sink, resolver)?;
        sink.ascii_bytes(b",\"tool_choice\":\"auto\"")?;
    }
    sink.ascii(b'}')
}

// ---------------------------------------------------------------------------
// Protocol 2: Anthropic Messages
// ---------------------------------------------------------------------------

#[inline(always)]
fn anthropic_role_group(role_kind: u8) -> u8 {
    if role_kind == ROLE_ASSISTANT {
        ROLE_ASSISTANT
    } else {
        ROLE_USER
    }
}

fn emit_anthropic_messages<S: JsonSink>(
    desc: &RequestDesc<'_>,
    sink: &mut S,
    resolver: &PoolResolver,
) -> Result<(), i32> {
    sink.ascii_bytes(b"{\"model\":")?;
    resolver.emit_string(sink, desc.model_idx, true, true)?;
    sink.ascii_bytes(b",\"max_tokens\":")?;
    let max_tokens = if desc.max_tokens > 0 {
        desc.max_tokens
    } else {
        DEFAULT_ANTHROPIC_MAX_TOKENS
    };
    sink.i32_decimal(max_tokens)?;
    sink.ascii_bytes(b",\"stream\":true")?;
    emit_sampling_fields(desc, sink, resolver)?;
    emit_system_field(desc, b",\"system\":", sink, resolver)?;
    sink.ascii_bytes(b",\"messages\":[")?;

    let mut current_role: Option<u8> = None;
    let mut first_group = true;
    let mut first_block = true;

    for msg in &desc.messages {
        if msg.role_kind == ROLE_SYSTEM {
            continue;
        }
        let next_role = anthropic_role_group(msg.role_kind);
        if current_role != Some(next_role) {
            if current_role.is_some() {
                sink.ascii_bytes(b"]}")?;
            }
            if !first_group {
                sink.ascii(b',')?;
            }
            first_group = false;
            if next_role == ROLE_ASSISTANT {
                sink.ascii_bytes(b"{\"role\":\"assistant\",\"content\":[")?;
            } else {
                sink.ascii_bytes(b"{\"role\":\"user\",\"content\":[")?;
            }
            current_role = Some(next_role);
            first_block = true;
        }

        if msg.role_kind == ROLE_TOOL {
            if !first_block {
                sink.ascii(b',')?;
            }
            first_block = false;
            sink.ascii_bytes(b"{\"type\":\"tool_result\",\"tool_use_id\":")?;
            if msg.has_tool_call_id() {
                resolver.emit_string(sink, msg.tool_call_id_idx, true, true)?;
            } else {
                sink.ascii_bytes(b"\"\"")?;
            }
            sink.ascii_bytes(b",\"content\":")?;
            emit_message_text(sink, resolver, msg)?;
            sink.ascii(b'}')?;
            continue;
        }

        if msg.image_count() > 0 {
            if msg.text_non_blank() {
                if !first_block {
                    sink.ascii(b',')?;
                }
                first_block = false;
                sink.ascii_bytes(b"{\"type\":\"text\",\"text\":")?;
                emit_message_text(sink, resolver, msg)?;
                sink.ascii(b'}')?;
            }
            for img_idx in msg.images() {
                if !first_block {
                    sink.ascii(b',')?;
                }
                first_block = false;
                sink.ascii_bytes(
                    b"{\"type\":\"image\",\"source\":{\"type\":\"base64\",\"media_type\":\"image/jpeg\",\"data\":",
                )?;
                resolver.emit_string(sink, img_idx, true, true)?;
                sink.ascii_bytes(b"}}")?;
            }
        } else if msg.text_non_empty() || msg.tool_call_count() == 0 {
            if !first_block {
                sink.ascii(b',')?;
            }
            first_block = false;
            sink.ascii_bytes(b"{\"type\":\"text\",\"text\":")?;
            emit_message_text(sink, resolver, msg)?;
            sink.ascii(b'}')?;
        }

        for (id_idx, name_idx, args_idx) in msg.tool_calls() {
            if !first_block {
                sink.ascii(b',')?;
            }
            first_block = false;
            sink.ascii_bytes(b"{\"type\":\"tool_use\",\"id\":")?;
            resolver.emit_string(sink, id_idx, true, true)?;
            sink.ascii_bytes(b",\"name\":")?;
            resolver.emit_string(sink, name_idx, true, true)?;
            sink.ascii_bytes(b",\"input\":")?;
            emit_anthropic_tool_input(sink, resolver, args_idx)?;
            sink.ascii(b'}')?;
        }
    }

    if current_role.is_some() {
        sink.ascii_bytes(b"]}")?;
    }
    sink.ascii(b']')?;

    if desc.tool_count() > 0 {
        emit_tools_array(desc, sink, resolver)?;
        sink.ascii_bytes(b",\"tool_choice\":{\"type\":\"auto\"}")?;
    }
    sink.ascii(b'}')
}

// ---------------------------------------------------------------------------
// Protocol 3: OpenAI Responses
// ---------------------------------------------------------------------------

fn emit_openai_responses<S: JsonSink>(
    desc: &RequestDesc<'_>,
    sink: &mut S,
    resolver: &PoolResolver,
) -> Result<(), i32> {
    sink.ascii_bytes(b"{\"model\":")?;
    resolver.emit_string(sink, desc.model_idx, true, true)?;
    sink.ascii_bytes(b",\"stream\":true,\"store\":false")?;
    emit_sampling_fields(desc, sink, resolver)?;
    if desc.max_tokens > 0 {
        sink.ascii_bytes(b",\"max_output_tokens\":")?;
        sink.i32_decimal(desc.max_tokens)?;
    }
    if desc.has_reasoning_effort() {
        sink.ascii_bytes(b",\"reasoning\":{\"effort\":")?;
        resolver.emit_string(sink, desc.reasoning_effort_idx, true, true)?;
        sink.ascii(b'}')?;
    }
    emit_system_field(desc, b",\"instructions\":", sink, resolver)?;
    sink.ascii_bytes(b",\"input\":[")?;

    let mut first_item = true;
    for msg in &desc.messages {
        if msg.role_kind == ROLE_SYSTEM {
            continue;
        }
        if msg.role_kind == ROLE_TOOL {
            if !first_item {
                sink.ascii(b',')?;
            }
            first_item = false;
            sink.ascii_bytes(b"{\"type\":\"function_call_output\",\"call_id\":")?;
            if msg.has_tool_call_id() {
                resolver.emit_string(sink, msg.tool_call_id_idx, true, true)?;
            } else {
                sink.ascii_bytes(b"\"\"")?;
            }
            sink.ascii_bytes(b",\"output\":")?;
            emit_message_text(sink, resolver, msg)?;
            sink.ascii(b'}')?;
            continue;
        }

        if msg.image_count() > 0 {
            if !first_item {
                sink.ascii(b',')?;
            }
            first_item = false;
            sink.ascii_bytes(b"{\"role\":")?;
            emit_role(sink, resolver, msg)?;
            sink.ascii_bytes(b",\"content\":[")?;
            let mut first_part = true;
            if msg.text_non_blank() {
                sink.ascii_bytes(b"{\"type\":\"input_text\",\"text\":")?;
                emit_message_text(sink, resolver, msg)?;
                sink.ascii(b'}')?;
                first_part = false;
            }
            for img_idx in msg.images() {
                if !first_part {
                    sink.ascii(b',')?;
                }
                first_part = false;
                sink.ascii_bytes(
                    b"{\"type\":\"input_image\",\"image_url\":\"data:image/jpeg;base64,",
                )?;
                resolver.emit_string(sink, img_idx, false, true)?;
                sink.ascii_bytes(b"\"}")?;
            }
            sink.ascii_bytes(b"]}")?;
        } else if msg.text_non_empty() || msg.tool_call_count() == 0 {
            if !first_item {
                sink.ascii(b',')?;
            }
            first_item = false;
            sink.ascii_bytes(b"{\"role\":")?;
            emit_role(sink, resolver, msg)?;
            sink.ascii_bytes(b",\"content\":")?;
            emit_message_text(sink, resolver, msg)?;
            sink.ascii(b'}')?;
        }

        for (id_idx, name_idx, args_idx) in msg.tool_calls() {
            if !first_item {
                sink.ascii(b',')?;
            }
            first_item = false;
            sink.ascii_bytes(b"{\"type\":\"function_call\",\"call_id\":")?;
            resolver.emit_string(sink, id_idx, true, true)?;
            sink.ascii_bytes(b",\"name\":")?;
            resolver.emit_string(sink, name_idx, true, true)?;
            sink.ascii_bytes(b",\"arguments\":")?;
            emit_tool_arguments_string(sink, resolver, args_idx)?;
            sink.ascii(b'}')?;
        }
    }

    sink.ascii(b']')?;
    if desc.tool_count() > 0 {
        emit_tools_array(desc, sink, resolver)?;
        sink.ascii_bytes(b",\"tool_choice\":\"auto\"")?;
    }
    sink.ascii(b'}')
}

fn emit_request<S: JsonSink>(
    desc: &RequestDesc<'_>,
    sink: &mut S,
    resolver: &PoolResolver,
) -> Result<(), i32> {
    match desc.protocol {
        PROTO_OPENAI => emit_openai_chat(desc, sink, resolver),
        PROTO_ANTHROPIC => emit_anthropic_messages(desc, sink, resolver),
        PROTO_RESPONSES => emit_openai_responses(desc, sink, resolver),
        _ => Err(STATUS_REQUEST_ERROR),
    }
}

// ---------------------------------------------------------------------------
// C ABI entry points
// ---------------------------------------------------------------------------

/// # Safety
/// `descriptor` (`len` bytes) is readable throughout the call; `resolve`/`context` synchronously
/// borrow one UTF-16 string leaf at a time; `bytes` and `chars` are valid writable pointers.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_llm_request_measure(
    descriptor: *const u8,
    len: usize,
    pool: u32,
    resolve: Option<Resolve>,
    context: *mut c_void,
    bytes: *mut u64,
    chars: *mut u64,
) -> i32 {
    if descriptor.is_null() || bytes.is_null() || chars.is_null() || resolve.is_none() {
        return STATUS_REQUEST_ERROR;
    }
    if len > MAX_DESCRIPTOR {
        return COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let raw = unsafe { slice::from_raw_parts(descriptor, len) };
        let desc = parse_descriptor(raw, pool)?;
        let resolver = PoolResolver {
            resolve: resolve.unwrap(),
            context,
        };
        let mut counter = MeasureCounter { bytes: 0, chars: 0 };
        emit_request(&desc, &mut counter, &resolver)?;
        let (byte_count, char_count) = (counter.bytes, counter.chars);
        if byte_count > i64::MAX as u64 || char_count > i64::MAX as u64 {
            return Err(COMPATIBILITY);
        }
        unsafe {
            bytes.write(byte_count);
            chars.write(char_count);
        }
        Ok::<(), i32>(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

/// # Safety
/// `descriptor`, `resolve`/`context`, and `write`/`write_context` remain valid on this thread
/// for the duration of the synchronous call. `expected_bytes` and `expected_chars` must match
/// the earlier `sx_llm_request_measure` result for the same immutable string pool.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_llm_request_write(
    descriptor: *const u8,
    len: usize,
    pool: u32,
    resolve: Option<Resolve>,
    context: *mut c_void,
    write: Option<Write>,
    write_context: *mut c_void,
    expected_bytes: u64,
    expected_chars: u64,
) -> i32 {
    if descriptor.is_null() || resolve.is_none() || write.is_none() || len > MAX_DESCRIPTOR {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let raw = unsafe { slice::from_raw_parts(descriptor, len) };
        let desc = parse_descriptor(raw, pool)?;
        let resolver = PoolResolver {
            resolve: resolve.unwrap(),
            context,
        };
        let mut writer = ChunkWriter::new(write.unwrap(), write_context, expected_bytes);
        emit_request(&desc, &mut writer, &resolver)?;
        let measured = writer.finish()?;
        if measured != (expected_bytes, expected_chars) {
            return Err(STATUS_REQUEST_ERROR);
        }
        Ok::<(), i32>(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    struct VecPool(Vec<Vec<u16>>);

    unsafe extern "C" fn test_resolve(
        ctx: *mut c_void,
        index: u32,
        consume_fn: Consume,
        leaf: *mut c_void,
    ) -> i32 {
        let pool = unsafe { &*(ctx as *const VecPool) };
        let Some(units) = pool.0.get(index as usize) else {
            return -1;
        };
        unsafe { consume_fn(leaf, units.as_ptr(), units.len()) }
    }

    unsafe extern "C" fn collect_chunks(ctx: *mut c_void, data: *const u8, len: usize) -> bool {
        assert!(len <= CHUNK);
        let out = unsafe { &mut *(ctx as *mut Vec<u8>) };
        out.extend_from_slice(unsafe { slice::from_raw_parts(data, len) });
        true
    }

    unsafe extern "C" fn cancel_on_second(ctx: *mut c_void, _data: *const u8, _len: usize) -> bool {
        let count = unsafe { &mut *(ctx as *mut usize) };
        *count += 1;
        *count < 2
    }

    struct TestCall {
        id: String,
        name: String,
        args: Vec<u16>,
    }

    struct TestMsg {
        role: String,
        text: Vec<u16>,
        tool_call_id: Option<String>,
        images: Vec<Vec<u16>>,
        tool_calls: Vec<TestCall>,
    }

    impl TestMsg {
        fn simple(role: &str, text: &str) -> Self {
            Self {
                role: role.to_string(),
                text: text.encode_utf16().collect(),
                tool_call_id: None,
                images: vec![],
                tool_calls: vec![],
            }
        }
    }

    struct TestRequest {
        protocol: u8,
        model: String,
        max_tokens: i32,
        temperature: Option<String>,
        top_p: Option<String>,
        reasoning_effort: Option<String>,
        tools: Vec<String>,
        messages: Vec<TestMsg>,
    }

    fn is_non_blank_u16(units: &[u16]) -> bool {
        units
            .iter()
            .any(|&u| !is_kotlin_char_whitespace(u).unwrap_or(false))
    }

    fn build_descriptor(req: &TestRequest) -> (Vec<u8>, VecPool) {
        let mut pool: Vec<Vec<u16>> = Vec::new();
        fn intern_u16(pool: &mut Vec<Vec<u16>>, u: Vec<u16>) -> u32 {
            let idx = pool.len() as u32;
            pool.push(u);
            idx
        }
        fn intern(pool: &mut Vec<Vec<u16>>, s: &str) -> u32 {
            intern_u16(pool, s.encode_utf16().collect())
        }

        let mut flags = 0u8;
        let model_idx = intern(&mut pool, &req.model);
        let temp_idx = match &req.temperature {
            Some(t) => {
                flags |= FLAG_SEND_TEMPERATURE;
                intern(&mut pool, t)
            }
            None => NONE_IDX,
        };
        let top_p_idx = match &req.top_p {
            Some(t) => {
                flags |= FLAG_SEND_TOP_P;
                intern(&mut pool, t)
            }
            None => NONE_IDX,
        };
        let reasoning_idx = match &req.reasoning_effort {
            Some(r) => {
                flags |= FLAG_HAS_REASONING_EFFORT;
                intern(&mut pool, r)
            }
            None => NONE_IDX,
        };
        let tool_indices: Vec<u32> = req.tools.iter().map(|t| intern(&mut pool, t)).collect();

        let mut body = Vec::new();
        for t in tool_indices {
            body.extend_from_slice(&t.to_le_bytes());
        }
        for m in &req.messages {
            let (role_kind, role_idx) = match m.role.as_str() {
                "system" => (ROLE_SYSTEM, NONE_IDX),
                "user" => (ROLE_USER, NONE_IDX),
                "assistant" => (ROLE_ASSISTANT, NONE_IDX),
                "tool" => (ROLE_TOOL, NONE_IDX),
                other => (ROLE_CUSTOM, intern(&mut pool, other)),
            };
            let mut mflags = 0u8;
            let text_idx = if !m.text.is_empty() {
                mflags |= MSG_FLAG_TEXT_NON_EMPTY;
                if is_non_blank_u16(&m.text) {
                    mflags |= MSG_FLAG_TEXT_NON_BLANK;
                }
                intern_u16(&mut pool, m.text.clone())
            } else {
                NONE_IDX
            };
            let call_id_idx = match &m.tool_call_id {
                Some(id) => {
                    mflags |= MSG_FLAG_HAS_TOOL_CALL_ID;
                    intern(&mut pool, id)
                }
                None => NONE_IDX,
            };
            body.push(role_kind);
            body.push(mflags);
            body.extend_from_slice(&0u16.to_le_bytes());
            body.extend_from_slice(&role_idx.to_le_bytes());
            body.extend_from_slice(&text_idx.to_le_bytes());
            body.extend_from_slice(&call_id_idx.to_le_bytes());
            body.extend_from_slice(&(m.images.len() as u32).to_le_bytes());
            body.extend_from_slice(&(m.tool_calls.len() as u32).to_le_bytes());
            for img in &m.images {
                let idx = intern_u16(&mut pool, img.clone());
                body.extend_from_slice(&idx.to_le_bytes());
            }
            for call in &m.tool_calls {
                let id_i = intern(&mut pool, &call.id);
                let name_i = intern(&mut pool, &call.name);
                let args_i = intern_u16(&mut pool, call.args.clone());
                body.extend_from_slice(&id_i.to_le_bytes());
                body.extend_from_slice(&name_i.to_le_bytes());
                body.extend_from_slice(&args_i.to_le_bytes());
            }
        }

        let mut out = Vec::with_capacity(HEADER_BYTES + body.len());
        out.extend_from_slice(&MAGIC.to_le_bytes());
        out.extend_from_slice(&(pool.len() as u32).to_le_bytes());
        out.push(req.protocol);
        out.push(flags);
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&model_idx.to_le_bytes());
        out.extend_from_slice(&req.max_tokens.to_le_bytes());
        out.extend_from_slice(&temp_idx.to_le_bytes());
        out.extend_from_slice(&top_p_idx.to_le_bytes());
        out.extend_from_slice(&reasoning_idx.to_le_bytes());
        out.extend_from_slice(&(req.tools.len() as u32).to_le_bytes());
        out.extend_from_slice(&(req.messages.len() as u32).to_le_bytes());
        out.extend_from_slice(&body);
        (out, VecPool(pool))
    }

    fn encode_roundtrip(req: &TestRequest) -> (String, u64, u64) {
        let (desc, pool) = build_descriptor(req);
        let mut bytes = 0u64;
        let mut chars = 0u64;
        let ms = unsafe {
            sx_llm_request_measure(
                desc.as_ptr(),
                desc.len(),
                pool.0.len() as u32,
                Some(test_resolve),
                (&pool as *const VecPool).cast_mut().cast(),
                &mut bytes,
                &mut chars,
            )
        };
        assert_eq!(ms, STATUS_OK);
        let mut written = Vec::new();
        let ws = unsafe {
            sx_llm_request_write(
                desc.as_ptr(),
                desc.len(),
                pool.0.len() as u32,
                Some(test_resolve),
                (&pool as *const VecPool).cast_mut().cast(),
                Some(collect_chunks),
                (&mut written as *mut Vec<u8>).cast(),
                bytes,
                chars,
            )
        };
        assert_eq!(ws, STATUS_OK);
        assert_eq!(written.len() as u64, bytes);
        let text = String::from_utf8(written).expect("valid utf-8");
        assert_eq!(text.encode_utf16().count() as u64, chars);
        (text, bytes, chars)
    }

    #[test]
    fn openai_chat_exact_wire_format_images_tools_and_malformed_args() {
        let req = TestRequest {
            protocol: PROTO_OPENAI,
            model: "gpt-4o".to_string(),
            max_tokens: 1024,
            temperature: Some("0.6".to_string()),
            top_p: Some("1.0E-5".to_string()),
            reasoning_effort: Some("high".to_string()),
            tools: vec![
                r#"{"type":"function","function":{"name":"echo","description":"d","parameters":{"type":"object","properties":{}}}}"#.to_string(),
            ],
            messages: vec![
                TestMsg::simple("system", "be helpful"),
                TestMsg {
                    role: "user".to_string(),
                    text: "look 中文😀".encode_utf16().collect(),
                    tool_call_id: None,
                    images: vec!["IMG1".encode_utf16().collect(), "IMG2".encode_utf16().collect()],
                    tool_calls: vec![],
                },
                TestMsg {
                    role: "user".to_string(),
                    text: "   ".encode_utf16().collect(),
                    tool_call_id: None,
                    images: vec!["ONLYIMG".encode_utf16().collect()],
                    tool_calls: vec![],
                },
                TestMsg {
                    role: "assistant".to_string(),
                    text: vec![],
                    tool_call_id: None,
                    images: vec![],
                    tool_calls: vec![
                        TestCall {
                            id: "c1".to_string(),
                            name: "echo".to_string(),
                            args: r#" { "z": 1, "a": 2 } "#.encode_utf16().collect(),
                        },
                        TestCall {
                            id: "c2".to_string(),
                            name: "echo".to_string(),
                            args: "{broken".encode_utf16().collect(),
                        },
                        TestCall {
                            id: "c3".to_string(),
                            name: "echo".to_string(),
                            args: "[]".encode_utf16().collect(),
                        },
                    ],
                },
                TestMsg {
                    role: "tool".to_string(),
                    text: "ok\nline".encode_utf16().collect(),
                    tool_call_id: Some("c1".to_string()),
                    images: vec![],
                    tool_calls: vec![],
                },
            ],
        };
        let (json, _, _) = encode_roundtrip(&req);
        let expected = concat!(
            r#"{"model":"gpt-4o","messages":["#,
            r#"{"role":"system","content":"be helpful"},"#,
            r#"{"role":"user","content":[{"type":"text","text":"look 中文😀"},{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,IMG1"}},{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,IMG2"}}]},"#,
            r#"{"role":"user","content":[{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,ONLYIMG"}}]},"#,
            r#"{"role":"assistant","content":"","tool_calls":["#,
            r#"{"id":"c1","type":"function","function":{"name":"echo","arguments":" { \"z\": 1, \"a\": 2 } "}},"#,
            r#"{"id":"c2","type":"function","function":{"name":"echo","arguments":"{}"}},"#,
            r#"{"id":"c3","type":"function","function":{"name":"echo","arguments":"{}"}}"#,
            r#"]},"#,
            r#"{"role":"tool","content":"ok\nline","tool_call_id":"c1"}"#,
            r#"],"stream":true,"temperature":0.6,"top_p":1.0E-5,"#,
            r#""stream_options":{"include_usage":true},"max_tokens":1024,"reasoning_effort":"high","#,
            r#""tools":[{"type":"function","function":{"name":"echo","description":"d","parameters":{"type":"object","properties":{}}}}],"tool_choice":"auto"}"#,
        );
        assert_eq!(json, expected);
    }

    #[test]
    fn anthropic_role_merging_system_trim_and_tool_input_normalization() {
        let req = TestRequest {
            protocol: PROTO_ANTHROPIC,
            model: "claude-sonnet".to_string(),
            max_tokens: 0, // should default to 4096
            temperature: Some("0.4".to_string()),
            top_p: None,
            reasoning_effort: Some("high".to_string()), // ignored by Anthropic
            tools: vec![
                r#"{"name":"echo","description":"d","input_schema":{"type":"object","properties":{}}}"#.to_string(),
            ],
            messages: vec![
                TestMsg::simple("system", "  \u{2007}\u{3000}first "),
                TestMsg::simple("system", ""),
                TestMsg::simple("system", " mid\u{00A0}second\u{00A0}\u{202F}  "), // Kotlin Char.isWhitespace trims boundary NBSP/2007/202F, keeps interior NBSP
                TestMsg::simple("user", "hi"),
                TestMsg::simple("system", " \u{00A0}\u{2007}\u{202F} "), // trailing NBSP/whitespace-only system message trimmed away!
                TestMsg {
                    role: "user".to_string(),
                    text: "img".encode_utf16().collect(),
                    tool_call_id: None,
                    images: vec!["B64".encode_utf16().collect()],
                    tool_calls: vec![],
                },
                TestMsg {
                    role: "assistant".to_string(),
                    text: vec![],
                    tool_call_id: None,
                    images: vec![],
                    tool_calls: vec![
                        TestCall {
                            id: "t1".to_string(),
                            name: "echo".to_string(),
                            args: r#" { "p": "a\/b\u0041\u000B\uD83D\uDE00", "n": 1.00, "e": 1e+2 } "#
                                .encode_utf16()
                                .collect(),
                        },
                        TestCall {
                            id: "t2".to_string(),
                            name: "echo".to_string(),
                            // Duplicate key + escaped key collision -> dedup in place!
                            args: r#"{"a":1,"b":2,"\u0061":3}"#.encode_utf16().collect(),
                        },
                        TestCall {
                            id: "t3".to_string(),
                            name: "echo".to_string(),
                            args: "{broken".encode_utf16().collect(),
                        },
                        TestCall {
                            id: "t4".to_string(),
                            name: "echo".to_string(),
                            args: "[1,2]".encode_utf16().collect(),
                        },
                    ],
                },
                TestMsg {
                    role: "tool".to_string(),
                    text: "res1".encode_utf16().collect(),
                    tool_call_id: Some("t1".to_string()),
                    images: vec![],
                    tool_calls: vec![],
                },
                TestMsg {
                    role: "tool".to_string(),
                    text: "res2".encode_utf16().collect(),
                    tool_call_id: None,
                    images: vec![],
                    tool_calls: vec![],
                },
                TestMsg::simple("user", "after tools"),
            ],
        };
        let (json, _, _) = encode_roundtrip(&req);
        let expected = concat!(
            r#"{"model":"claude-sonnet","max_tokens":4096,"stream":true,"temperature":0.4,"#,
            "\"system\":\"first \\n\\n\\n\\n mid\u{00A0}second\",",
            r#""messages":["#,
            // Merged user + (skipped system) + user-with-image
            r#"{"role":"user","content":[{"type":"text","text":"hi"},{"type":"text","text":"img"},{"type":"image","source":{"type":"base64","media_type":"image/jpeg","data":"B64"}}]},"#,
            // Assistant with empty text + tool_calls -> omits empty text block
            r#"{"role":"assistant","content":["#,
            r#"{"type":"tool_use","id":"t1","name":"echo","input":{"p":"a/bA\u000b😀","n":1.00,"e":1e+2}},"#,
            r#"{"type":"tool_use","id":"t2","name":"echo","input":{"a":3,"b":2}},"#,
            r#"{"type":"tool_use","id":"t3","name":"echo","input":{}},"#,
            r#"{"type":"tool_use","id":"t4","name":"echo","input":{}}"#,
            r#"]},"#,
            // Merged tool + tool + user into one user turn
            r#"{"role":"user","content":["#,
            r#"{"type":"tool_result","tool_use_id":"t1","content":"res1"},"#,
            r#"{"type":"tool_result","tool_use_id":"","content":"res2"},"#,
            r#"{"type":"text","text":"after tools"}"#,
            r#"]}"#,
            r#"],"tools":[{"name":"echo","description":"d","input_schema":{"type":"object","properties":{}}}],"tool_choice":{"type":"auto"}}"#,
        );
        assert_eq!(json, expected);
    }

    #[test]
    fn openai_responses_item_expansion_instructions_and_reasoning() {
        let req = TestRequest {
            protocol: PROTO_RESPONSES,
            model: "o4-mini".to_string(),
            max_tokens: 2048,
            temperature: None,
            top_p: Some("0.9".to_string()),
            reasoning_effort: Some("medium".to_string()),
            tools: vec![
                r#"{"type":"function","name":"run","description":"d","parameters":{"type":"object","properties":{}}}"#.to_string(),
            ],
            messages: vec![
                TestMsg::simple("system", "  inst  "),
                TestMsg {
                    role: "user".to_string(),
                    text: "see".encode_utf16().collect(),
                    tool_call_id: None,
                    images: vec!["AAA".encode_utf16().collect(), "BBB".encode_utf16().collect()],
                    tool_calls: vec![],
                },
                TestMsg {
                    role: "assistant".to_string(),
                    text: vec![],
                    tool_call_id: None,
                    images: vec![],
                    tool_calls: vec![TestCall {
                        id: "fc1".to_string(),
                        name: "run".to_string(),
                        args: r#"{"k":1}"#.encode_utf16().collect(),
                    }],
                },
                TestMsg {
                    role: "tool".to_string(),
                    text: "out".encode_utf16().collect(),
                    tool_call_id: Some("fc1".to_string()),
                    images: vec![],
                    tool_calls: vec![],
                },
                TestMsg::simple("assistant", ""),
            ],
        };
        let (json, _, _) = encode_roundtrip(&req);
        let expected = concat!(
            r#"{"model":"o4-mini","stream":true,"store":false,"top_p":0.9,"max_output_tokens":2048,"#,
            r#""reasoning":{"effort":"medium"},"instructions":"inst","input":["#,
            r#"{"role":"user","content":[{"type":"input_text","text":"see"},{"type":"input_image","image_url":"data:image/jpeg;base64,AAA"},{"type":"input_image","image_url":"data:image/jpeg;base64,BBB"}]},"#,
            r#"{"type":"function_call","call_id":"fc1","name":"run","arguments":"{\"k\":1}"},"#,
            r#"{"type":"function_call_output","call_id":"fc1","output":"out"},"#,
            r#"{"role":"assistant","content":""}"#,
            r#"],"tools":[{"type":"function","name":"run","description":"d","parameters":{"type":"object","properties":{}}}],"tool_choice":"auto"}"#,
        );
        assert_eq!(json, expected);
    }

    #[test]
    fn surrogates_escapes_chunk_boundary_and_cancellation() {
        let mut big_image: Vec<u16> = vec![b'A' as u16; CHUNK + 123];
        big_image.extend([0xD800, b'x' as u16, 0xDC00, 0xD83D, 0xDE00]);

        let req = TestRequest {
            protocol: PROTO_OPENAI,
            model: "m".to_string(),
            max_tokens: 0,
            temperature: None,
            top_p: None,
            reasoning_effort: None,
            tools: vec![],
            messages: vec![TestMsg {
                role: "user".to_string(),
                text: "\x00\x08\t\n\x0b\x0c\r\x1f\"\\中文😀"
                    .encode_utf16()
                    .collect(),
                tool_call_id: None,
                images: vec![big_image],
                tool_calls: vec![],
            }],
        };
        let (json, bytes, chars) = encode_roundtrip(&req);
        assert!(json.contains(r#"\u0000\b\t\n\u000b\f\r\u001f\"\\中文😀"#));
        assert!(json.contains("data:image/jpeg;base64,"));
        assert!(json.contains("AAA?x?😀\"}}"));
        assert!(bytes as usize > CHUNK);
        assert!(chars < bytes); // CJK + emoji take more UTF-8 bytes than UTF-16 code units

        // Verify cancellation mid-stream on 2nd 32 KiB chunk
        let (desc, pool) = build_descriptor(&req);
        let mut calls = 0usize;
        let cancelled = unsafe {
            sx_llm_request_write(
                desc.as_ptr(),
                desc.len(),
                pool.0.len() as u32,
                Some(test_resolve),
                (&pool as *const VecPool).cast_mut().cast(),
                Some(cancel_on_second),
                (&mut calls as *mut usize).cast(),
                bytes,
                chars,
            )
        };
        assert_eq!(cancelled, STATUS_CANCELLED);
        assert_eq!(calls, 2);

        // Verify mismatched expected counts returns STATUS_REQUEST_ERROR
        let mut out = Vec::new();
        let mismatch = unsafe {
            sx_llm_request_write(
                desc.as_ptr(),
                desc.len(),
                pool.0.len() as u32,
                Some(test_resolve),
                (&pool as *const VecPool).cast_mut().cast(),
                Some(collect_chunks),
                (&mut out as *mut Vec<u8>).cast(),
                bytes + 1,
                chars,
            )
        };
        assert_eq!(mismatch, STATUS_REQUEST_ERROR);
    }

    #[test]
    fn anthropic_lone_surrogates_in_tool_input_and_u180e_system_compatibility() {
        // Lone surrogate inside Anthropic tool_use.input without duplicate keys -> emits '?' directly
        let mut args_with_lone: Vec<u16> = r#"{"s":"a"#.encode_utf16().collect();
        args_with_lone.push(0xD800);
        args_with_lone.extend(r#"\uD83D\uDE00\uDC00"}"#.encode_utf16());

        let req = TestRequest {
            protocol: PROTO_ANTHROPIC,
            model: "c".to_string(),
            max_tokens: 100,
            temperature: None,
            top_p: None,
            reasoning_effort: None,
            tools: vec![],
            messages: vec![TestMsg {
                role: "assistant".to_string(),
                text: vec![],
                tool_call_id: None,
                images: vec![],
                tool_calls: vec![TestCall {
                    id: "1".to_string(),
                    name: "f".to_string(),
                    args: args_with_lone,
                }],
            }],
        };
        let (json, _, _) = encode_roundtrip(&req);
        assert!(json.contains(r#""input":{"s":"a?😀?"}"#), "got {json}");

        // U+180E at system trim boundary returns COMPATIBILITY (4)
        let req_180e = TestRequest {
            protocol: PROTO_ANTHROPIC,
            model: "c".to_string(),
            max_tokens: 100,
            temperature: None,
            top_p: None,
            reasoning_effort: None,
            tools: vec![],
            messages: vec![TestMsg::simple("system", "\u{180E}sys")],
        };
        let (desc, pool) = build_descriptor(&req_180e);
        let mut b = 0u64;
        let mut c = 0u64;
        let status = unsafe {
            sx_llm_request_measure(
                desc.as_ptr(),
                desc.len(),
                pool.0.len() as u32,
                Some(test_resolve),
                (&pool as *const VecPool).cast_mut().cast(),
                &mut b,
                &mut c,
            )
        };
        assert_eq!(status, COMPATIBILITY);
    }

    #[test]
    fn rejects_invalid_descriptors_and_missing_pool_entries() {
        let pool = VecPool(vec![]);
        let mut b = 0u64;
        let mut c = 0u64;

        // Truncated header
        let short = [0u8; 10];
        assert_eq!(
            unsafe {
                sx_llm_request_measure(
                    short.as_ptr(),
                    short.len(),
                    0,
                    Some(test_resolve),
                    (&pool as *const VecPool).cast_mut().cast(),
                    &mut b,
                    &mut c,
                )
            },
            STATUS_REQUEST_ERROR
        );

        // Resolver callback failure on missing string index
        let mut valid_desc = Vec::new();
        valid_desc.extend_from_slice(&MAGIC.to_le_bytes());
        valid_desc.extend_from_slice(&1u32.to_le_bytes()); // claims pool size 1
        valid_desc.push(PROTO_OPENAI);
        valid_desc.push(0);
        valid_desc.extend_from_slice(&0u16.to_le_bytes());
        valid_desc.extend_from_slice(&0u32.to_le_bytes()); // model_idx = 0 (missing in empty VecPool)
        valid_desc.extend_from_slice(&0i32.to_le_bytes());
        valid_desc.extend_from_slice(&NONE_IDX.to_le_bytes());
        valid_desc.extend_from_slice(&NONE_IDX.to_le_bytes());
        valid_desc.extend_from_slice(&NONE_IDX.to_le_bytes());
        valid_desc.extend_from_slice(&0u32.to_le_bytes());
        valid_desc.extend_from_slice(&0u32.to_le_bytes());
        assert_eq!(
            unsafe {
                sx_llm_request_measure(
                    valid_desc.as_ptr(),
                    valid_desc.len(),
                    1,
                    Some(test_resolve),
                    (&pool as *const VecPool).cast_mut().cast(),
                    &mut b,
                    &mut c,
                )
            },
            CALLBACK_FAILED
        );
    }

    #[test]
    fn edge_cases_custom_role_whitespace_system_large_objects_and_deep_json_compatibility() {
        // 1. Whitespace-only system is omitted in Anthropic & Responses; custom role preserved in OpenAI/Responses and mapped to user in Anthropic.
        let base_msgs = || {
            vec![
                TestMsg::simple("system", "  \t\n\u{00A0}\u{2007}\u{202F}\u{3000} "),
                TestMsg::simple("developer", "custom"),
                TestMsg {
                    role: "assistant".to_string(),
                    text: "  ".encode_utf16().collect(), // non-empty blank + tool_calls -> keeps text block in Anthropic & Responses!
                    tool_call_id: None,
                    images: vec![],
                    tool_calls: vec![TestCall {
                        id: "id1".to_string(),
                        name: "fn1".to_string(),
                        args: (0..20)
                            .map(|i| format!("\"k{i}\":{i}"))
                            .collect::<Vec<_>>()
                            .join(",")
                            .pipe(|s| format!("{{{s}}}"))
                            .encode_utf16()
                            .collect(),
                    }],
                },
                TestMsg {
                    role: "user".to_string(),
                    text: "   ".encode_utf16().collect(), // blank text + image -> omits text block
                    tool_call_id: None,
                    images: vec!["IMG".encode_utf16().collect()],
                    tool_calls: vec![],
                },
            ]
        };

        trait Pipe: Sized {
            fn pipe<R>(self, f: impl FnOnce(Self) -> R) -> R {
                f(self)
            }
        }
        impl<T> Pipe for T {}

        let (anthropic_json, _, _) = encode_roundtrip(&TestRequest {
            protocol: PROTO_ANTHROPIC,
            model: "c".to_string(),
            max_tokens: 512,
            temperature: None,
            top_p: None,
            reasoning_effort: None,
            tools: vec![],
            messages: base_msgs(),
        });
        assert!(!anthropic_json.contains("\"system\""));
        assert!(anthropic_json.contains(r#""role":"user","content":[{"type":"text","text":"custom"}]"#));
        assert!(anthropic_json.contains(r#""role":"assistant","content":[{"type":"text","text":"  "},{"type":"tool_use","id":"id1","name":"fn1","input":{"k0":0,"#));
        assert!(anthropic_json.contains(r#""role":"user","content":[{"type":"image","source":{"type":"base64","media_type":"image/jpeg","data":"IMG"}}]"#));

        let (responses_json, _, _) = encode_roundtrip(&TestRequest {
            protocol: PROTO_RESPONSES,
            model: "r".to_string(),
            max_tokens: 0,
            temperature: None,
            top_p: None,
            reasoning_effort: None,
            tools: vec![],
            messages: base_msgs(),
        });
        assert!(!responses_json.contains("\"instructions\""));
        assert!(!responses_json.contains("\"max_output_tokens\""));
        assert!(responses_json.contains(r#"{"role":"developer","content":"custom"}"#));
        assert!(responses_json.contains(r#"{"role":"assistant","content":"  "}"#));
        assert!(responses_json.contains(r#"{"role":"user","content":[{"type":"input_image","image_url":"data:image/jpeg;base64,IMG"}]}"#));

        // 2. Non-RFC-8259 brace-wrapped JSON (e.g. {"a":01} or {broken} or >128 depth) triggers COMPATIBILITY fallback
        // so kotlinx.serialization.json makes the authoritative decision.
        let mut deep_args = String::new();
        for _ in 0..135 {
            deep_args.push_str("{\"a\":");
        }
        deep_args.push('1');
        for _ in 0..135 {
            deep_args.push('}');
        }
        for compat_args in [deep_args.as_str(), r#"{"a":01}"#, "{broken}"] {
            let compat_req = TestRequest {
                protocol: PROTO_ANTHROPIC,
                model: "c".to_string(),
                max_tokens: 100,
                temperature: None,
                top_p: None,
                reasoning_effort: None,
                tools: vec![],
                messages: vec![TestMsg {
                    role: "assistant".to_string(),
                    text: vec![],
                    tool_call_id: None,
                    images: vec![],
                    tool_calls: vec![TestCall {
                        id: "d".to_string(),
                        name: "f".to_string(),
                        args: compat_args.encode_utf16().collect(),
                    }],
                }],
            };
            let (desc, pool) = build_descriptor(&compat_req);
            let mut b = 0u64;
            let mut c = 0u64;
            assert_eq!(
                unsafe {
                    sx_llm_request_measure(
                        desc.as_ptr(),
                        desc.len(),
                        pool.0.len() as u32,
                        Some(test_resolve),
                        (&pool as *const VecPool).cast_mut().cast(),
                        &mut b,
                        &mut c,
                    )
                },
                COMPATIBILITY,
                "expected COMPATIBILITY for {compat_args}"
            );
        }

        // 3. Large object (>16 keys) with duplicate key triggers deduplication cleanly.
        let mut dup_args = String::from("{");
        for i in 0..18 {
            if i > 0 {
                dup_args.push(',');
            }
            dup_args.push_str(&format!("\"k{i}\":{i}"));
        }
        dup_args.push_str(",\"k0\":999}");
        let (dup_json, _, _) = encode_roundtrip(&TestRequest {
            protocol: PROTO_ANTHROPIC,
            model: "c".to_string(),
            max_tokens: 100,
            temperature: None,
            top_p: None,
            reasoning_effort: None,
            tools: vec![],
            messages: vec![TestMsg {
                role: "assistant".to_string(),
                text: vec![],
                tool_call_id: None,
                images: vec![],
                tool_calls: vec![TestCall {
                    id: "d".to_string(),
                    name: "f".to_string(),
                    args: dup_args.encode_utf16().collect(),
                }],
            }],
        });
        assert!(dup_json.contains(r#""input":{"k0":999,"k1":1,"#), "got {dup_json}");
        assert!(!dup_json.contains(r#""k0":0"#), "got {dup_json}");
    }
}
