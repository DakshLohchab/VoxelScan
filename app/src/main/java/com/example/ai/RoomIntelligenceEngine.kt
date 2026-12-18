package com.example.ai

import android.graphics.Bitmap
import android.util.Log
import com.example.spatial.GeminiRoomAudit
import com.example.spatial.LiveScannerMeasurement
import com.example.spatial.RoomCoverageState
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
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
import org.json.JSONObject
import java.util.Locale

private const val ROOM_AI_TAG = "RoomIntelligenceEngine"
private const val PRIMARY_AUDIT_TIMEOUT_MS = 25_000L
private const val FALLBACK_AUDIT_TIMEOUT_MS = 35_000L

private val ROOM_TRANSIENT_HTTP_REGEX = Regex("\\b(?:429|503|504)\\b")
private val ROOM_NON_TRANSIENT_HTTP_REGEX = Regex("\\b(?:400|401|403)\\b")
private val ROOM_TRANSIENT_PHRASES = listOf(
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
 * Free-tier on-phone Gemini Room Intelligence Engine powered by Firebase AI Logic (`Firebase.ai`)
 * and App Check (no billing and no API key required).
 *
 * Uses `gemini-4-hydrogen` (`ThinkingLevel.LOW`) with automatic transient failover to
 * `gemini-3.5-flash-lite` (`ThinkingLevel.MINIMAL`) to inspect real multi-angle room photos,
 * deliver an honest full-3D feasibility audit, pinpoint missing walls/corners, and estimate
 * metric room dimensions (width x depth x height) to calibrate the CameraX+IMU 3D room envelope.
 */
class RoomIntelligenceEngine {

    private val roomAuditSchema = Schema.obj(
        properties = mapOf(
            "canBuildFull3D" to Schema.boolean("True only if the photos and telemetry genuinely cover enough walls, corners, and floor for a complete 3D room model."),
            "aiReadinessPercent" to Schema.integer("Honest 0..100 score representing how complete the captured room coverage is."),
            "roomType" to Schema.string("Short room classification such as Bedroom, Study Room, Living Room, Office, or Kitchen."),
            "estimatedWidthMeters" to Schema.double("Estimated room width in meters (typical 2.2 to 8.0m) inferred from door frames (~2.05m tall), furniture, and perspective."),
            "estimatedDepthMeters" to Schema.double("Estimated room depth/length in meters (typical 2.2 to 8.0m)."),
            "estimatedHeightMeters" to Schema.double("Estimated ceiling height in meters (typical 2.3 to 3.6m)."),
            "missingAreas" to Schema.array(
                items = Schema.string(),
                description = "Up to 4 concrete unscanned areas or blind spots visible from the coverage gaps."
            ),
            "detectedFixtures" to Schema.array(
                items = Schema.string(),
                description = "Up to 6 major visible features such as pink walls, wooden door, bed, desk, window, closet."
            ),
            "nextScanTip" to Schema.string("One concise, actionable instruction telling the user exactly where to aim next."),
            "verdictSummary" to Schema.string("One honest 1-2 sentence assessment of whether this data can produce a full 3D room model.")
        )
    )

    private fun buildConfig(level: ThinkingLevel) = generationConfig {
        responseMimeType = "application/json"
        responseSchema = roomAuditSchema
        maxOutputTokens = 4096
        thinkingConfig = thinkingConfig {
            thinkingLevel = level
        }
    }

    private val primaryModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = buildConfig(ThinkingLevel.LOW)
        )
    }

    private val fallbackModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = buildConfig(ThinkingLevel.MINIMAL)
        )
    }

    suspend fun auditRoomScan(
        photos: List<Bitmap>,
        coverage: RoomCoverageState,
        photoCount: Int,
        triangleCount: Int,
        measurements: List<LiveScannerMeasurement>
    ): Result<GeminiRoomAudit> {
        if (photos.isEmpty()) {
            return Result.failure(IllegalStateException("Capture at least one room photo before running AI Check."))
        }

        val measureText = if (measurements.isEmpty()) {
            "None recorded yet."
        } else {
            measurements.joinToString("; ") { m ->
                val kind = if (m.isHeight) "Height" else "Distance"
                String.format(Locale.US, "%s (%s): %.2fm", m.label, kind, m.valueMeters)
            }
        }

        val attachedPhotos = photos.filter { !it.isRecycled }.take(5)
        if (attachedPhotos.isEmpty()) {
            return Result.failure(IllegalStateException("Capture at least one valid room photo before running AI Check."))
        }

        val prompt = content {
            attachedPhotos.forEach { bmp -> image(bmp) }
            text(
                """
                You are an honest 3D photogrammetry & spatial reconstruction auditor for an Android room scanner.
                Inspect these ${attachedPhotos.size} real multi-angle photos captured during a live room scan alongside the sensor telemetry below.

                Live Telemetry:
                - Captured Photos: $photoCount (across ${coverage.photoSectorsCovered}/8 horizontal 45-degree sectors)
                - 3D Wall Sectors Covered: ${coverage.wallSectorsCovered}/8
                - Floor Coverage: ${coverage.floorCoveragePercent}% | Vertical Wall Band Coverage: ${coverage.verticalCoveragePercent}%
                - Live 3D Triangles: $triangleCount | Geometric Readiness: ${coverage.coveragePercent}%
                - User Tap-to-Measure Readings: $measureText

                Tasks:
                1. Honestly evaluate whether this data is sufficient to generate a COMPLETE 3D room model (`canBuildFull3D` and `aiReadinessPercent`). Do NOT flatter or inflate the score if walls, corners, or floor views are missing.
                2. Estimate realistic physical room dimensions (`estimatedWidthMeters`, `estimatedDepthMeters`, `estimatedHeightMeters`) using visual cues like standard doors (~2.05m tall), beds, desks, outlets, windows, and any user tap-to-measure values above.
                3. List specific `missingAreas`, `detectedFixtures`, a concrete `nextScanTip`, and a clear `verdictSummary`.
                """.trimIndent()
            )
        }

        return try {
            val rawJson = runWithFallback { model ->
                val sb = StringBuilder()
                model.generateContentStream(prompt).collect { chunk ->
                    val piece = chunk.text
                    if (!piece.isNullOrEmpty()) {
                        sb.append(piece)
                    }
                }
                sb.toString()
            }
            if (rawJson.isBlank()) {
                return Result.failure(IllegalStateException("Gemini returned an empty audit response."))
            }
            Result.success(parseAuditJson(rawJson))
        } catch (e: TimeoutCancellationException) {
            Log.e(ROOM_AI_TAG, "Gemini room audit timed out after fallback", e)
            Result.failure(IllegalStateException("AI readiness check timed out. Try again with a steady connection."))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(ROOM_AI_TAG, "Gemini room audit failed", e)
            Result.failure(e)
        }
    }

    private fun parseAuditJson(jsonText: String): GeminiRoomAudit {
        val cleaned = jsonText.trim()
            .replace(Regex("^```(?:json|JSON)?\\s*"), "")
            .replace(Regex("\\s*```$"), "")
            .trim()
        val root = JSONObject(cleaned)
        val missingArr = root.optJSONArray("missingAreas")
        val missing = buildList {
            if (missingArr != null) {
                for (i in 0 until missingArr.length()) {
                    val s = missingArr.optString(i, "").trim()
                    if (s.isNotEmpty()) add(s)
                }
            }
        }
        val fixtureArr = root.optJSONArray("detectedFixtures")
        val fixtures = buildList {
            if (fixtureArr != null) {
                for (i in 0 until fixtureArr.length()) {
                    val s = fixtureArr.optString(i, "").trim()
                    if (s.isNotEmpty()) add(s)
                }
            }
        }
        return GeminiRoomAudit(
            canBuildFull3D = root.optBoolean("canBuildFull3D", false),
            aiReadinessPercent = root.optInt("aiReadinessPercent", 50).coerceIn(0, 100),
            roomType = root.optString("roomType", "Room").trim().ifBlank { "Room" },
            estimatedWidthMeters = root.optDouble("estimatedWidthMeters", 4.0).toFloat().coerceIn(2.0f, 10.0f),
            estimatedDepthMeters = root.optDouble("estimatedDepthMeters", 3.8).toFloat().coerceIn(2.0f, 10.0f),
            estimatedHeightMeters = root.optDouble("estimatedHeightMeters", 2.65).toFloat().coerceIn(2.0f, 4.5f),
            missingAreas = missing,
            detectedFixtures = fixtures,
            nextScanTip = root.optString("nextScanTip", "Pan slowly across remaining walls and corners.").trim(),
            verdictSummary = root.optString("verdictSummary", "Keep scanning all walls and floor for a complete 3D model.").trim()
        )
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) return true
        if (e is ServerException) {
            val msg = e.message.orEmpty().lowercase()
            if ("app check" in msg || ROOM_NON_TRANSIENT_HTTP_REGEX.containsMatchIn(msg)) return false
            return ROOM_TRANSIENT_HTTP_REGEX.containsMatchIn(msg) ||
                ROOM_TRANSIENT_PHRASES.any { it in msg }
        }
        return false
    }

    private suspend fun <T> runWithFallback(block: suspend (GenerativeModel) -> T): T {
        try {
            return withTimeout(PRIMARY_AUDIT_TIMEOUT_MS) { block(primaryModel) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(ROOM_AI_TAG, "Primary gemini-4-hydrogen timed out; falling back to gemini-3.5-flash-lite", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) throw e
            Log.w(ROOM_AI_TAG, "Primary gemini-4-hydrogen hit transient error; falling back", e)
        }
        return withTimeout(FALLBACK_AUDIT_TIMEOUT_MS) { block(fallbackModel) }
    }
}
