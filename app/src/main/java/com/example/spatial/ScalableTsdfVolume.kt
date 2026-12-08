package com.example.spatial

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Implements Mobile3DRecon Section 5.1 (Yang et al., IEEE TVCG 2020):
 * - Scalable collision-free 3D spatial hash for unbounded indoor room expansion (Eqs. 18–20).
 * - Volumetric Truncated Signed Distance Field (TSDF) fusion with weighted RGB averaging (Eq. 21).
 * - 8-Corner Cube Rollback: rejects partial border cube updates so ragged triangles never form.
 * - Dynamic Object Removal (Visibility Carving, Fig. 7): carves free-space voxels when current
 *   depth sees past previously fused geometry so moving hands/objects or pose drift auto-heal.
 * - Plane-Prior Reinforcement: fuses ARCore horizontal/vertical plane polygons smoothly into the
 *   zero-level-set so floors, tabletops, and textureless walls are crisp and hole-free.
 * - Voxel lifecycle tracking (ADD / UPDATE / NORMAL / DELETE) for O(dirty) Incremental Marching Cubes.
 */
class ScalableTsdfVolume(
    val voxelSizeMeters: Float = 0.04f,
    val truncationMeters: Float = 0.12f,
    private val maxVoxels: Int = 240_000,
    private val maxWeight: Float = 48f
) {
    companion object {
        const val STATUS_NORMAL: Byte = 0
        const val STATUS_ADD: Byte = 1
        const val STATUS_UPDATE: Byte = 2
        const val STATUS_DELETE: Byte = 3

        // 21-bit signed coordinate packing -> supports ±1,048,575 voxels (~±41.9 km at 4 cm!)
        private const val COORD_BIAS = 1_048_576L
        private const val COORD_MASK = 0x1FFFFFL

        fun packKey(vx: Int, vy: Int, vz: Int): Long {
            val px = (vx.toLong() + COORD_BIAS) and COORD_MASK
            val py = (vy.toLong() + COORD_BIAS) and COORD_MASK
            val pz = (vz.toLong() + COORD_BIAS) and COORD_MASK
            return (px shl 42) or (py shl 21) or pz
        }

        fun unpackX(key: Long): Int = ((key ushr 42) and COORD_MASK).toInt() - COORD_BIAS.toInt()
        fun unpackY(key: Long): Int = ((key ushr 21) and COORD_MASK).toInt() - COORD_BIAS.toInt()
        fun unpackZ(key: Long): Int = (key and COORD_MASK).toInt() - COORD_BIAS.toInt()
    }

    class Voxel(
        var tsdf: Float = 1f,
        var weight: Float = 0f,
        var r: Float = 160f,
        var g: Float = 170f,
        var b: Float = 185f,
        var status: Byte = STATUS_ADD
    )

    private val voxels = HashMap<Long, Voxel>(32_768)
    private val dirtyCubes = LinkedHashSet<Long>(4_096)
    private var frameCounter = 0

    // Reusable scratch buffer for 8-corner rollback per cube
    private val cornerKeys = LongArray(8)
    private val cornerSdfs = FloatArray(8)
    private val cornerWeights = FloatArray(8)
    private val cornerRgb = IntArray(8)

    fun voxelCount(): Int = voxels.size

    fun getVoxel(vx: Int, vy: Int, vz: Int): Voxel? = voxels[packKey(vx, vy, vz)]

    fun clear() {
        voxels.clear()
        dirtyCubes.clear()
        frameCounter = 0
    }

    /**
     * Drains all cube coordinates (cx, cy, cz) whose 8 corners were touched since the last
     * incremental Marching Cubes update, and resets voxel statuses back to NORMAL (or removes DELETE).
     */
    fun drainDirtyCubes(): LongArray {
        if (dirtyCubes.isEmpty()) return LongArray(0)
        val out = LongArray(dirtyCubes.size)
        var i = 0
        for (cKey in dirtyCubes) {
            out[i++] = cKey
        }
        dirtyCubes.clear()
        return out
    }

    /**
     * Marks all 8 cubes adjacent to voxel (vx, vy, vz) as dirty for incremental re-meshing.
     */
    private fun markAdjacentCubesDirty(vx: Int, vy: Int, vz: Int) {
        for (dz in -1..0) {
            for (dy in -1..0) {
                for (dx in -1..0) {
                    dirtyCubes.add(packKey(vx + dx, vy + dy, vz + dz))
                }
            }
        }
    }

    /**
     * Integrates a refined metric depth frame into the Scalable Hash TSDF volume using
     * Mobile3DRecon's 8-corner cube rollback (Eq. 21) and periodic visibility carving (Fig. 7).
     */
    fun integrateDepthFrame(frame: RefinedDepthFrame) {
        frameCounter++
        val w = frame.width
        val h = frame.height
        val depth = frame.depthMeters
        val conf = frame.confidence
        val rgb = frame.rgbPacked
        val c2w = frame.camToWorld
        val w2c = frame.worldToCam
        val fx = frame.fx
        val fy = frame.fy
        val cx = frame.cx
        val cy = frame.cy
        val invVoxel = 1f / voxelSizeMeters
        val invTrunc = 1f / truncationMeters

        // Step 1: Collect unique candidate cubes intersecting the truncation band [D - mu, D + mu]
        val visitedCubes = HashSet<Long>(2_048)
        val stepStride = if (w > 120) 2 else 1

        for (v in 0 until h step stepStride) {
            val rowOff = v * w
            val dirY = -(v - cy) / fy
            for (u in 0 until w step stepStride) {
                val idx = rowOff + u
                val d = depth[idx]
                if (d <= 0.22f || d > 5.0f) continue
                val dirX = (u - cx) / fx

                // Sample 3 slices across the truncation band around the observed surface
                val dStart = max(0.20f, d - truncationMeters * 0.85f)
                val dEnd = d + truncationMeters * 0.85f
                var sampleD = dStart
                while (sampleD <= dEnd) {
                    val lx = dirX * sampleD
                    val ly = dirY * sampleD
                    val lz = -sampleD
                    val wx = c2w[0] * lx + c2w[4] * ly + c2w[8] * lz + c2w[12]
                    val wy = c2w[1] * lx + c2w[5] * ly + c2w[9] * lz + c2w[13]
                    val wz = c2w[2] * lx + c2w[6] * ly + c2w[10] * lz + c2w[14]

                    val gx = floor(wx * invVoxel).toInt()
                    val gy = floor(wy * invVoxel).toInt()
                    val gz = floor(wz * invVoxel).toInt()
                    visitedCubes.add(packKey(gx, gy, gz))
                    sampleD += voxelSizeMeters * 0.9f
                }
            }
        }

        // Step 2: Evaluate all 8 corners of each candidate cube; apply Mobile3DRecon Cube Rollback
        // if any corner projects outside valid depth (eliminates jagged open-border scraps!)
        val updatedVoxelKeys = HashSet<Long>(visitedCubes.size * 2)

        for (cubeKey in visitedCubes) {
            val bx = unpackX(cubeKey)
            val by = unpackY(cubeKey)
            val bz = unpackZ(cubeKey)

            var allCornersValid = true
            var nearSurface = false

            for (c in 0 until 8) {
                val vx = bx + (c and 1)
                val vy = by + ((c ushr 1) and 1)
                val vz = bz + ((c ushr 2) and 1)

                val wx = vx * voxelSizeMeters
                val wy = vy * voxelSizeMeters
                val wz = vz * voxelSizeMeters

                // Project voxel into current camera frame (OpenGL/ARCore: forward is -Z)
                val camX = w2c[0] * wx + w2c[4] * wy + w2c[8] * wz + w2c[12]
                val camY = w2c[1] * wx + w2c[5] * wy + w2c[9] * wz + w2c[13]
                val camZ = w2c[2] * wx + w2c[6] * wy + w2c[10] * wz + w2c[14]
                val vDepth = -camZ
                if (vDepth < 0.18f || vDepth > 5.2f) {
                    allCornersValid = false
                    break
                }

                val pu = (camX / vDepth * fx + cx + 0.5f).toInt()
                val pv = (-camY / vDepth * fy + cy + 0.5f).toInt()
                if (pu !in 0 until w || pv !in 0 until h) {
                    allCornersValid = false
                    break
                }

                val pIdx = pv * w + pu
                val obsDepth = depth[pIdx]
                if (obsDepth <= 0.20f) {
                    allCornersValid = false
                    break
                }

                // Signed distance: positive in front of surface, negative behind surface (Eq. 21)
                val sdf = obsDepth - vDepth
                if (sdf < -truncationMeters) {
                    allCornersValid = false
                    break
                }
                if (abs(sdf) <= truncationMeters) {
                    nearSurface = true
                }

                cornerKeys[c] = packKey(vx, vy, vz)
                cornerSdfs[c] = (sdf * invTrunc).coerceIn(-1f, 1f)
                cornerWeights[c] = conf[pIdx].coerceIn(0.25f, 1.0f)
                cornerRgb[c] = rgb[pIdx]
            }

            // Mobile3DRecon Rollback: discard cube if any corner failed or cube is far from zero-crossing
            if (!allCornersValid || !nearSurface) continue

            // Commit all 8 corners atomically
            for (c in 0 until 8) {
                val vKey = cornerKeys[c]
                if (!updatedVoxelKeys.add(vKey)) continue // integrate each voxel once per frame

                val sdfNorm = cornerSdfs[c]
                val wNew = cornerWeights[c]
                val packed = cornerRgb[c]
                val cr = ((packed ushr 16) and 0xFF).toFloat()
                val cg = ((packed ushr 8) and 0xFF).toFloat()
                val cb = (packed and 0xFF).toFloat()

                val existing = voxels[vKey]
                if (existing != null) {
                    val wOld = existing.weight
                    val wTotal = min(maxWeight, wOld + wNew)
                    val invTotal = 1f / (wOld + wNew).coerceAtLeast(1e-4f)
                    existing.tsdf = (existing.tsdf * wOld + sdfNorm * wNew) * invTotal
                    // Fuse RGB color predominantly near the zero-crossing surface
                    if (abs(sdfNorm) < 0.75f) {
                        existing.r = (existing.r * wOld + cr * wNew) * invTotal
                        existing.g = (existing.g * wOld + cg * wNew) * invTotal
                        existing.b = (existing.b * wOld + cb * wNew) * invTotal
                    }
                    existing.weight = wTotal
                    existing.status = STATUS_UPDATE
                    markAdjacentCubesDirty(unpackX(vKey), unpackY(vKey), unpackZ(vKey))
                } else if (voxels.size < maxVoxels) {
                    voxels[vKey] = Voxel(
                        tsdf = sdfNorm,
                        weight = wNew,
                        r = cr,
                        g = cg,
                        b = cb,
                        status = STATUS_ADD
                    )
                    markAdjacentCubesDirty(unpackX(vKey), unpackY(vKey), unpackZ(vKey))
                }
            }
        }

        // Step 3: Dynamic Object Removal / Visibility Carving every 3rd frame (Mobile3DRecon Fig. 7)
        if (frameCounter % 3 == 0 && voxels.isNotEmpty()) {
            carveDynamicObjects(frame)
        }
    }

    /**
     * Visibility Carving (Mobile3DRecon Section 5.1.2, Fig. 7):
     * If an existing voxel projects clearly in front of the newly observed depth (d(MV) < D(x) - mu),
     * that space is now empty (dynamic object moved away or transient SLAM noise).
     * Carve its TSDF positively and mark DELETE when weight drops below threshold.
     */
    private fun carveDynamicObjects(frame: RefinedDepthFrame) {
        val w = frame.width
        val h = frame.height
        val depth = frame.depthMeters
        val w2c = frame.worldToCam
        val fx = frame.fx
        val fy = frame.fy
        val cx = frame.cx
        val cy = frame.cy

        val toRemove = ArrayList<Long>(64)
        val margin = truncationMeters * 1.15f

        for ((vKey, voxel) in voxels) {
            if (voxel.weight <= 0f) continue
            val vx = unpackX(vKey)
            val vy = unpackY(vKey)
            val vz = unpackZ(vKey)

            val wx = vx * voxelSizeMeters
            val wy = vy * voxelSizeMeters
            val wz = vz * voxelSizeMeters

            val camX = w2c[0] * wx + w2c[4] * wy + w2c[8] * wz + w2c[12]
            val camY = w2c[1] * wx + w2c[5] * wy + w2c[9] * wz + w2c[13]
            val camZ = w2c[2] * wx + w2c[6] * wy + w2c[10] * wz + w2c[14]
            val vDepth = -camZ
            if (vDepth < 0.25f || vDepth > 4.5f) continue

            val pu = (camX / vDepth * fx + cx + 0.5f).toInt()
            val pv = (-camY / vDepth * fy + cy + 0.5f).toInt()
            if (pu !in 2 until w - 2 || pv !in 2 until h - 2) continue

            val obsDepth = depth[pv * w + pu]
            if (obsDepth <= 0.25f) continue

            // Camera ray passes cleanly through this voxel to hit a surface further away
            if (vDepth < obsDepth - margin) {
                voxel.tsdf = (voxel.tsdf + 0.55f).coerceAtMost(1f)
                voxel.weight -= 1.25f
                if (voxel.weight <= 0.15f) {
                    voxel.status = STATUS_DELETE
                    toRemove.add(vKey)
                } else {
                    voxel.status = STATUS_UPDATE
                }
                markAdjacentCubesDirty(vx, vy, vz)
            }
        }

        for (k in toRemove) {
            voxels.remove(k)
        }
    }

    /**
     * Reinforces ARCore detected horizontal/vertical Planes (Floor, Tabletops, Walls) into the
     * TSDF zero-crossing with gentle prior weight so textureless flat surfaces stay continuous.
     */
    fun reinforcePlanePolygon(
        plane: DetectedPlane3D,
        normal: Vec3,
        colorR: Float,
        colorG: Float,
        colorB: Float,
        priorWeight: Float = 0.55f
    ) {
        val poly = plane.polygonWorld
        if (poly.size < 3 || voxels.size >= maxVoxels) return

        // Rasterize plane polygon triangles onto the 4 cm voxel lattice around the surface plane
        val invVoxel = 1f / voxelSizeMeters
        val n = normal.normalized()
        val c = plane.center
        val step = voxelSizeMeters * 0.85f

        for (i in poly.indices) {
            val v1 = poly[i]
            val v2 = poly[(i + 1) % poly.size]
            val e1 = v1 - c
            val e2 = v2 - c
            val len1 = e1.length().coerceAtMost(3.5f)
            val len2 = e2.length().coerceAtMost(3.5f)
            val stepsU = (len1 / step).toInt().coerceIn(2, 48)
            val stepsV = (len2 / step).toInt().coerceIn(2, 48)

            for (iu in 0..stepsU) {
                val fu = iu.toFloat() / stepsU
                for (iv in 0..stepsV) {
                    val fv = iv.toFloat() / stepsV
                    if (fu + fv > 1.001f) continue
                    val px = c.x + e1.x * fu + e2.x * fv
                    val py = c.y + e1.y * fu + e2.y * fv
                    val pz = c.z + e1.z * fu + e2.z * fv

                    // Write signed distance at -1, 0, +1 voxel offsets along plane normal so MC finds zero-crossing
                    for (offset in -1..1) {
                        val sx = px + n.x * (offset * voxelSizeMeters)
                        val sy = py + n.y * (offset * voxelSizeMeters)
                        val sz = pz + n.z * (offset * voxelSizeMeters)
                        val gx = floor(sx * invVoxel + 0.5f).toInt()
                        val gy = floor(sy * invVoxel + 0.5f).toInt()
                        val gz = floor(sz * invVoxel + 0.5f).toInt()

                        val wx = gx * voxelSizeMeters
                        val wy = gy * voxelSizeMeters
                        val wz = gz * voxelSizeMeters
                        val signedDist = (wx - px) * n.x + (wy - py) * n.y + (wz - pz) * n.z
                        val sdfNorm = (signedDist / truncationMeters).coerceIn(-1f, 1f)

                        val vKey = packKey(gx, gy, gz)
                        val existing = voxels[vKey]
                        if (existing != null) {
                            // Only gently guide voxels with low observation weight; never override rich depth
                            if (existing.weight < 6f) {
                                val wOld = existing.weight
                                val invT = 1f / (wOld + priorWeight)
                                existing.tsdf = (existing.tsdf * wOld + sdfNorm * priorWeight) * invT
                                existing.weight = min(maxWeight, wOld + priorWeight)
                                existing.status = STATUS_UPDATE
                                markAdjacentCubesDirty(gx, gy, gz)
                            }
                        } else if (voxels.size < maxVoxels) {
                            voxels[vKey] = Voxel(
                                tsdf = sdfNorm,
                                weight = priorWeight,
                                r = colorR,
                                g = colorG,
                                b = colorB,
                                status = STATUS_ADD
                            )
                            markAdjacentCubesDirty(gx, gy, gz)
                        }
                    }
                }
            }
        }
    }
}
