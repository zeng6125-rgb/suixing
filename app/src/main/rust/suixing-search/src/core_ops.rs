//! Pure shared domain operations. Android effects and typed data ownership stay at the bridge.
use crate::{
    STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer, check_cancelled, java_whitespace,
    task,
};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::{ptr, slice};

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_core_tokens(text: *const u16, len: usize, result: *mut i32) -> i32 {
    if result.is_null()
        || (len != 0 && text.is_null())
        || len > i32::MAX as usize
        || len > isize::MAX as usize / 2
    {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let text = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(text, len) }
        };
        let mut cjk = 0i32;
        let mut other = 0i32;
        for &unit in text {
            if unit < 0x80 {
                if matches!(unit, 0x09..=0x0d | 0x1c..=0x20) {
                    continue;
                }
                other = other.wrapping_add(1);
                continue;
            }
            if char::from_u32(unit as u32).is_some_and(java_whitespace) {
                continue;
            }
            other = other.wrapping_add(1);
            if (0x2e80..=0x9fff).contains(&unit)
                || (0xf900..=0xfaff).contains(&unit)
                || (0xff00..=0xffef).contains(&unit)
            {
                cjk = cjk.wrapping_add(1);
            }
        }
        let tenths = cjk
            .wrapping_mul(110)
            .wrapping_add(other.wrapping_sub(cjk).wrapping_mul(39));
        unsafe {
            result.write(tenths.wrapping_add(99) / 100);
        }
    })) {
        Ok(()) => STATUS_OK,
        Err(_) => STATUS_PANIC,
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn sx_core_retry(
    status: i32,
    present: bool,
    attempt: i32,
    max: i32,
    received: bool,
    cancelled: bool,
    mid_stream: bool,
) -> bool {
    !cancelled
        && (!received || mid_stream)
        && attempt <= max
        && (!present || status == 429 || (500..=599).contains(&status))
}

/// Process a newest-first batch, preserving wrapping Int budget arithmetic and USER alignment.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_core_trim_chunk(
    costs: *const i32,
    users: *const u8,
    len: usize,
    budget: i32,
    used: i32,
    kept: i32,
    output: *mut i32,
) -> i32 {
    if output.is_null()
        || len == 0
        || len > 64
        || costs.is_null()
        || users.is_null()
        || budget <= 0
        || kept < 0
    {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let costs = unsafe { slice::from_raw_parts(costs, len) };
        let users = unsafe { slice::from_raw_parts(users, len) };
        let mut total = used;
        let mut accepted = 0i32;
        let mut stop = 0i32;
        let mut oldest_user = -1i32;
        for (index, &cost) in costs.iter().enumerate() {
            let next = total.wrapping_add(cost);
            if (kept > 0 || accepted > 0) && next > budget {
                stop = 1;
                break;
            }
            accepted += 1;
            total = next;
            if users[index] != 0 {
                oldest_user = index as i32;
            }
        }
        for (index, value) in [total, accepted, stop, oldest_user].into_iter().enumerate() {
            unsafe {
                output.add(index).write(value);
            }
        }
    })) {
        Ok(()) => STATUS_OK,
        Err(_) => STATUS_PANIC,
    }
}

const CORE_JSON_HEADER_BYTES: usize = 20;
const CORE_JSON_MAX_TREE_BYTES: usize = 8 * 1_048_576;

fn utf16_to_utf8_for_json(units: &[u16]) -> Result<String, i32> {
    if units.iter().all(|&u| u < 0x80) {
        let mut bytes = Vec::with_capacity(units.len());
        bytes.extend(units.iter().map(|&u| u as u8));
        // SAFETY: every unit was verified `< 0x80`, so all bytes are valid ASCII UTF-8.
        return Ok(unsafe { String::from_utf8_unchecked(bytes) });
    }
    String::from_utf16(units).map_err(|_| 4)
}

fn encode_core_json_envelope(
    units: &[u16],
    cancelled: &std::sync::atomic::AtomicBool,
) -> Result<Vec<u8>, i32> {
    let payload = utf16_to_utf8_for_json(units)?;
    let initial_cap = CORE_JSON_HEADER_BYTES
        + payload
            .len()
            .saturating_mul(2)
            .clamp(64, CORE_JSON_MAX_TREE_BYTES);
    let mut bytes = Vec::with_capacity(initial_cap);
    bytes.resize(CORE_JSON_HEADER_BYTES, 0);
    if !crate::sse_stream::decode_value_into(
        &payload,
        cancelled,
        false,
        &mut bytes,
        CORE_JSON_MAX_TREE_BYTES,
    )? {
        return Err(4);
    }
    check_cancelled(cancelled)?;
    let tree_len = (bytes.len() - CORE_JSON_HEADER_BYTES) as u32;
    for (idx, value) in [0x3153_5853u32, 0, 0, 1, tree_len]
        .into_iter()
        .enumerate()
    {
        bytes[idx * 4..idx * 4 + 4].copy_from_slice(&value.to_le_bytes());
    }
    Ok(bytes)
}

