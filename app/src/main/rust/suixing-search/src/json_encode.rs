//! Exact Kotlin JsonPrimitive quoting followed by UTF-8 encoding, with bounded output chunks.
use crate::{STATUS_CANCELLED, STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR};
use std::ffi::c_void;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::slice;
pub(super) type Write = unsafe extern "C" fn(*mut c_void, *const u8, usize) -> bool;
const CHUNK: usize = 32 * 1024;

#[inline]
fn is_plain_ascii(unit: u16, escaping: bool) -> bool {
    unit < 128 && (!escaping || (unit >= 32 && unit != 34 && unit != 92))
}

pub(super) struct Encoder {
    callback: Option<Write>,
    context: *mut c_void,
    buffer: Vec<u8>,
    bytes: u64,
    chars: u64,
}
impl Encoder {
    pub(super) fn new(callback: Option<Write>, context: *mut c_void) -> Self {
        Self {
            callback,
            context,
            buffer: if callback.is_some() {
                Vec::with_capacity(CHUNK)
            } else {
                Vec::new()
            },
            bytes: 0,
            chars: 0,
        }
    }
    fn flush(&mut self) -> Result<(), i32> {
        if let Some(write) = self.callback {
            if !self.buffer.is_empty()
                && !unsafe { write(self.context, self.buffer.as_ptr(), self.buffer.len()) }
            {
                return Err(STATUS_CANCELLED);
            }
            self.buffer.clear();
        }
        Ok(())
    }
    fn emit(&mut self, token: &[u8], chars: usize) -> Result<(), i32> {
        self.bytes = self
            .bytes
            .checked_add(token.len() as u64)
            .ok_or(STATUS_REQUEST_ERROR)?;
        self.chars = self
            .chars
            .checked_add(chars as u64)
            .ok_or(STATUS_REQUEST_ERROR)?;
        if self.callback.is_some() {
            if self.buffer.len() + token.len() > CHUNK {
                self.flush()?;
            }
            self.buffer.extend_from_slice(token);
        }
        Ok(())
    }
    pub(super) fn ascii(&mut self, byte: u8) -> Result<(), i32> {
        self.emit(&[byte], 1)
    }
    fn emit_ascii_run(&mut self, units: &[u16], escaping: bool) -> Result<usize, i32> {
        let mut index = 0;
        while index < units.len() && is_plain_ascii(units[index], escaping) {
            // Bound scans by the next write so cancellation keeps its original chunk boundary.
            let limit = if self.callback.is_some() {
                if self.buffer.len() == CHUNK {
                    self.flush()?;
                }
                (index + CHUNK - self.buffer.len()).min(units.len())
            } else {
                units.len()
            };
            let start = index;
            index += 1;
            while index + 4 <= limit
                && is_plain_ascii(units[index], escaping)
                && is_plain_ascii(units[index + 1], escaping)
                && is_plain_ascii(units[index + 2], escaping)
                && is_plain_ascii(units[index + 3], escaping)
            {
                index += 4;
            }
            while index < limit && is_plain_ascii(units[index], escaping) {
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
            if self.callback.is_some() {
                self.buffer.reserve(run.len());
                let buf_start = self.buffer.len();
                // SAFETY: `reserve(run.len())` guarantees space and every byte in
                // `buf_start..buf_start + run.len()` is initialized before `set_len`.
                unsafe {
                    let dst = self.buffer.as_mut_ptr().add(buf_start);
                    for (offset, &unit) in run.iter().enumerate() {
                        *dst.add(offset) = unit as u8;
                    }
                    self.buffer.set_len(buf_start + run.len());
                }
            }
        }
        Ok(index)
    }
    /// Fragments escape without quotes; raw literals neither escape nor quote.
    pub(super) fn string(
        &mut self,
        units: &[u16],
        quoted: bool,
        escaping: bool,
    ) -> Result<(), i32> {
        if quoted {
            self.ascii(b'"')?;
        }
        let mut index = 0;
        while index < units.len() {
            let unit = units[index];
            if is_plain_ascii(unit, escaping) {
                index += self.emit_ascii_run(&units[index..], escaping)?;
                continue;
            }
            let escaped = if escaping {
                match unit {
                    8 => Some(b'b'),
                    9 => Some(b't'),
                    10 => Some(b'n'),
                    12 => Some(b'f'),
                    13 => Some(b'r'),
                    34 => Some(b'"'),
                    92 => Some(b'\\'),
                    _ => None,
                }
            } else {
                None
            };
            if let Some(ch) = escaped {
                self.emit(&[b'\\', ch], 2)?;
                index += 1;
            } else if escaping && unit < 32 {
                const HEX: &[u8; 16] = b"0123456789abcdef";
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
                let text = char::from_u32(cp)
                    .ok_or(STATUS_REQUEST_ERROR)?
                    .encode_utf8(&mut utf8);
                self.emit(text.as_bytes(), count)?;
                index += count;
            }
        }
        if quoted {
            self.ascii(b'"')?;
        }
        Ok(())
    }
    pub(super) fn finish(mut self) -> Result<(u64, u64), i32> {
        self.flush()?;
        Ok((self.bytes, self.chars))
    }
}

pub(super) fn encode(
    units: &[u16],
    quoted: bool,
    callback: Option<Write>,
    context: *mut c_void,
) -> Result<(u64, u64), i32> {
    let mut encoder = Encoder::new(callback, context);
    encoder.string(units, quoted, true)?;
    encoder.finish()
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_json_measure(
    text: *const u16,
    len: usize,
    bytes: *mut u64,
    chars: *mut u64,
) -> i32 {
    if bytes.is_null()
        || chars.is_null()
        || (len != 0 && text.is_null())
        || len > i32::MAX as usize
        || len > isize::MAX as usize / 2
    {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let units = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(text, len) }
        };
        let (b, c) = encode(units, true, None, std::ptr::null_mut())?;
        unsafe {
            bytes.write(b);
            chars.write(c);
        }
        Ok::<(), i32>(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(e)) => e,
        Err(_) => STATUS_PANIC,
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_json_write(
    text: *const u16,
    len: usize,
    quoted: bool,
    callback: Option<Write>,
    context: *mut c_void,
) -> i32 {
    if callback.is_none()
        || (len != 0 && text.is_null())
        || len > i32::MAX as usize
        || len > isize::MAX as usize / 2
    {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let units = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(text, len) }
        };
        encode(units, quoted, callback, context).map(|_| ())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(e)) => e,
        Err(_) => STATUS_PANIC,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Instant;

