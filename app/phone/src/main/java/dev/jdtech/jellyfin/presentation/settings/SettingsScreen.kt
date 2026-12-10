package dev.jdtech.jellyfin.presentation.settings

import android.app.Activity
import android.app.UiModeManager
import android.os.Build
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.recalculateWindowInsets
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.tooling.preview.PreviewScreenSizes
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.jdtech.jellyfin.BuildConfig
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.core.presentation.components.JellyxLoadingLogo
import dev.jdtech.jellyfin.logging.JellyxDiagnosticLogger
import dev.jdtech.jellyfin.telemetry.DebugTelemetry
import dev.jdtech.jellyfin.telemetry.ManualReportResult
import kotlinx.coroutines.launch
import dev.jdtech.jellyfin.presentation.settings.components.SettingsGroupCard
import dev.jdtech.jellyfin.presentation.theme.JellyxTheme
import dev.jdtech.jellyfin.presentation.theme.spacings
import dev.jdtech.jellyfin.presentation.utils.plus
import dev.jdtech.jellyfin.settings.R as SettingsR
import dev.jdtech.jellyfin.settings.presentation.enums.DeviceType
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceCategory
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceGroup
import dev.jdtech.jellyfin.settings.presentation.settings.SettingsAction
import dev.jdtech.jellyfin.settings.presentation.settings.SettingsEvent
import dev.jdtech.jellyfin.settings.presentation.settings.SettingsState
import dev.jdtech.jellyfin.settings.presentation.settings.SettingsViewModel
import dev.jdtech.jellyfin.update.UpdateCheckViewModel
import dev.jdtech.jellyfin.utils.ObserveAsEvents
import dev.jdtech.jellyfin.utils.restart
import timber.log.Timber

