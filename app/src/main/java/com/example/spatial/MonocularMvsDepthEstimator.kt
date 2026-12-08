package com.example.spatial

import android.media.Image
import android.opengl.Matrix
import com.google.ar.core.CameraIntrinsics
import com.google.ar.core.Pose
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Calibrated metric depth frame paired with RGB colors and 4x4 camera pose matrices.
 * Camera coordinates follow OpenGL / ARCore convention: +X right, +Y up, -Z forward.
 */
data class RefinedDepthFrame(
    val width: Int,
    val height: Int,
    val depthMeters: FloatArray,
    val confidence: FloatArray,
    val rgbPacked: IntArray,
    val camToWorld: FloatArray,
    val worldToCam: FloatArray,
    val fx: Float,
    val fy: Float,
    val cx: Float,
    val cy: Float,
    val source: DepthSourceMode,
    val meanLuma: Float
)

/**
 * Implements Mobile3DRecon Section 4 (Yang et al., IEEE TVCG 2020):
 * 1. Keyframe pool & Top-2 Reference Selection (Eqs. 1–4): baseline ~0.6m + view-angle overlap.
 * 2. Multi-View Semi-Global Matching (Eqs. 5–11): inverse-depth plane sweep with direct 3D
 *    reprojection, 3x3 Census Transform Hamming distance, 8-path SGM with gradient-adaptive P2,
 *    and sub-level parabola fitting (used whenever ARCore Depth is unavailable or sparse).
 * 3. Drory + 5x5 Neighborhood Confidence Filtering (Eqs. 12–14): discards pixels with M(x) < 0.15.
 * 4. RGB Edge-Guided Joint Bilateral Depth Refinement (Eq. 17 edge weight e^(-alpha*|grad I|)):
 *    denoises planar surfaces while preserving crisp edges around desks, monitors, and small items.
 */
