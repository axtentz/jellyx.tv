package dev.jdtech.jellyfin.models

class PlaybackBlockedException(
    val errorCode: String,
    val userMessage: String,
) : Exception(userMessage)
