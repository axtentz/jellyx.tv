package dev.jdtech.jellyfin.utils

import androidx.media3.common.C
import androidx.media3.ui.AspectRatioFrameLayout

internal object PlayerGestureMath {
    fun resolveResizeMode(isMpvPlayer: Boolean, isZoomEnabled: Boolean): Int {
        return if (isMpvPlayer) {
            AspectRatioFrameLayout.RESIZE_MODE_FILL
        } else if (isZoomEnabled) {
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        } else {
            AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
    }

    fun computeStepSeekPosition(
        currentPositionMs: Long,
        deltaMs: Long,
        durationMs: Long,
        isSeekable: Boolean,
    ): Long? {
        if (!isSeekable) return null
        if (currentPositionMs == C.TIME_UNSET || currentPositionMs < 0L) return null
        val target = (currentPositionMs + deltaMs).coerceAtLeast(0L)
        return if (durationMs != C.TIME_UNSET && durationMs > 0L) {
            target.coerceAtMost(durationMs)
        } else {
            target
        }
    }

    fun computeSwipeSeekPosition(
        startPositionMs: Long,
        deltaX: Float,
        durationMs: Long,
        isSeekable: Boolean,
    ): Long? {
        if (!isSeekable) return null
        if (startPositionMs == C.TIME_UNSET || startPositionMs < 0L) return null
        if (durationMs == C.TIME_UNSET || durationMs <= 0L) return null
        val differenceMs = (deltaX * 90f).toLong()
        return (startPositionMs + differenceMs).coerceIn(0L, durationMs)
    }
}

