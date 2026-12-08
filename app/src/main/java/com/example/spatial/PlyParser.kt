package com.example.spatial

import java.io.BufferedReader
import java.io.File
import java.io.FileReader

/**
 * Parses standard ASCII .ply vertex-colored point clouds and triangle meshes
 * exported by VoxelPointCloudAccumulator or external 3D scanners.
 */
object PlyParser {

    fun parseFile(file: File): ReconstructedModel {
        if (!file.exists()) {
            return ReconstructedModel(emptyList(), emptyList(), BoundingBox3D.EMPTY)
        }

        var vertexCount = 0
        var faceCount = 0
        val points = ArrayList<Point3D>(4096)
        val faces = ArrayList<TriangleFace>(4096)

        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY

        BufferedReader(FileReader(file), 32 * 1024).use { reader ->
            var line: String? = reader.readLine()
            while (line != null) {
                val trimmed = line.trim()
                if (trimmed.startsWith("element vertex ")) {
                    vertexCount = trimmed.removePrefix("element vertex ").trim().toIntOrNull() ?: 0
                } else if (trimmed.startsWith("element face ")) {
                    faceCount = trimmed.removePrefix("element face ").trim().toIntOrNull() ?: 0
                } else if (trimmed == "end_header") {
                    break
                }
                line = reader.readLine()
            }

            var readVertices = 0
            while (readVertices < vertexCount) {
                val vLine = reader.readLine() ?: break
                val parts = vLine.trim().split(Regex("\\s+"))
                if (parts.size >= 3) {
                    val x = parts[0].toFloatOrNull() ?: continue
                    val y = parts[1].toFloatOrNull() ?: continue
                    val z = parts[2].toFloatOrNull() ?: continue
                    val r = parts.getOrNull(3)?.toIntOrNull()?.coerceIn(0, 255) ?: 0
                    val g = parts.getOrNull(4)?.toIntOrNull()?.coerceIn(0, 255) ?: 229
                    val b = parts.getOrNull(5)?.toIntOrNull()?.coerceIn(0, 255) ?: 255
                    points.add(Point3D(x, y, z, r, g, b))
                    if (x < minX) minX = x
                    if (y < minY) minY = y
                    if (z < minZ) minZ = z
                    if (x > maxX) maxX = x
                    if (y > maxY) maxY = y
                    if (z > maxZ) maxZ = z
                    readVertices++
                }
            }

            var readFaces = 0
            while (readFaces < faceCount) {
                val fLine = reader.readLine() ?: break
                val parts = fLine.trim().split(Regex("\\s+"))
                if (parts.size >= 4) {
                    val count = parts[0].toIntOrNull() ?: 0
                    if (count >= 3) {
                        val i0 = parts[1].toIntOrNull()
                        val i1 = parts[2].toIntOrNull()
                        val i2 = parts[3].toIntOrNull()
                        if (i0 != null && i1 != null && i2 != null &&
                            i0 in points.indices && i1 in points.indices && i2 in points.indices
                        ) {
                            faces.add(TriangleFace(i0, i1, i2))
                        }
                    }
                    readFaces++
                }
            }
        }

        val bounds = if (points.isEmpty()) {
            BoundingBox3D.EMPTY
        } else {
            BoundingBox3D(minX, minY, minZ, maxX, maxY, maxZ)
        }

        return ReconstructedModel(points = points, faces = faces, bounds = bounds)
    }
}
