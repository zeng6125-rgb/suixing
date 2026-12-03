//! Wire tool-call/result sanitization state machine matching `WireSanitize.kt`.

use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR};
use std::collections::hash_map::Entry;
use std::collections::{HashMap, HashSet};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::slice;

const STATUS_COMPATIBILITY: i32 = 4;
const MAX_MESSAGES: usize = 131_072;
const MAX_IDS: usize = 262_144;
const MAX_TOTAL_UNITS: usize = 8 * 1024 * 1024;

pub(crate) const KIND_ORDINARY: i32 = 0;
pub(crate) const KIND_ASSISTANT_CALLS: i32 = 1;
pub(crate) const KIND_TOOL_NULL: i32 = 2;
pub(crate) const KIND_TOOL_ID: i32 = 3;

#[inline]
fn drop_index(keep: &mut [bool], dropped: &mut usize, idx: usize) {
    if keep[idx] {
        keep[idx] = false;
        *dropped += 1;
    }
}

fn finish_batch<'a>(
    assistant_at: Option<usize>,
    declared_count: usize,
    results: &mut HashMap<&'a [u16], usize>,
    keep: &mut [bool],
    dropped: &mut usize,
) {
    if let Some(a_idx) = assistant_at {
        if results.len() < declared_count {
            drop_index(keep, dropped, a_idx);
            for &r_idx in results.values() {
                drop_index(keep, dropped, r_idx);
            }
        }
        results.clear();
    }
}

pub(crate) fn plan_wire_sanitize_u16(
    kinds: &[i32],
    counts: &[i32],
    id_units: &[u16],
    id_lens: &[u32],
    out_words: &mut [i32],
) -> Result<usize, i32> {
    let n = kinds.len();
    if n == 0 {
        return Ok(0);
    }
    if out_words.len() < n + 1 {
        return Err(STATUS_REQUEST_ERROR);
    }

    let mut stack_keep = [true; 128];
    let mut heap_keep = Vec::new();
    let keep: &mut [bool] = if n <= stack_keep.len() {
        &mut stack_keep[..n]
    } else {
        heap_keep.resize(n, true);
        &mut heap_keep
    };

    let mut dropped = 0usize;
    let mut assistant_at: Option<usize> = None;
    let mut declared_count = 0usize;
    let mut batch_cursor = 0usize;
    let mut id_cursor = 0usize;
    let mut unit_offset = 0usize;
    let mut call_ids: HashSet<&[u16]> = HashSet::new();
    let mut results: HashMap<&[u16], usize> = HashMap::new();

    for (at, &kind) in kinds.iter().enumerate() {
        match kind {
            KIND_ORDINARY => {}
            KIND_ASSISTANT_CALLS => {
                finish_batch(
                    assistant_at,
                    declared_count,
                    &mut results,
                    keep,
                    &mut dropped,
                );
                let raw_count = *counts.get(batch_cursor).ok_or(STATUS_REQUEST_ERROR)?;
                batch_cursor += 1;
                if raw_count <= 0 {
                    return Err(STATUS_REQUEST_ERROR);
                }
                let call_count = raw_count as usize;
                assistant_at = Some(at);
                declared_count = call_count;
                call_ids.clear();
                if call_ids.capacity() < call_count {
                    call_ids.reserve(call_count - call_ids.capacity());
                }
                for _ in 0..call_count {
                    let len = *id_lens.get(id_cursor).ok_or(STATUS_REQUEST_ERROR)? as usize;
                    id_cursor += 1;
                    let end = unit_offset.checked_add(len).ok_or(STATUS_REQUEST_ERROR)?;
                    if end > id_units.len() {
                        return Err(STATUS_REQUEST_ERROR);
                    }
                    call_ids.insert(&id_units[unit_offset..end]);
                    unit_offset = end;
                }
            }
            KIND_TOOL_NULL => {
                drop_index(keep, &mut dropped, at);
            }
            KIND_TOOL_ID => {
                let len = *id_lens.get(id_cursor).ok_or(STATUS_REQUEST_ERROR)? as usize;
                id_cursor += 1;
                let end = unit_offset.checked_add(len).ok_or(STATUS_REQUEST_ERROR)?;
                if end > id_units.len() {
                    return Err(STATUS_REQUEST_ERROR);
                }
                let id_slice = &id_units[unit_offset..end];
                unit_offset = end;
                if assistant_at.is_none() || !call_ids.contains(id_slice) {
                    drop_index(keep, &mut dropped, at);
                } else {
                    match results.entry(id_slice) {
                        Entry::Vacant(slot) => {
                            slot.insert(at);
                        }
                        Entry::Occupied(_) => {
                            drop_index(keep, &mut dropped, at);
                        }
                    }
                }
            }
            _ => return Err(STATUS_REQUEST_ERROR),
        }
    }

    finish_batch(
        assistant_at,
        declared_count,
        &mut results,
        keep,
        &mut dropped,
    );

    if batch_cursor != counts.len() || id_cursor != id_lens.len() || unit_offset != id_units.len() {
        return Err(STATUS_REQUEST_ERROR);
    }

    if dropped == 0 {
        out_words[0] = -1;
        return Ok(1);
    }
    let kept_count = n - dropped;
    out_words[0] = kept_count as i32;
    let mut write_at = 1usize;
    for (idx, &kept) in keep.iter().enumerate() {
        if kept {
            out_words[write_at] = idx as i32;
            write_at += 1;
        }
    }
    Ok(write_at)
}

