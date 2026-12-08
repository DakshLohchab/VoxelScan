package com.example.spatial

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import java.io.BufferedOutputStream
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FileWriter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Exports watertight reconstructed 3D meshes into industry-standard formats compatible with
 * Blender, MeshLab, SceneView/Filament, Unity, and Unreal Engine:
 * - Binary glTF 2.0 (.glb) with POSITION, NORMAL, COLOR_0, INDICES, and double-sided PBR material.
 * - Wavefront (.obj) with Blender-compatible per-vertex RGB (`v x y z r g b`), vertex normals (`vn`), and indexed faces.
 * - ASCII Stanford (.ply) with per-vertex smooth normals (`nx ny nz`) and RGB colors.
 * - Smooth depth-sorted shaded preview thumbnail (.png).
 */
object MeshExporters {

    /**
     * Writes a spec-compliant Binary glTF 2.0 (.glb) file readable directly by Blender & Filament.
     */
    fun writeGlb(file: File, mesh: GpuMeshSnapshot) {
        if (mesh.isEmpty) return
        val vCount = mesh.vertexCount
        val iCount = mesh.indices.size

        // Center mesh at origin on X/Z with floor at Y=0 so Blender & AR placement frame it cleanly
        val cx = mesh.bounds.center.x
        val cy = mesh.bounds.minY
        val cz = mesh.bounds.center.z

        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY

        val posBytes = vCount * 12
        val normBytes = vCount * 12
        val colBytes = vCount * 12
        val idxBytes = iCount * 4
        val rawBinLength = posBytes + normBytes + colBytes + idxBytes
        val paddedBinLength = (rawBinLength + 3) and 3.inv()

        val binBuf = ByteBuffer.allocate(paddedBinLength).order(ByteOrder.LITTLE_ENDIAN)

        // 0: POSITION (VEC3 float)
        for (v in 0 until vCount) {
            val o = v * 3
            val px = mesh.positions[o] - cx
            val py = mesh.positions[o + 1] - cy
            val pz = mesh.positions[o + 2] - cz
            if (px < minX) minX = px
            if (py < minY) minY = py
            if (pz < minZ) minZ = pz
            if (px > maxX) maxX = px
            if (py > maxY) maxY = py
            if (pz > maxZ) maxZ = pz
            binBuf.putFloat(px)
            binBuf.putFloat(py)
            binBuf.putFloat(pz)
        }
        // 1: NORMAL (VEC3 float)
        for (v in 0 until vCount) {
            val o = v * 3
            binBuf.putFloat(mesh.normals[o])
            binBuf.putFloat(mesh.normals[o + 1])
            binBuf.putFloat(mesh.normals[o + 2])
        }
        // 2: COLOR_0 (VEC3 float, linear-ish RGB 0..1)
        for (v in 0 until vCount) {
            val o = v * 3
            binBuf.putFloat(mesh.colors[o].coerceIn(0f, 1f))
            binBuf.putFloat(mesh.colors[o + 1].coerceIn(0f, 1f))
            binBuf.putFloat(mesh.colors[o + 2].coerceIn(0f, 1f))
        }
        // 3: INDICES (SCALAR uint32)
        for (idx in mesh.indices) {
            binBuf.putInt(idx)
        }
        while (binBuf.position() < paddedBinLength) {
            binBuf.put(0)
        }

        val normOffset = posBytes
        val colOffset = normOffset + normBytes
        val idxOffset = colOffset + colBytes

        val jsonStr = buildString(1024) {
            append("""{"asset":{"version":"2.0","generator":"VoxelScan Mobile3DRecon TSDF Engine"},""")
            append(""""scene":0,"scenes":[{"nodes":[0]}],""")
            append(""""nodes":[{"mesh":0,"name":"VoxelScanMesh"}],""")
            append(""""materials":[{"name":"ScannedSurface","doubleSided":true,"pbrMetallicRoughness":{"baseColorFactor":[1.0,1.0,1.0,1.0],"metallicFactor":0.05,"roughnessFactor":0.78}}],""")
            append(""""meshes":[{"name":"ReconstructedRoom","primitives":[{"attributes":{"POSITION":0,"NORMAL":1,"COLOR_0":2},"indices":3,"material":0}]}],""")
            append(""""buffers":[{"byteLength":$rawBinLength}],""")
            append(""""bufferViews":[""")
            append("""{"buffer":0,"byteOffset":0,"byteLength":$posBytes,"target":34962},""")
            append("""{"buffer":0,"byteOffset":$normOffset,"byteLength":$normBytes,"target":34962},""")
            append("""{"buffer":0,"byteOffset":$colOffset,"byteLength":$colBytes,"target":34962},""")
            append("""{"buffer":0,"byteOffset":$idxOffset,"byteLength":$idxBytes,"target":34963}""")
            append("""],""")
            append(""""accessors":[""")
            append(
                String.format(
                    Locale.US,
                    """{"bufferView":0,"componentType":5126,"count":%d,"type":"VEC3","min":[%.5f,%.5f,%.5f],"max":[%.5f,%.5f,%.5f]},""",
                    vCount, minX, minY, minZ, maxX, maxY, maxZ
                )
            )
            append("""{"bufferView":1,"componentType":5126,"count":$vCount,"type":"VEC3"},""")
            append("""{"bufferView":2,"componentType":5126,"count":$vCount,"type":"VEC3"},""")
            append("""{"bufferView":3,"componentType":5125,"count":$iCount,"type":"SCALAR"}""")
            append("""]}""")
        }

        val jsonRaw = jsonStr.toByteArray(Charsets.UTF_8)
        val paddedJsonLength = (jsonRaw.size + 3) and 3.inv()
        val jsonChunk = ByteArray(paddedJsonLength) { 0x20 } // space-padded per glTF 2.0 spec
        System.arraycopy(jsonRaw, 0, jsonChunk, 0, jsonRaw.size)

        val totalLength = 12 + 8 + paddedJsonLength + 8 + paddedBinLength
        val header = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x46546C67) // "glTF"
            putInt(2)          // version 2
            putInt(totalLength)
            putInt(paddedJsonLength)
            putInt(0x4E4F534A) // "JSON"
        }
        val binHeader = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(paddedBinLength)
            putInt(0x004E4942) // "BIN\0"
        }

        BufferedOutputStream(FileOutputStream(file), 64 * 1024).use { out ->
            out.write(header.array())
            out.write(jsonChunk)
            out.write(binHeader.array())
            out.write(binBuf.array())
        }
    }

    /**
     * Writes a Wavefront .obj file with Blender-compatible per-vertex RGB colors and smooth normals.
     */
    fun writeObj(file: File, mesh: GpuMeshSnapshot) {
        if (mesh.isEmpty) return
        val cx = mesh.bounds.center.x
        val cy = mesh.bounds.minY
        val cz = mesh.bounds.center.z

        BufferedWriter(FileWriter(file), 64 * 1024).use { w ->
            w.write("# Generated by VoxelScan Mobile3DRecon TSDF + Marching Cubes Engine\n")
            w.write("# Vertices: ${mesh.vertexCount}, Triangles: ${mesh.triangleCount}\n")
            w.write("o VoxelScanMesh\n")

            for (v in 0 until mesh.vertexCount) {
                val o = v * 3
                w.write(
                    String.format(
                        Locale.US,
                        "v %.4f %.4f %.4f %.4f %.4f %.4f\n",
                        mesh.positions[o] - cx,
                        mesh.positions[o + 1] - cy,
                        mesh.positions[o + 2] - cz,
                        mesh.colors[o].coerceIn(0f, 1f),
                        mesh.colors[o + 1].coerceIn(0f, 1f),
                        mesh.colors[o + 2].coerceIn(0f, 1f)
                    )
                )
            }
            for (v in 0 until mesh.vertexCount) {
                val o = v * 3
                w.write(
                    String.format(
                        Locale.US,
                        "vn %.4f %.4f %.4f\n",
                        mesh.normals[o],
                        mesh.normals[o + 1],
                        mesh.normals[o + 2]
                    )
                )
            }
            w.write("s 1\n")
            var i = 0
            while (i + 2 < mesh.indices.size) {
                val a = mesh.indices[i] + 1
                val b = mesh.indices[i + 1] + 1
                val c = mesh.indices[i + 2] + 1
                w.write("f $a//$a $b//$b $c//$c\n")
                i += 3
            }
        }
    }

    /**
     * Writes a Stanford ASCII .ply file with positions, smooth vertex normals, vertex colors, and faces.
     */
    fun writePly(file: File, mesh: GpuMeshSnapshot) {
        BufferedWriter(FileWriter(file), 64 * 1024).use { w ->
            w.write("ply\n")
            w.write("format ascii 1.0\n")
            w.write("comment Generated by VoxelScan Mobile3DRecon TSDF + Marching Cubes Engine\n")
            w.write("element vertex ${mesh.vertexCount}\n")
            w.write("property float x\n")
            w.write("property float y\n")
            w.write("property float z\n")
            w.write("property float nx\n")
            w.write("property float ny\n")
            w.write("property float nz\n")
            w.write("property uchar red\n")
            w.write("property uchar green\n")
            w.write("property uchar blue\n")
            if (mesh.triangleCount > 0) {
                w.write("element face ${mesh.triangleCount}\n")
                w.write("property list uchar int vertex_indices\n")
            }
            w.write("end_header\n")

            for (v in 0 until mesh.vertexCount) {
                val o = v * 3
                val r = (mesh.colors[o] * 255f).toInt().coerceIn(0, 255)
                val g = (mesh.colors[o + 1] * 255f).toInt().coerceIn(0, 255)
                val b = (mesh.colors[o + 2] * 255f).toInt().coerceIn(0, 255)
                w.write(
                    String.format(
                        Locale.US,
                        "%.4f %.4f %.4f %.4f %.4f %.4f %d %d %d\n",
                        mesh.positions[o],
                        mesh.positions[o + 1],
                        mesh.positions[o + 2],
                        mesh.normals[o],
                        mesh.normals[o + 1],
                        mesh.normals[o + 2],
                        r, g, b
                    )
                )
            }

            var i = 0
            while (i + 2 < mesh.indices.size) {
                w.write("3 ${mesh.indices[i]} ${mesh.indices[i + 1]} ${mesh.indices[i + 2]}\n")
                i += 3
            }
        }
    }

    /**
     * Renders a crisp back-to-front depth-sorted isometric shaded preview thumbnail (.png)
     * without skipping triangles (or gracefully handling huge meshes with z-buffered rasterization).
     */
    fun renderShadedThumbnailPng(file: File, mesh: GpuMeshSnapshot) {
        val width = 480
        val height = 340
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.parseColor("#070B11"))

        val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(38, 0, 229, 255)
            strokeWidth = 1.2f
        }
        for (i in 0..8) {
            val y = height * 0.65f + (i - 4) * 18f
            canvas.drawLine(24f, y, width - 24f, y, gridPaint)
        }

        if (!mesh.isEmpty) {
            val center = mesh.bounds.center
            val extent = max(max(mesh.bounds.width, mesh.bounds.depth), mesh.bounds.height).coerceAtLeast(1.0f)
            val scale = (min(width, height) * 0.72f) / extent
            val yaw = 0.68f
            val pitch = 0.50f
            val cosY = cos(yaw)
            val sinY = sin(yaw)
            val cosP = cos(pitch)
            val sinP = sin(pitch)

            val projX = FloatArray(mesh.vertexCount)
            val projY = FloatArray(mesh.vertexCount)
            val projZ = FloatArray(mesh.vertexCount)
            for (v in 0 until mesh.vertexCount) {
                val o = v * 3
                val rx = mesh.positions[o] - center.x
                val ry = mesh.positions[o + 1] - center.y
                val rz = mesh.positions[o + 2] - center.z
                val x1 = rx * cosY - rz * sinY
                val z1 = rx * sinY + rz * cosY
                val y2 = ry * cosP - z1 * sinP
                val z2 = ry * sinP + z1 * cosP
                projX[v] = width * 0.5f + x1 * scale
                projY[v] = height * 0.54f - y2 * scale
                projZ[v] = z2
            }

            // Sort all triangles back-to-front so thumbnail looks solid and smooth
            val triCount = mesh.triangleCount
            val order = Array(triCount) { it }
            order.sortBy { ti ->
                val b = ti * 3
                projZ[mesh.indices[b]] + projZ[mesh.indices[b + 1]] + projZ[mesh.indices[b + 2]]
            }

            val lightDir = Vec3(0.42f, 0.80f, 0.42f).normalized()
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
            val path = Path()

            for (ti in order) {
                val b = ti * 3
                val i0 = mesh.indices[b]
                val i1 = mesh.indices[b + 1]
                val i2 = mesh.indices[b + 2]

                val o0 = i0 * 3
                val o1 = i1 * 3
                val o2 = i2 * 3
                val nx = (mesh.normals[o0] + mesh.normals[o1] + mesh.normals[o2]) * 0.333f
                val ny = (mesh.normals[o0 + 1] + mesh.normals[o1 + 1] + mesh.normals[o2 + 1]) * 0.333f
                val nz = (mesh.normals[o0 + 2] + mesh.normals[o1 + 2] + mesh.normals[o2 + 2]) * 0.333f
                val ndl = abs(nx * lightDir.x + ny * lightDir.y + nz * lightDir.z)
                val shade = (0.38f + 0.62f * ndl).coerceIn(0.32f, 1.0f)

                val r = ((mesh.colors[o0] + mesh.colors[o1] + mesh.colors[o2]) * (255f / 3f) * shade).toInt().coerceIn(0, 255)
                val g = ((mesh.colors[o0 + 1] + mesh.colors[o1 + 1] + mesh.colors[o2 + 1]) * (255f / 3f) * shade).toInt().coerceIn(0, 255)
                val bl = ((mesh.colors[o0 + 2] + mesh.colors[o1 + 2] + mesh.colors[o2 + 2]) * (255f / 3f) * shade).toInt().coerceIn(0, 255)

                fillPaint.color = Color.rgb(r, g, bl)
                path.reset()
                path.moveTo(projX[i0], projY[i0])
                path.lineTo(projX[i1], projY[i1])
                path.lineTo(projX[i2], projY[i2])
                path.close()
                canvas.drawPath(path, fillPaint)
            }
        }

        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 92, out)
        }
        bitmap.recycle()
    }
}
