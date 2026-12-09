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

/**
 * Pure-JVM, thread-safe snapshot copied synchronously on the ARCore frame callback before
 * closing ARCore's native [Image] and advancing the [com.google.ar.core.Frame].
 *
 * Prevents native `Image` / `CameraIntrinsics` invalidation exceptions when processing on
 * background threads!
 */
class CapturedArFramePacket(
    val timestampNs: Long,
    val camToWorld: FloatArray,
    val worldToCam: FloatArray,
    val tx: Float,
    val ty: Float,
    val tz: Float,
    val qx: Float,
    val qy: Float,
    val qz: Float,
    val qw: Float,
    // Plain value copies of ARCore CPU camera intrinsics
    val imgWidth: Int,
    val imgHeight: Int,
    val fx: Float,
    val fy: Float,
    val cx: Float,
    val cy: Float,
    // Downscaled depth map (optional — null if device lacks ARCore Depth or depth not yet ready)
    val depthWidth: Int,
    val depthHeight: Int,
    val depthMeters: FloatArray?,
    val depthConfidence: FloatArray?,
    val validDepthPixels: Int,
    // Downscaled RGB + Luma aligned to depth (or MVS 128x96 resolution)
    val colorWidth: Int,
    val colorHeight: Int,
    val rgbPacked: IntArray?,
    val luma: ByteArray?,
    val meanLuma: Float,
    val photo: CameraColorImage? = null
)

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
 * 1. Synchronous zero-leak packet extraction from ARCore Depth16 + Camera YUV + Intrinsics
 *    so background processing NEVER touches closed/expired ARCore native handles.
 * 2. Full 16-bit ARCore Depth (`acquireDepthImage16Bits` & `acquireRawDepthImage16Bits`)
 *    supporting both full unsigned mm AND 13-bit+3-bit Android DEPTH16 layouts.
 * 3. Keyframe pool & Top-2 Reference Selection (Eqs. 1–4) + Multi-View Semi-Global Matching
 *    (Census + 8-path SGM + Drory confidence filtering) for phones without ARCore Depth API.
 * 4. RGB Edge-Guided Joint Bilateral Depth Refinement (Eq. 17).
 */
