package com.example.spatial

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.sqrt

class SurfaceMeshGeneratorTest {

    @Test
    fun convertTsdfToMesh_sealsIntentionalSurfacePinholeAndExportsValidFiles() {
        val volume = ScalableTsdfVolume(voxelSizeMeters = 0.04f, truncationMeters = 0.12f)

        // Build a 14x14 horizontal tabletop slab at vy = 0 with a 1-voxel pinhole removed at (7, 0, 7)
        for (vx in 0..14) {
            for (vz in 0..14) {
                if (vx == 7 && vz == 7) continue // intentional 1-voxel hole!
                for (vy in -1..1) {
                    volume.putVoxel(
                        vx,
                        vy,
                        vz,
                        ScalableTsdfVolume.Voxel(
                            tsdf = (vy * 0.45f).coerceIn(-1f, 1f),
                            weight = 2.0f,
                            r = 170f,
                            g = 132f,
                            b = 94f
                        )
                    )
                }
            }
        }

        val generator = SurfaceMeshGenerator()
        val rawMesh = generator.generateExportMesh(
            volume = volume,
            config = SurfaceMeshConfig(
                enableGapClosure = false,
                enableFloorWallCompletion = false,
                minIslandTriangles = 0,
                edgePreservingSmoothIterations = 0
            )
        )
        val closedMesh = generator.generateExportMesh(
            volume = volume,
            config = SurfaceMeshConfig(
                enableGapClosure = true,
                enableFloorWallCompletion = false,
                minIslandTriangles = 0,
                edgePreservingSmoothIterations = 2
            )
        )

        assertFalse("Raw mesh should not be empty", rawMesh.isEmpty)
        assertFalse("Closed mesh should not be empty", closedMesh.isEmpty)
        assertTrue(
            "Gap closure should increase triangle coverage across the sealed pinhole (closed=${closedMesh.triangleCount}, raw=${rawMesh.triangleCount})",
            closedMesh.triangleCount > rawMesh.triangleCount
        )

        // Verify all vertex normals are finite unit vectors
        for (i in 0 until closedMesh.vertexCount) {
            val nx = closedMesh.normals[i * 3]
            val ny = closedMesh.normals[i * 3 + 1]
            val nz = closedMesh.normals[i * 3 + 2]
            val len = sqrt(nx * nx + ny * ny + nz * nz)
            assertTrue("Normal length should be ~1.0 but was $len", len in 0.95f..1.05f)
        }

        // Verify GLB, OBJ, and PLY export round-trip
        val tmpDir = Files.createTempDirectory("surface_mesh_gen_test").toFile()
        try {
            val glb = File(tmpDir, "mesh.glb")
            val obj = File(tmpDir, "mesh.obj")
            val ply = File(tmpDir, "mesh.ply")
            MeshExporters.writeGlb(glb, closedMesh)
            MeshExporters.writeObj(obj, closedMesh)
            MeshExporters.writePly(ply, closedMesh)

            assertTrue("GLB should be written and non-empty", glb.exists() && glb.length() > 128)
            assertTrue("OBJ should be written and non-empty", obj.exists() && obj.readText().contains("\nf "))
            val parsed = PlyParser.parseFile(ply)
            assertEquals("PLY round-trip vertex count matches", closedMesh.vertexCount, parsed.points.size)
            assertEquals("PLY round-trip triangle count matches", closedMesh.triangleCount, parsed.faces.size)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun generateExportMesh_completesMissingFloorCenterAndRemovesFloatingNoiseIsland() {
        val volume = ScalableTsdfVolume(voxelSizeMeters = 0.04f, truncationMeters = 0.12f)

        // Create a 20x20 room perimeter floor (vy = 0) with a large 8x8 missing center cutout (vx/vz in 6..13)
        for (vx in 0..20) {
            for (vz in 0..20) {
                val inMissingCenter = vx in 6..13 && vz in 6..13
                if (inMissingCenter) continue
                for (vy in -1..1) {
                    volume.putVoxel(
                        vx,
                        vy,
                        vz,
                        ScalableTsdfVolume.Voxel(
                            tsdf = (vy * 0.45f).coerceIn(-1f, 1f),
                            weight = 2.0f,
                            r = 128f,
                            g = 110f,
                            b = 92f
                        )
                    )
                }
            }
        }

        // Add a tiny disconnected floating noise speck far above the floor at (10, 28, 10)
        for (dx in 0..1) {
            for (dy in 0..1) {
                for (dz in 0..1) {
                    volume.putVoxel(
                        10 + dx,
                        28 + dy,
                        10 + dz,
                        ScalableTsdfVolume.Voxel(
                            tsdf = if (dx == 0 && dy == 0 && dz == 0) -0.4f else 0.6f,
                            weight = 1.0f,
                            r = 220f,
                            g = 220f,
                            b = 220f
                        )
                    )
                }
            }
        }

        val generator = SurfaceMeshGenerator()
        val uncompleted = generator.generateExportMesh(
            volume = volume,
            config = SurfaceMeshConfig(
                enableGapClosure = false,
                enableFloorWallCompletion = false,
                minIslandTriangles = 0,
                edgePreservingSmoothIterations = 0
            )
        )
        val completed = generator.generateExportMesh(
            volume = volume,
            config = SurfaceMeshConfig(
                enableGapClosure = true,
                enableFloorWallCompletion = true,
                minIslandTriangles = 18,
                edgePreservingSmoothIterations = 2
            )
        )

        assertTrue(
            "Floor completion should bridge the missing center cutout and add floor triangles (completed=${completed.triangleCount}, uncompleted=${uncompleted.triangleCount})",
            completed.triangleCount > uncompleted.triangleCount + 80
        )
        // Floating speck at vy=28 (y=1.12m) should have been stripped by connected-component filtering!
        assertTrue(
            "Floating dust speck at y=1.12m should be stripped; maxY=${completed.bounds.maxY}",
            completed.bounds.maxY < 0.50f
        )
    }

    @Test
    fun computeRoomCoverage_tracksFloorWallsAndGuidance() {
        val volume = ScalableTsdfVolume(voxelSizeMeters = 0.04f, truncationMeters = 0.12f)
        // Seed a floor + 360° perimeter wall ring around origin
        for (vx in -12..12) {
            for (vz in -12..12) {
                volume.putVoxel(vx, 0, vz, ScalableTsdfVolume.Voxel(tsdf = 0.0f, weight = 1.5f))
                val onPerimeter = vx == -12 || vx == 12 || vz == -12 || vz == 12
                if (onPerimeter) {
                    for (vy in 10..32) {
                        volume.putVoxel(vx, vy, vz, ScalableTsdfVolume.Voxel(tsdf = 0.0f, weight = 1.5f))
                    }
                }
            }
        }

        val coverage = volume.computeRoomCoverage(
            planes = emptyList(),
            triangleCount = 2_400,
            referenceOrigin = Vec3(0f, 1.4f, 0f),
            photoCount = 32,
            photoSectorMask = 0xFF,
            hasDownwardFloorPhoto = true,
            poseStabilityPercent = 100
        )
        assertTrue("Floor should be detected as ready", coverage.floorReady)
        assertTrue("360° walls should cover >= 7 sectors (actual=${coverage.wallSectorsCovered})", coverage.wallSectorsCovered >= 7)
        assertTrue("Coverage percent should be high (actual=${coverage.coveragePercent})", coverage.coveragePercent >= 80)
        assertEquals("Full 360° room + photos should be READY_FULL_3D", ReadinessVerdict.READY_FULL_3D, coverage.verdict)
    }

    @Test
    fun featurePointSeeding_producesLiveTrianglesAndPositiveCoverageImmediately() {
        val acc = VoxelPointCloudAccumulator(voxelSizeMeters = 0.04f)
        // Simulate 160 ARCore 3D feature points scattered across a floor patch and front wall
        val xyz = FloatArray(160 * 3)
        var idx = 0
        for (i in 0 until 80) {
            val gx = (i % 10) * 0.14f - 0.65f
            val gz = -0.6f - (i / 10) * 0.14f
            xyz[idx++] = gx
            xyz[idx++] = 0.0f
            xyz[idx++] = gz
        }
        for (i in 0 until 80) {
            val gx = (i % 10) * 0.16f - 0.72f
            val gy = 0.25f + (i / 10) * 0.16f
            xyz[idx++] = gx
            xyz[idx++] = gy
            xyz[idx++] = -1.8f
        }

        val coverage = acc.ingestArCoreFeaturePoints(
            pointsWorldXyz = xyz,
            pointCount = 160,
            cameraOrigin = Vec3(0f, 1.35f, 0f)
        )
        assertTrue(
            "Feature point seeding should advance room coverage above 0% (actual=${coverage.coveragePercent}%)",
            coverage.coveragePercent > 0
        )

        val liveMesh = acc.snapshotLiveMesh()
        assertTrue(
            "Feature point seeding should immediately generate live Marching Cubes triangles (actual=${liveMesh.triangleCount})",
            liveMesh.triangleCount > 20
        )
    }

    @Test
    fun capturedArPacket_integratesDepthFrameAndAdvancesRoomCoverage() {
        val acc = VoxelPointCloudAccumulator(voxelSizeMeters = 0.04f)
        val w = 40
        val h = 30
        val depth = FloatArray(w * h) { 1.6f } // flat wall 1.6m in front of camera
        val conf = FloatArray(w * h) { 0.9f }
        val rgb = IntArray(w * h) { (190 shl 16) or (196 shl 8) or 204 }
        val luma = ByteArray(w * h) { 194.toByte() }
        val identity = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )

        val packet = CapturedArFramePacket(
            timestampNs = 1_000_000L,
            camToWorld = identity,
            worldToCam = identity,
            tx = 0f,
            ty = 1.2f,
            tz = 0f,
            qx = 0f,
            qy = 0f,
            qz = 0f,
            qw = 1f,
            imgWidth = 640,
            imgHeight = 480,
            fx = 520f,
            fy = 520f,
            cx = 320f,
            cy = 240f,
            depthWidth = w,
            depthHeight = h,
            depthMeters = depth,
            depthConfidence = conf,
            validDepthPixels = w * h,
            colorWidth = w,
            colorHeight = h,
            rgbPacked = rgb,
            luma = luma,
            meanLuma = 0.76f
        )

        val result = acc.ingestCapturedArPacket(packet)
        assertEquals(DepthSourceMode.ARCORE_DEPTH, result.depthSource)
        assertTrue("Depth frame should fuse surface voxels (count=${acc.pointCount()})", acc.pointCount() > 100)
        assertTrue("Depth frame should generate live triangles (tris=${acc.triangleCount()})", acc.triangleCount() > 40)
        assertTrue("Room coverage should rise above 0% (actual=${result.coverage.coveragePercent}%)", result.coverage.coveragePercent > 0)
    }

    @Test
    fun cameraXImuPacket_reconstructsGeometryAndCapturesRoomPhotosWithoutArCore() {
        val acc = VoxelPointCloudAccumulator(voxelSizeMeters = 0.04f)
        val w = 64
        val h = 48
        val teal = 0x2A9D8F
        val coral = 0xE76F51
        val photo = CameraColorImage(160, 120, IntArray(160 * 120) { if (it % 160 < 80) teal else coral })
        val luma = ByteArray(w * h) { if (it % w < w / 2) 160.toByte() else 120.toByte() }
        val rgb = IntArray(w * h) { if (it % w < w / 2) teal else coral }
        val identity = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 1.38f, 0f, 1f
        )
        val inv = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, -1.38f, 0f, 1f
        )

