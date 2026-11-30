package com.suixing.agent.ui.chat

import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test

/** Exercises the production measure path with different font boxes; this is not device font QA. */
class ComposerFieldLayoutTest {
    private val scope = object : MeasureScope {
        override val density = 1f
        override val fontScale = 1f
        override val layoutDirection = LayoutDirection.Ltr
    }

    @Test fun latinToChineseAndBackKeepOneLineFieldHeight() {
        val constraints = Constraints(minHeight = 90, maxWidth = 500)
        val heights = listOf(78, 98, 78).map { naturalHeight ->
            with(scope) { measureComposerField(child(naturalHeight), constraints, 78f) { 1 }.height }
        }
        assertEquals(listOf(90, 90, 90), heights)
    }

    @Test fun wrappedLinesReserveTheEntireMeasuredViewport() {
        val constraints = Constraints(maxWidth = 500)
        for (natural in listOf(156, 164)) {
            val result = with(scope) { measureComposerField(child(natural), constraints, 78f) { 2 } }
            assertEquals(natural, result.height)
            assertEquals(500, result.width)
        }
    }

    @Test fun textLayoutLineCountIsConsumedInTheSameMeasurementPass() {
        var lines = 1
        val measurable = child(164) { lines = 2 }
        val result = with(scope) { measureComposerField(measurable, Constraints(maxWidth = 500), 78f) { lines } }
        assertEquals(164, result.height)
    }

    @Test fun additionalLinesKeepTheTextFieldsBoundedViewport() {
        val result = with(scope) {
            measureComposerField(child(520), Constraints(maxWidth = 500, maxHeight = 550), 101.4f) { 8 }
        }
        assertEquals(520, result.height)
    }

    @Test fun changingFallbackAscentMovesTheParagraphButKeepsTheEnglishBaselineFixed() {
        val visibleBaselines = mutableListOf<Int>()
        val positions = mutableListOf<Int>()
        for ((height, baseline) in listOf(78 to 54, 98 to 67, 78 to 54)) {
            val measurable = placedChild(height, baseline) { top ->
                positions += top
                visibleBaselines += top + baseline
            }
            val result = with(scope) {
                measureComposerField(measurable, Constraints(maxWidth = 500), 78f, 54f) { 1 }
            }
            result.placeChildren()
        }
        assertEquals(listOf(54, 54, 54), visibleBaselines)
        assertEquals(listOf(0, -13, 0), positions)
    }

    @Test fun multilinePlacementKeepsTheTextAndCaretAtTheMeasuredOrigin() {
        val positions = mutableListOf<Int>()
        val result = with(scope) {
            measureComposerField(placedChild(164, 67) { positions += it }, Constraints(maxWidth = 500), 78f, 54f) { 2 }
        }
        result.placeChildren()
        assertEquals(listOf(0), positions)
    }

    @Test fun keyboardAnimationMovesTheSizedEditorWithoutReadingTheLiveInsetDuringMeasure() {
        val positions = mutableListOf<Int>()
        var inset = 0
        var insetReads = 0
        val result = with(scope) {
            measureComposerImeViewport(
                placedChild(700, 54) { positions += it },
                Constraints(maxWidth = 500, maxHeight = 600),
                navigationPx = 28,
                reservedImePx = 270,
            ) {
                insetReads++
                inset
            }
        }
        assertEquals(330, result.height)
        assertEquals(0, insetReads)
        for (frame in listOf(0, 12, 28, 128, 270, 128, 12, 0)) {
            inset = frame
            result.placeChildren()
        }
        assertEquals(listOf(-28, -28, -28, -128, -270, -128, -28, -28), positions)
        assertEquals(8, insetReads)
    }

    @Test fun compactWindowReservesBothActionRowsBeforeMeasuringLongDraft() {
        val positions = mutableListOf<Pair<String, Int>>()
        val field = placedChild(182, 54) { positions += "field" to it }
        val secondary = placedChild(48, 0) { positions += "secondary" to it }
        val primary = placedChild(56, 0) { positions += "primary" to it }
        val result = with(ComposerStackMeasurePolicy) {
            with(scope) {
                measure(listOf(field, secondary, primary), Constraints(maxWidth = 500, maxHeight = 164))
            }
        }
        result.placeChildren()
        assertEquals(164, result.height)
        assertEquals(listOf("field" to 0, "secondary" to 60, "primary" to 108), positions)
    }

    @Test fun roomyWindowKeepsTheFullViewportAndActionsDirectlyBelowIt() {
        val positions = mutableListOf<Int>()
        val field = placedChild(220, 54) { positions += it }
        val primary = placedChild(56, 0) { positions += it }
        val result = with(ComposerStackMeasurePolicy) {
            with(scope) {
                measure(listOf(field, primary), Constraints(maxWidth = 500, maxHeight = 600))
            }
        }
        result.placeChildren()
        assertEquals(276, result.height)
        assertEquals(listOf(0, 220), positions)
    }

