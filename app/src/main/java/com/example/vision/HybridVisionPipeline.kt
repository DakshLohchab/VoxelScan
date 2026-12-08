package com.example.vision

import android.graphics.Bitmap
import android.util.Log
import com.example.spatial.DetectionBox2D
import com.example.spatial.SemanticCategory
import com.example.spatial.VisionSource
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
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.ObjectDetector
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

private const val VISION_TAG = "HybridVisionPipeline"
private const val PRIMARY_VISION_TIMEOUT_MS = 25_000L
private const val FALLBACK_VISION_TIMEOUT_MS = 35_000L

private val TRANSIENT_HTTP_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_PHRASES = listOf(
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
 * Zero-cost Hybrid Computer Vision Pipeline:
 * 1. Layer 1 (On-Device ML Kit Object Detection): 100% free & offline live multi-object tracker.
 * 2. Layer 2 (Free-Tier Gemini Vision via Firebase AI Logic): On-demand deep semantic pass
 *    using gemini-4-hydrogen (ThinkingLevel.LOW) with automatic failover to gemini-3.5-flash-lite
 *    (ThinkingLevel.MINIMAL) — both require zero billing — to identify desks/tables, desktop monitors,
 *    small desk items (pencil boxes, mugs, keyboards), and room exits/doors with structured JSON boxes.
 */
class HybridVisionPipeline {

    private val mlKitDetector: ObjectDetector by lazy {
        val options = ObjectDetectorOptions.Builder()
            .setDetectorMode(ObjectDetectorOptions.STREAM_MODE)
            .enableMultipleObjects()
            .enableClassification()
            .build()
        ObjectDetection.getClient(options)
    }

    private val semanticObjectsSchema = Schema.obj(
        mapOf(
            "objects" to Schema.array(
                Schema.obj(
                    mapOf(
                        "label" to Schema.string("Specific object name, e.g. 'Computer Desk', 'Desktop Monitor', 'Pencil Box', 'Room Exit Door'."),
                        "category" to Schema.enumeration(
                            listOf("EXIT", "FURNITURE", "DESK_ITEM", "STRUCTURE", "OTHER")
                        ),
                        "confidence" to Schema.double("Detection confidence between 0.0 and 1.0."),
                        "isExit" to Schema.boolean("True if this is a room exit, doorway, open passage, or corridor leading out."),
                        "ymin" to Schema.integer("Top edge in normalized 0..1000 image coordinates."),
                        "xmin" to Schema.integer("Left edge in normalized 0..1000 image coordinates."),
                        "ymax" to Schema.integer("Bottom edge in normalized 0..1000 image coordinates."),
                        "xmax" to Schema.integer("Right edge in normalized 0..1000 image coordinates.")
                    )
                )
            )
        )
    )

    private val primaryVisionModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = generationConfig {
                maxOutputTokens = 4096
                responseMimeType = "application/json"
                responseSchema = semanticObjectsSchema
                thinkingConfig = thinkingConfig {
                    // gemini-4-hydrogen requires LOW (MINIMAL returns HTTP 400)
                    thinkingLevel = ThinkingLevel.LOW
                }
            }
        )
    }

    private val fallbackVisionModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = generationConfig {
                maxOutputTokens = 4096
                responseMimeType = "application/json"
                responseSchema = semanticObjectsSchema
                thinkingConfig = thinkingConfig {
                    thinkingLevel = ThinkingLevel.MINIMAL
                }
            }
        )
    }

    /**
     * Fast, free, 100% on-device ML Kit multi-object tracking.
     * Runs only when the user explicitly toggles Detect Objects ON.
     */
    suspend fun detectFastOnDevice(bitmap: Bitmap): List<DetectionBox2D> {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return emptyList()
        return try {
            val image = InputImage.fromBitmap(bitmap, 0)
            val detected = mlKitDetector.process(image).await()
            val imgW = bitmap.width.toFloat()
            val imgH = bitmap.height.toFloat()

            detected.mapNotNull { obj ->
                val rect = obj.boundingBox
                val xmin = (rect.left / imgW).coerceIn(0f, 1f)
                val ymin = (rect.top / imgH).coerceIn(0f, 1f)
                val xmax = (rect.right / imgW).coerceIn(0f, 1f)
                val ymax = (rect.bottom / imgH).coerceIn(0f, 1f)
                if ((xmax - xmin) < 0.04f || (ymax - ymin) < 0.04f) return@mapNotNull null

                val topLabel = obj.labels.maxByOrNull { it.confidence }
                val rawText = topLabel?.text ?: "Object"
                val confidence = topLabel?.confidence ?: 0.55f

                val areaFrac = (xmax - xmin) * (ymax - ymin)
                val (mappedLabel, category) = when {
                    rawText.equals("Home good", ignoreCase = true) && areaFrac > 0.14f ->
                        "Table / Furniture" to SemanticCategory.FURNITURE
                    rawText.equals("Home good", ignoreCase = true) ->
                        "Desk Item" to SemanticCategory.DESK_ITEM
                    rawText.equals("Fashion good", ignoreCase = true) ->
                        "Personal Item" to SemanticCategory.DESK_ITEM
                    rawText.equals("Place", ignoreCase = true) ->
                        "Room Feature" to SemanticCategory.STRUCTURE
                    else -> rawText to if (areaFrac > 0.16f) SemanticCategory.FURNITURE else SemanticCategory.OTHER
                }

                DetectionBox2D(
                    label = mappedLabel,
                    category = category,
                    confidence = confidence,
                    ymin = ymin,
                    xmin = xmin,
                    ymax = ymax,
                    xmax = xmax,
                    isExit = false,
                    source = VisionSource.ML_KIT
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(VISION_TAG, "ML Kit on-device detection failed", e)
            emptyList()
        }
    }

    /**
     * On-demand free-tier Gemini Vision semantic identification.
     * Detects tables/desks, desktop monitors, small desk items (pencil boxes, mugs, keyboards),
     * and room exits/doors with tight normalized 0..1 bounding boxes.
     */
    suspend fun identifyDeepSemanticObjects(bitmap: Bitmap): Result<List<DetectionBox2D>> {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return Result.success(emptyList())
        }
        val prompt = content {
            image(bitmap)
            text(
                """
                Analyze this indoor camera frame for 3D AR spatial mapping.
                Identify up to 12 clearly visible objects with tight bounding boxes in 0..1000 coordinates (ymin, xmin, ymax, xmax).
                Prioritize:
                1. Room exits, closed or open doors, doorways, or hallways leading out of the room (set category="EXIT" and isExit=true).
                2. Tables, computer desks, workstations, chairs, sofas, beds, shelves (category="FURNITURE").
                3. Small items resting on tables/desks such as pencil boxes, stationery cases, desktop monitors, laptops, keyboards, mice, notebooks, mugs, lamps (category="DESK_ITEM").
                4. Windows or major walls/columns only if helpful (category="STRUCTURE").
                Use concise, concrete names like "Computer Desk", "Desktop Monitor", "Pencil Box", "Room Exit Door".
                Only report objects genuinely visible in the image.
                """.trimIndent()
            )
        }

        return try {
            val rawJson = runVisionWithFallback { model ->
                val sb = StringBuilder()
                model.generateContentStream(prompt).collect { chunk ->
                    val piece = chunk.text
                    if (!piece.isNullOrEmpty()) {
                        sb.append(piece)
                    }
                }
                sb.toString()
            }
            Result.success(parseStructuredDetections(rawJson))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(VISION_TAG, "Gemini Vision deep identification failed", e)
            Result.failure(e)
        }
    }

    private fun parseStructuredDetections(jsonText: String): List<DetectionBox2D> {
        if (jsonText.isBlank()) return emptyList()
        return try {
            val root = JSONObject(jsonText)
            val arr = root.optJSONArray("objects") ?: return emptyList()
            val results = mutableListOf<DetectionBox2D>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val label = item.optString("label", "").trim()
                if (label.isEmpty()) continue

                val category = SemanticCategory.fromRaw(item.optString("category", "OTHER"))
                val isExit = item.optBoolean("isExit", false) || category == SemanticCategory.EXIT
                val confidence = item.optDouble("confidence", 0.8).toFloat().coerceIn(0.1f, 1f)

                val ymin = (item.optDouble("ymin", 0.0) / 1000.0).toFloat().coerceIn(0f, 1f)
                val xmin = (item.optDouble("xmin", 0.0) / 1000.0).toFloat().coerceIn(0f, 1f)
                val ymax = (item.optDouble("ymax", 0.0) / 1000.0).toFloat().coerceIn(0f, 1f)
                val xmax = (item.optDouble("xmax", 0.0) / 1000.0).toFloat().coerceIn(0f, 1f)

                if (xmax - xmin < 0.02f || ymax - ymin < 0.02f) continue

                results.add(
                    DetectionBox2D(
                        label = label,
                        category = if (isExit) SemanticCategory.EXIT else category,
                        confidence = confidence,
                        ymin = minOf(ymin, ymax),
                        xmin = minOf(xmin, xmax),
                        ymax = maxOf(ymin, ymax),
                        xmax = maxOf(xmin, xmax),
                        isExit = isExit,
                        source = VisionSource.GEMINI_VISION
                    )
                )
            }
            results
        } catch (e: Exception) {
            Log.w(VISION_TAG, "Could not parse vision JSON response", e)
            emptyList()
        }
    }

    private fun isTransientFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) return true
        if (e is ServerException) {
            val msg = e.message.orEmpty().lowercase()
            if ("app check" in msg || NON_TRANSIENT_HTTP_REGEX.containsMatchIn(msg)) return false
            return TRANSIENT_HTTP_REGEX.containsMatchIn(msg) ||
                TRANSIENT_PHRASES.any { it in msg }
        }
        return false
    }

    private suspend fun <T> runVisionWithFallback(block: suspend (GenerativeModel) -> T): T {
        try {
            return withTimeout(PRIMARY_VISION_TIMEOUT_MS) { block(primaryVisionModel) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(VISION_TAG, "Primary gemini-4-hydrogen timed out; falling back to gemini-3.5-flash-lite", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientFailure(e)) throw e
            Log.w(VISION_TAG, "Primary gemini-4-hydrogen hit transient error; falling back", e)
        }
        return withTimeout(FALLBACK_VISION_TIMEOUT_MS) { block(fallbackVisionModel) }
    }

    fun close() {
        try {
            mlKitDetector.close()
        } catch (_: Exception) {
        }
    }
}
