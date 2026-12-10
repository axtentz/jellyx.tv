package dev.jdtech.jellyfin.player.local.domain

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalMediaSubtitleInspectorTest {
    @get:Rule val tempFolder = TemporaryFolder()

    @Test
    fun `hasMatroskaAssSsaCodecId detects S_TEXT ASS in EBML file`() {
        val file = tempFolder.newFile("episode_ass.jellyx")
        val header = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())
        val payload = "TrackEntry...S_TEXT/ASS...Subtitle".toByteArray(Charsets.US_ASCII)
        file.writeBytes(header + payload)

        assertTrue(LocalMediaSubtitleInspector.hasMatroskaAssSsaCodecId(file))
    }

    @Test
    fun `hasMatroskaAssSsaCodecId detects S_TEXT SSA case-insensitively in EBML file`() {
        val file = tempFolder.newFile("episode_ssa.jellyx")
        val header = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())
        val payload = "TrackEntry...s_text/ssa...Subtitle".toByteArray(Charsets.US_ASCII)
        file.writeBytes(header + payload)

        assertTrue(LocalMediaSubtitleInspector.hasMatroskaAssSsaCodecId(file))
    }

    @Test
    fun `hasMatroskaAssSsaCodecId returns false for SRT-only MKV and non-EBML files`() {
        val srtMkv = tempFolder.newFile("episode_srt.jellyx")
        val header = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())
        srtMkv.writeBytes(header + "TrackEntry...S_TEXT/UTF8...Subtitle".toByteArray(Charsets.US_ASCII))
        assertFalse(LocalMediaSubtitleInspector.hasMatroskaAssSsaCodecId(srtMkv))

        val mp4 = tempFolder.newFile("episode.mp4")
        mp4.writeBytes("ftypisom...S_TEXT/ASS".toByteArray(Charsets.US_ASCII))
        assertFalse(LocalMediaSubtitleInspector.hasMatroskaAssSsaCodecId(mp4))
    }
}

