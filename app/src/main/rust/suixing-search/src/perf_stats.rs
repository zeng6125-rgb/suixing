//! Zero-string numerical aggregation for PerfSummary and nearest-rank PerfHealth statistics.
use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::slice;

const STATUS_COMPATIBILITY: i32 = 4;
const MODE_SUMMARY: i32 = 1;
const MODE_HEALTH: i32 = 2;
const SLOW_MS: i64 = 60_000;
const MAX_RECORDS: usize = 1_000_000;

#[inline]
fn cache_percent(prompt: i32, cached: i32) -> f64 {
    if prompt <= 0 {
        0.0
    } else {
        (i64::from(cached) as f64) * 100.0 / (i64::from(prompt) as f64)
    }
}

#[inline]
fn tokens_per_second(completion: i32, total: i64) -> f64 {
    if completion <= 0 || total <= 0 {
        0.0
    } else {
        (f64::from(completion) * 1000.0) / (total as f64)
    }
}

#[inline]
fn nearest_rank_sorted(sorted: &[i64], p: f64) -> i64 {
    if sorted.is_empty() {
        return 0;
    }
    let count = sorted.len();
    let rank = (p * (count as f64)).ceil() as isize;
    let index = rank.clamp(1, count as isize) as usize - 1;
    sorted[index]
}

pub(crate) fn compute_summary(longs: &[i64], ints: &[i32], count: usize) -> [i64; 4] {
    let mut ttft_sum = 0i64;
    let mut ttft_n = 0usize;
    let mut total_sum = 0i64;
    let mut total_n = 0usize;
    let mut cache_sum = 0.0f64;
    let mut cache_n = 0usize;
    let mut tps_sum = 0.0f64;
    let mut tps_n = 0usize;

    // Reverse iteration preserves exact IEEE-754 floating-point summation order with Kotlin's `records.asReversed()`.
    for i in (0..count).rev() {
        let ttft = longs[i * 2];
        let total = longs[i * 2 + 1];
        let prompt = ints[i * 3];
        let completion = ints[i * 3 + 1];
        let cached = ints[i * 3 + 2];

        if ttft > 0 {
            ttft_sum = ttft_sum.wrapping_add(ttft);
            ttft_n += 1;
        }
        if total > 0 {
            total_sum = total_sum.wrapping_add(total);
            total_n += 1;
        }
        if prompt > 0 {
            cache_sum += cache_percent(prompt, cached);
            cache_n += 1;
        }
        let tps = tokens_per_second(completion, total);
        if tps > 0.0 {
            tps_sum += tps;
            tps_n += 1;
        }
    }

    let avg_ttft = if ttft_n == 0 {
        0
    } else {
        ((ttft_sum as f64) / (ttft_n as f64)) as i64
    };
    let avg_total = if total_n == 0 {
        0
    } else {
        ((total_sum as f64) / (total_n as f64)) as i64
    };
    let avg_cache = if cache_n == 0 {
        0.0
    } else {
        cache_sum / (cache_n as f64)
    };
    let avg_tps = if tps_n == 0 {
        0.0
    } else {
        tps_sum / (tps_n as f64)
    };
    [
        avg_ttft,
        avg_total,
        avg_cache.to_bits() as i64,
        avg_tps.to_bits() as i64,
    ]
}

pub(crate) fn compute_health(longs: &[i64], ints: &[i32], count: usize) -> [i64; 8] {
    let mut ttft_vals = Vec::with_capacity(count);
    let mut total_vals = Vec::with_capacity(count);
    let mut cache_sum = 0.0f64;
    let mut cache_count = 0usize;
    let mut tps_sum = 0.0f64;
    let mut tps_count = 0usize;
    let mut no_usage_runs = 0i64;
    let mut slow_runs = 0i64;

    for i in 0..count {
        let ttft = longs[i * 2];
        let total = longs[i * 2 + 1];
        let prompt = ints[i * 3];
        let completion = ints[i * 3 + 1];
        let cached = ints[i * 3 + 2];

        if ttft > 0 {
            ttft_vals.push(ttft);
        }
        if total > 0 {
            total_vals.push(total);
            if total > SLOW_MS {
                slow_runs += 1;
            }
        }
        if prompt > 0 {
            cache_sum += cache_percent(prompt, cached);
            cache_count += 1;
        } else {
            no_usage_runs += 1;
        }
        let tps = tokens_per_second(completion, total);
        if tps > 0.0 {
            tps_sum += tps;
            tps_count += 1;
        }
    }

    ttft_vals.sort_unstable();
    total_vals.sort_unstable();
    let cache_avg = if cache_count > 0 {
        cache_sum / (cache_count as f64)
    } else {
        0.0
    };
    let tps_avg = if tps_count > 0 {
        tps_sum / (tps_count as f64)
    } else {
        0.0
    };
    [
        nearest_rank_sorted(&ttft_vals, 0.50),
        nearest_rank_sorted(&ttft_vals, 0.90),
        nearest_rank_sorted(&total_vals, 0.50),
        nearest_rank_sorted(&total_vals, 0.90),
        cache_avg.to_bits() as i64,
        tps_avg.to_bits() as i64,
        no_usage_runs,
        slow_runs,
    ]
}

