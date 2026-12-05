package com.suixing.agent.ui

import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.ui.unit.IntOffset

/** Routes and the persistent home share a velocity-preserving spring and depth. */
internal object PageMotion {
    const val DEPTH_FRACTION = 1f / 14f

    private val FloatEnterSpec: SpringSpec<Float> = spring(
        dampingRatio = 1f,
        stiffness = 460f,
        visibilityThreshold = 0.0005f,
    )

    private val FloatExitSpec: SpringSpec<Float> = spring(
        dampingRatio = 1f,
        stiffness = 540f,
        visibilityThreshold = 0.0005f,
    )

    private val IntOffsetEnterSpec: SpringSpec<IntOffset> = spring(
        dampingRatio = 1f,
        stiffness = 460f,
    )

    private val IntOffsetExitSpec: SpringSpec<IntOffset> = spring(
        dampingRatio = 1f,
        stiffness = 540f,
    )

    fun <T> spec(entering: Boolean) = spring<T>(
        dampingRatio = 1f,
        stiffness = if (entering) 460f else 540f,
    )

    fun floatSpec(entering: Boolean): SpringSpec<Float> =
        if (entering) FloatEnterSpec else FloatExitSpec

    fun intOffsetSpec(entering: Boolean): SpringSpec<IntOffset> =
        if (entering) IntOffsetEnterSpec else IntOffsetExitSpec
}
