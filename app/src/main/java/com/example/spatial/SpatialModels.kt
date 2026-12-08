package com.example.spatial

import com.squareup.moshi.JsonClass
import kotlin.math.sqrt

data class Vec3(
    val x: Float,
    val y: Float,
    val z: Float
) {
    operator fun plus(other: Vec3): Vec3 = Vec3(x + other.x, y + other.y, z + other.z)
    operator fun minus(other: Vec3): Vec3 = Vec3(x - other.x, y - other.y, z - other.z)
    operator fun times(scalar: Float): Vec3 = Vec3(x * scalar, y * scalar, z * scalar)

    fun length(): Float = sqrt(x * x + y * y + z * z)

    fun distanceTo(other: Vec3): Float = (this - other).length()

    fun normalized(): Vec3 {
        val len = length()
        return if (len > 1e-6f) Vec3(x / len, y / len, z / len) else Vec3(0f, 0f, 1f)
    }

    fun dot(other: Vec3): Float = x * other.x + y * other.y + z * other.z

    fun cross(other: Vec3): Vec3 = Vec3(
        y * other.z - z * other.y,
        z * other.x - x * other.z,
        x * other.y - y * other.x
    )
}

data class Point3D(
    val x: Float,
    val y: Float,
    val z: Float,
    val r: Int,
    val g: Int,
    val b: Int
) {
    fun toVec3(): Vec3 = Vec3(x, y, z)
}

data class TriangleFace(
    val i0: Int,
    val i1: Int,
    val i2: Int
)

data class BoundingBox3D(
    val minX: Float,
    val minY: Float,
    val minZ: Float,
    val maxX: Float,
    val maxY: Float,
    val maxZ: Float
) {
    val width: Float get() = (maxX - minX).coerceAtLeast(0f)
    val height: Float get() = (maxY - minY).coerceAtLeast(0f)
    val depth: Float get() = (maxZ - minZ).coerceAtLeast(0f)
    val floorAreaSqMeters: Float get() = width * depth
    val volumeCubicMeters: Float get() = width * depth * height
    val center: Vec3
        get() = Vec3(
            (minX + maxX) * 0.5f,
            (minY + maxY) * 0.5f,
            (minZ + maxZ) * 0.5f
        )

    companion object {
        val EMPTY = BoundingBox3D(0f, 0f, 0f, 0f, 0f, 0f)
    }
}

data class ReconstructedModel(
    val points: List<Point3D>,
    val faces: List<TriangleFace>,
    val bounds: BoundingBox3D
)

@JsonClass(generateAdapter = true)
data class CameraPoseRecord(
    val timestampNs: Long,
    val tx: Float,
    val ty: Float,
    val tz: Float,
    val qx: Float,
    val qy: Float,
    val qz: Float,
    val qw: Float,
    val fx: Float,
    val fy: Float,
    val cx: Float,
    val cy: Float
)

@JsonClass(generateAdapter = true)
data class TrajectoryManifest(
    val scanId: String,
    val voxelSizeMeters: Float,
    val pointCount: Int,
    val poses: List<CameraPoseRecord>
)

enum class TrackingHealth {
    INITIALIZING,
    OPTIMAL,
    MOVE_SLOWLY,
    LOW_LIGHT,
    INSUFFICIENT_FEATURES,
    SIMULATION_FALLBACK
}

enum class CaptureMode {
    ARCORE_DEPTH,
    SIMULATION_FALLBACK;

    companion object {
        fun fromRaw(raw: String?): CaptureMode =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: SIMULATION_FALLBACK
    }
}

enum class RenderMode {
    SHADED_SURFACE,
    COLOR_CLOUD,
    WIREFRAME,
    HEIGHT_HEATMAP
}

enum class CameraControlMode {
    ORBIT,
    WALKTHROUGH
}

enum class PlaneRole {
    FLOOR,
    TABLE_SURFACE,
    WALL,
    CEILING
}

data class DetectedPlane3D(
    val id: String,
    val role: PlaneRole,
    val center: Vec3,
    val extentX: Float,
    val extentZ: Float,
    val polygonWorld: List<Vec3>
)

enum class SemanticCategory {
    EXIT,
    FURNITURE,
    DESK_ITEM,
    STRUCTURE,
    OTHER;

    companion object {
        fun fromRaw(raw: String?): SemanticCategory =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: OTHER
    }
}

enum class VisionSource {
    ML_KIT,
    GEMINI_VISION;

    companion object {
        fun fromRaw(raw: String?): VisionSource =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: ML_KIT
    }
}

data class DetectionBox2D(
    val label: String,
    val category: SemanticCategory,
    val confidence: Float,
    val ymin: Float,
    val xmin: Float,
    val ymax: Float,
    val xmax: Float,
    val isExit: Boolean,
    val source: VisionSource
)

data class SemanticObject3D(
    val id: String,
    val label: String,
    val category: SemanticCategory,
    val confidence: Float,
    val center: Vec3,
    val size: Vec3,
    val source: VisionSource,
    val isExit: Boolean
)

data class MeasurementPointPair(
    val id: String,
    val label: String,
    val start: Vec3,
    val end: Vec3,
    val distanceMeters: Float
)
