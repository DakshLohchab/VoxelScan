package com.example.spatial

import android.graphics.BitmapFactory
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RoomPhotoExportIntegrationTest {
    @Test
    fun depthAndCameraPacketBecomeReloadablePhotoTexturedScan() {
        val width = 40
        val height = 30
        val identity = FloatArray(16) { if (it % 5 == 0) 1f else 0f }
        val red = 0xB23214
        val green = 0x36AB42
        val photo = CameraColorImage(160, 120, IntArray(160 * 120) {
            if (it % 160 < 80) red else green
        })
        val packet = CapturedArFramePacket(
            timestampNs = 1_000_000L,
            camToWorld = identity,
            worldToCam = identity,
            tx = 0f,
            ty = 0f,
            tz = 0f,
            qx = 0f,
            qy = 0f,
            qz = 0f,
            qw = 1f,
            imgWidth = 160,
            imgHeight = 120,
            fx = 130f,
            fy = 130f,
            cx = 80f,
            cy = 60f,
            depthWidth = width,
            depthHeight = height,
            depthMeters = FloatArray(width * height) { 1.6f },
            depthConfidence = FloatArray(width * height) { 0.9f },
            validDepthPixels = width * height,
            colorWidth = width,
            colorHeight = height,
            rgbPacked = IntArray(width * height) { 0xBDC4CC },
            luma = ByteArray(width * height) { 194.toByte() },
            meanLuma = 194f,
            photo = photo
        )

        val accumulator = VoxelPointCloudAccumulator()
        assertEquals(DepthSourceMode.ARCORE_DEPTH, accumulator.ingestCapturedArPacket(packet).depthSource)
        val directory = Files.createTempDirectory("voxelscan-photo-export").toFile()
        try {
            val scan = accumulator.buildModelAndExport(directory, "wall", completeRoom = false)
            val mesh = PlyParser.parseFile(scan.plyFile).toGpuMeshSnapshot()
            assertTrue(mesh.triangleCount > 40)
            assertEquals(scan.triangleCount, mesh.triangleCount)
            val texture = checkNotNull(
                MeshExporters.readGlbPhotoTexture(checkNotNull(scan.glbFile), mesh.indices.size)
            )
            assertEquals(mesh.indices.size * 2, texture.cornerUv.size)
            val bitmap = BitmapFactory.decodeByteArray(texture.png, 0, texture.png.size)
            assertNotNull(bitmap)
            try {
                val pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                assertTrue("Atlas should retain both camera colors despite gray geometry", pixels.any { it and 0xFFFFFF == red })
                assertTrue("Atlas should retain both camera colors despite gray geometry", pixels.any { it and 0xFFFFFF == green })
            } finally {
                bitmap.recycle()
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun cameraXImuPacketsBuildPhotoTextured3DRoomWithoutArCore() {
        val accumulator = VoxelPointCloudAccumulator()
        val w = 64
        val h = 48
        val teal = 0x2A9D8F
        val coral = 0xE76F51
        val photo = CameraColorImage(160, 120, IntArray(160 * 120) {
            if (it % 160 < 80) teal else coral
        })
        val luma = ByteArray(w * h) { if (it % w < w / 2) 160.toByte() else 120.toByte() }
        val rgb = IntArray(w * h) { if (it % w < w / 2) teal else coral }

        // Simulate 4 CameraX + IMU frames panning gently with slight sideways translation
        for (step in 0 until 4) {
            val angle = step * 0.22f
            val c = kotlin.math.cos(angle)
            val s = kotlin.math.sin(angle)
            val tx = step * 0.08f
            val ty = 1.38f
            val tz = 0f
            val camToWorld = floatArrayOf(
                c, 0f, -s, 0f,
                0f, 1f, 0f, 0f,
                s, 0f, c, 0f,
                tx, ty, tz, 1f
            )
            val worldToCam = FloatArray(16)
            android.opengl.Matrix.invertM(worldToCam, 0, camToWorld, 0)

            val packet = CapturedArFramePacket(
                timestampNs = (step + 1) * 200_000_000L,
                camToWorld = camToWorld,
                worldToCam = worldToCam,
                tx = tx,
                ty = ty,
                tz = tz,
                qx = 0f,
                qy = kotlin.math.sin(angle * 0.5f),
                qz = 0f,
                qw = kotlin.math.cos(angle * 0.5f),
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
            val res = accumulator.ingestCameraXImuPacket(packet)
            assertEquals(DepthSourceMode.CAMERAX_IMU_MVS, res.depthSource)
        }

        assertTrue("CameraX+IMU should build live triangles", accumulator.triangleCount() > 40)
        assertTrue("CameraX+IMU should capture RoomPhotos", accumulator.photoCount() >= 2)
        assertTrue("CameraX+IMU should advance room coverage above 0%", accumulator.snapshotCoverage().coveragePercent > 0)

        val dir = Files.createTempDirectory("voxelscan-camerax-imu-test").toFile()
        try {
            val built = accumulator.buildModelAndExport(dir, "camerax_room", completeRoom = true)
            val glb = checkNotNull(built.glbFile)
            assertTrue("GLB should exist", glb.length() > 256)
            assertTrue("Thumbnail should exist", built.thumbnailFile.exists() && built.thumbnailFile.length() > 512)
            val mesh = PlyParser.parseFile(built.plyFile).toGpuMeshSnapshot()
            val photoTex = checkNotNull(MeshExporters.readGlbPhotoTexture(glb, mesh.indices.size))
            assertTrue("Baked photo atlas PNG should be non-empty", photoTex.png.isNotEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun realisticDemoRoomBakesColorfulPhotoTexturedGlbAndThumbnail() {
        val accumulator = VoxelPointCloudAccumulator()
        for (step in 0 until 16) {
            accumulator.ingestSimulatedRoomSweep(stepIndex = step, roomVariant = 0)
        }
        assertTrue("Demo Room should capture procedural RoomPhotos", accumulator.photoCount() >= 6)
        assertTrue("Demo Room coverage should be high", accumulator.snapshotCoverage().coveragePercent >= 50)

        val dir = Files.createTempDirectory("voxelscan-demo-photo-test").toFile()
        try {
            val built = accumulator.buildModelAndExport(dir, "demo_colorful", completeRoom = true)
            val mesh = PlyParser.parseFile(built.plyFile).toGpuMeshSnapshot()
            val texture = checkNotNull(
                MeshExporters.readGlbPhotoTexture(checkNotNull(built.glbFile), mesh.indices.size)
            )
            val bmp = BitmapFactory.decodeByteArray(texture.png, 0, texture.png.size)
            assertNotNull("Demo Room photo atlas should decode cleanly", bmp)
            try {
                val pixels = IntArray(bmp!!.width * bmp.height)
                bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                val distinctColors = pixels.asSequence().map { it and 0xF0F0F0 }.toSet().size
                assertTrue(
                    "Demo Room atlas should have rich colorful variety (distinct quantized colors=$distinctColors)",
                    distinctColors >= 24
                )
            } finally {
                bmp?.recycle()
            }
            assertTrue("Demo Room thumbnail should be written", built.thumbnailFile.exists() && built.thumbnailFile.length() > 1000)
        } finally {
            dir.deleteRecursively()
        }
    }
}
