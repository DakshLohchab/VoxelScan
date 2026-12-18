package com.example.spatial

import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import org.json.JSONObject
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
        val iCount = mesh.indices.size
        val photo = mesh.photoTexture?.takeIf { it.cornerUv.size == iCount * 2 }
        // A vertex shared by two triangles can have a different UV on each side of the seam.
        val vCount = if (photo == null) mesh.vertexCount else iCount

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
        val appearanceBytes = vCount * if (photo == null) 12 else 8
        val idxBytes = iCount * 4
        val geometryBytes = posBytes + normBytes + appearanceBytes + idxBytes
        val rawBinLength = geometryBytes + (photo?.png?.size ?: 0)
        val paddedBinLength = (rawBinLength + 3) and 3.inv()

        val binBuf = ByteBuffer.allocate(geometryBytes).order(ByteOrder.LITTLE_ENDIAN)

        // 0: POSITION (VEC3 float)
        for (v in 0 until vCount) {
            val o = (if (photo == null) v else mesh.indices[v]) * 3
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
            val o = (if (photo == null) v else mesh.indices[v]) * 3
            binBuf.putFloat(mesh.normals[o])
            binBuf.putFloat(mesh.normals[o + 1])
            binBuf.putFloat(mesh.normals[o + 2])
        }
        // 2: COLOR_0 for legacy meshes, or TEXCOORD_0 for photographed meshes.
        if (photo == null) {
            for (color in mesh.colors) binBuf.putFloat(color.coerceIn(0f, 1f))
        } else {
            for (coordinate in photo.cornerUv) binBuf.putFloat(coordinate)
        }
        for (i in mesh.indices.indices) {
            binBuf.putInt(if (photo == null) mesh.indices[i] else i)
        }

        val normOffset = posBytes
        val appearanceOffset = normOffset + normBytes
        val idxOffset = appearanceOffset + appearanceBytes

        val jsonStr = buildString(1024) {
            append("""{"asset":{"version":"2.0","generator":"VoxelScan Mobile3DRecon TSDF Engine"},""")
            append(""""scene":0,"scenes":[{"nodes":[0]}],""")
            append(""""nodes":[{"mesh":0,"name":"VoxelScanMesh"}],""")
            if (photo == null) {
                append(""""materials":[{"name":"ScannedSurface","doubleSided":true,"pbrMetallicRoughness":{"baseColorFactor":[1.0,1.0,1.0,1.0],"metallicFactor":0.05,"roughnessFactor":0.78}}],""")
                append(""""meshes":[{"name":"ReconstructedRoom","primitives":[{"attributes":{"POSITION":0,"NORMAL":1,"COLOR_0":2},"indices":3,"material":0}]}],""")
            } else {
                append(""""extensionsUsed":["KHR_materials_unlit"],"extras":{"voxelScanCornerTexture":true},""")
                append(""""materials":[{"name":"RoomPhotographs","doubleSided":true,"extensions":{"KHR_materials_unlit":{}},"pbrMetallicRoughness":{"baseColorTexture":{"index":0},"metallicFactor":0,"roughnessFactor":1}}],""")
                append(""""meshes":[{"name":"ReconstructedRoom","primitives":[{"attributes":{"POSITION":0,"NORMAL":1,"TEXCOORD_0":2},"indices":3,"material":0}]}],""")
                append(""""textures":[{"source":0,"sampler":0}],"images":[{"bufferView":4,"mimeType":"image/png"}],""")
                append(""""samplers":[{"magFilter":9729,"minFilter":9729,"wrapS":33071,"wrapT":33071}],""")
            }
            append(""""buffers":[{"byteLength":$rawBinLength}],""")
            append(""""bufferViews":[""")
            append("""{"buffer":0,"byteOffset":0,"byteLength":$posBytes,"target":34962},""")
            append("""{"buffer":0,"byteOffset":$normOffset,"byteLength":$normBytes,"target":34962},""")
            append("""{"buffer":0,"byteOffset":$appearanceOffset,"byteLength":$appearanceBytes,"target":34962},""")
            append("""{"buffer":0,"byteOffset":$idxOffset,"byteLength":$idxBytes,"target":34963}""")
            if (photo != null) {
                append(""",{"buffer":0,"byteOffset":$geometryBytes,"byteLength":${photo.png.size}}""")
            }
            append("""],""")
            append(""""accessors":[""")
            // Use round-trip float precision so accessor bounds match the binary vertex data.
            append("""{"bufferView":0,"componentType":5126,"count":$vCount,"type":"VEC3","min":[$minX,$minY,$minZ],"max":[$maxX,$maxY,$maxZ]},""")
            append("""{"bufferView":1,"componentType":5126,"count":$vCount,"type":"VEC3"},""")
            val appearanceType = if (photo == null) "VEC3" else "VEC2"
            append("""{"bufferView":2,"componentType":5126,"count":$vCount,"type":"$appearanceType"},""")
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
            if (photo != null) out.write(photo.png)
            repeat(paddedBinLength - rawBinLength) { out.write(0) }
        }
    }

    /**
     * Loads the atlas from a VoxelScan GLB alongside its PLY geometry. Both exports preserve
     * triangle order, so the studio can keep the PLY's world coordinates for measurements.
     */
    fun readGlbPhotoTexture(file: File, cornerCount: Int): ScanPhotoTexture? {
        if (!file.isFile || file.length() < 28 || cornerCount <= 0) return null
        RandomAccessFile(file, "r").use { input ->
            fun intLe() = Integer.reverseBytes(input.readInt())
            if (intLe() != 0x46546C67 || intLe() != 2 || intLe().toLong() != input.length()) return null
            val jsonSize = intLe()
            if (intLe() != 0x4E4F534A || jsonSize !in 1..65_536 || jsonSize + 28L > input.length()) return null
            val jsonBytes = ByteArray(jsonSize)
            input.readFully(jsonBytes)
            val json = JSONObject(String(jsonBytes, Charsets.UTF_8))
            if (json.optJSONObject("extras")?.optBoolean("voxelScanCornerTexture") != true) return null
            val binSize = intLe()
            if (intLe() != 0x004E4942 || input.filePointer + binSize != input.length()) return null
            val binStart = input.filePointer

            val uvAccessor = json.getJSONArray("accessors").getJSONObject(2)
            if (uvAccessor.getInt("count") != cornerCount || uvAccessor.getString("type") != "VEC2" ||
                uvAccessor.getInt("componentType") != 5126
            ) return null
            val views = json.getJSONArray("bufferViews")
            val uvView = views.getJSONObject(uvAccessor.getInt("bufferView"))
            val uvStart = uvView.getInt("byteOffset")
            val uvSize = uvView.getInt("byteLength")
            if (uvStart < 0 || uvSize.toLong() != cornerCount * 8L || uvStart.toLong() + uvSize > binSize) return null
            input.seek(binStart + uvStart)
            val uvBytes = ByteArray(uvSize)
            input.readFully(uvBytes)
            val uv = FloatArray(cornerCount * 2)
            ByteBuffer.wrap(uvBytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(uv)
            if (uv.any { it !in 0f..1f }) return null

            val image = json.getJSONArray("images").getJSONObject(0)
            if (image.getString("mimeType") != "image/png") return null
            val pngView = views.getJSONObject(image.getInt("bufferView"))
            val pngStart = pngView.getInt("byteOffset")
            val pngSize = pngView.getInt("byteLength")
            if (pngStart < 0 || pngSize !in 1..40_000_000 || pngStart.toLong() + pngSize > binSize) return null
            input.seek(binStart + pngStart)
            val png = ByteArray(pngSize)
            input.readFully(png)
            return ScanPhotoTexture(uv, png)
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

            // Decode baked RoomPhotoBaker texture atlas if available so library thumbnails show real photo colors
            val photoTex = mesh.photoTexture?.takeIf { it.cornerUv.size == mesh.indices.size * 2 }
            val atlasBmp = photoTex?.let {
                try {
                    BitmapFactory.decodeByteArray(it.png, 0, it.png.size)
                } catch (_: Throwable) {
                    null
                }
            }
            val atlasW = atlasBmp?.width ?: 0
            val atlasH = atlasBmp?.height ?: 0
            val atlasPixels = if (atlasBmp != null && atlasW > 0 && atlasH > 0) {
                IntArray(atlasW * atlasH).also {
                    atlasBmp.getPixels(it, 0, atlasW, 0, 0, atlasW, atlasH)
                }
            } else null
            atlasBmp?.recycle()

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

                val r: Int
                val g: Int
                val bl: Int
                if (atlasPixels != null && photoTex != null) {
                    val uvOff = b * 2
                    val u = (photoTex.cornerUv[uvOff] + photoTex.cornerUv[uvOff + 2] + photoTex.cornerUv[uvOff + 4]) / 3f
                    val v = (photoTex.cornerUv[uvOff + 1] + photoTex.cornerUv[uvOff + 3] + photoTex.cornerUv[uvOff + 5]) / 3f
                    val tx = (u * (atlasW - 1)).toInt().coerceIn(0, atlasW - 1)
                    val ty = (v * (atlasH - 1)).toInt().coerceIn(0, atlasH - 1)
                    val px = atlasPixels[ty * atlasW + tx]
                    val softShade = (0.68f + 0.32f * ndl).coerceIn(0.62f, 1.0f)
                    r = (((px ushr 16) and 0xFF) * softShade).toInt().coerceIn(0, 255)
                    g = (((px ushr 8) and 0xFF) * softShade).toInt().coerceIn(0, 255)
                    bl = ((px and 0xFF) * softShade).toInt().coerceIn(0, 255)
                } else {
                    val shade = (0.38f + 0.62f * ndl).coerceIn(0.32f, 1.0f)
                    r = ((mesh.colors[o0] + mesh.colors[o1] + mesh.colors[o2]) * (255f / 3f) * shade).toInt().coerceIn(0, 255)
                    g = ((mesh.colors[o0 + 1] + mesh.colors[o1 + 1] + mesh.colors[o2 + 1]) * (255f / 3f) * shade).toInt().coerceIn(0, 255)
                    bl = ((mesh.colors[o0 + 2] + mesh.colors[o1 + 2] + mesh.colors[o2 + 2]) * (255f / 3f) * shade).toInt().coerceIn(0, 255)
                }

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
