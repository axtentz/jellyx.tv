package dev.jdtech.jellyfin.player.local.mpv

import android.net.Uri

internal object MpvOptionsResolver {
    const val LOW_END_RAM_THRESHOLD_MB = 3500L

    fun resolveIsLowEndProfile(isLowRamDevice: Boolean, totalRamMb: Long): Boolean =
        isLowRamDevice || (totalRamMb in 1L..LOW_END_RAM_THRESHOLD_MB)

    fun resolveEffectiveVideoOutput(videoOutput: String, isLowEndProfile: Boolean): String =
        if (isLowEndProfile && videoOutput == "gpu-next") "gpu" else videoOutput

    fun resolveEffectiveAudioOutput(
        audioOutput: String,
        isLowRamDevice: Boolean,
        totalRamMb: Long,
        sdkInt: Int,
        apiQ: Int = 29,
    ): String {
        if ("," in audioOutput) return audioOutput
        val useAudioTrackFallback =
            isLowRamDevice || (totalRamMb in 1L..LOW_END_RAM_THRESHOLD_MB) || sdkInt <= apiQ
        return when (audioOutput) {
            "aaudio" ->
                if (useAudioTrackFallback) {
                    "audiotrack,opensles,aaudio"
                } else {
                    "aaudio,audiotrack,opensles"
                }
            "audiotrack" -> "audiotrack,opensles,aaudio"
            "opensles" -> "opensles,audiotrack,aaudio"
            else -> audioOutput
        }
    }

    fun resolveEffectiveHwDec(hwDec: String): String =
        when (hwDec) {
            "mediacodec" -> "mediacodec,mediacodec-copy"
            "auto" -> "mediacodec,mediacodec-copy,auto-copy"
            else -> hwDec
        }

    fun resolveLavfStreamOptions(isLiveTvMode: Boolean): String =
        if (isLiveTvMode) {
            "reconnect=1,reconnect_streamed=1,reconnect_delay_max=5"
        } else {
            "reconnect=1,reconnect_delay_max=5"
        }

    fun isLocalMediaPath(uriStr: String): Boolean {
        if (uriStr.startsWith("/") || uriStr.startsWith("file://", ignoreCase = true)) {
            return true
        }
        return runCatching { Uri.parse(uriStr).scheme.equals("file", ignoreCase = true) }
            .getOrDefault(false)
    }

    fun resolveMpvLoadPath(uriStr: String): String {
        if (uriStr.startsWith("file://", ignoreCase = true)) {
            val parsedPath = runCatching { Uri.parse(uriStr).path }.getOrNull()
            if (!parsedPath.isNullOrBlank()) return parsedPath
            return uriStr.removePrefix("file://")
        }
        return uriStr
    }
}

