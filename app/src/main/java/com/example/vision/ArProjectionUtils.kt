package com.example.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.opengl.Matrix as GlMatrix
import androidx.compose.ui.geometry.Offset
import com.example.spatial.DetectedPlane3D
import com.example.spatial.DetectionBox2D
import com.example.spatial.PlaneRole
import com.example.spatial.SemanticCategory
import com.example.spatial.SemanticObject3D
import com.example.spatial.Vec3
import com.example.spatial.VisionSource
import com.google.ar.core.DepthPoint
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.Point
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.tan

data class WayfindingTelemetry(
    val distanceMeters: Float,
    val bearingDegrees: Float, // negative = left, positive = right, 0 = straight ahead
    val isInFront: Boolean,
    val directionHint: String
)

object ArProjectionUtils {

    /**
     * Converts an ARCore YUV_420_888 camera Image to an upright RGB Bitmap scaled to maxDim
     * for lightweight ML Kit and free-tier Gemini Vision inference.
     */
    fun yuvImageToBitmap(
        image: Image,
        maxDim: Int = 512,
        rotationDegrees: Int = 90
    ): Bitmap? {
        if (image.format != ImageFormat.YUV_420_888 || image.planes.size < 3) return null
        return try {
            val width = image.width
            val height = image.height
            val nv21 = yuv420888ToNv21(image)
            val yuvImage = YuvImage(nv21, ImageFormat.NV21, width, height, null)
            val out = ByteArrayOutputStream()
            yuvImage.compressToJpeg(Rect(0, 0, width, height), 80, out)
            val jpegBytes = out.toByteArray()
            val decoded = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return null

            val scale = min(1f, maxDim.toFloat() / max(decoded.width, decoded.height).toFloat())
            val matrix = Matrix().apply {
                if (scale < 0.99f) postScale(scale, scale)
                if (rotationDegrees != 0) postRotate(rotationDegrees.toFloat())
            }
            val transformed = Bitmap.createBitmap(
                decoded,
                0,
                0,
                decoded.width,
                decoded.height,
                matrix,
                true
            )
            if (transformed !== decoded) {
                decoded.recycle()
            }
            transformed
        } catch (_: Exception) {
            null
        }
    }

    private fun yuv420888ToNv21(image: Image): ByteArray {
        val width = image.width
        val height = image.height
        val ySize = width * height
        val uvSize = width * height / 4
        val nv21 = ByteArray(ySize + uvSize * 2)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        var outIndex = 0

        if (yPixelStride == 1 && yRowStride == width) {
            yBuffer.get(nv21, 0, ySize)
            outIndex = ySize
        } else {
            for (row in 0 until height) {
                val rowStart = row * yRowStride
                for (col in 0 until width) {
                    nv21[outIndex++] = yBuffer.get(rowStart + col * yPixelStride)
                }
            }
        }

        val chromaHeight = height / 2
        val chromaWidth = width / 2
        val vRowStride = vPlane.rowStride
        val vPixelStride = vPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixelStride = uPlane.pixelStride

        for (row in 0 until chromaHeight) {
            val vRowStart = row * vRowStride
            val uRowStart = row * uRowStride
            for (col in 0 until chromaWidth) {
                nv21[outIndex++] = vBuffer.get(vRowStart + col * vPixelStride)
                nv21[outIndex++] = uBuffer.get(uRowStart + col * uPixelStride)
            }
        }
        return nv21
    }

    /**
     * Projects a 3D world-space coordinate directly onto the AR screen using the live
     * ARCore Camera view & projection matrices so overlays lock accurately onto physical surfaces.
     */
    fun projectWorldPointWithArMatrix(
        world: Vec3,
        viewMatrix: FloatArray,
        projMatrix: FloatArray,
        viewportWidth: Float,
        viewportHeight: Float
    ): Offset? {
        if (viewMatrix.size < 16 || projMatrix.size < 16 || viewportWidth <= 0f || viewportHeight <= 0f) {
            return null
        }
        val vpMatrix = FloatArray(16)
        GlMatrix.multiplyMM(vpMatrix, 0, projMatrix, 0, viewMatrix, 0)

        val worldVec = floatArrayOf(world.x, world.y, world.z, 1f)
        val clipVec = FloatArray(4)
        GlMatrix.multiplyMV(clipVec, 0, vpMatrix, 0, worldVec, 0)

        val w = clipVec[3]
        if (w <= 0.05f) return null

        val ndcX = clipVec[0] / w
        val ndcY = clipVec[1] / w

        val screenX = (ndcX * 0.5f + 0.5f) * viewportWidth
        val screenY = (1f - (ndcY * 0.5f + 0.5f)) * viewportHeight
        return Offset(screenX, screenY)
    }

