package com.example.spatial

import java.io.BufferedReader
import java.io.File
import java.io.FileReader

/**
 * Parses standard ASCII .ply meshes (both legacy `x y z r g b` and Mobile3DRecon
 * `x y z nx ny nz r g b` with smooth vertex normals) exported by VoxelScan or external scanners.
 */
object PlyParser {

    fun parseFile(file: File): ReconstructedModel {
        if (!file.exists()) {
            return ReconstructedModel(emptyList(), emptyList(), BoundingBox3D.EMPTY)
        }

        var vertexCount = 0
        var faceCount = 0
        val vertexProps = ArrayList<String>(12)
        var inVertexHeader = false

        val points = ArrayList<Point3D>(8192)
        val normals = ArrayList<Vec3>(8192)
        val faces = ArrayList<TriangleFace>(8192)

        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY

        BufferedReader(FileReader(file), 64 * 1024).use { reader ->
            var line: String? = reader.readLine()
            while (line != null) {
                val trimmed = line.trim()
                when {
                    trimmed.startsWith("element vertex ") -> {
                        vertexCount = trimmed.removePrefix("element vertex ").trim().toIntOrNull() ?: 0
                        inVertexHeader = true
                    }
                    trimmed.startsWith("element face ") -> {
                        faceCount = trimmed.removePrefix("element face ").trim().toIntOrNull() ?: 0
                        inVertexHeader = false
                    }
                    trimmed.startsWith("element ") -> {
                        inVertexHeader = false
                    }
                    inVertexHeader && trimmed.startsWith("property ") -> {
                        val tokens = trimmed.split(Regex("\\s+"))
                        if (tokens.size >= 3) {
                            vertexProps.add(tokens.last().lowercase())
                        }
                    }
                    trimmed == "end_header" -> break
                }
                line = reader.readLine()
            }

            val ix = vertexProps.indexOf("x").let { if (it >= 0) it else 0 }
            val iy = vertexProps.indexOf("y").let { if (it >= 0) it else 1 }
            val iz = vertexProps.indexOf("z").let { if (it >= 0) it else 2 }
            val inx = vertexProps.indexOf("nx")
            val iny = vertexProps.indexOf("ny")
            val inz = vertexProps.indexOf("nz")
            val ir = vertexProps.indexOf("red").let { if (it >= 0) it else vertexProps.indexOf("r") }
            val ig = vertexProps.indexOf("green").let { if (it >= 0) it else vertexProps.indexOf("g") }
            val ib = vertexProps.indexOf("blue").let { if (it >= 0) it else vertexProps.indexOf("b") }
            val hasNormals = inx >= 0 && iny >= 0 && inz >= 0

            var readVertices = 0
            while (readVertices < vertexCount) {
                val vLine = reader.readLine() ?: break
                val parts = vLine.trim().split(Regex("\\s+"))
                if (parts.size >= 3) {
                    val x = parts.getOrNull(ix)?.toFloatOrNull() ?: continue
                    val y = parts.getOrNull(iy)?.toFloatOrNull() ?: continue
                    val z = parts.getOrNull(iz)?.toFloatOrNull() ?: continue
                    val r = (if (ir >= 0) parts.getOrNull(ir) else parts.getOrNull(3))
                        ?.toFloatOrNull()?.toInt()?.coerceIn(0, 255) ?: 168
                    val g = (if (ig >= 0) parts.getOrNull(ig) else parts.getOrNull(4))
                        ?.toFloatOrNull()?.toInt()?.coerceIn(0, 255) ?: 182
                    val b = (if (ib >= 0) parts.getOrNull(ib) else parts.getOrNull(5))
                        ?.toFloatOrNull()?.toInt()?.coerceIn(0, 255) ?: 196

                    points.add(Point3D(x, y, z, r, g, b))
                    if (hasNormals) {
                        val nx = parts.getOrNull(inx)?.toFloatOrNull() ?: 0f
                        val ny = parts.getOrNull(iny)?.toFloatOrNull() ?: 1f
                        val nz = parts.getOrNull(inz)?.toFloatOrNull() ?: 0f
                        normals.add(Vec3(nx, ny, nz).normalized())
                    }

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

        return ReconstructedModel(
            points = points,
            faces = faces,
            bounds = bounds,
            normals = if (normals.size == points.size) normals else emptyList()
        )
    }
}