        val packet = CapturedArFramePacket(
            timestampNs = 1_000_000L,
            camToWorld = identity,
            worldToCam = inv,
            tx = 0f,
            ty = 1.38f,
            tz = 0f,
            qx = 0f,
            qy = 0f,
            qz = 0f,
            qw = 1f,
            imgWidth = 640,
            imgHeight = 480,
            fx = 540f,
            fy = 540f,
            cx = 320f,
            cy = 240f,
            depthWidth = 0,
            depthHeight = 0,
            depthMeters = null,
            depthConfidence = null,
            validDepthPixels = 0,
            colorWidth = w,
            colorHeight = h,
            rgbPacked = rgb,
            luma = luma,
            meanLuma = 140f,
            photo = photo
        )

        val res = acc.ingestCameraXImuPacket(packet)
        assertEquals(DepthSourceMode.CAMERAX_IMU_MVS, res.depthSource)
        assertTrue("CameraX+IMU should create live triangles (actual=${acc.triangleCount()})", acc.triangleCount() > 40)
        assertEquals("CameraX+IMU should retain captured RoomPhoto", 1, acc.photoCount())
        assertTrue("CameraX+IMU should raise coverage > 0%", res.coverage.coveragePercent > 0)
    }

    @Test
    fun realisticDemoRoomStudio_rendersColorfulHighResPhotoAndBakesAtlas() {
        val singleView = RealisticDemoRoomStudio.renderHighResDemoPhoto(
            camX = 0f, camY = 1.42f, camZ = 0.25f,
            right = Vec3(1f, 0f, 0f), up = Vec3(0f, 1f, 0f), back = Vec3(0f, 0f, 1f),
            halfW = 2.2f, halfD = 1.85f, ceilingH = 2.6f,
            photoW = 160, photoH = 120,
            depthW = 72, depthH = 54, depthFx = 46f, depthFy = 46f
        )
        val singleViewColors = singleView.pixels.asSequence().map { it and 0xF0F0F0 }.toSet().size
        assertTrue(
            "Single studio view should have vivid color diversity (actual=$singleViewColors)",
            singleViewColors >= 12
        )

        // Check all 4 walls + furniture across a 360-degree view set
        val cardinalDirs = listOf(
            Triple(Vec3(1f, 0f, 0f), Vec3(0f, 1f, 0f), Vec3(0f, 0f, 1f)),
            Triple(Vec3(-1f, 0f, 0f), Vec3(0f, 1f, 0f), Vec3(0f, 0f, -1f)),
            Triple(Vec3(0f, 0f, 1f), Vec3(0f, 1f, 0f), Vec3(-1f, 0f, 0f)),
            Triple(Vec3(0f, 0f, -1f), Vec3(0f, 1f, 0f), Vec3(1f, 0f, 0f))
        )
        val allRoomColors = HashSet<Int>()
        for ((r, u, b) in cardinalDirs) {
            val view = RealisticDemoRoomStudio.renderHighResDemoPhoto(
                camX = 0f, camY = 1.32f, camZ = 0f,
                right = r, up = u, back = b,
                halfW = 2.2f, halfD = 1.85f, ceilingH = 2.6f,
                photoW = 120, photoH = 90,
                depthW = 72, depthH = 54, depthFx = 46f, depthFy = 46f
            )
            for (px in view.pixels) allRoomColors.add(px and 0xF0F0F0)
        }
        assertTrue(
            "Full 360-degree Demo Room should exhibit rich multi-surface palette (actual=${allRoomColors.size})",
            allRoomColors.size >= 35
        )

        // Verify simulated sweep also captures RoomPhotos for RoomPhotoBaker
        val acc = VoxelPointCloudAccumulator(voxelSizeMeters = 0.08f)
        for (step in 0 until 8) {
            acc.ingestSimulatedRoomSweep(step)
        }
        assertTrue("Demo Room sweep should capture high-res RoomPhotos (actual=${acc.photoCount()})", acc.photoCount() >= 4)
        assertTrue("Demo Room sweep should build dense triangles (actual=${acc.triangleCount()})", acc.triangleCount() > 200)
    }

    @Test
    fun photoBank_exceedsOld40LimitUpTo120DistinctViews() {
        val acc = VoxelPointCloudAccumulator(voxelSizeMeters = 0.08f)
        val w = 32
        val h = 24
        val rgb = IntArray(w * h) { 0xD889A4 }
        val luma = ByteArray(w * h) { 150.toByte() }
        val photo = CameraColorImage(64, 48, IntArray(64 * 48) { 0xD889A4 })

        for (i in 0 until 55) {
            val yaw = (i * 2.0 * Math.PI / 55.0).toFloat()
            val cosY = kotlin.math.cos(yaw)
            val sinY = kotlin.math.sin(yaw)
            val camToWorld = floatArrayOf(
                cosY, 0f, -sinY, 0f,
                0f, 1f, 0f, 0f,
                sinY, 0f, cosY, 0f,
                0f, 1.38f, 0f, 1f
            )
            val worldToCam = floatArrayOf(
                cosY, 0f, sinY, 0f,
                0f, 1f, 0f, 0f,
                -sinY, 0f, cosY, 0f,
                0f, -1.38f, 0f, 1f
            )
            val packet = CapturedArFramePacket(
                timestampNs = (i + 1) * 350_000_000L,
                camToWorld = camToWorld,
                worldToCam = worldToCam,
                tx = 0f,
                ty = 1.38f,
                tz = 0f,
                qx = 0f,
                qy = kotlin.math.sin(yaw * 0.5f),
                qz = 0f,
                qw = kotlin.math.cos(yaw * 0.5f),
                imgWidth = 640,
                imgHeight = 480,
                fx = 540f,
                fy = 540f,
                cx = 320f,
                cy = 240f,
                depthWidth = 0,
                depthHeight = 0,
                depthMeters = null,
                depthConfidence = null,
                validDepthPixels = 0,
                colorWidth = w,
                colorHeight = h,
                rgbPacked = rgb,
                luma = luma,
                meanLuma = 150f,
                photo = photo
            )
            acc.ingestCameraXImuPacket(packet)
        }

        assertTrue(
            "Photo bank must exceed the old 40-photo cap (actual=${acc.photoCount()}, max=${acc.maxPhotoCapacity()})",
            acc.photoCount() > 40
        )
        assertEquals(120, acc.maxPhotoCapacity())
    }

    @Test
    fun fourWallCompletion_closesMissingWallSegmentsEvenWithoutArCorePlanes() {
        val volume = ScalableTsdfVolume(voxelSizeMeters = 0.08f, truncationMeters = 0.24f)
        // Floor + 3 walls + partial 4th wall with a wide missing gap
        for (vx in -12..12) {
            for (vz in -12..12) {
                for (vy in -1..1) {
                    volume.putVoxel(vx, vy, vz, ScalableTsdfVolume.Voxel(tsdf = (vy * 0.45f).coerceIn(-1f, 1f), weight = 2.0f, r = 135f, g = 115f, b = 95f))
                }
            }
        }
        // Only seed North wall (vz=-12) and West wall (vx=-12) + corner stubs
        for (vy in 1..20) {
            for (vx in -12..12) {
                volume.putVoxel(vx, vy, -12, ScalableTsdfVolume.Voxel(tsdf = 0.0f, weight = 1.8f, r = 215f, g = 165f, b = 185f))
                volume.putVoxel(vx, vy, -11, ScalableTsdfVolume.Voxel(tsdf = 0.45f, weight = 1.8f, r = 215f, g = 165f, b = 185f))
                volume.putVoxel(vx, vy, -13, ScalableTsdfVolume.Voxel(tsdf = -0.45f, weight = 1.8f, r = 215f, g = 165f, b = 185f))
            }
            for (vz in -12..12) {
                volume.putVoxel(-12, vy, vz, ScalableTsdfVolume.Voxel(tsdf = 0.0f, weight = 1.8f, r = 215f, g = 165f, b = 185f))
                volume.putVoxel(-11, vy, vz, ScalableTsdfVolume.Voxel(tsdf = 0.45f, weight = 1.8f, r = 215f, g = 165f, b = 185f))
                volume.putVoxel(-13, vy, vz, ScalableTsdfVolume.Voxel(tsdf = -0.45f, weight = 1.8f, r = 215f, g = 165f, b = 185f))
            }
        }

        val generator = SurfaceMeshGenerator()
        val raw = generator.generateExportMesh(
            volume = volume,
            config = SurfaceMeshConfig(
                enableGapClosure = false,
                enableFloorWallCompletion = false,
                minIslandTriangles = 0,
                edgePreservingSmoothIterations = 0
            )
        )
        val completed = generator.generateExportMesh(
            volume = volume,
            config = SurfaceMeshConfig(
                enableGapClosure = true,
                enableFloorWallCompletion = true,
                minIslandTriangles = 12,
                edgePreservingSmoothIterations = 1
            )
        )

        assertTrue(
            "4-wall perimeter completion should synthesize missing East & South walls (completed=${completed.triangleCount}, raw=${raw.triangleCount})",
            completed.triangleCount > raw.triangleCount + 150
        )
    }

    @Test
    fun honestReadinessCheck_flagsIncompleteOneWallScanAsInsufficient() {
        val volume = ScalableTsdfVolume(voxelSizeMeters = 0.04f, truncationMeters = 0.12f)
        // Seed only 1 single wall in front of camera (no floor, missing 6+ sectors)
        for (vx in -8..8) {
            for (vy in 10..28) {
                volume.putVoxel(vx, vy, -20, ScalableTsdfVolume.Voxel(tsdf = 0.0f, weight = 1.5f))
            }
        }
        val cov = volume.computeRoomCoverage(
            planes = emptyList(),
            triangleCount = 260,
            referenceOrigin = Vec3(0f, 1.38f, 0f),
            photoCount = 3,
            photoSectorMask = 1,
            hasDownwardFloorPhoto = false,
            poseStabilityPercent = 100
        )
        assertTrue("Single-wall scan must stay low (actual=${cov.coveragePercent}%)", cov.coveragePercent < 45)
        assertEquals("Single-wall scan must NOT claim READY_FULL_3D", ReadinessVerdict.INSUFFICIENT, cov.verdict)
        assertFalse("isCompleteEnough must be false", cov.isCompleteEnough)
        assertTrue("missingSummary should explain what is missing", cov.missingSummary.isNotBlank())
    }

    @Test
    fun liveTapToMeasure_computesExactDistanceAndVerticalHeight() {
        // Camera at (0, 1.4, 0) looking straight down -Z toward back wall at z = -2.0m
        val camToWorld = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 1.4f, 0f, 1f
        )
        val vpW = 1000f
        val vpH = 1000f

        // 1. Center screen ray hits back wall at (0, 1.4, -2.0)
        val centerHit = CameraXImuTracker.raycastMeasurementPoint(
            normX = 0.5f,
            normY = 0.5f,
            camToWorld = camToWorld,
            viewportWidth = vpW,
            viewportHeight = vpH,
            roomHalfW = 2.5f,
            roomHalfD = 2.0f,
            ceilingH = 2.8f
        )!!
        assertEquals(0f, centerHit.x, 0.02f)
        assertEquals(1.4f, centerHit.y, 0.02f)
        assertEquals(-2.0f, centerHit.z, 0.02f)

        // 2. Tap right of center on the same wall -> horizontal distance = 2.0 * tan(30deg) * 0.5 * 2 = ~1.155m
        val rightHit = CameraXImuTracker.raycastMeasurementPoint(
            normX = 1.0f,
            normY = 0.5f,
            camToWorld = camToWorld,
            viewportWidth = vpW,
            viewportHeight = vpH,
            roomHalfW = 2.5f,
            roomHalfD = 2.0f,
            ceilingH = 2.8f
        )!!
        val expectedHoriz = 2.0f * kotlin.math.tan(Math.toRadians(30.0)).toFloat()
        assertEquals(expectedHoriz, centerHit.distanceTo(rightHit), 0.04f)

        // 3. Vertical plumb-line height from floor base (0, 0, -2.0) to top-edge tap at center (y=1.4m)
        val baseOnFloor = Vec3(0f, 0f, -2.0f)
        val topPoint = CameraXImuTracker.raycastVerticalHeightPoint(
            basePoint = baseOnFloor,
            normX = 0.5f,
            normY = 0.5f,
            camToWorld = camToWorld,
            viewportWidth = vpW,
            viewportHeight = vpH
        )
        assertEquals(0f, topPoint.x, 0.01f)
        assertEquals(-2.0f, topPoint.z, 0.01f)
        assertEquals(1.4f, topPoint.y - baseOnFloor.y, 0.03f)
    }
}


