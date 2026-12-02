package dev.jdtech.jellyfin

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import timber.log.Timber

class BootCompletedReceiver : BroadcastReceiver() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface BootCompletedEntryPoint {
        fun appPreferences(): AppPreferences
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_LOCKED_BOOT_COMPLETED) {
            return
        }
        val appContext = context.applicationContext ?: return
        val shouldLaunch =
            runCatching {
                    val prefs =
                        EntryPointAccessors.fromApplication(
                            appContext,
                            BootCompletedEntryPoint::class.java,
                        ).appPreferences()
                    prefs.getValue(prefs.tvLaunchOnBoot)
                }
                .getOrDefault(false)

        if (!shouldLaunch) return

        runCatching {
                val launchIntent =
                    Intent(appContext, MainActivity::class.java).apply {
                        addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                        )
                    }
                appContext.startActivity(launchIntent)
            }
            .onFailure { Timber.w(it, "Failed to auto-launch JellyxTV on boot") }
    }
}

