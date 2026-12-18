package com.example.mcp

import java.io.File
import java.net.InetAddress
import java.net.URI

enum class McpTransportMode(val label: String) {
    DRIVE_RELAY("Google Drive MCP Relay"),
    HTTPS_TUNNEL("Live HTTPS MCP Tunnel")
}

enum class ColabRenderPreset(
    val toolName: String,
    val presetId: String,
    val displayName: String,
    val subtitle: String,
    val widthPx: Int,
    val heightPx: Int,
    val fps: Int,
    val durationSeconds: Int
) {
    TURNTABLE_1080P60(
        toolName = "render_turntable_video",
        presetId = "turntable_1080p60",
        displayName = "1080p60 Orbital Turntable",
        subtitle = "360° GPU-shaded studio video (.mp4)",
        widthPx = 1920,
        heightPx = 1080,
        fps = 60,
        durationSeconds = 8
    ),
    WALKTHROUGH_1080P60(
        toolName = "render_walkthrough_video",
        presetId = "walkthrough_1080p60",
        displayName = "1080p60 Camera Walkthrough",
        subtitle = "Follows your poses.json trajectory at 60 FPS",
        widthPx = 1920,
        heightPx = 1080,
        fps = 60,
        durationSeconds = 10
    ),
    SHOWCASE_4K30(
        toolName = "render_turntable_video",
        presetId = "showcase_4k30",
        displayName = "4K HDR Cinema Showcase",
        subtitle = "3840×2160 high-bitrate GPU video (.mp4)",
        widthPx = 3840,
        heightPx = 2160,
        fps = 30,
        durationSeconds = 8
    ),
    NEURAL_3DGS_VIDEO(
        toolName = "process_video_3dgs",
        presetId = "neural_3dgs_video",
        displayName = "Colab GPU Video-to-3DGS",
        subtitle = "CUDA optical-flow stabilization & splat video",
        widthPx = 1920,
        heightPx = 1080,
        fps = 60,
        durationSeconds = 12
    )
}

enum class ColabRenderJobStatus(val label: String) {
    IDLE("Idle"),
    AUTHORIZING_DRIVE("Authorizing Google Drive…"),
    SYNCING_NOTEBOOK("Provisioning Colab Notebook…"),
    UPLOADING_ASSETS("Uploading Scan Assets to Drive…"),
    DISPATCHING_MCP("Sending MCP tools/call to Colab…"),
    RENDERING_ON_GPU("Rendering Video on Colab GPU…"),
    DOWNLOADING_VIDEO("Downloading Rendered MP4…"),
    COMPLETED("Video Render Complete"),
    FAILED("Render Failed")
}

data class ColabGpuWorkerStatus(
    val isOnline: Boolean = false,
    val gpuName: String = "Colab GPU Offline",
    val vramTotalGb: Float = 0f,
    val vramFreeGb: Float = 0f,
    val cudaVersion: String = "",
    val nvencAvailable: Boolean = false,
    val activeJobId: String? = null,
    val progressPercent: Int = 0,
    val statusMessage: String = "Open your Colab notebook and click Run All to connect GPU.",
    val lastHeartbeatEpochMs: Long = 0L,
    val discoveredTunnelUrl: String? = null
)

data class McpToolDescriptor(
    val name: String,
    val description: String,
    val requiredArgs: List<String> = emptyList()
)

data class McpRpcLogEntry(
    val timestampMs: Long,
    val direction: String,
    val transport: McpTransportMode,
    val method: String,
    val summary: String
)

data class ColabRenderJobState(
    val jobId: String,
    val scanId: String,
    val scanTitle: String,
    val preset: ColabRenderPreset,
    val transportMode: McpTransportMode,
    val status: ColabRenderJobStatus,
    val progressPercent: Int = 0,
    val gpuName: String? = null,
    val statusMessage: String = "",
    val renderedVideoFile: File? = null,
    val errorMessage: String? = null,
    val startedAtMs: Long = System.currentTimeMillis(),
    val completedAtMs: Long? = null
)

data class ColabBridgeConnectionState(
    val driveAuthorized: Boolean = false,
    val googleEmail: String? = null,
    val bridgeFolderId: String? = null,
    val notebookFileId: String? = null,
    val colabLaunchUrl: String? = null,
    val tunnelUrl: String = "",
    val tunnelEndpointValid: Boolean = false,
    val preferredTransport: McpTransportMode = McpTransportMode.DRIVE_RELAY,
    val workerStatus: ColabGpuWorkerStatus = ColabGpuWorkerStatus(),
    val discoveredTools: List<McpToolDescriptor> = DEFAULT_COLAB_MCP_TOOLS,
    val isBusy: Boolean = false,
    val lastError: String? = null
)

