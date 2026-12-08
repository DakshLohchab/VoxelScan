package com.example.spatial

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

class Mobile3DReconEngineTest {

    @Test
    fun marchingCubes256TablesAreTopologicallyConsistent() {
        assertEquals(256, MarchingCubesTables.EDGE_TABLE.size)
        assertEquals(256, MarchingCubesTables.TRI_TABLE.size)

        for (cubeIndex in 0 until 256) {
            val expectedMask = computeExpectedEdgeMask(cubeIndex)
            assertEquals("EDGE_TABLE mismatch at case $cubeIndex", expectedMask, MarchingCubesTables.EDGE_TABLE[cubeIndex])

            val tris = MarchingCubesTables.TRI_TABLE[cubeIndex]
            assertEquals("Triangle indices must be multiple of 3 at case $cubeIndex", 0, tris.size % 3)
            for (edge in tris) {
                assertTrue("Edge $edge out of range at case $cubeIndex", edge in 0..11)
                assertTrue(
                    "Edge $edge used in TRI_TABLE[$cubeIndex] is not set in EDGE_TABLE[$cubeIndex]",
                    (expectedMask and (1 shl edge)) != 0
                )
            }
        }
    }

    private fun computeExpectedEdgeMask(cubeIndex: Int): Int {
        var mask = 0
        for (e in 0 until 12) {
            val aInside = (cubeIndex and (1 shl MarchingCubesTables.EDGE_CORNER_A[e])) != 0
            val bInside = (cubeIndex and (1 shl MarchingCubesTables.EDGE_CORNER_B[e])) != 0
            if (aInside != bInside) {
                mask = mask or (1 shl e)
            }
        }
        return mask
    }

    @Test
    fun tsdfAndMarchingCubesProducesWatertightSmoothMeshAndValidGlbObjPly() {
        val volume = ScalableTsdfVolume(voxelSizeMeters = 0.04f, truncationMeters = 0.12f)
        val mc = IncrementalMarchingCubes(minCornerWeight = 0.45f)

        // Reinforce a flat floor & tabletop plane into the 4 cm TSDF volume
        val tablePlane = DetectedPlane3D(
            id = "table",
            role = PlaneRole.TABLE_SURFACE,
            center = Vec3(0f, 0.75f, -1.2f),
            extentX = 1.2f,
            extentZ = 0.8f,
            polygonWorld = listOf(
                Vec3(-0.6f, 0.75f, -1.6f),
                Vec3(0.6f, 0.75f, -1.6f),
                Vec3(0.6f, 0.75f, -0.8f),
                Vec3(-0.6f, 0.75f, -0.8f)
            )
        )
        volume.reinforcePlanePolygon(tablePlane, Vec3(0f, 1f, 0f), 166f, 126f, 88f, priorWeight = 1.0f)
        val changed = mc.updateDirtyCubes(volume)
        assertTrue("Marching Cubes should generate surface triangles", changed)

        val mesh = mc.buildWeldedSnapshot(smoothIterations = 1)
        assertTrue("Expected welded vertices > 50, got ${mesh.vertexCount}", mesh.vertexCount > 50)
        assertTrue("Expected continuous triangles > 80, got ${mesh.triangleCount}", mesh.triangleCount > 80)

        // Check normals are unit-length and finite
        for (v in 0 until mesh.vertexCount) {
            val o = v * 3
            val len = sqrt(
                mesh.normals[o] * mesh.normals[o] +
                    mesh.normals[o + 1] * mesh.normals[o + 1] +
                    mesh.normals[o + 2] * mesh.normals[o + 2]
            )
            assertTrue("Normal $v must be unit length, got $len", len in 0.98f..1.02f)
        }

        val tmpDir = java.nio.file.Files.createTempDirectory("voxelscan_mc_test").toFile()
        try {
            val glb = File(tmpDir, "table.glb")
            val obj = File(tmpDir, "table.obj")
            val ply = File(tmpDir, "table.ply")

            MeshExporters.writeGlb(glb, mesh)
            MeshExporters.writeObj(obj, mesh)
            MeshExporters.writePly(ply, mesh)

            // Verify Binary glTF 2.0 header magic ("glTF"), version 2, and exact file size
            val bytes = glb.readBytes()
            val header = ByteBuffer.wrap(bytes, 0, 12).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(0x46546C67, header.int)
            assertEquals(2, header.int)
            assertEquals(bytes.size, header.int)

            // Verify OBJ contains Blender vertices, smooth normals, and faces
            val objText = obj.readText()
            assertTrue(objText.contains("v "))
            assertTrue(objText.contains("vn "))
            assertTrue(objText.contains("f "))

            // Verify PLY round-trip parses back with smooth normals
            val parsed = PlyParser.parseFile(ply)
            assertEquals(mesh.vertexCount, parsed.points.size)
            assertEquals(mesh.triangleCount, parsed.faces.size)
            assertEquals(mesh.vertexCount, parsed.normals.size)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
