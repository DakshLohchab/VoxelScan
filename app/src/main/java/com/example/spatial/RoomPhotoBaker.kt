package com.example.spatial

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal data class RoomPhoto(
    val image: CameraColorImage,
    val depth: RefinedDepthFrame,
    val fx: Float,
    val fy: Float,
    val cx: Float,
    val cy: Float
) {
    val transform: FloatArray get() = depth.worldToCam

    fun distanceTo(other: RoomPhoto): Float {
        val a = depth.camToWorld
        val b = other.depth.camToWorld
        val dx = a[12] - b[12]
        val dy = a[13] - b[13]
        val dz = a[14] - b[14]
        val direction = a[8] * b[8] + a[9] * b[9] + a[10] * b[10]
        return dx * dx + dy * dy + dz * dz + 2f * (1f - direction.coerceIn(-1f, 1f))
    }

    fun project(x: Float, y: Float, z: Float, result: FloatArray, offset: Int = 0): Boolean {
        val m = transform
        val distance = -(m[2] * x + m[6] * y + m[10] * z + m[14])
        if (distance <= 0.1f) return false
        result[offset] = (m[0] * x + m[4] * y + m[8] * z + m[12]) * fx / distance + cx
        result[offset + 1] = cy - (m[1] * x + m[5] * y + m[9] * z + m[13]) * fy / distance
        result[offset + 2] = distance
        return result[offset] in 0f..(image.width - 1f) && result[offset + 1] in 0f..(image.height - 1f)
    }

    fun sees(u: Float, v: Float, distance: Float): Boolean {
        val x = ((u - cx) * depth.fx / fx + depth.cx).roundToInt()
        val y = ((v - cy) * depth.fy / fy + depth.cy).roundToInt()
        if (x !in 0 until depth.width || y !in 0 until depth.height) return false
        val index = y * depth.width + x
        val measured = depth.depthMeters[index]
        val isImuMode = depth.source == DepthSourceMode.CAMERAX_IMU_MVS
        val tolerance = if (isImuMode) {
            (0.14f + distance * 0.08f).coerceAtMost(0.42f)
        } else {
            (0.045f + distance * 0.025f).coerceAtMost(0.15f)
        }
        return measured > 0f && depth.confidence[index] >= 0.30f && abs(measured - distance) <= tolerance
    }

    fun colorAt(u: Float, v: Float): Int {
        val x = u.toInt().coerceIn(0, image.width - 1)
        val y = v.toInt().coerceIn(0, image.height - 1)
        return image.pixels[y * image.width + x] or 0xFF000000.toInt()
    }
}

internal object RoomPhotoBaker {
    data class Atlas(val width: Int, val height: Int, val pixels: IntArray, val cornerUv: FloatArray)

