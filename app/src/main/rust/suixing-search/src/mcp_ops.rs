//! Pure deterministic MCP protocol string/command parsing and tool-name normalization over UTF-16.
//!
//! Mirrors `McpProtocol.splitCommand`, `McpProtocol.parseEnv`, `McpProtocol.parseHeaders`, and
//! `McpManager.mcpToolName` with exact UTF-16 code-unit and Kotlin `Char.isWhitespace()` semantics.

use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer, java_whitespace};
use std::collections::HashMap;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::{ptr, slice};

const STATUS_COMPATIBILITY: i32 = 4;
const MAX_INPUT_UNITS: usize = 1024 * 1024;
const MAX_OUTPUT_BYTES: usize = 16 * 1024 * 1024;
const MCP_TOOL_NAME_MAX: usize = 64;
const MCP_SERVER_SLICE: usize = 24;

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
fn trim_u16(units: &[u16]) -> &[u16] {
    let mut start = 0usize;
    let mut end = units.len();
    while start < end && is_kotlin_whitespace_u16(units[start]) {
        start += 1;
    }
    while end > start && is_kotlin_whitespace_u16(units[end - 1]) {
        end -= 1;
    }
    &units[start..end]
}

fn initialize(output: *mut SearchBuffer) -> bool {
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

fn emit(output: *mut SearchBuffer, work: impl FnOnce() -> Result<Vec<u8>, i32>) -> i32 {
    let result = catch_unwind(AssertUnwindSafe(|| {
        let data = work()?;
        if data.len() > MAX_OUTPUT_BYTES {
            return Err(STATUS_COMPATIBILITY);
        }
        let owned = data.into_boxed_slice();
        let len = owned.len();
        let ptr = Box::into_raw(owned) as *mut u8;
        // SAFETY: validated output pointer before calling emit.
        unsafe { output.write(SearchBuffer { data: ptr, len }) };
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[inline]
fn push_u16_slice(out: &mut Vec<u8>, units: &[u16]) -> Result<(), i32> {
    let added = 4usize
        .checked_add(units.len().saturating_mul(2))
        .ok_or(STATUS_COMPATIBILITY)?;
    if out.len().saturating_add(added) > MAX_OUTPUT_BYTES {
        return Err(STATUS_COMPATIBILITY);
    }
    out.extend_from_slice(&(units.len() as u32).to_le_bytes());
    #[cfg(target_endian = "little")]
    {
        let raw = unsafe {
            slice::from_raw_parts(units.as_ptr().cast::<u8>(), std::mem::size_of_val(units))
        };
        out.extend_from_slice(raw);
    }
    #[cfg(target_endian = "big")]
    {
        for &u in units {
            out.extend_from_slice(&u.to_le_bytes());
        }
    }
    Ok(())
}

pub(crate) fn split_command_u16(units: &[u16]) -> Result<Vec<u8>, i32> {
    let mut out = Vec::with_capacity(4 + units.len().saturating_mul(2).min(4096));
    out.extend_from_slice(&0u32.to_le_bytes());
    let mut count = 0u32;
    let mut current: Vec<u16> = Vec::with_capacity(units.len().min(128));
    let mut quote: u16 = 0;
    let mut escaped = false;

    for &ch in units {
        if escaped {
            current.push(ch);
            escaped = false;
        } else if ch == b'\\' as u16 && quote != b'\'' as u16 {
            escaped = true;
        } else if quote != 0 && ch == quote {
            quote = 0;
        } else if quote != 0 {
            current.push(ch);
        } else if ch == b'"' as u16 || ch == b'\'' as u16 {
            quote = ch;
        } else if is_kotlin_whitespace_u16(ch) {
            if !current.is_empty() {
                push_u16_slice(&mut out, &current)?;
                current.clear();
                count = count.checked_add(1).ok_or(STATUS_COMPATIBILITY)?;
            }
        } else {
            current.push(ch);
        }
    }
    if !current.is_empty() {
        push_u16_slice(&mut out, &current)?;
        count = count.checked_add(1).ok_or(STATUS_COMPATIBILITY)?;
    }
    out[..4].copy_from_slice(&count.to_le_bytes());
    Ok(out)
}

pub(crate) fn parse_kv_lines_u16(units: &[u16], sep: u16) -> Result<Vec<u8>, i32> {
    let mut pairs: Vec<(&[u16], &[u16])> = Vec::new();
    let mut slots: HashMap<&[u16], usize> = HashMap::new();
    let mut pos = 0usize;
    let len = units.len();

    while pos <= len {
        let line_start = pos;
        while pos < len && units[pos] != b'\n' as u16 && units[pos] != b'\r' as u16 {
            pos += 1;
        }
        let line = trim_u16(&units[line_start..pos]);
        if !line.is_empty() && line[0] != b'#' as u16 {
            if let Some(sep_idx) = line.iter().position(|&u| u == sep) {
                let key = trim_u16(&line[..sep_idx]);
                let val = trim_u16(&line[sep_idx + 1..]);
                if let Some(&slot) = slots.get(key) {
                    pairs[slot].1 = val;
                } else {
                    let slot = pairs.len();
                    slots.insert(key, slot);
                    pairs.push((key, val));
                }
            }
        }
        if pos >= len {
            break;
        }
        if units[pos] == b'\r' as u16 {
            pos += 1;
            if pos < len && units[pos] == b'\n' as u16 {
                pos += 1;
            }
        } else {
            pos += 1;
        }
    }

    let mut total_bytes = 4usize;
    for &(k, v) in &pairs {
        total_bytes = total_bytes
            .checked_add(8)
            .and_then(|n| n.checked_add(k.len().saturating_mul(2)))
            .and_then(|n| n.checked_add(v.len().saturating_mul(2)))
            .ok_or(STATUS_COMPATIBILITY)?;
        if total_bytes > MAX_OUTPUT_BYTES {
            return Err(STATUS_COMPATIBILITY);
        }
    }
    let mut out = Vec::with_capacity(total_bytes);
    out.extend_from_slice(&(pairs.len() as u32).to_le_bytes());
    for (k, v) in pairs {
        push_u16_slice(&mut out, k)?;
        push_u16_slice(&mut out, v)?;
    }
    Ok(out)
}

#[inline]
fn sanitize_mcp_unit(unit: u16) -> u8 {
    if unit < 0x80 {
        let b = unit as u8;
        if b.is_ascii_alphanumeric() || b == b'_' || b == b'-' {
            return b;
        }
    }
    b'_'
}

fn format_u32_hex_lower(mut value: u32, buf: &mut [u8; 8]) -> &[u8] {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    if value == 0 {
        buf[7] = b'0';
        return &buf[7..8];
    }
    let mut pos = 8usize;
    while value != 0 {
        pos -= 1;
        buf[pos] = HEX[(value & 0xf) as usize];
        value >>= 4;
    }
    &buf[pos..8]
}

pub(crate) fn mcp_tool_name_u16(server: &[u16], tool: &[u16]) -> Vec<u8> {
    // Output is strictly ASCII and at most MCP_TOOL_NAME_MAX (64) code units.
    let mut ascii = [0u8; MCP_TOOL_NAME_MAX];
    let mut len = 0usize;

    let prefix_head = b"mcp__";
    ascii[len..len + prefix_head.len()].copy_from_slice(prefix_head);
    len += prefix_head.len();

    if server.is_empty() {
        ascii[len] = b'_';
        len += 1;
    } else if server.len() <= MCP_SERVER_SLICE {
        for &u in server {
            ascii[len] = sanitize_mcp_unit(u);
            len += 1;
        }
    } else {
        let mut hash = 0u32;
        for (idx, &u) in server.iter().enumerate() {
            let b = sanitize_mcp_unit(u);
            hash = hash.wrapping_mul(31).wrapping_add(u32::from(b));
            if idx < MCP_SERVER_SLICE - 5 {
                ascii[len] = b;
                len += 1;
            }
        }
        ascii[len] = b'_';
        len += 1;
        let mut hex_buf = [0u8; 8];
        let hex = format_u32_hex_lower(hash, &mut hex_buf);
        let take = hex.len().min(4);
        ascii[len..len + take].copy_from_slice(&hex[..take]);
        len += take;
    }

    ascii[len] = b'_';
    ascii[len + 1] = b'_';
    len += 2;

    let room = MCP_TOOL_NAME_MAX.saturating_sub(len).max(1);
    if tool.is_empty() {
        if len < MCP_TOOL_NAME_MAX {
            ascii[len] = b'_';
            len += 1;
        }
    } else {
        let take = tool.len().min(room);
        for &u in &tool[..take] {
            ascii[len] = sanitize_mcp_unit(u);
            len += 1;
        }
    }

    let mut out = Vec::with_capacity(len * 2);
    for &b in &ascii[..len] {
        out.push(b);
        out.push(0);
    }
    out
}

/// # Safety
/// Non-empty `input` must point to `len` readable UTF-16 units; `output` must be writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_mcp_split_command(
    input: *const u16,
    len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if !initialize(output) {
        return STATUS_REQUEST_ERROR;
    }
    if len > MAX_INPUT_UNITS {
        return STATUS_COMPATIBILITY;
    }
    if len > 0 && input.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    emit(output, || {
        let units = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(input, len) }
        };
        split_command_u16(units)
    })
}

/// # Safety
/// Non-empty `input` must point to `len` readable UTF-16 units; `output` must be writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_mcp_parse_kv_lines(
    input: *const u16,
    len: usize,
    sep: u16,
    output: *mut SearchBuffer,
) -> i32 {
    if !initialize(output) {
        return STATUS_REQUEST_ERROR;
    }
    if len > MAX_INPUT_UNITS {
        return STATUS_COMPATIBILITY;
    }
    if len > 0 && input.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    emit(output, || {
        let units = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(input, len) }
        };
        parse_kv_lines_u16(units, sep)
    })
}

