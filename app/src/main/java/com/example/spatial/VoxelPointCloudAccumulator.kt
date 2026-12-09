package com.example.spatial

import android.graphics.Bitmap
import android.opengl.Matrix
import com.google.ar.core.Plane
import com.google.ar.core.TrackingState
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.io.ByteArrayOutputStream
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
 * 2. [ScalableTsdfVolume]: Boundary-safe 4 cm Scalable Hash TSDF with grazing-safe dynamic
 *    object carving, ARCore plane-prior reinforcement, sparse feature seeding, and 360° coverage.
 * 3. [SurfaceMeshGenerator]: Full 256-case Marching Cubes engine supporting real-time dirty-cube
 *    live preview AND export-ready gap closure, floor/wall completion, floating-noise removal,
 *    and feature-aware edge-preserving Taubin smoothing.
 * 4. [MeshExporters]: Exports Blender-ready `.glb` (glTF 2.0), `.obj`, `.ply`, poses JSON,
 *    and smooth shaded thumbnail PNG.
 */
class VoxelPointCloudAccumulator(
    val voxelSizeMeters: Float = 0.04f,
    truncationMeters: Float = 0.12f,
    private val meshConfig: SurfaceMeshConfig = SurfaceMeshConfig()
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
        val meshChanged: Boolean,
        val coverage: RoomCoverageState
    )

    private val lock = Any()
    private val depthEstimator = MonocularMvsDepthEstimator()
    private val tsdfVolume = ScalableTsdfVolume(
        voxelSizeMeters = voxelSizeMeters,
        truncationMeters = truncationMeters
    )
    private val surfaceMeshGenerator = SurfaceMeshGenerator(defaultConfig = meshConfig)

    private val roomPhotos = ArrayList<RoomPhoto>(40)
    private val poseHistory = ArrayList<CameraPoseRecord>(256)
    private val latestPlanes = LinkedHashMap<Int, DetectedPlane3D>()
    private var liveMeshSnapshot: GpuMeshSnapshot = GpuMeshSnapshot.EMPTY
    private var activeDepthSource: DepthSourceMode = DepthSourceMode.ARCORE_DEPTH
    private var latestCoverage: RoomCoverageState = RoomCoverageState()
    private var lastCameraOrigin: Vec3 = Vec3(0f, 1.4f, 0f)
    private var coverageTickCounter = 0

    fun pointCount(): Int = synchronized(lock) { tsdfVolume.voxelCount() }

    fun triangleCount(): Int = synchronized(lock) { surfaceMeshGenerator.liveTriangleCount() }

    fun poseCount(): Int = synchronized(lock) { poseHistory.size }

    fun keyframeCount(): Int = synchronized(lock) { depthEstimator.keyframeCount() }

    fun activeDepthSource(): DepthSourceMode = synchronized(lock) { activeDepthSource }

    fun snapshotLiveMesh(): GpuMeshSnapshot = synchronized(lock) { liveMeshSnapshot }

    fun snapshotCoverage(): RoomCoverageState = synchronized(lock) { latestCoverage }

    fun snapshotDetectedPlanes(): List<DetectedPlane3D> = synchronized(lock) {
        latestPlanes.values.toList()
    }

    fun clear() = synchronized(lock) {
        depthEstimator.clear()
        tsdfVolume.clear()
        surfaceMeshGenerator.clear()
        poseHistory.clear()
        roomPhotos.clear()
        latestPlanes.clear()
        liveMeshSnapshot = GpuMeshSnapshot.EMPTY
        latestCoverage = RoomCoverageState()
        coverageTickCounter = 0
    }

    /**
     * Extracts ARCore tracked horizontal/vertical Plane polygons (Floors, Tabletops, Walls)
     * and reinforces them into the TSDF volume while actively scanning so textureless flat
     * walls, floors, and desks remain solid and continuous.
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
                        PlaneRole.FLOOR -> Triple(118f, 128f, 140f)
                        PlaneRole.TABLE_SURFACE -> Triple(164f, 134f, 102f)
                        PlaneRole.WALL -> Triple(176f, 184f, 196f)
                        PlaneRole.CEILING -> Triple(196f, 202f, 212f)
                    }
                    tsdfVolume.reinforcePlanePolygon(detected, normal, r, g, b, priorWeight = 0.55f)
                    dirty = true
                }
            }
        }

        if (dirty) {
            synchronized(lock) {
                if (surfaceMeshGenerator.updateIncremental(tsdfVolume)) {
                    liveMeshSnapshot = surfaceMeshGenerator.buildLivePreviewMesh()
                }
                refreshCoverageLocked(force = true)
            }
        }
        return extracted
    }

    /**
     * Seeds initial voxels from ARCore sparse feature points (and hit-test points) so even phones
     * without Depth API immediately grow live 3D surfaces while Monocular MVS SGM warms up.
     */
    fun ingestArCoreFeaturePoints(pointsWorldXyz: FloatArray, pointCount: Int, cameraOrigin: Vec3): RoomCoverageState {
        if (pointCount <= 0) return snapshotCoverage()
        return synchronized(lock) {
            lastCameraOrigin = cameraOrigin
            tsdfVolume.seedFromFeaturePoints(pointsWorldXyz, pointCount, lastCameraOrigin)
            if (surfaceMeshGenerator.updateIncremental(tsdfVolume)) {
                liveMeshSnapshot = surfaceMeshGenerator.buildLivePreviewMesh()
            }
            refreshCoverageLocked(force = true)
            latestCoverage
        }
    }

    /**
     * Thread-Safe Hybrid Depth Ingestion (Mobile3DRecon Sec. 4 & 5):
     * Accepts a pure-JVM [CapturedArFramePacket] already copied on the ARCore frame thread:
     * 1. Primary: ARCore 16-bit depth (smooth or raw) + RGB Edge-Guided Joint Bilateral Refinement.
     * 2. Fallback: Mobile3DRecon Monocular Multi-View SGM whenever ARCore Depth is unavailable.
     * 3. Integrates into boundary-safe 4 cm Scalable Hash TSDF.
     * 4. Runs [SurfaceMeshGenerator.updateIncremental] and refreshes [liveMeshSnapshot] + coverage.
     */
    fun ingestCapturedArPacket(packet: CapturedArFramePacket): FrameIngestResult {
        val refinedFrame = depthEstimator.processCapturedPacket(packet)
            ?: return FrameIngestResult(
                depthSource = activeDepthSource,
                meanLuma = packet.meanLuma,
                meshChanged = false,
                coverage = snapshotCoverage()
            )

        synchronized(lock) {
            activeDepthSource = refinedFrame.source
            lastCameraOrigin = Vec3(packet.tx, packet.ty, packet.tz)
            if (poseHistory.size < 2000) {
                poseHistory.add(
                    CameraPoseRecord(
                        timestampNs = packet.timestampNs,
                        tx = packet.tx,
                        ty = packet.ty,
                        tz = packet.tz,
                        qx = packet.qx,
                        qy = packet.qy,
                        qz = packet.qz,
                        qw = packet.qw,
                        fx = refinedFrame.fx,
                        fy = refinedFrame.fy,
                        cx = refinedFrame.cx,
                        cy = refinedFrame.cy
                    )
                )
            }

            packet.photo?.let { image ->
                val sx = image.width.toFloat() / packet.imgWidth
                val sy = image.height.toFloat() / packet.imgHeight
                rememberRoomPhoto(
                    RoomPhoto(image, refinedFrame, packet.fx * sx, packet.fy * sy, packet.cx * sx, packet.cy * sy)
                )
            }

            tsdfVolume.integrateDepthFrame(refinedFrame)
            val changed = surfaceMeshGenerator.updateIncremental(tsdfVolume)
            if (changed) {
                liveMeshSnapshot = surfaceMeshGenerator.buildLivePreviewMesh()
            }
            refreshCoverageLocked(force = true)
            return FrameIngestResult(
                depthSource = refinedFrame.source,
                meanLuma = refinedFrame.meanLuma,
                meshChanged = changed,
                coverage = latestCoverage
            )
        }
    }

    private fun rememberRoomPhoto(photo: RoomPhoto) {
        val nearest = roomPhotos.minOfOrNull { it.distanceTo(photo) } ?: Float.MAX_VALUE
        if (nearest < 0.025f) return
        if (roomPhotos.size < 40) {
            roomPhotos.add(photo)
            return
        }

        // Replace an overlapping view only when the new image adds better room coverage.
        var replace = -1
        var smallestSeparation = nearest
        for (i in roomPhotos.indices) {
            for (j in i + 1 until roomPhotos.size) {
                val separation = roomPhotos[i].distanceTo(roomPhotos[j])
                if (separation < smallestSeparation) {
                    replace = i
                    smallestSeparation = separation
                }
            }
        }
        if (replace >= 0) roomPhotos[replace] = photo
    }

    /**
     * Opt-in Demo Room sweep (used ONLY when explicitly chosen by the user on devices without
     * ARCore support). Sweeps walls, furniture, AND downward floor pitch so even demo scans
     * demonstrate complete hole-free TSDF + SurfaceMeshGenerator reconstruction.
     */
    fun ingestSimulatedRoomSweep(stepIndex: Int, roomVariant: Int = 0): RoomCoverageState {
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
        val fx = 46f
        val fy = 46f
        val cx = w * 0.5f
        val cy = h * 0.5f

        // Alternate pitch gently between walls/desk (-0.14) and floor sweep (-0.54) so the entire
        // room floor including the center rug is observed cleanly!
        val pitchY = if (stepIndex % 3 == 0) -0.54f else -0.14f
        val lookDir = Vec3(cos(angleRad), pitchY, sin(angleRad)).normalized()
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

        return synchronized(lock) {
            activeDepthSource = DepthSourceMode.SIMULATION
            lastCameraOrigin = Vec3(camX, camY, camZ)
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
            if (surfaceMeshGenerator.updateIncremental(tsdfVolume)) {
                liveMeshSnapshot = surfaceMeshGenerator.buildLivePreviewMesh()
            }
            refreshCoverageLocked(force = true)
            latestCoverage
        }
    }

    /**
     * Finalizes the TSDF voxel grid into a complete, gap-closed, noise-filtered, edge-preserved
     * 3D triangle mesh via [SurfaceMeshGenerator.generateExportMesh], then exports:
     * - `.ply` (with smooth normals & RGB)
     * - `.glb` (Binary glTF 2.0 for Blender & ARCore/Filament placement)
     * - `.obj` (Wavefront OBJ with vertex colors & normals for Blender/CAD)
     * - `_poses.json` (camera trajectory manifest)
     * - `_thumb.png` (smooth depth-sorted shaded preview)
     */
    fun buildModelAndExport(
        outputDir: File,
        scanId: String,
        completeRoom: Boolean = true,
        onProgress: ((String) -> Unit)? = null
    ): BuildResult {
        if (!outputDir.exists()) outputDir.mkdirs()

        val volumeCopy: ScalableTsdfVolume
        val planesCopy: List<DetectedPlane3D>
        val posesCopy: List<CameraPoseRecord>
        val photosCopy: List<RoomPhoto>
        synchronized(lock) {
            volumeCopy = tsdfVolume.deepCopy()
            planesCopy = latestPlanes.values.toList()
            posesCopy = poseHistory.toList()
            photosCopy = roomPhotos.toList()
        }

        val geometry = surfaceMeshGenerator.generateExportMesh(
            volume = volumeCopy,
            detectedPlanes = planesCopy,
            config = meshConfig.copy(enableFloorWallCompletion = completeRoom && meshConfig.enableFloorWallCompletion),
            onProgress = onProgress
        )

        val atlas = if (photosCopy.isNotEmpty() && !geometry.isEmpty) {
            onProgress?.invoke("Projecting room photos onto the mesh…")
            RoomPhotoBaker.bake(geometry, photosCopy)
        } else null
        val finalMesh = if (atlas != null) {
            val bitmap = Bitmap.createBitmap(atlas.pixels, atlas.width, atlas.height, Bitmap.Config.ARGB_8888)
            val png = ByteArrayOutputStream()
            try {
                if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, png)) {
                    geometry.copy(photoTexture = ScanPhotoTexture(atlas.cornerUv, png.toByteArray()))
                } else geometry
            } finally {
                bitmap.recycle()
            }
        } else geometry

        synchronized(lock) {
            liveMeshSnapshot = geometry
        }

        onProgress?.invoke("Exporting GLB, OBJ & PLY 3D files…")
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

    private fun refreshCoverageLocked(force: Boolean) {
        coverageTickCounter++
        if (!force && coverageTickCounter % 3 != 0) return
        latestCoverage = tsdfVolume.computeRoomCoverage(
            planes = latestPlanes.values.toList(),
            triangleCount = surfaceMeshGenerator.liveTriangleCount(),
            referenceOrigin = lastCameraOrigin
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
