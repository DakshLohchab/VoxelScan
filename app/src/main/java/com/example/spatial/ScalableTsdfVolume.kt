package com.example.spatial

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Scalable Hash TSDF Volume (Mobile3DRecon Section 5.1, Yang et al., IEEE TVCG 2020):
 * - Collision-free 64-bit 3D spatial hash for unbounded indoor room expansion.
 * - Boundary-safe volumetric Truncated Signed Distance Field (TSDF) fusion with weighted RGB
 *   averaging across the full `[D - μ, D + μ]` truncation band so depth discontinuities (desk
 *   edges, monitors, chair legs, oblique floors) NEVER carve jagged black cutouts.
 * - Grazing-safe Dynamic Object Removal (Visibility Carving) so transient movement heals cleanly
 *   without eroding oblique floor or tabletop geometry.
 * - ARCore Plane-Prior Reinforcement + sparse feature seeding for textureless walls and floors.
 * - Voxel lifecycle tracking and dirty-cube invalidation for O(dirty) real-time Marching Cubes
 *   in [SurfaceMeshGenerator], plus live 360° room coverage analytics.
 */
class ScalableTsdfVolume(
    val voxelSizeMeters: Float = 0.04f,
    val truncationMeters: Float = 0.12f,
    private val maxVoxels: Int = 280_000,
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

    data class VoxelGridBounds(
        val minVx: Int,
        val minVy: Int,
        val minVz: Int,
        val maxVx: Int,
        val maxVy: Int,
        val maxVz: Int
    )

    private val voxels = HashMap<Long, Voxel>(32_768)
    private val dirtyCubes = LinkedHashSet<Long>(4_096)
    private var frameCounter = 0

    fun voxelCount(): Int = voxels.size

    fun getVoxel(vx: Int, vy: Int, vz: Int): Voxel? = voxels[packKey(vx, vy, vz)]

    fun getVoxelByKey(key: Long): Voxel? = voxels[key]

    fun allVoxelEntries(): Set<Map.Entry<Long, Voxel>> = voxels.entries

    /**
     * Direct voxel setter used by [SurfaceMeshGenerator] during smart gap closure and
     * floor/wall completion passes (respects capacity and marks adjacent cubes dirty).
     */
    fun putVoxel(vx: Int, vy: Int, vz: Int, voxel: Voxel): Boolean {
        val key = packKey(vx, vy, vz)
        if (!voxels.containsKey(key) && voxels.size >= maxVoxels) return false
        voxels[key] = voxel
        markAdjacentCubesDirty(vx, vy, vz)
        return true
    }

    /**
     * Creates a lightweight independent snapshot copy of the TSDF volume so final export-quality
     * gap closure & floor/wall completion never corrupts the live scanning state if the user
     * resumes scanning.
     */
    fun deepCopy(): ScalableTsdfVolume {
        val copy = ScalableTsdfVolume(
            voxelSizeMeters = voxelSizeMeters,
            truncationMeters = truncationMeters,
            maxVoxels = max(maxVoxels, voxels.size + 48_000),
            maxWeight = maxWeight
        )
        for ((k, v) in voxels) {
            copy.voxels[k] = Voxel(
                tsdf = v.tsdf,
                weight = v.weight,
                r = v.r,
                g = v.g,
                b = v.b,
                status = v.status
            )
        }
        return copy
    }

    fun voxelBounds(): VoxelGridBounds? {
        if (voxels.isEmpty()) return null
        var minX = Int.MAX_VALUE
        var minY = Int.MAX_VALUE
        var minZ = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        var maxY = Int.MIN_VALUE
        var maxZ = Int.MIN_VALUE
        for ((k, v) in voxels) {
            if (v.weight <= 0f || v.status == STATUS_DELETE) continue
            val vx = unpackX(k)
            val vy = unpackY(k)
            val vz = unpackZ(k)
            if (vx < minX) minX = vx
            if (vy < minY) minY = vy
            if (vz < minZ) minZ = vz
            if (vx > maxX) maxX = vx
            if (vy > maxY) maxY = vy
            if (vz > maxZ) maxZ = vz
        }
        if (minX > maxX) return null
        return VoxelGridBounds(minX, minY, minZ, maxX, maxY, maxZ)
    }

    fun clear() {
        voxels.clear()
        dirtyCubes.clear()
        frameCounter = 0
    }

    /**
     * Collects all unique Marching Cubes base coordinates `(cx, cy, cz)` whose corner lattice
     * touches at least one active voxel in the volume.
     */
    fun collectAllActiveCubes(minWeight: Float = 0.25f): LongArray {
        if (voxels.isEmpty()) return LongArray(0)
        val cubes = HashSet<Long>(voxels.size)
        for ((k, v) in voxels) {
            if (v.weight < minWeight || v.status == STATUS_DELETE) continue
            val vx = unpackX(k)
            val vy = unpackY(k)
            val vz = unpackZ(k)
            for (dz in -1..0) {
                for (dy in -1..0) {
                    for (dx in -1..0) {
                        cubes.add(packKey(vx + dx, vy + dy, vz + dz))
                    }
                }
            }
        }
        val out = LongArray(cubes.size)
        var i = 0
        for (c in cubes) out[i++] = c
        return out
    }

    /**
     * Drains all cube coordinates (cx, cy, cz) whose 8 corners were touched since the last
     * incremental Marching Cubes update.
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
    fun markAdjacentCubesDirty(vx: Int, vy: Int, vz: Int) {
        for (dz in -1..0) {
            for (dy in -1..0) {
                for (dx in -1..0) {
                    dirtyCubes.add(packKey(vx + dx, vy + dy, vz + dz))
                }
            }
        }
    }

    /**
     * Boundary-Safe TSDF Depth Integration:
     * 1. Collects all candidate lattice voxels intersecting `[D - μ, D + μ]` along every valid depth
     *    ray, including all 8 corners of every touched lattice cube so zero-crossings always have
     *    complete positive + negative corner brackets on both sides of thin surfaces (tabletops,
     *    monitors, shelves, walls, floors).
     * 2. Integrates each candidate voxel independently by projecting into the depth map — NEVER
     *    aborting a whole 8-corner cube when one corner lies behind an adjacent depth discontinuity!
     * 3. Runs grazing-safe visibility carving periodically to clean moved objects without eroding
     *    oblique floors or tabletops.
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

        // Step 1: Collect unique candidate voxels spanning [D - μ, D + μ] around every observed pixel
        val candidateVoxels = HashSet<Long>(4_096)
        val stepStride = if (w > 130) 2 else 1
        val bandHalf = truncationMeters * 1.05f
        val sampleStep = voxelSizeMeters * 0.78f

        for (v in 0 until h step stepStride) {
            val rowOff = v * w
            val dirY = -(v - cy) / fy
            for (u in 0 until w step stepStride) {
                val idx = rowOff + u
                val d = depth[idx]
                if (d <= 0.20f || d > 5.2f) continue
                val dirX = (u - cx) / fx

                val dStart = max(0.18f, d - bandHalf)
                val dEnd = d + bandHalf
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

                    // Register all 8 corners of the containing lattice cell so Marching Cubes
                    // always has valid neighbors on both sides of the zero-crossing surface.
                    candidateVoxels.add(packKey(gx, gy, gz))
                    candidateVoxels.add(packKey(gx + 1, gy, gz))
                    candidateVoxels.add(packKey(gx, gy + 1, gz))
                    candidateVoxels.add(packKey(gx + 1, gy + 1, gz))
                    candidateVoxels.add(packKey(gx, gy, gz + 1))
                    candidateVoxels.add(packKey(gx + 1, gy, gz + 1))
                    candidateVoxels.add(packKey(gx, gy + 1, gz + 1))
                    candidateVoxels.add(packKey(gx + 1, gy + 1, gz + 1))

                    sampleD += sampleStep
                }
            }
        }

        // Step 2: Project and fuse each candidate voxel independently (zero discontinuity cutouts!)
        for (vKey in candidateVoxels) {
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
            if (vDepth < 0.16f || vDepth > 5.4f) continue

            val pu = (camX / vDepth * fx + cx + 0.5f).toInt()
            val pv = (-camY / vDepth * fy + cy + 0.5f).toInt()
            if (pu !in 0 until w || pv !in 0 until h) continue

            val pIdx = pv * w + pu
            val obsDepth = depth[pIdx]
            if (obsDepth <= 0.18f) continue

            // Signed distance: positive in front of surface (empty), negative behind surface (solid)
            val sdf = obsDepth - vDepth
            // Keep everything from slightly behind the surface (-1.15*μ) through empty space (+1.25*μ)
            // so even voxels right at a sharp depth edge retain clean negative signs instead of holes.
            if (sdf < -truncationMeters * 1.15f || sdf > truncationMeters * 1.35f) continue

            val sdfNorm = (sdf * invTrunc).coerceIn(-1f, 1f)
            // Slightly soften weight deep behind the surface so grazing silhouettes never over-inflate
            val behindFactor = if (sdf < -truncationMeters * 0.75f) 0.55f else 1.0f
            val wNew = (conf[pIdx].coerceIn(0.25f, 1.0f) * behindFactor).coerceAtLeast(0.20f)
            val packed = rgb[pIdx]
            val cr = ((packed ushr 16) and 0xFF).toFloat()
            val cg = ((packed ushr 8) and 0xFF).toFloat()
            val cb = (packed and 0xFF).toFloat()

            val existing = voxels[vKey]
            if (existing != null) {
                val wOld = existing.weight
                val wTotal = min(maxWeight, wOld + wNew)
                val invTotal = 1f / (wOld + wNew).coerceAtLeast(1e-4f)
                existing.tsdf = (existing.tsdf * wOld + sdfNorm * wNew) * invTotal
                // Fuse RGB color predominantly near the surface zero-crossing
                if (abs(sdfNorm) < 0.85f) {
                    existing.r = (existing.r * wOld + cr * wNew) * invTotal
                    existing.g = (existing.g * wOld + cg * wNew) * invTotal
                    existing.b = (existing.b * wOld + cb * wNew) * invTotal
                }
                existing.weight = wTotal
                existing.status = STATUS_UPDATE
                markAdjacentCubesDirty(vx, vy, vz)
            } else if (voxels.size < maxVoxels) {
                voxels[vKey] = Voxel(
                    tsdf = sdfNorm,
                    weight = wNew,
                    r = cr,
                    g = cg,
                    b = cb,
                    status = STATUS_ADD
                )
                markAdjacentCubesDirty(vx, vy, vz)
            }
        }

        // Step 3: Grazing-Safe Dynamic Object Removal / Visibility Carving every 5th frame
        if (frameCounter % 5 == 0 && voxels.isNotEmpty()) {
            carveDynamicObjects(frame)
        }
    }

    /**
     * Grazing-Safe Visibility Carving:
     * Carves voxels that clearly float in front of a newly observed farther surface
     * (`vDepth < obsDepth - 1.65 * truncationMeters`) without eroding oblique floors or tabletops.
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
        val margin = truncationMeters * 1.65f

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
            if (vDepth < 0.30f || vDepth > 4.5f) continue

            val pu = (camX / vDepth * fx + cx + 0.5f).toInt()
            val pv = (-camY / vDepth * fy + cy + 0.5f).toInt()
            if (pu !in 3 until w - 3 || pv !in 3 until h - 3) continue

            val obsDepth = depth[pv * w + pu]
            if (obsDepth <= 0.35f) continue

            // Check 3x3 neighborhood minimum depth so a single edge pixel never carves real geometry
            val minNeighbor = min(
                min(depth[(pv - 1) * w + pu], depth[(pv + 1) * w + pu]),
                min(depth[pv * w + (pu - 1)], depth[pv * w + (pu + 1)])
            )
            if (minNeighbor <= 0.35f) continue

            if (vDepth < minNeighbor - margin) {
                voxel.tsdf = (voxel.tsdf + 0.35f).coerceAtMost(1f)
                voxel.weight -= 0.65f
                if (voxel.weight <= 0.12f) {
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

        val invVoxel = 1f / voxelSizeMeters
        val n = normal.normalized()
        val c = plane.center
        val step = voxelSizeMeters * 0.85f

        for (i in poly.indices) {
            val v1 = poly[i]
            val v2 = poly[(i + 1) % poly.size]
            val e1 = v1 - c
            val e2 = v2 - c
            val len1 = e1.length().coerceAtMost(4.0f)
            val len2 = e2.length().coerceAtMost(4.0f)
            val stepsU = (len1 / step).toInt().coerceIn(2, 56)
            val stepsV = (len2 / step).toInt().coerceIn(2, 56)

            for (iu in 0..stepsU) {
                val fu = iu.toFloat() / stepsU
                for (iv in 0..stepsV) {
                    val fv = iv.toFloat() / stepsV
                    if (fu + fv > 1.001f) continue
                    val px = c.x + e1.x * fu + e2.x * fv
                    val py = c.y + e1.y * fu + e2.y * fv
                    val pz = c.z + e1.z * fu + e2.z * fv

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
                            if (existing.weight < 5f) {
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

    /**
     * Seeds real 3D surfaces from ARCore sparse 3D feature points (and hit-test points) so even
     * phones without Depth API immediately grow live TSDF voxels and Marching Cubes surfaces on
     * frame 1 while Monocular MVS SGM builds parallax keyframes.
     */
    fun seedFromFeaturePoints(
        pointsWorldXyz: FloatArray,
        pointCount: Int,
        cameraOrigin: Vec3
    ) {
        if (pointCount <= 0 || voxels.size >= maxVoxels) return
        val invVoxel = 1f / voxelSizeMeters
        val seedWeight = 0.48f // Exceeds minCornerWeight (0.35f) & coverage threshold (0.30f)!

        for (i in 0 until pointCount) {
            val base = i * 3
            val px = pointsWorldXyz[base]
            val py = pointsWorldXyz[base + 1]
            val pz = pointsWorldXyz[base + 2]

            val dx = px - cameraOrigin.x
            val dy = py - cameraOrigin.y
            val dz = pz - cameraOrigin.z
            val distSq = dx * dx + dy * dy + dz * dz
            if (distSq < 0.06f || distSq > 25f) continue
            val invDist = 1f / kotlin.math.sqrt(distSq)
            val rx = dx * invDist
            val ry = dy * invDist
            val rz = dz * invDist

            // Write a small 2x2 tangent patch across [-1, 0, +1] along view ray so Marching Cubes
            // immediately gets all 8 corners around observed feature clusters
            for (step in -1..1) {
                val sx = px + rx * (step * voxelSizeMeters)
                val sy = py + ry * (step * voxelSizeMeters)
                val sz = pz + rz * (step * voxelSizeMeters)
                val bx = floor(sx * invVoxel).toInt()
                val by = floor(sy * invVoxel).toInt()
                val bz = floor(sz * invVoxel).toInt()

                val sdf = (-step * voxelSizeMeters / truncationMeters).coerceIn(-1f, 1f)
                for (ox in 0..1) {
                    for (oy in 0..1) {
                        for (oz in 0..1) {
                            val gx = bx + ox
                            val gy = by + oy
                            val gz = bz + oz
                            val vKey = packKey(gx, gy, gz)
                            val existing = voxels[vKey]
                            if (existing != null) {
                                // Never overwrite stronger dense depth observations
                                if (existing.weight < 1.2f) {
                                    val wOld = existing.weight
                                    val invT = 1f / (wOld + seedWeight)
                                    existing.tsdf = (existing.tsdf * wOld + sdf * seedWeight) * invT
                                    existing.weight = min(maxWeight, wOld + seedWeight)
                                    existing.status = STATUS_UPDATE
                                    markAdjacentCubesDirty(gx, gy, gz)
                                }
                            } else if (voxels.size < maxVoxels) {
                                voxels[vKey] = Voxel(
                                    tsdf = sdf,
                                    weight = seedWeight,
                                    r = 162f,
                                    g = 174f,
                                    b = 188f,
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

    /**
     * Computes live room scanning coverage telemetry:
     * - Floor presence (low-band surface voxels or tracked floor plane)
     * - 8 radial 45° wall sectors around the room/camera centroid
     * - Mid-height furniture/table surface presence
     * - Overall triangle/voxel density readiness
     * - Actionable single-line directional gap hint
     */
    fun computeRoomCoverage(
        planes: List<DetectedPlane3D>,
        triangleCount: Int,
        referenceOrigin: Vec3
    ): RoomCoverageState {
        if (voxels.isEmpty() && planes.isEmpty()) {
            return RoomCoverageState(
                guidanceHint = "Point at the floor and slowly pan across the room"
            )
        }

        var minY = Float.POSITIVE_INFINITY
        var sumX = 0f
        var sumZ = 0f
        var surfaceCount = 0

        for ((k, v) in voxels) {
            if (v.weight < 0.30f || v.status == STATUS_DELETE) continue
            if (abs(v.tsdf) > 0.68f) continue
            val wx = unpackX(k) * voxelSizeMeters
            val wy = unpackY(k) * voxelSizeMeters
            val wz = unpackZ(k) * voxelSizeMeters
            if (wy < minY) minY = wy
            sumX += wx
            sumZ += wz
            surfaceCount++
        }

        val floorPlaneY = planes
            .filter { it.role == PlaneRole.FLOOR }
            .minOfOrNull { it.center.y }

        if (surfaceCount == 0 && planes.isEmpty()) {
            return RoomCoverageState(
                guidanceHint = "Move slowly left & right so ARCore locks onto room surfaces"
            )
        }

        val floorY = floorPlaneY ?: if (minY.isFinite()) minY else (referenceOrigin.y - 1.35f)
        val centerX = if (referenceOrigin.length() > 0.01f) referenceOrigin.x
        else if (surfaceCount > 0) (sumX / surfaceCount) else 0f
        val centerZ = if (referenceOrigin.length() > 0.01f) referenceOrigin.z
        else if (surfaceCount > 0) (sumZ / surfaceCount) else 0f

        var floorVoxels = 0
        var midSurfaceVoxels = 0
        val sectorCounts = IntArray(8)

        for ((k, v) in voxels) {
            if (v.weight < 0.30f || v.status == STATUS_DELETE) continue
            if (abs(v.tsdf) > 0.68f) continue
            val wx = unpackX(k) * voxelSizeMeters
            val wy = unpackY(k) * voxelSizeMeters
            val wz = unpackZ(k) * voxelSizeMeters
            val relY = wy - floorY

            if (relY <= 0.24f) {
                floorVoxels++
            }
            if (relY in 0.30f..1.40f) {
                midSurfaceVoxels++
            }
            if (relY >= 0.25f) {
                val dx = wx - centerX
                val dz = wz - centerZ
                if (dx * dx + dz * dz >= 0.16f) {
                    val angle = atan2(dz, dx)
                    val norm = ((angle + PI.toFloat()) / (2f * PI.toFloat())).coerceIn(0f, 0.9999f)
                    val sector = (norm * 8f).toInt().coerceIn(0, 7)
                    sectorCounts[sector]++
                }
            }
        }

        // Also credit tracked ARCore vertical wall planes directly to their radial sector
        for (p in planes) {
            if (p.role == PlaneRole.WALL) {
                val dx = p.center.x - centerX
                val dz = p.center.z - centerZ
                if (dx * dx + dz * dz >= 0.12f) {
                    val angle = atan2(dz, dx)
                    val norm = ((angle + PI.toFloat()) / (2f * PI.toFloat())).coerceIn(0f, 0.9999f)
                    val sector = (norm * 8f).toInt().coerceIn(0, 7)
                    sectorCounts[sector] += 30
                }
            }
        }

        val hasFloorPlane = planes.any { it.role == PlaneRole.FLOOR }
        val floorReady = hasFloorPlane || floorVoxels >= 90
        val surfacesReady = planes.any { it.role == PlaneRole.TABLE_SURFACE } || midSurfaceVoxels >= 140

        var sectorMask = 0
        var coveredSectors = 0
        for (s in 0 until 8) {
            if (sectorCounts[s] >= 18) {
                sectorMask = sectorMask or (1 shl s)
                coveredSectors++
            }
        }
        val wallsReady = coveredSectors >= 6
        val densityReady = triangleCount >= 1_200 || surfaceCount >= 900

        val floorScore = if (floorReady) 25f else (floorVoxels / 90f).coerceIn(0f, 1f) * 25f
        val wallScore = (coveredSectors / 8f) * 40f
        val surfScore = if (surfacesReady) 15f else (midSurfaceVoxels / 140f).coerceIn(0f, 1f) * 15f
        val densScore = max(triangleCount / 1_600f, surfaceCount / 1_200f).coerceIn(0f, 1f) * 20f
        val coveragePercent = (floorScore + wallScore + surfScore + densScore).toInt().coerceIn(0, 100)

        val hint = when {
            !floorReady -> "Tilt down to capture the floor"
            coveredSectors < 4 -> "Turn slowly 360° — ${8 - coveredSectors} wall areas unscanned"
            !surfacesReady -> "Scan desks, furniture & mid-height objects"
            coveredSectors < 7 -> "Rotate toward amber gap sectors to complete walls"
            !densityReady -> "Hold steady briefly to fill fine surface detail"
            else -> "Room coverage complete — tap Done to build mesh"
        }

        return RoomCoverageState(
            floorReady = floorReady,
            wallsReady = wallsReady,
            surfacesReady = surfacesReady,
            densityReady = densityReady,
            wallSectorsCovered = coveredSectors,
            sectorMask = sectorMask,
            coveragePercent = coveragePercent,
            guidanceHint = hint
        )
    }
}