/// # Safety
/// Input and output slices remain valid for the synchronous call (`out_cap >= msg_count + 1`).
/// Writes `-1` at `out_words[0]` when unchanged, `0` when all messages are dropped, or
/// `[kept_count, idx_0, ...]` otherwise.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_wire_sanitize(
    kinds: *const i32,
    msg_count: usize,
    counts: *const i32,
    batch_count: usize,
    id_units: *const u16,
    total_units: usize,
    id_lens: *const u32,
    id_count: usize,
    out_words: *mut i32,
    out_cap: usize,
    out_len: *mut usize,
) -> i32 {
    if out_len.is_null()
        || (msg_count > 0 && (kinds.is_null() || out_words.is_null()))
        || (batch_count > 0 && counts.is_null())
        || (id_count > 0 && id_lens.is_null())
        || (total_units > 0 && id_units.is_null())
    {
        return STATUS_REQUEST_ERROR;
    }
    if msg_count > MAX_MESSAGES || id_count > MAX_IDS || total_units > MAX_TOTAL_UNITS {
        return STATUS_COMPATIBILITY;
    }
    if msg_count > 0 && out_cap < msg_count + 1 {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let kind_slice = if msg_count == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(kinds, msg_count) }
        };
        let count_slice = if batch_count == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(counts, batch_count) }
        };
        let unit_slice = if total_units == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(id_units, total_units) }
        };
        let len_slice = if id_count == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(id_lens, id_count) }
        };
        let out_slice = if out_cap == 0 {
            &mut []
        } else {
            unsafe { slice::from_raw_parts_mut(out_words, out_cap) }
        };
        let written =
            plan_wire_sanitize_u16(kind_slice, count_slice, unit_slice, len_slice, out_slice)?;
        unsafe { *out_len = written };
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

    fn run_plan(kinds: &[i32], counts: &[i32], ids: &[&str]) -> Vec<i32> {
        let mut units = Vec::new();
        let mut lens = Vec::with_capacity(ids.len());
        for s in ids {
            let u: Vec<u16> = s.encode_utf16().collect();
            lens.push(u.len() as u32);
            units.extend(u);
        }
        let mut out = vec![0i32; kinds.len() + 1];
        let mut out_len = 0usize;
        let status = unsafe {
            sx_wire_sanitize(
                kinds.as_ptr(),
                kinds.len(),
                if counts.is_empty() {
                    std::ptr::null()
                } else {
                    counts.as_ptr()
                },
                counts.len(),
                if units.is_empty() {
                    std::ptr::null()
                } else {
                    units.as_ptr()
                },
                units.len(),
                if lens.is_empty() {
                    std::ptr::null()
                } else {
                    lens.as_ptr()
                },
                lens.len(),
                out.as_mut_ptr(),
                out.len(),
                &mut out_len,
            )
        };
        assert_eq!(status, STATUS_OK);
        out.truncate(out_len);
        out
    }

    #[test]
    fn wire_sanitize_preserves_complete_batches_duplicates_and_ordinary_order() {
        // Unchanged complete pair.
        assert_eq!(
            run_plan(
                &[
                    KIND_ORDINARY,
                    KIND_ASSISTANT_CALLS,
                    KIND_TOOL_ID,
                    KIND_ORDINARY
                ],
                &[1],
                &["c1", "c1"]
            ),
            vec![-1]
        );

        // Partial batch drops assistant and answered result.
        assert_eq!(
            run_plan(
                &[KIND_ORDINARY, KIND_ASSISTANT_CALLS, KIND_TOOL_ID],
                &[2],
                &["c1", "c2", "c1"]
            ),
            vec![1, 0]
        );

        // Null call id and duplicate batch results drop cleanly; ordinary messages keep order.
        assert_eq!(
            run_plan(
                &[
                    KIND_ASSISTANT_CALLS,
                    KIND_TOOL_ID,
                    KIND_ORDINARY,
                    KIND_TOOL_ID,
                    KIND_ORDINARY,
                    KIND_TOOL_ID,
                    KIND_TOOL_ID,
                    KIND_TOOL_NULL,
                ],
                &[2],
                &["c1", "c2", "c1", "c1", "c2", "absent"]
            ),
            vec![5, 0, 1, 2, 4, 5]
        );

        // All dropped.
        assert_eq!(
            run_plan(&[KIND_ASSISTANT_CALLS, KIND_TOOL_NULL], &[1], &["c1"]),
            vec![0]
        );

        // Later batch cannot rescue earlier partial batch with overlapping call id.
        assert_eq!(
            run_plan(
                &[
                    KIND_ASSISTANT_CALLS,
                    KIND_TOOL_ID,
                    KIND_ASSISTANT_CALLS,
                    KIND_TOOL_ID,
                ],
                &[2, 1],
                &["c1", "c2", "c1", "c2", "c2"]
            ),
            vec![2, 2, 3]
        );

        // Duplicate call ids in same assistant declaration count toward declared size.
        assert_eq!(
            run_plan(
                &[KIND_ASSISTANT_CALLS, KIND_TOOL_ID],
                &[2],
                &["c1", "c1", "c1"]
            ),
            vec![0]
        );
    }
}
