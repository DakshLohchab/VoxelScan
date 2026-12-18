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

data class CameraColorImage(val width: Int, val height: Int, val pixels: IntArray)

/** UVs are indexed by triangle corner since adjoining triangles can use different photos. */
data class ScanPhotoTexture(val cornerUv: FloatArray, val png: ByteArray)

data class GpuMeshSnapshot(
    val positions: FloatArray,
    val normals: FloatArray,
    val colors: FloatArray,
    val indices: IntArray,
    val vertexCount: Int,
    val triangleCount: Int,
    val bounds: BoundingBox3D,
    val version: Long,
    val photoTexture: ScanPhotoTexture? = null
) {
    val isEmpty: Boolean get() = vertexCount == 0 || triangleCount == 0

    companion object {
        val EMPTY = GpuMeshSnapshot(
            positions = FloatArray(0),
            normals = FloatArray(0),
            colors = FloatArray(0),
            indices = IntArray(0),
            vertexCount = 0,
            triangleCount = 0,
            bounds = BoundingBox3D.EMPTY,
            version = 0L
        )
    }
}

data class ReconstructedModel(
    val points: List<Point3D>,
    val faces: List<TriangleFace>,
    val bounds: BoundingBox3D,
    val normals: List<Vec3> = emptyList()
) {
    /**
     * Converts this model into packed GPU arrays with area-weighted smooth vertex normals
     * so both newly built TSDF meshes and legacy .ply files render with smooth Z-buffered lighting.
     */
    fun toGpuMeshSnapshot(version: Long = 1L): GpuMeshSnapshot {
        val vCount = points.size
        if (vCount == 0) return GpuMeshSnapshot.EMPTY
        val positions = FloatArray(vCount * 3)
        val colors = FloatArray(vCount * 3)
        val normAccum = FloatArray(vCount * 3)

        for (i in 0 until vCount) {
            val p = points[i]
            val off = i * 3
            positions[off] = p.x
            positions[off + 1] = p.y
            positions[off + 2] = p.z
            colors[off] = p.r / 255f
            colors[off + 1] = p.g / 255f
            colors[off + 2] = p.b / 255f
        }

        val validFaces = ArrayList<TriangleFace>(faces.size)
        for (f in faces) {
            if (f.i0 in 0 until vCount && f.i1 in 0 until vCount && f.i2 in 0 until vCount &&
                f.i0 != f.i1 && f.i1 != f.i2 && f.i0 != f.i2
            ) {
                validFaces.add(f)
            }
        }

        val indices = IntArray(validFaces.size * 3)
        val hasPrecomputedNormals = normals.size == vCount
        if (hasPrecomputedNormals) {
            for (i in 0 until vCount) {
                val n = normals[i]
                val off = i * 3
                normAccum[off] = n.x
                normAccum[off + 1] = n.y
                normAccum[off + 2] = n.z
            }
            for (fi in validFaces.indices) {
                val f = validFaces[fi]
                val base = fi * 3
                indices[base] = f.i0
                indices[base + 1] = f.i1
                indices[base + 2] = f.i2
            }
        } else {
            for (fi in validFaces.indices) {
                val f = validFaces[fi]
                val base = fi * 3
                indices[base] = f.i0
                indices[base + 1] = f.i1
                indices[base + 2] = f.i2

                val o0 = f.i0 * 3
                val o1 = f.i1 * 3
                val o2 = f.i2 * 3
                val ax = positions[o1] - positions[o0]
                val ay = positions[o1 + 1] - positions[o0 + 1]
                val az = positions[o1 + 2] - positions[o0 + 2]
                val bx = positions[o2] - positions[o0]
                val by = positions[o2 + 1] - positions[o0 + 1]
                val bz = positions[o2 + 2] - positions[o0 + 2]
                // Area-weighted face normal (cross product without normalizing first)
                val nx = ay * bz - az * by
                val ny = az * bx - ax * bz
                val nz = ax * by - ay * bx
                normAccum[o0] += nx; normAccum[o0 + 1] += ny; normAccum[o0 + 2] += nz
                normAccum[o1] += nx; normAccum[o1 + 1] += ny; normAccum[o1 + 2] += nz
                normAccum[o2] += nx; normAccum[o2 + 1] += ny; normAccum[o2 + 2] += nz
            }
            for (i in 0 until vCount) {
                val off = i * 3
                val nx = normAccum[off]
                val ny = normAccum[off + 1]
                val nz = normAccum[off + 2]
                val len = sqrt(nx * nx + ny * ny + nz * nz)
                if (len > 1e-6f) {
                    normAccum[off] = nx / len
                    normAccum[off + 1] = ny / len
                    normAccum[off + 2] = nz / len
                } else {
                    normAccum[off] = 0f
                    normAccum[off + 1] = 1f
                    normAccum[off + 2] = 0f
                }
            }
        }

        return GpuMeshSnapshot(
            positions = positions,
            normals = normAccum,
            colors = colors,
            indices = indices,
            vertexCount = vCount,
            triangleCount = validFaces.size,
            bounds = bounds,
            version = version
        )
    }
}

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
    CAMERAX_IMU_MVS,
    SIMULATION_FALLBACK;

    companion object {
        fun fromRaw(raw: String?): CaptureMode =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: CAMERAX_IMU_MVS
    }
}

