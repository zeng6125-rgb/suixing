//! Structural JSON traversal with borrowed JVM String leaves and specialized measure/write paths.
use crate::json_encode::Write;
use crate::{STATUS_CANCELLED, STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR};
use std::ffi::c_void;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::slice;

const MAGIC: u32 = 0x314a_5853;
const COMPATIBILITY: i32 = 4;
const CALLBACK_FAILED: i32 = 5;
const MAX_PROTOCOL: usize = 4 * 1024 * 1024;
const MAX_NODES: usize = 131_072;
const MAX_DEPTH: usize = 128;
const CHUNK: usize = 32 * 1024;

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

struct Cursor<'a> {
    rest: &'a [u8],
}

impl<'a> Cursor<'a> {
    #[inline(always)]
    fn byte(&mut self) -> Result<u8, i32> {
        let (&value, tail) = self.rest.split_first().ok_or(STATUS_REQUEST_ERROR)?;
        self.rest = tail;
        Ok(value)
    }

    #[inline(always)]
    fn integer(&mut self) -> Result<u32, i32> {
        if self.rest.len() < 4 {
            return Err(STATUS_REQUEST_ERROR);
        }
        let (head, tail) = self.rest.split_at(4);
        self.rest = tail;
        Ok(u32::from_le_bytes([head[0], head[1], head[2], head[3]]))
    }

    #[inline(always)]
    fn reference(&mut self, count: u32) -> Result<u32, i32> {
        let value = self.integer()?;
        if value >= count {
            return Err(STATUS_REQUEST_ERROR);
        }
        Ok(value)
    }

    #[inline(always)]
    fn count(&mut self) -> Result<usize, i32> {
        let value = self.integer()? as usize;
        if value > MAX_NODES {
            return Err(COMPATIBILITY);
        }
        Ok(value)
    }

    #[inline(always)]
    fn take_words(&mut self, count: usize) -> Result<&'a [u8], i32> {
        let byte_len = count.checked_mul(4).ok_or(STATUS_REQUEST_ERROR)?;
        if self.rest.len() < byte_len {
            return Err(STATUS_REQUEST_ERROR);
        }
        let (head, tail) = self.rest.split_at(byte_len);
        self.rest = tail;
        Ok(head)
    }
}

fn validate_node(
    cursor: &mut Cursor<'_>,
    pool: u32,
    depth: usize,
    nodes: &mut usize,
) -> Result<(), i32> {
    *nodes += 1;
    if depth > MAX_DEPTH || *nodes > MAX_NODES {
        return Err(COMPATIBILITY);
    }
    match cursor.byte()? {
        1 | 2 => {
            cursor.reference(pool)?;
        }
        3 => {
            let count = cursor.count()?;
            let words = cursor.take_words(count)?;
            for chunk in words.chunks_exact(4) {
                let value = u32::from_le_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]);
                if value >= pool {
                    return Err(STATUS_REQUEST_ERROR);
                }
            }
        }
        4 => {
            for _ in 0..cursor.count()? {
                validate_node(cursor, pool, depth + 1, nodes)?;
            }
        }
        5 => {
            for _ in 0..cursor.count()? {
                cursor.reference(pool)?;
                validate_node(cursor, pool, depth + 1, nodes)?;
            }
        }
        _ => return Err(STATUS_REQUEST_ERROR),
    }
    Ok(())
}

fn validate(bytes: &[u8], pool: u32) -> Result<(), i32> {
    if !(12..=MAX_PROTOCOL).contains(&bytes.len()) || pool as usize > MAX_NODES {
        return Err(COMPATIBILITY);
    }
    let mut cursor = Cursor { rest: bytes };
    if cursor.integer()? != MAGIC || cursor.integer()? != pool {
        return Err(STATUS_REQUEST_ERROR);
    }
    let expected = cursor.count()?;
    let mut nodes = 0;
    validate_node(&mut cursor, pool, 0, &mut nodes)?;
    if !cursor.rest.is_empty() || nodes != expected {
        return Err(STATUS_REQUEST_ERROR);
    }
    Ok(())
}

