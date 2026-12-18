package com.example.mcp

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class McpCallResult(
    val structuredJson: JSONObject?,
    val textContent: String,
    val isError: Boolean
)

/**
 * Pure Model Context Protocol (MCP 2024-11-05 JSON-RPC 2.0) client supporting both:
 * 1. Direct HTTPS MCP endpoints (`POST /mcp` JSON-RPC + SSE responses with Bearer auth), and
 * 2. Envelope generation/parsing for the zero-tunnel Google Drive MCP Relay.
 */
class ColabMcpBridgeClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()
) {
    private val rpcIdCounter = AtomicInteger(1)

    fun nextRpcId(): Int = rpcIdCounter.getAndIncrement()

    fun buildInitializeEnvelope(id: Int = nextRpcId()): JSONObject {
        return JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "initialize")
            put(
                "params",
                JSONObject().apply {
                    put("protocolVersion", "2024-11-05")
                    put("capabilities", JSONObject())
                    put(
                        "clientInfo",
                        JSONObject().apply {
                            put("name", "VoxelScan-Android")
                            put("version", "1.0.0")
                        }
                    )
                }
            )
        }
    }

    fun buildToolsListEnvelope(id: Int = nextRpcId()): JSONObject {
        return JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "tools/list")
            put("params", JSONObject())
        }
    }

    fun buildToolCallEnvelope(
        toolName: String,
        arguments: JSONObject,
        jobId: String? = null,
        id: Int = nextRpcId()
    ): JSONObject {
        return JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "tools/call")
            put(
                "params",
                JSONObject().apply {
                    put("name", toolName)
                    put("arguments", arguments)
                    if (!jobId.isNullOrBlank()) put("jobId", jobId)
                }
            )
        }
    }

    fun parseToolsListResponse(rawJson: String): Result<List<McpToolDescriptor>> {
        return runCatching {
            val root = extractJsonObjectFromBody(rawJson)
            checkRpcError(root)
            val result = root.getJSONObject("result")
            val toolsArr = result.optJSONArray("tools") ?: JSONArray()
            buildList {
                for (i in 0 until toolsArr.length()) {
                    val obj = toolsArr.getJSONObject(i)
                    val requiredArr = obj.optJSONObject("inputSchema")?.optJSONArray("required")
                    val reqArgs = buildList {
                        if (requiredArr != null) {
                            for (j in 0 until requiredArr.length()) {
                                add(requiredArr.getString(j))
                            }
                        }
                    }
                    add(
                        McpToolDescriptor(
                            name = obj.optString("name"),
                            description = obj.optString("description"),
                            requiredArgs = reqArgs
                        )
                    )
                }
            }
        }
    }

    fun parseToolCallResponse(rawJson: String): Result<McpCallResult> {
        return runCatching {
            val root = extractJsonObjectFromBody(rawJson)
            checkRpcError(root)
            val result = root.getJSONObject("result")
            val structured = result.optJSONObject("structuredContent")
            val contentArr = result.optJSONArray("content")
            val text = buildString {
                if (contentArr != null) {
                    for (i in 0 until contentArr.length()) {
                        val item = contentArr.optJSONObject(i)
                        if (item != null && item.optString("type") == "text") {
                            if (isNotEmpty()) append('\n')
                            append(item.optString("text"))
                        }
                    }
                }
            }
            val resolvedStructured = structured ?: runCatching {
                if (text.trim().startsWith("{")) JSONObject(text) else null
            }.getOrNull()
            McpCallResult(
                structuredJson = resolvedStructured,
                textContent = text,
                isError = result.optBoolean("isError", false)
            )
        }
    }

    fun sendHttpsRpc(
        validatedHttpsUrl: String,
        bearerToken: String,
        envelope: JSONObject
    ): Result<String> {
        return runCatching {
            val checkedUrl = McpEndpointValidator.validateHttpsMcpUrl(validatedHttpsUrl).getOrThrow()
            val reqBuilder = Request.Builder()
                .url(checkedUrl)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .post(envelope.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))

            if (bearerToken.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${bearerToken.trim()}")
            }

            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IOException("MCP server returned HTTP ${resp.code}: ${body.take(200)}")
                }
                body
            }
        }
    }

    fun initializeAndListToolsHttps(
        rawUrl: String,
        bearerToken: String
    ): Result<List<McpToolDescriptor>> {
        return runCatching {
            val checkedUrl = McpEndpointValidator.validateHttpsMcpUrl(rawUrl).getOrThrow()
            val initRaw = sendHttpsRpc(checkedUrl, bearerToken, buildInitializeEnvelope()).getOrThrow()
            checkRpcError(extractJsonObjectFromBody(initRaw))
            val toolsRaw = sendHttpsRpc(checkedUrl, bearerToken, buildToolsListEnvelope()).getOrThrow()
            parseToolsListResponse(toolsRaw).getOrThrow()
        }
    }

    fun parseWorkerStatusJson(rawJson: String): ColabGpuWorkerStatus? {
        return runCatching {
            val obj = JSONObject(rawJson)
            val heartbeatMs = obj.optLong("lastHeartbeatEpochMs", 0L)
            val ageMs = if (heartbeatMs > 0L) System.currentTimeMillis() - heartbeatMs else Long.MAX_VALUE
            val fresh = heartbeatMs == 0L || ageMs in -30_000L..60_000L
            ColabGpuWorkerStatus(
                isOnline = obj.optBoolean("isOnline", false) && fresh,
                gpuName = obj.optString("gpuName", "Colab GPU"),
                vramTotalGb = obj.optDouble("vramTotalGb", 0.0).toFloat(),
                vramFreeGb = obj.optDouble("vramFreeGb", 0.0).toFloat(),
                cudaVersion = obj.optString("cudaVersion", ""),
                nvencAvailable = obj.optBoolean("nvencAvailable", false),
                activeJobId = obj.optString("activeJobId").takeIf { it.isNotBlank() && it != "null" },
                progressPercent = obj.optInt("progressPercent", 0).coerceIn(0, 100),
                statusMessage = obj.optString("statusMessage", "Ready"),
                lastHeartbeatEpochMs = heartbeatMs,
                discoveredTunnelUrl = obj.optString("discoveredTunnelUrl")
                    .takeIf { it.isNotBlank() }
                    ?.let { McpEndpointValidator.validateHttpsMcpUrl(it).getOrNull() }
            )
        }.getOrNull()
    }

    private fun extractJsonObjectFromBody(raw: String): JSONObject {
        val trimmed = raw.trim()
        if (trimmed.startsWith("{")) return JSONObject(trimmed)
        // Parse Server-Sent Events (text/event-stream) `data: {...}` lines returned by Streamable HTTP MCP servers
        val sseJson = trimmed.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("data:") }
            .map { it.removePrefix("data:").trim() }
            .lastOrNull { it.startsWith("{") }
            ?: throw IOException("Unrecognized MCP response payload.")
        return JSONObject(sseJson)
    }

    private fun checkRpcError(root: JSONObject) {
        val err = root.optJSONObject("error") ?: return
        val code = err.optInt("code", -32000)
        val msg = err.optString("message", "Unknown MCP error")
        throw IOException("MCP RPC Error ($code): $msg")
    }

    companion object {
        fun isValidPublicHttpsEndpoint(rawUrl: String): Boolean =
            McpEndpointValidator.validateHttpsMcpUrl(rawUrl).isSuccess
    }
}
