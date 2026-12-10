package dev.jdtech.jellyfin.presentation.settings

import android.app.Activity
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Border
import androidx.tv.material3.Button
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import dev.jdtech.jellyfin.BuildConfig
import dev.jdtech.jellyfin.TvLauncherHelper
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.logging.JellyxDiagnosticLogger
import dev.jdtech.jellyfin.telemetry.DebugTelemetry
import dev.jdtech.jellyfin.telemetry.ManualReportResult
import kotlinx.coroutines.launch
import dev.jdtech.jellyfin.presentation.settings.components.SettingsGroupCard
import dev.jdtech.jellyfin.presentation.theme.JellyxTheme
import dev.jdtech.jellyfin.presentation.theme.spacings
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
    navigateToSubSettings: (indexes: List<Int>) -> Unit,
    navigateToServers: () -> Unit,
    navigateToUsers: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
    updateViewModel: UpdateCheckViewModel = hiltViewModel(),
) {
    val context = LocalContext.current

    val state by viewModel.state.collectAsStateWithLifecycle()
    val isCheckingUpdate by updateViewModel.isChecking.collectAsStateWithLifecycle()
    val updateStatusMessage by updateViewModel.statusMessage.collectAsStateWithLifecycle()

    LaunchedEffect(true) { viewModel.loadPreferences(emptyList(), DeviceType.TV) }

    ObserveAsEvents(viewModel.events) { event ->
        when (event) {
            is SettingsEvent.NavigateToSettings -> navigateToSubSettings(event.indexes)
            is SettingsEvent.NavigateToSettingsFileEdit -> {}
            is SettingsEvent.NavigateToUsers -> navigateToUsers()
            is SettingsEvent.NavigateToServers -> navigateToServers()
            is SettingsEvent.NavigateToAbout -> Unit
            is SettingsEvent.UpdateTheme -> Unit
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
                } catch (e: Exception) {
                    Timber.e(e)
                }
            }
        }
    }

    var launchOnBootEnabled by remember { mutableStateOf(viewModel.isTvLaunchOnBootEnabled()) }

    SettingsScreenLayout(
        state = state,
        onAction = { action ->
            when (action) {
                is SettingsAction.OnUpdate -> {
                    viewModel.onAction(action)
                    viewModel.loadPreferences(emptyList(), DeviceType.TV)
                }
                else -> Unit
            }
        },
        isCheckingUpdate = isCheckingUpdate,
        updateStatusMessage = updateStatusMessage,
        currentVersionName = updateViewModel.currentVersionName,
        updateRepo = updateViewModel.updateRepo,
        onCheckForUpdates = { updateViewModel.checkNow() },
        launchOnBootEnabled = launchOnBootEnabled,
        onToggleLaunchOnBoot = { enabled ->
            viewModel.setTvLaunchOnBootEnabled(enabled)
            launchOnBootEnabled = enabled
        },
    )
}

