package com.suixing.agent.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import com.suixing.agent.R
import com.suixing.agent.ui.components.INLINE_ICON_GLYPH
import com.suixing.agent.ui.components.InlineIconAction
import com.suixing.agent.ui.components.suixingIcon

@Composable
internal fun ActionBar(
    branch: Branch?,
    onBranch: (String, String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (branch != null && branch.runs.size > 1) {
            val atStart = branch.index <= 0
            val atEnd = branch.index >= branch.runs.lastIndex
            val onPrev = remember(branch, onBranch) {
                { if (!atStart) onBranch(branch.turnId, branch.runs[branch.index - 1]) }
            }
            val onNext = remember(branch, onBranch) {
                { if (!atEnd) onBranch(branch.turnId, branch.runs[branch.index + 1]) }
            }
            InlineIconAction(
                icon = suixingIcon(R.drawable.ic_chevron_left),
                label = "上一个回答",
                onClick = onPrev,
                enabled = !atStart,
                // Tighten left chevron box width to glyph width so spacing on both sides of the index readout matches.
                boxWidth = INLINE_ICON_GLYPH,
            )
            Text(
                text = "${branch.index + 1}/${branch.runs.size}",
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
            )
            InlineIconAction(
                icon = suixingIcon(R.drawable.ic_chevron_right),
                label = "下一个回答",
                onClick = onNext,
                enabled = !atEnd,
            )
        }
    }
}
