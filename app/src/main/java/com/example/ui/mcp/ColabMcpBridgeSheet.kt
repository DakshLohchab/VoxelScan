package com.example.ui.mcp

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.MovieCreation
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.local.ScanEntity
import com.example.mcp.ColabBridgeConnectionState
import com.example.mcp.ColabMcpBridgeManager
import com.example.mcp.ColabNotebookGenerator
import com.example.mcp.ColabRenderJobState
import com.example.mcp.ColabRenderJobStatus
import com.example.mcp.ColabRenderPreset
import com.example.mcp.GoogleDriveOAuthManager
import com.example.mcp.McpRpcLogEntry
import com.example.mcp.McpTransportMode
import com.example.spatial.GpuMeshSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ColabMcpBridgeSheet(
    bridgeManager: ColabMcpBridgeManager,
    targetScan: ScanEntity?,
    targetMesh: GpuMeshSnapshot? = null,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val connection by bridgeManager.connectionState.collectAsStateWithLifecycle()
    val activeJob by bridgeManager.activeJob.collectAsStateWithLifecycle()
    val rpcLogs by bridgeManager.rpcLogs.collectAsStateWithLifecycle()

    var selectedPreset by remember(targetScan?.id) {
        mutableStateOf(
            if (targetScan != null) ColabRenderPreset.TURNTABLE_1080P60
            else ColabRenderPreset.NEURAL_3DGS_VIDEO
        )
    }
    var pickedVideoUri by remember { mutableStateOf<Uri?>(null) }
    var pickedVideoLabel by remember { mutableStateOf<String?>(null) }
    var showTunnelConfig by remember { mutableStateOf(false) }
    var showRpcInspector by remember { mutableStateOf(false) }
    var tunnelUrlDraft by remember(connection.tunnelUrl) { mutableStateOf(connection.tunnelUrl) }
    var bearerTokenDraft by remember { mutableStateOf("") }
    var localBanner by remember { mutableStateOf<String?>(null) }

    val driveConsentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val parsed = GoogleDriveOAuthManager.extractTokenFromConsentResult(context, result.data)
        if (parsed.isSuccess) {
            bridgeManager.onDriveAccessTokenGranted(parsed.getOrThrow())
        } else {
            bridgeManager.onDriveAuthorizationError(
                parsed.exceptionOrNull()?.localizedMessage ?: "Google Drive sign-in was cancelled."
            )
        }
    }

    val videoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            pickedVideoUri = uri
            pickedVideoLabel = queryDisplayName(context, uri) ?: "Selected room video (.mp4)"
            selectedPreset = ColabRenderPreset.NEURAL_3DGS_VIDEO
        }
    }

    val saveMp4Launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("video/mp4")
    ) { destUri ->
        val videoFile = activeJob?.renderedVideoFile
        if (destUri != null && videoFile != null && videoFile.exists()) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    try {
                        context.contentResolver.openOutputStream(destUri)?.use { out ->
                            videoFile.inputStream().use { input -> input.copyTo(out) }
                        }
                        true
                    } catch (_: Throwable) {
                        false
                    }
                }
                localBanner = if (ok) "Saved ${videoFile.name} to device" else "Could not save MP4"
            }
        }
    }

    LaunchedEffect(Unit) {
        if (bridgeManager.hasDriveToken()) {
            bridgeManager.refreshWorkerStatus()
        }
    }

    val requestDriveAuth: () -> Unit = {
        val activity = context.findActivity()
        if (activity == null) {
            bridgeManager.onDriveAuthorizationError("No active screen available for Google Drive consent.")
        } else {
            GoogleDriveOAuthManager.requestDriveAuthorization(
                activity = activity,
                onNeedConsent = { req -> driveConsentLauncher.launch(req) },
                onAccessTokenReady = { token -> bridgeManager.onDriveAccessTokenGranted(token) },
                onError = { msg -> bridgeManager.onDriveAuthorizationError(msg) }
            )
        }
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 10.dp)
                .testTag("colab_mcp_bridge_sheet"),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Header + GPU Worker Status Badge
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f))
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Memory,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .padding(9.dp)
                                .size(22.dp)
                        )
                    }
                    Column {
                        Text(
                            text = stringResource(R.string.colab_mcp_title),
                            style = MaterialTheme.typography.titleLarge
                        )
                        Text(
                            text = connection.googleEmail ?: "Google Account GPU Bridge",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                IconButton(
                    onClick = { bridgeManager.refreshWorkerStatus() },
                    modifier = Modifier.testTag("colab_refresh_gpu_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = "Refresh Colab GPU status",
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }

            // Live Colab GPU Telemetry Pill
            WorkerStatusBanner(connection = connection)

            val errorMsg = localBanner ?: connection.lastError
            if (!errorMsg.isNullOrBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = errorMsg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

            // Step 1: Google Drive OAuth & Colab GPU Notebook Provisioning
            DriveWorkspaceCard(
                connection = connection,
                onAuthorizeDrive = requestDriveAuth,
                onSyncNotebook = { bridgeManager.provisionWorkspaceAndRefreshStatus() },
                onOpenColab = { url ->
                    localBanner = null
                    openColabNotebookUrl(context, url) { err -> localBanner = err }
                },
                onShareNotebook = {
                    shareNotebookFile(context)
                },
                onCopyNotebook = {
                    copyNotebookCode(context)
                    localBanner = "Copied Colab GPU MCP notebook JSON to clipboard"
                }
            )

            // Step 2: Transport Selection (Zero-Tunnel Drive Relay vs Live HTTPS MCP Tunnel)
            TransportModeCard(
                connection = connection,
                showTunnelConfig = showTunnelConfig,
                onToggleTunnelConfig = { showTunnelConfig = !showTunnelConfig },
                tunnelUrlDraft = tunnelUrlDraft,
                onTunnelUrlChange = { tunnelUrlDraft = it },
                bearerTokenDraft = bearerTokenDraft,
                onBearerTokenChange = { bearerTokenDraft = it },
                onSelectTransport = bridgeManager::setPreferredTransport,
                onConnectHttps = {
                    localBanner = null
                    bridgeManager.connectHttpsTunnel(tunnelUrlDraft, bearerTokenDraft)
                }
            )

            // Step 3: Render Input Source & Colab GPU Pipeline Preset
            RenderSourceAndPresetCard(
                targetScan = targetScan,
                pickedVideoLabel = pickedVideoLabel,
                selectedPreset = selectedPreset,
                onSelectPreset = { selectedPreset = it },
                onPickVideo = {
                    videoPickerLauncher.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                    )
                },
                onClearPickedVideo = {
                    pickedVideoUri = null
                    pickedVideoLabel = null
                    if (targetScan != null && selectedPreset == ColabRenderPreset.NEURAL_3DGS_VIDEO) {
                        selectedPreset = ColabRenderPreset.TURNTABLE_1080P60
                    }
                }
            )

            // Primary Dispatch CTA
            val isJobRunning = activeJob?.status?.let {
                it != ColabRenderJobStatus.IDLE &&
                    it != ColabRenderJobStatus.COMPLETED &&
                    it != ColabRenderJobStatus.FAILED
            } == true

            val canDispatch = connection.driveAuthorized &&
                (targetScan != null || (targetMesh != null && !targetMesh.isEmpty) || pickedVideoUri != null) &&
                !isJobRunning

            Button(
                onClick = {
                    localBanner = null
                    bridgeManager.dispatchGpuVideoRender(
                        scan = targetScan,
                        gpuMesh = targetMesh,
                        pickedVideoUri = pickedVideoUri,
                        contentResolver = context.contentResolver,
                        preset = selectedPreset
                    )
                },
                enabled = canDispatch,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 50.dp)
                    .testTag("colab_dispatch_render_button")
            ) {
                Icon(Icons.Filled.MovieCreation, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (!connection.driveAuthorized) {
                        "Connect Google Drive to Render"
                    } else if (isJobRunning) {
                        "Rendering on Colab GPU…"
                    } else {
                        stringResource(R.string.dispatch_gpu_render)
                    },
                    style = MaterialTheme.typography.labelLarge
                )
            }

            // Active Job Progress & MP4 Result Actions
            activeJob?.let { job ->
                ActiveRenderJobCard(
                    job = job,
                    onCancel = bridgeManager::cancelActiveRender,
                    onPlayMp4 = { file -> playRenderedMp4(context, file) },
                    onSaveMp4 = { file -> saveMp4Launcher.launch(file.name) },
                    onShareMp4 = { file -> shareRenderedMp4(context, file) }
                )
            }

            // Collapsible MCP JSON-RPC 2.0 Log Inspector
            McpLogInspectorCard(
                expanded = showRpcInspector,
                logs = rpcLogs,
                onToggle = { showRpcInspector = !showRpcInspector }
            )

            Spacer(modifier = Modifier.height(6.dp))
        }
    }
}

