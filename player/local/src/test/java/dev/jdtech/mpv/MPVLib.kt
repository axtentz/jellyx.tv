package dev.jdtech.mpv

import android.content.Context
import android.view.Surface

/**
 * JVM unit-test shadow for [dev.jdtech.mpv.MPVLib].
 *
 * The upstream AAR's static initializer calls `System.loadLibrary("mpv")` and
 * `System.loadLibrary("player")`, which cannot load on a host Linux JVM. This stub is compiled
 * strictly into `testDebugUnitTest` (never packaged into APKs or library AARs) so tests like
 * `MPVPlayerReleaseSafetyTest` can mock `MPVLib` without hitting `UnsatisfiedLinkError`.
 */
class MPVLib private constructor(@Suppress("UNUSED_PARAMETER") private var nativeInstance: Long) {
    fun init() {}
    fun destroy() {}
    fun attachSurface(@Suppress("UNUSED_PARAMETER") surface: Surface) {}
    fun detachSurface() {}
    fun command(@Suppress("UNUSED_PARAMETER") cmd: Array<String>) {}
    fun setOptionString(
        @Suppress("UNUSED_PARAMETER") name: String,
        @Suppress("UNUSED_PARAMETER") value: String,
    ): Int = 0
    fun getPropertyInt(@Suppress("UNUSED_PARAMETER") property: String): Int? = null
    fun setPropertyInt(
        @Suppress("UNUSED_PARAMETER") property: String,
        @Suppress("UNUSED_PARAMETER") value: Int,
    ) {}
    fun getPropertyDouble(@Suppress("UNUSED_PARAMETER") property: String): Double? = null
    fun setPropertyDouble(
        @Suppress("UNUSED_PARAMETER") property: String,
        @Suppress("UNUSED_PARAMETER") value: Double,
    ) {}
    fun getPropertyBoolean(@Suppress("UNUSED_PARAMETER") property: String): Boolean? = null
    fun setPropertyBoolean(
        @Suppress("UNUSED_PARAMETER") property: String,
        @Suppress("UNUSED_PARAMETER") value: Boolean,
    ) {}
    fun getPropertyString(@Suppress("UNUSED_PARAMETER") property: String): String? = null
    fun setPropertyString(
        @Suppress("UNUSED_PARAMETER") property: String,
        @Suppress("UNUSED_PARAMETER") value: String,
    ) {}
    fun observeProperty(
        @Suppress("UNUSED_PARAMETER") property: String,
        @Suppress("UNUSED_PARAMETER") format: Int,
    ) {}
    fun addObserver(@Suppress("UNUSED_PARAMETER") observer: EventObserver) {}
    fun removeObserver(@Suppress("UNUSED_PARAMETER") observer: EventObserver) {}
    fun eventProperty(@Suppress("UNUSED_PARAMETER") property: String, @Suppress("UNUSED_PARAMETER") value: Long) {}
    fun eventProperty(@Suppress("UNUSED_PARAMETER") property: String, @Suppress("UNUSED_PARAMETER") value: Double) {}
    fun eventProperty(@Suppress("UNUSED_PARAMETER") property: String, @Suppress("UNUSED_PARAMETER") value: Boolean) {}
    fun eventProperty(@Suppress("UNUSED_PARAMETER") property: String, @Suppress("UNUSED_PARAMETER") value: String) {}
    fun eventProperty(@Suppress("UNUSED_PARAMETER") property: String) {}
    fun event(@Suppress("UNUSED_PARAMETER") eventId: Int) {}
    fun addLogObserver(@Suppress("UNUSED_PARAMETER") observer: LogObserver) {}
    fun removeLogObserver(@Suppress("UNUSED_PARAMETER") observer: LogObserver) {}
    fun logMessage(
        @Suppress("UNUSED_PARAMETER") prefix: String,
        @Suppress("UNUSED_PARAMETER") level: Int,
        @Suppress("UNUSED_PARAMETER") text: String,
    ) {}

    interface EventObserver {
        fun eventProperty(property: String)
        fun eventProperty(property: String, value: Long)
        fun eventProperty(property: String, value: Double)
        fun eventProperty(property: String, value: Boolean)
        fun eventProperty(property: String, value: String)
        fun event(eventId: Int)
    }

    interface LogObserver {
        fun logMessage(prefix: String, level: Int, text: String)
    }

    object MpvEvent {
        const val MPV_EVENT_NONE = 0
        const val MPV_EVENT_SHUTDOWN = 1
        const val MPV_EVENT_LOG_MESSAGE = 2
        const val MPV_EVENT_GET_PROPERTY_REPLY = 3
        const val MPV_EVENT_SET_PROPERTY_REPLY = 4
        const val MPV_EVENT_COMMAND_REPLY = 5
        const val MPV_EVENT_START_FILE = 6
        const val MPV_EVENT_END_FILE = 7
        const val MPV_EVENT_FILE_LOADED = 8
        const val MPV_EVENT_IDLE = 11
        const val MPV_EVENT_TICK = 14
        const val MPV_EVENT_CLIENT_MESSAGE = 16
        const val MPV_EVENT_VIDEO_RECONFIG = 17
        const val MPV_EVENT_AUDIO_RECONFIG = 18
        const val MPV_EVENT_SEEK = 20
        const val MPV_EVENT_PLAYBACK_RESTART = 21
        const val MPV_EVENT_PROPERTY_CHANGE = 22
        const val MPV_EVENT_QUEUE_OVERFLOW = 24
        const val MPV_EVENT_HOOK = 25
    }

    object MpvFormat {
        const val MPV_FORMAT_NONE = 0
        const val MPV_FORMAT_STRING = 1
        const val MPV_FORMAT_OSD_STRING = 2
        const val MPV_FORMAT_FLAG = 3
        const val MPV_FORMAT_INT64 = 4
        const val MPV_FORMAT_DOUBLE = 5
        const val MPV_FORMAT_NODE = 6
        const val MPV_FORMAT_NODE_ARRAY = 7
        const val MPV_FORMAT_NODE_MAP = 8
        const val MPV_FORMAT_BYTE_ARRAY = 9
    }

    companion object {
        @JvmStatic
        fun create(@Suppress("UNUSED_PARAMETER") context: Context): MPVLib? = null
    }
}
