package dev.jdtech.jellyfin

import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel

abstract class BasePlayerActivity : AppCompatActivity() {

    abstract val viewModel: PlayerViewModel

    private var mediaSession: MediaSession? = null
    private var isActivityStarted: Boolean = false
    private var wasPip: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
    }

    override fun onStart() {
        super.onStart()
        isActivityStarted = true
        if (!viewModel.uiState.value.isPlaybackBlockedByLimit) {
            updateMediaSessionPlayer(viewModel.player)
        }
    }

    protected fun releaseMediaSession() {
        runCatching { mediaSession?.release() }
        mediaSession = null
    }

    protected fun updateMediaSessionPlayer(player: Player) {
        releaseMediaSession()
        if (isDestroyed || (!isActivityStarted && !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))) {
            return
        }
        mediaSession =
            runCatching {
                    MediaSession.Builder(this, player)
                        .setId("jellyx_mobile_${System.nanoTime()}")
                        .build()
                }
                .getOrNull()
    }

    override fun onResume() {
        super.onResume()

        if (wasPip) {
            wasPip = false
            if (viewModel.uiState.value.isPlaybackBlockedByLimit) {
                viewModel.player.playWhenReady = false
            }
        } else if (viewModel.uiState.value.isPlaybackBlockedByLimit) {
            viewModel.player.playWhenReady = false
        } else {
            viewModel.player.playWhenReady = viewModel.playWhenReady
        }
        hideSystemUI()
    }

    override fun onPause() {
        super.onPause()

        if (isInPictureInPictureMode) {
            wasPip = true
        } else {
            viewModel.playWhenReady = viewModel.player.playWhenReady
            viewModel.player.playWhenReady = false
            viewModel.updatePlaybackProgress()
        }
    }

    override fun onStop() {
        isActivityStarted = false
        super.onStop()

        if (!isChangingConfigurations && !isInPictureInPictureMode) {
            viewModel.player.playWhenReady = false
            viewModel.player.pause()
        }

        runCatching { mediaSession?.release() }
        mediaSession = null

        if (wasPip) {
            finish()
        }
    }

    protected fun hideSystemUI() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }

        window.attributes.layoutInDisplayCutoutMode =
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }

    protected fun configureInsets(playerControls: View) {
        playerControls.setOnApplyWindowInsetsListener { _, windowInsets ->
            val cutout = windowInsets.displayCutout
            playerControls.updatePadding(
                left = cutout?.safeInsetLeft ?: 0,
                top = cutout?.safeInsetTop ?: 0,
                right = cutout?.safeInsetRight ?: 0,
                bottom = cutout?.safeInsetBottom ?: 0,
            )
            return@setOnApplyWindowInsetsListener windowInsets
        }
    }
}
