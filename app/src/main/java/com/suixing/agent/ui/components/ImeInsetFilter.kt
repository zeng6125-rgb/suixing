package com.suixing.agent.ui.components

/** Follows the platform animation toward its declared target without quantized pixel steps. */
internal class ImeInsetFilter {
    private var target = 0
    private var start = 0
    private var current = 0

    @JvmOverloads
    fun update(rawPx: Int, targetPx: Int, frozen: Boolean, animating: Boolean = true): Int {
        if (frozen) return current
        val coercedRaw = rawPx.coerceAtLeast(0)
        if (!animating) {
            start = coercedRaw
            target = coercedRaw
            current = coercedRaw
            return current
        }
        val nextTarget = targetPx.coerceAtLeast(0)
        if (nextTarget != target) {
            start = current
            target = nextTarget
        }
        val bounded = coercedRaw.coerceIn(minOf(start, target), maxOf(start, target))
        current = if (target >= start) maxOf(current, bounded) else minOf(current, bounded)
        return current
    }
}

private const val IME_FIELD_MASK = 0xFFFFL
private const val IME_RESERVE_SHIFT = 16
private const val IME_LAYOUT_SHIFT = 32
private const val IME_ANIMATING_BIT = 1L shl 48

internal fun packImeFrame(
    heldPx: Int,
    reservePx: Int,
    layoutPx: Int,
    animating: Boolean,
): Long {
    val held = heldPx.coerceIn(0, 0xFFFF).toLong()
    val reserve = reservePx.coerceIn(0, 0xFFFF).toLong()
    val layout = layoutPx.coerceIn(0, 0xFFFF).toLong()
    val anim = if (animating) IME_ANIMATING_BIT else 0L
    return held or (reserve shl IME_RESERVE_SHIFT) or (layout shl IME_LAYOUT_SHIFT) or anim
}

internal fun imeFrameHeldPx(packed: Long): Int = (packed and IME_FIELD_MASK).toInt()

internal fun imeFrameReservePx(packed: Long): Int = ((packed ushr IME_RESERVE_SHIFT) and IME_FIELD_MASK).toInt()

internal fun imeFrameLayoutPx(packed: Long): Int = ((packed ushr IME_LAYOUT_SHIFT) and IME_FIELD_MASK).toInt()

internal fun imeFrameAnimating(packed: Long): Boolean = (packed and IME_ANIMATING_BIT) != 0L

/**
 * Computes an atomic per-frame IME snapshot (held live height, composer layout reserve,
 * transcript settled layout inset, and animating flag) without per-frame heap allocation.
 *
 * Unlike checking `raw == target` per consumer, this stays in flight through spring
 * overshoot until the platform reports `source == target`, and also stays in flight when a
 * cancelled animation's `onEnd` equates `source == target` while the replacement animation is
 * still driving `raw` toward `target`.
 */
internal class ImeTransitionCoordinator {
    private val filter = ImeInsetFilter()
    private var inFlight = false
    private var inFlightReservePx = 0
    private var lastRawPx = 0
    private var lastSourcePx = 0
    private var lastTargetPx = 0
    private var lastFrozen = false
    private var hasResult = false
    private var lastResult = 0L

    fun update(rawPx: Int, sourcePx: Int, targetPx: Int, frozen: Boolean): Long {
        val raw = rawPx.coerceAtLeast(0)
        val source = sourcePx.coerceAtLeast(0)
        val target = targetPx.coerceAtLeast(0)
        if (hasResult && raw == lastRawPx && source == lastSourcePx && target == lastTargetPx && frozen == lastFrozen) {
            return lastResult
        }
        lastRawPx = raw
        lastSourcePx = source
        lastTargetPx = target
        lastFrozen = frozen

        if (frozen) {
            val held = filter.update(rawPx = raw, targetPx = target, frozen = true, animating = source != target)
            val reserve = if (inFlight) maxOf(inFlightReservePx, held) else held
            val layout = if (inFlight) 0 else held
            return packImeFrame(held, reserve, layout, inFlight).also {
                lastResult = it
                hasResult = true
            }
        }

        val animating = when {
            source != target -> true
            // Reversed/cancelled close still sliding down after the old animation's onEnd equated source == target.
            target == 0 && raw > 0 -> true
            // Reversed/cancelled close->open still sliding up after onEnd equated source == target.
            inFlight && target > 0 && raw in 1 until target -> true
            else -> false
        }

        val held = filter.update(rawPx = raw, targetPx = target, frozen = false, animating = animating)
        val reserve: Int
        val layout: Int
        if (animating) {
            inFlight = true
            inFlightReservePx = maxOf(inFlightReservePx, source, target, held)
            reserve = inFlightReservePx
            layout = 0
        } else {
            inFlight = false
            inFlightReservePx = 0
            reserve = held
            layout = held
        }
        return packImeFrame(held, reserve, layout, animating).also {
            lastResult = it
            hasResult = true
        }
    }
}
