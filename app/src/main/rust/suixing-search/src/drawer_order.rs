//! Pure drawer partition/order/prune plans over numeric IDs and source indices.
use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::{ptr, slice};

const MAGIC: u32 = 0x314f_5853;
const COMPATIBILITY: i32 = 4;
const MAX_PROTOCOL: usize = 4 * 1024 * 1024;
const MAX_RESPONSE: usize = 4 * 1024 * 1024;
const MAX_ITEMS: usize = 65_536;
const MAX_IDS: usize = 131_072;
const INDEX_MASK: u32 = 0x3FFF_FFFF;
const MANUAL_PIN: u32 = 1 << 30;
const MANUAL_NORMAL: u32 = 1 << 31;

struct Input<'a> {
    bytes: &'a [u8],
    at: usize,
}
impl Input<'_> {
    fn integer(&mut self) -> Result<u32, i32> {
        let end = self.at.checked_add(4).ok_or(STATUS_REQUEST_ERROR)?;
        let bytes = self.bytes.get(self.at..end).ok_or(STATUS_REQUEST_ERROR)?;
        self.at = end;
        Ok(u32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]))
    }
    fn id(&mut self, pool: u32) -> Result<u32, i32> {
        let id = self.integer()?;
        if id >= pool {
            return Err(STATUS_REQUEST_ERROR);
        }
        Ok(id)
    }
    fn ids(&mut self, pool: u32, count: usize) -> Result<Vec<u32>, i32> {
        let byte_len = count.checked_mul(4).ok_or(STATUS_REQUEST_ERROR)?;
        let end = self.at.checked_add(byte_len).ok_or(STATUS_REQUEST_ERROR)?;
        let raw = self.bytes.get(self.at..end).ok_or(STATUS_REQUEST_ERROR)?;
        self.at = end;
        let mut ids = Vec::new();
        ids.try_reserve(count).map_err(|_| COMPATIBILITY)?;
        for chunk in raw.chunks_exact(4) {
            let id = u32::from_le_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]);
            if id >= pool {
                return Err(STATUS_REQUEST_ERROR);
            }
            ids.push(id);
        }
        Ok(ids)
    }
    fn timestamp(&mut self) -> Result<i64, i32> {
        let low = self.integer()? as u64;
        let high = self.integer()? as u64;
        Ok(((high << 32) | low) as i64)
    }
}
struct Conversation {
    id: u32,
    flags: u32,
    updated: i64,
}
enum Sources {
    Sections(Vec<Conversation>),
    Known(Vec<u32>),
}
struct Request {
    pool: usize,
    sources: Sources,
    pinned: Vec<u32>,
    normal: Vec<u32>,
}
impl Request {
    fn parse(bytes: &[u8]) -> Result<Self, i32> {
        if bytes.len() > MAX_PROTOCOL {
            return Err(COMPATIBILITY);
        }
        if bytes.len() < 24 {
            return Err(STATUS_REQUEST_ERROR);
        }
        let mut input = Input { bytes, at: 0 };
        if input.integer()? != MAGIC {
            return Err(STATUS_REQUEST_ERROR);
        }
        let mode = input.integer()?;
        if mode != 1 && mode != 2 {
            return Err(STATUS_REQUEST_ERROR);
        }
        let pool = input.integer()?;
        let count = input.integer()? as usize;
        let pin_count = input.integer()? as usize;
        let normal_count = input.integer()? as usize;
        if pool as usize > MAX_IDS
            || pin_count > MAX_ITEMS
            || normal_count > MAX_ITEMS
            || count > (if mode == 1 { MAX_ITEMS } else { MAX_IDS })
        {
            return Err(COMPATIBILITY);
        }
        let sources = if mode == 1 {
            let mut records = Vec::new();
            records.try_reserve(count).map_err(|_| COMPATIBILITY)?;
            for _ in 0..count {
                let id = input.id(pool)?;
                let flags = input.integer()?;
                if flags > 3 {
                    return Err(STATUS_REQUEST_ERROR);
                }
                records.push(Conversation {
                    id,
                    flags,
                    updated: input.timestamp()?,
                });
            }
            Sources::Sections(records)
        } else {
            Sources::Known(input.ids(pool, count)?)
        };
        let pinned = input.ids(pool, pin_count)?;
        let normal = input.ids(pool, normal_count)?;
        if input.at != bytes.len() {
            return Err(STATUS_REQUEST_ERROR);
        }
        Ok(Self {
            pool: pool as usize,
            sources,
            pinned,
            normal,
        })
    }
}

