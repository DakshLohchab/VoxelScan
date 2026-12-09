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
}