    @Test fun optionalPanelsCannotPushTheEditorOffTheBottom() {
        val positions = mutableListOf<Int>()
        val goal = placedChild(36, 0) { positions += it }
        val queue = placedChild(80, 0) { positions += it }
        val pill = placedChild(126, 0) { positions += it }
        val result = with(ComposerStackMeasurePolicy) {
            with(scope) {
                measure(listOf(goal, queue, pill), Constraints(maxWidth = 500, maxHeight = 164))
            }
        }
        result.placeChildren()
        assertEquals(164, result.height)
        assertEquals(listOf(0, 0, 38), positions)
    }

    @Test fun transcriptImeTranslationMatchesSettledEndWithoutMidAnimationShiftJumps() {
        val navBarPx = 80
        val viewportHeightPx = 2200

        // 1. Tall chat at bottom: tracks live IME pixel-for-pixel via translationY while layoutIme stays 0.
        for (imePx in listOf(0, 80, 240, 560, 900)) {
            val maxShift = transcriptImeExtraPadPx(navBarPx, liveImePx = imePx, layoutImePx = 0)
            val expectedShift = -((imePx - navBarPx).coerceAtLeast(0))
            assertEquals(
                if (expectedShift == 0) 0f else expectedShift.toFloat(),
                transcriptImeTranslationPx(
                    viewportHeightPx = viewportHeightPx,
                    contentBottomPx = viewportHeightPx,
                    maxShiftPx = maxShift,
                    stickToBottom = true,
                    canScrollForward = false,
                    hasVisibleItems = true,
                ),
            )
        }

        // 2. Settled state (layoutIme == liveIme) resets GPU translation to 0 and disables clip.
        assertEquals(0, transcriptImeExtraPadPx(navBarPx, liveImePx = 900, layoutImePx = 900))
        assertEquals(
            0f,
            transcriptImeTranslationPx(
                viewportHeightPx = 1380,
                contentBottomPx = 1380,
                maxShiftPx = 0,
                stickToBottom = true,
                canScrollForward = false,
                hasVisibleItems = true,
            ),
        )
        assertEquals(null, transcriptImeClipBottomPx(1380f, navBarPx, liveImePx = 900, layoutImePx = 900))
        assertEquals(1300f, transcriptImeClipBottomPx(2200f, navBarPx, liveImePx = 900, layoutImePx = 0))

        // 3. Short chat completely above lifted keyboard does not slide upward.
        assertEquals(
            0f,
            transcriptImeTranslationPx(
                viewportHeightPx = viewportHeightPx,
                contentBottomPx = 600,
                maxShiftPx = transcriptImeExtraPadPx(navBarPx, liveImePx = 900, layoutImePx = 0),
                stickToBottom = true,
                canScrollForward = false,
                hasVisibleItems = true,
            ),
        )

        // 4. Medium chat only lifts by the overlap above the lifted keyboard.
        assertEquals(
            -220f,
            transcriptImeTranslationPx(
                viewportHeightPx = viewportHeightPx,
                contentBottomPx = 1600,
                maxShiftPx = transcriptImeExtraPadPx(navBarPx, liveImePx = 900, layoutImePx = 0),
                stickToBottom = true,
                canScrollForward = false,
                hasVisibleItems = true,
            ),
        )

        // 5. Paused history reader stays put while keyboard animates at bottom.
        assertEquals(
            0f,
            transcriptImeTranslationPx(
                viewportHeightPx = viewportHeightPx,
                contentBottomPx = viewportHeightPx,
                maxShiftPx = transcriptImeExtraPadPx(navBarPx, liveImePx = 900, layoutImePx = 0),
                stickToBottom = false,
                canScrollForward = true,
                hasVisibleItems = true,
            ),
        )
    }

    private fun placedChild(height: Int, baseline: Int, place: (Int) -> Unit): Measurable = object : Measurable {
        override val parentData: Any? = null
        override fun measure(constraints: Constraints): Placeable = object : Placeable() {
            init { measuredSize = IntSize(constraints.constrainWidth(500), constraints.constrainHeight(height)) }
            override fun get(alignmentLine: AlignmentLine): Int =
                if (alignmentLine == FirstBaseline) baseline else AlignmentLine.Unspecified
            override fun placeAt(position: IntOffset, zIndex: Float, layerBlock: (GraphicsLayerScope.() -> Unit)?) {
                place(position.y)
            }
        }
        override fun minIntrinsicWidth(height: Int) = 0
        override fun maxIntrinsicWidth(height: Int) = 500
        override fun minIntrinsicHeight(width: Int) = height
        override fun maxIntrinsicHeight(width: Int) = height
    }

    private fun child(naturalHeight: Int, measured: () -> Unit = {}): Measurable =
        object : Measurable {
            override val parentData: Any? = null
            override fun measure(constraints: Constraints): Placeable {
                measured()
                return mockk<Placeable>(relaxed = true).also {
                    every { it.width } returns constraints.maxWidth
                    every { it.height } returns naturalHeight
                }
            }
            override fun minIntrinsicWidth(height: Int) = 0
            override fun maxIntrinsicWidth(height: Int) = 0
            override fun minIntrinsicHeight(width: Int) = naturalHeight
            override fun maxIntrinsicHeight(width: Int) = naturalHeight
        }
}
