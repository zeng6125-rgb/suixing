package com.suixing.agent.ui.chat.markdown

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp

/**
 * Row-level layouts retain the normal measurement cache for unchanged rows. Decorative
 * Spacer/Divider nodes and weight measurement passes are replaced by shared column geometry.
 * Text nodes stay mounted for selection and character anchors; there is no inner scroll owner.
 */
@Composable
internal fun MeasuredTable(
    rows: List<List<String>>,
    headerColor: Color,
    dividerColor: Color,
    modifier: Modifier = Modifier,
    cursorRow: Int = -1,
    growingRow: Int = -1,
    rowContent: @Composable (Int, List<String>, Boolean, Boolean) -> Unit,
) {
    val columns = remember { TableColumnCache() }
    Column(modifier) {
        for (index in 0 until rows.size) {
            val cells = rows[index]
            key(index) {
                MeasuredTableRow(
                    row = index,
                    cells = cells,
                    cache = columns,
                    headerColor = headerColor,
                    dividerColor = dividerColor,
                    isCursor = index == cursorRow,
                    isGrowing = index == growingRow,
                    rowContent = rowContent,
                )
            }
        }
    }
}

@Composable
private fun MeasuredTableRow(
    row: Int,
    cells: List<String>,
    cache: TableColumnCache,
    headerColor: Color,
    dividerColor: Color,
    isCursor: Boolean,
    isGrowing: Boolean,
    rowContent: @Composable (Int, List<String>, Boolean, Boolean) -> Unit,
) {
    // Geometry changes only with this node's size/column count. Size changes invalidate its
    // drawing, and count changes recompose the draw modifier. No snapshot write in placement.
    val drawing = remember { TableRowDrawing() }
    val cellCount = cells.size
    val rowModifier = remember(row, headerColor, dividerColor, cellCount, drawing) {
        TableRowBaseModifier.drawWithCache {
            // Match HorizontalDivider's floating-point stroke at fractional densities;
            // the space reserved by layout is still the same rounded 1dp height.
            val stroke = TableDividerWidth.toPx()
            val halfStroke = stroke * 0.5f
            val topDividerStart = Offset(0f, halfStroke)
            val topDividerEnd = Offset(size.width, halfStroke)
            val rtl = layoutDirection == LayoutDirection.Rtl
            onDrawBehind {
                val columns = drawing.columns ?: return@onDrawBehind
                if (row == 0) drawRect(headerColor)
                val inset = drawing.inset
                if (inset > 0) {
                    drawLine(dividerColor, topDividerStart, topDividerEnd, strokeWidth = stroke)
                }
                val insetF = inset.toFloat()
                val dividerHeight = size.height - insetF
                val width = drawing.width
                val dividers = columns.dividers
                val dividerWidths = columns.dividerWidths
                for (column in 0 until dividers.size) {
                    drawRect(
                        color = dividerColor,
                        topLeft = Offset(columns.dividerX(column, width, rtl).toFloat(), insetF),
                        size = Size(dividerWidths[column].toFloat(), dividerHeight),
                    )
                }
            }
        }
    }
    val measurePolicy = remember(row, cellCount, cache, drawing) {
        MeasurePolicy { measurables, constraints ->
            val divider = TableDividerWidth.roundToPx()
            val inset = if (row == 0) 0 else minOf(divider, constraints.maxHeight)
            val maximumHeight = if (constraints.maxHeight == Constraints.Infinity) Constraints.Infinity
                else (constraints.maxHeight - inset).coerceAtLeast(0)
            val naturalWidth = if (constraints.hasBoundedWidth) constraints.maxWidth else
                maxOf(constraints.minWidth, ((cellCount - 1L).coerceAtLeast(0) * divider)
                    .coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            val width = constraints.constrainWidth(naturalWidth)
            val columns = cache.get(width, cellCount, divider)
            check(measurables.size == cellCount)
            var height = 0
            val placeables = Array(measurables.size) { index ->
                val cellWidth = columns.widths[index]
                val cell = measurables[index].measure(
                    Constraints(minWidth = cellWidth, maxWidth = cellWidth, maxHeight = maximumHeight),
                )
                height = maxOf(height, cell.height)
                cell
            }
            drawing.width = width
            drawing.inset = inset
            drawing.columns = columns
            layout(width, constraints.constrainHeight(height + inset)) {
                for (index in 0 until placeables.size) {
                    placeables[index].placeRelative(columns.starts[index], inset)
                }
            }
        }
    }
    Layout(
        modifier = rowModifier,
        content = { rowContent(row, cells, isCursor, isGrowing) },
        measurePolicy = measurePolicy,
    )
}

private val TableDividerWidth = 1.dp
private val TableRowBaseModifier = Modifier.fillMaxWidth()

private class TableRowDrawing {
    var width: Int = 0
    var inset: Int = 0
    var columns: TableColumns? = null
}