/// # Safety
/// `longs` has `count * 2` readable `i64` values, `ints` has `count * 3` readable `i32` values,
/// and `out_words` has `out_len` writable `i64` slots (`4` for `MODE_SUMMARY`, `8` for `MODE_HEALTH`).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_perf_stats(
    longs: *const i64,
    ints: *const i32,
    count: usize,
    mode: i32,
    out_words: *mut i64,
    out_len: usize,
) -> i32 {
    if out_words.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    let expected_out = match mode {
        MODE_SUMMARY => 4,
        MODE_HEALTH => 8,
        _ => return STATUS_REQUEST_ERROR,
    };
    if out_len != expected_out {
        return STATUS_REQUEST_ERROR;
    }
    unsafe { slice::from_raw_parts_mut(out_words, expected_out).fill(0) };
    if count == 0 {
        return STATUS_OK;
    }
    if count > MAX_RECORDS {
        return STATUS_COMPATIBILITY;
    }
    if longs.is_null() || ints.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let long_slice = unsafe { slice::from_raw_parts(longs, count * 2) };
        let int_slice = unsafe { slice::from_raw_parts(ints, count * 3) };
        match mode {
            MODE_SUMMARY => {
                let words = compute_summary(long_slice, int_slice, count);
                unsafe { slice::from_raw_parts_mut(out_words, 4).copy_from_slice(&words) };
            }
            MODE_HEALTH => {
                let words = compute_health(long_slice, int_slice, count);
                unsafe { slice::from_raw_parts_mut(out_words, 8).copy_from_slice(&words) };
            }
            _ => return Err(STATUS_REQUEST_ERROR),
        }
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

/// # Safety
/// `values` holds `len` readable `i64` elements when `len > 0`; `out_value` is a writable `i64`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_perf_percentile(
    values: *const i64,
    len: usize,
    p: f64,
    out_value: *mut i64,
) -> i32 {
    if out_value.is_null() || (len != 0 && values.is_null()) {
        return STATUS_REQUEST_ERROR;
    }
    unsafe { out_value.write(0) };
    if len == 0 {
        return STATUS_OK;
    }
    if len > MAX_RECORDS || !p.is_finite() {
        return STATUS_COMPATIBILITY;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let input = unsafe { slice::from_raw_parts(values, len) };
        let mut sorted = input.to_vec();
        let rank = (p * (len as f64)).ceil() as isize;
        let idx = rank.clamp(1, len as isize) as usize - 1;
        let (_, nth, _) = sorted.select_nth_unstable(idx);
        unsafe { out_value.write(*nth) };
        Ok::<(), i32>(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

const MAX_EXACT_TPS_ROUND: f64 = 4_503_599_627_370_496.0;

#[inline]
pub(crate) fn tps_decode_ms(elapsed_ms: i64, first_token_ms: i64) -> i64 {
    let raw = if first_token_ms > 0 {
        elapsed_ms.wrapping_sub(first_token_ms)
    } else {
        elapsed_ms
    };
    raw.max(0)
}

#[inline]
pub(crate) fn tps_of(output_tokens: i32, decode_ms: i64) -> f64 {
    if decode_ms <= 0 || output_tokens <= 0 {
        0.0
    } else {
        f64::from(output_tokens) * 1000.0 / (decode_ms as f64)
    }
}

/// Encodes formatted TPS without heap allocation:
/// - `>= 0 && code & 1 == 0` -> whole integer `code >> 1`
/// - `>= 0 && code & 1 == 1` -> one-decimal tenths `code >> 1` (`1..=99`, non-multiple of 10)
/// - `-STATUS_COMPATIBILITY` (`-4`) -> caller falls back to JVM rounding/formatting
pub(crate) fn tps_format_code(tps: f64) -> i64 {
    let clamped = if tps.is_finite() && tps > 0.0 {
        tps
    } else {
        0.0
    };
    if clamped >= MAX_EXACT_TPS_ROUND {
        return -i64::from(STATUS_COMPATIBILITY);
    }
    if clamped >= 10.0 {
        (clamped.round() as i64) << 1
    } else {
        let tenths = (clamped * 10.0).round() as i64;
        if tenths % 10 == 0 {
            (tenths / 10) << 1
        } else {
            (tenths << 1) | 1
        }
    }
}

/// Computes and encodes `Tps.label`: returns `-1` if `tps <= 0.0`, `>= 0` encoded TPS otherwise,
/// or `-4` for compatibility fallback.
pub(crate) fn tps_label_code(output_tokens: i32, elapsed_ms: i64, first_token_ms: i64) -> i64 {
    let decode = tps_decode_ms(elapsed_ms, first_token_ms);
    let tps = tps_of(output_tokens, decode);
    if tps <= 0.0 { -1 } else { tps_format_code(tps) }
}

#[unsafe(no_mangle)]
pub extern "C" fn sx_tps_decode_ms(elapsed_ms: i64, first_token_ms: i64) -> i64 {
    tps_decode_ms(elapsed_ms, first_token_ms)
}

#[unsafe(no_mangle)]
pub extern "C" fn sx_tps_of(output_tokens: i32, decode_ms: i64) -> f64 {
    tps_of(output_tokens, decode_ms)
}

#[unsafe(no_mangle)]
pub extern "C" fn sx_tps_format_code(tps: f64) -> i64 {
    tps_format_code(tps)
}

#[unsafe(no_mangle)]
pub extern "C" fn sx_tps_label_code(
    output_tokens: i32,
    elapsed_ms: i64,
    first_token_ms: i64,
) -> i64 {
    tps_label_code(output_tokens, elapsed_ms, first_token_ms)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn summary_and_health_match_kotlin_rules_and_nearest_rank() {
        // 3 records: [ttft, total] & [prompt, completion, cached]
        let longs = [0, 1000, 500, 2000, 0, 0];
        let ints = [300, 10, 100, 100, 10, 100, 0, 0, 0];
        let summary = compute_summary(&longs, &ints, 3);
        assert_eq!(summary[0], 500);
        assert_eq!(summary[1], 1500);
        let cache = f64::from_bits(summary[2] as u64);
        assert!((cache - (100.0 + 100.0 / 3.0) / 2.0).abs() < 1e-12);
        let tps = f64::from_bits(summary[3] as u64);
        assert!((tps - ((10_000.0 / 2000.0) + (10_000.0 / 1000.0)) / 2.0).abs() < 1e-12);

        let health = compute_health(&longs, &ints, 3);
        assert_eq!((health[0], health[1]), (500, 500));
        assert_eq!((health[2], health[3]), (1000, 2000));
        assert_eq!(health[6], 1); // noUsageRuns
        assert_eq!(health[7], 0); // slowRuns

        // Percentile checks nearest-rank without interpolation.
        let p_input = [40i64, 10, 30, 20];
        let mut out = 0i64;
        assert_eq!(
            unsafe { sx_perf_percentile(p_input.as_ptr(), p_input.len(), 0.50, &mut out) },
            STATUS_OK
        );
        assert_eq!(out, 20);
        assert_eq!(
            unsafe { sx_perf_percentile(p_input.as_ptr(), p_input.len(), 0.90, &mut out) },
            STATUS_OK
        );
        assert_eq!(out, 40);
    }

    #[test]
    fn tps_decode_rate_and_format_match_dsh_rules() {
        assert_eq!(tps_decode_ms(4594, 1746), 2848);
        assert_eq!(tps_decode_ms(4594, 0), 4594);
        assert_eq!(tps_decode_ms(100, 500), 0);

        let r = tps_of(780, 2848);
        assert!((r - 273.8764).abs() < 0.01);
        assert_eq!(tps_of(0, 5000), 0.0);
        assert_eq!(tps_of(100, 0), 0.0);

        assert_eq!(tps_format_code(10.0), 10 << 1);
        assert_eq!(tps_format_code(10.4), 10 << 1);
        assert_eq!(tps_format_code(10.5), 11 << 1);
        assert_eq!(tps_format_code(273.88), 274 << 1);
        assert_eq!(tps_format_code(7.34), (73 << 1) | 1);
        assert_eq!(tps_format_code(7.35), (74 << 1) | 1);
        assert_eq!(tps_format_code(9.94), (99 << 1) | 1);
        // 9.96 * 10 = 99.6 -> rounds to 100 tenths -> whole integer "10"
        assert_eq!(tps_format_code(9.96), 10 << 1);
        assert_eq!(tps_format_code(-5.0), 0);
        assert_eq!(tps_format_code(f64::NAN), 0);
        assert_eq!(tps_format_code(f64::INFINITY), 0);
        assert_eq!(tps_label_code(0, 4594, 1746), -1);
        assert_eq!(tps_label_code(780, 4594, 1746), 274 << 1);
    }
}