    /**
     * Computes horizontal wayfinding bearing and metric distance from the camera pose
     * to a 3D semantic target (e.g., Room Exit, Table, or Pencil Box).
     */
    fun computeWayfindingTelemetry(
        cameraPos: Vec3,
        cameraForward: Vec3,
        cameraRight: Vec3,
        target: Vec3
    ): WayfindingTelemetry {
        val delta = target - cameraPos
        val distance = delta.length().coerceAtLeast(0.05f)

        // Horizontal plane vectors (XZ) for intuitive turn-left / turn-right guidance
        val flatDelta = Vec3(delta.x, 0f, delta.z)
        val flatFwd = Vec3(cameraForward.x, 0f, cameraForward.z).normalized()
        val flatRight = Vec3(cameraRight.x, 0f, cameraRight.z).normalized()

        val fwdComp = flatDelta.dot(flatFwd)
        val rightComp = flatDelta.dot(flatRight)
        val bearingRad = atan2(rightComp, fwdComp)
        val bearingDeg = (bearingRad * 180.0 / PI).toFloat()
        val isInFront = abs(bearingDeg) < 55f

        val absDeg = abs(bearingDeg).roundToInt()
        val hint = when {
            absDeg <= 14 -> String.format(Locale.US, "STRAIGHT AHEAD · %.1fm", distance)
            absDeg >= 135 -> String.format(Locale.US, "TURN AROUND · %.1fm", distance)
            bearingDeg > 0f -> String.format(Locale.US, "TURN RIGHT %d° · %.1fm", absDeg, distance)
            else -> String.format(Locale.US, "TURN LEFT %d° · %.1fm", absDeg, distance)
        }

        return WayfindingTelemetry(
            distanceMeters = distance,
            bearingDegrees = bearingDeg,
            isInFront = isInFront,
            directionHint = hint
        )
    }

