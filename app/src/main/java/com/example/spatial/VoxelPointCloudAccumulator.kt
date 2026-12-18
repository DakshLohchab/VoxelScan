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
    private val depthLock = Any()
    private val depthEstimator = MonocularMvsDepthEstimator()
    private val tsdfVolume = ScalableTsdfVolume(
        voxelSizeMeters = voxelSizeMeters,
        truncationMeters = truncationMeters
    )
    private val surfaceMeshGenerator = SurfaceMeshGenerator(defaultConfig = meshConfig)

    private val roomPhotos = ArrayList<RoomPhoto>(MAX_ROOM_PHOTOS)
    private val poseHistory = ArrayList<CameraPoseRecord>(256)
    private val latestPlanes = LinkedHashMap<Int, DetectedPlane3D>()
    private var liveMeshSnapshot: GpuMeshSnapshot = GpuMeshSnapshot.EMPTY
    private var activeDepthSource: DepthSourceMode = DepthSourceMode.ARCORE_DEPTH
    private var latestCoverage: RoomCoverageState = RoomCoverageState()
    private var lastCameraOrigin: Vec3 = Vec3(0f, 1.4f, 0f)
    private var coverageTickCounter = 0

    // Calibrated room dimensions for CameraX+IMU (updated by Tap-to-Measure or Gemini AI)
    private var calibratedHalfW: Float = CameraXImuTracker.DEFAULT_ROOM_HALF_W
    private var calibratedHalfD: Float = CameraXImuTracker.DEFAULT_ROOM_HALF_D
    private var calibratedCeilingH: Float = CameraXImuTracker.DEFAULT_CEILING_H

    fun pointCount(): Int = synchronized(lock) { tsdfVolume.voxelCount() }

    fun triangleCount(): Int = synchronized(lock) { surfaceMeshGenerator.liveTriangleCount() }

    fun poseCount(): Int = synchronized(lock) { poseHistory.size }

    fun keyframeCount(): Int = synchronized(depthLock) { depthEstimator.keyframeCount() }

    fun photoCount(): Int = synchronized(lock) { roomPhotos.size }

    fun maxPhotoCapacity(): Int = MAX_ROOM_PHOTOS

    fun setCalibratedRoomDimensions(widthMeters: Float?, depthMeters: Float?, heightMeters: Float?) = synchronized(lock) {
        if (widthMeters != null && widthMeters in 1.6f..12.0f) {
            calibratedHalfW = (widthMeters * 0.5f).coerceIn(0.8f, 6.0f)
        }
        if (depthMeters != null && depthMeters in 1.6f..12.0f) {
            calibratedHalfD = (depthMeters * 0.5f).coerceIn(0.8f, 6.0f)
        }
        if (heightMeters != null && heightMeters in 1.8f..5.5f) {
            calibratedCeilingH = heightMeters.coerceIn(1.8f, 5.5f)
        }
    }

    /**
     * Picks up to [maxCount] maximally diverse real room photos spread around 360° yaw angles
     * and converts them into compact [Bitmap]s for Free-Tier Gemini Vision room audit.
     */
    fun snapshotRepresentativePhotoBitmaps(maxCount: Int = 5): List<Bitmap> {
        val chosen = synchronized(lock) {
            if (roomPhotos.isEmpty()) return emptyList()
            val bySector = LinkedHashMap<Int, RoomPhoto>()
            for (photo in roomPhotos) {
                val sector = computePhotoYawSector(photo)
                if (!bySector.containsKey(sector)) {
                    bySector[sector] = photo
                }
            }
            val list = ArrayList<RoomPhoto>(maxCount)
            for (p in bySector.values) {
                if (list.size >= maxCount) break
                list.add(p)
            }
            if (list.size < maxCount) {
                val step = max(1, roomPhotos.size / maxCount)
                var idx = 0
                while (idx < roomPhotos.size && list.size < maxCount) {
                    val p = roomPhotos[idx]
                    if (p !in list) list.add(p)
                    idx += step
                }
            }
            list.map { it.image }
        }
        return chosen.mapNotNull { img ->
            try {
                val argb = IntArray(img.pixels.size) { img.pixels[it] or 0xFF000000.toInt() }
                Bitmap.createBitmap(argb, img.width, img.height, Bitmap.Config.ARGB_8888)
            } catch (_: Throwable) {
                null
            }
        }
    }

    fun activeDepthSource(): DepthSourceMode = synchronized(lock) { activeDepthSource }

    fun snapshotLiveMesh(): GpuMeshSnapshot = synchronized(lock) { liveMeshSnapshot }

    fun snapshotCoverage(): RoomCoverageState = synchronized(lock) { latestCoverage }

    fun snapshotDetectedPlanes(): List<DetectedPlane3D> = synchronized(lock) {
        latestPlanes.values.toList()
    }

    fun clear() = synchronized(lock) {
        synchronized(depthLock) { depthEstimator.clear() }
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
        val refinedFrame = synchronized(depthLock) {
            depthEstimator.processCapturedPacket(packet)
        } ?: return FrameIngestResult(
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

    /**
     * Real-Room CameraX + Gyro/IMU Ingestion (Zero Google Play Services for AR required!):
     * 1. Runs Mobile3DRecon Multi-View SGM stereo depth estimation across parallax keyframes.
     * 2. Blends with gravity-aligned visual-inertial structural floor/wall priors where SGM
     *    has not yet locked high-confidence stereo disparity (so live coverage & geometry grow
     *    smoothly from Frame 1 while SGM carves true 3D furniture & room contours!).
     * 3. Captures real high-res camera [RoomPhoto]s for [RoomPhotoBaker] photo-textured baking.
     */
    fun ingestCameraXImuPacket(packet: CapturedArFramePacket): FrameIngestResult {
        val (halfW, halfD, ceilH) = synchronized(lock) {
            Triple(calibratedHalfW, calibratedHalfD, calibratedCeilingH)
        }
        val sgmFrame = synchronized(depthLock) {
            depthEstimator.processCapturedPacket(packet)
        }
        val priorFrame = CameraXImuTracker.buildImuStructuralDepthFrame(
            packet = packet,
            roomHalfWidthMeters = halfW,
            roomHalfDepthMeters = halfD,
            ceilingHeightMeters = ceilH,
            includeCeiling = false
        )

        val fusedFrame: RefinedDepthFrame = when {
            sgmFrame != null && priorFrame != null &&
                sgmFrame.width == priorFrame.width && sgmFrame.height == priorFrame.height -> {
                val n = priorFrame.depthMeters.size
                val mergedDepth = FloatArray(n)
                val mergedConf = FloatArray(n)
                for (i in 0 until n) {
                    val pDepth = priorFrame.depthMeters[i]
                    val sDepth = sgmFrame.depthMeters[i]
                    val sConf = sgmFrame.confidence[i]
                    // Only allow high-confidence SGM stereo to sculpt foreground furniture IN FRONT
                    // of the calibrated room shell — never let noisy IMU-baseline SGM push walls
                    // backward or punch holes in the room perimeter!
                    if (pDepth > 0.30f && sDepth in 0.45f..(pDepth - 0.14f) && sConf >= 0.64f) {
                        mergedDepth[i] = sDepth * 0.65f + pDepth * 0.35f
                        mergedConf[i] = max(priorFrame.confidence[i], sConf * 0.85f)
                    } else {
                        mergedDepth[i] = pDepth
                        mergedConf[i] = priorFrame.confidence[i]
                    }
                }
                priorFrame.copy(
                    depthMeters = mergedDepth,
                    confidence = mergedConf,
                    source = DepthSourceMode.CAMERAX_IMU_MVS
                )
            }
            priorFrame != null -> priorFrame
            sgmFrame != null -> sgmFrame.copy(source = DepthSourceMode.CAMERAX_IMU_MVS)
            else -> return FrameIngestResult(
                depthSource = DepthSourceMode.CAMERAX_IMU_MVS,
                meanLuma = packet.meanLuma,
                meshChanged = false,
                coverage = snapshotCoverage()
            )
        }

        synchronized(lock) {
            activeDepthSource = DepthSourceMode.CAMERAX_IMU_MVS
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
                        fx = fusedFrame.fx,
                        fy = fusedFrame.fy,
                        cx = fusedFrame.cx,
                        cy = fusedFrame.cy
                    )
                )
            }

            packet.photo?.let { image ->
                val sx = image.width.toFloat() / packet.imgWidth.coerceAtLeast(1)
                val sy = image.height.toFloat() / packet.imgHeight.coerceAtLeast(1)
                rememberRoomPhoto(
                    RoomPhoto(image, fusedFrame, packet.fx * sx, packet.fy * sy, packet.cx * sx, packet.cy * sy)
                )
            }

            // Disable visibility carving for CameraX+IMU so solid room walls stay continuous & complete
            tsdfVolume.integrateDepthFrame(fusedFrame, enableVisibilityCarving = false)
            val changed = surfaceMeshGenerator.updateIncremental(tsdfVolume)
            if (changed) {
                liveMeshSnapshot = surfaceMeshGenerator.buildLivePreviewMesh()
            }
            refreshCoverageLocked(force = true)
            return FrameIngestResult(
                depthSource = DepthSourceMode.CAMERAX_IMU_MVS,
                meanLuma = fusedFrame.meanLuma,
                meshChanged = changed,
                coverage = latestCoverage
            )
        }
    }

    private fun rememberRoomPhoto(photo: RoomPhoto) {
        val nearest = roomPhotos.minOfOrNull { it.distanceTo(photo) } ?: Float.MAX_VALUE
        if (nearest < 0.003f) return
        if (roomPhotos.size < MAX_ROOM_PHOTOS) {
            roomPhotos.add(photo)
            return
        }

        // Replace an overlapping view only when the new image adds better 360° room coverage.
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

    private fun computePhotoYawSector(photo: RoomPhoto): Int {
        val m = photo.depth.camToWorld
        val fwdX = -m[8]
        val fwdZ = -m[10]
        val angle = kotlin.math.atan2(fwdZ, fwdX)
        val norm = ((angle + PI.toFloat()) / (2f * PI.toFloat())).coerceIn(0f, 0.9999f)
        return (norm * 8f).toInt().coerceIn(0, 7)
    }

    /**
     * Opt-in Realistic Colorful Demo Room Showcase:
     * Sweeps a richly detailed sunlit modern studio room (wood-plank flooring, woven geometric rug,
     * framed wall art, sunlit window, stocked bookshelf, walnut workstation, terracotta sofa, and
     * potted houseplant) AND captures high-resolution procedural [RoomPhoto]s so [RoomPhotoBaker]
     * bakes a vivid photo-textured 3D model identical in quality to a real camera scan.
     */
    fun ingestSimulatedRoomSweep(stepIndex: Int, roomVariant: Int = 0): RoomCoverageState {
        val angleRad = (stepIndex * 11.25f) * (PI.toFloat() / 180f)
        val rng = Random(stepIndex * 7919 + roomVariant * 31)

        val halfW = if (roomVariant % 2 == 0) 2.2f else 2.05f
        val halfD = if (roomVariant % 2 == 0) 1.85f else 1.95f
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

        val pitchY = if (stepIndex % 3 == 0) -0.52f else -0.14f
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
        val worldToCam = floatArrayOf(
            right.x, up.x, back.x, 0f,
            right.y, up.y, back.y, 0f,
            right.z, up.z, back.z, 0f,
            -(right.x * camX + right.y * camY + right.z * camZ),
            -(up.x * camX + up.y * camY + up.z * camZ),
            -(back.x * camX + back.y * camY + back.z * camZ),
            1f
        )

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

                val hit = RealisticDemoRoomStudio.raycastStudio(
                    ox = camX, oy = camY, oz = camZ,
                    dx = worldDir.x, dy = worldDir.y, dz = worldDir.z,
                    halfW = halfW, halfD = halfD, ceilingH = ceilingH
                )
                if (hit != null) {
                    val idx = py * w + px
                    val rayCamZ = abs(worldDir.dot(lookDir)).coerceAtLeast(0.25f)
                    val zDepth = hit.distance * rayCamZ + (rng.nextFloat() - 0.5f) * 0.003f
                    depth[idx] = zDepth.coerceIn(0.25f, 4.9f)
                    conf[idx] = 0.94f
                    val p = hit.point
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
            meanLuma = 162f
        )

        // Capture high-resolution procedural room photos on alternating sweep angles so RoomPhotoBaker
        // bakes a crisp, colorful photo-textured atlas into the Demo Room 3D model!
        val demoPhoto = if (stepIndex % 2 == 0) {
            val hiRes = RealisticDemoRoomStudio.renderHighResDemoPhoto(
                camX = camX, camY = camY, camZ = camZ,
                right = right, up = up, back = back,
                halfW = halfW, halfD = halfD, ceilingH = ceilingH,
                photoW = 240, photoH = 180,
                depthW = w, depthH = h, depthFx = fx, depthFy = fy
            )
            val sx = hiRes.width.toFloat() / w
            val sy = hiRes.height.toFloat() / h
            RoomPhoto(hiRes, simFrame, fx * sx, fy * sy, cx * sx, cy * sy)
        } else null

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
            demoPhoto?.let { rememberRoomPhoto(it) }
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

        var photoSectorMask = 0
        var hasDownwardFloorPhoto = false
        for (photo in roomPhotos) {
            val sector = computePhotoYawSector(photo)
            photoSectorMask = photoSectorMask or (1 shl sector)
            val fwdY = -photo.depth.camToWorld[9]
            if (fwdY < -0.22f) hasDownwardFloorPhoto = true
        }

        latestCoverage = tsdfVolume.computeRoomCoverage(
            planes = latestPlanes.values.toList(),
            triangleCount = surfaceMeshGenerator.liveTriangleCount(),
            referenceOrigin = lastCameraOrigin,
            photoCount = roomPhotos.size,
            photoSectorMask = photoSectorMask,
            hasDownwardFloorPhoto = hasDownwardFloorPhoto,
            poseStabilityPercent = 96
        )
    }

    companion object {
        const val MAX_ROOM_PHOTOS = 120
    }
}
