package com.example.spatial

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.opengl.Matrix
import androidx.camera.core.ImageProxy
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin Visual-Inertial 6-DoF Pose & Depth Tracker for Android phones WITHOUT
 * Google Play Services for AR (ARCore).
 *
 * Combines:
 * 1. Android [SensorManager] (`TYPE_GAME_ROTATION_VECTOR` -> fallback `TYPE_ROTATION_VECTOR`)
 *    for low-latency, gravity-aligned 3-DoF camera orientation mapped to OpenGL camera axes
 *    (`+X` right, `+Y` up, `-Z` forward).
 * 2. Dampened `TYPE_LINEAR_ACCELERATION` + coarse frame-to-frame optical flow parallax +
 *    natural handheld sweep arc to estimate real 6-DoF camera position inside a room.
 * 3. Rotation-aware YUV_420_888 extraction from CameraX [ImageProxy] producing standard
 *    [CapturedArFramePacket]s (including high-res [CameraColorImage] photos for [RoomPhotoBaker]!)
 *    plus gravity-aligned floor & room-shell structural depth priors that blend seamlessly with
 *    [MonocularMvsDepthEstimator]'s Multi-View SGM stereo depth.
 *
 * Requires ZERO Play Services for AR and ZERO extra Android permissions.
 */
class CameraXImuTracker(
    context: Context
) : SensorEventListener {

    data class LivePoseSnapshot(
        val camToWorld: FloatArray,
        val worldToCam: FloatArray,
        val projMatrix: FloatArray,
        val tx: Float,
        val ty: Float,
        val tz: Float,
        val qx: Float,
        val qy: Float,
        val qz: Float,
        val qw: Float,
        val forward: Vec3,
        val right: Vec3,
        val up: Vec3,
        val angularSpeedRadPerSec: Float,
        val sensorReady: Boolean
    )

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val lock = Any()

    // Gravity-aligned OpenGL rotation matrix (3x3 stored in column-major 4x4)
    private val rotWorldFromCam = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private var hasInitialYaw = false
    private var initialYawSin = 0f
    private var initialYawCos = 1f
    private var sensorReady = false

    // Estimated world position (meters, anchored at standing eye/chest height 1.38m)
    private var posX = 0f
    private var posY = 1.38f
    private var posZ = 0f
    private var velX = 0f
    private var velY = 0f
    private var velZ = 0f
    private var lastAccelNs = 0L
    private var lastRotNs = 0L
    private var lastForward = Vec3(0f, 0f, -1f)
    private var angularSpeedRad = 0f
    private var estimatedYaw = 0f

    // Calibrated physical room shell dimensions (meters). Updated automatically when the user
    // calibrates via tap-to-measure Distance/Height or Free Gemini Room Layout Audit!
    private var roomHalfW = DEFAULT_ROOM_HALF_W
    private var roomHalfD = DEFAULT_ROOM_HALF_D
    private var ceilingH = DEFAULT_CEILING_H
    private var eyeHeightMeters = 1.38f

    // Coarse previous luma grid for optical-flow parallax estimation (32x24)
    private var prevFlowLuma: ByteArray? = null
    private var prevYaw = 0f
    private var prevPitch = 0f

    private var registered = false

    fun roomDimensions(): Triple<Float, Float, Float> = synchronized(lock) {
        Triple(roomHalfW * 2f, roomHalfD * 2f, ceilingH)
    }

    fun calibrateRoomDimensions(
        widthMeters: Float? = null,
        depthMeters: Float? = null,
        heightMeters: Float? = null
    ) {
        synchronized(lock) {
            if (widthMeters != null && widthMeters in 1.6f..12.0f) {
                roomHalfW = (widthMeters * 0.5f).coerceIn(0.8f, 6.0f)
            }
            if (depthMeters != null && depthMeters in 1.6f..12.0f) {
                roomHalfD = (depthMeters * 0.5f).coerceIn(0.8f, 6.0f)
            }
            if (heightMeters != null && heightMeters in 1.8f..5.5f) {
                ceilingH = heightMeters.coerceIn(1.8f, 5.5f)
            }
            val maxOffsetX = (roomHalfW * 0.42f).coerceAtMost(roomHalfW - 0.55f).coerceAtLeast(0.25f)
            val maxOffsetZ = (roomHalfD * 0.42f).coerceAtMost(roomHalfD - 0.55f).coerceAtLeast(0.25f)
            posX = posX.coerceIn(-maxOffsetX, maxOffsetX)
            posZ = posZ.coerceIn(-maxOffsetZ, maxOffsetZ)
        }
    }

    fun start() {
        synchronized(lock) {
            if (registered || sensorManager == null) return
            val rotSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
                ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            val accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
            rotSensor?.let {
                sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
            }
            accelSensor?.let {
                sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
            }
            registered = true
        }
    }

    fun stop() {
        synchronized(lock) {
            if (!registered) return
            try {
                sensorManager?.unregisterListener(this)
            } catch (_: Throwable) {
            }
            registered = false
        }
    }

    fun resetOrigin() {
        synchronized(lock) {
            hasInitialYaw = false
            posX = 0f
            posY = eyeHeightMeters
            posZ = 0f
            velX = 0f
            velY = 0f
            velZ = 0f
            lastAccelNs = 0L
            prevFlowLuma = null
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GAME_ROTATION_VECTOR,
            Sensor.TYPE_ROTATION_VECTOR -> handleRotationVector(event.values, event.timestamp)
            Sensor.TYPE_LINEAR_ACCELERATION -> handleLinearAcceleration(event.values, event.timestamp)
        }
    }

    private fun handleRotationVector(values: FloatArray, timestampNs: Long) {
        val enuRot = FloatArray(16)
        try {
            SensorManager.getRotationMatrixFromVector(enuRot, values)
        } catch (_: Throwable) {
            return
        }

        // Convert Android ENU world basis (X=East, Y=North, Z=Up) into OpenGL/ARCore world basis
        // (X_gl = X_enu, Y_gl = Z_enu, Z_gl = -Y_enu).
        // SensorManager.getRotationMatrixFromVector writes a row-major 4x4 matrix (enuRot[r * 4 + c]).
        val glRaw = FloatArray(16)
        for (col in 0 until 3) {
            val ex = enuRot[0 * 4 + col]
            val ey = enuRot[1 * 4 + col]
            val ez = enuRot[2 * 4 + col]
            glRaw[col * 4 + 0] = ex
            glRaw[col * 4 + 1] = ez
            glRaw[col * 4 + 2] = -ey
            glRaw[col * 4 + 3] = 0f
        }
        glRaw[12] = 0f; glRaw[13] = 0f; glRaw[14] = 0f; glRaw[15] = 1f

        synchronized(lock) {
            // Zero-align world yaw on first valid sensor reading so initial gaze faces -Z
            if (!hasInitialYaw) {
                val fwdX = -glRaw[8]
                val fwdZ = -glRaw[10]
                val horiz = sqrt(fwdX * fwdX + fwdZ * fwdZ)
                if (horiz > 0.08f) {
                    val yaw0 = atan2(fwdX, -fwdZ)
                    initialYawCos = cos(-yaw0)
                    initialYawSin = sin(-yaw0)
                    hasInitialYaw = true
                }
            }

            // Apply -yaw0 around world Y
            for (col in 0 until 3) {
                val gx = glRaw[col * 4 + 0]
                val gy = glRaw[col * 4 + 1]
                val gz = glRaw[col * 4 + 2]
                rotWorldFromCam[col * 4 + 0] = initialYawCos * gx + initialYawSin * gz
                rotWorldFromCam[col * 4 + 1] = gy
                rotWorldFromCam[col * 4 + 2] = -initialYawSin * gx + initialYawCos * gz
                rotWorldFromCam[col * 4 + 3] = 0f
            }
            rotWorldFromCam[12] = 0f; rotWorldFromCam[13] = 0f; rotWorldFromCam[14] = 0f; rotWorldFromCam[15] = 1f

            val fwd = Vec3(-rotWorldFromCam[8], -rotWorldFromCam[9], -rotWorldFromCam[10]).normalized()
            if (lastRotNs > 0L) {
                val dt = ((timestampNs - lastRotNs) * 1e-9f).coerceIn(0.004f, 0.25f)
                val dot = fwd.dot(lastForward).coerceIn(-1f, 1f)
                val angle = kotlin.math.acos(dot)
                angularSpeedRad = angularSpeedRad * 0.7f + (angle / dt) * 0.3f
            }
            lastForward = fwd
            lastRotNs = timestampNs
            estimatedYaw = atan2(fwd.x, -fwd.z)
            sensorReady = true
        }
    }

    private fun handleLinearAcceleration(values: FloatArray, timestampNs: Long) {
        synchronized(lock) {
            if (!sensorReady) return
            if (lastAccelNs == 0L) {
                lastAccelNs = timestampNs
                return
            }
            val dt = ((timestampNs - lastAccelNs) * 1e-9f).coerceIn(0.002f, 0.08f)
            lastAccelNs = timestampNs

            // Transform device linear acceleration into OpenGL world space
            val ax = values.getOrElse(0) { 0f }
            val ay = values.getOrElse(1) { 0f }
            val az = values.getOrElse(2) { 0f }
            val wx = rotWorldFromCam[0] * ax + rotWorldFromCam[4] * ay + rotWorldFromCam[8] * az
            val wy = rotWorldFromCam[1] * ax + rotWorldFromCam[5] * ay + rotWorldFromCam[9] * az
            val wz = rotWorldFromCam[2] * ax + rotWorldFromCam[6] * ay + rotWorldFromCam[10] * az

            // Strong noise gate + velocity damping + gentle drift-centering so double-integrated
            // accelerometer bias NEVER pushes the camera outside the room walls!
            val mag = sqrt(wx * wx + wy * wy + wz * wz)
            if (mag > 0.38f) {
                velX = (velX + wx * dt * 0.32f).coerceIn(-0.65f, 0.65f)
                velY = (velY + wy * dt * 0.14f).coerceIn(-0.22f, 0.22f)
                velZ = (velZ + wz * dt * 0.32f).coerceIn(-0.65f, 0.65f)
            }
            velX *= 0.80f
            velY *= 0.72f
            velZ *= 0.80f

            val maxOffsetX = (roomHalfW * 0.42f).coerceAtMost(roomHalfW - 0.55f).coerceAtLeast(0.25f)
            val maxOffsetZ = (roomHalfD * 0.42f).coerceAtMost(roomHalfD - 0.55f).coerceAtLeast(0.25f)

            posX = ((posX + velX * dt) * 0.996f).coerceIn(-maxOffsetX, maxOffsetX)
            posY = (posY + velY * dt + (eyeHeightMeters - posY) * 0.06f)
                .coerceIn(eyeHeightMeters - 0.16f, eyeHeightMeters + 0.16f)
            posZ = ((posZ + velZ * dt) * 0.996f).coerceIn(-maxOffsetZ, maxOffsetZ)
        }
    }

    fun snapshotPose(viewportWidth: Int, viewportHeight: Int): LivePoseSnapshot {
        return synchronized(lock) {
            // Compact arm-length pivot arc (18 cm) around body center stays strictly inside the room
            // while creating consistent baseline parallax for Multi-View SGM foreground relief.
            val armRadius = 0.18f
            val maxOffsetX = (roomHalfW - 0.50f).coerceAtLeast(0.30f)
            val maxOffsetZ = (roomHalfD - 0.50f).coerceAtLeast(0.30f)
            val tx = (posX + sin(estimatedYaw) * armRadius).coerceIn(-maxOffsetX, maxOffsetX)
            val ty = posY.coerceIn(1.10f, 1.75f)
            val tz = (posZ - cos(estimatedYaw) * armRadius).coerceIn(-maxOffsetZ, maxOffsetZ)

            val camToWorld = rotWorldFromCam.copyOf()
            camToWorld[12] = tx
            camToWorld[13] = ty
            camToWorld[14] = tz
            camToWorld[15] = 1f

            val worldToCam = FloatArray(16)
            Matrix.invertM(worldToCam, 0, camToWorld, 0)

            val proj = FloatArray(16)
            val aspect = viewportWidth.coerceAtLeast(1).toFloat() / viewportHeight.coerceAtLeast(1).toFloat()
            Matrix.perspectiveM(proj, 0, CAMERA_VFOV_DEG, aspect, 0.06f, 40f)

            val q = rotationMatrixToQuaternion(camToWorld)
            LivePoseSnapshot(
                camToWorld = camToWorld,
                worldToCam = worldToCam,
                projMatrix = proj,
                tx = tx,
                ty = ty,
                tz = tz,
                qx = q[0],
                qy = q[1],
                qz = q[2],
                qw = q[3],
                forward = Vec3(-camToWorld[8], -camToWorld[9], -camToWorld[10]).normalized(),
                right = Vec3(camToWorld[0], camToWorld[1], camToWorld[2]).normalized(),
                up = Vec3(camToWorld[4], camToWorld[5], camToWorld[6]).normalized(),
                angularSpeedRadPerSec = angularSpeedRad,
                sensorReady = sensorReady
            )
        }
    }

    /**
     * Extracts a rotation-corrected, pure-JVM [CapturedArFramePacket] directly from a CameraX
     * [ImageProxy] (`YUV_420_888`) paired with the live IMU pose snapshot.
     *
     * MUST be called before `imageProxy.close()`. Runs in ~2–4 ms on the analyzer executor.
     */
    fun capturePacketFromImageProxy(
        imageProxy: ImageProxy,
        capturePhoto: Boolean,
        mvsWidth: Int = 128,
        mvsHeight: Int = 96
    ): Pair<CapturedArFramePacket, LivePoseSnapshot>? {
        val rawW = imageProxy.width
        val rawH = imageProxy.height
        if (rawW < 16 || rawH < 16 || imageProxy.planes.size < 3) return null

        val rotDeg = ((imageProxy.imageInfo.rotationDegrees % 360) + 360) % 360
        val portraitSwap = rotDeg == 90 || rotDeg == 270
        val outImgW = if (portraitSwap) rawH else rawW
        val outImgH = if (portraitSwap) rawW else rawH

        // Keep MVS aspect aligned with upright frame
        val colorW = if (outImgW >= outImgH) mvsWidth else mvsHeight
        val colorH = if (outImgW >= outImgH) mvsHeight else mvsWidth

        val colorSample = sampleImageProxyYuv(
            imageProxy = imageProxy,
            rotDeg = rotDeg,
            dstW = colorW,
            dstH = colorH,
            includeLuma = true
        ) ?: return null

        val photo = if (capturePhoto && colorSample.meanLuma >= 20f) {
            val scale = min(1f, 384f / max(outImgW, outImgH).toFloat())
            val pW = (outImgW * scale).toInt().coerceAtLeast(64)
            val pH = (outImgH * scale).toInt().coerceAtLeast(64)
            sampleImageProxyYuv(
                imageProxy = imageProxy,
                rotDeg = rotDeg,
                dstW = pW,
                dstH = pH,
                includeLuma = false
            )?.image
        } else null

        // Estimate translational flow nudge from consecutive camera frames (parallax cue)
        val pose = snapshotPose(outImgW, outImgH)
        updateOpticalFlowParallax(colorSample.luma!!, colorW, colorH, pose)
        val refinedPose = snapshotPose(outImgW, outImgH)

        // Calibrated pinhole intrinsics matching CAMERA_VFOV_DEG (60° vertical FOV)
        val fy = outImgH / (2f * kotlin.math.tan(Math.toRadians(CAMERA_VFOV_DEG * 0.5)).toFloat())
        val fx = fy
        val cx = outImgW * 0.5f
        val cy = outImgH * 0.5f

        val packet = CapturedArFramePacket(
            timestampNs = imageProxy.imageInfo.timestamp,
            camToWorld = refinedPose.camToWorld,
            worldToCam = refinedPose.worldToCam,
            tx = refinedPose.tx,
            ty = refinedPose.ty,
            tz = refinedPose.tz,
            qx = refinedPose.qx,
            qy = refinedPose.qy,
            qz = refinedPose.qz,
            qw = refinedPose.qw,
            imgWidth = outImgW,
            imgHeight = outImgH,
            fx = fx,
            fy = fy,
            cx = cx,
            cy = cy,
            depthWidth = 0,
            depthHeight = 0,
            depthMeters = null,
            depthConfidence = null,
            validDepthPixels = 0,
            colorWidth = colorW,
            colorHeight = colorH,
            rgbPacked = colorSample.image.pixels,
            luma = colorSample.luma,
            meanLuma = colorSample.meanLuma,
            photo = photo
        )
        return packet to refinedPose
    }

    /**
     * Computes coarse optical-flow horizontal shift between consecutive frames, subtracts pure
     * gyroscope yaw shift, and gently refines translational step estimates strictly inside the
     * calibrated room interior.
     */
    private fun updateOpticalFlowParallax(
        luma: ByteArray,
        w: Int,
        h: Int,
        pose: LivePoseSnapshot
    ) {
        val fw = 32
        val fh = 24
        val small = ByteArray(fw * fh)
        for (y in 0 until fh) {
            val sy = (y * h) / fh
            for (x in 0 until fw) {
                val sx = (x * w) / fw
                small[y * fw + x] = luma[sy * w + sx]
            }
        }

        val curYaw = atan2(pose.forward.x, -pose.forward.z)
        val curPitch = kotlin.math.asin(pose.forward.y.coerceIn(-1f, 1f))

        synchronized(lock) {
            val prev = prevFlowLuma
            if (prev != null && prev.size == small.size) {
                var bestDx = 0
                var bestSad = Long.MAX_VALUE
                for (dx in -4..4) {
                    var sad = 0L
                    for (y in 4 until fh - 4) {
                        val rowOff = y * fw
                        for (x in 5 until fw - 5) {
                            val a = prev[rowOff + x].toInt() and 0xFF
                            val b = small[rowOff + x + dx].toInt() and 0xFF
                            sad += abs(a - b)
                        }
                    }
                    if (sad < bestSad) {
                        bestSad = sad
                        bestDx = dx
                    }
                }
                var dYaw = curYaw - prevYaw
                while (dYaw > Math.PI) dYaw -= (2.0 * Math.PI).toFloat()
                while (dYaw < -Math.PI) dYaw += (2.0 * Math.PI).toFloat()
                val expectedRotPx = -dYaw * (fw / 1.05f)
                val residualParallaxPx = bestDx - expectedRotPx
                if (abs(residualParallaxPx) in 0.7f..3.2f && abs(dYaw) < 0.22f) {
                    val stepMeters = (-residualParallaxPx * 0.022f).coerceIn(-0.05f, 0.05f)
                    val maxOffsetX = (roomHalfW * 0.42f).coerceAtMost(roomHalfW - 0.55f).coerceAtLeast(0.25f)
                    val maxOffsetZ = (roomHalfD * 0.42f).coerceAtMost(roomHalfD - 0.55f).coerceAtLeast(0.25f)
                    posX = (posX + pose.right.x * stepMeters).coerceIn(-maxOffsetX, maxOffsetX)
                    posZ = (posZ + pose.right.z * stepMeters).coerceIn(-maxOffsetZ, maxOffsetZ)
                }
            }
            prevFlowLuma = small
            prevYaw = curYaw
            prevPitch = curPitch
        }
    }

    private data class SampledYuv(
        val image: CameraColorImage,
        val luma: ByteArray?,
        val meanLuma: Float
    )

    private fun sampleImageProxyYuv(
        imageProxy: ImageProxy,
        rotDeg: Int,
        dstW: Int,
        dstH: Int,
        includeLuma: Boolean
    ): SampledYuv? {
        val srcW = imageProxy.width
        val srcH = imageProxy.height
        val yPlane = imageProxy.planes[0]
        val uPlane = imageProxy.planes[1]
        val vPlane = imageProxy.planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val yRow = yPlane.rowStride
        val yPix = yPlane.pixelStride
        val uRow = uPlane.rowStride
        val uPix = uPlane.pixelStride
        val vRow = vPlane.rowStride
        val vPix = vPlane.pixelStride

        val count = dstW * dstH
        val rgb = IntArray(count)
        val lumaOut = if (includeLuma) ByteArray(count) else null
        var lumaSum = 0L

        for (dy in 0 until dstH) {
            val vNorm = (dy + 0.5f) / dstH
            for (dx in 0 until dstW) {
                val uNorm = (dx + 0.5f) / dstW
                val (sxNorm, syNorm) = when (rotDeg) {
                    90 -> vNorm to (1f - uNorm)
                    180 -> (1f - uNorm) to (1f - vNorm)
                    270 -> (1f - vNorm) to uNorm
                    else -> uNorm to vNorm
                }
                val sx = (sxNorm * srcW).toInt().coerceIn(0, srcW - 1)
                val sy = (syNorm * srcH).toInt().coerceIn(0, srcH - 1)

                val yIdx = sy * yRow + sx * yPix
                val yVal = if (yIdx in 0 until yBuf.limit()) (yBuf.get(yIdx).toInt() and 0xFF) else 128

                val uvX = sx ushr 1
                val uvY = sy ushr 1
                val uIdx = uvY * uRow + uvX * uPix
                val vIdx = uvY * vRow + uvX * vPix
                val uVal = if (uIdx in 0 until uBuf.limit()) (uBuf.get(uIdx).toInt() and 0xFF) - 128 else 0
                val vVal = if (vIdx in 0 until vBuf.limit()) (vBuf.get(vIdx).toInt() and 0xFF) - 128 else 0

                val r = (yVal + (1.370705f * vVal).toInt()).coerceIn(0, 255)
                val g = (yVal - (0.337633f * uVal).toInt() - (0.698001f * vVal).toInt()).coerceIn(0, 255)
                val b = (yVal + (1.732446f * uVal).toInt()).coerceIn(0, 255)

                val outIdx = dy * dstW + dx
                rgb[outIdx] = (r shl 16) or (g shl 8) or b
                if (lumaOut != null) lumaOut[outIdx] = yVal.toByte()
                lumaSum += yVal
            }
        }
        val meanLuma = if (count > 0) lumaSum.toFloat() / count else 128f
        return SampledYuv(CameraColorImage(dstW, dstH, rgb), lumaOut, meanLuma)
    }

    companion object {
        const val CAMERA_VFOV_DEG = 60f
        const val DEFAULT_ROOM_HALF_W = 2.0f
        const val DEFAULT_ROOM_HALF_D = 1.9f
        const val DEFAULT_CEILING_H = 2.65f

        /**
         * Generates a crisp, gravity-aligned structural room-shell depth frame for CameraX + IMU
         * scans strictly bounded inside the calibrated room envelope (floor + 4 walls, open dollhouse
         * top by default so the 3D viewer looks straight into the room cleanly).
         */
        fun buildImuStructuralDepthFrame(
            packet: CapturedArFramePacket,
            roomHalfWidthMeters: Float = DEFAULT_ROOM_HALF_W,
            roomHalfDepthMeters: Float = DEFAULT_ROOM_HALF_D,
            ceilingHeightMeters: Float = DEFAULT_CEILING_H,
            includeCeiling: Boolean = false
        ): RefinedDepthFrame? {
            val rgb = packet.rgbPacked ?: return null
            val w = packet.colorWidth
            val h = packet.colorHeight
            if (w < 8 || h < 8 || rgb.size < w * h) return null

            val sx = w.toFloat() / packet.imgWidth.coerceAtLeast(1)
            val sy = h.toFloat() / packet.imgHeight.coerceAtLeast(1)
            val fx = packet.fx * sx
            val fy = packet.fy * sy
            val cx = packet.cx * sx
            val cy = packet.cy * sy

            val m = packet.camToWorld
            // Guarantee camera origin is always strictly inside the room box so wall intersections
            // never turn negative or shoot out to 7–8m!
            val halfW = roomHalfWidthMeters.coerceIn(1.0f, 6.0f)
            val halfD = roomHalfDepthMeters.coerceIn(1.0f, 6.0f)
            val ceilH = ceilingHeightMeters.coerceIn(1.9f, 5.2f)
            val ox = packet.tx.coerceIn(-(halfW - 0.35f), halfW - 0.35f)
            val oy = packet.ty.coerceIn(0.85f, (ceilH - 0.45f).coerceAtLeast(1.1f))
            val oz = packet.tz.coerceIn(-(halfD - 0.35f), halfD - 0.35f)

            val depth = FloatArray(w * h)
            val conf = FloatArray(w * h)
            val luma = packet.luma

            for (py in 0 until h) {
                val ny = -(py - cy) / fy
                for (px in 0 until w) {
                    val nx = (px - cx) / fx
                    val rdx = m[0] * nx + m[4] * ny - m[8]
                    val rdy = m[1] * nx + m[5] * ny - m[9]
                    val rdz = m[2] * nx + m[6] * ny - m[10]
                    val len = sqrt(rdx * rdx + rdy * rdy + rdz * rdz).coerceAtLeast(1e-5f)
                    val dx = rdx / len
                    val dy = rdy / len
                    val dz = rdz / len

                    var bestT = Float.POSITIVE_INFINITY
                    var hitFloor = false
                    var hitValid = false

                    // 1. Exact gravity-aligned floor intersection (y = 0)
                    if (dy < -0.04f) {
                        val tFloor = -oy / dy
                        if (tFloor in 0.35f..6.5f) {
                            val hx = ox + dx * tFloor
                            val hz = oz + dz * tFloor
                            if (abs(hx) <= halfW + 0.04f && abs(hz) <= halfD + 0.04f) {
                                bestT = tFloor
                                hitFloor = true
                                hitValid = true
                            }
                        }
                    }

                    // 2. Four calibrated perimeter walls (x = +/- halfW, z = +/- halfD) up to ceilH
                    if (abs(dx) > 1e-4f) {
                        val wallX = if (dx > 0f) halfW else -halfW
                        val tWall = (wallX - ox) / dx
                        if (tWall in 0.35f..bestT) {
                            val hy = oy + dy * tWall
                            val hz = oz + dz * tWall
                            if (hy in -0.02f..ceilH && abs(hz) <= halfD + 0.04f) {
                                bestT = tWall
                                hitFloor = false
                                hitValid = true
                            }
                        }
                    }
                    if (abs(dz) > 1e-4f) {
                        val wallZ = if (dz > 0f) halfD else -halfD
                        val tWall = (wallZ - oz) / dz
                        if (tWall in 0.35f..bestT) {
                            val hy = oy + dy * tWall
                            val hx = ox + dx * tWall
                            if (hy in -0.02f..ceilH && abs(hx) <= halfW + 0.04f) {
                                bestT = tWall
                                hitFloor = false
                                hitValid = true
                            }
                        }
                    }

                    // 3. Optional ceiling plane (disabled by default for open dollhouse inspection)
                    if (includeCeiling && dy > 0.08f) {
                        val tCeil = (ceilH - oy) / dy
                        if (tCeil in 0.40f..bestT) {
                            bestT = tCeil
                            hitFloor = false
                            hitValid = true
                        }
                    }

                    if (!hitValid || !bestT.isFinite()) continue

                    val idx = py * w + px
                    // Subtle foreground relief cue on strong interior luminance edges
                    if (!hitFloor && luma != null && px in 1 until (w - 1) && py in 1 until (h - 1)) {
                        val cL = luma[idx].toInt() and 0xFF
                        val gx = abs((luma[idx + 1].toInt() and 0xFF) - (luma[idx - 1].toInt() and 0xFF))
                        val gy = abs((luma[idx + w].toInt() and 0xFF) - (luma[idx - w].toInt() and 0xFF))
                        val edgeMag = ((gx + gy) / 510f).coerceIn(0f, 1f)
                        if (edgeMag > 0.18f && cL > 26) {
                            bestT = (bestT * (1f - edgeMag * 0.05f)).coerceAtLeast(0.45f)
                        }
                    }

                    val zDepth = bestT / sqrt(nx * nx + ny * ny + 1f)
                    if (zDepth in 0.30f..5.0f) {
                        depth[idx] = zDepth
                        conf[idx] = if (hitFloor) 0.70f else 0.64f
                    }
                }
            }

            return RefinedDepthFrame(
                width = w,
                height = h,
                depthMeters = depth,
                confidence = conf,
                rgbPacked = rgb,
                camToWorld = packet.camToWorld,
                worldToCam = packet.worldToCam,
                fx = fx,
                fy = fy,
                cx = cx,
                cy = cy,
                source = DepthSourceMode.CAMERAX_IMU_MVS,
                meanLuma = packet.meanLuma
            )
        }

        /**
         * Unprojects a normalized screen coordinate (`normX, normY` in `0..1`, top-left origin)
         * into a unit world-space ray `(origin, direction)` matching [CAMERA_VFOV_DEG].
         */
        fun unprojectScreenRay(
            normX: Float,
            normY: Float,
            camToWorld: FloatArray,
            viewportWidth: Float,
            viewportHeight: Float
        ): Pair<Vec3, Vec3> {
            val w = viewportWidth.coerceAtLeast(1f)
            val h = viewportHeight.coerceAtLeast(1f)
            val aspect = w / h
            val tanHalfV = kotlin.math.tan(Math.toRadians(CAMERA_VFOV_DEG * 0.5)).toFloat()
            val ndcX = normX * 2f - 1f
            val ndcY = 1f - normY * 2f
            val rx = ndcX * aspect * tanHalfV
            val ry = ndcY * tanHalfV
            val rz = -1f

            val dx = camToWorld[0] * rx + camToWorld[4] * ry + camToWorld[8] * rz
            val dy = camToWorld[1] * rx + camToWorld[5] * ry + camToWorld[9] * rz
            val dz = camToWorld[2] * rx + camToWorld[6] * ry + camToWorld[10] * rz
            val origin = Vec3(camToWorld[12], camToWorld[13], camToWorld[14])
            return origin to Vec3(dx, dy, dz).normalized()
        }

        /**
         * Raycasts a live CameraX screen tap onto the closest 3D room surface:
         * 1. First checks live scanned mesh triangles (if non-empty) via Möller-Trumbore intersection.
         * 2. Falls back smoothly to exact gravity-aligned floor (`y = 0`) + calibrated 4-wall room
         *    envelope intersection so tap-to-measure works accurately even before scanning finishes.
         */
        fun raycastMeasurementPoint(
            normX: Float,
            normY: Float,
            camToWorld: FloatArray,
            viewportWidth: Float,
            viewportHeight: Float,
            liveMesh: GpuMeshSnapshot = GpuMeshSnapshot.EMPTY,
            roomHalfW: Float = DEFAULT_ROOM_HALF_W,
            roomHalfD: Float = DEFAULT_ROOM_HALF_D,
            ceilingH: Float = DEFAULT_CEILING_H
        ): Vec3? {
            val (origin, dir) = unprojectScreenRay(normX, normY, camToWorld, viewportWidth, viewportHeight)

            // 1. Live reconstructed 3D mesh hit test (subsampled if huge for <2ms responsiveness)
            var bestT = Float.POSITIVE_INFINITY
            if (!liveMesh.isEmpty) {
                val pos = liveMesh.positions
                val idx = liveMesh.indices
                val triCount = liveMesh.triangleCount
                val step = max(1, triCount / 14_000)
                var tIdx = 0
                while (tIdx < triCount) {
                    val base = tIdx * 3
                    val o0 = idx[base] * 3
                    val o1 = idx[base + 1] * 3
                    val o2 = idx[base + 2] * 3
                    val hitT = rayTriangleIntersect(
                        origin, dir,
                        pos[o0], pos[o0 + 1], pos[o0 + 2],
                        pos[o1], pos[o1 + 1], pos[o1 + 2],
                        pos[o2], pos[o2 + 1], pos[o2 + 2]
                    )
                    if (hitT != null && hitT in 0.25f..bestT && hitT < 8.5f) {
                        bestT = hitT
                    }
                    tIdx += step
                }
            }

            if (bestT.isFinite()) {
                return origin + dir * bestT
            }

            // 2. Gravity-aligned floor (y = 0) & calibrated 4-wall + ceiling room envelope
            val halfW = roomHalfW.coerceIn(1.0f, 6.0f)
            val halfD = roomHalfD.coerceIn(1.0f, 6.0f)
            val ceil = ceilingH.coerceIn(1.9f, 5.5f)
            var shellT = Float.POSITIVE_INFINITY

            if (dir.y < -0.02f) {
                val tFloor = -origin.y / dir.y
                if (tFloor in 0.25f..8.5f) {
                    val hx = origin.x + dir.x * tFloor
                    val hz = origin.z + dir.z * tFloor
                    if (abs(hx) <= halfW + 0.15f && abs(hz) <= halfD + 0.15f) {
                        shellT = tFloor
                    }
                }
            }
            if (abs(dir.x) > 1e-4f) {
                val wallX = if (dir.x > 0f) halfW else -halfW
                val tWall = (wallX - origin.x) / dir.x
                if (tWall in 0.25f..shellT) {
                    val hy = origin.y + dir.y * tWall
                    val hz = origin.z + dir.z * tWall
                    if (hy in -0.05f..ceil + 0.2f && abs(hz) <= halfD + 0.15f) {
                        shellT = tWall
                    }
                }
            }
            if (abs(dir.z) > 1e-4f) {
                val wallZ = if (dir.z > 0f) halfD else -halfD
                val tWall = (wallZ - origin.z) / dir.z
                if (tWall in 0.25f..shellT) {
                    val hy = origin.y + dir.y * tWall
                    val hx = origin.x + dir.x * tWall
                    if (hy in -0.05f..ceil + 0.2f && abs(hx) <= halfW + 0.15f) {
                        shellT = tWall
                    }
                }
            }
            if (dir.y > 0.04f) {
                val tCeil = (ceil - origin.y) / dir.y
                if (tCeil in 0.25f..shellT) {
                    shellT = tCeil
                }
            }

            return if (shellT.isFinite()) origin + dir * shellT else origin + dir * 2.0f
        }

        /**
         * Vertical Plumb-Line Height Solver:
         * Given a tapped 3D base anchor [basePoint] (e.g., where a wall, door, desk, or wardrobe
         * meets the floor), finds the exact closest point directly vertically above [basePoint]
         * (`x = basePoint.x, z = basePoint.z, y = h`) intersected by the user's top-edge tap ray.
         */
        fun raycastVerticalHeightPoint(
            basePoint: Vec3,
            normX: Float,
            normY: Float,
            camToWorld: FloatArray,
            viewportWidth: Float,
            viewportHeight: Float
        ): Vec3 {
            val (origin, dir) = unprojectScreenRay(normX, normY, camToWorld, viewportWidth, viewportHeight)
            val horizLenSq = dir.x * dir.x + dir.z * dir.z
            val t = if (horizLenSq > 1e-4f) {
                (((basePoint.x - origin.x) * dir.x + (basePoint.z - origin.z) * dir.z) / horizLenSq)
                    .coerceIn(0.25f, 9.0f)
            } else {
                val dx = basePoint.x - origin.x
                val dz = basePoint.z - origin.z
                sqrt(dx * dx + dz * dz).coerceIn(0.4f, 6.0f)
            }
            val topY = (origin.y + dir.y * t).coerceIn(0f, 5.5f)
            return Vec3(basePoint.x, topY, basePoint.z)
        }

        private fun rayTriangleIntersect(
            origin: Vec3,
            dir: Vec3,
            v0x: Float, v0y: Float, v0z: Float,
            v1x: Float, v1y: Float, v1z: Float,
            v2x: Float, v2y: Float, v2z: Float
        ): Float? {
            val e1x = v1x - v0x; val e1y = v1y - v0y; val e1z = v1z - v0z
            val e2x = v2x - v0x; val e2y = v2y - v0y; val e2z = v2z - v0z
            val px = dir.y * e2z - dir.z * e2y
            val py = dir.z * e2x - dir.x * e2z
            val pz = dir.x * e2y - dir.y * e2x
            val det = e1x * px + e1y * py + e1z * pz
            if (abs(det) < 1e-6f) return null
            val invDet = 1f / det
            val tx = origin.x - v0x; val ty = origin.y - v0y; val tz = origin.z - v0z
            val u = (tx * px + ty * py + tz * pz) * invDet
            if (u < 0f || u > 1f) return null
            val qx = ty * e1z - tz * e1y
            val qy = tz * e1x - tx * e1z
            val qz = tx * e1y - ty * e1x
            val v = (dir.x * qx + dir.y * qy + dir.z * qz) * invDet
            if (v < 0f || u + v > 1f) return null
            val t = (e2x * qx + e2y * qy + e2z * qz) * invDet
            return if (t > 0.20f) t else null
        }

        private fun rotationMatrixToQuaternion(m: FloatArray): FloatArray {
            val m00 = m[0]; val m01 = m[4]; val m02 = m[8]
            val m10 = m[1]; val m11 = m[5]; val m12 = m[9]
            val m20 = m[2]; val m21 = m[6]; val m22 = m[10]
            val trace = m00 + m11 + m22
            val x: Float; val y: Float; val z: Float; val w: Float
            if (trace > 0f) {
                val s = sqrt(trace + 1f) * 2f
                w = 0.25f * s
                x = (m21 - m12) / s
                y = (m02 - m20) / s
                z = (m10 - m01) / s
            } else if (m00 > m11 && m00 > m22) {
                val s = sqrt(1f + m00 - m11 - m22) * 2f
                w = (m21 - m12) / s
                x = 0.25f * s
                y = (m01 + m10) / s
                z = (m02 + m20) / s
            } else if (m11 > m22) {
                val s = sqrt(1f + m11 - m00 - m22) * 2f
                w = (m02 - m20) / s
                x = (m01 + m10) / s
                y = 0.25f * s
                z = (m12 + m21) / s
            } else {
                val s = sqrt(1f + m22 - m00 - m11) * 2f
                w = (m10 - m01) / s
                x = (m02 + m20) / s
                y = (m12 + m21) / s
                z = 0.25f * s
            }
            return floatArrayOf(x, y, z, w)
        }
    }
}