    fn scalar_ref_encode(units: &[u16], quoted: bool, escaping: bool) -> (Vec<u8>, u64, u64) {
        let mut out = Vec::new();
        let mut chars = 0u64;
        if quoted {
            out.push(b'"');
            chars += 1;
        }
        let mut index = 0;
        while index < units.len() {
            let unit = units[index];
            let escaped = if escaping {
                match unit {
                    8 => Some(b'b'),
                    9 => Some(b't'),
                    10 => Some(b'n'),
                    12 => Some(b'f'),
                    13 => Some(b'r'),
                    34 => Some(b'"'),
                    92 => Some(b'\\'),
                    _ => None,
                }
            } else {
                None
            };
            if let Some(ch) = escaped {
                out.extend_from_slice(&[b'\\', ch]);
                chars += 2;
                index += 1;
            } else if escaping && unit < 32 {
                const HEX: &[u8; 16] = b"0123456789abcdef";
                out.extend_from_slice(&[
                    b'\\',
                    b'u',
                    b'0',
                    b'0',
                    HEX[(unit >> 4) as usize],
                    HEX[(unit & 15) as usize],
                ]);
                chars += 6;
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
                let text = char::from_u32(cp).unwrap().encode_utf8(&mut utf8);
                out.extend_from_slice(text.as_bytes());
                chars += count as u64;
                index += count;
            }
        }
        if quoted {
            out.push(b'"');
            chars += 1;
        }
        let bytes = out.len() as u64;
        (out, bytes, chars)
    }

    unsafe extern "C" fn collect_cb(ctx: *mut c_void, ptr: *const u8, len: usize) -> bool {
        assert!(len <= CHUNK);
        let out = unsafe { &mut *(ctx as *mut Vec<u8>) };
        out.extend_from_slice(unsafe { slice::from_raw_parts(ptr, len) });
        true
    }

    unsafe extern "C" fn cancel_after_second_cb(
        ctx: *mut c_void,
        _ptr: *const u8,
        _len: usize,
    ) -> bool {
        let count = unsafe { &mut *(ctx as *mut usize) };
        *count += 1;
        *count < 2
    }

