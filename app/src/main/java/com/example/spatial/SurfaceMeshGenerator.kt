package com.example.spatial

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * SurfaceMeshGenerator — Complete Marching Cubes TSDF-to-Mesh Engine for VoxelScan.
 *
 * Implements the full 256-case Lorensen-Cline Marching Cubes algorithm to convert a
 * [ScalableTsdfVolume] voxel grid into a watertight, smooth, export-ready indexed triangle mesh
 * ([GpuMeshSnapshot]) suitable for OpenGL ES 3.0 GPU rendering and `.glb` / `.obj` / `.ply` export.
 *
 * Supports two complementary execution modes:
 * 1. **Real-Time Incremental Preview** ([updateIncremental] + [buildLivePreviewMesh]):
 *    Re-triangulates only dirty cubes touched by the latest depth frame for smooth 60 FPS live
 *    AR mesh overlay during scanning.
 * 2. **Complete Export-Ready Reconstruction** ([generateExportMesh] / [convertTsdfToMesh]):
 *    Operates on an isolated copy of the TSDF grid and runs a 6-stage completeness & polish pipeline:
 *    - Stage 1: Smart 3D Morphological TSDF Gap Closure (seals 1–2 voxel surface pinholes).
 *    - Stage 2: Dominant Floor & Wall Completion (bridges occluded floor/wall patches inside the
 *      scanned room footprint without touching real furniture).
 *    - Stage 3: Full 256-case Marching Cubes extraction with canonical 64-bit edge-key welding.
 *    - Stage 4: Connected-Component (Union-Find) Floating-Noise Island Removal.
 *    - Stage 5: Feature-Aware Edge-Preserving Taubin Smoothing (smooths flat walls & floors while
 *      preserving crisp 90° edges on desks, monitors, doorways, and tabletop items).
 *    - Stage 6: Final area-weighted smooth unit normals and tight metric bounds.
 */