@Composable
fun SettingsScreen(
    indexes: List<Int> = emptyList(),
    navigateToSettings: (indexes: List<Int>) -> Unit,
    navigateToSettingsFileEdit: (filePath: String) -> Unit,
    navigateToServers: () -> Unit,
    navigateToUsers: () -> Unit,
    navigateToAbout: () -> Unit,
    navigateBack: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
    updateViewModel: UpdateCheckViewModel = hiltViewModel(),
) {
    val context = LocalContext.current

    val state by viewModel.state.collectAsStateWithLifecycle()
    val isCheckingUpdate by updateViewModel.isChecking.collectAsStateWithLifecycle()
    val updateStatusMessage by updateViewModel.statusMessage.collectAsStateWithLifecycle()

    LaunchedEffect(true) { viewModel.loadPreferences(indexes, DeviceType.PHONE) }

    ObserveAsEvents(viewModel.events) { event ->
        when (event) {
            is SettingsEvent.NavigateToSettings -> navigateToSettings(event.indexes)
            is SettingsEvent.NavigateToSettingsFileEdit ->
                navigateToSettingsFileEdit(event.filePath)
            is SettingsEvent.NavigateToUsers -> navigateToUsers()
            is SettingsEvent.NavigateToServers -> navigateToServers()
            is SettingsEvent.NavigateToAbout -> navigateToAbout()
            is SettingsEvent.UpdateTheme -> {
                val uiModeManager = context.getSystemService(UiModeManager::class.java)
                val nightMode =
                    when (event.theme) {
                        "system" ->
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                                UiModeManager.MODE_NIGHT_AUTO
                            else AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                        "light" ->
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                                UiModeManager.MODE_NIGHT_NO
                            else AppCompatDelegate.MODE_NIGHT_NO
                        "dark" ->
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                                UiModeManager.MODE_NIGHT_YES
                            else AppCompatDelegate.MODE_NIGHT_YES
                        else ->
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                                UiModeManager.MODE_NIGHT_AUTO
                            else AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                    }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    uiModeManager.setApplicationNightMode(nightMode)
                } else {
                    AppCompatDelegate.setDefaultNightMode(nightMode)
                }
            }
            is SettingsEvent.LaunchIntent -> {
                try {
                    context.startActivity(event.intent)
                } catch (e: Exception) {
                    Timber.e(e)
                }
            }
            is SettingsEvent.RestartActivity -> {
                try {
                    (context as Activity).restart()
                } catch (_: Exception) {}
            }
        }
    }

    SettingsScreenLayout(
        title = indexes.last(),
        state = state,
        onAction = { action ->
            when (action) {
                is SettingsAction.OnBackClick -> navigateBack()
                is SettingsAction.OnUpdate -> {
                    viewModel.onAction(action)
                    viewModel.loadPreferences(indexes, DeviceType.PHONE)
                }
            }
        },
        showUpdateCheckCard = indexes.size <= 1,
        isCheckingUpdate = isCheckingUpdate,
        updateStatusMessage = updateStatusMessage,
        currentVersionName = updateViewModel.currentVersionName,
        onCheckForUpdates = { updateViewModel.checkNow() },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreenLayout(
    @StringRes title: Int,
    state: SettingsState,
    onAction: (SettingsAction) -> Unit,
    showUpdateCheckCard: Boolean = false,
    isCheckingUpdate: Boolean = false,
    updateStatusMessage: String? = null,
    currentVersionName: String = "",
    onCheckForUpdates: () -> Unit = {},
) {
    val contentPadding = PaddingValues(all = MaterialTheme.spacings.default)
    val context = LocalContext.current
    var showDiagnosticDialog by remember { mutableStateOf(false) }
    var diagnosticTail by remember { mutableStateOf("") }

    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()

    Scaffold(
        modifier =
            Modifier.fillMaxSize()
                .recalculateWindowInsets()
                .nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(title)) },
                navigationIcon = {
                    IconButton(onClick = { onAction(SettingsAction.OnBackClick) }) {
                        Icon(
                            painter = painterResource(CoreR.drawable.ic_arrow_left),
                            contentDescription = null,
                        )
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = contentPadding + innerPadding,
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.medium),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            items(state.preferenceGroups) { group ->
                SettingsGroupCard(
                    group = group,
                    onAction = onAction,
                    modifier = Modifier.widthIn(max = 640.dp),
                )
            }
            if (showUpdateCheckCard) {
                item(key = "manual_update_check") {
                    Surface(
                        onClick = onCheckForUpdates,
                        modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth(),
                        enabled = !isCheckingUpdate,
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceContainer,
                    ) {
                        Row(
                            modifier = Modifier.padding(MaterialTheme.spacings.medium),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                painter = painterResource(CoreR.drawable.ic_rotate_ccw),
                                contentDescription = null,
                            )
                            Spacer(modifier = Modifier.width(MaterialTheme.spacings.default))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Buscar actualizaciones",
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                Spacer(modifier = Modifier.height(MaterialTheme.spacings.extraSmall))
                                Text(
                                    text =
                                        updateStatusMessage
                                            ?: "Versión v$currentVersionName • Toca para verificar en GitHub",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                            if (isCheckingUpdate) {
                                Spacer(modifier = Modifier.width(MaterialTheme.spacings.small))
                                JellyxLoadingLogo(size = 22.dp)
                            }
                        }
                    }
                }
            }
            if (BuildConfig.DEBUG && showUpdateCheckCard) {
                item(key = "internal_diagnostics_debug") {
                    Surface(
                        modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceContainer,
                    ) {
                        Column(
                            modifier = Modifier.padding(MaterialTheme.spacings.medium),
                            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.small),
                        ) {
                            Text(
                                text = "Diagnóstico interno (DEBUG)",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = "Exporta, comparte o inspecciona los registros locales",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            OutlinedButton(
                                onClick = {
                                    JellyxDiagnosticLogger.exportToDownloads(context, "mobile")
                                        .onSuccess { path ->
                                            Toast.makeText(
                                                    context,
                                                    "Log guardado en: $path",
                                                    Toast.LENGTH_LONG,
                                                )
                                                .show()
                                        }
                                        .onFailure { error ->
                                            Toast.makeText(
                                                    context,
                                                    "Error al guardar log: ${error.message ?: error.javaClass.simpleName}",
                                                    Toast.LENGTH_LONG,
                                                )
                                                .show()
                                        }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(text = "Guardar log en Descargas")
                            }
                            OutlinedButton(
                                onClick = {
                                    val shareIntent =
                                        JellyxDiagnosticLogger.createShareIntent(context)
                                    if (shareIntent != null) {
                                        runCatching { context.startActivity(shareIntent) }
                                            .onFailure {
                                                Toast.makeText(
                                                        context,
                                                        "No hay app disponible para compartir",
                                                        Toast.LENGTH_SHORT,
                                                    )
                                                    .show()
                                            }
                                    } else {
                                        Toast.makeText(
                                                context,
                                                "No hay registros para compartir",
                                                Toast.LENGTH_SHORT,
                                            )
                                            .show()
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(text = "Compartir log")
                            }
                            OutlinedButton(
                                onClick = {
                                    diagnosticTail =
                                        JellyxDiagnosticLogger.readTail(context)
                                            .ifBlank { "(Sin registros todavía)" }
                                    showDiagnosticDialog = true
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(text = "Ver últimas líneas")
                            }
                            var isSendingTelemetry by remember { mutableStateOf(false) }
                            val telemetryScope = rememberCoroutineScope()
                            OutlinedButton(
                                onClick = {
                                    if (isSendingTelemetry) return@OutlinedButton
                                    isSendingTelemetry = true
                                    telemetryScope.launch {
                                        val result = DebugTelemetry.sendManualReport("Manual report from Settings (Phone)")
                                        isSendingTelemetry = false
                                        val msg =
                                            when (result) {
                                                is ManualReportResult.Sent -> "Reporte debug enviado"
                                                is ManualReportResult.IgnoredByAllowlist -> "Servidor ignoró el reporte (allowlist)"
                                                is ManualReportResult.MissingCredentials -> "Faltan credenciales de telemetría"
                                                is ManualReportResult.CircuitBreakerOpen -> "Envío pausado (${result.remainingMinutes} min)"
                                                is ManualReportResult.Disabled -> "Telemetría deshabilitada"
                                                is ManualReportResult.Failed -> "Error al enviar: ${result.reason}"
                                            }
                                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                    }
                                },
                                enabled = !isSendingTelemetry,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text =
                                        if (isSendingTelemetry) "Enviando reporte..."
                                        else "Enviar reporte debug",
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (BuildConfig.DEBUG && showDiagnosticDialog) {
        AlertDialog(
            onDismissRequest = { showDiagnosticDialog = false },
            title = { Text(text = "Diagnóstico interno (DEBUG)") },
            text = {
                Box(
                    modifier =
                        Modifier.fillMaxWidth()
                            .heightIn(max = 360.dp)
                            .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        text = diagnosticTail,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showDiagnosticDialog = false }) { Text(text = "Cerrar") }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        JellyxDiagnosticLogger.clearLogs(context)
                        diagnosticTail = "(Logs limpiados)"
                        Toast.makeText(context, "Logs limpiados", Toast.LENGTH_SHORT).show()
                    }
                ) {
                    Text(text = "Limpiar")
                }
            },
        )
    }
}

@PreviewScreenSizes
@Composable
private fun SettingsScreenLayoutPreview() {
    JellyxTheme {
        SettingsScreenLayout(
            title = CoreR.string.title_settings,
            state =
                SettingsState(
                    preferenceGroups =
                        listOf(
                            PreferenceGroup(
                                nameStringResource = null,
                                preferences =
                                    listOf(
                                        PreferenceCategory(
                                            nameStringResource =
                                                SettingsR.string.settings_category_language,
                                            iconDrawableId = SettingsR.drawable.ic_languages,
                                        )
                                    ),
                            ),
                            PreferenceGroup(
                                nameStringResource = null,
                                preferences =
                                    listOf(
                                        PreferenceCategory(
                                            nameStringResource =
                                                SettingsR.string.settings_category_interface,
                                            iconDrawableId = SettingsR.drawable.ic_palette,
                                        )
                                    ),
                            ),
                        )
                ),
            onAction = {},
        )
    }
}