class MonocularMvsDepthEstimator(
    private val mvsWidth: Int = 128,
    private val mvsHeight: Int = 96,
    private val depthLevels: Int = 24,
    private val minDepthMeters: Float = 0.35f,
    private val maxDepthMeters: Float = 4.80f
) {
    private data class Keyframe(
        val width: Int,
        val height: Int,
        val luma: ByteArray,
        val census: ByteArray,
        val rgbPacked: IntArray,
        val camToWorld: FloatArray,
        val worldToCam: FloatArray,
        val camCenter: Vec3,
        val viewDir: Vec3,
        val fx: Float,
        val fy: Float,
        val cx: Float,
        val cy: Float
    )

    private val keyframes = ArrayDeque<Keyframe>(24)
    private val maxKeyframes = 22

    fun clear() {
        keyframes.clear()
    }

    fun keyframeCount(): Int = keyframes.size

    /**
     * Converts an ARCore 16-bit depth image + optional YUV camera frame into a clean,
     * edge-refined metric [RefinedDepthFrame], and also records a keyframe into the MVS pool.
     */
    fun processArCoreDepthFrame(
        depthImage: Image,
        cameraImage: Image?,
        cameraPose: Pose,
        intrinsics: CameraIntrinsics,
        targetMaxWidth: Int = 160
    ): RefinedDepthFrame? {
        val srcW = depthImage.width
        val srcH = depthImage.height
        val depthPlane = depthImage.planes.firstOrNull() ?: return null
        val depthBuf = depthPlane.buffer.order(ByteOrder.LITTLE_ENDIAN)
        val depthRowStride = depthPlane.rowStride
        val depthPixelStride = depthPlane.pixelStride

        val step = max(1, (srcW + targetMaxWidth - 1) / targetMaxWidth)
        val w = (srcW + step - 1) / step
        val h = (srcH + step - 1) / step
        if (w < 8 || h < 8) return null

        val imageDims = intrinsics.imageDimensions
        val scaleX = w.toFloat() / imageDims[0].coerceAtLeast(1).toFloat()
        val scaleY = h.toFloat() / imageDims[1].coerceAtLeast(1).toFloat()
        val fx = intrinsics.focalLength[0] * scaleX
        val fy = intrinsics.focalLength[1] * scaleY
        val cx = intrinsics.principalPoint[0] * scaleX
        val cy = intrinsics.principalPoint[1] * scaleY

        val rawDepth = FloatArray(w * h)
        val conf = FloatArray(w * h)
        val rgb = IntArray(w * h)
        val luma = ByteArray(w * h)

        val camW = cameraImage?.width ?: 0
        val camH = cameraImage?.height ?: 0
        val yPlane = cameraImage?.planes?.getOrNull(0)
        val uPlane = cameraImage?.planes?.getOrNull(1)
        val vPlane = cameraImage?.planes?.getOrNull(2)

        var lumaSum = 0L
        var lumaCount = 0
        var validPixels = 0

        for (y in 0 until h) {
            val sv = (y * step).coerceAtMost(srcH - 1)
            val rowOff = sv * depthRowStride
            for (x in 0 until w) {
                val su = (x * step).coerceAtMost(srcW - 1)
                val idx = y * w + x
                val byteIdx = rowOff + su * depthPixelStride
                if (byteIdx + 1 < depthBuf.limit()) {
                    val raw = depthBuf.getShort(byteIdx).toInt() and 0xFFFF
                    val depthMm = raw and 0x1FFF
                    val rawConf = (raw ushr 13) and 0x07
                    if (depthMm in 220..5200 && (rawConf == 0 || rawConf >= 3)) {
                        rawDepth[idx] = depthMm * 0.001f
                        conf[idx] = if (rawConf == 0) 0.85f else (rawConf / 7f).coerceIn(0.4f, 1.0f)
                        validPixels++
                    }
                }

                var r = 132
                var g = 148
                var b = 166
                var lumaByte = 140
                if (cameraImage != null && yPlane != null && uPlane != null && vPlane != null && camW > 0 && camH > 0) {
                    val cu = ((su.toFloat() / srcW) * (camW - 1)).toInt().coerceIn(0, camW - 1)
                    val cv = ((sv.toFloat() / srcH) * (camH - 1)).toInt().coerceIn(0, camH - 1)
                    val yIdx = cv * yPlane.rowStride + cu * yPlane.pixelStride
                    val uvRow = cv / 2
                    val uvCol = cu / 2
                    val uIdx = uvRow * uPlane.rowStride + uvCol * uPlane.pixelStride
                    val vIdx = uvRow * vPlane.rowStride + uvCol * vPlane.pixelStride
                    if (yIdx < yPlane.buffer.limit() && uIdx < uPlane.buffer.limit() && vIdx < vPlane.buffer.limit()) {
                        val yv = yPlane.buffer.get(yIdx).toInt() and 0xFF
                        val uv = (uPlane.buffer.get(uIdx).toInt() and 0xFF) - 128
                        val vv = (vPlane.buffer.get(vIdx).toInt() and 0xFF) - 128
                        lumaByte = yv
                        lumaSum += yv
                        lumaCount++
                        r = (yv + 1.402f * vv).toInt().coerceIn(0, 255)
                        g = (yv - 0.344136f * uv - 0.714136f * vv).toInt().coerceIn(0, 255)
                        b = (yv + 1.772f * uv).toInt().coerceIn(0, 255)
                    }
                }
                rgb[idx] = (r shl 16) or (g shl 8) or b
                luma[idx] = lumaByte.toByte()
            }
        }

        val camToWorld = FloatArray(16)
        cameraPose.toMatrix(camToWorld, 0)
        val worldToCam = FloatArray(16)
        Matrix.invertM(worldToCam, 0, camToWorld, 0)

        // Also seed the MVS keyframe ring buffer so monocular fallback is always warm
        if (cameraImage != null) {
            recordKeyframeFromCameraImage(cameraImage, cameraPose, intrinsics)
        }

        if (validPixels < (w * h) / 14) {
            return null
        }

        val refined = applyEdgeGuidedBilateralRefinement(
            rawDepth = rawDepth,
            confidence = conf,
            luma = luma,
            width = w,
            height = h
        )

        return RefinedDepthFrame(
            width = w,
            height = h,
            depthMeters = refined,
            confidence = conf,
            rgbPacked = rgb,
            camToWorld = camToWorld,
            worldToCam = worldToCam,
            fx = fx,
            fy = fy,
            cx = cx,
            cy = cy,
            source = DepthSourceMode.ARCORE_DEPTH,
            meanLuma = if (lumaCount > 0) lumaSum.toFloat() / lumaCount else 128f
        )
    }

    /**
     * Mobile3DRecon Monocular Multi-View SGM Fallback (Sec. 4.1–4.3):
     * Estimates a dense, edge-refined metric depth map purely from tracked monocular RGB keyframes
     * when ARCore 16-bit depth is unavailable or warming up.
     */
    fun estimateMonocularMvsDepth(
        cameraImage: Image,
        cameraPose: Pose,
        intrinsics: CameraIntrinsics
    ): RefinedDepthFrame? {
        val current = extractDownscaledKeyframe(cameraImage, cameraPose, intrinsics) ?: return null
        val refs = selectTopTwoReferenceKeyframes(current)
        maybeAddKeyframe(current)

        if (refs.isEmpty()) return null

        val w = current.width
        val h = current.height
        val L = depthLevels
        val invDMin = 1f / maxDepthMeters
        val invDMax = 1f / minDepthMeters
        val invDStep = (invDMax - invDMin) / (L - 1).coerceAtLeast(1)

        val refRelMats = refs.map { (ref, _) ->
            val rel = FloatArray(16)
            Matrix.multiplyMM(rel, 0, ref.worldToCam, 0, current.camToWorld, 0)
            rel
        }
        val scoreSum = refs.sumOf { it.second.toDouble() }.toFloat().coerceAtLeast(1e-4f)
        val refWeights = FloatArray(refs.size) { refs[it].second / scoreSum }

        // Step 1: Multi-View Plane-Sweep Cost Volume C(x, d) using Census Hamming distance (Eqs. 5–7)
        val costVol = FloatArray(w * h * L)
        val maxSingleCost = 10f

        for (y in 2 until h - 2) {
            val cyTerm = -(y - current.cy) / current.fy
            for (x in 2 until w - 2) {
                val cxTerm = (x - current.cx) / current.fx
                val pIdx = y * w + x
                val cCur = current.census[pIdx].toInt() and 0xFF
                val lCur = current.luma[pIdx].toInt() and 0xFF
                val baseCostIdx = pIdx * L

                for (dIdx in 0 until L) {
                    val depth = 1f / (invDMin + dIdx * invDStep)
                    val px = cxTerm * depth
                    val py = cyTerm * depth
                    val pz = -depth

                    var weightedCost = 0f
                    var validWeight = 0f

                    for (rIdx in refs.indices) {
                        val ref = refs[rIdx].first
                        val m = refRelMats[rIdx]
                        val rx = m[0] * px + m[4] * py + m[8] * pz + m[12]
                        val ry = m[1] * px + m[5] * py + m[9] * pz + m[13]
                        val rz = m[2] * px + m[6] * py + m[10] * pz + m[14]
                        if (rz < -0.15f) {
                            val invZ = -1f / rz
                            val ru = (rx * invZ * ref.fx + ref.cx + 0.5f).toInt()
                            val rv = (-ry * invZ * ref.fy + ref.cy + 0.5f).toInt()
                            if (ru in 1 until ref.width - 1 && rv in 1 until ref.height - 1) {
                                val rPix = rv * ref.width + ru
                                val cRef = ref.census[rPix].toInt() and 0xFF
                                val hamming = Integer.bitCount(cCur xor cRef).toFloat()
                                val lRef = ref.luma[rPix].toInt() and 0xFF
                                val sad = abs(lCur - lRef) * (2f / 255f)
                                weightedCost += refWeights[rIdx] * (hamming + sad)
                                validWeight += refWeights[rIdx]
                            }
                        }
                    }

                    costVol[baseCostIdx + dIdx] = if (validWeight > 0.05f) {
                        weightedCost / validWeight
                    } else {
                        maxSingleCost
                    }
                }
            }
        }

        // Step 2: 8-Direction Semi-Global Matching with gradient-adaptive P2 (Eqs. 8–10)
        val aggCost = FloatArray(w * h * L)
        val pathMinCost = FloatArray(w * h)
        val pathBestAtWinner = FloatArray(w * h)

        val dirs = arrayOf(
            intArrayOf(1, 0), intArrayOf(-1, 0),
            intArrayOf(0, 1), intArrayOf(0, -1),
            intArrayOf(1, 1), intArrayOf(-1, -1),
            intArrayOf(1, -1), intArrayOf(-1, 1)
        )
        val p1 = 2.2f
        val p2Base = 9.5f
        val p2Slope = 0.08f
        val prevL = FloatArray(L)
        val curL = FloatArray(L)

        // First run 4 cardinal + 4 diagonal SGM passes and accumulate into aggCost
        val pathBuffer = FloatArray(w * h * L)
        for (dir in dirs) {
            val dx = dir[0]
            val dy = dir[1]
            val xRange = if (dx >= 0) (2 until w - 2) else (w - 3 downTo 2)
            val yRange = if (dy >= 0) (2 until h - 2) else (h - 3 downTo 2)

            for (y in yRange) {
                for (x in xRange) {
                    val pIdx = y * w + x
                    val prevX = x - dx
                    val prevY = y - dy
                    val base = pIdx * L

                    if (prevX !in 2 until w - 2 || prevY !in 2 until h - 2) {
                        for (d in 0 until L) {
                            val c = costVol[base + d]
                            pathBuffer[base + d] = c
                            aggCost[base + d] += c
                        }
                        continue
                    }

                    val prevIdx = prevY * w + prevX
                    val prevBase = prevIdx * L
                    val lumaCur = current.luma[pIdx].toInt() and 0xFF
                    val lumaPrev = current.luma[prevIdx].toInt() and 0xFF
                    val grad = abs(lumaCur - lumaPrev)
                    val p2 = max(p1 + 0.5f, p2Base - p2Slope * grad)

                    var minPrev = Float.POSITIVE_INFINITY
                    for (d in 0 until L) {
                        val v = pathBuffer[prevBase + d]
                        prevL[d] = v
                        if (v < minPrev) minPrev = v
                    }

                    for (d in 0 until L) {
                        var best = prevL[d]
                        if (d > 0) best = min(best, prevL[d - 1] + p1)
                        if (d + 1 < L) best = min(best, prevL[d + 1] + p1)
                        best = min(best, minPrev + p2)
                        val v = costVol[base + d] + best - minPrev
                        curL[d] = v
                        pathBuffer[base + d] = v
                        aggCost[base + d] += v
                    }
                }
            }
        }

        // Step 3: Winner-takes-all + sub-level parabola refinement (Eq. 11) + Drory uncertainty (Eq. 12–14)
        val rawDepth = FloatArray(w * h)
        val uncertainty = FloatArray(w * h)
        val winnerIdxArr = IntArray(w * h) { -1 }

        for (y in 2 until h - 2) {
            for (x in 2 until w - 2) {
                val pIdx = y * w + x
                val base = pIdx * L
                var bestD = 0
                var bestC = aggCost[base]
                var secondBestC = Float.POSITIVE_INFINITY
                for (d in 1 until L) {
                    val c = aggCost[base + d]
                    if (c < bestC) {
                        secondBestC = bestC
                        bestC = c
                        bestD = d
                    } else if (c < secondBestC) {
                        secondBestC = c
                    }
                }

                // Sub-level quadratic parabola interpolation (Eq. 11)
                var refinedD = bestD.toFloat()
                if (bestD in 1 until L - 1) {
                    val cMinus = aggCost[base + bestD - 1]
                    val cZero = aggCost[base + bestD]
                    val cPlus = aggCost[base + bestD + 1]
                    val denom = 2f * (cMinus + cPlus - 2f * cZero)
                    if (abs(denom) > 1e-4f) {
                        refinedD = (bestD + ((cMinus - cPlus) / denom).coerceIn(-0.5f, 0.5f))
                    }
                }

                val invD = invDMin + refinedD * invDStep
                rawDepth[pIdx] = (1f / invD).coerceIn(minDepthMeters, maxDepthMeters)
                winnerIdxArr[pIdx] = bestD

                // Uncertainty proxy from SGM peak sharpness & aggregate minimum (Drory-inspired)
                val margin = (secondBestC - bestC).coerceAtLeast(0f)
                uncertainty[pIdx] = (bestC / (margin + 1.5f)).coerceAtLeast(0f)
            }
        }

        // Step 4: Neighborhood discontinuity weighting omega(x) and confidence filter M(x) >= 0.15 (Eqs. 13–14)
        val confidence = FloatArray(w * h)
        var maxWeightedU = 1e-4f
        val weightedU = FloatArray(w * h)

        for (y in 3 until h - 3) {
            for (x in 3 until w - 3) {
                val pIdx = y * w + x
                val d0 = rawDepth[pIdx]
                if (d0 <= 0f) continue
                var diffSum = 0f
                var count = 0
                for (ny in -2..2) {
                    val row = (y + ny) * w
                    for (nx in -2..2) {
                        val dn = rawDepth[row + x + nx]
                        if (dn > 0f) {
                            diffSum += abs(d0 - dn)
                            count++
                        }
                    }
                }
                val omega = if (count > 0) (1f + (diffSum / count) * 2.5f) else 2.5f
                val wu = uncertainty[pIdx] * omega
                weightedU[pIdx] = wu
                if (wu > maxWeightedU) maxWeightedU = wu
            }
        }

        var validCount = 0
        for (i in 0 until w * h) {
            if (rawDepth[i] <= 0f) continue
            val m = (1f - (weightedU[i] / maxWeightedU)).coerceIn(0f, 1f)
            if (m < 0.15f) {
                rawDepth[i] = 0f
                confidence[i] = 0f
            } else {
                confidence[i] = m
                validCount++
            }
        }

        if (validCount < (w * h) / 20) return null

        val refined = applyEdgeGuidedBilateralRefinement(
            rawDepth = rawDepth,
            confidence = confidence,
            luma = current.luma,
            width = w,
            height = h
        )

        var lumaSum = 0L
        for (b in current.luma) lumaSum += (b.toInt() and 0xFF)
        val meanLuma = lumaSum.toFloat() / current.luma.size.coerceAtLeast(1)

        return RefinedDepthFrame(
            width = w,
            height = h,
            depthMeters = refined,
            confidence = confidence,
            rgbPacked = current.rgbPacked,
            camToWorld = current.camToWorld,
            worldToCam = current.worldToCam,
            fx = current.fx,
            fy = current.fy,
            cx = current.cx,
            cy = current.cy,
            source = DepthSourceMode.MONOCULAR_SGM,
            meanLuma = meanLuma
        )
    }

    /**
     * RGB Edge-Guided Joint Bilateral Filter inspired by Mobile3DRecon Eq. 17:
     * preserves sharp depth boundaries where image intensity gradient |∇I| is large,
     * while smoothing noisy depth over flat desks, walls, and floors.
     */
    fun applyEdgeGuidedBilateralRefinement(
        rawDepth: FloatArray,
        confidence: FloatArray,
        luma: ByteArray,
        width: Int,
        height: Int
    ): FloatArray {
        val out = FloatArray(width * height)
        val sigmaSpatial = 1.6f
        val invTwoSigmaS2 = 1f / (2f * sigmaSpatial * sigmaSpatial)
        val alphaEdge = 0.045f // Eq. 17 edge sensitivity parameter
        val sigmaDepth = 0.10f
        val invTwoSigmaD2 = 1f / (2f * sigmaDepth * sigmaDepth)

        for (y in 0 until height) {
            val rowOff = y * width
            for (x in 0 until width) {
                val idx = rowOff + x
                val dCenter = rawDepth[idx]
                if (dCenter <= 0f) continue
                val lCenter = luma[idx].toInt() and 0xFF

                var sumW = 0f
                var sumD = 0f
                val y0 = max(0, y - 2)
                val y1 = min(height - 1, y + 2)
                val x0 = max(0, x - 2)
                val x1 = min(width - 1, x + 2)

                for (ny in y0..y1) {
                    val dy = ny - y
                    val nRow = ny * width
                    for (nx in x0..x1) {
                        val nIdx = nRow + nx
                        val dn = rawDepth[nIdx]
                        if (dn <= 0f) continue
                        val dd = abs(dn - dCenter)
                        if (dd > 0.18f) continue // Hard depth jump guard prevents flying bridge artifacts
                        val dx = nx - x
                        val spatial = (dx * dx + dy * dy) * invTwoSigmaS2
                        val gradI = abs((luma[nIdx].toInt() and 0xFF) - lCenter)
                        val w = exp(-spatial - alphaEdge * gradI - dd * dd * invTwoSigmaD2) *
                            confidence[nIdx].coerceAtLeast(0.2f)
                        sumW += w
                        sumD += w * dn
                    }
                }
                out[idx] = if (sumW > 1e-5f) sumD / sumW else dCenter
            }
        }
        return out
    }

    private fun recordKeyframeFromCameraImage(
        cameraImage: Image,
        cameraPose: Pose,
        intrinsics: CameraIntrinsics
    ) {
        val kf = extractDownscaledKeyframe(cameraImage, cameraPose, intrinsics) ?: return
        maybeAddKeyframe(kf)
    }

    private fun maybeAddKeyframe(candidate: Keyframe) {
        val last = keyframes.lastOrNull()
        if (last != null) {
            val dist = candidate.camCenter.distanceTo(last.camCenter)
            val cosAngle = candidate.viewDir.dot(last.viewDir).coerceIn(-1f, 1f)
            val angleDeg = (acos(cosAngle) * (180.0 / PI)).toFloat()
            if (dist < 0.08f && angleDeg < 7.5f) return
        }
        if (keyframes.size >= maxKeyframes) {
            keyframes.removeFirst()
        }
        keyframes.addLast(candidate)
    }

    /**
     * Mobile3DRecon Section 4.1 (Eqs. 1–4):
     * S(t, t') = exp(-(b - 0.6)^2 / 0.2^2) * max(10° / alpha, 1)
     */
    private fun selectTopTwoReferenceKeyframes(current: Keyframe): List<Pair<Keyframe, Float>> {
        if (keyframes.isEmpty()) return emptyList()
        val scored = ArrayList<Pair<Keyframe, Float>>(keyframes.size)
        for (kf in keyframes) {
            val baseline = current.camCenter.distanceTo(kf.camCenter)
            if (baseline < 0.06f || baseline > 1.85f) continue
            val cosAlpha = current.viewDir.dot(kf.viewDir).coerceIn(-1f, 1f)
            val alphaDeg = (acos(cosAlpha) * (180.0 / PI)).toFloat().coerceAtLeast(0.5f)
            if (alphaDeg > 42f) continue

            val baselineScore = exp(-((baseline - 0.6f) * (baseline - 0.6f)) / (0.2f * 0.2f))
            val overlapScore = min(4.0f, max(10f / alphaDeg, 1.0f))
            val score = baselineScore * overlapScore
            scored.add(kf to score)
        }
        scored.sortByDescending { it.second }
        return scored.take(2)
    }

    private fun extractDownscaledKeyframe(
        cameraImage: Image,
        cameraPose: Pose,
        intrinsics: CameraIntrinsics
    ): Keyframe? {
        val srcW = cameraImage.width
        val srcH = cameraImage.height
        val yPlane = cameraImage.planes.getOrNull(0) ?: return null
        val uPlane = cameraImage.planes.getOrNull(1)
        val vPlane = cameraImage.planes.getOrNull(2)
        if (srcW < 16 || srcH < 16) return null

        val w = mvsWidth
        val h = mvsHeight
        val luma = ByteArray(w * h)
        val rgb = IntArray(w * h)

        for (y in 0 until h) {
            val sv = ((y.toFloat() / h) * (srcH - 1)).toInt().coerceIn(0, srcH - 1)
            val yRow = sv * yPlane.rowStride
            val uvRow = sv / 2
            for (x in 0 until w) {
                val su = ((x.toFloat() / w) * (srcW - 1)).toInt().coerceIn(0, srcW - 1)
                val yIdx = yRow + su * yPlane.pixelStride
                val yv = if (yIdx < yPlane.buffer.limit()) yPlane.buffer.get(yIdx).toInt() and 0xFF else 128
                val idx = y * w + x
                luma[idx] = yv.toByte()

                var r = yv
                var g = yv
                var b = yv
                if (uPlane != null && vPlane != null) {
                    val uvCol = su / 2
                    val uIdx = uvRow * uPlane.rowStride + uvCol * uPlane.pixelStride
                    val vIdx = uvRow * vPlane.rowStride + uvCol * vPlane.pixelStride
                    if (uIdx < uPlane.buffer.limit() && vIdx < vPlane.buffer.limit()) {
                        val uv = (uPlane.buffer.get(uIdx).toInt() and 0xFF) - 128
                        val vv = (vPlane.buffer.get(vIdx).toInt() and 0xFF) - 128
                        r = (yv + 1.402f * vv).toInt().coerceIn(0, 255)
                        g = (yv - 0.344136f * uv - 0.714136f * vv).toInt().coerceIn(0, 255)
                        b = (yv + 1.772f * uv).toInt().coerceIn(0, 255)
                    }
                }
                rgb[idx] = (r shl 16) or (g shl 8) or b
            }
        }

        // Precompute 3x3 Census Transform bitmask for illumination-invariant matching
        val census = ByteArray(w * h)
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val center = luma[row + x].toInt() and 0xFF
                var bits = 0
                var bit = 0
                for (dy in -1..1) {
                    val nRow = (y + dy) * w
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val neighbor = luma[nRow + x + dx].toInt() and 0xFF
                        if (neighbor > center) bits = bits or (1 shl bit)
                        bit++
                    }
                }
                census[row + x] = bits.toByte()
            }
        }

        val camToWorld = FloatArray(16)
        cameraPose.toMatrix(camToWorld, 0)
        val worldToCam = FloatArray(16)
        Matrix.invertM(worldToCam, 0, camToWorld, 0)

        val imageDims = intrinsics.imageDimensions
        val sx = w.toFloat() / imageDims[0].coerceAtLeast(1).toFloat()
        val sy = h.toFloat() / imageDims[1].coerceAtLeast(1).toFloat()

        return Keyframe(
            width = w,
            height = h,
            luma = luma,
            census = census,
            rgbPacked = rgb,
            camToWorld = camToWorld,
            worldToCam = worldToCam,
            camCenter = Vec3(cameraPose.tx(), cameraPose.ty(), cameraPose.tz()),
            viewDir = Vec3(-cameraPose.zAxis[0], -cameraPose.zAxis[1], -cameraPose.zAxis[2]).normalized(),
            fx = intrinsics.focalLength[0] * sx,
            fy = intrinsics.focalLength[1] * sy,
            cx = intrinsics.principalPoint[0] * sx,
            cy = intrinsics.principalPoint[1] * sy
        )
    }
}
