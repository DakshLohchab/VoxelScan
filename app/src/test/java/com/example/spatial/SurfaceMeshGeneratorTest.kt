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
            referenceOrigin = Vec3(0f, 1.4f, 0f)
        )
        assertTrue("Floor should be detected as ready", coverage.floorReady)
        assertTrue("360° walls should cover >= 6 sectors (actual=${coverage.wallSectorsCovered})", coverage.wallSectorsCovered >= 6)
        assertTrue("Coverage percent should be high (actual=${coverage.coveragePercent})", coverage.coveragePercent >= 80)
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
}