class MonocularMvsDepthEstimator(
    private val mvsWidth: Int = 128,
    private val mvsHeight: Int = 96,
    private val depthLevels: Int = 24,
    private val minDepthMeters: Float = 0.25f,
    private val maxDepthMeters: Float = 5.20f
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

    companion object {
        /**
         * Copies ARCore depth + camera YUV + pose + intrinsics into a pure-JVM [CapturedArFramePacket]
         * synchronously on the ARCore callback thread (~1–2 ms). Callers MUST close [depthImage]
         * and [cameraImage] immediately after this returns!
         */
        fun capturePacketOnArThread(
            depthImage: Image?,
            cameraImage: Image?,
            cameraPose: Pose,
            intrinsics: CameraIntrinsics,
            timestampNs: Long,
            targetDepthMaxWidth: Int = 144,
            mvsColorWidth: Int = 128,
            mvsColorHeight: Int = 96,
            capturePhoto: Boolean = false
        ): CapturedArFramePacket? {
            if (depthImage == null && cameraImage == null) return null

            val imageDims = intrinsics.imageDimensions
            val imgW = imageDims[0].coerceAtLeast(1)
            val imgH = imageDims[1].coerceAtLeast(1)
            val focal = intrinsics.focalLength
            val pp = intrinsics.principalPoint

            val camToWorld = FloatArray(16)
            cameraPose.toMatrix(camToWorld, 0)
            val worldToCam = FloatArray(16)
            Matrix.invertM(worldToCam, 0, camToWorld, 0)

            var depthW = 0
            var depthH = 0
            var depthArr: FloatArray? = null
            var confArr: FloatArray? = null
            var validDepthPixels = 0

            if (depthImage != null) {
                val srcW = depthImage.width
                val srcH = depthImage.height
                val depthPlane = depthImage.planes.firstOrNull()
                if (depthPlane != null && srcW >= 8 && srcH >= 8) {
                    val depthBuf = depthPlane.buffer.order(ByteOrder.LITTLE_ENDIAN)
                    val rowStride = depthPlane.rowStride
                    val pixStride = depthPlane.pixelStride
                    val step = max(1, (srcW + targetDepthMaxWidth - 1) / targetDepthMaxWidth)
                    val w = (srcW + step - 1) / step
                    val h = (srcH + step - 1) / step
                    val rawDepth = FloatArray(w * h)
                    val conf = FloatArray(w * h)

                    for (y in 0 until h) {
                        val sv = (y * step).coerceAtMost(srcH - 1)
                        val rowOff = sv * rowStride
                        for (x in 0 until w) {
                            val su = (x * step).coerceAtMost(srcW - 1)
                            val byteIdx = rowOff + su * pixStride
                            if (byteIdx + 1 < depthBuf.limit()) {
                                val raw = depthBuf.getShort(byteIdx).toInt() and 0xFFFF
                                if (raw != 0) {
                                    // ARCore acquireDepthImage16Bits stores full 16-bit unsigned mm;
                                    // Android DEPTH16 stores 13-bit mm + 3-bit confidence.
                                    // Support BOTH cleanly!
                                    val depthMm: Int
                                    val cVal: Float
                                    if (raw in 180..6500) {
                                        depthMm = raw
                                        cVal = 0.88f
                                    } else {
                                        val masked = raw and 0x1FFF
                                        val rawConf = (raw ushr 13) and 0x07
                                        if (masked in 180..6500 && rawConf != 1) {
                                            depthMm = masked
                                            cVal = if (rawConf == 0) 0.90f else (rawConf / 7f).coerceIn(0.45f, 1.0f)
                                        } else {
                                            depthMm = 0
                                            cVal = 0f
                                        }
                                    }
                                    if (depthMm > 0) {
                                        val idx = y * w + x
                                        rawDepth[idx] = depthMm * 0.001f
                                        conf[idx] = cVal
                                        validDepthPixels++
                                    }
                                }
                            }
                        }
                    }

                    if (validDepthPixels >= 32) {
                        depthW = w
                        depthH = h
                        depthArr = rawDepth
                        confArr = conf
                    }
                }
            }

            // Copy downscaled color + luma from cameraImage (aligned to depth size if present, else MVS size)
            val colorW = if (depthW > 0) depthW else mvsColorWidth
            val colorH = if (depthH > 0) depthH else mvsColorHeight
            val color = cameraImage?.let { readCameraColor(it, colorW, colorH, captureLuma = true) }
            val photo = if (capturePhoto && cameraImage != null && color != null &&
                color.meanLuma >= 28f
            ) {
                val scale = min(1f, 640f / max(cameraImage.width, cameraImage.height))
                readCameraColor(
                    cameraImage,
                    (cameraImage.width * scale).toInt().coerceAtLeast(1),
                    (cameraImage.height * scale).toInt().coerceAtLeast(1),
                    captureLuma = false
                )?.image
            } else null

            if (depthArr == null && color == null) return null

            return CapturedArFramePacket(
                timestampNs = timestampNs,
                camToWorld = camToWorld,
                worldToCam = worldToCam,
                tx = cameraPose.tx(),
                ty = cameraPose.ty(),
                tz = cameraPose.tz(),
                qx = cameraPose.qx(),
                qy = cameraPose.qy(),
                qz = cameraPose.qz(),
                qw = cameraPose.qw(),
                imgWidth = imgW,
                imgHeight = imgH,
                fx = focal[0],
                fy = focal[1],
                cx = pp[0],
                cy = pp[1],
                depthWidth = depthW,
                depthHeight = depthH,
                depthMeters = depthArr,
                depthConfidence = confArr,
                validDepthPixels = validDepthPixels,
                colorWidth = colorW,
                colorHeight = colorH,
                rgbPacked = color?.image?.pixels,
                luma = color?.luma,
                meanLuma = color?.meanLuma ?: 128f,
                photo = photo
            )
        }

        private data class CameraSamples(
            val image: CameraColorImage,
            val luma: ByteArray?,
            val meanLuma: Float
        )

        private fun readCameraColor(
            image: Image,
            width: Int,
            height: Int,
            captureLuma: Boolean
        ): CameraSamples? {
            if (image.width < 16 || image.height < 16) return null
            val planes = image.planes
            val yPlane = planes.getOrNull(0) ?: return null
            val uPlane = planes.getOrNull(1)
            val vPlane = planes.getOrNull(2)
            val yBuffer = yPlane.buffer
            val uBuffer = uPlane?.buffer
            val vBuffer = vPlane?.buffer
            val uRowStride = uPlane?.rowStride ?: 0
            val vRowStride = vPlane?.rowStride ?: 0
            val uPixelStride = uPlane?.pixelStride ?: 0
            val vPixelStride = vPlane?.pixelStride ?: 0
            val pixels = IntArray(width * height)
            val luma = if (captureLuma) ByteArray(width * height) else null
            var lumaSum = 0L

            for (y in 0 until height) {
                val sourceY = y * image.height / height
                val yRow = sourceY * yPlane.rowStride
                val uRow = sourceY / 2 * uRowStride
                val vRow = sourceY / 2 * vRowStride
                for (x in 0 until width) {
                    val sourceX = x * image.width / width
                    val yIndex = yRow + sourceX * yPlane.pixelStride
                    val uIndex = uRow + sourceX / 2 * uPixelStride
                    val vIndex = vRow + sourceX / 2 * vPixelStride
                    val yValue = if (yIndex < yBuffer.limit()) yBuffer.get(yIndex).toInt() and 255 else 128
                    val u = if (uBuffer != null && uIndex < uBuffer.limit()) (uBuffer.get(uIndex).toInt() and 255) - 128 else 0
                    val v = if (vBuffer != null && vIndex < vBuffer.limit()) (vBuffer.get(vIndex).toInt() and 255) - 128 else 0
                    val index = y * width + x
                    luma?.set(index, yValue.toByte())
                    lumaSum += yValue
                    val r = (yValue + 1.402f * v).toInt().coerceIn(0, 255)
                    val g = (yValue - 0.344136f * u - 0.714136f * v).toInt().coerceIn(0, 255)
                    val b = (yValue + 1.772f * u).toInt().coerceIn(0, 255)
                    pixels[index] = (r shl 16) or (g shl 8) or b
                }
            }
            return CameraSamples(CameraColorImage(width, height, pixels), luma, lumaSum.toFloat() / pixels.size)
        }
    }

    /**
     * Thread-safe background processor for a [CapturedArFramePacket].
     * Uses ARCore 16-bit depth + edge-guided refinement when available, or seamlessly runs
     * Mobile3DRecon Multi-View SGM monocular depth estimation on non-Depth devices!
     */
    fun processCapturedPacket(packet: CapturedArFramePacket): RefinedDepthFrame? {
        // 1. Primary path: ARCore 16-bit depth map (smooth or raw)
        if (packet.depthMeters != null && packet.depthConfidence != null &&
            packet.depthWidth >= 8 && packet.depthHeight >= 8 && packet.validDepthPixels >= 32
        ) {
            val w = packet.depthWidth
            val h = packet.depthHeight
            val scaleX = w.toFloat() / packet.imgWidth.coerceAtLeast(1).toFloat()
            val scaleY = h.toFloat() / packet.imgHeight.coerceAtLeast(1).toFloat()
            val fx = packet.fx * scaleX
            val fy = packet.fy * scaleY
            val cx = packet.cx * scaleX
            val cy = packet.cy * scaleY

            val rgb = packet.rgbPacked?.takeIf { it.size == w * h } ?: IntArray(w * h) {
                (142 shl 16) or (156 shl 8) or 172
            }
            val luma = packet.luma?.takeIf { it.size == w * h } ?: ByteArray(w * h) { 140.toByte() }

            // Also keep the MVS keyframe pool warm
            if (packet.rgbPacked != null && packet.luma != null) {
                maybeAddKeyframe(buildKeyframeFromPacket(packet))
            }

            // For dense depth maps run edge-guided bilateral refinement; for sparse raw depth keep crisp pixels
            val refinedDepth = if (packet.validDepthPixels >= (w * h) / 6) {
                applyEdgeGuidedBilateralRefinement(
                    rawDepth = packet.depthMeters,
                    confidence = packet.depthConfidence,
                    luma = luma,
                    width = w,
                    height = h
                )
            } else {
                packet.depthMeters
            }

            return RefinedDepthFrame(
                width = w,
                height = h,
                depthMeters = refinedDepth,
                confidence = packet.depthConfidence,
                rgbPacked = rgb,
                camToWorld = packet.camToWorld,
                worldToCam = packet.worldToCam,
                fx = fx,
                fy = fy,
                cx = cx,
                cy = cy,
                source = DepthSourceMode.ARCORE_DEPTH,
                meanLuma = packet.meanLuma
            )
        }

        // 2. Fallback path: Mobile3DRecon Monocular Multi-View SGM from tracked RGB keyframes
        if (packet.luma != null && packet.rgbPacked != null) {
            return estimateMonocularMvsFromPacket(packet)
        }

        return null
    }

    private fun buildKeyframeFromPacket(packet: CapturedArFramePacket): Keyframe {
        val srcW = packet.colorWidth
        val srcH = packet.colorHeight
        val srcLuma = packet.luma!!
        val srcRgb = packet.rgbPacked!!

        val w = mvsWidth
        val h = mvsHeight
        val luma: ByteArray
        val rgb: IntArray

        if (srcW == w && srcH == h) {
            luma = srcLuma
            rgb = srcRgb
        } else {
            luma = ByteArray(w * h)
            rgb = IntArray(w * h)
            for (y in 0 until h) {
                val sv = ((y.toFloat() / h) * (srcH - 1)).toInt().coerceIn(0, srcH - 1)
                val rowOff = sv * srcW
                for (x in 0 until w) {
                    val su = ((x.toFloat() / w) * (srcW - 1)).toInt().coerceIn(0, srcW - 1)
                    val sIdx = rowOff + su
                    val dIdx = y * w + x
                    luma[dIdx] = srcLuma[sIdx]
                    rgb[dIdx] = srcRgb[sIdx]
                }
            }
        }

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

        val sx = w.toFloat() / packet.imgWidth.coerceAtLeast(1).toFloat()
        val sy = h.toFloat() / packet.imgHeight.coerceAtLeast(1).toFloat()
        val c2w = packet.camToWorld
        // OpenGL camera looks down -Z column of camToWorld (columns 8, 9, 10)
        val viewDir = Vec3(-c2w[8], -c2w[9], -c2w[10]).normalized()

        return Keyframe(
            width = w,
            height = h,
            luma = luma,
            census = census,
            rgbPacked = rgb,
            camToWorld = c2w,
            worldToCam = packet.worldToCam,
            camCenter = Vec3(packet.tx, packet.ty, packet.tz),
            viewDir = viewDir,
            fx = packet.fx * sx,
            fy = packet.fy * sy,
            cx = packet.cx * sx,
            cy = packet.cy * sy
        )
    }

    private fun estimateMonocularMvsFromPacket(packet: CapturedArFramePacket): RefinedDepthFrame? {
        val current = buildKeyframeFromPacket(packet)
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

        // 8-Direction Semi-Global Matching with gradient-adaptive P2
        val aggCost = FloatArray(w * h * L)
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
                        pathBuffer[base + d] = v
                        aggCost[base + d] += v
                    }
                }
            }
        }

        val rawDepth = FloatArray(w * h)
        val uncertainty = FloatArray(w * h)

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

                val margin = (secondBestC - bestC).coerceAtLeast(0f)
                uncertainty[pIdx] = (bestC / (margin + 1.5f)).coerceAtLeast(0f)
            }
        }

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
            if (m < 0.14f) {
                rawDepth[i] = 0f
                confidence[i] = 0f
            } else {
                confidence[i] = m
                validCount++
            }
        }

        if (validCount < 64) return null

        val refined = applyEdgeGuidedBilateralRefinement(
            rawDepth = rawDepth,
            confidence = confidence,
            luma = current.luma,
            width = w,
            height = h
        )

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
            meanLuma = packet.meanLuma
        )
    }

    /**
     * RGB Edge-Guided Joint Bilateral Filter (Mobile3DRecon Eq. 17).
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
        val alphaEdge = 0.045f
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
                        if (dd > 0.18f) continue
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

    private fun maybeAddKeyframe(candidate: Keyframe) {
        val last = keyframes.lastOrNull()
        if (last != null) {
            val dist = candidate.camCenter.distanceTo(last.camCenter)
            val cosAngle = candidate.viewDir.dot(last.viewDir).coerceIn(-1f, 1f)
            val angleDeg = (acos(cosAngle) * (180.0 / PI)).toFloat()
            if (dist < 0.045f && angleDeg < 6.0f) return
        }
        if (keyframes.size >= maxKeyframes) {
            keyframes.removeFirst()
        }
        keyframes.addLast(candidate)
    }

    private fun selectTopTwoReferenceKeyframes(current: Keyframe): List<Pair<Keyframe, Float>> {
        if (keyframes.isEmpty()) return emptyList()
        val scored = ArrayList<Pair<Keyframe, Float>>(keyframes.size)
        for (kf in keyframes) {
            val baseline = current.camCenter.distanceTo(kf.camCenter)
            if (baseline < 0.035f || baseline > 2.2f) continue
            val cosAlpha = current.viewDir.dot(kf.viewDir).coerceIn(-1f, 1f)
            val alphaDeg = (acos(cosAlpha) * (180.0 / PI)).toFloat().coerceAtLeast(0.5f)
            if (alphaDeg > 48f) continue

            val baselineScore = exp(-((baseline - 0.5f) * (baseline - 0.5f)) / (0.28f * 0.28f))
            val overlapScore = min(4.0f, max(10f / alphaDeg, 1.0f))
            val score = baselineScore * overlapScore
            scored.add(kf to score)
        }
        scored.sortByDescending { it.second }
        return scored.take(2)
    }
}
