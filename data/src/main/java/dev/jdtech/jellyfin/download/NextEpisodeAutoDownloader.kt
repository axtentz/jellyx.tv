package dev.jdtech.jellyfin.download

import java.util.UUID

interface NextEpisodeAutoDownloader {
    suspend fun onEpisodePlaybackProgress(
        episodeId: UUID,
        seriesId: UUID,
        seasonId: UUID,
        currentSeasonNumber: Int,
        currentEpisodeNumber: Int,
        positionMs: Long,
        durationMs: Long,
    )
}