@Composable
private fun WorkerStatusBanner(connection: ColabBridgeConnectionState) {
    val worker = connection.workerStatus
    val accent = if (worker.isOnline) {
        MaterialTheme.colorScheme.secondary
    } else {
        MaterialTheme.colorScheme.tertiary
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f)
            ) {
                Surface(
                    color = accent.copy(alpha = 0.16f),
                    shape = CircleShape
                ) {
                    Icon(
                        imageVector = if (worker.isOnline) Icons.Filled.CloudDone else Icons.Filled.CloudQueue,
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier
                            .padding(7.dp)
                            .size(16.dp)
                    )
                }
                Column {
                    Text(
                        text = if (worker.isOnline) "${worker.gpuName} · ONLINE" else "Colab GPU Standby",
                        style = MaterialTheme.typography.labelMedium,
                        color = accent
                    )
                    Text(
                        text = if (worker.isOnline && worker.vramTotalGb > 0f) {
                            String.format(
                                Locale.US,
                                "%.1f / %.1f GB VRAM · %s",
                                worker.vramFreeGb,
                                worker.vramTotalGb,
                                worker.statusMessage
                            )
                        } else {
                            worker.statusMessage
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (connection.isBusy) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            }
        }
    }
}

@Composable
private fun DriveWorkspaceCard(
    connection: ColabBridgeConnectionState,
    onAuthorizeDrive: () -> Unit,
    onSyncNotebook: () -> Unit,
    onOpenColab: (String) -> Unit,
    onShareNotebook: () -> Unit,
    onCopyNotebook: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "1. Google Drive & Colab Notebook",
                    style = MaterialTheme.typography.titleSmall
                )
                if (connection.driveAuthorized) {
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = "Google Drive connected",
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Text(
                text = "Syncs ${ColabNotebookGenerator.NOTEBOOK_FILENAME} into Drive/${ColabNotebookGenerator.WORKSPACE_FOLDER_NAME} so your Colab T4/L4/A100 runtime mounts assets and writes renders directly.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (!connection.driveAuthorized) {
                    Button(
                        onClick = onAuthorizeDrive,
                        enabled = !connection.isBusy,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("colab_connect_drive_button")
                    ) {
                        Text(
                            text = stringResource(R.string.connect_google_drive),
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                } else {
                    OutlinedButton(
                        onClick = onSyncNotebook,
                        enabled = !connection.isBusy,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("colab_sync_notebook_button")
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Sync Notebook", style = MaterialTheme.typography.labelMedium)
                    }
                    Button(
                        onClick = {
                            connection.colabLaunchUrl?.let(onOpenColab)
                        },
                        enabled = !connection.colabLaunchUrl.isNullOrBlank(),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("colab_open_notebook_button")
                    ) {
                        Icon(Icons.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Open Colab", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TextButton(
                    onClick = onShareNotebook,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Export .ipynb", style = MaterialTheme.typography.labelSmall)
                }
                TextButton(
                    onClick = onCopyNotebook,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Copy JSON", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
private fun TransportModeCard(
    connection: ColabBridgeConnectionState,
    showTunnelConfig: Boolean,
    onToggleTunnelConfig: () -> Unit,
    tunnelUrlDraft: String,
    onTunnelUrlChange: (String) -> Unit,
    bearerTokenDraft: String,
    onBearerTokenChange: (String) -> Unit,
    onSelectTransport: (McpTransportMode) -> Unit,
    onConnectHttps: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .clickable(onClick = onToggleTunnelConfig),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "2. MCP Transport (${connection.preferredTransport.label})",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = if (showTunnelConfig) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = "Toggle HTTPS MCP tunnel settings",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                McpTransportMode.entries.forEach { mode ->
                    FilterChip(
                        selected = connection.preferredTransport == mode,
                        onClick = {
                            onSelectTransport(mode)
                            if (mode == McpTransportMode.HTTPS_TUNNEL && !connection.tunnelEndpointValid) {
                                if (!showTunnelConfig) onToggleTunnelConfig()
                            }
                        },
                        label = {
                            Text(mode.label, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.primary
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                    )
                }
            }

            AnimatedVisibility(visible = showTunnelConfig) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Optional: paste the Cloudflare HTTPS MCP URL & Bearer token printed by Cell 3 in Colab for instant zero-lag RPC.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = tunnelUrlDraft,
                        onValueChange = onTunnelUrlChange,
                        singleLine = true,
                        label = { Text("HTTPS MCP Endpoint") },
                        placeholder = { Text("https://xxxx.trycloudflare.com/mcp") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("colab_tunnel_url_input")
                    )
                    OutlinedTextField(
                        value = bearerTokenDraft,
                        onValueChange = onBearerTokenChange,
                        singleLine = true,
                        label = { Text("MCP Bearer Token") },
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("colab_bearer_token_input")
                    )
                    OutlinedButton(
                        onClick = onConnectHttps,
                        enabled = tunnelUrlDraft.isNotBlank() && !connection.isBusy,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("colab_test_https_button")
                    ) {
                        Icon(Icons.Filled.Link, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Test & Connect MCP Tunnel", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

@Composable
private fun RenderSourceAndPresetCard(
    targetScan: ScanEntity?,
    pickedVideoLabel: String?,
    selectedPreset: ColabRenderPreset,
    onSelectPreset: (ColabRenderPreset) -> Unit,
    onPickVideo: () -> Unit,
    onClearPickedVideo: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "3. Render Source & GPU Preset",
                style = MaterialTheme.typography.titleSmall
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = pickedVideoLabel
                            ?: targetScan?.let { "3D Scan: ${it.title}" }
                            ?: "No 3D scan selected — pick a room video",
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp)
                    )
                }
                OutlinedButton(
                    onClick = onPickVideo,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("colab_pick_video_button")
                ) {
                    Icon(Icons.Filled.VideoFile, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.pick_room_video), style = MaterialTheme.typography.labelMedium)
                }
                if (pickedVideoLabel != null && targetScan != null) {
                    TextButton(
                        onClick = onClearPickedVideo,
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text("Use Scan", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ColabRenderPreset.entries.forEach { preset ->
                    val isSelected = selectedPreset == preset
                    Surface(
                        onClick = { onSelectPreset(preset) },
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
                        } else {
                            MaterialTheme.colorScheme.surface
                        },
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(
                            width = 1.dp,
                            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("colab_preset_${preset.presetId}")
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                            Text(
                                text = preset.displayName,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = preset.subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ActiveRenderJobCard(
    job: ColabRenderJobState,
    onCancel: () -> Unit,
    onPlayMp4: (File) -> Unit,
    onSaveMp4: (File) -> Unit,
    onShareMp4: (File) -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("colab_active_job_card")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "${job.preset.displayName} · ${job.gpuName ?: job.transportMode.label}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (job.status != ColabRenderJobStatus.COMPLETED && job.status != ColabRenderJobStatus.FAILED) {
                    TextButton(
                        onClick = onCancel,
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text("Cancel", color = MaterialTheme.colorScheme.error)
                    }
                }
            }

            LinearProgressIndicator(
                progress = { (job.progressPercent / 100f).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth()
            )

            Text(
                text = job.errorMessage ?: job.statusMessage,
                style = MaterialTheme.typography.bodySmall,
                color = if (job.errorMessage != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
            )

            val outFile = job.renderedVideoFile
            if (job.status == ColabRenderJobStatus.COMPLETED && outFile != null && outFile.exists()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { onPlayMp4(outFile) },
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("colab_play_mp4_button")
                    ) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Play", style = MaterialTheme.typography.labelMedium)
                    }
                    OutlinedButton(
                        onClick = { onSaveMp4(outFile) },
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("colab_save_mp4_button")
                    ) {
                        Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Save", style = MaterialTheme.typography.labelMedium)
                    }
                    OutlinedButton(
                        onClick = { onShareMp4(outFile) },
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("colab_share_mp4_button")
                    ) {
                        Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Share", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

@Composable
private fun McpLogInspectorCard(
    expanded: Boolean,
    logs: List<McpRpcLogEntry>,
    onToggle: () -> Unit
) {
    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .clickable(onClick = onToggle),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Terminal,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "MCP JSON-RPC 2.0 Log (${logs.size})",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = "Toggle MCP log",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier.padding(top = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (logs.isEmpty()) {
                        Text(
                            text = "No MCP calls dispatched yet.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        logs.take(10).forEach { entry ->
                            Text(
                                text = "[${fmt.format(Date(entry.timestampMs))}] ${entry.direction} ${entry.method}: ${entry.summary}",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = if (entry.direction == "OUT") {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.secondary
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private fun queryDisplayName(context: Context, uri: Uri): String? {
    return try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) cursor.getString(idx) else null
            } else null
        }
    } catch (_: Throwable) {
        null
    }
}

private fun openColabNotebookUrl(context: Context, url: String, onError: (String) -> Unit) {
    try {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    } catch (e: Exception) {
        onError(e.localizedMessage ?: "Could not open browser for Google Colab.")
    }
}

private fun shareNotebookFile(context: Context) {
    val exportsDir = File(context.cacheDir, "exports").apply { mkdirs() }
    val outFile = File(exportsDir, ColabNotebookGenerator.NOTEBOOK_FILENAME)
    outFile.writeText(ColabNotebookGenerator.buildNotebookJson())
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "application/json"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, ColabNotebookGenerator.NOTEBOOK_FILENAME)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, "Export Colab Notebook"))
}

private fun copyNotebookCode(context: Context) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    clipboard?.setPrimaryClip(
        ClipData.newPlainText("Colab GPU MCP Notebook", ColabNotebookGenerator.buildNotebookJson())
    )
}

private fun playRenderedMp4(context: Context, file: File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, "video/mp4")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, "Play Rendered Video"))
}

private fun shareRenderedMp4(context: Context, file: File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "video/mp4"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, "VoxelScan Colab GPU Render: ${file.name}")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, "Share Rendered MP4"))
}