fn reserved<T>(capacity: usize) -> Result<Vec<T>, i32> {
    let mut result = Vec::new();
    result.try_reserve(capacity).map_err(|_| COMPATIBILITY)?;
    Ok(result)
}

fn sections(
    pool: usize,
    source: &[Conversation],
    pinned: &[u32],
    normal: &[u32],
) -> Result<(Vec<u32>, Vec<u32>), i32> {
    let mut by_id = reserved(pool)?;
    by_id.resize(pool, 0u32);
    for &id in pinned {
        by_id[id as usize] |= MANUAL_PIN;
    }
    for &id in normal {
        by_id[id as usize] |= MANUAL_NORMAL;
    }
    let mut unlisted_pin = reserved(source.len())?;
    let mut normal_rows = reserved(
        source
            .len()
            .checked_add(normal.len())
            .ok_or(COMPATIBILITY)?,
    )?;
    let mut newest_first = true;
    let mut last_updated = i64::MAX;
    for (index, conversation) in source.iter().enumerate() {
        if conversation.flags & 2 != 0 {
            continue;
        }
        newest_first &= conversation.updated <= last_updated;
        last_updated = conversation.updated;
        let entry = &mut by_id[conversation.id as usize];
        // Only the last non-archived source with a duplicate ID wins manual-list lookup.
        *entry = (*entry & !INDEX_MASK) | (index as u32 + 1);
        if conversation.flags & 1 != 0 {
            if *entry & MANUAL_PIN == 0 {
                unlisted_pin.push(index as u32);
            }
        } else if *entry & MANUAL_NORMAL == 0 {
            normal_rows.push(index as u32);
        }
    }
    if !newest_first {
        // Source index breaks equal timestamps in original input order.
        let compare = |a: &u32, b: &u32| {
            source[*b as usize]
                .updated
                .cmp(&source[*a as usize].updated)
                .then_with(|| a.cmp(b))
        };
        unlisted_pin.sort_unstable_by(compare);
        normal_rows.sort_unstable_by(compare);
    }
    let mut pinned_rows = reserved(
        pinned
            .len()
            .checked_add(unlisted_pin.len())
            .ok_or(COMPATIBILITY)?,
    )?;
    for &id in pinned {
        let raw = by_id[id as usize] & INDEX_MASK;
        if raw != 0 {
            let index = (raw - 1) as usize;
            if source[index].flags & 1 != 0 {
                pinned_rows.push(index as u32);
            }
        }
    }
    pinned_rows.extend(unlisted_pin);
    for &id in normal {
        let raw = by_id[id as usize] & INDEX_MASK;
        if raw != 0 {
            let index = (raw - 1) as usize;
            if source[index].flags & 1 == 0 {
                normal_rows.push(index as u32);
            }
        }
    }
    Ok((pinned_rows, normal_rows))
}
fn prune(
    pool: usize,
    known: &[u32],
    pinned: &[u32],
    normal: &[u32],
) -> Result<(Vec<u32>, Vec<u32>), i32> {
    let mut present = reserved(pool)?;
    present.resize(pool, false);
    for &id in known {
        present[id as usize] = true;
    }
    let mut pinned_rows = reserved(pinned.len())?;
    let mut normal_rows = reserved(normal.len())?;
    for (index, &id) in pinned.iter().enumerate() {
        if present[id as usize] {
            pinned_rows.push(index as u32);
        }
    }
    for (index, &id) in normal.iter().enumerate() {
        if present[id as usize] {
            normal_rows.push(index as u32);
        }
    }
    Ok((pinned_rows, normal_rows))
}
fn encode(mode: u32, pinned: &[u32], normal: &[u32]) -> Result<Vec<u8>, i32> {
    let count = pinned
        .len()
        .checked_add(normal.len())
        .ok_or(COMPATIBILITY)?;
    let length = count
        .checked_mul(4)
        .and_then(|n| n.checked_add(16))
        .ok_or(COMPATIBILITY)?;
    if length > MAX_RESPONSE {
        return Err(COMPATIBILITY);
    }
    let mut bytes = Vec::new();
    bytes.try_reserve(length).map_err(|_| COMPATIBILITY)?;
    let header = [MAGIC, mode, pinned.len() as u32, normal.len() as u32];
    #[cfg(target_endian = "little")]
    unsafe {
        bytes.extend_from_slice(slice::from_raw_parts(
            header.as_ptr().cast::<u8>(),
            std::mem::size_of_val(&header),
        ));
        bytes.extend_from_slice(slice::from_raw_parts(
            pinned.as_ptr().cast::<u8>(),
            std::mem::size_of_val(pinned),
        ));
        bytes.extend_from_slice(slice::from_raw_parts(
            normal.as_ptr().cast::<u8>(),
            std::mem::size_of_val(normal),
        ));
    }
    #[cfg(target_endian = "big")]
    {
        for value in header {
            bytes.extend_from_slice(&value.to_le_bytes());
        }
        for &index in pinned.iter().chain(normal.iter()) {
            bytes.extend_from_slice(&index.to_le_bytes());
        }
    }
    Ok(bytes)
}

