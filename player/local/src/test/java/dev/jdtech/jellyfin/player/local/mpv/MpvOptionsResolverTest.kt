package dev.jdtech.jellyfin.player.local.mpv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MpvOptionsResolverTest {

    @Test
    fun `mediacodec expands to zero-copy with copy-back fallback`() {
        assertEquals(
            "mediacodec,mediacodec-copy",
            MpvOptionsResolver.resolveEffectiveHwDec("mediacodec"),
        )
        assertEquals(
            "mediacodec,mediacodec-copy,auto-copy",
            MpvOptionsResolver.resolveEffectiveHwDec("auto"),
        )
        assertEquals("no", MpvOptionsResolver.resolveEffectiveHwDec("no"))
    }

    @Test
    fun `low-end profile covers Fire TV low-RAM devices and preserves mid-high devices`() {
        assertTrue(MpvOptionsResolver.resolveIsLowEndProfile(isLowRamDevice = true, totalRamMb = 4096L))
        assertTrue(MpvOptionsResolver.resolveIsLowEndProfile(isLowRamDevice = false, totalRamMb = 2048L))
        assertTrue(MpvOptionsResolver.resolveIsLowEndProfile(isLowRamDevice = false, totalRamMb = 3072L))
        assertFalse(MpvOptionsResolver.resolveIsLowEndProfile(isLowRamDevice = false, totalRamMb = 4096L))
    }

    @Test
    fun `video output downgrades gpu-next to gpu on low-end profile`() {
        assertEquals(
            "gpu",
            MpvOptionsResolver.resolveEffectiveVideoOutput("gpu-next", isLowEndProfile = true),
        )
        assertEquals(
            "gpu-next",
            MpvOptionsResolver.resolveEffectiveVideoOutput("gpu-next", isLowEndProfile = false),
        )
    }

    @Test
    fun `stream-lavf-o omits reconnect_streamed on VOD to avoid seek reset to byte 0`() {
        assertFalse(MpvOptionsResolver.resolveLavfStreamOptions(isLiveTvMode = false).contains("reconnect_streamed"))
        assertTrue(MpvOptionsResolver.resolveLavfStreamOptions(isLiveTvMode = true).contains("reconnect_streamed=1"))
    }

    @Test
    fun `audio output resolves fallback chain for Fire TV Stick and Redmi 12`() {
        assertEquals(
            "audiotrack,opensles,aaudio",
            MpvOptionsResolver.resolveEffectiveAudioOutput(
                audioOutput = "aaudio",
                isLowRamDevice = true,
                totalRamMb = 1024L,
                sdkInt = 28,
            ),
        )
        assertEquals(
            "audiotrack,opensles,aaudio",
            MpvOptionsResolver.resolveEffectiveAudioOutput(
                audioOutput = "audiotrack",
                isLowRamDevice = true,
                totalRamMb = 1024L,
                sdkInt = 28,
            ),
        )
        assertEquals(
            "aaudio,audiotrack,opensles",
            MpvOptionsResolver.resolveEffectiveAudioOutput(
                audioOutput = "aaudio",
                isLowRamDevice = false,
                totalRamMb = 8192L,
                sdkInt = 35,
            ),
        )
        assertEquals(
            "opensles,audiotrack,aaudio",
            MpvOptionsResolver.resolveEffectiveAudioOutput(
                audioOutput = "opensles",
                isLowRamDevice = false,
                totalRamMb = 8192L,
                sdkInt = 35,
            ),
        )
        assertEquals(
            "audiotrack,opensles",
            MpvOptionsResolver.resolveEffectiveAudioOutput(
                audioOutput = "audiotrack,opensles",
                isLowRamDevice = true,
                totalRamMb = 1024L,
                sdkInt = 28,
            ),
        )
    }
}

