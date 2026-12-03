//! Transcript selection and grouping. Payloads remain owned by Kotlin.
//!
//! Kotlin interns every string into a dense table before the call (`""` is 0, then at most the
//! pending run, two strings per message and two per active pick), so all lookups below index
//! flat vectors instead of hashing.
use crate::{Input, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer};
use std::ops::Range;
use std::{
    panic::{AssertUnwindSafe, catch_unwind},
    ptr, slice,
};

const NO_PICK: u32 = u32::MAX;

struct Message {
    id: u32,
    run: u32,
    role: u32,
    flags: u32,
    turn: u32,
}
#[derive(Default)]
struct Turn {
    runs: Vec<u32>,
    selected: u32,
    tail: Option<usize>,
}
struct Row {
    first: usize,
    owner: usize,
    previous: Option<usize>,
    branch: Option<u32>,
    events: Range<usize>,
    render: bool,
}
#[inline]
fn integer(out: &mut Vec<u8>, value: usize) {
    out.extend_from_slice(&(value as u32).to_le_bytes());
}
#[inline]
fn checked(id: u32, limit: usize) -> Result<u32, i32> {
    if (id as usize) < limit {
        Ok(id)
    } else {
        Err(STATUS_REQUEST_ERROR)
    }
}
fn plan(bytes: &[u8]) -> Result<Vec<u8>, i32> {
    let mut input = Input { bytes, at: 0 };
    let count = input.u32().ok_or(STATUS_REQUEST_ERROR)? as usize;
    let running = input.u32().ok_or(STATUS_REQUEST_ERROR)? != 0;
    let has_pending = input.u32().ok_or(STATUS_REQUEST_ERROR)? != 0;
    let pending = input.u32().ok_or(STATUS_REQUEST_ERROR)?;
    // Reject a forged count before allocating: each message needs four more words plus the pick count.
    if count
        .checked_mul(16)
        .and_then(|n| n.checked_add(20))
        .is_none_or(|n| n > bytes.len())
    {
        return Err(STATUS_REQUEST_ERROR);
    }
    let picks = (bytes.len() - 20 - count * 16) / 8;
    let limit = 2 + 2 * count + 2 * picks;
    let pending = checked(pending, limit)?;
    let mut messages = Vec::with_capacity(count);
    for _ in 0..count {
        messages.push(Message {
            id: checked(input.u32().ok_or(STATUS_REQUEST_ERROR)?, limit)?,
            run: checked(input.u32().ok_or(STATUS_REQUEST_ERROR)?, limit)?,
            role: input.u32().ok_or(STATUS_REQUEST_ERROR)?,
            flags: input.u32().ok_or(STATUS_REQUEST_ERROR)?,
            turn: 0,
        });
    }
    if input.u32().ok_or(STATUS_REQUEST_ERROR)? as usize != picks
        || input.at + picks * 8 != bytes.len()
    {
        return Err(STATUS_REQUEST_ERROR);
    }
    let mut active = vec![NO_PICK; limit];
    for _ in 0..picks {
        let turn = checked(input.u32().ok_or(STATUS_REQUEST_ERROR)?, limit)?;
        active[turn as usize] = checked(input.u32().ok_or(STATUS_REQUEST_ERROR)?, limit)?;
    }

    // Legacy repeated message IDs use their last occurrence's turn.
    let mut message_turns = vec![0u32; limit];
    let mut current = 0;
    for message in &messages {
        if message.role == 1 && message.flags & 1 == 0 {
            current = message.id;
        }
        message_turns[message.id as usize] = current;
    }
    let mut turns: Vec<Turn> = Vec::new();
    turns.resize_with(limit, Turn::default);
    for message in &mut messages {
        message.turn = message_turns[message.id as usize];
        if message.role == 1 || message.turn == 0 {
            continue;
        }
        let list = &mut turns[message.turn as usize].runs;
        if !list.contains(&message.run) {
            list.push(message.run);
        }
    }
    drop(message_turns);
    for (id, turn) in turns.iter_mut().enumerate() {
        let Some(&last) = turn.runs.last() else {
            continue;
        };
        let list = &turn.runs;
        let pick = active[id];
        turn.selected =
            if pick != NO_PICK && (list.contains(&pick) || has_pending && pick == pending) {
                pick
            } else {
                list.iter()
                    .rev()
                    .find(|run| **run != 0)
                    .copied()
                    .unwrap_or(last)
            };
    }
    drop(active);

    let mut shown = Vec::with_capacity(messages.len());
    let mut last_question = 0;
    for (index, message) in messages.iter().enumerate() {
        if message.role == 1
            || message.turn == 0
            || turns[message.turn as usize].selected == message.run
        {
            shown.push(index);
            if message.role == 1 && message.flags & 1 == 0 {
                last_question = message.id;
            }
        }
    }
    for &i in &shown {
        let m = &messages[i];
        if !(has_pending && m.run == pending) && m.role == 2 && m.flags & 2 != 0 && m.turn != 0 {
            turns[m.turn as usize].tail = Some(i);
        }
    }
    let branch_for = |i: usize| {
        let m = &messages[i];
        if has_pending && m.run == pending || m.turn == 0 {
            return None;
        }
        let turn = &turns[m.turn as usize];
        (turn.tail == Some(i) && (turn.runs.len() >= 2 || m.turn == last_question && !running))
            .then_some(m.turn)
    };
    let mut rows: Vec<Row> = Vec::with_capacity(shown.len());
    // Only the open row can receive later events. Rows inserted without closing it
    // (system receipts) have no events, so each row uses a contiguous range.
    let mut events: Vec<(u32, u32)> = Vec::with_capacity(shown.len());
    let mut previous = None;
    let mut open: Option<usize> = None;
    for &i in &shown {
        let m = &messages[i];
        let visible = m.flags & 2 != 0;
        let render = !(has_pending && m.run == pending);
        match m.role {
            3 => {
                let start = events.len();
                events.push((2, i as u32));
                if let Some(row) = open {
                    rows[row].events.end = events.len();
                } else {
                    rows.push(Row {
                        first: i,
                        owner: i,
                        previous,
                        branch: None,
                        events: start..events.len(),
                        render,
                    });
                    open = Some(rows.len() - 1);
                    previous = Some(i);
                }
            }
            2 if visible => {
                let start = events.len();
                events.push((1, i as u32));
                if let Some(row) = open.filter(|&row| messages[rows[row].first].run == m.run) {
                    rows[row].events.end = events.len();
                    rows[row].owner = i;
                    if let Some(branch) = branch_for(i) {
                        rows[row].branch = Some(branch);
                    }
                } else {
                    rows.push(Row {
                        first: i,
                        owner: i,
                        previous,
                        branch: branch_for(i),
                        events: start..events.len(),
                        render,
                    });
                    open = Some(rows.len() - 1);
                }
                previous = Some(i);
            }
            2 => {}
            1 if m.flags & 1 != 0 => {
                let start = events.len();
                events.push((3, i as u32));
                if let Some(row) = open {
                    rows[row].events.end = events.len();
                } else {
                    rows.push(Row {
                        first: i,
                        owner: i,
                        previous,
                        branch: None,
                        events: start..events.len(),
                        render,
                    });
                }
                previous = Some(i);
            }
            _ if visible => {
                rows.push(Row {
                    first: i,
                    owner: i,
                    previous,
                    branch: None,
                    events: 0..0,
                    render,
                });
                previous = Some(i);
                if m.role != 4 {
                    open = None;
                }
            }
            _ => {}
        }
    }
    let rendered = rows.iter().filter(|row| row.render).count();
    let mut output = Vec::with_capacity(4 + rendered * 24 + events.len() * 8);
    integer(&mut output, rendered);
    for row in rows.iter().filter(|row| row.render) {
        integer(&mut output, row.first);
        integer(&mut output, row.owner);
        integer(&mut output, row.previous.unwrap_or(usize::MAX));
        if let Some(id) = row.branch {
            let turn = &turns[id as usize];
            let siblings = &turn.runs;
            integer(&mut output, 1);
            integer(&mut output, id as usize);
            integer(
                &mut output,
                siblings
                    .iter()
                    .position(|&run| run == turn.selected)
                    .unwrap_or(0),
            );
            integer(&mut output, usize::from(id == last_question && !running));
            integer(&mut output, siblings.len());
            for &run in siblings {
                integer(&mut output, run as usize);
            }
        } else {
            integer(&mut output, 0);
        }
        integer(&mut output, row.events.len());
        for &(kind, source) in &events[row.events.clone()] {
            integer(&mut output, kind as usize);
            integer(&mut output, source as usize);
        }
    }
    Ok(output)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_transcript_plan(
    bytes: *const u8,
    len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if output.is_null() || bytes.is_null() || len < 16 {
        return STATUS_REQUEST_ERROR;
    }
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        });
    }
    match catch_unwind(AssertUnwindSafe(|| {
        plan(unsafe { slice::from_raw_parts(bytes, len) })
    })) {
        Ok(Ok(bytes)) => {
            let bytes = bytes.into_boxed_slice();
            let len = bytes.len();
            unsafe {
                output.write(SearchBuffer {
                    data: Box::into_raw(bytes).cast(),
                    len,
                });
            }
            0
        }
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_transcript_page(
    flags: *const u8,
    count: usize,
    want: i32,
    output: *mut i32,
) {
    let flags = if count == 0 {
        &[]
    } else {
        unsafe { slice::from_raw_parts(flags, count) }
    };
    let cap = want.max(1) as usize;
    let mut ring = vec![0; cap.min(count.max(1))];
    let mut total = 0usize;
    for (i, &flag) in flags.iter().enumerate() {
        if flag != 0 {
            let slot = total % ring.len();
            ring[slot] = i;
            total += 1;
        }
    }
    let drawn = (want.max(1) as usize).min(total);
    let first = total - drawn;
    let from = if first == 0 {
        0
    } else {
        ring[first % ring.len()]
    };
    unsafe {
        output.write(from as i32);
        output.add(1).write(total as i32);
        output.add(2).write(drawn as i32);
    }
}

#[cfg(test)]
mod parity_tests {
    use super::*;
    use std::collections::HashMap;

    /// The previous hash-map implementation, kept verbatim as the parity oracle.
    fn plan_reference(bytes: &[u8]) -> Result<Vec<u8>, i32> {
        let mut input = Input { bytes, at: 0 };
        let count = input.u32().ok_or(STATUS_REQUEST_ERROR)? as usize;
        let running = input.u32().ok_or(STATUS_REQUEST_ERROR)? != 0;
        let has_pending = input.u32().ok_or(STATUS_REQUEST_ERROR)? != 0;
        let pending = input.u32().ok_or(STATUS_REQUEST_ERROR)?;
        let mut messages = Vec::with_capacity(count);
        for _ in 0..count {
            messages.push(Message {
                id: input.u32().ok_or(STATUS_REQUEST_ERROR)?,
                run: input.u32().ok_or(STATUS_REQUEST_ERROR)?,
                role: input.u32().ok_or(STATUS_REQUEST_ERROR)?,
                flags: input.u32().ok_or(STATUS_REQUEST_ERROR)?,
                turn: 0,
            });
        }
        let picks = input.u32().ok_or(STATUS_REQUEST_ERROR)?;
        let mut active = HashMap::new();
        for _ in 0..picks {
            active.insert(
                input.u32().ok_or(STATUS_REQUEST_ERROR)?,
                input.u32().ok_or(STATUS_REQUEST_ERROR)?,
            );
        }
        if input.at != bytes.len() {
            return Err(STATUS_REQUEST_ERROR);
        }
        let mut message_turns = HashMap::with_capacity(count);
        let mut current = 0;
        for message in &messages {
            if message.role == 1 && message.flags & 1 == 0 {
                current = message.id;
            }
            message_turns.insert(message.id, current);
        }
        let mut turns: HashMap<u32, Turn> = HashMap::new();
        for message in &mut messages {
            message.turn = message_turns[&message.id];
            if message.role == 1 || message.turn == 0 {
                continue;
            }
            let list = &mut turns.entry(message.turn).or_default().runs;
            if !list.contains(&message.run) {
                list.push(message.run);
            }
        }
        for (id, turn) in &mut turns {
            let list = &turn.runs;
            turn.selected = active
                .get(id)
                .copied()
                .filter(|value| list.contains(value) || has_pending && *value == pending)
                .unwrap_or_else(|| {
                    list.iter()
                        .rev()
                        .find(|run| **run != 0)
                        .copied()
                        .unwrap_or(list[list.len() - 1])
                });
        }
        let shown: Vec<_> = messages
            .iter()
            .enumerate()
            .filter_map(|(index, message)| {
                (message.role == 1
                    || message.turn == 0
                    || turns[&message.turn].selected == message.run)
                    .then_some(index)
            })
            .collect();
        let last_question = shown
            .iter()
            .rev()
            .find(|&&i| messages[i].role == 1 && messages[i].flags & 1 == 0)
            .map(|&i| messages[i].id)
            .unwrap_or(0);
        for &i in &shown {
            let m = &messages[i];
            if !(has_pending && m.run == pending) && m.role == 2 && m.flags & 2 != 0 && m.turn != 0
            {
                turns.get_mut(&m.turn).unwrap().tail = Some(i);
            }
        }
        let branch_for = |i: usize| {
            let m = &messages[i];
            if has_pending && m.run == pending || m.turn == 0 {
                return None;
            }
            let turn = &turns[&m.turn];
            (turn.tail == Some(i) && (turn.runs.len() >= 2 || m.turn == last_question && !running))
                .then_some(m.turn)
        };
        let mut rows: Vec<Row> = Vec::new();
        let mut events = Vec::new();
        let mut previous = None;
        let mut open: Option<usize> = None;
        for &i in &shown {
            let m = &messages[i];
            let visible = m.flags & 2 != 0;
            let render = !(has_pending && m.run == pending);
            match m.role {
                3 => {
                    let start = events.len();
                    events.push((2u32, i as u32));
                    if let Some(row) = open {
                        rows[row].events.end = events.len();
                    } else {
                        rows.push(Row {
                            first: i,
                            owner: i,
                            previous,
                            branch: None,
                            events: start..events.len(),
                            render,
                        });
                        open = Some(rows.len() - 1);
                        previous = Some(i);
                    }
                }
                2 if visible => {
                    let start = events.len();
                    events.push((1u32, i as u32));
                    if let Some(row) = open.filter(|&row| messages[rows[row].first].run == m.run) {
                        rows[row].events.end = events.len();
                        rows[row].owner = i;
                        if let Some(branch) = branch_for(i) {
                            rows[row].branch = Some(branch);
                        }
                    } else {
                        rows.push(Row {
                            first: i,
                            owner: i,
                            previous,
                            branch: branch_for(i),
                            events: start..events.len(),
                            render,
                        });
                        open = Some(rows.len() - 1);
                    }
                    previous = Some(i);
                }
                2 => {}
                1 if m.flags & 1 != 0 => {
                    let start = events.len();
                    events.push((3u32, i as u32));
                    if let Some(row) = open {
                        rows[row].events.end = events.len();
                    } else {
                        rows.push(Row {
                            first: i,
                            owner: i,
                            previous,
                            branch: None,
                            events: start..events.len(),
                            render,
                        });
                    }
                    previous = Some(i);
                }
                _ if visible => {
                    rows.push(Row {
                        first: i,
                        owner: i,
                        previous,
                        branch: None,
                        events: 0..0,
                        render,
                    });
                    previous = Some(i);
                    if m.role != 4 {
                        open = None;
                    }
                }
                _ => {}
            }
        }
        let mut output = Vec::new();
        integer(&mut output, rows.iter().filter(|row| row.render).count());
        for row in rows.iter().filter(|row| row.render) {
            integer(&mut output, row.first);
            integer(&mut output, row.owner);
            integer(&mut output, row.previous.unwrap_or(usize::MAX));
            if let Some(id) = row.branch {
                let turn = &turns[&id];
                let siblings = &turn.runs;
                integer(&mut output, 1);
                integer(&mut output, id as usize);
                integer(
                    &mut output,
                    siblings
                        .iter()
                        .position(|&run| run == turn.selected)
                        .unwrap_or(0),
                );
                integer(&mut output, usize::from(id == last_question && !running));
                integer(&mut output, siblings.len());
                for run in siblings {
                    integer(&mut output, *run as usize);
                }
            } else {
                integer(&mut output, 0);
            }
            integer(&mut output, row.events.len());
            for &(kind, source) in &events[row.events.clone()] {
                integer(&mut output, kind as usize);
                integer(&mut output, source as usize);
            }
        }
        Ok(output)
    }

    struct Rng(u64);
    impl Rng {
        fn next(&mut self) -> u64 {
            self.0 ^= self.0 << 13;
            self.0 ^= self.0 >> 7;
            self.0 ^= self.0 << 17;
            self.0
        }
        fn below(&mut self, n: u64) -> u64 {
            self.next() % n
        }
    }

    /// Mirrors `NativeTranscript.rows`: dense interning with `""` first, then the pending run.
    fn request(rng: &mut Rng) -> Vec<u8> {
        let mut ids: HashMap<String, u32> = HashMap::new();
        let mut intern = |value: String| -> u32 {
            let next = ids.len() as u32;
            *ids.entry(value).or_insert(next)
        };
        intern(String::new());
        let count = rng.below(160) as usize;
        let running = rng.below(2) as u32;
        let has_pending = rng.below(3) == 0;
        let run_pool = 1 + rng.below(6);
        let run_name = |rng: &mut Rng| {
            if rng.below(5) == 0 {
                String::new()
            } else {
                format!("r{}", rng.below(run_pool))
            }
        };
        let pending_name = if has_pending {
            run_name(rng)
        } else {
            String::new()
        };
        let mut words = vec![
            count as u32,
            running,
            has_pending as u32,
            intern(pending_name),
        ];
        let mut message_names: Vec<String> = Vec::new();
        for k in 0..count {
            let name = if k > 0 && rng.below(12) == 0 {
                message_names[rng.below(message_names.len() as u64) as usize].clone()
            } else if rng.below(40) == 0 {
                String::new()
            } else {
                format!("m{k}")
            };
            message_names.push(name.clone());
            words.push(intern(name));
            words.push(intern(run_name(rng)));
            words.push(rng.below(5) as u32);
            words.push(rng.below(4) as u32);
        }
        let picks = rng.below(6) as usize;
        words.push(picks as u32);
        for _ in 0..picks {
            let turn = if message_names.is_empty() || rng.below(4) == 0 {
                format!("t{}", rng.below(100))
            } else {
                message_names[rng.below(message_names.len() as u64) as usize].clone()
            };
            words.push(intern(turn));
            words.push(intern(run_name(rng)));
        }
        words.iter().flat_map(|w| w.to_le_bytes()).collect()
    }

    #[test]
    #[ignore = "host timing probe: cargo test --release -- --ignored --nocapture"]
    fn dense_tables_timing_probe() {
        let mut rng = Rng(0xD1B5_4A32_D192_ED03);
        let mut words = vec![2000u32, 0, 0, 0];
        let mut turn = 0u32;
        for k in 0..2000u32 {
            let role = if k % 6 == 0 {
                1
            } else {
                2 + (rng.below(2) as u32)
            };
            if role == 1 {
                turn = k;
            }
            let run = 2 + 2 * (turn.min(1998) + rng.below(2) as u32);
            words.extend([1 + 2 * k, run, role, 2]);
        }
        words.push(0);
        let bytes: Vec<u8> = words.iter().flat_map(|w| w.to_le_bytes()).collect();
        assert_eq!(plan(&bytes), plan_reference(&bytes));
        let time = |f: &dyn Fn(&[u8]) -> Result<Vec<u8>, i32>| {
            let start = std::time::Instant::now();
            for _ in 0..500 {
                std::hint::black_box(f(std::hint::black_box(&bytes)).unwrap());
            }
            start.elapsed().as_secs_f64() * 1e6 / 500.0
        };
        let (old, new) = (time(&plan_reference), time(&plan));
        println!("transcript plan 2000 messages: hash map {old:.1} us, dense {new:.1} us");
    }

    #[test]
    fn dense_tables_match_the_hash_map_plan() {
        let mut rng = Rng(0x9E37_79B9_7F4A_7C15);
        for _ in 0..20_000 {
            let bytes = request(&mut rng);
            assert_eq!(plan(&bytes), plan_reference(&bytes));
        }
    }

    #[test]
    fn out_of_table_ids_and_forged_counts_are_rejected() {
        let words = |w: &[u32]| w.iter().flat_map(|v| v.to_le_bytes()).collect::<Vec<u8>>();
        assert_eq!(
            plan(&words(&[0, 0, 0, 0, 0])),
            plan_reference(&words(&[0, 0, 0, 0, 0]))
        );
        assert_eq!(
            plan(&words(&[1, 0, 0, 0, 99, 0, 1, 0, 0])),
            Err(STATUS_REQUEST_ERROR)
        );
        assert_eq!(
            plan(&words(&[u32::MAX, 0, 0, 0, 0])),
            Err(STATUS_REQUEST_ERROR)
        );
        assert_eq!(
            plan(&words(&[0, 0, 0, 0, 1, 0, 0])),
            plan_reference(&words(&[0, 0, 0, 0, 1, 0, 0]))
        );
        assert_eq!(
            plan(&words(&[0, 0, 0, 0, 2, 0, 0])),
            Err(STATUS_REQUEST_ERROR)
        );
        assert_eq!(
            plan_reference(&words(&[0, 0, 0, 0, 2, 0, 0])),
            Err(STATUS_REQUEST_ERROR)
        );
    }
}
