package com.example.mcp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ColabMcpBridgeTest {

    @Test
    fun validatorAllowsPublicHttpsAndAppendsMcpPath() {
        val root = McpEndpointValidator.validateHttpsMcpUrl("https://voxel-gpu.trycloudflare.com/")
        assertTrue(root.isSuccess)
        assertEquals("https://voxel-gpu.trycloudflare.com/mcp", root.getOrThrow())

        val custom = McpEndpointValidator.validateHttpsMcpUrl("https://gpu.example.com:8443/v1/mcp/")
        assertTrue(custom.isSuccess)
        assertEquals("https://gpu.example.com:8443/v1/mcp", custom.getOrThrow())
    }

    @Test
    fun validatorBlocksSsrfPrivateAndInsecureUrls() {
        val blocked = listOf(
            "",
            "http://voxel-gpu.trycloudflare.com/mcp",
            "javascript:alert(1)",
            "file:///etc/passwd",
            "https://user:pass@voxel-gpu.trycloudflare.com/mcp",
            "https://localhost:8765/mcp",
            "https://127.0.0.1/mcp",
            "https://169.254.169.254/latest/meta-data",
            "https://192.168.1.25/mcp",
            "https://10.0.0.8/mcp",
            "https://172.16.5.4/mcp",
            "https://metadata.google.internal/computeMetadata"
        )
        for (url in blocked) {
            val res = McpEndpointValidator.validateHttpsMcpUrl(url)
            assertTrue("Expected blocked URL: $url", res.isFailure)
        }
    }

    @Test
    fun notebookGeneratorBuildsValidGpuColabMcpNotebook() {
        val json = ColabNotebookGenerator.buildNotebookJson()
        val root = JSONObject(json)

        assertEquals(4, root.getInt("nbformat"))
        val meta = root.getJSONObject("metadata")
        assertEquals("GPU", meta.getString("accelerator"))
        assertEquals("T4", meta.getJSONObject("colab").getString("gpuType"))

        val cells = root.getJSONArray("cells")
        assertEquals(4, cells.length())

        val fullSource = buildString {
            for (i in 0 until cells.length()) {
                val arr = cells.getJSONObject(i).getJSONArray("source")
                for (j in 0 until arr.length()) append(arr.getString(j))
            }
        }
        assertTrue(fullSource.contains("drive.mount('/content/drive'"))
        assertTrue(fullSource.contains("render_turntable_video"))
        assertTrue(fullSource.contains("render_walkthrough_video"))
        assertTrue(fullSource.contains("process_video_3dgs"))
        assertTrue(fullSource.contains("tools/list"))
        assertTrue(fullSource.contains("tools/call"))
        assertTrue(fullSource.contains("os.path.basename"))
        assertTrue(fullSource.contains("GPU_RENDER_LOCK = threading.Lock()"))
        assertTrue(fullSource.contains("asyncio.to_thread(handle_jsonrpc, payload)"))
        assertFalse(fullSource.contains("os.replace(tmp, STATUS_FILE)"))
    }

    @Test
    fun mcpClientBuildsEnvelopesAndParsesJsonAndSseResponses() {
        val client = ColabMcpBridgeClient()

        val initEnv = client.buildInitializeEnvelope(id = 1)
        assertEquals("2.0", initEnv.getString("jsonrpc"))
        assertEquals("initialize", initEnv.getString("method"))
        assertEquals("2024-11-05", initEnv.getJSONObject("params").getString("protocolVersion"))

        val callEnv = client.buildToolCallEnvelope(
            toolName = "render_turntable_video",
            arguments = JSONObject().put("scan_id", "room_01"),
            jobId = "render_abc",
            id = 7
        )
        assertEquals(7, callEnv.getInt("id"))
        assertEquals("tools/call", callEnv.getString("method"))
        assertEquals("render_turntable_video", callEnv.getJSONObject("params").getString("name"))
        assertEquals("render_abc", callEnv.getJSONObject("params").getString("jobId"))

        val toolsRaw = """
            {
              "jsonrpc": "2.0",
              "id": 2,
              "result": {
                "tools": [
                  {
                    "name": "render_turntable_video",
                    "description": "GPU turntable MP4",
                    "inputSchema": { "type": "object", "required": ["scan_id", "asset_filename"] }
                  }
                ]
              }
            }
        """.trimIndent()
        val parsedTools = client.parseToolsListResponse(toolsRaw).getOrThrow()
        assertEquals(1, parsedTools.size)
        assertEquals("render_turntable_video", parsedTools[0].name)
        assertEquals(listOf("scan_id", "asset_filename"), parsedTools[0].requiredArgs)

        val ssePayload = """
            event: message
            data: {"jsonrpc":"2.0","id":7,"result":{"isError":false,"structuredContent":{"outputFileName":"render_abc_render.mp4","gpuName":"Tesla T4"},"content":[{"type":"text","text":"ok"}]}}
        """.trimIndent()
        val parsedCall = client.parseToolCallResponse(ssePayload).getOrThrow()
        assertFalse(parsedCall.isError)
        assertEquals("render_abc_render.mp4", parsedCall.structuredJson?.getString("outputFileName"))
        assertEquals("Tesla T4", parsedCall.structuredJson?.getString("gpuName"))
    }

    @Test
    fun workerStatusRespectsHeartbeatFreshnessAndHttpsFilter() {
        val client = ColabMcpBridgeClient()
        val now = System.currentTimeMillis()
        val onlineRaw = """
            {
              "isOnline": true,
              "gpuName": "NVIDIA T4",
              "vramTotalGb": 15.0,
              "vramFreeGb": 13.8,
              "lastHeartbeatEpochMs": $now,
              "discoveredTunnelUrl": "https://demo-colab.trycloudflare.com/mcp"
            }
        """.trimIndent()
        val online = client.parseWorkerStatusJson(onlineRaw)
        assertNotNull(online)
        assertTrue(online!!.isOnline)
        assertEquals("NVIDIA T4", online.gpuName)
        assertEquals("https://demo-colab.trycloudflare.com/mcp", online.discoveredTunnelUrl)
        assertTrue(ColabMcpBridgeClient.isValidPublicHttpsEndpoint(online.discoveredTunnelUrl!!))

        val staleInsecureRaw = """
            {
              "isOnline": true,
              "gpuName": "NVIDIA T4",
              "lastHeartbeatEpochMs": ${now - 300_000L},
              "discoveredTunnelUrl": "http://127.0.0.1:8765/mcp"
            }
        """.trimIndent()
        val stale = client.parseWorkerStatusJson(staleInsecureRaw)
        assertNotNull(stale)
        assertFalse(stale!!.isOnline)
        assertNull(stale.discoveredTunnelUrl)
        assertFalse(ColabMcpBridgeClient.isValidPublicHttpsEndpoint("http://127.0.0.1:8765/mcp"))
    }
}