    fun bake(mesh: GpuMeshSnapshot, photos: List<RoomPhoto>): Atlas? {
        if (mesh.isEmpty || photos.isEmpty()) return null
        val count = mesh.indices.size / 3
        val columns = ceil(sqrt(count.toDouble())).toInt()
        val maxAtlasWidth = if (columns > 260) 4096 else 3072
        val tile = (maxAtlasWidth / columns).coerceAtMost(20)
        if (tile < 4) return null
        val width = columns * tile
        val height = ((count + columns - 1) / columns) * tile
        val pixels = IntArray(width * height)
        val uv = FloatArray(count * 6)
        val center = FloatArray(3)
        val projected = FloatArray(9)
        val best = FloatArray(9)
        val fallbackBest = FloatArray(9)
        val positions = mesh.positions
        var photographedTexels = 0

        for (triangle in 0 until count) {
            val corner = triangle * 3
            val a = mesh.indices[corner] * 3
            val b = mesh.indices[corner + 1] * 3
            val c = mesh.indices[corner + 2] * 3
            val x = (positions[a] + positions[b] + positions[c]) / 3f
            val y = (positions[a + 1] + positions[b + 1] + positions[c + 1]) / 3f
            val z = (positions[a + 2] + positions[b + 2] + positions[c + 2]) / 3f
            val ab = Vec3(positions[b] - positions[a], positions[b + 1] - positions[a + 1], positions[b + 2] - positions[a + 2])
            val ac = Vec3(positions[c] - positions[a], positions[c + 1] - positions[a + 1], positions[c + 2] - positions[a + 2])
            val normal = ab.cross(ac).normalized()

            var chosen: RoomPhoto? = null
            var score = 0f
            var softChosen: RoomPhoto? = null
            var softScore = 0f
            for (photo in photos) {
                if (!photo.project(x, y, z, center)) continue
                val pose = photo.depth.camToWorld
                val dx = pose[12] - x
                val dy = pose[13] - y
                val dz = pose[14] - z
                val distance = sqrt(dx * dx + dy * dy + dz * dz).coerceAtLeast(0.05f)
                val facing = abs(normal.x * dx + normal.y * dy + normal.z * dz) / distance
                if (facing < 0.22f) continue
                val quality = facing * facing / distance

                val strictVisible = photo.sees(center[0], center[1], center[2])
                if (strictVisible) {
                    if (quality <= score) continue
                    if (!photo.project(positions[a], positions[a + 1], positions[a + 2], projected) ||
                        !photo.project(positions[b], positions[b + 1], positions[b + 2], projected, 3) ||
                        !photo.project(positions[c], positions[c + 1], positions[c + 2], projected, 6)
                    ) continue
                    chosen = photo
                    score = quality
                    projected.copyInto(best)
                } else if (photo.depth.source == DepthSourceMode.CAMERAX_IMU_MVS &&
                    chosen == null && quality > softScore && distance < 5.5f
                ) {
                    if (!photo.project(positions[a], positions[a + 1], positions[a + 2], projected) ||
                        !photo.project(positions[b], positions[b + 1], positions[b + 2], projected, 3) ||
                        !photo.project(positions[c], positions[c + 1], positions[c + 2], projected, 6)
                    ) continue
                    softChosen = photo
                    softScore = quality
                    projected.copyInto(fallbackBest)
                }
            }

            val useSoftFallback = chosen == null && softChosen != null
            val activePhoto = chosen ?: softChosen
            val activeProj = if (useSoftFallback) fallbackBest else best

            val left = triangle % columns * tile
            val top = triangle / columns * tile
            val span = tile - 3
            val u0 = (left + 1.5f) / width
            val v0 = (top + 1.5f) / height
            uv[corner * 2] = u0
            uv[corner * 2 + 1] = v0
            uv[corner * 2 + 2] = u0 + span.toFloat() / width
            uv[corner * 2 + 3] = v0
            uv[corner * 2 + 4] = u0
            uv[corner * 2 + 5] = v0 + span.toFloat() / height

            // Extend the nearest in-triangle color into the tile border for bilinear filtering.
            for (row in 0 until tile) {
                for (column in 0 until tile) {
                    var wb = ((column - 1).toFloat() / span).coerceIn(0f, 1f)
                    var wc = ((row - 1).toFloat() / span).coerceIn(0f, 1f)
                    val excess = (wb + wc - 1f).coerceAtLeast(0f) * 0.5f
                    wb -= excess
                    wc -= excess
                    val wa = 1f - wb - wc
                    val index = (top + row) * width + left + column
                    if (activePhoto != null) {
                        val za = wa * activeProj[2]
                        val zb = wb * activeProj[5]
                        val zc = wc * activeProj[8]
                        val distance = za + zb + zc
                        val u = (za * activeProj[0] + zb * activeProj[3] + zc * activeProj[6]) / distance
                        val v = (za * activeProj[1] + zb * activeProj[4] + zc * activeProj[7]) / distance
                        if (useSoftFallback || activePhoto.sees(u, v, distance)) {
                            pixels[index] = activePhoto.colorAt(u, v)
                            photographedTexels++
                            continue
                        }
                    }
                    pixels[index] = vertexColor(mesh.colors, a, b, c, wa, wb, wc)
                }
            }
        }

        return if (photographedTexels > 0) Atlas(width, height, pixels, uv) else null
    }

    private fun vertexColor(colors: FloatArray, a: Int, b: Int, c: Int, wa: Float, wb: Float, wc: Float): Int {
        fun channel(offset: Int) =
            ((colors[a + offset] * wa + colors[b + offset] * wb + colors[c + offset] * wc) * 255f)
                .roundToInt().coerceIn(0, 255)
        return 0xFF000000.toInt() or (channel(0) shl 16) or (channel(1) shl 8) or channel(2)
    }
}
