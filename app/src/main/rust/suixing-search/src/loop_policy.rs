//! Portable terminal-action policy. Platform callbacks, localized text, statistics, events and
//! Throwable identity never cross this boundary. The five action slots have a fixed execution order.
//! Keep reason IDs and action slots in sync with app/src/main/java/com/suixing/agent/agent/NativeLoopPolicy.kt.

use crate::{STATUS_OK, STATUS_REQUEST_ERROR};
use std::slice;

const MAGIC: i32 = 0x3150_584c;
const PLAN_INTS: usize = 8;

// Slots: prepare, message, event, state, throw.
// Prepare: none=0, cancelled-and-return-if-false=1, caller-cancelled=2.
// Message: none=0, step-limit=1, missing-summary=2, error=3, error-with-retries=4.
// Event: none=0, finished-text=1, finished-empty=2, failed-message=3.
// State: done=1, cancelled=2, failed=3. Throw: none=0, caller=1, error=2, wrapped=3.
const BASE_PLANS: [[i32; 5]; 8] = [
    [0, 0, 1, 1, 0], // 1: Done
    [0, 0, 2, 1, 0], // 2: GoalStopped
    [0, 0, 2, 1, 0], // 3: DirectToolRejected
    [0, 1, 3, 3, 0], // 4: StepLimit
    [0, 2, 3, 3, 0], // 5: MissingGoalSummary
    [1, 0, 2, 2, 0], // 6: Cancelled: prepare=false stops the plan before event/state.
    [2, 0, 0, 2, 1], // 7: CallerCancelled
    [0, 3, 0, 3, 2], // 8: Failed: existing caller publishes the error event.
];

#[inline(always)]
fn actions(reason: i32, retries: i32) -> Option<[i32; 5]> {
    let idx = usize::try_from(reason.checked_sub(1)?).ok()?;
    if idx >= BASE_PLANS.len() {
        return None;
    }
    if reason != 8 {
        if retries != 0 {
            return None;
        }
        return Some(BASE_PLANS[idx]);
    }
    if retries > 0 {
        Some([0, 4, 0, 3, 3])
    } else {
        Some(BASE_PLANS[7])
    }
}

/// Produce a fixed eight-int plan: magic, reason, retries, then the five ordered action slots.
///
/// # Safety
/// `output` must contain output_len aligned writable i32 elements, retained for this synchronous
/// call. Exactly eight elements are required; no output pointer or platform owner is retained.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_loop_policy_plan(
    reason: i32,
    retries: i32,
    output: *mut i32,
    output_len: usize,
) -> i32 {
    if output.is_null() || output_len != PLAN_INTS {
        return STATUS_REQUEST_ERROR;
    }
    let Some(actions) = actions(reason, retries) else {
        // SAFETY: output is aligned and writable for PLAN_INTS elements by the ABI contract.
        unsafe { slice::from_raw_parts_mut(output, PLAN_INTS).fill(0) };
        return STATUS_REQUEST_ERROR;
    };
    let plan = [
        MAGIC, reason, retries, actions[0], actions[1], actions[2], actions[3], actions[4],
    ];
    // SAFETY: output stays writable until this synchronous call returns.
    unsafe { slice::from_raw_parts_mut(output, PLAN_INTS).copy_from_slice(&plan) };
    STATUS_OK
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn loop_policy_plan_matches_all_reasons_and_rejects_invalid_inputs() {
        for reason in 1..=7 {
            let mut out = [-1i32; 8];
            let status = unsafe { sx_loop_policy_plan(reason, 0, out.as_mut_ptr(), out.len()) };
            assert_eq!(status, STATUS_OK);
            assert_eq!(&out[0..3], &[MAGIC, reason, 0]);
            assert_eq!(&out[3..8], &BASE_PLANS[(reason - 1) as usize]);

            let err = unsafe { sx_loop_policy_plan(reason, 1, out.as_mut_ptr(), out.len()) };
            assert_eq!(err, STATUS_REQUEST_ERROR);
            assert_eq!(out, [0; 8]);
        }

        for retries in [-1, 0, 1, 5] {
            let mut out = [-1i32; 8];
            let status = unsafe { sx_loop_policy_plan(8, retries, out.as_mut_ptr(), out.len()) };
            assert_eq!(status, STATUS_OK);
            let expected = if retries > 0 {
                [0, 4, 0, 3, 3]
            } else {
                [0, 3, 0, 3, 2]
            };
            assert_eq!(
                out,
                [
                    MAGIC,
                    8,
                    retries,
                    expected[0],
                    expected[1],
                    expected[2],
                    expected[3],
                    expected[4]
                ]
            );
        }

        for bad_reason in [i32::MIN, 0, 9] {
            let mut out = [-1i32; 8];
            let status = unsafe { sx_loop_policy_plan(bad_reason, 0, out.as_mut_ptr(), out.len()) };
            assert_eq!(status, STATUS_REQUEST_ERROR);
            assert_eq!(out, [0; 8]);
        }

        let mut short = [-1i32; 4];
        assert_eq!(
            unsafe { sx_loop_policy_plan(1, 0, short.as_mut_ptr(), short.len()) },
            STATUS_REQUEST_ERROR
        );
        assert_eq!(
            unsafe { sx_loop_policy_plan(1, 0, std::ptr::null_mut(), 8) },
            STATUS_REQUEST_ERROR
        );
    }
}