val DEFAULT_COLAB_MCP_TOOLS = listOf(
    McpToolDescriptor(
        name = "get_gpu_info",
        description = "Inspect attached NVIDIA CUDA GPU model, VRAM headroom, and NVENC encoder status."
    ),
    McpToolDescriptor(
        name = "render_turntable_video",
        description = "Render smooth 1080p60/4K 360° orbital video (.mp4) from GLB/PLY on Colab GPU.",
        requiredArgs = listOf("scan_id", "preset", "width", "height", "fps", "duration_sec")
    ),
    McpToolDescriptor(
        name = "render_walkthrough_video",
        description = "Render camera-trajectory flythrough video (.mp4) from poses.json on Colab GPU.",
        requiredArgs = listOf("scan_id", "poses_drive_id", "fps")
    ),
    McpToolDescriptor(
        name = "process_video_3dgs",
        description = "Run GPU video enhancement & 3D Gaussian Splatting turntable render from room MP4.",
        requiredArgs = listOf("scan_id", "video_drive_id", "fps")
    ),
    McpToolDescriptor(
        name = "get_render_job",
        description = "Query current GPU render progress and output Drive file ID.",
        requiredArgs = listOf("job_id")
    )
)

/**
 * Validates user-supplied MCP tunnel URLs against SSRF and insecure schemes.
 * Only public HTTPS endpoints are permitted; HTTP, file/javascript schemes, loopback,
 * link-local metadata IPs, and RFC1918 private subnets are strictly rejected.
 */
object McpEndpointValidator {

    fun validateHttpsMcpUrl(rawUrl: String): Result<String> {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("Enter your Colab MCP HTTPS tunnel URL."))
        }
        val uri = try {
            URI(trimmed)
        } catch (e: Exception) {
            return Result.failure(IllegalArgumentException("Invalid URL format."))
        }

        val scheme = uri.scheme?.lowercase()
        if (scheme != "https") {
            return Result.failure(IllegalArgumentException("Only secure https:// MCP endpoints are allowed."))
        }
        if (!uri.userInfo.isNullOrBlank()) {
            return Result.failure(IllegalArgumentException("Embedded URL credentials are not permitted; use the Bearer token field."))
        }

        val host = uri.host?.lowercase()?.trimEnd('.')
            ?: return Result.failure(IllegalArgumentException("MCP URL must include a valid hostname."))

        if (isBlockedHostName(host)) {
            return Result.failure(IllegalArgumentException("Local, loopback, or private network MCP hosts are blocked."))
        }

        // If host is a literal IP, block private / loopback / link-local / multicast ranges.
        val looksLikeIpLiteral = host.all { it.isDigit() || it == '.' || it == ':' }
        if (looksLikeIpLiteral) {
            val blockedIp = try {
                val addr = InetAddress.getByName(host)
                addr.isAnyLocalAddress ||
                    addr.isLoopbackAddress ||
                    addr.isLinkLocalAddress ||
                    addr.isSiteLocalAddress ||
                    addr.isMulticastAddress
            } catch (_: Exception) {
                true
            }
            if (blockedIp) {
                return Result.failure(IllegalArgumentException("Private or loopback IP addresses are not permitted."))
            }
        }

        val portPart = if (uri.port != -1 && uri.port != 443) ":${uri.port}" else ""
        val rawPath = uri.rawPath.orEmpty()
        val normalizedPath = when {
            rawPath.isBlank() || rawPath == "/" -> "/mcp"
            rawPath.endsWith("/") -> rawPath.dropLast(1)
            else -> rawPath
        }
        return Result.success("https://$host$portPart$normalizedPath")
    }

    private fun isBlockedHostName(host: String): Boolean {
        if (host == "localhost" ||
            host.endsWith(".localhost") ||
            host.endsWith(".local") ||
            host.endsWith(".internal") ||
            host == "metadata.google.internal"
        ) {
            return true
        }
        val parts = host.split('.')
        if (parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }) {
            val a = parts[0].toInt()
            val b = parts[1].toInt()
            if (a == 0 || a == 10 || a == 127) return true
            if (a == 169 && b == 254) return true
            if (a == 172 && b in 16..31) return true
            if (a == 192 && b == 168) return true
            if (a >= 224) return true
        }
        return false
    }
}