@Composable
private fun SettingsScreenLayout(
    state: SettingsState,
    onAction: (SettingsAction) -> Unit,
    isCheckingUpdate: Boolean = false,
    updateStatusMessage: String? = null,
    currentVersionName: String = "",
    updateRepo: String = "",
    onCheckForUpdates: () -> Unit = {},
    launchOnBootEnabled: Boolean = false,
    onToggleLaunchOnBoot: (Boolean) -> Unit = {},
) {
    val focusRequester = remember { FocusRequester() }
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var isHomeAliasEnabled by remember { mutableStateOf(TvLauncherHelper.isHomeAliasEnabled(context)) }
    var isDefaultHomeLauncher by remember {
        mutableStateOf(TvLauncherHelper.isDefaultHomeLauncher(context))
    }
    var showLauncherLockedDialog by remember { mutableStateOf(false) }
    var showDiagnosticDialog by remember { mutableStateOf(false) }
    var diagnosticTail by remember { mutableStateOf("") }

    fun refreshLauncherStatus() {
        isHomeAliasEnabled = TvLauncherHelper.isHomeAliasEnabled(context)
        isDefaultHomeLauncher = TvLauncherHelper.isDefaultHomeLauncher(context)
    }

    val homeRoleLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            refreshLauncherStatus()
            if (isHomeAliasEnabled && !isDefaultHomeLauncher) {
                showLauncherLockedDialog = true
            }
        }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshLauncherStatus()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val actionCardShape = ClickableSurfaceDefaults.shape(shape = RoundedCornerShape(10.dp))
    val actionCardColors =
        ClickableSurfaceDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            focusedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            focusedContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        )
    val actionCardBorder =
        ClickableSurfaceDefaults.border(
            focusedBorder =
                Border(
                    BorderStroke(3.dp, MaterialTheme.colorScheme.primary),
                    shape = RoundedCornerShape(10.dp),
                )
        )

    LazyVerticalGrid(
        columns = GridCells.Fixed(3),
        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.default),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.default),
        contentPadding =
            PaddingValues(
                horizontal = MaterialTheme.spacings.default * 2,
                vertical = MaterialTheme.spacings.large,
            ),
        modifier = Modifier.fillMaxSize().focusRequester(focusRequester),
    ) {
        item(span = { GridItemSpan(this.maxLineSpan) }) {
            Text(
                text = stringResource(id = SettingsR.string.title_settings),
                style = MaterialTheme.typography.displayMedium,
            )
        }
        items(state.preferenceGroups) { group ->
            SettingsGroupCard(group = group, onAction = onAction)
        }
        item(span = { GridItemSpan(this.maxLineSpan) }) {
            Surface(
                onClick = {
                    if (isDefaultHomeLauncher) {
                        TvLauncherHelper.setHomeAliasEnabled(context, false)
                        refreshLauncherStatus()
                    } else {
                        TvLauncherHelper.setHomeAliasEnabled(context, true)
                        refreshLauncherStatus()
                        val roleIntent = TvLauncherHelper.buildRequestHomeRoleIntent(context)
                        if (roleIntent != null) {
                            runCatching { homeRoleLauncher.launch(roleIntent) }
                                .onFailure { showLauncherLockedDialog = true }
                        } else {
                            showLauncherLockedDialog = true
                        }
                    }
                },
                shape = actionCardShape,
                colors = actionCardColors,
                border = actionCardBorder,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(16.dp),
                ) {
                    Icon(
                        painter = painterResource(id = CoreR.drawable.ic_home),
                        contentDescription = null,
                    )
                    Spacer(modifier = Modifier.width(16.dp))
                    Column {
                        Text(
                            text = "TV Home Launcher (Pantalla de inicio)",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text =
                                when {
                                    isDefaultHomeLauncher ->
                                        "Activo como Home predeterminado • Toca para desactivar y volver al sistema"
                                    isHomeAliasEnabled ->
                                        "Habilitado, pero el sistema mantiene el launcher original • Toca para reintentar o ver opciones"
                                    else ->
                                        "Desactivado • Toca para definir Jellyx.tv como pantalla de inicio"
                                },
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
        item(span = { GridItemSpan(this.maxLineSpan) }) {
            Surface(
                onClick = { onToggleLaunchOnBoot(!launchOnBootEnabled) },
                shape = actionCardShape,
                colors = actionCardColors,
                border = actionCardBorder,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(16.dp),
                ) {
                    Icon(
                        painter = painterResource(id = CoreR.drawable.ic_play),
                        contentDescription = null,
                    )
                    Spacer(modifier = Modifier.width(16.dp))
                    Column {
                        Text(
                            text = "Auto-iniciar Jellyx.tv al encender el TV",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text =
                                if (launchOnBootEnabled) {
                                    "Activado • Abre Jellyx.tv automáticamente al iniciar el dispositivo"
                                } else {
                                    "Desactivado • Útil en Fire TV / Google TV con launcher bloqueado"
                                },
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
        item(span = { GridItemSpan(this.maxLineSpan) }) {
            Surface(
                onClick = onCheckForUpdates,
                enabled = !isCheckingUpdate,
                shape = actionCardShape,
                colors = actionCardColors,
                border = actionCardBorder,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(16.dp),
                ) {
                    Icon(
                        painter = painterResource(id = CoreR.drawable.ic_rotate_ccw),
                        contentDescription = null,
                    )
                    Spacer(modifier = Modifier.width(16.dp))
                    Column {
                        Text(
                            text = "Buscar actualizaciones",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text =
                                updateStatusMessage
                                    ?: "Versión actual: v$currentVersionName • Toca para buscar en GitHub ($updateRepo)",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
        if (BuildConfig.DEBUG) {
            item(span = { GridItemSpan(this.maxLineSpan) }) {
                Column(
                    modifier =
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                            .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = "Diagnóstico interno (DEBUG)",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = "Herramientas locales de log para depurar sin ADB",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Surface(
                            onClick = {
                                JellyxDiagnosticLogger.exportToDownloads(context, "tv")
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
                            shape = actionCardShape,
                            colors = actionCardColors,
                            border = actionCardBorder,
                            modifier = Modifier.weight(1f),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(16.dp),
                            ) {
                                Text(
                                    text = "Guardar log en Descargas",
                                    style = MaterialTheme.typography.titleSmall,
                                )
                            }
                        }
                        Surface(
                            onClick = {
                                diagnosticTail =
                                    JellyxDiagnosticLogger.readTail(context)
                                        .ifBlank { "(Sin registros todavía)" }
                                showDiagnosticDialog = true
                            },
                            shape = actionCardShape,
                            colors = actionCardColors,
                            border = actionCardBorder,
                            modifier = Modifier.weight(1f),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(16.dp),
                            ) {
                                Text(
                                    text = "Ver log en pantalla",
                                    style = MaterialTheme.typography.titleSmall,
                                )
                            }
                        }
                        var isSendingTelemetry by remember { mutableStateOf(false) }
                        val telemetryScope = rememberCoroutineScope()
                        Surface(
                            onClick = {
                                if (isSendingTelemetry) return@Surface
                                isSendingTelemetry = true
                                telemetryScope.launch {
                                    val result = DebugTelemetry.sendManualReport("Manual report from Settings (TV)")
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
                            shape = actionCardShape,
                            colors = actionCardColors,
                            border = actionCardBorder,
                            modifier = Modifier.weight(1f),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(16.dp),
                            ) {
                                Text(
                                    text =
                                        if (isSendingTelemetry) "Enviando..."
                                        else "Enviar reporte debug",
                                    style = MaterialTheme.typography.titleSmall,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
    LaunchedEffect(true) { focusRequester.requestFocus() }

    if (showLauncherLockedDialog) {
        Dialog(onDismissRequest = { showLauncherLockedDialog = false }) {
            Column(
                modifier =
                    Modifier.width(560.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Launcher del sistema bloqueado",
                    style = MaterialTheme.typography.titleLarge,
                )
                Text(
                    text =
                        "Fire TV y Google TV bloquean el cambio de pantalla de inicio desde apps externas. Puedes activar \"Auto-iniciar al encender el TV\" o asignarlo por ADB:\n" +
                            "adb shell cmd role add-role-holder android.app.role.HOME ${context.packageName}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (!launchOnBootEnabled) {
                        Button(
                            onClick = {
                                onToggleLaunchOnBoot(true)
                                showLauncherLockedDialog = false
                            }
                        ) {
                            Text(text = "Activar auto-inicio")
                        }
                    }
                    if (isHomeAliasEnabled) {
                        Button(
                            onClick = {
                                TvLauncherHelper.setHomeAliasEnabled(context, false)
                                refreshLauncherStatus()
                                showLauncherLockedDialog = false
                            }
                        ) {
                            Text(text = "Desactivar alias")
                        }
                    }
                    Button(onClick = { showLauncherLockedDialog = false }) {
                        Text(text = "Cerrar")
                    }
                }
            }
        }
    }

    if (BuildConfig.DEBUG && showDiagnosticDialog) {
        val logScrollState = rememberScrollState()
        val closeButtonFocusRequester = remember { FocusRequester() }
        LaunchedEffect(diagnosticTail) {
            logScrollState.scrollTo(logScrollState.maxValue)
            runCatching { closeButtonFocusRequester.requestFocus() }
        }
        Dialog(onDismissRequest = { showDiagnosticDialog = false }) {
            Column(
                modifier =
                    Modifier.width(760.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xFF0E131D))
                        .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(16.dp))
                        .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Diagnóstico interno (DEBUG)",
                    style = MaterialTheme.typography.titleLarge,
                    color = Color.White,
                )
                Box(
                    modifier =
                        Modifier.fillMaxWidth()
                            .height(340.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF070A10))
                            .border(
                                1.dp,
                                Color.White.copy(alpha = 0.12f),
                                RoundedCornerShape(10.dp),
                            )
                            .padding(12.dp)
                            .verticalScroll(logScrollState)
                ) {
                    Text(
                        text = diagnosticTail,
                        color = Color(0xFFE2E8F0),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = {
                            JellyxDiagnosticLogger.clearLogs(context)
                            diagnosticTail = "(Logs limpiados)"
                            Toast.makeText(context, "Logs limpiados", Toast.LENGTH_SHORT).show()
                        }
                    ) {
                        Text(text = "Limpiar log")
                    }
                    Button(
                        onClick = { showDiagnosticDialog = false },
                        modifier = Modifier.focusRequester(closeButtonFocusRequester),
                    ) {
                        Text(text = "Cerrar")
                    }
                }
            }
        }
    }
}

@Preview(device = "id:tv_1080p")
@Composable
private fun SettingsScreenLayoutPreview() {
    JellyxTheme {
        SettingsScreenLayout(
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
                                                SettingsR.string.settings_category_appearance,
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
