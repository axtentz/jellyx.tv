package dev.jdtech.jellyfin

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.navigation3.runtime.NavKey
import dagger.hilt.android.AndroidEntryPoint
import dev.jdtech.jellyfin.core.presentation.components.AppUpdateDialog
import dev.jdtech.jellyfin.core.presentation.components.ConcurrentScreenAlertDialog
import dev.jdtech.jellyfin.core.presentation.components.JellyxLoadingLogo
import dev.jdtech.jellyfin.core.presentation.components.JellyxStartupSplash
import dev.jdtech.jellyfin.presentation.theme.JellyxTheme
import dev.jdtech.jellyfin.setup.domain.SetupRepository
import dev.jdtech.jellyfin.update.AppUpdateManager
import dev.jdtech.jellyfin.utils.TvIncomingCommand
import dev.jdtech.jellyfin.utils.TvVoiceIntentParser
import dev.jdtech.jellyfin.viewmodels.MainViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jellyfin.sdk.model.api.BaseItemKind
import timber.log.Timber

val LocalSessionRevokedActive = compositionLocalOf { false }

data class ExternalSearchRequest(
    val query: String,
    val autoPlayFirst: Boolean,
    val nonce: Long,
)

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject lateinit var setupRepository: SetupRepository
    @Inject lateinit var appUpdateManager: AppUpdateManager

    private val viewModel: MainViewModel by viewModels()
    private val isSeedReady = mutableStateOf(false)
    private val pendingDeepLinkRoute = mutableStateOf<NavKey?>(null)
    private val pendingVoiceSearch = mutableStateOf<ExternalSearchRequest?>(null)
    private val pendingReturnHomeNonce = mutableLongStateOf(0L)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            handleIncomingIntent(intent)
        }

        lifecycleScope.launch {
            val seeded = setupRepository.seedDefaultServer()
            if (seeded) {
                withTimeoutOrNull(2_000) {
                    viewModel.state.first { !it.isLoading && it.hasServers && it.hasCurrentServer }
                }
            }
            isSeedReady.value = true
        }

        setContent {
            val state by viewModel.state.collectAsStateWithLifecycle()
            val availableUpdate by appUpdateManager.availableUpdate.collectAsStateWithLifecycle()
            val updateProgress by appUpdateManager.downloadProgress.collectAsStateWithLifecycle()
            val updateError by appUpdateManager.updateError.collectAsStateWithLifecycle()
            var showStartupSplash by rememberSaveable {
                mutableStateOf(
                    pendingVoiceSearch.value == null && pendingDeepLinkRoute.value == null
                )
            }

            LaunchedEffect(pendingVoiceSearch.value, pendingDeepLinkRoute.value) {
                if (pendingVoiceSearch.value != null || pendingDeepLinkRoute.value != null) {
                    showStartupSplash = false
                }
            }

            val darkThemeOverride =
                when (state.theme) {
                    "light" -> false
                    "dark" -> true
                    else -> null
                }

            JellyxTheme(darkTheme = darkThemeOverride, accentColor = state.accentColor) {
                Box(modifier = Modifier.fillMaxSize()) {
                    if (!state.isLoading && isSeedReady.value) {
                        CompositionLocalProvider(
                            LocalSessionRevokedActive provides (state.sessionRevokedMessage != null)
                        ) {
                            NavigationRoot(
                                hasServers = state.hasServers,
                                hasCurrentServer = state.hasCurrentServer,
                                hasCurrentUser = state.hasCurrentUser,
                                pendingDeepLinkRoute = pendingDeepLinkRoute.value,
                                onDeepLinkConsumed = { pendingDeepLinkRoute.value = null },
                                pendingVoiceSearchState = pendingVoiceSearch,
                                onVoiceSearchConsumed = { pendingVoiceSearch.value = null },
                                pendingReturnHomeNonceState = pendingReturnHomeNonce,
                                onReturnHomeConsumed = { pendingReturnHomeNonce.longValue = 0L },
                            )
                        }
                    }
                    if (!showStartupSplash && (state.isLoading || !isSeedReady.value)) {
                        JellyxLoadingLogo(modifier = Modifier.align(Alignment.Center))
                    }
                    if (showStartupSplash) {
                        JellyxStartupSplash(onFinished = { showStartupSplash = false })
                    }
                    state.sessionRevokedMessage?.let { revokedMsg ->
                        ConcurrentScreenAlertDialog(
                            header = "Sesión restringida",
                            message = revokedMsg,
                            isBlocking = true,
                            confirmLabel = "Ir al inicio de sesión",
                            onDismiss = { viewModel.acknowledgeSessionRevoked() },
                        )
                    }
                    availableUpdate?.let { update ->
                        if (state.sessionRevokedMessage == null) {
                            AppUpdateDialog(
                                updateInfo = update,
                                downloadProgress = updateProgress,
                                errorMessage = updateError,
                                onUpdateClick = {
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        appUpdateManager.downloadAndInstall(update)
                                    }
                                },
                                onDismiss = { appUpdateManager.dismissUpdate(update) },
                            )
                        }
                    }
                    if (state.sessionRevokedMessage == null) {
                        state.globalAlert?.let { alert ->
                            ConcurrentScreenAlertDialog(
                                header = alert.header,
                                message = alert.text,
                                isBlocking = alert.isConcurrentStreamBlock,
                                timeoutMs = alert.timeoutMs,
                                onDismiss = { viewModel.dismissGlobalAlert() },
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { appUpdateManager.checkForUpdates(force = false) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        if (keyCode == android.view.KeyEvent.KEYCODE_SEARCH) {
            pendingVoiceSearch.value =
                ExternalSearchRequest(query = "", autoPlayFirst = false, nonce = System.nanoTime())
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (
            intent?.action == Intent.ACTION_MAIN &&
                intent.hasCategory(Intent.CATEGORY_HOME)
        ) {
            Timber.i("MainActivity: HOME category intent received")
            pendingReturnHomeNonce.longValue = System.nanoTime()
            return
        }
        val cmd = TvVoiceIntentParser.parseIntent(intent)
        Timber.i(
            "MainActivity: incoming intent action=%s data=%s parsed=%s",
            intent?.action,
            intent?.dataString,
            cmd,
        )
        when (cmd) {
            is TvIncomingCommand.OpenItem -> {
                val parsedUuid = runCatching { java.util.UUID.fromString(cmd.itemId) }.getOrNull()
                if (parsedUuid != null) {
                    val normalizedId = parsedUuid.toString()
                    pendingDeepLinkRoute.value =
                        if (cmd.startPlayback) {
                            val itemKind =
                                when (cmd.kind) {
                                    "show" -> BaseItemKind.SERIES.serialName
                                    "episode" -> BaseItemKind.EPISODE.serialName
                                    else -> BaseItemKind.MOVIE.serialName
                                }
                            PlayerRoute(itemId = normalizedId, itemKind = itemKind)
                        } else {
                            when (cmd.kind) {
                                "movie" -> MovieRoute(normalizedId)
                                "show" -> ShowRoute(normalizedId)
                                else -> null
                            }
                        }
                }
            }
            is TvIncomingCommand.VoiceSearch -> {
                pendingVoiceSearch.value =
                    ExternalSearchRequest(
                        query = cmd.query,
                        autoPlayFirst = cmd.autoPlayFirst,
                        nonce = System.nanoTime(),
                    )
            }
            TvIncomingCommand.OpenSearchScreen -> {
                pendingVoiceSearch.value =
                    ExternalSearchRequest(
                        query = "",
                        autoPlayFirst = false,
                        nonce = System.nanoTime(),
                    )
            }
            null -> Unit
        }
    }
}