    #[test]
    fn fast_chunked_encoder_matches_scalar_oracle_across_edge_cases() {
        let mut cases: Vec<Vec<u16>> = vec![
            vec![],
            "plain ascii".encode_utf16().collect(),
            "\x00\x08\t\n\x0b\x0c\r\x1f\"\\hello\x7f"
                .encode_utf16()
                .collect(),
            "prefix\n中文😀middle\"quote\\slash\t\r\nsuffix"
                .encode_utf16()
                .collect(),
            vec![0xD800, b'a' as u16, 0xDC00, 0xD83D, 0xDE00, 0xD800],
            "a\\b\"c\nd\u{0001}e"
                .repeat(12_000)
                .encode_utf16()
                .collect(),
        ];
        // Include surrogate pairs and escapes straddling the 32 KiB chunk boundary.
        let mut boundary = vec![b'x' as u16; CHUNK - 2];
        boundary.extend([0xD83D, 0xDE00, b'"' as u16, b'y' as u16]);
        cases.push(boundary);

        for units in &cases {
            for &quoted in &[false, true] {
                for &escaping in &[false, true] {
                    let (exp_out, exp_bytes, exp_chars) =
                        scalar_ref_encode(units, quoted, escaping);

                    let mut actual_out = Vec::new();
                    let mut enc =
                        Encoder::new(Some(collect_cb), (&mut actual_out as *mut Vec<u8>).cast());
                    enc.string(units, quoted, escaping).unwrap();
                    let (act_bytes, act_chars) = enc.finish().unwrap();
                    assert_eq!(actual_out, exp_out);
                    assert_eq!((act_bytes, act_chars), (exp_bytes, exp_chars));

                    let mut meas_enc = Encoder::new(None, std::ptr::null_mut());
                    meas_enc.string(units, quoted, escaping).unwrap();
                    let (m_bytes, m_chars) = meas_enc.finish().unwrap();
                    assert_eq!((m_bytes, m_chars), (exp_bytes, exp_chars));

                    if escaping {
                        let mut mb = 0u64;
                        let mut mc = 0u64;
                        let (_, q_bytes, q_chars) = scalar_ref_encode(units, true, true);
                        assert_eq!(
                            unsafe {
                                sx_json_measure(units.as_ptr(), units.len(), &mut mb, &mut mc)
                            },
                            STATUS_OK
                        );
                        assert_eq!((mb, mc), (q_bytes, q_chars));
                    }
                }
            }
        }

        let big: Vec<u16> = "a".repeat(CHUNK * 3).encode_utf16().collect();
        let mut calls = 0usize;
        assert_eq!(
            unsafe {
                sx_json_write(
                    big.as_ptr(),
                    big.len(),
                    true,
                    Some(cancel_after_second_cb),
                    (&mut calls as *mut usize).cast(),
                )
            },
            STATUS_CANCELLED
        );
        assert_eq!(calls, 2);
    }

    #[test]
    #[ignore = "host timing probe: verifies chunked UTF-16 JSON escaping throughput vs scalar oracle"]
    fn json_encode_timing_probe() {
        let units: Vec<u16> = "line \"key\" = value\\path\t中文😀\n"
            .repeat(8_000)
            .encode_utf16()
            .collect();

        let fast_start = Instant::now();
        let mut fast_sum = 0u64;
        for _ in 0..30 {
            let mut out = Vec::with_capacity(units.len() * 2);
            let mut enc = Encoder::new(Some(collect_cb), (&mut out as *mut Vec<u8>).cast());
            enc.string(&units, true, true).unwrap();
            let (b, c) = enc.finish().unwrap();
            fast_sum ^= b ^ c ^ out.len() as u64;
        }
        let fast_elapsed = fast_start.elapsed();

        let oracle_start = Instant::now();
        let mut oracle_sum = 0u64;
        for _ in 0..30 {
            let (out, b, c) = scalar_ref_encode(&units, true, true);
            oracle_sum ^= b ^ c ^ out.len() as u64;
        }
        let oracle_elapsed = oracle_start.elapsed();
        assert_eq!(fast_sum, oracle_sum);
        println!(
            "json_encode_timing_probe: 30x{} units -> fast={:?}, scalar={:?}, speedup={:.2}x",
            units.len(),
            fast_elapsed,
            oracle_elapsed,
            oracle_elapsed.as_secs_f64() / fast_elapsed.as_secs_f64().max(1e-9)
        );
    }
}