    /**
     * Converts a 2D normalized detection bounding box into a metric 3D SemanticObject3D
     * using ARCore hitTest (against tracked planes & depth points) with clean raycast fallback.
     */
    fun unprojectBoxTo3D(
        box: DetectionBox2D,
        frame: Frame?,
        viewportWidth: Float,
        viewportHeight: Float,
        detectedPlanes: List<DetectedPlane3D>,
        cameraPos: Vec3,
        cameraForward: Vec3,
        cameraRight: Vec3,
        cameraUp: Vec3
    ): SemanticObject3D {
        val centerNormX = ((box.xmin + box.xmax) * 0.5f).coerceIn(0.05f, 0.95f)
        val centerNormY = ((box.ymin + box.ymax) * 0.5f).coerceIn(0.05f, 0.95f)
        val boxWFrac = (box.xmax - box.xmin).coerceIn(0.05f, 0.95f)
        val boxHFrac = (box.ymax - box.ymin).coerceIn(0.05f, 0.95f)

        var worldCenter: Vec3? = null
        var distanceEstimate = when {
            box.isExit || box.category == SemanticCategory.EXIT -> 2.7f
            box.category == SemanticCategory.DESK_ITEM -> 0.95f
            box.category == SemanticCategory.FURNITURE -> 1.75f
            else -> 1.9f
        }

        // 1. Primary path: Real ARCore hit-test against Plane, DepthPoint, or Point at box center
        if (frame != null && viewportWidth > 10f && viewportHeight > 10f) {
            val px = centerNormX * viewportWidth
            val py = centerNormY * viewportHeight
            try {
                val hits = frame.hitTest(px, py)
                val preferredHit = hits.firstOrNull { hit ->
                    val t = hit.trackable
                    (t is Plane && t.isPoseInPolygon(hit.hitPose)) ||
                        t is DepthPoint ||
                        (t is Point && t.orientationMode == Point.OrientationMode.ESTIMATED_SURFACE_NORMAL)
                } ?: hits.firstOrNull()

                if (preferredHit != null) {
                    val pose = preferredHit.hitPose
                    val hitVec = Vec3(pose.tx(), pose.ty(), pose.tz())
                    val dist = cameraPos.distanceTo(hitVec)
                    if (dist in 0.25f..9.0f) {
                        worldCenter = hitVec
                        distanceEstimate = dist
                    }
                }
            } catch (_: Exception) {
                // Fall back to ray projection below
            }
        }

        // 2. Fallback: Project ray through camera frustum onto matching plane or estimated depth
        if (worldCenter == null) {
            val ndcX = (centerNormX - 0.5f) * 2f
            val ndcY = (0.5f - centerNormY) * 2f
            val halfFovTan = tan(Math.toRadians(31.0)).toFloat()
            val aspect = if (viewportHeight > 0f) viewportWidth / viewportHeight else 0.56f

            val rayDir = (
                cameraForward +
                    cameraRight * (ndcX * halfFovTan * aspect) +
                    cameraUp * (ndcY * halfFovTan)
                ).normalized()

            // Snap desk items to tabletop plane if available, or exits to vertical wall plane
            val matchingPlane = when {
                box.category == SemanticCategory.DESK_ITEM ->
                    detectedPlanes.firstOrNull { it.role == PlaneRole.TABLE_SURFACE }
                box.isExit || box.category == SemanticCategory.EXIT ->
                    detectedPlanes.firstOrNull { it.role == PlaneRole.WALL }
                else -> null
            }

            if (matchingPlane != null && matchingPlane.role == PlaneRole.TABLE_SURFACE && abs(rayDir.y) > 0.08f) {
                val t = (matchingPlane.center.y - cameraPos.y) / rayDir.y
                if (t in 0.35f..4.0f) {
                    distanceEstimate = t
                    worldCenter = cameraPos + rayDir * t + Vec3(0f, 0.06f, 0f)
                }
            }

            if (worldCenter == null) {
                worldCenter = cameraPos + rayDir * distanceEstimate
            }
        }

        // Estimate metric bounding volume from apparent angular width/height at distance
        val visibleHeightAtDist = 2f * distanceEstimate * tan(Math.toRadians(31.0)).toFloat()
        val aspect = if (viewportHeight > 0f) viewportWidth / viewportHeight else 0.56f
        val visibleWidthAtDist = visibleHeightAtDist * aspect

        val rawW = (boxWFrac * visibleWidthAtDist).coerceIn(0.12f, 2.6f)
        val rawH = (boxHFrac * visibleHeightAtDist).coerceIn(0.06f, 2.4f)

        val size = when {
            box.isExit || box.category == SemanticCategory.EXIT -> Vec3(
                x = rawW.coerceIn(0.75f, 1.35f),
                y = rawH.coerceIn(1.85f, 2.25f),
                z = 0.18f
            )
            box.category == SemanticCategory.DESK_ITEM -> Vec3(
                x = rawW.coerceIn(0.14f, 0.62f),
                y = rawH.coerceIn(0.07f, 0.48f),
                z = rawW.coerceIn(0.10f, 0.42f)
            )
            box.category == SemanticCategory.FURNITURE -> Vec3(
                x = rawW.coerceIn(0.55f, 2.20f),
                y = rawH.coerceIn(0.45f, 1.40f),
                z = (rawW * 0.65f).coerceIn(0.45f, 1.25f)
            )
            else -> Vec3(
                x = rawW.coerceIn(0.25f, 1.80f),
                y = rawH.coerceIn(0.25f, 1.80f),
                z = (rawW * 0.6f).coerceIn(0.20f, 1.20f)
            )
        }

        return SemanticObject3D(
            id = "obj_${UUID.randomUUID().toString().replace("-", "").take(10)}",
            label = box.label.trim().ifBlank { "Object" }.take(64),
            category = if (box.isExit) SemanticCategory.EXIT else box.category,
            confidence = box.confidence.coerceIn(0.1f, 1f),
            center = worldCenter,
            size = size,
            source = box.source,
            isExit = box.isExit || box.category == SemanticCategory.EXIT
        )
    }

