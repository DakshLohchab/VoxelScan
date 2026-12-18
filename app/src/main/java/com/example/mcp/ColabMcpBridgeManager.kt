package com.example.mcp

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.util.Log
import com.example.data.local.ScanEntity
import com.example.spatial.GpuMeshSnapshot
import com.example.spatial.MeshExporters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.UUID

private const val BRIDGE_TAG = "ColabMcpBridgeManager"

/**
 * Coordinates the Google Account <-> Google Colab GPU MCP Bridge across ScanLibrary & Viewer3D:
 * - Holds short-lived Google Drive OAuth access token strictly in memory.
 * - Provisions `VoxelScan_Colab_MCP` folders + `VoxelScan_Colab_GPU_MCP_Bridge.ipynb` in Drive.
 * - Polls Colab GPU worker heartbeat & telemetry (`T4` / `L4` / `A100`).
 * - Dispatches MCP `tools/call` video rendering jobs via either Live HTTPS MCP Tunnel or Drive Relay,
 *   then downloads the rendered `.mp4` video locally for playback, saving, and sharing.
 */
class ColabMcpBridgeManager(
    context: Context,
    private val scansDir: File,
    private val userEmail: String?
) {
    private val appContext = context.applicationContext
    private val prefs = ColabMcpPreferences(appContext)
    private val driveClient = GoogleDriveRestClient()
    private val mcpClient = ColabMcpBridgeClient()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile
    private var inMemoryDriveToken: String? = null

    @Volatile
    private var inMemoryBearerToken: String = ""

    @Volatile
    private var workspace: ColabDriveWorkspace? = null

    private val _connectionState = MutableStateFlow(
        ColabBridgeConnectionState(googleEmail = userEmail)
    )
    val connectionState: StateFlow<ColabBridgeConnectionState> = _connectionState.asStateFlow()

    private val _activeJob = MutableStateFlow<ColabRenderJobState?>(null)
    val activeJob: StateFlow<ColabRenderJobState?> = _activeJob.asStateFlow()

    private val _rpcLogs = MutableStateFlow<List<McpRpcLogEntry>>(emptyList())
    val rpcLogs: StateFlow<List<McpRpcLogEntry>> = _rpcLogs.asStateFlow()

    private var activeRenderJob: Job? = null

    init {
        scope.launch {
            prefs.configFlow.collect { stored ->
                val validUrl = stored.tunnelUrl.takeIf { it.isNotBlank() }?.let {
                    McpEndpointValidator.validateHttpsMcpUrl(it).isSuccess
                } ?: false
                _connectionState.update { cur ->
                    cur.copy(
                        bridgeFolderId = cur.bridgeFolderId ?: stored.bridgeFolderId,
                        notebookFileId = cur.notebookFileId ?: stored.notebookIdOrNull(),
                        colabLaunchUrl = cur.colabLaunchUrl ?: stored.notebookIdOrNull()?.let {
                            "https://colab.research.google.com/drive/$it"
                        },
                        tunnelUrl = if (cur.tunnelUrl.isBlank()) stored.tunnelUrl else cur.tunnelUrl,
                        tunnelEndpointValid = if (cur.tunnelUrl.isBlank()) validUrl else cur.tunnelEndpointValid,
                        preferredTransport = stored.preferredTransport
                    )
                }
            }
        }
    }

    private fun ColabMcpStoredConfig.notebookIdOrNull(): String? = notebookFileId?.takeIf { it.isNotBlank() }

    fun hasDriveToken(): Boolean = !inMemoryDriveToken.isNullOrBlank()

    fun onDriveAccessTokenGranted(token: String) {
        inMemoryDriveToken = token
        _connectionState.update { it.copy(driveAuthorized = true, lastError = null) }
        provisionWorkspaceAndRefreshStatus()
    }

    fun onDriveAuthorizationError(message: String) {
        _connectionState.update { it.copy(lastError = message, isBusy = false) }
    }

    fun setPreferredTransport(transport: McpTransportMode) {
        _connectionState.update { it.copy(preferredTransport = transport) }
        scope.launch { prefs.savePreferredTransport(transport) }
    }

    fun provisionWorkspaceAndRefreshStatus() {
        val token = inMemoryDriveToken ?: run {
            _connectionState.update {
                it.copy(lastError = "Connect Google Drive first so VoxelScan can provision your Colab GPU notebook.")
            }
            return
        }
        scope.launch {
            _connectionState.update { it.copy(isBusy = true, lastError = null) }
            try {
                val ws = withContext(Dispatchers.IO) {
                    driveClient.ensureBridgeWorkspace(token).getOrThrow()
                }
                workspace = ws
                prefs.saveWorkspaceIds(ws.rootFolderId, ws.notebookFileId)
                appendRpcLog(
                    direction = "OUT",
                    transport = McpTransportMode.DRIVE_RELAY,
                    method = "drive/provision",
                    summary = "Synced ${ColabNotebookGenerator.NOTEBOOK_FILENAME} to Google Drive"
                )
                _connectionState.update {
                    it.copy(
                        driveAuthorized = true,
                        bridgeFolderId = ws.rootFolderId,
                        notebookFileId = ws.notebookFileId,
                        colabLaunchUrl = ws.colabLaunchUrl,
                        isBusy = false
                    )
                }
                refreshWorkerStatus()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(BRIDGE_TAG, "Drive workspace provisioning failed", e)
                _connectionState.update {
                    it.copy(
                        isBusy = false,
                        lastError = e.localizedMessage ?: "Failed to sync Colab notebook to Google Drive."
                    )
                }
            }
        }
    }

    fun connectHttpsTunnel(rawUrl: String, bearerToken: String) {
        val validated = McpEndpointValidator.validateHttpsMcpUrl(rawUrl)
        if (validated.isFailure) {
            _connectionState.update {
                it.copy(
                    tunnelEndpointValid = false,
                    lastError = validated.exceptionOrNull()?.message ?: "Invalid MCP HTTPS URL."
                )
            }
            return
        }
        val cleanUrl = validated.getOrThrow()
        inMemoryBearerToken = bearerToken.trim()
        scope.launch {
            _connectionState.update { it.copy(isBusy = true, lastError = null, tunnelUrl = cleanUrl) }
            try {
                appendRpcLog("OUT", McpTransportMode.HTTPS_TUNNEL, "initialize + tools/list", cleanUrl)
                val tools = withContext(Dispatchers.IO) {
                    mcpClient.initializeAndListToolsHttps(cleanUrl, inMemoryBearerToken).getOrThrow()
                }
                prefs.saveTunnelUrl(cleanUrl, McpTransportMode.HTTPS_TUNNEL)
                appendRpcLog(
                    "IN",
                    McpTransportMode.HTTPS_TUNNEL,
                    "tools/list",
                    "Discovered ${tools.size} GPU tools"
                )
                val gpuRaw = withContext(Dispatchers.IO) {
                    mcpClient.sendHttpsRpc(
                        cleanUrl,
                        inMemoryBearerToken,
                        mcpClient.buildToolCallEnvelope("get_gpu_info", JSONObject())
                    ).getOrThrow()
                }
                val gpuParsed = mcpClient.parseToolCallResponse(gpuRaw).getOrNull()?.structuredJson
                val workerStatus = gpuParsed?.let { mcpClient.parseWorkerStatusJson(it.toString()) }
                    ?: ColabGpuWorkerStatus(isOnline = true, gpuName = "Colab HTTPS GPU", statusMessage = "Connected via HTTPS MCP")

                _connectionState.update {
                    it.copy(
                        tunnelUrl = cleanUrl,
                        tunnelEndpointValid = true,
                        preferredTransport = McpTransportMode.HTTPS_TUNNEL,
                        discoveredTools = tools.ifEmpty { DEFAULT_COLAB_MCP_TOOLS },
                        workerStatus = workerStatus,
                        isBusy = false,
                        lastError = null
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(BRIDGE_TAG, "HTTPS MCP handshake failed", e)
                _connectionState.update {
                    it.copy(
                        isBusy = false,
                        tunnelEndpointValid = false,
                        lastError = e.localizedMessage ?: "Failed to connect to Colab HTTPS MCP endpoint."
                    )
                }
            }
        }
    }

    fun refreshWorkerStatus() {
        val state = _connectionState.value
        val token = inMemoryDriveToken
        val ws = workspace
        scope.launch {
            try {
                if (state.preferredTransport == McpTransportMode.HTTPS_TUNNEL && state.tunnelEndpointValid) {
                    val raw = withContext(Dispatchers.IO) {
                        mcpClient.sendHttpsRpc(
                            state.tunnelUrl,
                            inMemoryBearerToken,
                            mcpClient.buildToolCallEnvelope("get_gpu_info", JSONObject())
                        ).getOrThrow()
                    }
                    val parsed = mcpClient.parseToolCallResponse(raw).getOrNull()?.structuredJson
                    val status = parsed?.let { mcpClient.parseWorkerStatusJson(it.toString()) }
                    if (status != null) {
                        _connectionState.update { it.copy(workerStatus = status, lastError = null) }
                        return@launch
                    }
                }
                if (!token.isNullOrBlank() && ws != null) {
                    val statusJson = withContext(Dispatchers.IO) {
                        driveClient.readFileTextByName(token, ws.rootFolderId, "colab_worker_status.json")
                    }
                    val parsed = statusJson?.let(mcpClient::parseWorkerStatusJson)
                    if (parsed != null) {
                        val validDiscoveredUrl = parsed.discoveredTunnelUrl
                            ?.takeIf { ColabMcpBridgeClient.isValidPublicHttpsEndpoint(it) }
                        _connectionState.update { cur ->
                            val resolvedTunnel = if (cur.tunnelUrl.isBlank() && validDiscoveredUrl != null) {
                                validDiscoveredUrl
                            } else {
                                cur.tunnelUrl
                            }
                            val adopted = cur.tunnelUrl.isBlank() && validDiscoveredUrl != null
                            cur.copy(
                                workerStatus = parsed,
                                tunnelUrl = resolvedTunnel,
                                tunnelEndpointValid = if (adopted) true else cur.tunnelEndpointValid,
                                lastError = null
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(BRIDGE_TAG, "Worker status refresh skipped", e)
            }
        }
    }

    fun dispatchGpuVideoRender(
        scan: ScanEntity?,
        gpuMesh: GpuMeshSnapshot?,
        pickedVideoUri: Uri?,
        contentResolver: ContentResolver,
        preset: ColabRenderPreset
    ) {
        val token = inMemoryDriveToken
        if (token.isNullOrBlank()) {
            _connectionState.update {
                it.copy(lastError = "Authorize Google Drive first to send scan assets to your Colab GPU.")
            }
            return
        }

        val scanId = scan?.id ?: "video_${UUID.randomUUID().toString().replace("-", "").take(8)}"
        val title = scan?.title ?: "Picked Room Video"
        val jobId = "render_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val useHttps = _connectionState.value.preferredTransport == McpTransportMode.HTTPS_TUNNEL &&
            _connectionState.value.tunnelEndpointValid
        val transport = if (useHttps) McpTransportMode.HTTPS_TUNNEL else McpTransportMode.DRIVE_RELAY

        activeRenderJob?.cancel()
        activeRenderJob = scope.launch {
            _activeJob.value = ColabRenderJobState(
                jobId = jobId,
                scanId = scanId,
                scanTitle = title,
                preset = preset,
                transportMode = transport,
                status = ColabRenderJobStatus.SYNCING_NOTEBOOK,
                progressPercent = 5,
                statusMessage = "Syncing Google Drive Colab MCP workspace…"
            )

            try {
                val ws = workspace ?: withContext(Dispatchers.IO) {
                    driveClient.ensureBridgeWorkspace(token).getOrThrow()
                }.also {
                    workspace = it
                    prefs.saveWorkspaceIds(it.rootFolderId, it.notebookFileId)
                    _connectionState.update { cur ->
                        cur.copy(
                            bridgeFolderId = it.rootFolderId,
                            notebookFileId = it.notebookFileId,
                            colabLaunchUrl = it.colabLaunchUrl
                        )
                    }
                }

                updateJob(
                    status = ColabRenderJobStatus.UPLOADING_ASSETS,
                    progress = 18,
                    message = "Uploading 3D room / video payload to your Google Drive…"
                )

                val (assetFileName, posesFileName) = withContext(Dispatchers.IO) {
                    uploadAssetsForRender(
                        token = token,
                        ws = ws,
                        jobId = jobId,
                        scan = scan,
                        gpuMesh = gpuMesh,
                        pickedVideoUri = pickedVideoUri,
                        contentResolver = contentResolver
                    )
                }

                val toolArgs = JSONObject().apply {
                    put("scan_id", scanId)
                    put("asset_filename", assetFileName)
                    if (!posesFileName.isNullOrBlank()) put("poses_filename", posesFileName)
                    put("width", preset.widthPx)
                    put("height", preset.heightPx)
                    put("fps", preset.fps)
                    put("duration_sec", preset.durationSeconds)
                }
                val envelope = mcpClient.buildToolCallEnvelope(
                    toolName = preset.toolName,
                    arguments = toolArgs,
                    jobId = jobId
                )

                updateJob(
                    status = ColabRenderJobStatus.DISPATCHING_MCP,
                    progress = 32,
                    message = "Dispatching MCP ${preset.toolName} via ${transport.label}…"
                )
                appendRpcLog("OUT", transport, "tools/call (${preset.toolName})", "job=$jobId, asset=$assetFileName")

                // Pre-create Drive output files from Android so Colab's in-place writes remain readable under drive.file scope
                withContext(Dispatchers.IO) {
                    driveClient.ensurePlaceholderFile(
                        accessToken = token,
                        parentId = ws.rendersFolderId,
                        fileName = "${jobId}_render.mp4",
                        mimeType = "video/mp4"
                    )
                    if (transport == McpTransportMode.DRIVE_RELAY) {
                        driveClient.ensurePlaceholderFile(
                            accessToken = token,
                            parentId = ws.outboxFolderId,
                            fileName = "resp_${jobId}.json",
                            mimeType = "application/json"
                        )
                    }
                }

                val outputFileName: String
                val usedGpuName: String

                if (transport == McpTransportMode.HTTPS_TUNNEL) {
                    val rawResp = withContext(Dispatchers.IO) {
                        mcpClient.sendHttpsRpc(_connectionState.value.tunnelUrl, inMemoryBearerToken, envelope).getOrThrow()
                    }
                    val parsed = mcpClient.parseToolCallResponse(rawResp).getOrThrow()
                    if (parsed.isError) throw IllegalStateException(parsed.textContent.ifBlank { "Colab GPU tool returned an error." })
                    val json = parsed.structuredJson ?: JSONObject()
                    outputFileName = json.optString("outputFileName", "${jobId}_render.mp4")
                    usedGpuName = json.optString("gpuName", "Colab GPU")
                    appendRpcLog("IN", transport, "tools/call result", "GPU=$usedGpuName -> $outputFileName")
                } else {
                    val relayEnvelope = JSONObject().apply {
                        put("jobId", jobId)
                        put("rpc", envelope)
                    }
                    withContext(Dispatchers.IO) {
                        driveClient.upsertTextFile(
                            accessToken = token,
                            parentId = ws.inboxFolderId,
                            fileName = "req_${jobId}.json",
                            mimeType = "application/json",
                            content = relayEnvelope.toString(2)
                        )
                    }

                    updateJob(
                        status = ColabRenderJobStatus.RENDERING_ON_GPU,
                        progress = 40,
                        message = "Waiting for Colab GPU runtime to render ${preset.displayName}…"
                    )

                    val responseJson = pollDriveOutboxForResponse(token, ws, jobId)
                    val parsed = mcpClient.parseToolCallResponse(responseJson).getOrThrow()
                    if (parsed.isError) throw IllegalStateException(parsed.textContent.ifBlank { "Colab GPU tool returned an error." })
                    val json = parsed.structuredJson ?: JSONObject()
                    outputFileName = json.optString("outputFileName", "${jobId}_render.mp4")
                    usedGpuName = json.optString("gpuName", "Colab GPU")
                    appendRpcLog("IN", transport, "outbox/resp_$jobId.json", "GPU=$usedGpuName -> $outputFileName")
                }

                updateJob(
                    status = ColabRenderJobStatus.DOWNLOADING_VIDEO,
                    progress = 92,
                    message = "Downloading rendered MP4 from Google Drive…",
                    gpuName = usedGpuName
                )

                val rendersDir = File(scansDir, "renders").apply { mkdirs() }
                val localMp4 = withContext(Dispatchers.IO) {
                    driveClient.downloadFileByName(
                        accessToken = token,
                        parentId = ws.rendersFolderId,
                        fileName = outputFileName,
                        allowedDestDir = rendersDir,
                        destFileName = "${scanId}_${preset.presetId}.mp4"
                    )
                } ?: throw IllegalStateException("Rendered video '$outputFileName' was not found in Drive/renders.")

                _activeJob.update { cur ->
                    cur?.copy(
                        status = ColabRenderJobStatus.COMPLETED,
                        progressPercent = 100,
                        gpuName = usedGpuName,
                        statusMessage = "Rendered on $usedGpuName (${localMp4.length() / 1024} KB)",
                        renderedVideoFile = localMp4,
                        completedAtMs = System.currentTimeMillis()
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(BRIDGE_TAG, "Colab GPU render job failed", e)
                appendRpcLog("IN", transport, "error", e.localizedMessage ?: "Failed")
                _activeJob.update { cur ->
                    cur?.copy(
                        status = ColabRenderJobStatus.FAILED,
                        errorMessage = e.localizedMessage ?: "Colab GPU render failed.",
                        statusMessage = e.localizedMessage ?: "Render failed"
                    )
                }
            }
        }
    }

    fun cancelActiveRender() {
        activeRenderJob?.cancel()
        activeRenderJob = null
        _activeJob.update { cur ->
            if (cur == null || cur.status == ColabRenderJobStatus.COMPLETED) cur
            else cur.copy(status = ColabRenderJobStatus.FAILED, errorMessage = "Cancelled by user", statusMessage = "Cancelled")
        }
    }

    fun close() {
        activeRenderJob?.cancel()
        activeRenderJob = null
        scope.cancel()
    }

    private suspend fun pollDriveOutboxForResponse(
        token: String,
        ws: ColabDriveWorkspace,
        jobId: String
    ): String {
        val outboxName = "resp_${jobId}.json"
        val deadlineMs = System.currentTimeMillis() + 10 * 60_000L
        while (scope.isActive && System.currentTimeMillis() < deadlineMs) {
            delay(2_200L)
            val respText = withContext(Dispatchers.IO) {
                driveClient.readFileTextByName(token, ws.outboxFolderId, outboxName)
            }
            if (!respText.isNullOrBlank() && respText.trimStart().startsWith("{")) return respText

            val statusRaw = withContext(Dispatchers.IO) {
                driveClient.readFileTextByName(token, ws.rootFolderId, "colab_worker_status.json")
            }
            val worker = statusRaw?.let(mcpClient::parseWorkerStatusJson)
            if (worker != null) {
                _connectionState.update { it.copy(workerStatus = worker) }
                if (worker.activeJobId == jobId) {
                    val mappedPct = (40 + (worker.progressPercent * 0.50f).toInt()).coerceIn(40, 90)
                    updateJob(
                        status = ColabRenderJobStatus.RENDERING_ON_GPU,
                        progress = mappedPct,
                        message = "${worker.gpuName}: ${worker.statusMessage}",
                        gpuName = worker.gpuName
                    )
                }
            }
        }
        throw IllegalStateException("Timed out waiting for Colab GPU worker. Confirm the Colab notebook is running.")
    }

    private fun uploadAssetsForRender(
        token: String,
        ws: ColabDriveWorkspace,
        jobId: String,
        scan: ScanEntity?,
        gpuMesh: GpuMeshSnapshot?,
        pickedVideoUri: Uri?,
        contentResolver: ContentResolver
    ): Pair<String, String?> {
        if (pickedVideoUri != null) {
            val videoName = "${jobId}_input.mp4"
            driveClient.uploadContentUri(
                accessToken = token,
                parentId = ws.assetsFolderId,
                fileName = videoName,
                mimeType = "video/mp4",
                contentResolver = contentResolver,
                uri = pickedVideoUri
            )
            return videoName to null
        }

        val glbFile = scan?.glbFilePath?.let(::File)?.takeIf { it.isFile && it.length() > 0L }
        val plyFile = scan?.plyFilePath?.let(::File)?.takeIf { it.isFile && it.length() > 0L }
        val chosenAsset: File
        val mime: String
        val remoteName: String
        var createdTempGlb: File? = null

        if (glbFile != null) {
            chosenAsset = glbFile
            mime = "model/gltf-binary"
            remoteName = "${jobId}_model.glb"
        } else if (plyFile != null) {
            chosenAsset = plyFile
            mime = "application/octet-stream"
            remoteName = "${jobId}_model.ply"
        } else if (gpuMesh != null && !gpuMesh.isEmpty) {
            val tmpGlb = File(scansDir, "${jobId}_temp.glb")
            MeshExporters.writeGlb(tmpGlb, gpuMesh)
            createdTempGlb = tmpGlb
            chosenAsset = tmpGlb
            mime = "model/gltf-binary"
            remoteName = "${jobId}_model.glb"
        } else {
            throw IllegalStateException("Select a 3D scan or room video before sending to Colab GPU.")
        }

        try {
            driveClient.uploadFile(
                accessToken = token,
                parentId = ws.assetsFolderId,
                fileName = remoteName,
                mimeType = mime,
                file = chosenAsset
            )
        } finally {
            createdTempGlb?.takeIf(File::exists)?.delete()
        }

        val posesFile = scan?.posesJsonPath?.let(::File)?.takeIf { it.isFile && it.length() > 0L }
        var posesRemote: String? = null
        if (posesFile != null) {
            posesRemote = "${jobId}_poses.json"
            driveClient.uploadFile(
                accessToken = token,
                parentId = ws.assetsFolderId,
                fileName = posesRemote,
                mimeType = "application/json",
                file = posesFile
            )
        }
        return remoteName to posesRemote
    }

    private fun updateJob(
        status: ColabRenderJobStatus,
        progress: Int,
        message: String,
        gpuName: String? = null
    ) {
        _activeJob.update { cur ->
            cur?.copy(
                status = status,
                progressPercent = progress,
                statusMessage = message,
                gpuName = gpuName ?: cur.gpuName
            )
        }
    }

    private fun appendRpcLog(
        direction: String,
        transport: McpTransportMode,
        method: String,
        summary: String
    ) {
        val entry = McpRpcLogEntry(
            timestampMs = System.currentTimeMillis(),
            direction = direction,
            transport = transport,
            method = method,
            summary = summary
        )
        _rpcLogs.update { (listOf(entry) + it).take(30) }
    }
}