trait JsonSink {
    fn ascii(&mut self, byte: u8) -> Result<(), i32>;
    fn quote_open(&mut self) -> Result<(), i32> {
        self.ascii(b'"')
    }
    fn quote_close(&mut self) -> Result<(), i32> {
        self.ascii(b'"')
    }
    fn string(&mut self, units: &[u16], quoted: bool, escaping: bool) -> Result<(), i32>;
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
    fn quote_open(&mut self) -> Result<(), i32> {
        self.add(2, 2)
    }

    #[inline(always)]
    fn quote_close(&mut self) -> Result<(), i32> {
        Ok(())
    }

    #[inline(always)]
    fn string(&mut self, units: &[u16], quoted: bool, escaping: bool) -> Result<(), i32> {
        if escaping {
            self.count_string::<true>(units, quoted)
        } else {
            self.count_string::<false>(units, quoted)
        }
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

    #[inline(always)]
    fn string(&mut self, units: &[u16], quoted: bool, escaping: bool) -> Result<(), i32> {
        if escaping {
            self.write_string::<true>(units, quoted)
        } else {
            self.write_string::<false>(units, quoted)
        }
    }
}

struct Leaf<'a, S: JsonSink> {
    sink: &'a mut S,
    quoted: bool,
    escaping: bool,
}

