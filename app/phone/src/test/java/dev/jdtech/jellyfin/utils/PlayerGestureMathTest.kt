package dev.jdtech.jellyfin.utils

import androidx.media3.common.C
import androidx.media3.ui.AspectRatioFrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlayerGestureMathTest {

    @Test
    fun `resolveResizeMode uses FILL for MPVPlayer regardless of zoom toggle`() {
        assertEquals(
            AspectRatioFrameLayout.RESIZE_MODE_FILL,
            PlayerGestureMath.resolveResizeMode(isMpvPlayer = true, isZoomEnabled = false),
        )
        assertEquals(
            AspectRatioFrameLayout.RESIZE_MODE_FILL,
            PlayerGestureMath.resolveResizeMode(isMpvPlayer = true, isZoomEnabled = true),
        )
    }

    @Test
    fun `resolveResizeMode uses ZOOM and FIT for ExoPlayer`() {
        assertEquals(
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
            PlayerGestureMath.resolveResizeMode(isMpvPlayer = false, isZoomEnabled = true),
        )
        assertEquals(
            AspectRatioFrameLayout.RESIZE_MODE_FIT,
            PlayerGestureMath.resolveResizeMode(isMpvPlayer = false, isZoomEnabled = false),
        )
    }

    @Test
    fun `computeStepSeekPosition rejects TIME_UNSET and non-seekable streams`() {
        assertNull(
            PlayerGestureMath.computeStepSeekPosition(
                currentPositionMs = C.TIME_UNSET,
                deltaMs = 15_000L,
                durationMs = 3_600_000L,
                isSeekable = true,
            )
        )
        assertNull(
            PlayerGestureMath.computeStepSeekPosition(
                currentPositionMs = 120_000L,
                deltaMs = 15_000L,
                durationMs = 3_600_000L,
                isSeekable = false,
            )
        )
        assertEquals(
            135_000L,
            PlayerGestureMath.computeStepSeekPosition(
                currentPositionMs = 120_000L,
                deltaMs = 15_000L,
                durationMs = 3_600_000L,
                isSeekable = true,
            ),
        )
        assertEquals(
            0L,
            PlayerGestureMath.computeStepSeekPosition(
                currentPositionMs = 5_000L,
                deltaMs = -15_000L,
                durationMs = 3_600_000L,
                isSeekable = true,
            ),
        )
    }

    @Test
    fun `computeSwipeSeekPosition never clamps to 0 when duration is unset or zero`() {
        assertNull(
            PlayerGestureMath.computeSwipeSeekPosition(
                startPositionMs = 300_000L,
                deltaX = 200f,
                durationMs = C.TIME_UNSET,
                isSeekable = true,
            )
        )
        assertNull(
            PlayerGestureMath.computeSwipeSeekPosition(
                startPositionMs = 300_000L,
                deltaX = 200f,
                durationMs = 0L,
                isSeekable = true,
            )
        )
        assertNull(
            PlayerGestureMath.computeSwipeSeekPosition(
                startPositionMs = C.TIME_UNSET,
                deltaX = 200f,
                durationMs = 3_600_000L,
                isSeekable = true,
            )
        )
        assertEquals(
            318_000L,
            PlayerGestureMath.computeSwipeSeekPosition(
                startPositionMs = 300_000L,
                deltaX = 200f,
                durationMs = 3_600_000L,
                isSeekable = true,
            ),
        )
    }
}