/// # Safety
/// Non-empty `server`/`tool` must point to readable UTF-16 units; `output` must be writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_mcp_tool_name(
    server: *const u16,
    server_len: usize,
    tool: *const u16,
    tool_len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if !initialize(output) {
        return STATUS_REQUEST_ERROR;
    }
    if server_len > MAX_INPUT_UNITS || tool_len > MAX_INPUT_UNITS {
        return STATUS_COMPATIBILITY;
    }
    if (server_len > 0 && server.is_null()) || (tool_len > 0 && tool.is_null()) {
        return STATUS_REQUEST_ERROR;
    }
    emit(output, || {
        let server_units = if server_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(server, server_len) }
        };
        let tool_units = if tool_len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(tool, tool_len) }
        };
        Ok(mcp_tool_name_u16(server_units, tool_units))
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn u16s(s: &str) -> Vec<u16> {
        s.encode_utf16().collect()
    }

    fn decode_list(bytes: &[u8]) -> Vec<Vec<u16>> {
        let count = u32::from_le_bytes(bytes[0..4].try_into().unwrap()) as usize;
        let mut pos = 4usize;
        let mut out = Vec::with_capacity(count);
        for _ in 0..count {
            let n = u32::from_le_bytes(bytes[pos..pos + 4].try_into().unwrap()) as usize;
            pos += 4;
            let mut item = Vec::with_capacity(n);
            for _ in 0..n {
                item.push(u16::from_le_bytes([bytes[pos], bytes[pos + 1]]));
                pos += 2;
            }
            out.push(item);
        }
        assert_eq!(pos, bytes.len());
        out
    }

    fn decode_strings(bytes: &[u8]) -> Vec<String> {
        decode_list(bytes)
            .into_iter()
            .map(|u| String::from_utf16(&u).unwrap())
            .collect()
    }

    fn decode_pairs(bytes: &[u8]) -> Vec<(String, String)> {
        let count = u32::from_le_bytes(bytes[0..4].try_into().unwrap()) as usize;
        let mut pos = 4usize;
        let mut out = Vec::with_capacity(count);
        for _ in 0..count {
            let klen = u32::from_le_bytes(bytes[pos..pos + 4].try_into().unwrap()) as usize;
            pos += 4;
            let mut k = Vec::with_capacity(klen);
            for _ in 0..klen {
                k.push(u16::from_le_bytes([bytes[pos], bytes[pos + 1]]));
                pos += 2;
            }
            let vlen = u32::from_le_bytes(bytes[pos..pos + 4].try_into().unwrap()) as usize;
            pos += 4;
            let mut v = Vec::with_capacity(vlen);
            for _ in 0..vlen {
                v.push(u16::from_le_bytes([bytes[pos], bytes[pos + 1]]));
                pos += 2;
            }
            out.push((
                String::from_utf16(&k).unwrap(),
                String::from_utf16(&v).unwrap(),
            ));
        }
        assert_eq!(pos, bytes.len());
        out
    }

    fn decode_utf16le(bytes: &[u8]) -> String {
        let units: Vec<u16> = bytes
            .chunks_exact(2)
            .map(|c| u16::from_le_bytes([c[0], c[1]]))
            .collect();
        String::from_utf16(&units).unwrap()
    }

    #[test]
    fn split_command_matches_kotlin_quotes_escapes_whitespace_and_surrogates() {
        assert_eq!(
            decode_strings(
                &split_command_u16(&u16s(r#"python "/sdcard/my server.py" --flag"#)).unwrap()
            ),
            vec!["python", "/sdcard/my server.py", "--flag"]
        );
        assert_eq!(
            decode_strings(&split_command_u16(&u16s(r#"su -c 'node \x /tmp/s.js'"#)).unwrap()),
            vec!["su", "-c", r#"node \x /tmp/s.js"#]
        );
        assert_eq!(
            decode_strings(&split_command_u16(&u16s(r#"a\ b "c\"d" "" '' trail\"#)).unwrap()),
            vec!["a b", "c\"d", "trail"]
        );
        assert_eq!(
            decode_strings(&split_command_u16(&u16s("  \u{00a0}npx\u{3000}-y\tserver  ")).unwrap()),
            vec!["npx", "-y", "server"]
        );
        assert!(decode_strings(&split_command_u16(&u16s("   \t\n")).unwrap()).is_empty());

        // Lone high surrogate survives verbatim in UTF-16.
        let raw = [b'a' as u16, 0xD800, b' ' as u16, 0xD83D, 0xDE00];
        let parsed = decode_list(&split_command_u16(&raw).unwrap());
        assert_eq!(
            parsed,
            vec![vec![b'a' as u16, 0xD800], vec![0xD83D, 0xDE00]]
        );
    }

    #[test]
    fn parse_kv_lines_matches_kotlin_env_headers_crlf_comments_and_dedup() {
        let env_raw = "# comment\r\n  TOKEN = abc \r\n\nPATH=/usr/bin:/bin\rTOKEN=xyz\r\n=bare";
        let env = decode_pairs(&parse_kv_lines_u16(&u16s(env_raw), b'=' as u16).unwrap());
        assert_eq!(
            env,
            vec![
                ("TOKEN".into(), "xyz".into()),
                ("PATH".into(), "/usr/bin:/bin".into()),
                ("".into(), "bare".into()),
            ]
        );

        let hdr_raw =
            "  # ignore: me\nAuthorization: Bearer a:b\r\nX-Trace : 1\u{3000}\nno-colon\n";
        let hdr = decode_pairs(&parse_kv_lines_u16(&u16s(hdr_raw), b':' as u16).unwrap());
        assert_eq!(
            hdr,
            vec![
                ("Authorization".into(), "Bearer a:b".into()),
                ("X-Trace".into(), "1".into()),
            ]
        );
    }

    #[test]
    fn mcp_tool_name_matches_kotlin_hash_slice_and_length_cap() {
        assert_eq!(
            decode_utf16le(&mcp_tool_name_u16(&u16s("github"), &u16s("create_issue"))),
            "mcp__github__create_issue"
        );
        assert_eq!(
            decode_utf16le(&mcp_tool_name_u16(&u16s("my server"), &u16s("run"))),
            "mcp__my_server__run"
        );
        assert_eq!(
            decode_utf16le(&mcp_tool_name_u16(&u16s(""), &u16s(""))),
            "mcp______"
        );
        // Emoji occupies 2 UTF-16 units -> becomes "__" matching Kotlin's `for (ch in value)`.
        assert_eq!(
            decode_utf16le(&mcp_tool_name_u16(&u16s("a😀b"), &u16s("t"))),
            "mcp__a__b__t"
        );

        let long_s = "s".repeat(200);
        let long_t = "t".repeat(200);
        let capped = decode_utf16le(&mcp_tool_name_u16(&u16s(&long_s), &u16s(&long_t)));
        assert_eq!(capped.len(), 64);
        assert!(capped.starts_with("mcp__sssssssssssssssssss_"));

        // Verify exact Java String.hashCode hex4 match on distinct long server names.
        let sa = format!("server{}", "a".repeat(60));
        let sb = format!("server{}", "b".repeat(60));
        let na = decode_utf16le(&mcp_tool_name_u16(&u16s(&sa), &u16s("tool")));
        let nb = decode_utf16le(&mcp_tool_name_u16(&u16s(&sb), &u16s("tool")));
        assert_ne!(na, nb);
    }
}