enum class DepthSourceMode {
    ARCORE_DEPTH,
    MONOCULAR_SGM,
    CAMERAX_IMU_MVS,
    SIMULATION
}

enum class LiveMeshOverlayMode {
    SHADED,
    WIREFRAME,
    OFF
}

enum class RenderMode {
    PHOTO_TEXTURED,
    SHADED_SURFACE,
    CLAY_SURFACE,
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

enum class LiveMeasureToolMode {
    OFF,
    DISTANCE,
    HEIGHT
}

data class LiveScannerMeasurement(
    val id: String,
    val isHeight: Boolean,
    val start: Vec3,
    val end: Vec3,
    val valueMeters: Float,
    val label: String
)

enum class ReadinessVerdict {
    INSUFFICIENT,
    PARTIAL,
    READY_FULL_3D
}

/**
 * Honest 5-axis 3D reconstruction readiness telemetry computed from actual captured voxels,
 * 360° angular photo distribution, floor continuity, vertical wall height, and pose stability.
 */
data class RoomCoverageState(
    val floorReady: Boolean = false,
    val wallsReady: Boolean = false,
    val surfacesReady: Boolean = false,
    val densityReady: Boolean = false,
    val photoCoverageReady: Boolean = false,
    val wallSectorsCovered: Int = 0,          // out of 8 radial 45° sectors with BOTH geometry + photos
    val photoSectorsCovered: Int = 0,         // out of 8 radial 45° sectors with real captured photos
    val sectorMask: Int = 0,                  // bitmask of 8 sectors (bit i = 45° sector around room center)
    val floorCoveragePercent: Int = 0,        // 0..100 actual observed floor coverage
    val verticalCoveragePercent: Int = 0,     // 0..100 lower + upper wall band coverage
    val photoReadinessPercent: Int = 0,       // 0..100 multi-angle photo coverage readiness
    val poseStabilityPercent: Int = 100,      // 0..100 camera pose/scale consistency
    val coveragePercent: Int = 0,             // Honest composite 0..100 full-3D readiness score
    val verdict: ReadinessVerdict = ReadinessVerdict.INSUFFICIENT,
    val missingSummary: String = "Sweep floor and turn 360° around all walls",
    val guidanceHint: String = "Slowly sweep the floor and lower walls first"
) {
    val isCompleteEnough: Boolean
        get() = verdict == ReadinessVerdict.READY_FULL_3D
}

/**
 * Structured output returned by Free-Tier Gemini Vision (Firebase AI Logic) auditing whether
 * the captured multi-angle room photos are sufficient for a complete 3D room model and
 * estimating physical room dimensions to calibrate CameraX+IMU scale.
 */
data class GeminiRoomAudit(
    val canBuildFull3D: Boolean,
    val aiReadinessPercent: Int,
    val roomType: String,
    val estimatedWidthMeters: Float,
    val estimatedDepthMeters: Float,
    val estimatedHeightMeters: Float,
    val missingAreas: List<String>,
    val detectedFixtures: List<String>,
    val nextScanTip: String,
    val verdictSummary: String
)

/**
 * Configuration for [SurfaceMeshGenerator] Marching Cubes extraction and mesh completion.
 */
data class SurfaceMeshConfig(
    val minCornerWeight: Float = 0.35f,
    val enableGapClosure: Boolean = true,
    val enableFloorWallCompletion: Boolean = true,
    val minIslandTriangles: Int = 18,
    val edgePreservingSmoothIterations: Int = 2,
    val sharpEdgeCosThreshold: Float = 0.65f,
    val maxActiveCubes: Int = 140_000
)