unsafe extern "C" fn consume<S: JsonSink>(
    context: *mut c_void,
    units: *const u16,
    len: usize,
) -> i32 {
    if context.is_null()
        || (units.is_null() && len != 0)
        || len > i32::MAX as usize
        || len > isize::MAX as usize / 2
    {
        return STATUS_REQUEST_ERROR;
    }
    // Catch here as well: a panic must not unwind through the synchronous C++ resolver frame.
    let result = catch_unwind(AssertUnwindSafe(|| {
        let leaf = unsafe { &mut *context.cast::<Leaf<'_, S>>() };
        let units = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(units, len) }
        };
        leaf.sink.string(units, leaf.quoted, leaf.escaping)
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[inline(always)]
fn resolve_string<S: JsonSink>(
    sink: &mut S,
    resolve: Resolve,
    context: *mut c_void,
    index: u32,
    quoted: bool,
    escaping: bool,
) -> Result<(), i32> {
    let mut leaf = Leaf {
        sink,
        quoted,
        escaping,
    };
    // JNI borrows one jstring, invokes consume synchronously, then releases its chars/local ref.
    let status = unsafe {
        resolve(
            context,
            index,
            consume::<S>,
            (&mut leaf as *mut Leaf<'_, S>).cast(),
        )
    };
    if status == STATUS_OK {
        Ok(())
    } else {
        Err(if status < 0 { CALLBACK_FAILED } else { status })
    }
}

fn write_node<S: JsonSink>(
    cursor: &mut Cursor<'_>,
    sink: &mut S,
    resolve: Resolve,
    context: *mut c_void,
) -> Result<(), i32> {
    match cursor.byte()? {
        1 => resolve_string(sink, resolve, context, cursor.integer()?, false, false)?,
        2 => resolve_string(sink, resolve, context, cursor.integer()?, true, true)?,
        3 => {
            let count = cursor.integer()? as usize;
            let words = cursor.take_words(count)?;
            sink.quote_open()?;
            for chunk in words.chunks_exact(4) {
                let index = u32::from_le_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]);
                resolve_string(sink, resolve, context, index, false, true)?;
            }
            sink.quote_close()?;
        }
        4 => {
            sink.ascii(b'[')?;
            for index in 0..cursor.integer()? {
                if index > 0 {
                    sink.ascii(b',')?;
                }
                write_node(cursor, sink, resolve, context)?;
            }
            sink.ascii(b']')?;
        }
        5 => {
            sink.ascii(b'{')?;
            for index in 0..cursor.integer()? {
                if index > 0 {
                    sink.ascii(b',')?;
                }
                resolve_string(sink, resolve, context, cursor.integer()?, true, true)?;
                sink.ascii(b':')?;
                write_node(cursor, sink, resolve, context)?;
            }
            sink.ascii(b'}')?;
        }
        _ => return Err(STATUS_REQUEST_ERROR),
    }
    Ok(())
}

/// # Safety
/// Metadata is readable throughout the call; resolver/context synchronously retain one String leaf.
/// The aligned writable counts remain valid until return. No writes occur during measurement.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_json_document_measure(
    protocol: *const u8,
    len: usize,
    pool: u32,
    resolve: Option<Resolve>,
    context: *mut c_void,
    bytes: *mut u64,
    chars: *mut u64,
) -> i32 {
    if protocol.is_null() || bytes.is_null() || chars.is_null() || resolve.is_none() {
        return STATUS_REQUEST_ERROR;
    }
    if len > MAX_PROTOCOL {
        return COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let protocol = unsafe { slice::from_raw_parts(protocol, len) };
        validate(protocol, pool)?;
        let mut counter = MeasureCounter { bytes: 0, chars: 0 };
        write_node(
            &mut Cursor {
                rest: &protocol[12..],
            },
            &mut counter,
            resolve.unwrap(),
            context,
        )?;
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
/// Resolver and output callbacks/context stay valid on this calling thread. Metadata is immutable
/// and expected counts come from measurement of this same private String pool. Errors after the
/// first output chunk propagate; callers must not replay using a fallback writer.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_json_document_write(
    protocol: *const u8,
    len: usize,
    pool: u32,
    resolve: Option<Resolve>,
    context: *mut c_void,
    write: Option<Write>,
    write_context: *mut c_void,
    expected_bytes: u64,
    expected_chars: u64,
) -> i32 {
    if protocol.is_null() || resolve.is_none() || write.is_none() || len > MAX_PROTOCOL {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let protocol = unsafe { slice::from_raw_parts(protocol, len) };
        validate(protocol, pool)?;
        let mut writer = ChunkWriter::new(write.unwrap(), write_context, expected_bytes);
        write_node(
            &mut Cursor {
                rest: &protocol[12..],
            },
            &mut writer,
            resolve.unwrap(),
            context,
        )?;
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
    use crate::json_encode::Encoder;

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

    fn u16s(s: &str) -> Vec<u16> {
        s.encode_utf16().collect()
    }

    fn build_sample_protocol() -> (Vec<u8>, VecPool, Vec<u8>, u64) {
        let mut strings: Vec<Vec<u16>> = Vec::new();
        let mut intern = |u: Vec<u16>| -> u32 {
            let idx = strings.len() as u32;
            strings.push(u);
            idx
        };
        let k_empty = intern(vec![]);
        let k_raw = intern(u16s("raw"));
        let v_raw = intern(u16s("123.45"));
        let k_text = intern(u16s("text\"\\"));
        let v_text = intern(u16s("\x00\x08\t\n\x0b\x0c\r\x1f中文😀\"\\end"));
        let k_frags = intern(u16s("image"));
        let f0 = intern(u16s("data:image/jpeg;base64,"));
        let f1 = intern(vec![b'A' as u16; CHUNK + 17]);
        let f2 = intern(vec![0xD800, b'z' as u16, 0xDC00, 0xD83D, 0xDE00]);
        let k_arr = intern(u16s("arr"));
        let a0 = intern(u16s("first\u{00e9}\u{07ff}\u{0800}"));
        let a1 = intern(u16s("true"));

        let mut oracle_out = Vec::new();
        let mut oracle_enc = Encoder::new(
            Some(collect_chunks as Write),
            (&mut oracle_out as *mut Vec<u8>).cast(),
        );
        oracle_enc.ascii(b'{').unwrap();
        oracle_enc
            .string(&strings[k_empty as usize], true, true)
            .unwrap();
        oracle_enc.ascii(b':').unwrap();
        oracle_enc.ascii(b'[').unwrap();
        oracle_enc.ascii(b']').unwrap();
        oracle_enc.ascii(b',').unwrap();
        oracle_enc
            .string(&strings[k_raw as usize], true, true)
            .unwrap();
        oracle_enc.ascii(b':').unwrap();
        oracle_enc
            .string(&strings[v_raw as usize], false, false)
            .unwrap();
        oracle_enc.ascii(b',').unwrap();
        oracle_enc
            .string(&strings[k_text as usize], true, true)
            .unwrap();
        oracle_enc.ascii(b':').unwrap();
        oracle_enc
            .string(&strings[v_text as usize], true, true)
            .unwrap();
        oracle_enc.ascii(b',').unwrap();
        oracle_enc
            .string(&strings[k_frags as usize], true, true)
            .unwrap();
        oracle_enc.ascii(b':').unwrap();
        oracle_enc.ascii(b'"').unwrap();
        oracle_enc
            .string(&strings[f0 as usize], false, true)
            .unwrap();
        oracle_enc
            .string(&strings[f1 as usize], false, true)
            .unwrap();
        oracle_enc
            .string(&strings[f2 as usize], false, true)
            .unwrap();
        oracle_enc.ascii(b'"').unwrap();
        oracle_enc.ascii(b',').unwrap();
        oracle_enc
            .string(&strings[k_arr as usize], true, true)
            .unwrap();
        oracle_enc.ascii(b':').unwrap();
        oracle_enc.ascii(b'[').unwrap();
        oracle_enc
            .string(&strings[a0 as usize], true, true)
            .unwrap();
        oracle_enc.ascii(b',').unwrap();
        oracle_enc
            .string(&strings[a1 as usize], false, false)
            .unwrap();
        oracle_enc.ascii(b']').unwrap();
        oracle_enc.ascii(b'}').unwrap();
        let (exp_bytes, exp_chars) = oracle_enc.finish().unwrap();
        assert_eq!(exp_bytes as usize, oracle_out.len());

        let mut proto = Vec::new();
        proto.extend_from_slice(&MAGIC.to_le_bytes());
        proto.extend_from_slice(&(strings.len() as u32).to_le_bytes());
        proto.extend_from_slice(&8u32.to_le_bytes()); // total nodes
        // Root object with 5 entries
        proto.push(5);
        proto.extend_from_slice(&5u32.to_le_bytes());
        // 1: empty array
        proto.extend_from_slice(&k_empty.to_le_bytes());
        proto.push(4);
        proto.extend_from_slice(&0u32.to_le_bytes());
        // 2: raw
        proto.extend_from_slice(&k_raw.to_le_bytes());
        proto.push(1);
        proto.extend_from_slice(&v_raw.to_le_bytes());
        // 3: text
        proto.extend_from_slice(&k_text.to_le_bytes());
        proto.push(2);
        proto.extend_from_slice(&v_text.to_le_bytes());
        // 4: fragments
        proto.extend_from_slice(&k_frags.to_le_bytes());
        proto.push(3);
        proto.extend_from_slice(&3u32.to_le_bytes());
        proto.extend_from_slice(&f0.to_le_bytes());
        proto.extend_from_slice(&f1.to_le_bytes());
        proto.extend_from_slice(&f2.to_le_bytes());
        // 5: array [a0, raw a1]
        proto.extend_from_slice(&k_arr.to_le_bytes());
        proto.push(4);
        proto.extend_from_slice(&2u32.to_le_bytes());
        proto.push(2);
        proto.extend_from_slice(&a0.to_le_bytes());
        proto.push(1);
        proto.extend_from_slice(&a1.to_le_bytes());

        (proto, VecPool(strings), oracle_out, exp_chars)
    }

    #[test]
    fn measure_and_write_match_encoder_oracle_across_chunks_escapes_and_fragments() {
        let (proto, pool, expected_out, expected_chars) = build_sample_protocol();
        let mut bytes = 0u64;
        let mut chars = 0u64;
        let status = unsafe {
            sx_json_document_measure(
                proto.as_ptr(),
                proto.len(),
                pool.0.len() as u32,
                Some(test_resolve),
                (&pool as *const VecPool).cast_mut().cast(),
                &mut bytes,
                &mut chars,
            )
        };
        assert_eq!(status, STATUS_OK);
        assert_eq!(bytes, expected_out.len() as u64);
        assert_eq!(chars, expected_chars);

        let mut actual_out = Vec::new();
        let write_status = unsafe {
            sx_json_document_write(
                proto.as_ptr(),
                proto.len(),
                pool.0.len() as u32,
                Some(test_resolve),
                (&pool as *const VecPool).cast_mut().cast(),
                Some(collect_chunks),
                (&mut actual_out as *mut Vec<u8>).cast(),
                bytes,
                chars,
            )
        };
        assert_eq!(write_status, STATUS_OK);
        assert_eq!(actual_out, expected_out);
    }

    #[test]
    fn rejects_mismatched_expectations_invalid_protocol_and_propagates_cancellation() {
        let (proto, pool, _expected_out, expected_chars) = build_sample_protocol();

        // Cancellation on second 32 KiB flush.
        let mut chunk_calls = 0usize;
        let cancelled = unsafe {
            sx_json_document_write(
                proto.as_ptr(),
                proto.len(),
                pool.0.len() as u32,
                Some(test_resolve),
                (&pool as *const VecPool).cast_mut().cast(),
                Some(cancel_on_second),
                (&mut chunk_calls as *mut usize).cast(),
                expected_chars,
                expected_chars,
            )
        };
        assert_eq!(cancelled, STATUS_CANCELLED);
        assert_eq!(chunk_calls, 2);

        // Wrong expected counts (too tiny) fails cleanly after write without buffer panic.
        let mut dummy_out = Vec::new();
        let mismatch = unsafe {
            sx_json_document_write(
                proto.as_ptr(),
                proto.len(),
                pool.0.len() as u32,
                Some(test_resolve),
                (&pool as *const VecPool).cast_mut().cast(),
                Some(collect_chunks),
                (&mut dummy_out as *mut Vec<u8>).cast(),
                1,
                1,
            )
        };
        assert_eq!(mismatch, STATUS_REQUEST_ERROR);

        // Invalid fragment pool reference is rejected before invoking resolve.
        let mut bad = vec![];
        bad.extend_from_slice(&MAGIC.to_le_bytes());
        bad.extend_from_slice(&1u32.to_le_bytes()); // pool=1
        bad.extend_from_slice(&1u32.to_le_bytes()); // nodes=1
        bad.push(3);
        bad.extend_from_slice(&1u32.to_le_bytes());
        bad.extend_from_slice(&99u32.to_le_bytes());
        let mut b = 0u64;
        let mut c = 0u64;
        assert_eq!(
            unsafe {
                sx_json_document_measure(
                    bad.as_ptr(),
                    bad.len(),
                    1,
                    Some(test_resolve),
                    (&pool as *const VecPool).cast_mut().cast(),
                    &mut b,
                    &mut c,
                )
            },
            STATUS_REQUEST_ERROR
        );

        // Exceeding MAX_DEPTH (128) returns COMPATIBILITY (4) without invoking resolve.
        let deep_nodes = MAX_DEPTH + 2;
        let mut deep = Vec::new();
        deep.extend_from_slice(&MAGIC.to_le_bytes());
        deep.extend_from_slice(&0u32.to_le_bytes()); // pool=0
        deep.extend_from_slice(&(deep_nodes as u32).to_le_bytes());
        for _ in 0..deep_nodes - 1 {
            deep.push(4);
            deep.extend_from_slice(&1u32.to_le_bytes());
        }
        deep.push(4);
        deep.extend_from_slice(&0u32.to_le_bytes());
        assert_eq!(
            unsafe {
                sx_json_document_measure(
                    deep.as_ptr(),
                    deep.len(),
                    0,
                    Some(test_resolve),
                    (&pool as *const VecPool).cast_mut().cast(),
                    &mut b,
                    &mut c,
                )
            },
            COMPATIBILITY
        );

        // Missing resolver string reference returns CALLBACK_FAILED (5).
        let mut missing_ref = Vec::new();
        missing_ref.extend_from_slice(&MAGIC.to_le_bytes());
        missing_ref.extend_from_slice(&999u32.to_le_bytes()); // claimed pool
        missing_ref.extend_from_slice(&1u32.to_le_bytes());
        missing_ref.push(2);
        missing_ref.extend_from_slice(&998u32.to_le_bytes());
        assert_eq!(
            unsafe {
                sx_json_document_measure(
                    missing_ref.as_ptr(),
                    missing_ref.len(),
                    999,
                    Some(test_resolve),
                    (&pool as *const VecPool).cast_mut().cast(),
                    &mut b,
                    &mut c,
                )
            },
            CALLBACK_FAILED
        );
    }
}
