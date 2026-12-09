package com.example.spatial

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomPhotoBakerTest {
    private val mesh = GpuMeshSnapshot(
        positions = floatArrayOf(-0.3f, 0.3f, -2f, 0.3f, 0.3f, -2f, -0.3f, -0.3f, -2f),
        normals = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 1f),
        colors = FloatArray(9),
        indices = intArrayOf(0, 1, 2),
        vertexCount = 3,
        triangleCount = 1,
        bounds = BoundingBox3D(-0.3f, -0.3f, -2f, 0.3f, 0.3f, -2f),
        version = 1L
    )

    @Test
    fun bakesDifferentPixelColorsAcrossOneTriangle() {
        val atlas = checkNotNull(RoomPhotoBaker.bake(mesh, listOf(photo(depthMeters = 2f))))
        val texels = atlas.pixels.toSet()
        assertTrue(0xFFB23214.toInt() in texels)
        assertTrue(0xFF36AB42.toInt() in texels)
        assertTrue(atlas.cornerUv.all { it in 0f..1f })
    }

    @Test
    fun rejectsColorFromAnObjectInFrontOfTheMesh() {
        assertNull(RoomPhotoBaker.bake(mesh, listOf(photo(depthMeters = 1f))))
    }

    @Test
    fun texturedGlbEmbedsItsTextureAndUsesCornerUvs() {
        val atlas = checkNotNull(RoomPhotoBaker.bake(mesh, listOf(photo(depthMeters = 2f))))
        val png = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGPYZCQCAAKSAPmcnNKsAAAAAElFTkSuQmCC"
        )
        val file = File.createTempFile("room-photo-test", ".glb")
        try {
            val positions = mesh.positions.copyOf().apply { this[0] = -0.3000123f }
            MeshExporters.writeGlb(file, mesh.copy(positions = positions, photoTexture = ScanPhotoTexture(atlas.cornerUv, png)))
            val bytes = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(0x46546C67, bytes.int)
            assertEquals(2, bytes.int)
            assertEquals(bytes.capacity(), bytes.int)
            val jsonSize = bytes.int
            assertEquals(0x4E4F534A, bytes.int)
            val json = String(ByteArray(jsonSize).also(bytes::get), Charsets.UTF_8)
            assertTrue(json.contains("TEXCOORD_0"))
            assertTrue(json.contains("KHR_materials_unlit"))
            assertTrue(json.contains(""""min":[-0.3000123,"""))
            assertEquals(bytes.capacity() - bytes.position() - 8, bytes.int)
            assertEquals(0x004E4942, bytes.int)
            bytes.position(bytes.position() + 3 * 12 * 2)
            val uv = FloatArray(6) { bytes.float }
            assertArrayEquals(atlas.cornerUv, uv, 0f)
            bytes.position(bytes.position() + 3 * Int.SIZE_BYTES)
            assertArrayEquals(png, ByteArray(png.size).also(bytes::get))
        } finally {
            file.delete()
        }
    }

    private fun photo(depthMeters: Float): RoomPhoto {
        val size = 32
        val identity = FloatArray(16) { if (it % 5 == 0) 1f else 0f }
        val image = CameraColorImage(size, size, IntArray(size * size) {
            if (it % size < size / 2) 0xB23214 else 0x36AB42
        })
        val depth = RefinedDepthFrame(
            width = size,
            height = size,
            depthMeters = FloatArray(size * size) { depthMeters },
            confidence = FloatArray(size * size) { 1f },
            rgbPacked = image.pixels,
            camToWorld = identity,
            worldToCam = identity,
            fx = 48f,
            fy = 48f,
            cx = 16f,
            cy = 16f,
            source = DepthSourceMode.ARCORE_DEPTH,
            meanLuma = 115f
        )
        return RoomPhoto(image, depth, depth.fx, depth.fy, depth.cx, depth.cy)
    }
}
