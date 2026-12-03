//! Secret-safe single-line tool argument preview off the JVM heap.
use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer, java_whitespace};
use memchr::{memchr, memchr2};
use serde_json::Value;
use std::borrow::Cow;
use std::fmt::Write as _;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use std::slice;

const STATUS_EMPTY: i32 = 1;
const STATUS_COMPATIBILITY: i32 = 4;
const MAX_INPUT_UNITS: usize = 4 * 1024 * 1024;
const MAX_OUTPUT_BYTES: usize = 16 * 1024 * 1024;
const MAX_PREVIEW_UNITS: usize = 512;

fn is_valid_key_prefix(prefix: &str) -> bool {
    if prefix.is_empty() {
        return true;
    }
    let bytes = prefix.as_bytes();
    if !matches!(bytes[bytes.len() - 1], b'_' | b'-') {
        return false;
    }
    let mut expect_alnum = true;
    for &b in &bytes[..bytes.len() - 1] {
        if b.is_ascii_alphanumeric() {
            expect_alnum = false;
        } else if matches!(b, b'_' | b'-') {
            if expect_alnum {
                return false;
            }
            expect_alnum = true;
        } else {
            return false;
        }
    }
    !expect_alnum
}

fn is_secret_key(key: &str) -> bool {
    const SUFFIXES: &[&str] = &[
        "api_key",
        "api-key",
        "apikey",
        "access_token",
        "access-token",
        "accesstoken",
        "refresh_token",
        "refresh-token",
        "refreshtoken",
        "token",
        "password",
        "passwd",
        "secret",
        "authorization",
        "cookie",
        "credential",
    ];
    for suffix in SUFFIXES {
        if key.len() >= suffix.len() {
            let split = key.len() - suffix.len();
            if key.is_char_boundary(split)
                && key[split..].eq_ignore_ascii_case(suffix)
                && is_valid_key_prefix(&key[..split])
            {
                return true;
            }
        }
    }
    false
}

fn contains_unsupported_control(s: &str) -> bool {
    s.bytes()
        .any(|b| b < 0x20 && !matches!(b, b'\x08' | b'\t' | b'\n' | b'\r'))
}

fn validate_json_controls(value: &Value) -> bool {
    match value {
        Value::String(s) => !contains_unsupported_control(s),
        Value::Array(items) => items.iter().all(validate_json_controls),
        Value::Object(map) => map
            .iter()
            .all(|(k, v)| !contains_unsupported_control(k) && validate_json_controls(v)),
        _ => true,
    }
}

fn write_json_str(out: &mut String, s: &str) {
    out.push('"');
    let bytes = s.as_bytes();
    let mut copied = 0usize;
    for (idx, &b) in bytes.iter().enumerate() {
        let esc = match b {
            b'"' => "\\\"",
            b'\\' => "\\\\",
            b'\x08' => "\\b",
            b'\n' => "\\n",
            b'\r' => "\\r",
            b'\t' => "\\t",
            _ => continue,
        };
        if idx > copied {
            out.push_str(&s[copied..idx]);
        }
        out.push_str(esc);
        copied = idx + 1;
    }
    if copied < bytes.len() {
        out.push_str(&s[copied..]);
    }
    out.push('"');
}

fn write_masked_json(out: &mut String, value: &Value) {
    match value {
        Value::Null => out.push_str("null"),
        Value::Bool(b) => out.push_str(if *b { "true" } else { "false" }),
        Value::Number(n) => {
            let _ = write!(out, "{n}");
        }
        Value::String(s) => write_json_str(out, s),
        Value::Array(items) => {
            out.push('[');
            for (idx, item) in items.iter().enumerate() {
                if idx > 0 {
                    out.push(',');
                }
                write_masked_json(out, item);
            }
            out.push(']');
        }
        Value::Object(map) => {
            out.push('{');
            for (idx, (k, v)) in map.iter().enumerate() {
                if idx > 0 {
                    out.push(',');
                }
                write_json_str(out, k);
                out.push(':');
                if is_secret_key(k) {
                    write_json_str(out, "•••");
                } else {
                    write_masked_json(out, v);
                }
            }
            out.push('}');
        }
    }
}

#[inline]
fn is_ascii_word(b: u8) -> bool {
    b.is_ascii_alphanumeric() || b == b'_'
}