    /**
     * Merges incoming semantic detections into the active 3D scene list without duplicating
     * overlapping boxes, allowing Gemini Vision labels to upgrade coarse ML Kit labels.
     */
    fun mergeSemanticObjects(
        existing: List<SemanticObject3D>,
        incoming: List<SemanticObject3D>,
        maxObjects: Int = 24
    ): List<SemanticObject3D> {
        val merged = existing.toMutableList()
        for (candidate in incoming) {
            val mergeRadius = if (candidate.category == SemanticCategory.DESK_ITEM) 0.24f else 0.55f
            val matchIdx = merged.indexOfFirst { current ->
                val sameClassOrUpgrade = current.category == candidate.category ||
                    current.source == VisionSource.ML_KIT ||
                    current.label.equals(candidate.label, ignoreCase = true)
                sameClassOrUpgrade && current.center.distanceTo(candidate.center) <= mergeRadius
            }

            if (matchIdx >= 0) {
                val prev = merged[matchIdx]
                // Never let coarse ML Kit overwrite a rich Gemini Vision label
                if (prev.source == VisionSource.GEMINI_VISION && candidate.source == VisionSource.ML_KIT) {
                    continue
                }
                merged[matchIdx] = candidate.copy(
                    id = prev.id,
                    center = Vec3(
                        (prev.center.x * 0.35f + candidate.center.x * 0.65f),
                        (prev.center.y * 0.35f + candidate.center.y * 0.65f),
                        (prev.center.z * 0.35f + candidate.center.z * 0.65f)
                    )
                )
            } else {
                merged.add(candidate)
            }
        }
        return merged
            .sortedWith(
                compareByDescending<SemanticObject3D> { it.isExit }
                    .thenByDescending { it.source == VisionSource.GEMINI_VISION }
                    .thenByDescending { it.confidence }
            )
            .take(maxObjects)
    }

    /**
     * Deterministic semantic objects matching the simulated studio room geometry
     * (used ONLY when Detect Objects is explicitly enabled in Simulation Fallback mode).
     */
    fun simulatedSemanticObjects(): List<SemanticObject3D> = listOf(
        SemanticObject3D(
            id = "sim_exit_door",
            label = "Room Exit Door",
            category = SemanticCategory.EXIT,
            confidence = 0.96f,
            center = Vec3(2.35f, 1.05f, 0.60f),
            size = Vec3(0.24f, 2.10f, 0.96f),
            source = VisionSource.GEMINI_VISION,
            isExit = true
        ),
        SemanticObject3D(
            id = "sim_desk_table",
            label = "Workstation Table / Desk",
            category = SemanticCategory.FURNITURE,
            confidence = 0.94f,
            center = Vec3(-1.30f, 0.39f, -1.25f),
            size = Vec3(1.50f, 0.78f, 0.80f),
            source = VisionSource.GEMINI_VISION,
            isExit = false
        ),
        SemanticObject3D(
            id = "sim_desktop_monitor",
            label = "Desktop Monitor",
            category = SemanticCategory.DESK_ITEM,
            confidence = 0.93f,
            center = Vec3(-1.40f, 1.04f, -1.44f),
            size = Vec3(0.62f, 0.42f, 0.16f),
            source = VisionSource.GEMINI_VISION,
            isExit = false
        ),
        SemanticObject3D(
            id = "sim_pencil_box",
            label = "Pencil Box",
            category = SemanticCategory.DESK_ITEM,
            confidence = 0.91f,
            center = Vec3(-0.83f, 0.82f, -1.16f),
            size = Vec3(0.22f, 0.08f, 0.12f),
            source = VisionSource.GEMINI_VISION,
            isExit = false
        ),
        SemanticObject3D(
            id = "sim_office_chair",
            label = "Office Chair",
            category = SemanticCategory.FURNITURE,
            confidence = 0.89f,
            center = Vec3(-1.30f, 0.49f, -0.46f),
            size = Vec3(0.56f, 0.98f, 0.56f),
            source = VisionSource.ML_KIT,
            isExit = false
        ),
        SemanticObject3D(
            id = "sim_lounge_sofa",
            label = "Studio Sofa",
            category = SemanticCategory.FURNITURE,
            confidence = 0.92f,
            center = Vec3(0.75f, 0.44f, -1.40f),
            size = Vec3(1.80f, 0.88f, 0.84f),
            source = VisionSource.ML_KIT,
            isExit = false
        )
    )
}
