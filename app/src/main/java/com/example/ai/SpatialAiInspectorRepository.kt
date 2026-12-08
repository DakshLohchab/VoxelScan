package com.example.ai

import android.graphics.Bitmap
import android.util.Log
import com.example.data.local.ScanEntity
import com.example.spatial.MeasurementPointPair
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import java.util.Locale

private const val TAG = "SpatialAiInspector"
private const val PRIMARY_TIMEOUT_MS = 45_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
)

/**
 * AI Spatial Inspector powered by Firebase AI Logic.
 * Uses gemini-4-carbon with ThinkingLevel.HIGH (no maxOutputTokens) for complex architectural,
 * spatial clearance, lighting, and layout reasoning, with transient failover to gemini-3.5-flash-lite.
 */
class SpatialAiInspectorRepository {

    private val systemPrompt = content {
        text(
            """
            You are VoxelScan Spatial Inspector, a senior architectural & 3D spatial engineering analyst.
            You inspect real 3D room scans reconstructed via ARCore Depth & 2 cm voxel point clouds.
            Base every spatial calculation, furniture clearance check, lighting/acoustics note, and renovation
            recommendation strictly on the supplied metric dimensions, volume, floor area, user 3D tape measurements,
            and preview image. Respond concisely with clear markdown sections and exact metric figures.
            """.trimIndent()
        )
    }

    private val primaryHighThinkingModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-carbon",
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig {
                    thinkingLevel = ThinkingLevel.HIGH
                }
            },
            systemInstruction = systemPrompt
        )
    }

    private val fallbackFastModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig {
                    thinkingLevel = ThinkingLevel.MINIMAL
                }
            },
            systemInstruction = systemPrompt
        )
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    suspend fun streamSpatialAnalysis(
        scan: ScanEntity,
        measurements: List<MeasurementPointPair>,
        userQuestion: String,
        previewBitmap: Bitmap?,
        onChunk: (String) -> Unit
    ): String {
        val floorArea = scan.widthMeters * scan.depthMeters
        val volume = floorArea * scan.heightMeters
        val measurementsText = if (measurements.isEmpty()) {
            "None recorded yet."
        } else {
            measurements.joinToString("\n") { m ->
                String.format(
                    Locale.US,
                    "- %s: %.2f m (%.0f cm) from (%.2f, %.2f, %.2f) to (%.2f, %.2f, %.2f)",
                    m.label,
                    m.distanceMeters,
                    m.distanceMeters * 100f,
                    m.start.x, m.start.y, m.start.z,
                    m.end.x, m.end.y, m.end.z
                )
            }
        }

        val promptText = buildString {
            appendLine("3D Scan Telemetry:")
            appendLine("- Room Title: ${scan.title}")
            appendLine(String.format(Locale.US, "- Dimensions (W x D x H): %.2f m x %.2f m x %.2f m", scan.widthMeters, scan.depthMeters, scan.heightMeters))
            appendLine(String.format(Locale.US, "- Estimated Floor Area: %.2f sq m | Volume: %.2f cu m", floorArea, volume))
            appendLine("- Voxel Resolution: ${(scan.voxelSizeMeters * 100f).toInt()} cm | Vertices: ${scan.pointCount} | Surface Triangles: ${scan.triangleCount}")
            appendLine("- Capture Source: ${scan.captureMode}")
            appendLine("- User 3D Measurements:")
            appendLine(measurementsText)
            appendLine()
            appendLine("User Spatial Question:")
            appendLine(userQuestion.trim())
        }

        val requestContent = content {
            if (previewBitmap != null) {
                image(previewBitmap)
            }
            text(promptText)
        }

        return runWithFallback { model ->
            val accumulated = StringBuilder()
            model.generateContentStream(requestContent).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    accumulated.append(delta)
                    onChunk(accumulated.toString())
                }
            }
            accumulated.toString()
        }
    }

    private suspend fun <T> runWithFallback(
        block: suspend (GenerativeModel) -> T
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primaryHighThinkingModel) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary gemini-4-carbon timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary gemini-4-carbon hit transient error; falling back", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallbackFastModel) }
    }
}