class SurfaceMeshGenerator(
    private val defaultConfig: SurfaceMeshConfig = SurfaceMeshConfig()
) {
    /**
     * Cached triangle payload for a single lattice cube in incremental preview mode.
     * Stores canonical 64-bit lattice edge keys for cross-cube vertex welding and 6 floats per
     * triangle corner `(x, y, z, r, g, b)` with RGB in `0..1`.
     */
    private class CubeChunk(
        val edgeKeys: LongArray,
        val posRgb: FloatArray
    ) {
        val triangleCount: Int get() = edgeKeys.size / 3
    }

    private class CubeScratch {
        val cornerTsdf = FloatArray(8)
        val cornerR = FloatArray(8)
        val cornerG = FloatArray(8)
        val cornerB = FloatArray(8)
        val edgeVertPosRgb = FloatArray(12 * 6)
        val edgeKeys = LongArray(12)
    }

    private val stateLock = Any()
    private val cubeChunks = HashMap<Long, CubeChunk>(8_192)
    private var totalLiveTriangles = 0
    private var meshVersion = 0L

    fun liveTriangleCount(): Int = synchronized(stateLock) { totalLiveTriangles }

    fun activeCubeCount(): Int = synchronized(stateLock) { cubeChunks.size }

    fun version(): Long = synchronized(stateLock) { meshVersion }

    fun clear() = synchronized(stateLock) {
        cubeChunks.clear()
        totalLiveTriangles = 0
        meshVersion++
    }

    // ============================================================================================
    // 1. REAL-TIME INCREMENTAL MARCHING CUBES (LIVE SCAN PREVIEW)
    // ============================================================================================

    /**
     * Incrementally updates only the dirty cubes drained from [volume] for 60 FPS live preview.
     * Returns true if any cube geometry changed.
     */
    fun updateIncremental(
        volume: ScalableTsdfVolume,
        minCornerWeight: Float = defaultConfig.minCornerWeight
    ): Boolean = synchronized(stateLock) {
        val dirty = volume.drainDirtyCubes()
        if (dirty.isEmpty()) return false

        val voxelSize = volume.voxelSizeMeters
        val scratch = CubeScratch()
        var changed = false

        for (cubeKey in dirty) {
            val cx = ScalableTsdfVolume.unpackX(cubeKey)
            val cy = ScalableTsdfVolume.unpackY(cubeKey)
            val cz = ScalableTsdfVolume.unpackZ(cubeKey)

            val prev = cubeChunks[cubeKey]
            val newChunk = extractSingleCubeChunk(
                volume = volume,
                cx = cx,
                cy = cy,
                cz = cz,
                voxelSize = voxelSize,
                minCornerWeight = minCornerWeight,
                scratch = scratch
            )

            if (newChunk == null) {
                if (prev != null) {
                    totalLiveTriangles -= prev.triangleCount
                    cubeChunks.remove(cubeKey)
                    changed = true
                }
                continue
            }

            if (prev == null && cubeChunks.size >= defaultConfig.maxActiveCubes) continue

            if (prev != null) {
                totalLiveTriangles -= prev.triangleCount
            }
            cubeChunks[cubeKey] = newChunk
            totalLiveTriangles += newChunk.triangleCount
            changed = true
        }

        if (changed) {
            meshVersion++
        }
        return changed
    }

    /**
     * Welds currently cached incremental cube chunks into a fast [GpuMeshSnapshot] for live AR preview.
     */
    fun buildLivePreviewMesh(): GpuMeshSnapshot {
        val chunksSnapshot: List<CubeChunk>
        val estTris: Int
        synchronized(stateLock) {
            if (cubeChunks.isEmpty() || totalLiveTriangles <= 0) return GpuMeshSnapshot.EMPTY
            chunksSnapshot = cubeChunks.values.toList()
            estTris = totalLiveTriangles
        }
        return weldChunksToSnapshot(
            chunks = chunksSnapshot,
            estimatedTriangles = estTris,
            minIslandTriangles = 0,
            smoothIterations = 0,
            sharpEdgeCosThreshold = defaultConfig.sharpEdgeCosThreshold
        )
    }

    // ============================================================================================
    // 2. COMPLETE EXPORT-READY MARCHING CUBES PIPELINE
    // ============================================================================================

    /**
     * Converts a [ScalableTsdfVolume] voxel grid into a complete, watertight, smooth, noise-free
     * indexed triangle mesh ready for OpenGL ES 3.0 rendering and Blender `.glb` / `.obj` / `.ply`
     * 3D export.
     *
     * Operates on an independent copy of [volume] so the caller's live TSDF grid is never mutated.
     */
    fun generateExportMesh(
        volume: ScalableTsdfVolume,
        detectedPlanes: List<DetectedPlane3D> = emptyList(),
        config: SurfaceMeshConfig = defaultConfig,
        onProgress: ((String) -> Unit)? = null
    ): GpuMeshSnapshot {
        if (volume.voxelCount() == 0) return GpuMeshSnapshot.EMPTY

        val workVolume = volume.deepCopy()

        // Stage 1: Smart 3D Morphological TSDF Gap Closure (seals 1–2 voxel surface pinholes)
        if (config.enableGapClosure) {
            onProgress?.invoke("Closing micro-gaps in surface volume…")
            applyMorphologicalTsdfGapClosure(workVolume, passes = 2)
        }

        // Stage 2: Dominant Floor & Wall Completion inside the scanned room footprint
        if (config.enableFloorWallCompletion) {
            onProgress?.invoke("Completing floor and wall continuity…")
            applyFloorAndWallCompletion(workVolume, detectedPlanes)
            // One gentle post-completion blend pass to stitch floor/wall seams smoothly
            if (config.enableGapClosure) {
                applyMorphologicalTsdfGapClosure(workVolume, passes = 1)
            }
        }

        // Stage 3: Full 256-Case Marching Cubes Extraction across all active cubes
        onProgress?.invoke("Running Marching Cubes surface extraction…")
        val allCubes = workVolume.collectAllActiveCubes(minWeight = config.minCornerWeight)
        if (allCubes.isEmpty()) return GpuMeshSnapshot.EMPTY

        val voxelSize = workVolume.voxelSizeMeters
        val scratch = CubeScratch()
        val extractedChunks = ArrayList<CubeChunk>(min(allCubes.size, config.maxActiveCubes))
        var triTotal = 0

        for (cubeKey in allCubes) {
            if (extractedChunks.size >= config.maxActiveCubes) break
            val cx = ScalableTsdfVolume.unpackX(cubeKey)
            val cy = ScalableTsdfVolume.unpackY(cubeKey)
            val cz = ScalableTsdfVolume.unpackZ(cubeKey)
            val chunk = extractSingleCubeChunk(
                volume = workVolume,
                cx = cx,
                cy = cy,
                cz = cz,
                voxelSize = voxelSize,
                minCornerWeight = config.minCornerWeight,
                scratch = scratch
            )
            if (chunk != null) {
                extractedChunks.add(chunk)
                triTotal += chunk.triangleCount
            }
        }

        if (extractedChunks.isEmpty() || triTotal <= 0) return GpuMeshSnapshot.EMPTY

        // Stage 4, 5 & 6: Canonical Edge Welding + Floating-Island Noise Filter +
        // Feature-Aware Edge-Preserving Taubin Smoothing + Smooth Area-Weighted Normals
        onProgress?.invoke("Removing floating noise & polishing edges…")
        synchronized(stateLock) { meshVersion++ }
        return weldChunksToSnapshot(
            chunks = extractedChunks,
            estimatedTriangles = triTotal,
            minIslandTriangles = config.minIslandTriangles,
            smoothIterations = config.edgePreservingSmoothIterations,
            sharpEdgeCosThreshold = config.sharpEdgeCosThreshold
        )
    }

    /**
     * Convenience alias matching standard TSDF-to-mesh conversion terminology.
     */
    fun convertTsdfToMesh(
        volume: ScalableTsdfVolume,
        config: SurfaceMeshConfig = defaultConfig
    ): GpuMeshSnapshot = generateExportMesh(volume = volume, detectedPlanes = emptyList(), config = config)

    // ============================================================================================
    // STAGE 1: SMART 3D MORPHOLOGICAL TSDF GAP CLOSURE
    // ============================================================================================

    /**
     * Closes 1–2 voxel holes and missing sign-bracket corners along observed surfaces.
     * Only fills empty or low-weight voxels that are immediately adjacent to valid surface voxels
     * and supported by at least 4 valid 6-/18-connected neighbors, interpolating TSDF & RGB cleanly
     * without ever inflating open air or erasing real cutouts/doorways.
     */
    private fun applyMorphologicalTsdfGapClosure(
        volume: ScalableTsdfVolume,
        passes: Int
    ) {
        // 6-connected face neighbors (higher weight) + 12 edge neighbors (diagonal fill support)
        val nDx = intArrayOf(
            -1, 1, 0, 0, 0, 0,
            -1, 1, -1, 1, -1, 1, -1, 1, 0, 0, 0, 0
        )
        val nDy = intArrayOf(
            0, 0, -1, 1, 0, 0,
            -1, -1, 1, 1, 0, 0, 0, 0, -1, 1, -1, 1
        )
        val nDz = intArrayOf(
            0, 0, 0, 0, -1, 1,
            0, 0, 0, 0, -1, -1, 1, 1, -1, -1, 1, 1
        )

        repeat(passes) {
            // Collect candidate empty/weak voxels neighboring near-zero-crossing voxels
            val candidates = HashSet<Long>(4_096)
            for ((k, v) in volume.allVoxelEntries()) {
                if (v.weight < 0.35f || v.status == ScalableTsdfVolume.STATUS_DELETE) continue
                if (abs(v.tsdf) > 0.72f) continue
                val vx = ScalableTsdfVolume.unpackX(k)
                val vy = ScalableTsdfVolume.unpackY(k)
                val vz = ScalableTsdfVolume.unpackZ(k)
                for (i in 0 until 6) {
                    val nx = vx + nDx[i]
                    val ny = vy + nDy[i]
                    val nz = vz + nDz[i]
                    val nKey = ScalableTsdfVolume.packKey(nx, ny, nz)
                    val existing = volume.getVoxelByKey(nKey)
                    if (existing == null || existing.weight < 0.35f) {
                        candidates.add(nKey)
                    }
                }
            }

            if (candidates.isEmpty()) return

            val toCommit = ArrayList<Pair<Long, ScalableTsdfVolume.Voxel>>(candidates.size / 2 + 16)
            for (cKey in candidates) {
                val cx = ScalableTsdfVolume.unpackX(cKey)
                val cy = ScalableTsdfVolume.unpackY(cKey)
                val cz = ScalableTsdfVolume.unpackZ(cKey)

                var faceNeighborCount = 0
                var totalNeighborCount = 0
                var hasPos = false
                var hasNeg = false
                var sumW = 0f
                var sumTsdf = 0f
                var sumR = 0f
                var sumG = 0f
                var sumB = 0f

                for (i in 0 until 18) {
                    val nv = volume.getVoxel(cx + nDx[i], cy + nDy[i], cz + nDz[i]) ?: continue
                    if (nv.weight < 0.35f || nv.status == ScalableTsdfVolume.STATUS_DELETE) continue
                    val distWeight = if (i < 6) 1.0f else 0.55f
                    if (i < 6) faceNeighborCount++
                    totalNeighborCount++
                    if (nv.tsdf >= 0f) hasPos = true else hasNeg = true

                    val w = distWeight * min(nv.weight, 4f)
                    sumW += w
                    sumTsdf += nv.tsdf * w
                    sumR += nv.r * w
                    sumG += nv.g * w
                    sumB += nv.b * w
                }

                // Require strong local support (either >=4 face neighbors, OR >=3 face neighbors with
                // >=6 total 18-connected neighbors, OR a sign-bracket boundary with >=2 face & >=5 total)
                val strongSupport = faceNeighborCount >= 4 ||
                    (faceNeighborCount >= 3 && totalNeighborCount >= 6) ||
                    (hasPos && hasNeg && faceNeighborCount >= 2 && totalNeighborCount >= 5)

                if (strongSupport && sumW > 0f) {
                    val avgTsdf = (sumTsdf / sumW).coerceIn(-1f, 1f)
                    toCommit.add(
                        cKey to ScalableTsdfVolume.Voxel(
                            tsdf = avgTsdf,
                            weight = 0.65f,
                            r = (sumR / sumW).coerceIn(0f, 255f),
                            g = (sumG / sumW).coerceIn(0f, 255f),
                            b = (sumB / sumW).coerceIn(0f, 255f),
                            status = ScalableTsdfVolume.STATUS_ADD
                        )
                    )
                }
            }

            for ((key, voxel) in toCommit) {
                volume.putVoxel(
                    ScalableTsdfVolume.unpackX(key),
                    ScalableTsdfVolume.unpackY(key),
                    ScalableTsdfVolume.unpackZ(key),
                    voxel
                )
            }
        }
    }

    // ============================================================================================
    // STAGE 2: DOMINANT FLOOR & WALL COMPLETION
    // ============================================================================================

    /**
     * Bridges occluded/missed floor patches inside the scanned room's XZ footprint (e.g., directly
     * beneath the user's feet or shadowed behind desks/sofas) and reinforces thin vertical gaps
     * along tracked wall planes — strictly NEVER overwriting existing furniture voxels!
     */
    private fun applyFloorAndWallCompletion(
        volume: ScalableTsdfVolume,
        detectedPlanes: List<DetectedPlane3D>
    ) {
        val bounds = volume.voxelBounds() ?: return
        val spanX = bounds.maxVx - bounds.minVx + 1
        val spanZ = bounds.maxVz - bounds.minVz + 1
        val spanY = bounds.maxVy - bounds.minVy + 1
        // Require a real multi-voxel room/surface span (skip tiny isolated test cubes < 12 voxels wide)
        if (spanX < 12 || spanZ < 12 || spanX > 360 || spanZ > 360) return

        val voxelSize = volume.voxelSizeMeters
        val invVoxel = 1f / voxelSize

        // 1. Estimate dominant floor Y voxel index from tracked FLOOR planes or lowest voxel histogram
        val floorPlaneY = detectedPlanes
            .filter { it.role == PlaneRole.FLOOR }
            .minOfOrNull { it.center.y }

        val floorVy: Int = if (floorPlaneY != null) {
            floor(floorPlaneY * invVoxel + 0.5f).toInt()
        } else {
            // Find the lowest horizontal band (within bottom 30% of height) with the highest zero-crossing count
            val searchMaxVy = bounds.minVy + max(4, (spanY * 0.28f).toInt())
            val yHist = IntArray(searchMaxVy - bounds.minVy + 1)
            for ((k, v) in volume.allVoxelEntries()) {
                if (v.weight < 0.35f || abs(v.tsdf) > 0.50f) continue
                val vy = ScalableTsdfVolume.unpackY(k)
                if (vy in bounds.minVy..searchMaxVy) {
                    yHist[vy - bounds.minVy]++
                }
            }
            var bestIdx = 0
            var bestCount = 0
            for (i in yHist.indices) {
                if (yHist[i] > bestCount) {
                    bestCount = yHist[i]
                    bestIdx = i
                }
            }
            if (bestCount < 24) return
            bounds.minVy + bestIdx
        }

        // 2. Build per-row and per-column room footprint envelopes and sample observed floor RGB
        val rowMinX = IntArray(spanZ) { Int.MAX_VALUE }
        val rowMaxX = IntArray(spanZ) { Int.MIN_VALUE }
        val colMinZ = IntArray(spanX) { Int.MAX_VALUE }
        val colMaxZ = IntArray(spanX) { Int.MIN_VALUE }

        var floorR = 0f
        var floorG = 0f
        var floorB = 0f
        var floorSamples = 0
        val existingFloorXz = HashSet<Long>(2_048)

        for ((k, v) in volume.allVoxelEntries()) {
            if (v.weight < 0.35f || v.status == ScalableTsdfVolume.STATUS_DELETE) continue
            if (abs(v.tsdf) > 0.65f) continue
            val vx = ScalableTsdfVolume.unpackX(k)
            val vy = ScalableTsdfVolume.unpackY(k)
            val vz = ScalableTsdfVolume.unpackZ(k)

            val rx = vx - bounds.minVx
            val rz = vz - bounds.minVz
            if (rx in 0 until spanX && rz in 0 until spanZ) {
                if (vx < rowMinX[rz]) rowMinX[rz] = vx
                if (vx > rowMaxX[rz]) rowMaxX[rz] = vx
                if (vz < colMinZ[rx]) colMinZ[rx] = vz
                if (vz > colMaxZ[rx]) colMaxZ[rx] = vz
            }

            if (abs(vy - floorVy) <= 1) {
                existingFloorXz.add(packXz(vx, vz))
                floorR += v.r
                floorG += v.g
                floorB += v.b
                floorSamples++
            }
        }

        val avgR = if (floorSamples > 0) (floorR / floorSamples).coerceIn(45f, 220f) else 122f
        val avgG = if (floorSamples > 0) (floorG / floorSamples).coerceIn(45f, 220f) else 108f
        val avgB = if (floorSamples > 0) (floorB / floorSamples).coerceIn(45f, 220f) else 94f

        // 3. Fill missing floor cells strictly inside the room's inner XZ envelope (inset by 1 voxel)
        val tsdfStep = (voxelSize / volume.truncationMeters).coerceIn(0.25f, 0.55f)
        for (rz in 1 until spanZ - 1) {
            val minX = rowMinX[rz]
            val maxX = rowMaxX[rz]
            if (minX >= maxX - 2) continue
            val vz = bounds.minVz + rz

            for (vx in (minX + 1) until maxX) {
                val rx = vx - bounds.minVx
                if (rx !in 1 until spanX - 1) continue
                val minZ = colMinZ[rx]
                val maxZ = colMaxZ[rx]
                if (vz <= minZ || vz >= maxZ) continue

                // Skip if floor already has valid coverage here
                if (existingFloorXz.contains(packXz(vx, vz))) continue

                // Sample nearest observed floor color within a small 2-voxel window if available, else avg
                var cr = avgR
                var cg = avgG
                var cb = avgB
                val nearFloor = volume.getVoxel(vx - 1, floorVy, vz)
                    ?: volume.getVoxel(vx + 1, floorVy, vz)
                    ?: volume.getVoxel(vx, floorVy, vz - 1)
                    ?: volume.getVoxel(vx, floorVy, vz + 1)
                if (nearFloor != null && nearFloor.weight >= 0.45f) {
                    cr = (nearFloor.r * 0.65f + avgR * 0.35f)
                    cg = (nearFloor.g * 0.65f + avgG * 0.35f)
                    cb = (nearFloor.b * 0.65f + avgB * 0.35f)
                }

                // Write clean 3-layer zero-crossing (-1 = solid below, 0 = surface, +1 = air above)
                // ONLY into cells that do NOT already contain observed furniture/wall voxels!
                for (dy in -1..1) {
                    val ty = floorVy + dy
                    val existing = volume.getVoxel(vx, ty, vz)
                    if (existing != null && existing.weight >= 0.45f) continue
                    val sdf = (dy * tsdfStep).coerceIn(-1f, 1f)
                    volume.putVoxel(
                        vx,
                        ty,
                        vz,
                        ScalableTsdfVolume.Voxel(
                            tsdf = sdf,
                            weight = 0.72f,
                            r = cr,
                            g = cg,
                            b = cb,
                            status = ScalableTsdfVolume.STATUS_ADD
                        )
                    )
                }
            }
        }

        // 4. Complete missing sections along all 4 perimeter walls + corners when wall surfaces exist
        //    (closes CameraX+IMU or partial-sweep wall gaps cleanly without overwriting foreground furniture)
        val wallMinVx = bounds.minVx + 1
        val wallMaxVx = bounds.maxVx - 1
        val wallMinVz = bounds.minVz + 1
        val wallMaxVz = bounds.maxVz - 1
        val maxRoomHeightVoxels = floor(3.4f * invVoxel).toInt().coerceAtLeast(18)
        val rawTopVy = min(bounds.maxVy, floorVy + maxRoomHeightVoxels)
        val minWallTopVy = floorVy + floor(2.15f * invVoxel).toInt().coerceAtLeast(14)

        // Only complete perimeter walls if the scan actually spans wall height (>= 1.2m above floor)
        if (rawTopVy - floorVy >= floor(1.2f * invVoxel).toInt().coerceAtLeast(10) &&
            wallMaxVx - wallMinVx >= 14 && wallMaxVz - wallMinVz >= 14
        ) {
            val wallTopVy = max(rawTopVy, minWallTopVy).coerceAtMost(floorVy + maxRoomHeightVoxels)

            // Sample average wall color per side from observed wall voxels near each perimeter
            var leftR = 0f; var leftG = 0f; var leftB = 0f; var leftN = 0
            var rightR = 0f; var rightG = 0f; var rightB = 0f; var rightN = 0
            var backR = 0f; var backG = 0f; var backB = 0f; var backN = 0
            var frontR = 0f; var frontG = 0f; var frontB = 0f; var frontN = 0

            for ((k, v) in volume.allVoxelEntries()) {
                if (v.weight < 0.35f || v.status == ScalableTsdfVolume.STATUS_DELETE || abs(v.tsdf) > 0.6f) continue
                val vx = ScalableTsdfVolume.unpackX(k)
                val vy = ScalableTsdfVolume.unpackY(k)
                val vz = ScalableTsdfVolume.unpackZ(k)
                if (vy < floorVy + 3 || vy > wallTopVy) continue
                if (abs(vx - wallMinVx) <= 2) { leftR += v.r; leftG += v.g; leftB += v.b; leftN++ }
                if (abs(vx - wallMaxVx) <= 2) { rightR += v.r; rightG += v.g; rightB += v.b; rightN++ }
                if (abs(vz - wallMinVz) <= 2) { backR += v.r; backG += v.g; backB += v.b; backN++ }
                if (abs(vz - wallMaxVz) <= 2) { frontR += v.r; frontG += v.g; frontB += v.b; frontN++ }
            }

            val totalWallSamples = leftN + rightN + backN + frontN
            if (totalWallSamples >= 40) {
                val allWallR = ((leftR + rightR + backR + frontR) / totalWallSamples).coerceIn(40f, 235f)
                val allWallG = ((leftG + rightG + backG + frontG) / totalWallSamples).coerceIn(40f, 235f)
                val allWallB = ((leftB + rightB + backB + frontB) / totalWallSamples).coerceIn(40f, 235f)

                fun sideColor(r: Float, g: Float, b: Float, n: Int): Triple<Float, Float, Float> =
                    if (n > 8) Triple((r / n).coerceIn(40f, 235f), (g / n).coerceIn(40f, 235f), (b / n).coerceIn(40f, 235f))
                    else Triple(allWallR, allWallG, allWallB)

                val (lr, lg, lb) = sideColor(leftR, leftG, leftB, leftN)
                val (rr, rg, rb) = sideColor(rightR, rightG, rightB, rightN)
                val (br, bg, bb) = sideColor(backR, backG, backB, backN)
                val (fr, fg, fb) = sideColor(frontR, frontG, frontB, frontN)

            fun writeWallVoxelColumn(
                vx: Int,
                vy: Int,
                vz: Int,
                nx: Int,
                nz: Int,
                cr: Float,
                cg: Float,
                cb: Float
            ) {
                // Sample local neighbor wall voxel color if available so seams blend invisibly
                val near = volume.getVoxel(vx, vy - 1, vz)
                    ?: volume.getVoxel(vx, vy + 1, vz)
                    ?: volume.getVoxel(vx + nz, vy, vz + nx)
                    ?: volume.getVoxel(vx - nz, vy, vz - nx)
                val wr = if (near != null && near.weight >= 0.45f) near.r * 0.7f + cr * 0.3f else cr
                val wg = if (near != null && near.weight >= 0.45f) near.g * 0.7f + cg * 0.3f else cg
                val wb = if (near != null && near.weight >= 0.45f) near.b * 0.7f + cb * 0.3f else cb

                // Normal points INWARD into the room: +1 along normal = air (+tsdf), -1 = behind wall (-tsdf)
                for (dn in -1..1) {
                    val tx = vx + nx * dn
                    val tz = vz + nz * dn
                    val existing = volume.getVoxel(tx, vy, tz)
                    if (existing != null && existing.weight >= 0.50f) continue
                    val sdf = (dn * tsdfStep).coerceIn(-1f, 1f)
                    volume.putVoxel(
                        tx,
                        vy,
                        tz,
                        ScalableTsdfVolume.Voxel(
                            tsdf = sdf,
                            weight = 0.62f,
                            r = wr,
                            g = wg,
                            b = wb,
                            status = ScalableTsdfVolume.STATUS_ADD
                        )
                    )
                }
            }

            // Fill -X (left, inward normal +X) and +X (right, inward normal -X) walls
            for (vz in wallMinVz..wallMaxVz) {
                for (vy in floorVy..wallTopVy) {
                    writeWallVoxelColumn(wallMinVx, vy, vz, nx = 1, nz = 0, cr = lr, cg = lg, cb = lb)
                    writeWallVoxelColumn(wallMaxVx, vy, vz, nx = -1, nz = 0, cr = rr, cg = rg, cb = rb)
                }
            }
            // Fill -Z (back, inward normal +Z) and +Z (front, inward normal -Z) walls
            for (vx in wallMinVx..wallMaxVx) {
                for (vy in floorVy..wallTopVy) {
                    writeWallVoxelColumn(vx, vy, wallMinVz, nx = 0, nz = 1, cr = br, cg = bg, cb = bb)
                    writeWallVoxelColumn(vx, vy, wallMaxVz, nx = 0, nz = -1, cr = fr, cg = fg, cb = fb)
                }
            }
            }
        }

        // 5. Reinforce tracked ARCore WALL planes gently into any empty gaps along the plane polygon
        for (plane in detectedPlanes) {
            if (plane.role != PlaneRole.WALL || plane.polygonWorld.size < 3) continue
            val p0 = plane.polygonWorld[0]
            val p1 = plane.polygonWorld[1]
            val p2 = plane.polygonWorld[2]
            val n = (p1 - p0).cross(p2 - p0).normalized()
            if (abs(n.y) < 0.45f) {
                volume.reinforcePlanePolygon(
                    plane = plane,
                    normal = n,
                    colorR = 176f,
                    colorG = 184f,
                    colorB = 196f,
                    priorWeight = 0.60f
                )
            }
        }
    }

    private fun packXz(vx: Int, vz: Int): Long =
        ((vx.toLong() + 1_048_576L) shl 24) or ((vz.toLong() + 1_048_576L) and 0xFFFFFFL)

    // ============================================================================================
    // STAGE 3: 256-CASE MARCHING CUBES SINGLE-CUBE EXTRACTION
    // ============================================================================================

    private fun extractSingleCubeChunk(
        volume: ScalableTsdfVolume,
        cx: Int,
        cy: Int,
        cz: Int,
        voxelSize: Float,
        minCornerWeight: Float,
        scratch: CubeScratch
    ): CubeChunk? {
        val cornerTsdf = scratch.cornerTsdf
        val cornerR = scratch.cornerR
        val cornerG = scratch.cornerG
        val cornerB = scratch.cornerB
        val edgeVertPosRgb = scratch.edgeVertPosRgb
        val edgeKeysScratch = scratch.edgeKeys

        var cubeIndex = 0
        for (c in 0 until 8) {
            val vx = cx + MarchingCubesTables.CORNER_DX[c]
            val vy = cy + MarchingCubesTables.CORNER_DY[c]
            val vz = cz + MarchingCubesTables.CORNER_DZ[c]
            val v = volume.getVoxel(vx, vy, vz)
            if (v == null || v.weight < minCornerWeight || v.status == ScalableTsdfVolume.STATUS_DELETE) {
                return null
            }
            cornerTsdf[c] = v.tsdf
            cornerR[c] = v.r * (1f / 255f)
            cornerG[c] = v.g * (1f / 255f)
            cornerB[c] = v.b * (1f / 255f)
            if (v.tsdf < 0f) {
                cubeIndex = cubeIndex or (1 shl c)
            }
        }

        if (cubeIndex == 0 || cubeIndex == 255) return null

        val edgeMask = MarchingCubesTables.EDGE_TABLE[cubeIndex]
        val triEdges = MarchingCubesTables.TRI_TABLE[cubeIndex]
        if (edgeMask == 0 || triEdges.isEmpty()) return null

        // Interpolate zero-crossing vertices along each active edge of this cube
        for (e in 0 until 12) {
            if ((edgeMask and (1 shl e)) == 0) continue
            val ca = MarchingCubesTables.EDGE_CORNER_A[e]
            val cb = MarchingCubesTables.EDGE_CORNER_B[e]

            val va = cornerTsdf[ca]
            val vb = cornerTsdf[cb]
            val denom = vb - va
            val t = if (abs(denom) > 1e-5f) (-va / denom).coerceIn(0.02f, 0.98f) else 0.5f

            val ax = (cx + MarchingCubesTables.CORNER_DX[ca]) * voxelSize
            val ay = (cy + MarchingCubesTables.CORNER_DY[ca]) * voxelSize
            val az = (cz + MarchingCubesTables.CORNER_DZ[ca]) * voxelSize
            val bx = (cx + MarchingCubesTables.CORNER_DX[cb]) * voxelSize
            val by = (cy + MarchingCubesTables.CORNER_DY[cb]) * voxelSize
            val bz = (cz + MarchingCubesTables.CORNER_DZ[cb]) * voxelSize

            val off = e * 6
            edgeVertPosRgb[off] = ax + t * (bx - ax)
            edgeVertPosRgb[off + 1] = ay + t * (by - ay)
            edgeVertPosRgb[off + 2] = az + t * (bz - az)
            edgeVertPosRgb[off + 3] = (cornerR[ca] + t * (cornerR[cb] - cornerR[ca])).coerceIn(0f, 1f)
            edgeVertPosRgb[off + 4] = (cornerG[ca] + t * (cornerG[cb] - cornerG[ca])).coerceIn(0f, 1f)
            edgeVertPosRgb[off + 5] = (cornerB[ca] + t * (cornerB[cb] - cornerB[ca])).coerceIn(0f, 1f)

            edgeKeysScratch[e] = canonicalEdgeKey(cx, cy, cz, e)
        }

        val triVertCount = triEdges.size
        val chunkKeys = LongArray(triVertCount)
        val chunkPosRgb = FloatArray(triVertCount * 6)
        for (i in 0 until triVertCount) {
            val e = triEdges[i]
            chunkKeys[i] = edgeKeysScratch[e]
            val src = e * 6
            val dst = i * 6
            chunkPosRgb[dst] = edgeVertPosRgb[src]
            chunkPosRgb[dst + 1] = edgeVertPosRgb[src + 1]
            chunkPosRgb[dst + 2] = edgeVertPosRgb[src + 2]
            chunkPosRgb[dst + 3] = edgeVertPosRgb[src + 3]
            chunkPosRgb[dst + 4] = edgeVertPosRgb[src + 4]
            chunkPosRgb[dst + 5] = edgeVertPosRgb[src + 5]
        }

        return CubeChunk(chunkKeys, chunkPosRgb)
    }

    /**
     * Canonical unique 64-bit key for any 3D lattice edge so all 4 cubes sharing an edge weld to
     * the exact same vertex index.
     * Axis encoding: 0 = X-edge, 1 = Y-edge, 2 = Z-edge.
     */
    private fun canonicalEdgeKey(cx: Int, cy: Int, cz: Int, edge: Int): Long {
        var vx = cx
        var vy = cy
        var vz = cz
        val axis: Int
        when (edge) {
            0 -> { axis = 0 }
            1 -> { vx += 1; axis = 2 }
            2 -> { vz += 1; axis = 0 }
            3 -> { axis = 2 }
            4 -> { vy += 1; axis = 0 }
            5 -> { vx += 1; vy += 1; axis = 2 }
            6 -> { vy += 1; vz += 1; axis = 0 }
            7 -> { vy += 1; axis = 2 }
            8 -> { axis = 1 }
            9 -> { vx += 1; axis = 1 }
            10 -> { vx += 1; vz += 1; axis = 1 }
            else -> { vz += 1; axis = 1 }
        }
        val bias = 524_288L
        val mask = 0xFFFFFL
        val px = (vx.toLong() + bias) and mask
        val py = (vy.toLong() + bias) and mask
        val pz = (vz.toLong() + bias) and mask
        return (axis.toLong() shl 60) or (px shl 40) or (py shl 20) or pz
    }

    // ============================================================================================
    // STAGES 4, 5 & 6: WELDING, FLOATING-ISLAND NOISE REMOVAL & EDGE-PRESERVING SMOOTHING
    // ============================================================================================

    private fun weldChunksToSnapshot(
        chunks: Collection<CubeChunk>,
        estimatedTriangles: Int,
        minIslandTriangles: Int,
        smoothIterations: Int,
        sharpEdgeCosThreshold: Float
    ): GpuMeshSnapshot {
        val estVerts = (estimatedTriangles * 2).coerceAtLeast(256)
        val edgeToIndex = HashMap<Long, Int>(estVerts)
        var posCap = estVerts * 3
        var positions = FloatArray(posCap)
        var colors = FloatArray(posCap)
        val indices = IntArray(estimatedTriangles * 3)

        var vCount = 0
        var iCount = 0

        for (chunk in chunks) {
            val keys = chunk.edgeKeys
            val data = chunk.posRgb
            var k = 0
            while (k + 2 < keys.size) {
                val i0 = getOrAddVertex(keys[k], data, k * 6, edgeToIndex, vCount) { newSize ->
                    if (newSize * 3 > posCap) {
                        posCap = (posCap * 2).coerceAtLeast(newSize * 3)
                        positions = positions.copyOf(posCap)
                        colors = colors.copyOf(posCap)
                    }
                    positions to colors
                }
                if (i0 == vCount) vCount++

                val i1 = getOrAddVertex(keys[k + 1], data, (k + 1) * 6, edgeToIndex, vCount) { newSize ->
                    if (newSize * 3 > posCap) {
                        posCap = (posCap * 2).coerceAtLeast(newSize * 3)
                        positions = positions.copyOf(posCap)
                        colors = colors.copyOf(posCap)
                    }
                    positions to colors
                }
                if (i1 == vCount) vCount++

                val i2 = getOrAddVertex(keys[k + 2], data, (k + 2) * 6, edgeToIndex, vCount) { newSize ->
                    if (newSize * 3 > posCap) {
                        posCap = (posCap * 2).coerceAtLeast(newSize * 3)
                        positions = positions.copyOf(posCap)
                        colors = colors.copyOf(posCap)
                    }
                    positions to colors
                }
                if (i2 == vCount) vCount++

                if (i0 != i1 && i1 != i2 && i0 != i2 && iCount + 2 < indices.size) {
                    indices[iCount++] = i0
                    indices[iCount++] = i1
                    indices[iCount++] = i2
                }
                k += 3
            }
        }

        if (vCount == 0 || iCount == 0) return GpuMeshSnapshot.EMPTY

        var finalPos = positions.copyOf(vCount * 3)
        var finalColors = colors.copyOf(vCount * 3)
        var finalIndices = if (iCount == indices.size) indices else indices.copyOf(iCount)
        var finalVCount = vCount

        // Stage 4: Connected-Component Floating-Noise Island Removal
        if (minIslandTriangles > 0 && finalIndices.size >= minIslandTriangles * 3) {
            val filtered = filterFloatingNoiseIslands(
                positions = finalPos,
                colors = finalColors,
                indices = finalIndices,
                vertexCount = finalVCount,
                minIslandTriangles = minIslandTriangles
            )
            finalPos = filtered.positions
            finalColors = filtered.colors
            finalIndices = filtered.indices
            finalVCount = filtered.vertexCount
        }

        if (finalVCount == 0 || finalIndices.isEmpty()) return GpuMeshSnapshot.EMPTY

        // Stage 5: Feature-Aware Edge-Preserving Taubin Smoothing
        if (smoothIterations > 0) {
            applyEdgePreservingTaubinSmoothing(
                positions = finalPos,
                indices = finalIndices,
                vertexCount = finalVCount,
                iterations = smoothIterations,
                sharpEdgeCosThreshold = sharpEdgeCosThreshold
            )
        }

        // Stage 6: Final Smooth Area-Weighted Normals & Tight Bounding Box
        val normals = computeAreaWeightedNormals(finalPos, finalIndices, finalVCount)
        val bounds = computeTightBounds(finalPos, finalVCount)

        return GpuMeshSnapshot(
            positions = finalPos,
            normals = normals,
            colors = finalColors,
            indices = finalIndices,
            vertexCount = finalVCount,
            triangleCount = finalIndices.size / 3,
            bounds = bounds,
            version = meshVersion
        )
    }

    private data class FilteredMeshArrays(
        val positions: FloatArray,
        val colors: FloatArray,
        val indices: IntArray,
        val vertexCount: Int
    )

    /**
     * Connected-Component Union-Find Noise Filter:
     * Removes tiny disconnected floating dust islands (fewer than `threshold` triangles) while
     * always preserving the dominant room shell and furniture components.
     */
    private fun filterFloatingNoiseIslands(
        positions: FloatArray,
        colors: FloatArray,
        indices: IntArray,
        vertexCount: Int,
        minIslandTriangles: Int
    ): FilteredMeshArrays {
        val triCount = indices.size / 3
        if (triCount <= minIslandTriangles) {
            return FilteredMeshArrays(positions, colors, indices, vertexCount)
        }

        val parent = IntArray(vertexCount) { it }
        val rank = ByteArray(vertexCount)

        fun find(x: Int): Int {
            var r = x
            while (parent[r] != r) {
                parent[r] = parent[parent[r]]
                r = parent[r]
            }
            return r
        }

        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra == rb) return
            when {
                rank[ra] < rank[rb] -> parent[ra] = rb
                rank[ra] > rank[rb] -> parent[rb] = ra
                else -> {
                    parent[rb] = ra
                    rank[ra] = (rank[ra] + 1).toByte()
                }
            }
        }

        var t = 0
        while (t + 2 < indices.size) {
            val a = indices[t]
            val b = indices[t + 1]
            val c = indices[t + 2]
            union(a, b)
            union(b, c)
            t += 3
        }

        // Count triangles per connected component
        val compTriCounts = HashMap<Int, Int>(64)
        var maxCompTris = 0
        t = 0
        while (t + 2 < indices.size) {
            val root = find(indices[t])
            val next = (compTriCounts[root] ?: 0) + 1
            compTriCounts[root] = next
            if (next > maxCompTris) maxCompTris = next
            t += 3
        }

        // Adaptive floor: drop disconnected noise clusters smaller than max(minIslandTriangles, 0.4% of mesh),
        // but NEVER drop the largest component so small tabletop scans are never emptied.
        val adaptiveCutoff = min(
            maxCompTris - 1,
            max(minIslandTriangles, (triCount * 0.004f).toInt())
        )
        if (adaptiveCutoff <= 0) {
            return FilteredMeshArrays(positions, colors, indices, vertexCount)
        }

        // Count kept triangles
        var keptTris = 0
        t = 0
        while (t + 2 < indices.size) {
            val root = find(indices[t])
            val cnt = compTriCounts[root] ?: 0
            if (cnt >= adaptiveCutoff || cnt == maxCompTris) {
                keptTris++
            }
            t += 3
        }

        if (keptTris == triCount || keptTris == 0) {
            return FilteredMeshArrays(positions, colors, indices, vertexCount)
        }

        // Compact vertices & remap indices
        val remap = IntArray(vertexCount) { -1 }
        val newIndices = IntArray(keptTris * 3)
        var newVCount = 0
        var outI = 0

        t = 0
        while (t + 2 < indices.size) {
            val a = indices[t]
            val root = find(a)
            val cnt = compTriCounts[root] ?: 0
            if (cnt >= adaptiveCutoff || cnt == maxCompTris) {
                val b = indices[t + 1]
                val c = indices[t + 2]
                if (remap[a] == -1) remap[a] = newVCount++
                if (remap[b] == -1) remap[b] = newVCount++
                if (remap[c] == -1) remap[c] = newVCount++
                newIndices[outI++] = remap[a]
                newIndices[outI++] = remap[b]
                newIndices[outI++] = remap[c]
            }
            t += 3
        }

        val newPos = FloatArray(newVCount * 3)
        val newColors = FloatArray(newVCount * 3)
        for (oldV in 0 until vertexCount) {
            val newV = remap[oldV]
            if (newV >= 0) {
                val s = oldV * 3
                val d = newV * 3
                newPos[d] = positions[s]
                newPos[d + 1] = positions[s + 1]
                newPos[d + 2] = positions[s + 2]
                newColors[d] = colors[s]
                newColors[d + 1] = colors[s + 1]
                newColors[d + 2] = colors[s + 2]
            }
        }

        return FilteredMeshArrays(newPos, newColors, newIndices, newVCount)
    }

    /**
     * Feature-Aware Edge-Preserving Taubin Smoothing:
     * Uses per-vertex normal agreement `dot(n_a, n_b)` to weight Laplacian neighbors:
     * - Co-planar neighbors (`dot >= sharpEdgeCosThreshold`) receive weight `1.0` -> walls, floors,
     *   and tabletops become smooth and stair-step-free.
     * - Sharp crease neighbors (`dot < sharpEdgeCosThreshold`) receive tiny weight `0.06` -> 90°
     *   furniture edges (desks, monitors, pencil boxes, doorways) stay crisp and geometric!
     */
    private fun applyEdgePreservingTaubinSmoothing(
        positions: FloatArray,
        indices: IntArray,
        vertexCount: Int,
        iterations: Int,
        sharpEdgeCosThreshold: Float
    ) {
        val normals = computeAreaWeightedNormals(positions, indices, vertexCount)
        val sumX = FloatArray(vertexCount)
        val sumY = FloatArray(vertexCount)
        val sumZ = FloatArray(vertexCount)
        val weightSum = FloatArray(vertexCount)

        fun smoothPass(factor: Float) {
            sumX.fill(0f)
            sumY.fill(0f)
            sumZ.fill(0f)
            weightSum.fill(0f)

            var i = 0
            while (i + 2 < indices.size) {
                val a = indices[i]
                val b = indices[i + 1]
                val c = indices[i + 2]
                accumulateFeatureEdge(a, b, positions, normals, sharpEdgeCosThreshold, sumX, sumY, sumZ, weightSum)
                accumulateFeatureEdge(b, c, positions, normals, sharpEdgeCosThreshold, sumX, sumY, sumZ, weightSum)
                accumulateFeatureEdge(c, a, positions, normals, sharpEdgeCosThreshold, sumX, sumY, sumZ, weightSum)
                i += 3
            }

            for (v in 0 until vertexCount) {
                val w = weightSum[v]
                if (w < 1.5f) continue
                val o = v * 3
                val invW = 1f / w
                val avgX = sumX[v] * invW
                val avgY = sumY[v] * invW
                val avgZ = sumZ[v] * invW
                positions[o] += factor * (avgX - positions[o])
                positions[o + 1] += factor * (avgY - positions[o + 1])
                positions[o + 2] += factor * (avgZ - positions[o + 2])
            }
        }

        repeat(iterations) {
            smoothPass(0.34f)
            smoothPass(-0.35f)
        }
    }

    private fun accumulateFeatureEdge(
        a: Int,
        b: Int,
        pos: FloatArray,
        normals: FloatArray,
        cosThreshold: Float,
        sx: FloatArray,
        sy: FloatArray,
        sz: FloatArray,
        wSum: FloatArray
    ) {
        val oa = a * 3
        val ob = b * 3
        val dot = normals[oa] * normals[ob] +
            normals[oa + 1] * normals[ob + 1] +
            normals[oa + 2] * normals[ob + 2]
        val w = if (dot >= cosThreshold) 1.0f else 0.06f

        sx[a] += pos[ob] * w; sy[a] += pos[ob + 1] * w; sz[a] += pos[ob + 2] * w; wSum[a] += w
        sx[b] += pos[oa] * w; sy[b] += pos[oa + 1] * w; sz[b] += pos[oa + 2] * w; wSum[b] += w
    }

    private fun computeAreaWeightedNormals(
        positions: FloatArray,
        indices: IntArray,
        vertexCount: Int
    ): FloatArray {
        val normals = FloatArray(vertexCount * 3)
        var t = 0
        while (t + 2 < indices.size) {
            val o0 = indices[t] * 3
            val o1 = indices[t + 1] * 3
            val o2 = indices[t + 2] * 3

            val ax = positions[o1] - positions[o0]
            val ay = positions[o1 + 1] - positions[o0 + 1]
            val az = positions[o1 + 2] - positions[o0 + 2]
            val bx = positions[o2] - positions[o0]
            val by = positions[o2 + 1] - positions[o0 + 1]
            val bz = positions[o2 + 2] - positions[o0 + 2]

            val nx = ay * bz - az * by
            val ny = az * bx - ax * bz
            val nz = ax * by - ay * bx

            normals[o0] += nx; normals[o0 + 1] += ny; normals[o0 + 2] += nz
            normals[o1] += nx; normals[o1 + 1] += ny; normals[o1 + 2] += nz
            normals[o2] += nx; normals[o2 + 1] += ny; normals[o2 + 2] += nz
            t += 3
        }

        for (v in 0 until vertexCount) {
            val o = v * 3
            val nx = normals[o]
            val ny = normals[o + 1]
            val nz = normals[o + 2]
            val len = sqrt(nx * nx + ny * ny + nz * nz)
            if (len > 1e-6f) {
                normals[o] = nx / len
                normals[o + 1] = ny / len
                normals[o + 2] = nz / len
            } else {
                normals[o] = 0f
                normals[o + 1] = 1f
                normals[o + 2] = 0f
            }
        }
        return normals
    }

    private fun computeTightBounds(positions: FloatArray, vertexCount: Int): BoundingBox3D {
        if (vertexCount == 0) return BoundingBox3D.EMPTY
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY
        for (v in 0 until vertexCount) {
            val o = v * 3
            val px = positions[o]
            val py = positions[o + 1]
            val pz = positions[o + 2]
            if (px < minX) minX = px
            if (py < minY) minY = py
            if (pz < minZ) minZ = pz
            if (px > maxX) maxX = px
            if (py > maxY) maxY = py
            if (pz > maxZ) maxZ = pz
        }
        return BoundingBox3D(minX, minY, minZ, maxX, maxY, maxZ)
    }

    private inline fun getOrAddVertex(
        edgeKey: Long,
        data: FloatArray,
        srcOffset: Int,
        map: HashMap<Long, Int>,
        nextIndex: Int,
        ensureArrays: (Int) -> Pair<FloatArray, FloatArray>
    ): Int {
        val existing = map[edgeKey]
        if (existing != null) return existing
        val (posArr, colArr) = ensureArrays(nextIndex + 1)
        val dst = nextIndex * 3
        posArr[dst] = data[srcOffset]
        posArr[dst + 1] = data[srcOffset + 1]
        posArr[dst + 2] = data[srcOffset + 2]
        colArr[dst] = data[srcOffset + 3]
        colArr[dst + 1] = data[srcOffset + 4]
        colArr[dst + 2] = data[srcOffset + 5]
        map[edgeKey] = nextIndex
        return nextIndex
    }
}