/// Object parsing shares SSE's guarded exact-number tree ABI; compatibility leaves Kotlin parsing.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_core_json(
    id: u64,
    text: *const u16,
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
    if (len != 0 && text.is_null()) || len > 1024 * 1024 {
        return 4;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let cancelled = task(id).ok_or(STATUS_REQUEST_ERROR)?;
        check_cancelled(&cancelled)?;
        let units = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(text, len) }
        };
        let bytes = encode_core_json_envelope(units, &cancelled)?;
        let owned = bytes.into_boxed_slice();
        let len = owned.len();
        unsafe {
            output.write(SearchBuffer {
                data: Box::into_raw(owned) as *mut u8,
                len,
            });
        }
        Ok::<(), i32>(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(e)) => e,
        Err(_) => STATUS_PANIC,
    }
}

/// Synchronous JSON tree parse without task-registry mutex round trips.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_core_json_sync(
    text: *const u16,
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
    if (len != 0 && text.is_null()) || len > 1024 * 1024 {
        return 4;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let never = std::sync::atomic::AtomicBool::new(false);
        let units = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(text, len) }
        };
        let bytes = encode_core_json_envelope(units, &never)?;
        let owned = bytes.into_boxed_slice();
        let len = owned.len();
        unsafe {
            output.write(SearchBuffer {
                data: Box::into_raw(owned) as *mut u8,
                len,
            });
        }
        Ok::<(), i32>(())
    })) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(e)) => e,
        Err(_) => STATUS_PANIC,
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_core_sha256(data: *const u8, len: usize, out: *mut u8) -> i32 {
    if out.is_null() || (len != 0 && data.is_null()) || len > i32::MAX as usize {
        return STATUS_REQUEST_ERROR;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        let bytes = if len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(data, len) }
        };
        let digest = crate::sha256::hash_bytes(bytes);
        unsafe {
            ptr::copy_nonoverlapping(digest.as_ptr(), out, 32);
        }
    })) {
        Ok(()) => STATUS_OK,
        Err(_) => STATUS_PANIC,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn trim_chunk_accepts_up_to_64_items_and_rejects_65() {
        let costs = [10i32; 65];
        let mut users = [0u8; 65];
        users[0] = 1;
        users[63] = 1;
        let mut out = [0i32; 4];

        let status_64 = unsafe {
            sx_core_trim_chunk(
                costs.as_ptr(),
                users.as_ptr(),
                64,
                1000,
                100,
                56,
                out.as_mut_ptr(),
            )
        };
        assert_eq!(status_64, STATUS_OK);
        assert_eq!(out, [740, 64, 0, 63]);

        // Stops mid-batch cleanly on a 64-item chunk when budget is exceeded.
        let mut out_cut = [0i32; 4];
        let status_cut = unsafe {
            sx_core_trim_chunk(
                costs.as_ptr(),
                users.as_ptr(),
                64,
                250,
                100,
                56,
                out_cut.as_mut_ptr(),
            )
        };
        assert_eq!(status_cut, STATUS_OK);
        assert_eq!(out_cut, [250, 15, 1, 0]);

        let status_65 = unsafe {
            sx_core_trim_chunk(
                costs.as_ptr(),
                users.as_ptr(),
                65,
                1000,
                100,
                56,
                out.as_mut_ptr(),
            )
        };
        assert_eq!(status_65, STATUS_REQUEST_ERROR);

        let status_0 = unsafe {
            sx_core_trim_chunk(
                costs.as_ptr(),
                users.as_ptr(),
                0,
                1000,
                100,
                56,
                out.as_mut_ptr(),
            )
        };
        assert_eq!(status_0, STATUS_REQUEST_ERROR);
    }

    #[test]
    fn sync_core_json_matches_handle_core_json_and_handles_surrogates() {
        let payload = r#"{"tool":"read_file","args":{"path":"/sdcard/中文😀.txt","limit":50}}"#;
        let units: Vec<u16> = payload.encode_utf16().collect();
        let handle = crate::sx_search_create();
        let mut with_handle = SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        };
        let mut without_handle = SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        };
        assert_eq!(
            unsafe { sx_core_json(handle, units.as_ptr(), units.len(), &mut with_handle) },
            STATUS_OK
        );
        assert_eq!(
            unsafe { sx_core_json_sync(units.as_ptr(), units.len(), &mut without_handle) },
            STATUS_OK
        );
        let a = unsafe { slice::from_raw_parts(with_handle.data, with_handle.len) };
        let b = unsafe { slice::from_raw_parts(without_handle.data, without_handle.len) };
        assert_eq!(a, b);
        assert_eq!(&a[0..4], &0x3153_5853u32.to_le_bytes());
        unsafe {
            crate::sx_search_free(with_handle.data, with_handle.len);
            crate::sx_search_free(without_handle.data, without_handle.len);
        }
        crate::sx_search_release(handle);

        // Lone UTF-16 surrogate triggers compatibility fallback (status 4).
        let lone = [b'"' as u16, 0xD800, b'"' as u16];
        let mut out = SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        };
        assert_eq!(
            unsafe { sx_core_json_sync(lone.as_ptr(), lone.len(), &mut out) },
            4
        );
        assert!(out.data.is_null());
    }
}
