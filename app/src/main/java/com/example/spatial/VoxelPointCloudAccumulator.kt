package com.example.spatial

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.media.Image
import com.google.ar.core.CameraIntrinsics
import com.google.ar.core.Plane
import com.google.ar.core.PointCloud
import com.google.ar.core.Pose
import com.google.ar.core.TrackingState
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.FileWriter
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * SpatialMapper / VoxelPointCloudAccumulator:
 * Fuses ARCore 16-bit depth frames with edge-aware 2D depth-grid triangulation,
 * ARCore horizontal/vertical Plane polygons (floors, tabletops, walls), and
 * fallback feature PointCloud samples into a coherent shaded 3D mesh (.ply).
 */
class VoxelPointCloudAccumulator(
    val voxelSizeMeters: Float = 0.02f,
    private val maxVoxels: Int = 75_000,
    private val maxTriangles: Int = 48_000
) {
    private data class VoxelCell(
        var sumX: Float,
        var sumY: Float,
        var sumZ: Float,
        var sumR: Int,
        var sumG: Int,
        var sumB: Int,
        var count: Int
    ) {
        fun toPoint3D(): Point3D {
            val inv = 1f / count.coerceAtLeast(1)
            return Point3D(
                x = sumX * inv,
                y = sumY * inv,
                z = sumZ * inv,
                r = (sumR / count.coerceAtLeast(1)).coerceIn(0, 255),
                g = (sumG / count.coerceAtLeast(1)).coerceIn(0, 255),
                b = (sumB / count.coerceAtLeast(1)).coerceIn(0, 255)
            )
        }
    }

    private data class VoxelTriangleKey(
        val k0: Long,
        val k1: Long,
        val k2: Long
    )

    data class BuildResult(
        val plyFile: File,
        val posesFile: File,
        val thumbnailFile: File,
        val pointCount: Int,
        val triangleCount: Int,
        val bounds: BoundingBox3D
    )

    private val lock = Any()
    private val voxels = HashMap<Long, VoxelCell>(16_384)
    private val surfaceTriangles = LinkedHashSet<VoxelTriangleKey>(16_384)
    private val poseHistory = ArrayList<CameraPoseRecord>(256)
    private val recentOverlayPoints = ArrayDeque<Point3D>(900)
    private val latestPlanes = LinkedHashMap<Int, DetectedPlane3D>()

    fun pointCount(): Int = synchronized(lock) { voxels.size }

    fun triangleCount(): Int = synchronized(lock) { surfaceTriangles.size }

    fun poseCount(): Int = synchronized(lock) { poseHistory.size }

    fun snapshotOverlayPoints(limit: Int = 600): List<Point3D> = synchronized(lock) {
        if (recentOverlayPoints.size <= limit) recentOverlayPoints.toList()
        else recentOverlayPoints.takeLast(limit)
    }

    fun snapshotDetectedPlanes(): List<DetectedPlane3D> = synchronized(lock) {
        latestPlanes.values.toList()
    }

    fun clear() = synchronized(lock) {
        voxels.clear()
        surfaceTriangles.clear()
        poseHistory.clear()
        recentOverlayPoints.clear()
        latestPlanes.clear()
    }

    /**
     * Extracts coherent solid surfaces (Floors, Tabletops/Desks, Walls) directly from ARCore tracked
     * Plane polygons so real physical furniture and room structure immediately form solid shaded surfaces.
     */
    fun ingestArCorePlanes(planes: Collection<Plane>, recordIntoMesh: Boolean): List<DetectedPlane3D> {
        val activePlanes = planes.filter {
            it.trackingState == TrackingState.TRACKING && it.subsumedBy == null
        }
        if (activePlanes.isEmpty()) return snapshotDetectedPlanes()

        // Estimate lowest horizontal plane as floor reference elevation
        val floorY = activePlanes
            .filter { it.type == Plane.Type.HORIZONTAL_UPWARD_FACING }
            .minOfOrNull { it.centerPose.ty() }
            ?: 0f

        val extracted = ArrayList<DetectedPlane3D>(activePlanes.size)
        val localPt = FloatArray(3)
        val worldPt = FloatArray(3)

        for (plane in activePlanes) {
            val pose = plane.centerPose
            val center = Vec3(pose.tx(), pose.ty(), pose.tz())
            val role = when (plane.type) {
                Plane.Type.VERTICAL -> PlaneRole.WALL
                Plane.Type.HORIZONTAL_DOWNWARD_FACING -> PlaneRole.CEILING
                Plane.Type.HORIZONTAL_UPWARD_FACING -> {
                    val heightAboveFloor = center.y - floorY
                    if (heightAboveFloor in 0.38f..1.35f) PlaneRole.TABLE_SURFACE else PlaneRole.FLOOR
                }
            }

            val polyBuf = plane.polygon
            polyBuf.rewind()
            val vertexCount = polyBuf.limit() / 2
            val worldPoly = ArrayList<Vec3>(vertexCount)
            for (i in 0 until vertexCount) {
                localPt[0] = polyBuf.get(i * 2)
                localPt[1] = 0f
                localPt[2] = polyBuf.get(i * 2 + 1)
                pose.transformPoint(localPt, 0, worldPt, 0)
                worldPoly.add(Vec3(worldPt[0], worldPt[1], worldPt[2]))
            }

            val detected = DetectedPlane3D(
                id = "plane_${System.identityHashCode(plane)}",
                role = role,
                center = center,
                extentX = plane.extentX,
                extentZ = plane.extentZ,
                polygonWorld = worldPoly
            )
            extracted.add(detected)
            synchronized(lock) {
                latestPlanes[System.identityHashCode(plane)] = detected
            }

            // Fuse plane polygon fan into solid shaded mesh while actively scanning
            if (recordIntoMesh && worldPoly.size >= 3) {
                val (pr, pg, pb) = when (role) {
                    PlaneRole.FLOOR -> Triple(96, 112, 128)
                    PlaneRole.TABLE_SURFACE -> Triple(156, 124, 92)
                    PlaneRole.WALL -> Triple(168, 178, 192)
                    PlaneRole.CEILING -> Triple(192, 200, 212)
                }
                val centerKey = addWorldPoint(center.x, center.y, center.z, pr, pg, pb)
                if (centerKey != null) {
                    val rimKeys = worldPoly.mapNotNull { v ->
                        addWorldPoint(v.x, v.y, v.z, pr, pg, pb)
                    }
                    if (rimKeys.size >= 3) {
                        for (i in rimKeys.indices) {
                            val kA = rimKeys[i]
                            val kB = rimKeys[(i + 1) % rimKeys.size]
                            addSurfaceTriangle(centerKey, kA, kB)
                        }
                    }
                }
            }
        }
        return extracted
    }

    /**
     * Fallback ARCore PointCloud ingestion for frames while 16-bit Depth API is still warming up.
     */
    fun ingestArCoreFeaturePointCloud(pointCloud: PointCloud) {
        val buf = pointCloud.points
        buf.rewind()
        while (buf.remaining() >= 4) {
            val x = buf.get()
            val y = buf.get()
            val z = buf.get()
            val confidence = buf.get()
            if (confidence >= 0.35f) {
                addWorldPoint(x, y, z, 65, 210, 238)
            }
        }
    }

    /**
     * Ingests a real ARCore 16-bit depth frame paired with camera Pose, CameraIntrinsics,
     * and optional YUV_420_888 camera image for true RGB vertex colors.
     * Uses stride = 2 and edge-aware 2D depth-grid triangulation (filtering discontinuities > 12 cm)
     * so solid furniture, tabletops, monitors, and desk objects form crisp triangles instead of dots.
     */
    fun ingestArCoreDepthFrame(
        depthImage: Image,
        cameraImage: Image?,
        cameraPose: Pose,
        intrinsics: CameraIntrinsics,
        timestampNs: Long,
        stride: Int = 2
    ): Float? {
        val depthWidth = depthImage.width
        val depthHeight = depthImage.height
        val depthPlane = depthImage.planes.firstOrNull() ?: return null
        val depthBuffer = depthPlane.buffer.order(ByteOrder.LITTLE_ENDIAN)
        val depthRowStride = depthPlane.rowStride
        val depthPixelStride = depthPlane.pixelStride

        val imageDims = intrinsics.imageDimensions
        val scaleX = depthWidth.toFloat() / imageDims[0].coerceAtLeast(1).toFloat()
        val scaleY = depthHeight.toFloat() / imageDims[1].coerceAtLeast(1).toFloat()
        val fx = intrinsics.focalLength[0] * scaleX
        val fy = intrinsics.focalLength[1] * scaleY
        val cx = intrinsics.principalPoint[0] * scaleX
        val cy = intrinsics.principalPoint[1] * scaleY

        synchronized(lock) {
            if (poseHistory.size < 2000) {
                poseHistory.add(
                    CameraPoseRecord(
                        timestampNs = timestampNs,
                        tx = cameraPose.tx(),
                        ty = cameraPose.ty(),
                        tz = cameraPose.tz(),
                        qx = cameraPose.qx(),
                        qy = cameraPose.qy(),
                        qz = cameraPose.qz(),
                        qw = cameraPose.qw(),
                        fx = fx,
                        fy = fy,
                        cx = cx,
                        cy = cy
                    )
                )
            }
        }

        val camWidth = cameraImage?.width ?: 0
        val camHeight = cameraImage?.height ?: 0
        val yPlane = cameraImage?.planes?.getOrNull(0)
        val uPlane = cameraImage?.planes?.getOrNull(1)
        val vPlane = cameraImage?.planes?.getOrNull(2)

        val gridCols = (depthWidth + stride - 1) / stride
        val gridRows = (depthHeight + stride - 1) / stride
        val gridKeys = LongArray(gridCols * gridRows) { -1L }
        val gridDepths = FloatArray(gridCols * gridRows) { -1f }

        val localCamPoint = FloatArray(3)
        val worldPoint = FloatArray(3)
        var lumaSum = 0L
        var lumaSamples = 0

        var gy = 0
        for (v in 0 until depthHeight step stride) {
            val rowOffset = v * depthRowStride
            var gx = 0
            for (u in 0 until depthWidth step stride) {
                val byteIndex = rowOffset + u * depthPixelStride
                if (byteIndex + 1 < depthBuffer.limit()) {
                    val rawSample = depthBuffer.getShort(byteIndex).toInt() and 0xFFFF
                    val depthMm = rawSample and 0x1FFF
                    val confidence = (rawSample ushr 13) and 0x07

                    if (depthMm in 180..5800 && (confidence == 0 || confidence >= 3)) {
                        val zMeters = depthMm * 0.001f
                        localCamPoint[0] = (u - cx) * zMeters / fx
                        localCamPoint[1] = -(v - cy) * zMeters / fy
                        localCamPoint[2] = -zMeters
                        cameraPose.transformPoint(localCamPoint, 0, worldPoint, 0)

                        var r = 45
                        var g = 215
                        var b = 240
                        if (cameraImage != null && yPlane != null && uPlane != null && vPlane != null && camWidth > 0 && camHeight > 0) {
                            val cu = ((u.toFloat() / depthWidth) * (camWidth - 1)).toInt().coerceIn(0, camWidth - 1)
                            val cv = ((v.toFloat() / depthHeight) * (camHeight - 1)).toInt().coerceIn(0, camHeight - 1)
                            val yIdx = cv * yPlane.rowStride + cu * yPlane.pixelStride
                            val uvRow = cv / 2
                            val uvCol = cu / 2
                            val uIdx = uvRow * uPlane.rowStride + uvCol * uPlane.pixelStride
                            val vIdx = uvRow * vPlane.rowStride + uvCol * vPlane.pixelStride
                            if (yIdx < yPlane.buffer.limit() && uIdx < uPlane.buffer.limit() && vIdx < vPlane.buffer.limit()) {
                                val yVal = yPlane.buffer.get(yIdx).toInt() and 0xFF
                                val uVal = (uPlane.buffer.get(uIdx).toInt() and 0xFF) - 128
                                val vVal = (vPlane.buffer.get(vIdx).toInt() and 0xFF) - 128
                                lumaSum += yVal
                                lumaSamples++
                                r = (yVal + 1.402f * vVal).toInt().coerceIn(0, 255)
                                g = (yVal - 0.344136f * uVal - 0.714136f * vVal).toInt().coerceIn(0, 255)
                                b = (yVal + 1.772f * uVal).toInt().coerceIn(0, 255)
                            }
                        } else {
                            val t = ((zMeters - 0.3f) / 4.5f).coerceIn(0f, 1f)
                            r = (28 + t * 55).toInt()
                            g = (225 - t * 65).toInt()
                            b = (255 - t * 115).toInt()
                        }

                        val key = addWorldPoint(worldPoint[0], worldPoint[1], worldPoint[2], r, g, b)
                        if (key != null) {
                            val idx = gy * gridCols + gx
                            gridKeys[idx] = key
                            gridDepths[idx] = zMeters
                        }
                    }
                }
                gx++
            }
            gy++
        }

        // Edge-aware 2D depth-grid triangulation (max jump 12 cm preserves crisp object silhouettes!)
        val maxDepthJump = 0.12f
        for (r in 0 until gridRows - 1) {
            val row0 = r * gridCols
            val row1 = (r + 1) * gridCols
            for (c in 0 until gridCols - 1) {
                val i00 = row0 + c
                val i10 = row0 + c + 1
                val i01 = row1 + c
                val i11 = row1 + c + 1

                val k00 = gridKeys[i00]
                val k10 = gridKeys[i10]
                val k01 = gridKeys[i01]
                val k11 = gridKeys[i11]
                val d00 = gridDepths[i00]
                val d10 = gridDepths[i10]
                val d01 = gridDepths[i01]
                val d11 = gridDepths[i11]

                if (k00 >= 0L && k10 >= 0L && k01 >= 0L &&
                    abs(d00 - d10) < maxDepthJump &&
                    abs(d00 - d01) < maxDepthJump &&
                    abs(d10 - d01) < maxDepthJump
                ) {
                    addSurfaceTriangle(k00, k10, k01)
                }
                if (k10 >= 0L && k11 >= 0L && k01 >= 0L &&
                    abs(d10 - d11) < maxDepthJump &&
                    abs(d10 - d01) < maxDepthJump &&
                    abs(d11 - d01) < maxDepthJump
                ) {
                    addSurfaceTriangle(k10, k11, k01)
                }
            }
        }

        return if (lumaSamples > 0) lumaSum.toFloat() / lumaSamples else null
    }

    /**
     * Fallback architectural room sweep used ONLY on emulators or non-ARCore devices.
     * Reconstructs solid shaded walls, floor, workstation table, desktop monitor, pencil box on desk,
     * and clearly framed room exit doorway with full grid-triangulated faces.
     */
    fun ingestSimulatedRoomSweep(stepIndex: Int, roomVariant: Int = 0) {
        val angleRad = (stepIndex * 7.5f) * (PI.toFloat() / 180f)
        val rng = Random(stepIndex * 7919 + roomVariant * 31)

        val halfW = if (roomVariant % 2 == 0) 2.4f else 2.15f
        val halfD = if (roomVariant % 2 == 0) 1.9f else 2.1f
        val ceilingH = 2.72f

        val camX = cos(angleRad) * 0.5f
        val camZ = sin(angleRad) * 0.45f
        val camY = 1.48f + sin(angleRad * 2f) * 0.04f

        synchronized(lock) {
            if (poseHistory.size < 1200) {
                poseHistory.add(
                    CameraPoseRecord(
                        timestampNs = System.nanoTime(),
                        tx = camX, ty = camY, tz = camZ,
                        qx = 0f, qy = sin(angleRad * 0.5f), qz = 0f, qw = cos(angleRad * 0.5f),
                        fx = 520f, fy = 520f, cx = 320f, cy = 240f
                    )
                )
            }
        }

        val rayCols = 24
        val rayRows = 16
        val gridKeys = LongArray(rayCols * rayRows) { -1L }
        val gridDepths = FloatArray(rayCols * rayRows) { -1f }

        for (c in 0 until rayCols) {
            val yawOffset = ((c.toFloat() / (rayCols - 1)) - 0.5f) * 1.06f
            val yaw = angleRad + yawOffset
            val dx = cos(yaw)
            val dz = sin(yaw)
            for (rIdx in 0 until rayRows) {
                val pitch = ((rIdx.toFloat() / (rayRows - 1)) - 0.54f) * 0.96f
                val dy = sin(pitch)
                val horiz = cos(pitch)
                val dirX = dx * horiz
                val dirZ = dz * horiz

                val hit = raycastSyntheticStudio(
                    ox = camX, oy = camY, oz = camZ,
                    dx = dirX, dy = dy, dz = dirZ,
                    halfW = halfW, halfD = halfD, ceilingH = ceilingH
                )
                if (hit != null) {
                    val jitter = (rng.nextFloat() - 0.5f) * 0.004f
                    val key = addWorldPoint(
                        x = hit.first.x + jitter,
                        y = (hit.first.y + jitter).coerceIn(0f, ceilingH),
                        z = hit.first.z + jitter,
                        r = hit.first.r,
                        g = hit.first.g,
                        b = hit.first.b
                    )
                    if (key != null) {
                        val idx = rIdx * rayCols + c
                        gridKeys[idx] = key
                        gridDepths[idx] = hit.second
                    }
                }
            }
        }

        // Edge-aware grid triangulation for solid shaded surfaces in simulator mode too
        val maxJump = 0.16f
        for (r in 0 until rayRows - 1) {
            for (c in 0 until rayCols - 1) {
                val i00 = r * rayCols + c
                val i10 = i00 + 1
                val i01 = i00 + rayCols
                val i11 = i01 + 1
                val k00 = gridKeys[i00]; val k10 = gridKeys[i10]
                val k01 = gridKeys[i01]; val k11 = gridKeys[i11]
                val d00 = gridDepths[i00]; val d10 = gridDepths[i10]
                val d01 = gridDepths[i01]; val d11 = gridDepths[i11]
                if (k00 >= 0L && k10 >= 0L && k01 >= 0L &&
                    abs(d00 - d10) < maxJump && abs(d00 - d01) < maxJump
                ) {
                    addSurfaceTriangle(k00, k10, k01)
                }
                if (k10 >= 0L && k11 >= 0L && k01 >= 0L &&
                    abs(d10 - d11) < maxJump && abs(d10 - d01) < maxJump
                ) {
                    addSurfaceTriangle(k10, k11, k01)
                }
            }
        }
    }

    private fun raycastSyntheticStudio(
        ox: Float, oy: Float, oz: Float,
        dx: Float, dy: Float, dz: Float,
        halfW: Float, halfD: Float, ceilingH: Float
    ): Pair<Point3D, Float>? {
        var bestT = 12f
        var hitPoint: Point3D? = null

        fun testHit(t: Float, r: Int, g: Int, b: Int) {
            if (t in 0.25f..bestT) {
                bestT = t
                hitPoint = Point3D(ox + dx * t, oy + dy * t, oz + dz * t, r, g, b)
            }
        }

        // Floor
        if (dy < -1e-4f) {
            val t = -oy / dy
            val hx = ox + dx * t
            val hz = oz + dz * t
            if (hx in -halfW..halfW && hz in -halfD..halfD) {
                val onRug = hx in -1.0f..0.9f && hz in -0.75f..0.75f
                if (onRug) testHit(t, 76, 102, 122)
                else testHit(t, 118, 98, 80)
            }
        }

        // Walls
        if (abs(dx) > 1e-4f) {
            for (wallX in floatArrayOf(-halfW, halfW)) {
                val t = (wallX - ox) / dx
                if (t > 0.2f) {
                    val hy = oy + dy * t
                    val hz = oz + dz * t
                    if (hy in 0f..ceilingH && hz in -halfD..halfD) {
                        val isDoorExit = wallX > 0 && hz in -0.48f..0.48f && hy in 0f..2.12f
                        if (isDoorExit) testHit(t, 52, 198, 134)
                        else testHit(t, 178, 186, 198)
                    }
                }
            }
        }
        if (abs(dz) > 1e-4f) {
            for (wallZ in floatArrayOf(-halfD, halfD)) {
                val t = (wallZ - oz) / dz
                if (t > 0.2f) {
                    val hy = oy + dy * t
                    val hx = ox + dx * t
                    if (hy in 0f..ceilingH && hx in -halfW..halfW) {
                        if (wallZ < 0) testHit(t, 136, 156, 180)
                        else testHit(t, 174, 180, 190)
                    }
                }
            }
        }

        fun testBox(
            minX: Float, minY: Float, minZ: Float,
            maxX: Float, maxY: Float, maxZ: Float,
            r: Int, g: Int, b: Int
        ) {
            val invX = if (abs(dx) > 1e-6f) 1f / dx else 1e6f
            val invY = if (abs(dy) > 1e-6f) 1f / dy else 1e6f
            val invZ = if (abs(dz) > 1e-6f) 1f / dz else 1e6f
            val t1 = (minX - ox) * invX; val t2 = (maxX - ox) * invX
            val t3 = (minY - oy) * invY; val t4 = (maxY - oy) * invY
            val t5 = (minZ - oz) * invZ; val t6 = (maxZ - oz) * invZ
            val tMin = max(max(min(t1, t2), min(t3, t4)), min(t5, t6))
            val tMax = min(min(max(t1, t2), max(t3, t4)), max(t5, t6))
            if (tMax >= 0f && tMin <= tMax && tMin > 0.2f) {
                testHit(tMin, r, g, b)
            }
        }

        // Workstation Desk / Table on -X side
        testBox(-2.22f, 0.0f, -0.65f, -1.25f, 0.75f, 0.95f, 162, 124, 88)
        // Desktop Monitor sitting on the table
        testBox(-2.08f, 0.75f, -0.28f, -1.94f, 1.26f, 0.42f, 44, 212, 236)
        // Pencil Box sitting on the table near right edge
        testBox(-1.62f, 0.75f, 0.48f, -1.38f, 0.84f, 0.72f, 236, 172, 54)
        // Office Chair in front of table
        testBox(-1.12f, 0.0f, -0.25f, -0.58f, 0.96f, 0.32f, 74, 114, 146)
        // Sofa along -Z wall
        testBox(-0.65f, 0.0f, -1.68f, 1.35f, 0.86f, -0.88f, 68, 128, 160)

        return hitPoint?.let { it to bestT }
    }

    fun addWorldPoint(x: Float, y: Float, z: Float, r: Int, g: Int, b: Int): Long? {
        if (!x.isFinite() || !y.isFinite() || !z.isFinite()) return null
        val key = packVoxelKey(x, y, z)
        synchronized(lock) {
            val existing = voxels[key]
            if (existing != null) {
                existing.sumX += x
                existing.sumY += y
                existing.sumZ += z
                existing.sumR += r
                existing.sumG += g
                existing.sumB += b
                existing.count += 1
                return key
            } else if (voxels.size < maxVoxels) {
                voxels[key] = VoxelCell(x, y, z, r, g, b, 1)
                if (recentOverlayPoints.size >= 900) {
                    recentOverlayPoints.removeFirst()
                }
                recentOverlayPoints.addLast(Point3D(x, y, z, r, g, b))
                return key
            }
        }
        return null
    }

    private fun addSurfaceTriangle(k0: Long, k1: Long, k2: Long) {
        if (k0 == k1 || k1 == k2 || k0 == k2) return
        synchronized(lock) {
            if (surfaceTriangles.size < maxTriangles) {
                surfaceTriangles.add(VoxelTriangleKey(k0, k1, k2))
            }
        }
    }

    private fun packVoxelKey(x: Float, y: Float, z: Float): Long {
        val inv = 1f / voxelSizeMeters
        val vx = (floor(x * inv).toLong() + 1_048_576L) and 0x1FFFFFL
        val vy = (floor(y * inv).toLong() + 1_048_576L) and 0x1FFFFFL
        val vz = (floor(z * inv).toLong() + 1_048_576L) and 0x1FFFFFL
        return (vx shl 42) or (vy shl 21) or vz
    }

    fun buildModelAndExport(outputDir: File, scanId: String): BuildResult {
        if (!outputDir.exists()) outputDir.mkdirs()

        val snapshotEntries: List<Pair<Long, Point3D>>
        val triangleKeysCopy: List<VoxelTriangleKey>
        val posesCopy: List<CameraPoseRecord>
        synchronized(lock) {
            snapshotEntries = voxels.entries.map { (k, cell) -> k to cell.toPoint3D() }
            triangleKeysCopy = surfaceTriangles.toList()
            posesCopy = poseHistory.toList()
        }

        val points = ArrayList<Point3D>(snapshotEntries.size)
        val keyToIndex = HashMap<Long, Int>(snapshotEntries.size * 2)

        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY

        for ((idx, pair) in snapshotEntries.withIndex()) {
            val (key, p) = pair
            points.add(p)
            keyToIndex[key] = idx
            if (p.x < minX) minX = p.x
            if (p.y < minY) minY = p.y
            if (p.z < minZ) minZ = p.z
            if (p.x > maxX) maxX = p.x
            if (p.y > maxY) maxY = p.y
            if (p.z > maxZ) maxZ = p.z
        }

        val bounds = if (points.isEmpty()) {
            BoundingBox3D.EMPTY
        } else {
            BoundingBox3D(minX, minY, minZ, maxX, maxY, maxZ)
        }

        val faces = ArrayList<TriangleFace>(triangleKeysCopy.size)
        for (tk in triangleKeysCopy) {
            val i0 = keyToIndex[tk.k0] ?: continue
            val i1 = keyToIndex[tk.k1] ?: continue
            val i2 = keyToIndex[tk.k2] ?: continue
            if (i0 != i1 && i1 != i2 && i0 != i2) {
                faces.add(TriangleFace(i0, i1, i2))
            }
        }

        val plyFile = File(outputDir, "$scanId.ply")
        writeAsciiPly(plyFile, points, faces)

        val posesFile = File(outputDir, "${scanId}_poses.json")
        val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
        val adapter = moshi.adapter(TrajectoryManifest::class.java)
        posesFile.writeText(
            adapter.toJson(
                TrajectoryManifest(
                    scanId = scanId,
                    voxelSizeMeters = voxelSizeMeters,
                    pointCount = points.size,
                    poses = posesCopy
                )
            )
        )

        val thumbnailFile = File(outputDir, "${scanId}_thumb.png")
        renderShadedThumbnailPng(thumbnailFile, points, faces, bounds)

        return BuildResult(
            plyFile = plyFile,
            posesFile = posesFile,
            thumbnailFile = thumbnailFile,
            pointCount = points.size,
            triangleCount = faces.size,
            bounds = bounds
        )
    }

    private fun writeAsciiPly(file: File, points: List<Point3D>, faces: List<TriangleFace>) {
        BufferedWriter(FileWriter(file), 32 * 1024).use { writer ->
            writer.write("ply\n")
            writer.write("format ascii 1.0\n")
            writer.write("comment Generated by VoxelScan Shaded Surface & ARCore Plane Engine\n")
            writer.write("element vertex ${points.size}\n")
            writer.write("property float x\n")
            writer.write("property float y\n")
            writer.write("property float z\n")
            writer.write("property uchar red\n")
            writer.write("property uchar green\n")
            writer.write("property uchar blue\n")
            if (faces.isNotEmpty()) {
                writer.write("element face ${faces.size}\n")
                writer.write("property list uchar int vertex_indices\n")
            }
            writer.write("end_header\n")

            for (p in points) {
                writer.write(
                    String.format(
                        java.util.Locale.US,
                        "%.4f %.4f %.4f %d %d %d\n",
                        p.x, p.y, p.z, p.r, p.g, p.b
                    )
                )
            }
            for (f in faces) {
                writer.write("3 ${f.i0} ${f.i1} ${f.i2}\n")
            }
        }
    }

    private fun renderShadedThumbnailPng(
        file: File,
        points: List<Point3D>,
        faces: List<TriangleFace>,
        bounds: BoundingBox3D
    ) {
        val width = 480
        val height = 340
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.parseColor("#070B11"))

        val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(38, 0, 229, 255)
            strokeWidth = 1.2f
        }
        for (i in 0..8) {
            val y = height * 0.62f + (i - 4) * 18f
            canvas.drawLine(28f, y, width - 28f, y, gridPaint)
        }

        if (points.isNotEmpty()) {
            val center = bounds.center
            val extent = max(max(bounds.width, bounds.depth), bounds.height).coerceAtLeast(1.0f)
            val scale = (min(width, height) * 0.72f) / extent
            val yaw = 0.68f
            val pitch = 0.52f
            val cosY = cos(yaw); val sinY = sin(yaw)
            val cosP = cos(pitch); val sinP = sin(pitch)

            fun project(p: Point3D): Triple<Float, Float, Float> {
                val rx = p.x - center.x
                val ry = p.y - center.y
                val rz = p.z - center.z
                val x1 = rx * cosY - rz * sinY
                val z1 = rx * sinY + rz * cosY
                val y2 = ry * cosP - z1 * sinP
                val z2 = ry * sinP + z1 * cosP
                return Triple(width * 0.5f + x1 * scale, height * 0.54f - y2 * scale, z2)
            }

            // Draw filled shaded surface triangles first
            if (faces.isNotEmpty()) {
                val triPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
                val path = Path()
                val lightDir = Vec3(0.45f, 0.82f, 0.35f).normalized()
                val stride = (faces.size / 3200).coerceAtLeast(1)
                for (i in faces.indices step stride) {
                    val f = faces[i]
                    val p0 = points[f.i0]; val p1 = points[f.i1]; val p2 = points[f.i2]
                    val n = (p1.toVec3() - p0.toVec3()).cross(p2.toVec3() - p0.toVec3()).normalized()
                    val shade = (0.48f + 0.52f * abs(n.dot(lightDir))).coerceIn(0.35f, 1.0f)
                    val s0 = project(p0); val s1 = project(p1); val s2 = project(p2)
                    val r = (((p0.r + p1.r + p2.r) / 3) * shade).toInt().coerceIn(0, 255)
                    val g = (((p0.g + p1.g + p2.g) / 3) * shade).toInt().coerceIn(0, 255)
                    val b = (((p0.b + p1.b + p2.b) / 3) * shade).toInt().coerceIn(0, 255)
                    triPaint.color = Color.argb(235, r, g, b)
                    path.reset()
                    path.moveTo(s0.first, s0.second)
                    path.lineTo(s1.first, s1.second)
                    path.lineTo(s2.first, s2.second)
                    path.close()
                    canvas.drawPath(path, triPaint)
                }
            } else {
                val pointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
                val step = (points.size / 4500).coerceAtLeast(1)
                for (i in points.indices step step) {
                    val p = points[i]
                    val s = project(p)
                    pointPaint.color = Color.rgb(p.r, p.g, p.b)
                    canvas.drawCircle(s.first, s.second, 2.3f, pointPaint)
                }
            }
        }

        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 92, out)
        }
        bitmap.recycle()
    }
}