#[inline]
fn is_java_ws_byte(b: u8) -> bool {
    matches!(b, b' ' | b'\t' | b'\n' | 0x0B | 0x0C | b'\r')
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
                    && !is_java_ws_byte(bytes[c])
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

#[inline]
fn is_bearer_token_byte(b: u8) -> bool {
    b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'~' | b'+' | b'/' | b'=' | b'-')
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
            while p < bytes.len() && is_java_ws_byte(bytes[p]) {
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
                while p < bytes.len() && is_java_ws_byte(bytes[p]) {
                    p += 1;
                }
                if p < bytes.len() && matches!(bytes[p], b'=' | b':') {
                    p += 1;
                    while p < bytes.len() && is_java_ws_byte(bytes[p]) {
                        p += 1;
                    }
                    let prefix_end = p;
                    let val_end = if p < bytes.len() && bytes[p] == b'"' {
                        let q = p + 1;
                        let mut k = q;
                        while k < bytes.len() && bytes[k] != b'"' {
                            k += 1;
                        }
                        if k < bytes.len() { Some(k + 1) } else { None }
                    } else if p < bytes.len() && bytes[p] == b'\'' {
                        let q = p + 1;
                        let mut k = q;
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
                            && !is_java_ws_byte(bytes[k])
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

fn trim_non_blank_first_line(text: &str) -> Result<Option<&str>, i32> {
    if !text.is_ascii()
        && text
            .chars()
            .any(|ch| ch as u32 > 0x7f && java_whitespace(ch))
    {
        return Err(STATUS_COMPATIBILITY);
    }
    for raw_line in text.split('\n') {
        let stripped_cr = raw_line.strip_suffix('\r').unwrap_or(raw_line);
        let trimmed = stripped_cr.trim_matches(java_whitespace);
        if !trimmed.is_empty() {
            return Ok(Some(trimmed));
        }
    }
    Ok(None)
}

fn with_preview_line<R>(
    text: &str,
    on_line: impl FnOnce(&str) -> Result<Option<R>, i32>,
) -> Result<Option<R>, i32> {
    let mut all_ws = true;
    let mut saw_non_ascii_ws = false;
    for ch in text.chars() {
        if !java_whitespace(ch) {
            all_ws = false;
            break;
        }
        if ch as u32 > 0x7f {
            saw_non_ascii_ws = true;
        }
    }
    if all_ws {
        return if saw_non_ascii_ws {
            Err(STATUS_COMPATIBILITY)
        } else {
            Ok(None)
        };
    }
    let Ok(parsed) = serde_json::from_str::<Value>(text) else {
        return Err(STATUS_COMPATIBILITY);
    };
    if !validate_json_controls(&parsed) {
        return Err(STATUS_COMPATIBILITY);
    }
    let mut structured = String::with_capacity(text.len().min(4096));
    write_masked_json(&mut structured, &parsed);
    let url_masked = mask_url_credentials(&structured);
    let bearer_masked = mask_bearer(&url_masked);
    let assigned_masked = mask_assignment(&bearer_masked);
    let Some(line) = trim_non_blank_first_line(&assigned_masked)? else {
        return Ok(None);
    };
    if line == "{}" {
        return Ok(None);
    }
    on_line(line)
}

#[cfg_attr(not(test), allow(dead_code))]
pub(crate) fn format_preview(text: &str) -> Result<Option<Vec<u16>>, i32> {
    with_preview_line(text, |line| {
        let mut units = Vec::with_capacity(line.len().min(MAX_PREVIEW_UNITS));
        units.extend(line.encode_utf16().take(MAX_PREVIEW_UNITS));
        if units.is_empty() {
            return Ok(None);
        }
        Ok(Some(units))
    })
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_tool_argument_preview(
    input: *const u16,
    len: usize,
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
    if len > MAX_INPUT_UNITS || (len != 0 && input.is_null()) {
        return STATUS_COMPATIBILITY;
    }
    if len == 0 {
        return STATUS_EMPTY;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let units = unsafe { slice::from_raw_parts(input, len) };
        let Ok(text) = String::from_utf16(units) else {
            return Err(STATUS_COMPATIBILITY);
        };
        let Some(bytes) = with_preview_line(&text, |line| {
            let mut bytes = Vec::with_capacity(line.len().min(MAX_PREVIEW_UNITS) * 2);
            for u in line.encode_utf16().take(MAX_PREVIEW_UNITS) {
                bytes.extend_from_slice(&u.to_le_bytes());
            }
            if bytes.is_empty() {
                return Ok(None);
            }
            if bytes.len() > MAX_OUTPUT_BYTES {
                return Err(STATUS_COMPATIBILITY);
            }
            Ok(Some(bytes))
        })?
        else {
            return Ok(STATUS_EMPTY);
        };
        let owned = bytes.into_boxed_slice();
        let len = owned.len();
        let data = Box::into_raw(owned) as *mut u8;
        unsafe {
            output.write(SearchBuffer { data, len });
        }
        Ok(STATUS_OK)
    })) {
        Ok(Ok(status)) => status,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn preview_str(raw: &str) -> Result<Option<String>, i32> {
        format_preview(raw).map(|opt| opt.map(|u| String::from_utf16_lossy(&u)))
    }

    #[test]
    fn masks_json_secrets_bearer_urls_and_keeps_ordinary_tokens() {
        let bash =
            r#"{"command":"curl -H 'Authorization: Bearer private-token' https://example.test"}"#;
        let out = preview_str(bash).unwrap().unwrap();
        assert!(!out.contains("private-token"));
        assert!(out.contains("example.test"));

        let nested = r#"{"headers":{"Authorization":"Bearer abc123"},"api_key":"secret-key","path":"/workspace/project"}"#;
        let out_nested = preview_str(nested).unwrap().unwrap();
        assert!(!out_nested.contains("abc123"));
        assert!(!out_nested.contains("secret-key"));
        assert!(out_nested.contains("/workspace/project"));

        let url_and_assign = r#"{"cmd":"curl 'https://alice:user-password@example.test/?token=token-value&x=1' API_KEY=secret-value"}"#;
        let out_url = preview_str(url_and_assign).unwrap().unwrap();
        for s in ["token-value", "secret-value", "alice", "user-password"] {
            assert!(
                !out_url.contains(s),
                "unexpected secret kept: {s} in {out_url}"
            );
        }
        assert!(out_url.contains("example.test"));

        let ordinary = r#"{"command":"ls -la","max_tokens":100}"#;
        assert_eq!(preview_str(ordinary).unwrap().unwrap(), ordinary);
        assert_eq!(preview_str("{}").unwrap(), None);
    }

    #[test]
    fn truncates_to_512_utf16_units_and_handles_assignment_edge_cases() {
        let long = format!(r#"{{"content":"{}"}}"#, "a".repeat(1000));
        let out = format_preview(&long).unwrap().unwrap();
        assert_eq!(out.len(), 512);

        let unquoted = r#"{"cmd":"export MY_TOKEN=topsecret && run"}"#;
        let out_unq = preview_str(unquoted).unwrap().unwrap();
        assert!(!out_unq.contains("topsecret"));
        assert!(out_unq.contains("MY_TOKEN=•••"));
    }

    #[test]
    fn handles_zero_copy_borrows_controls_whitespace_and_ffi_roundtrip() {
        // Non-redacting URL + word-boundary bearer misses borrow without altering text.
        assert!(matches!(
            mask_url_credentials("https://example.test/a@b"),
            Cow::Borrowed(_)
        ));
        assert!(matches!(
            mask_bearer("fooBearer bar mybasic xyz"),
            Cow::Borrowed(_)
        ));
        assert!(matches!(
            mask_assignment(r#"{"path":"src/main.rs","count":42}"#),
            Cow::Borrowed(_)
        ));

        // Escaped control chars and non-ASCII whitespace fallback behavior.
        assert_eq!(format_preview(" \t\r\n "), Ok(None));
        assert_eq!(format_preview("\u{2003}"), Err(STATUS_COMPATIBILITY));
        assert_eq!(
            format_preview(r#"{"text":"\u0007"}"#),
            Err(STATUS_COMPATIBILITY)
        );
        assert_eq!(
            format_preview(r#"{"text":"line\u2003x"}"#),
            Err(STATUS_COMPATIBILITY)
        );

        // Escapes + numbers + FFI roundtrip.
        let sample = r#"{"path":"a\\b\"c\n\t","count":17,"headers":{"cookie":"s"}}"#;
        let units: Vec<u16> = sample.encode_utf16().collect();
        let mut out = SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        };
        let status = unsafe { sx_tool_argument_preview(units.as_ptr(), units.len(), &mut out) };
        assert_eq!(status, STATUS_OK);
        assert!(!out.data.is_null());
        let encoded = unsafe { slice::from_raw_parts(out.data, out.len) };
        let decoded_units: Vec<u16> = encoded
            .chunks_exact(2)
            .map(|p| u16::from_le_bytes([p[0], p[1]]))
            .collect();
        let expected = preview_str(sample).unwrap().unwrap();
        assert_eq!(String::from_utf16(&decoded_units).unwrap(), expected);
        unsafe { crate::sx_search_free(out.data, out.len) };
    }

    #[test]
    #[ignore]
    fn tool_preview_timing_probe() {
        use std::time::Instant;

        let inputs = [
            r#"{"path":"app/src/main/java/com/suixing/agent/data/ChatStore.kt","startLine":1,"endLine":200}"#,
            r#"{"command":"curl -H 'Authorization: Bearer secret123' https://user:pass@example.test/api","max_tokens":512}"#,
            r#"{"content":"line1\nline2 \"quoted\" \\path","token":"topsecret"}"#,
        ];
        let start = Instant::now();
        let mut units_sum = 0usize;
        for _ in 0..10_000 {
            for raw in inputs {
                if let Some(u) = format_preview(raw).unwrap() {
                    units_sum += u.len();
                }
            }
        }
        let elapsed = start.elapsed();
        println!("tool_preview_timing_probe: 10kx3 units={units_sum} elapsed={elapsed:?}");
        assert!(units_sum > 0);
    }
}
