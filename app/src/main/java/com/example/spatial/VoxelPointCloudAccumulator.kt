package com.example.spatial

import android.media.Image
import android.opengl.Matrix
import com.google.ar.core.CameraIntrinsics
import com.google.ar.core.Plane
import com.google.ar.core.Pose
import com.google.ar.core.TrackingState
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * Mobile3DRecon Orchestrator (VoxelPointCloudAccumulator):
 * Unifies:
 * 1. [MonocularMvsDepthEstimator]: Hybrid ARCore 16-bit Depth (primary) + Mobile3DRecon
 *    Multi-View SGM (fallback) + RGB Edge-Guided Joint Bilateral Refinement.
 * 2. [ScalableTsdfVolume]: 4 cm Scalable Hash TSDF with 8-corner cube rollback, dynamic
 *    object removal (visibility carving), and ARCore plane-prior reinforcement.
 * 3. [IncrementalMarchingCubes]: Real-time dirty-cube Marching Cubes with cross-cube edge
 *    vertex welding, smooth area-weighted normals, and Taubin surface polish.
 * 4. [MeshExporters]: Exports Blender-ready `.glb` (glTF 2.0), `.obj`, `.ply`, poses JSON,
 *    and smooth shaded thumbnail PNG.
 */
class VoxelPointCloudAccumulator(
    val voxelSizeMeters: Float = 0.04f,
    truncationMeters: Float = 0.12f
) {
    data class BuildResult(
        val plyFile: File,
        val glbFile: File?,
        val objFile: File?,
        val posesFile: File,
        val thumbnailFile: File,
        val pointCount: Int,
        val triangleCount: Int,
        val bounds: BoundingBox3D
    )

    data class FrameIngestResult(
        val depthSource: DepthSourceMode,
        val meanLuma: Float?,
        val meshChanged: Boolean
    )

    private val lock = Any()
    private val depthEstimator = MonocularMvsDepthEstimator()
    private val tsdfVolume = ScalableTsdfVolume(
        voxelSizeMeters = voxelSizeMeters,
        truncationMeters = truncationMeters
    )
    private val marchingCubes = IncrementalMarchingCubes(minCornerWeight = 0.45f)

    private val poseHistory = ArrayList<CameraPoseRecord>(256)
    private val latestPlanes = LinkedHashMap<Int, DetectedPlane3D>()
    private var liveMeshSnapshot: GpuMeshSnapshot = GpuMeshSnapshot.EMPTY
    private var activeDepthSource: DepthSourceMode = DepthSourceMode.ARCORE_DEPTH

    fun pointCount(): Int = synchronized(lock) { tsdfVolume.voxelCount() }

    fun triangleCount(): Int = synchronized(lock) { marchingCubes.triangleCount() }

    fun poseCount(): Int = synchronized(lock) { poseHistory.size }

    fun keyframeCount(): Int = synchronized(lock) { depthEstimator.keyframeCount() }

    fun activeDepthSource(): DepthSourceMode = synchronized(lock) { activeDepthSource }

    fun snapshotLiveMesh(): GpuMeshSnapshot = synchronized(lock) { liveMeshSnapshot }

    fun snapshotDetectedPlanes(): List<DetectedPlane3D> = synchronized(lock) {
        latestPlanes.values.toList()
    }

    fun clear() = synchronized(lock) {
        depthEstimator.clear()
        tsdfVolume.clear()
        marchingCubes.clear()
        poseHistory.clear()
        latestPlanes.clear()
        liveMeshSnapshot = GpuMeshSnapshot.EMPTY
    }

    /**
     * Extracts ARCore tracked horizontal/vertical Plane polygons (Floors, Tabletops, Walls)
     * and gently reinforces them into the TSDF volume while actively scanning so textureless
     * flat walls, floors, and desks remain crisp and hole-free.
     */
    fun ingestArCorePlanes(planes: Collection<Plane>, recordIntoMesh: Boolean): List<DetectedPlane3D> {
        val activePlanes = planes.filter {
            it.trackingState == TrackingState.TRACKING && it.subsumedBy == null
        }
        if (activePlanes.isEmpty()) return snapshotDetectedPlanes()

        val floorY = activePlanes
            .filter { it.type == Plane.Type.HORIZONTAL_UPWARD_FACING }
            .minOfOrNull { it.centerPose.ty() }
            ?: 0f

        val extracted = ArrayList<DetectedPlane3D>(activePlanes.size)
        val localPt = FloatArray(3)
        val worldPt = FloatArray(3)
        var dirty = false

        for (plane in activePlanes) {
            val pose = plane.centerPose
            val center = Vec3(pose.tx(), pose.ty(), pose.tz())
            val role = when (plane.type) {
                Plane.Type.VERTICAL -> PlaneRole.WALL
                Plane.Type.HORIZONTAL_DOWNWARD_FACING -> PlaneRole.CEILING
                Plane.Type.HORIZONTAL_UPWARD_FACING -> {
                    val heightAboveFloor = center.y - floorY
                    if (heightAboveFloor in 0.36f..1.35f) PlaneRole.TABLE_SURFACE else PlaneRole.FLOOR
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
                if (recordIntoMesh && worldPoly.size >= 3) {
                    val normal = Vec3(pose.yAxis[0], pose.yAxis[1], pose.yAxis[2]).normalized()
                    val (r, g, b) = when (role) {
                        PlaneRole.FLOOR -> Triple(112f, 126f, 142f)
                        PlaneRole.TABLE_SURFACE -> Triple(164f, 134f, 102f)
                        PlaneRole.WALL -> Triple(176f, 184f, 196f)
                        PlaneRole.CEILING -> Triple(196f, 202f, 212f)
                    }
                    tsdfVolume.reinforcePlanePolygon(detected, normal, r, g, b, priorWeight = 0.50f)
                    dirty = true
                }
            }
        }

        if (dirty) {
            synchronized(lock) {
                if (marchingCubes.updateDirtyCubes(tsdfVolume)) {
                    liveMeshSnapshot = marchingCubes.buildWeldedSnapshot(smoothIterations = 0)
                }
            }
        }
        return extracted
    }

    /**
     * Hybrid Depth Ingestion (Mobile3DRecon Sec. 4 & 5):
     * 1. Primary: ARCore 16-bit depth + RGB Edge-Guided Joint Bilateral Refinement.
     * 2. Fallback: Mobile3DRecon Monocular Multi-View SGM (Top-2 Keyframes + Census + 8-path SGM
     *    + Drory confidence filtering) whenever ARCore Depth is unavailable or sparse.
     * 3. Integrates refined depth into 4 cm Scalable Hash TSDF with 8-corner rollback & visibility carving.
     * 4. Runs Incremental Marching Cubes on dirty cubes and refreshes [liveMeshSnapshot].
     */
    fun ingestArCoreHybridFrame(
        depthImage: Image?,
        cameraImage: Image?,
        cameraPose: Pose,
        intrinsics: CameraIntrinsics,
        timestampNs: Long
    ): FrameIngestResult {
        val refinedFrame: RefinedDepthFrame? = when {
            depthImage != null -> {
                depthEstimator.processArCoreDepthFrame(
                    depthImage = depthImage,
                    cameraImage = cameraImage,
                    cameraPose = cameraPose,
                    intrinsics = intrinsics,
                    targetMaxWidth = 144
                ) ?: if (cameraImage != null) {
                    depthEstimator.estimateMonocularMvsDepth(cameraImage, cameraPose, intrinsics)
                } else null
            }
            cameraImage != null -> {
                depthEstimator.estimateMonocularMvsDepth(cameraImage, cameraPose, intrinsics)
            }
            else -> null
        }

        if (refinedFrame == null) {
            return FrameIngestResult(
                depthSource = activeDepthSource,
                meanLuma = null,
                meshChanged = false
            )
        }

        synchronized(lock) {
            activeDepthSource = refinedFrame.source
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
                        fx = refinedFrame.fx,
                        fy = refinedFrame.fy,
                        cx = refinedFrame.cx,
                        cy = refinedFrame.cy
                    )
                )
            }

            tsdfVolume.integrateDepthFrame(refinedFrame)
            val changed = marchingCubes.updateDirtyCubes(tsdfVolume)
            if (changed) {
                liveMeshSnapshot = marchingCubes.buildWeldedSnapshot(smoothIterations = 0)
            }
            return FrameIngestResult(
                depthSource = refinedFrame.source,
                meanLuma = refinedFrame.meanLuma,
                meshChanged = changed
            )
        }
    }

    /**
     * Fallback architectural room sweep used ONLY on emulators or non-ARCore devices.
     * Synthesizes a real calibrated depth frame and pushes it through the exact same
     * Mobile3DRecon 4 cm Scalable Hash TSDF + Incremental Marching Cubes pipeline!
     */
    fun ingestSimulatedRoomSweep(stepIndex: Int, roomVariant: Int = 0) {
        val angleRad = (stepIndex * 11.25f) * (PI.toFloat() / 180f)
        val rng = Random(stepIndex * 7919 + roomVariant * 31)

        val halfW = if (roomVariant % 2 == 0) 2.2f else 2.0f
        val halfD = if (roomVariant % 2 == 0) 1.85f else 2.0f
        val ceilingH = 2.60f

        val camX = cos(angleRad) * 0.42f
        val camZ = sin(angleRad) * 0.38f
        val camY = 1.44f + sin(angleRad * 2f) * 0.04f

        val w = 72
        val h = 54
        val fx = 52f
        val fy = 52f
        val cx = w * 0.5f
        val cy = h * 0.5f

        // Build OpenGL camera-to-world pose matrix looking outward along (cos(yaw), -0.14, sin(yaw))
        val lookDir = Vec3(cos(angleRad), -0.16f, sin(angleRad)).normalized()
        val worldUp = Vec3(0f, 1f, 0f)
        val right = lookDir.cross(worldUp).normalized()
        val up = right.cross(lookDir).normalized()
        val back = Vec3(-lookDir.x, -lookDir.y, -lookDir.z)

        val camToWorld = floatArrayOf(
            right.x, right.y, right.z, 0f,
            up.x, up.y, up.z, 0f,
            back.x, back.y, back.z, 0f,
            camX, camY, camZ, 1f
        )
        val worldToCam = FloatArray(16)
        Matrix.invertM(worldToCam, 0, camToWorld, 0)

        val depth = FloatArray(w * h)
        val conf = FloatArray(w * h)
        val rgb = IntArray(w * h)

        for (py in 0 until h) {
            val ny = -(py - cy) / fy
            for (px in 0 until w) {
                val nx = (px - cx) / fx
                // Ray direction in camera space is (nx, ny, -1), normalized
                val worldDir = Vec3(
                    right.x * nx + up.x * ny - back.x,
                    right.y * nx + up.y * ny - back.y,
                    right.z * nx + up.z * ny - back.z
                ).normalized()

                val hit = raycastSyntheticStudio(
                    ox = camX, oy = camY, oz = camZ,
                    dx = worldDir.x, dy = worldDir.y, dz = worldDir.z,
                    halfW = halfW, halfD = halfD, ceilingH = ceilingH
                )
                if (hit != null) {
                    val idx = py * w + px
                    // Convert ray length t to camera-space Z depth (-camZ)
                    val rayCamZ = abs(worldDir.dot(lookDir)).coerceAtLeast(0.25f)
                    val zDepth = hit.second * rayCamZ + (rng.nextFloat() - 0.5f) * 0.004f
                    depth[idx] = zDepth.coerceIn(0.25f, 4.9f)
                    conf[idx] = 0.92f
                    val p = hit.first
                    rgb[idx] = (p.r shl 16) or (p.g shl 8) or p.b
                }
            }
        }

        val simFrame = RefinedDepthFrame(
            width = w,
            height = h,
            depthMeters = depth,
            confidence = conf,
            rgbPacked = rgb,
            camToWorld = camToWorld,
            worldToCam = worldToCam,
            fx = fx,
            fy = fy,
            cx = cx,
            cy = cy,
            source = DepthSourceMode.SIMULATION,
            meanLuma = 148f
        )

        synchronized(lock) {
            activeDepthSource = DepthSourceMode.SIMULATION
            if (poseHistory.size < 1200) {
                poseHistory.add(
                    CameraPoseRecord(
                        timestampNs = System.nanoTime(),
                        tx = camX, ty = camY, tz = camZ,
                        qx = 0f, qy = sin(angleRad * 0.5f), qz = 0f, qw = cos(angleRad * 0.5f),
                        fx = fx, fy = fy, cx = cx, cy = cy
                    )
                )
            }
            tsdfVolume.integrateDepthFrame(simFrame)
            if (marchingCubes.updateDirtyCubes(tsdfVolume)) {
                liveMeshSnapshot = marchingCubes.buildWeldedSnapshot(smoothIterations = 0)
            }
        }
    }

    /**
     * Finalizes the Mobile3DRecon TSDF mesh with gentle volume-preserving Taubin smoothing
     * and smooth area-weighted vertex normals, then exports:
     * - `.ply` (with smooth normals & RGB)
     * - `.glb` (Binary glTF 2.0 for Blender & ARCore/Filament placement)
     * - `.obj` (Wavefront OBJ with vertex colors & normals for Blender/CAD)
     * - `_poses.json` (camera trajectory manifest)
     * - `_thumb.png` (smooth depth-sorted shaded preview)
     */
    fun buildModelAndExport(outputDir: File, scanId: String): BuildResult {
        if (!outputDir.exists()) outputDir.mkdirs()

        val finalMesh: GpuMeshSnapshot
        val posesCopy: List<CameraPoseRecord>
        synchronized(lock) {
            marchingCubes.updateDirtyCubes(tsdfVolume)
            finalMesh = marchingCubes.buildWeldedSnapshot(smoothIterations = 2)
            liveMeshSnapshot = finalMesh
            posesCopy = poseHistory.toList()
        }

        val plyFile = File(outputDir, "$scanId.ply")
        MeshExporters.writePly(plyFile, finalMesh)

        val glbFile = if (!finalMesh.isEmpty) {
            File(outputDir, "$scanId.glb").also { MeshExporters.writeGlb(it, finalMesh) }
        } else null

        val objFile = if (!finalMesh.isEmpty) {
            File(outputDir, "$scanId.obj").also { MeshExporters.writeObj(it, finalMesh) }
        } else null

        val posesFile = File(outputDir, "${scanId}_poses.json")
        val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
        val adapter = moshi.adapter(TrajectoryManifest::class.java)
        posesFile.writeText(
            adapter.toJson(
                TrajectoryManifest(
                    scanId = scanId,
                    voxelSizeMeters = voxelSizeMeters,
                    pointCount = finalMesh.vertexCount,
                    poses = posesCopy
                )
            )
        )

        val thumbnailFile = File(outputDir, "${scanId}_thumb.png")
        MeshExporters.renderShadedThumbnailPng(thumbnailFile, finalMesh)

        return BuildResult(
            plyFile = plyFile,
            glbFile = glbFile,
            objFile = objFile,
            posesFile = posesFile,
            thumbnailFile = thumbnailFile,
            pointCount = finalMesh.vertexCount,
            triangleCount = finalMesh.triangleCount,
            bounds = finalMesh.bounds
        )
    }

    private fun raycastSyntheticStudio(
        ox: Float, oy: Float, oz: Float,
        dx: Float, dy: Float, dz: Float,
        halfW: Float, halfD: Float, ceilingH: Float
    ): Pair<Point3D, Float>? {
        var bestT = 10f
        var hitPoint: Point3D? = null

        fun testHit(t: Float, r: Int, g: Int, b: Int) {
            if (t in 0.25f..bestT) {
                bestT = t
                hitPoint = Point3D(ox + dx * t, oy + dy * t, oz + dz * t, r, g, b)
            }
        }

        if (dy < -1e-4f) {
            val t = -oy / dy
            val hx = ox + dx * t
            val hz = oz + dz * t
            if (hx in -halfW..halfW && hz in -halfD..halfD) {
                val onRug = hx in -0.95f..0.85f && hz in -0.70f..0.70f
                if (onRug) testHit(t, 76, 102, 122)
                else testHit(t, 128, 106, 86)
            }
        }

        if (abs(dx) > 1e-4f) {
            for (wallX in floatArrayOf(-halfW, halfW)) {
                val t = (wallX - ox) / dx
                if (t > 0.2f) {
                    val hy = oy + dy * t
                    val hz = oz + dz * t
                    if (hy in 0f..ceilingH && hz in -halfD..halfD) {
                        val isDoorExit = wallX > 0 && hz in -0.45f..0.45f && hy in 0f..2.10f
                        if (isDoorExit) testHit(t, 56, 196, 138)
                        else testHit(t, 182, 190, 202)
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
                        if (wallZ < 0) testHit(t, 144, 162, 184)
                        else testHit(t, 178, 184, 194)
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

        // Workstation Desk / Table
        testBox(-2.05f, 0.0f, -0.65f, -1.15f, 0.76f, 0.90f, 166, 126, 88)
        // Desktop Monitor sitting on the table
        testBox(-1.94f, 0.76f, -0.26f, -1.78f, 1.26f, 0.38f, 44, 212, 236)
        // Pencil Box sitting on the table
        testBox(-1.52f, 0.76f, 0.44f, -1.28f, 0.88f, 0.70f, 238, 176, 56)
        // Office Chair
        testBox(-1.02f, 0.0f, -0.24f, -0.52f, 0.94f, 0.30f, 78, 118, 150)
        // Sofa along -Z wall
        testBox(-0.62f, 0.0f, -1.62f, 1.28f, 0.84f, -0.84f, 72, 132, 164)

        return hitPoint?.let { it to bestT }
    }
}