/// # Safety
/// Request points to immutable readable metadata, and output is aligned/writable until return.
/// A successful owned buffer must be released once using sx_search_free; errors return no buffer.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_drawer_order(
    request: *const u8,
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
    if request.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    if len > MAX_PROTOCOL {
        return COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let bytes = unsafe { slice::from_raw_parts(request, len) };
        let request = Request::parse(bytes)?;
        let (mode, pinned, normal) = match request.sources {
            Sources::Sections(source) => {
                let (pinned, normal) =
                    sections(request.pool, &source, &request.pinned, &request.normal)?;
                (1, pinned, normal)
            }
            Sources::Known(known) => {
                let (pinned, normal) =
                    prune(request.pool, &known, &request.pinned, &request.normal)?;
                (2, pinned, normal)
            }
        };
        let owned = encode(mode, &pinned, &normal)?.into_boxed_slice();
        let len = owned.len();
        let data = Box::into_raw(owned) as *mut u8;
        unsafe {
            output.write(SearchBuffer { data, len });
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
    use std::collections::{HashMap, HashSet};
    use std::time::Instant;

    fn oracle_sections(
        source: &[Conversation],
        pinned: &[u32],
        normal: &[u32],
    ) -> (Vec<u32>, Vec<u32>) {
        let pinned_set: HashSet<u32> = pinned.iter().copied().collect();
        let normal_set: HashSet<u32> = normal.iter().copied().collect();
        let mut by_id = HashMap::<u32, usize>::new();
        let mut unlisted_pin = Vec::new();
        let mut normal_rows = Vec::new();
        for (index, c) in source.iter().enumerate() {
            if c.flags & 2 != 0 {
                continue;
            }
            by_id.insert(c.id, index);
            if c.flags & 1 != 0 {
                if !pinned_set.contains(&c.id) {
                    unlisted_pin.push(index as u32);
                }
            } else if !normal_set.contains(&c.id) {
                normal_rows.push(index as u32);
            }
        }
        let compare = |a: &u32, b: &u32| {
            source[*b as usize]
                .updated
                .cmp(&source[*a as usize].updated)
                .then_with(|| a.cmp(b))
        };
        unlisted_pin.sort_by(compare);
        normal_rows.sort_by(compare);

        let mut pinned_rows = Vec::new();
        for &id in pinned {
            if let Some(&index) = by_id.get(&id)
                && source[index].flags & 1 != 0
            {
                pinned_rows.push(index as u32);
            }
        }
        pinned_rows.extend(unlisted_pin);
        for &id in normal {
            if let Some(&index) = by_id.get(&id)
                && source[index].flags & 1 == 0
            {
                normal_rows.push(index as u32);
            }
        }
        (pinned_rows, normal_rows)
    }

    fn oracle_prune(known: &[u32], pinned: &[u32], normal: &[u32]) -> (Vec<u32>, Vec<u32>) {
        let present: HashSet<u32> = known.iter().copied().collect();
        let pinned_rows = pinned
            .iter()
            .enumerate()
            .filter_map(|(i, id)| present.contains(id).then_some(i as u32))
            .collect();
        let normal_rows = normal
            .iter()
            .enumerate()
            .filter_map(|(i, id)| present.contains(id).then_some(i as u32))
            .collect();
        (pinned_rows, normal_rows)
    }

    fn build_mode1_wire(
        pool: u32,
        source: &[Conversation],
        pinned: &[u32],
        normal: &[u32],
    ) -> Vec<u8> {
        let mut out = Vec::new();
        for v in [
            MAGIC,
            1,
            pool,
            source.len() as u32,
            pinned.len() as u32,
            normal.len() as u32,
        ] {
            out.extend_from_slice(&v.to_le_bytes());
        }
        for c in source {
            out.extend_from_slice(&c.id.to_le_bytes());
            out.extend_from_slice(&c.flags.to_le_bytes());
            let ts = c.updated as u64;
            out.extend_from_slice(&(ts as u32).to_le_bytes());
            out.extend_from_slice(&((ts >> 32) as u32).to_le_bytes());
        }
        for &id in pinned.iter().chain(normal.iter()) {
            out.extend_from_slice(&id.to_le_bytes());
        }
        out
    }

    fn build_mode2_wire(pool: u32, known: &[u32], pinned: &[u32], normal: &[u32]) -> Vec<u8> {
        let mut out = Vec::new();
        for v in [
            MAGIC,
            2,
            pool,
            known.len() as u32,
            pinned.len() as u32,
            normal.len() as u32,
        ] {
            out.extend_from_slice(&v.to_le_bytes());
        }
        for &id in known.iter().chain(pinned.iter()).chain(normal.iter()) {
            out.extend_from_slice(&id.to_le_bytes());
        }
        out
    }

    fn decode_wire(buf: &SearchBuffer, expected_mode: u32) -> (Vec<u32>, Vec<u32>) {
        let bytes = unsafe { slice::from_raw_parts(buf.data, buf.len) };
        let header = |at: usize| u32::from_le_bytes(bytes[at..at + 4].try_into().unwrap());
        assert_eq!(header(0), MAGIC);
        assert_eq!(header(4), expected_mode);
        let pin_len = header(8) as usize;
        let norm_len = header(12) as usize;
        assert_eq!(bytes.len(), 16 + (pin_len + norm_len) * 4);
        let pinned = (0..pin_len).map(|i| header(16 + i * 4)).collect();
        let normal = (0..norm_len)
            .map(|i| header(16 + (pin_len + i) * 4))
            .collect();
        unsafe { crate::sx_search_free(buf.data, buf.len) };
        (pinned, normal)
    }

    #[test]
    fn packed_sections_and_prune_match_hash_oracle_across_5000_cases() {
        let mut rng = 0x517C_C1B7_2722_0A95u64;
        let mut next = || {
            rng ^= rng << 13;
            rng ^= rng >> 7;
            rng ^= rng << 17;
            rng as u32
        };

        for case in 0..5_000 {
            let pool = 1 + (next() % 48);
            let count = (next() % 40) as usize;
            let mut source = Vec::with_capacity(count);
            for _ in 0..count {
                source.push(Conversation {
                    id: next() % pool,
                    flags: next() % 4,
                    updated: if case % 4 == 0 {
                        // Already descending to exercise the sorted fast path too.
                        1_000_000 - (source.len() as i64) * 10
                    } else {
                        ((next() % 12) as i64) - 4
                    },
                });
            }
            let pin_len = (next() % 20) as usize;
            let norm_len = (next() % 20) as usize;
            let pinned: Vec<u32> = (0..pin_len).map(|_| next() % pool).collect();
            let normal: Vec<u32> = (0..norm_len).map(|_| next() % pool).collect();

            let (act_p, act_n) = sections(pool as usize, &source, &pinned, &normal).unwrap();
            let (exp_p, exp_n) = oracle_sections(&source, &pinned, &normal);
            assert_eq!((&act_p, &act_n), (&exp_p, &exp_n));

            if case < 200 {
                let wire = build_mode1_wire(pool, &source, &pinned, &normal);
                let mut out = SearchBuffer {
                    data: ptr::null_mut(),
                    len: 0,
                };
                assert_eq!(
                    unsafe { sx_drawer_order(wire.as_ptr(), wire.len(), &mut out) },
                    STATUS_OK
                );
                assert_eq!(decode_wire(&out, 1), (exp_p, exp_n));
            }

            let known: Vec<u32> = (0..(next() % 30) as usize).map(|_| next() % pool).collect();
            let (act_kp, act_kn) = prune(pool as usize, &known, &pinned, &normal).unwrap();
            let (exp_kp, exp_kn) = oracle_prune(&known, &pinned, &normal);
            assert_eq!((&act_kp, &act_kn), (&exp_kp, &exp_kn));

            if case < 200 {
                let wire = build_mode2_wire(pool, &known, &pinned, &normal);
                let mut out = SearchBuffer {
                    data: ptr::null_mut(),
                    len: 0,
                };
                assert_eq!(
                    unsafe { sx_drawer_order(wire.as_ptr(), wire.len(), &mut out) },
                    STATUS_OK
                );
                assert_eq!(decode_wire(&out, 2), (exp_kp, exp_kn));
            }
        }
    }

    #[test]
    #[ignore = "host timing probe: verifies dense drawer sections/prune throughput vs HashMap/HashSet oracle"]
    fn drawer_order_timing_probe() {
        let pool = 4_000usize;
        let source: Vec<Conversation> = (0..pool)
            .map(|i| Conversation {
                id: i as u32,
                flags: if i % 20 == 0 {
                    2
                } else if i % 7 == 0 {
                    1
                } else {
                    0
                },
                updated: ((i * 7919) % 100_000) as i64,
            })
            .collect();
        let pinned: Vec<u32> = (0..300).map(|i| (i * 7) as u32).collect();
        let normal: Vec<u32> = (0..2500).map(|i| ((i * 13) % pool) as u32).collect();
        let known: Vec<u32> = (0..3500).map(|i| i as u32).collect();

        let rounds = 400;
        let dense_start = Instant::now();
        let mut dense_sum = 0usize;
        for _ in 0..rounds {
            let (p, n) = sections(pool, &source, &pinned, &normal).unwrap();
            let (kp, kn) = prune(pool, &known, &pinned, &normal).unwrap();
            let encoded = encode(1, &p, &n).unwrap();
            dense_sum ^= p.len() ^ n.len() ^ kp.len() ^ kn.len() ^ encoded.len();
        }
        let dense_elapsed = dense_start.elapsed();

        let oracle_start = Instant::now();
        let mut oracle_sum = 0usize;
        for _ in 0..rounds {
            let (p, n) = oracle_sections(&source, &pinned, &normal);
            let (kp, kn) = oracle_prune(&known, &pinned, &normal);
            let encoded = encode(1, &p, &n).unwrap();
            oracle_sum ^= p.len() ^ n.len() ^ kp.len() ^ kn.len() ^ encoded.len();
        }
        let oracle_elapsed = oracle_start.elapsed();
        assert_eq!(dense_sum, oracle_sum);
        println!(
            "drawer_order_timing_probe: {rounds}x{pool} items -> dense={:?}, oracle={:?}, speedup={:.2}x",
            dense_elapsed,
            oracle_elapsed,
            oracle_elapsed.as_secs_f64() / dense_elapsed.as_secs_f64().max(1e-9)
        );
    }
}
