package com.example.ui.scanner

import android.graphics.Bitmap
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.RoomIntelligenceEngine
import com.example.data.ScanRepository
import com.example.data.local.ScanEntity
import com.example.spatial.CameraXImuTracker
import com.example.spatial.CaptureMode
import com.example.spatial.DepthSourceMode
import com.example.spatial.DetectedPlane3D
import com.example.spatial.GeminiRoomAudit
import com.example.spatial.GpuMeshSnapshot
import com.example.spatial.LiveMeasureToolMode
import com.example.spatial.LiveMeshOverlayMode
import com.example.spatial.LiveScannerMeasurement
import com.example.spatial.RoomCoverageState
import com.example.spatial.SemanticObject3D
import com.example.spatial.TrackingHealth
import com.example.spatial.Vec3
import com.example.spatial.VoxelPointCloudAccumulator
import com.example.vision.ArProjectionUtils
import com.example.vision.HybridVisionPipeline
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.random.Random

private const val SCANNER_TAG = "SpatialScannerVM"

enum class CapturePhase {
    IDLE,
    SCANNING,
    PAUSED,
    BUILDING,
    SAVED,
    ERROR
}

data class ScannerUiState(
    val capturePhase: CapturePhase = CapturePhase.IDLE,
    val captureMode: CaptureMode = CaptureMode.ARCORE_DEPTH,
    val depthSourceMode: DepthSourceMode = DepthSourceMode.ARCORE_DEPTH,
    val trackingHealth: TrackingHealth = TrackingHealth.INITIALIZING,
    val pointCount: Int = 0,
    val triangleCount: Int = 0,
    val keyframeCount: Int = 0,
    val photoCount: Int = 0,
    val maxPhotoCount: Int = VoxelPointCloudAccumulator.MAX_ROOM_PHOTOS,
    val poseCount: Int = 0,
    val elapsedSeconds: Int = 0,
    val voxelSizeCm: Int = 4,
    val sweepAngleRad: Float = 0f,
    val liveMesh: GpuMeshSnapshot = GpuMeshSnapshot.EMPTY,
    val liveMeshOverlayMode: LiveMeshOverlayMode = LiveMeshOverlayMode.OFF,
    val detectedPlanes: List<DetectedPlane3D> = emptyList(),
    val roomCoverage: RoomCoverageState = RoomCoverageState(),
    val cameraViewMatrix: FloatArray? = null,
    val cameraProjMatrix: FloatArray? = null,
    val cameraPos: Vec3 = Vec3(0f, 1.35f, 1.8f),
    // Live CameraX/ARCore Tap-to-Measure Distance & Height state
    val measureToolMode: LiveMeasureToolMode = LiveMeasureToolMode.OFF,
    val pendingMeasureStart: Vec3? = null,
    val liveMeasurements: List<LiveScannerMeasurement> = emptyList(),
    val calibratedRoomWidthMeters: Float = CameraXImuTracker.DEFAULT_ROOM_HALF_W * 2f,
    val calibratedRoomDepthMeters: Float = CameraXImuTracker.DEFAULT_ROOM_HALF_D * 2f,
    val calibratedRoomHeightMeters: Float = CameraXImuTracker.DEFAULT_CEILING_H,
    // Free on-phone Gemini Room Intelligence Audit state
    val geminiAudit: GeminiRoomAudit? = null,
    val isRunningGeminiAudit: Boolean = false,
    val geminiAuditError: String? = null,
    // Strictly opt-in: OFF by default per user preference
    val detectObjectsEnabled: Boolean = false,
    val isRunningDeepVision: Boolean = false,
    val detectedObjects: List<SemanticObject3D> = emptyList(),
    val statusNotice: String? = null,
    val buildProgressLabel: String = "Running Marching Cubes & gap closure…",
    val arSessionError: String? = null,
    val arRetryCounter: Int = 0,
    val savedScanId: String? = null,
    val errorMessage: String? = null
)

class SpatialScannerViewModel(
    private val userId: String,
    private val arCoreSupported: Boolean,
    private val scanRepository: ScanRepository,
    private val hybridVisionPipeline: HybridVisionPipeline = HybridVisionPipeline(),
    private val roomIntelligenceEngine: RoomIntelligenceEngine = RoomIntelligenceEngine()
) : ViewModel() {

    // Balanced 4 cm Scalable Hash TSDF + SurfaceMeshGenerator Marching Cubes engine
    private val accumulator = VoxelPointCloudAccumulator(
        voxelSizeMeters = 0.04f,
        truncationMeters = 0.12f
    )

    private val _uiState = MutableStateFlow(
        ScannerUiState(
            captureMode = if (arCoreSupported) CaptureMode.ARCORE_DEPTH else CaptureMode.CAMERAX_IMU_MVS,
            depthSourceMode = if (arCoreSupported) DepthSourceMode.ARCORE_DEPTH else DepthSourceMode.CAMERAX_IMU_MVS,
            liveMeshOverlayMode = if (arCoreSupported) LiveMeshOverlayMode.OFF else LiveMeshOverlayMode.SHADED,
            trackingHealth = if (arCoreSupported) TrackingHealth.INITIALIZING else TrackingHealth.OPTIMAL,
            arSessionError = null,
            statusNotice = if (arCoreSupported) null else "CameraX + IMU real-room scanner ready"
        )
    )
    val uiState: StateFlow<ScannerUiState> = _uiState.asStateFlow()

    private var lastFrameIngestMs = 0L
    private var lastPhotoCaptureMs = 0L
    private var frameIngestJob: Job? = null
    private var lastPlaneSyncMs = 0L
    private var lastFeatureSeedMs = 0L
    private var lastMlKitMs = 0L
    private val ingestBusy = AtomicBoolean(false)
    private val mlKitBusy = AtomicBoolean(false)

    @Volatile
    private var latestCamToWorld: FloatArray? = null

    @Volatile
    private var pendingDeepVision = false

    private var timerJob: Job? = null
    private var simulatorJob: Job? = null
    private var deepVisionJob: Job? = null
    private var geminiAuditJob: Job? = null
    private var simStepIndex = 0
    private val roomVariant = Random.nextInt(0, 4)

    fun startScan() {
        val current = _uiState.value
        if (current.capturePhase == CapturePhase.BUILDING || current.capturePhase == CapturePhase.SAVED) return

        if (current.capturePhase == CapturePhase.IDLE) {
            accumulator.clear()
            lastPhotoCaptureMs = 0L
            simStepIndex = 0
        }

        _uiState.update {
            it.copy(
                capturePhase = CapturePhase.SCANNING,
                liveMesh = accumulator.snapshotLiveMesh(),
                roomCoverage = accumulator.snapshotCoverage(),
                photoCount = accumulator.photoCount(),
                errorMessage = null,
                statusNotice = when (it.captureMode) {
                    CaptureMode.ARCORE_DEPTH ->
                        "Walk slowly around the room. Keep each wall, corner, and object in view."
                    CaptureMode.CAMERAX_IMU_MVS ->
                        "Pan slowly 360° and step gently to capture real room photos & 3D depth."
                    CaptureMode.SIMULATION_FALLBACK ->
                        "Colorful photo-textured Demo Room showcase active"
                }
            )
        }
        startTimerLoop()

        if (_uiState.value.captureMode == CaptureMode.SIMULATION_FALLBACK) {
            startSimulationSweepLoop()
        }
    }

    fun pauseScan() {
        if (_uiState.value.capturePhase != CapturePhase.SCANNING) return
        timerJob?.cancel()
        simulatorJob?.cancel()
        _uiState.update { it.copy(capturePhase = CapturePhase.PAUSED) }
    }

    fun resumeScan() {
        if (_uiState.value.capturePhase != CapturePhase.PAUSED) return
        _uiState.update { it.copy(capturePhase = CapturePhase.SCANNING) }
        startTimerLoop()
        if (_uiState.value.captureMode == CaptureMode.SIMULATION_FALLBACK) {
            startSimulationSweepLoop()
        }
    }

    fun cycleLiveMeshOverlayMode() {
        _uiState.update { cur ->
            val next = when (cur.liveMeshOverlayMode) {
                LiveMeshOverlayMode.SHADED -> LiveMeshOverlayMode.WIREFRAME
                LiveMeshOverlayMode.WIREFRAME -> LiveMeshOverlayMode.OFF
                LiveMeshOverlayMode.OFF -> LiveMeshOverlayMode.SHADED
            }
            cur.copy(liveMeshOverlayMode = next)
        }
    }

    // -------------------------------------------------------------------------
    // Live Tap-to-Measure Distance & Height Tools (CameraX + IMU & ARCore)
    // -------------------------------------------------------------------------

    fun toggleMeasureTool() {
        val current = _uiState.value.measureToolMode
        if (current == LiveMeasureToolMode.OFF) {
            setMeasureToolMode(LiveMeasureToolMode.DISTANCE)
        } else {
            setMeasureToolMode(LiveMeasureToolMode.OFF)
        }
    }

    fun setMeasureToolMode(mode: LiveMeasureToolMode) {
        _uiState.update { cur ->
            val hint = when (mode) {
                LiveMeasureToolMode.OFF -> null
                LiveMeasureToolMode.DISTANCE -> "Distance tool: tap Point A, then Point B on floor or wall"
                LiveMeasureToolMode.HEIGHT -> "Height tool: tap floor base, then tap top edge directly above"
            }
            cur.copy(
                measureToolMode = mode,
                pendingMeasureStart = null,
                statusNotice = hint ?: cur.statusNotice
            )
        }
    }

    fun onViewportTapMeasure(
        normX: Float,
        normY: Float,
        viewportWidth: Float,
        viewportHeight: Float
    ) {
        val state = _uiState.value
        val mode = state.measureToolMode
        if (mode == LiveMeasureToolMode.OFF) return

        val camToWorld = latestCamToWorld ?: floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            state.cameraPos.x, state.cameraPos.y, state.cameraPos.z, 1f
        )

        val halfW = state.calibratedRoomWidthMeters * 0.5f
        val halfD = state.calibratedRoomDepthMeters * 0.5f
        val ceilH = state.calibratedRoomHeightMeters

        val pendingStart = state.pendingMeasureStart
        if (pendingStart == null) {
            val hit = CameraXImuTracker.raycastMeasurementPoint(
                normX = normX,
                normY = normY,
                camToWorld = camToWorld,
                viewportWidth = viewportWidth,
                viewportHeight = viewportHeight,
                liveMesh = state.liveMesh,
                roomHalfW = halfW,
                roomHalfD = halfD,
                ceilingH = ceilH
            ) ?: return

            _uiState.update {
                it.copy(
                    pendingMeasureStart = hit,
                    statusNotice = if (mode == LiveMeasureToolMode.HEIGHT) {
                        "Base locked — now tap the top edge directly above to measure height"
                    } else {
                        "Point A locked — now tap Point B to measure distance"
                    }
                )
            }
            return
        }

        val endPoint: Vec3
        val valueMeters: Float
        val isHeight: Boolean
        val label: String

        if (mode == LiveMeasureToolMode.HEIGHT) {
            endPoint = CameraXImuTracker.raycastVerticalHeightPoint(
                basePoint = pendingStart,
                normX = normX,
                normY = normY,
                camToWorld = camToWorld,
                viewportWidth = viewportWidth,
                viewportHeight = viewportHeight
            )
            valueMeters = abs(endPoint.y - pendingStart.y).coerceIn(0.02f, 5.5f)
            isHeight = true
            val hIdx = state.liveMeasurements.count { it.isHeight } + 1
            label = "Height $hIdx"
        } else {
            endPoint = CameraXImuTracker.raycastMeasurementPoint(
                normX = normX,
                normY = normY,
                camToWorld = camToWorld,
                viewportWidth = viewportWidth,
                viewportHeight = viewportHeight,
                liveMesh = state.liveMesh,
                roomHalfW = halfW,
                roomHalfD = halfD,
                ceilingH = ceilH
            ) ?: return
            valueMeters = pendingStart.distanceTo(endPoint).coerceIn(0.02f, 15.0f)
            isHeight = false
            val dIdx = state.liveMeasurements.count { !it.isHeight } + 1
            label = "Span $dIdx"
        }

        val measurement = LiveScannerMeasurement(
            id = "lm_${UUID.randomUUID().toString().replace("-", "").take(10)}",
            label = label,
            start = pendingStart,
            end = endPoint,
            valueMeters = valueMeters,
            isHeight = isHeight
        )
        val imperial = formatFeetInches(valueMeters)
        val kindTag = if (isHeight) "Height" else "Distance"
        _uiState.update { cur ->
            cur.copy(
                pendingMeasureStart = null,
                liveMeasurements = cur.liveMeasurements + measurement,
                statusNotice = String.format(Locale.US, "%s: %.2f m (%s)", kindTag, valueMeters, imperial)
            )
        }
    }

    fun undoLastMeasurement() {
        _uiState.update { cur ->
            when {
                cur.pendingMeasureStart != null -> cur.copy(
                    pendingMeasureStart = null,
                    statusNotice = "Cancelled start point"
                )
                cur.liveMeasurements.isNotEmpty() -> cur.copy(
                    liveMeasurements = cur.liveMeasurements.dropLast(1),
                    statusNotice = "Removed last measurement"
                )
                else -> cur
            }
        }
    }

    fun clearMeasurements() {
        _uiState.update {
            it.copy(
                pendingMeasureStart = null,
                liveMeasurements = emptyList(),
                statusNotice = "Cleared live measurements"
            )
        }
    }

    fun applyMeasurementToRoomScale(measurement: LiveScannerMeasurement) {
        val state = _uiState.value
        var newW = state.calibratedRoomWidthMeters
        var newD = state.calibratedRoomDepthMeters
        var newH = state.calibratedRoomHeightMeters

        if (measurement.isHeight) {
            newH = measurement.valueMeters.coerceIn(2.0f, 4.5f)
        } else {
            val dx = abs(measurement.end.x - measurement.start.x)
            val dz = abs(measurement.end.z - measurement.start.z)
            val span = measurement.valueMeters.coerceIn(2.0f, 10.0f)
            if (dx >= dz) {
                newW = span
            } else {
                newD = span
            }
        }
        accumulator.setCalibratedRoomDimensions(newW, newD, newH)
        _uiState.update {
            it.copy(
                calibratedRoomWidthMeters = newW,
                calibratedRoomDepthMeters = newD,
                calibratedRoomHeightMeters = newH,
                statusNotice = String.format(
                    Locale.US,
                    "Room scale calibrated to %.1f × %.1f × %.1f m",
                    newW, newD, newH
                )
            )
        }
    }

    // -------------------------------------------------------------------------
    // Free On-Phone Gemini Room Intelligence Audit & Auto-Scale Calibration
    // -------------------------------------------------------------------------

    fun runGeminiRoomAudit() {
        if (_uiState.value.isRunningGeminiAudit) return
        val bitmaps = accumulator.snapshotRepresentativePhotoBitmaps(maxCount = 5)
        if (bitmaps.isEmpty()) {
            _uiState.update {
                it.copy(
                    geminiAuditError = "Start scanning and pan across at least one wall so Gemini AI Check has real room photos to inspect."
                )
            }
            return
        }

        val coverage = accumulator.snapshotCoverage()
        val photoCount = accumulator.photoCount()
        val triCount = accumulator.triangleCount()
        val liveMeasures = _uiState.value.liveMeasurements

        geminiAuditJob?.cancel()
        _uiState.update {
            it.copy(
                isRunningGeminiAudit = true,
                geminiAuditError = null,
                statusNotice = "Running free Gemini 3D readiness check on ${bitmaps.size} room photos…"
            )
        }

        geminiAuditJob = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    roomIntelligenceEngine.auditRoomScan(
                        photos = bitmaps,
                        coverage = coverage,
                        photoCount = photoCount,
                        triangleCount = triCount,
                        measurements = liveMeasures
                    )
                }
                result.onSuccess { audit ->
                    // Auto-calibrate CameraX+IMU physical room dimensions using Gemini's estimate!
                    val estW = audit.estimatedWidthMeters.coerceIn(2.2f, 8.5f)
                    val estD = audit.estimatedDepthMeters.coerceIn(2.2f, 8.5f)
                    val estH = audit.estimatedHeightMeters.coerceIn(2.2f, 4.2f)
                    accumulator.setCalibratedRoomDimensions(estW, estD, estH)
                    _uiState.update { cur ->
                        cur.copy(
                            isRunningGeminiAudit = false,
                            geminiAudit = audit,
                            geminiAuditError = null,
                            calibratedRoomWidthMeters = estW,
                            calibratedRoomDepthMeters = estD,
                            calibratedRoomHeightMeters = estH,
                            statusNotice = String.format(
                                Locale.US,
                                "AI Check: %d%% ready · est. %.1f×%.1f×%.1fm",
                                audit.aiReadinessPercent, estW, estD, estH
                            )
                        )
                    }
                }.onFailure { err ->
                    _uiState.update {
                        it.copy(
                            isRunningGeminiAudit = false,
                            geminiAuditError = err.localizedMessage
                                ?: "Gemini AI check could not complete. Check connection and try again."
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                bitmaps.forEach { bmp ->
                    try {
                        if (!bmp.isRecycled) bmp.recycle()
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    fun clearGeminiAuditError() {
        _uiState.update { it.copy(geminiAuditError = null) }
    }

    private fun formatFeetInches(meters: Float): String {
        val totalInches = (meters * 39.3701f).toInt().coerceAtLeast(1)
        val feet = totalInches / 12
        val inches = totalInches % 12
        return "$feet'$inches\""
    }

    /**
     * Automatically switches to the real-room CameraX + Gyro/IMU 3D Scanner whenever Google Play
     * Services for AR is unavailable or unsupported on the user's Android device—never blocking
     * scanning with an ARCore error screen!
     */
    fun onArSessionFailed(reason: String) {
        Log.w(SCANNER_TAG, "ARCore unavailable ($reason) — switching automatically to CameraX + IMU scanner")
        switchToCameraXRealScanner(
            notice = "Using CameraX + IMU real-room scanner (ARCore not required)"
        )
    }

    fun switchToCameraXRealScanner(notice: String = "CameraX + IMU real-room scanner active") {
        simulatorJob?.cancel()
        val wasSim = _uiState.value.captureMode == CaptureMode.SIMULATION_FALLBACK
        if (wasSim) {
            accumulator.clear()
            lastPhotoCaptureMs = 0L
            simStepIndex = 0
        }
        _uiState.update {
            it.copy(
                captureMode = CaptureMode.CAMERAX_IMU_MVS,
                depthSourceMode = DepthSourceMode.CAMERAX_IMU_MVS,
                liveMeshOverlayMode = LiveMeshOverlayMode.SHADED,
                trackingHealth = TrackingHealth.OPTIMAL,
                arSessionError = null,
                errorMessage = null,
                capturePhase = if (wasSim) CapturePhase.IDLE else it.capturePhase,
                liveMesh = accumulator.snapshotLiveMesh(),
                roomCoverage = accumulator.snapshotCoverage(),
                pointCount = accumulator.pointCount(),
                triangleCount = accumulator.triangleCount(),
                photoCount = accumulator.photoCount(),
                statusNotice = notice
            )
        }
    }

    /**
     * Retries real-room ARCore initialization by remounting ARScene with a fresh session.
     */
    fun retryArSession() {
        simulatorJob?.cancel()
        _uiState.update {
            it.copy(
                captureMode = CaptureMode.ARCORE_DEPTH,
                liveMeshOverlayMode = LiveMeshOverlayMode.OFF,
                depthSourceMode = DepthSourceMode.ARCORE_DEPTH,
                trackingHealth = TrackingHealth.INITIALIZING,
                arSessionError = null,
                errorMessage = null,
                arRetryCounter = it.arRetryCounter + 1,
                statusNotice = "Initializing real-room ARCore camera…"
            )
        }
    }

    /**
     * Strictly explicit opt-in Demo Room showcase (realistic colorful photo-textured studio).
     */
    fun switchToExplicitDemoRoom() {
        accumulator.clear()
        lastPhotoCaptureMs = 0L
        simStepIndex = 0
        _uiState.update {
            it.copy(
                captureMode = CaptureMode.SIMULATION_FALLBACK,
                liveMeshOverlayMode = LiveMeshOverlayMode.SHADED,
                depthSourceMode = DepthSourceMode.SIMULATION,
                trackingHealth = TrackingHealth.SIMULATION_FALLBACK,
                arSessionError = null,
                errorMessage = null,
                liveMesh = GpuMeshSnapshot.EMPTY,
                roomCoverage = RoomCoverageState(),
                pointCount = 0,
                triangleCount = 0,
                photoCount = 0,
                statusNotice = "Colorful Demo Room ready — tap Start Scan to preview"
            )
        }
        if (_uiState.value.capturePhase == CapturePhase.SCANNING) {
            startSimulationSweepLoop()
        }
    }

    fun toggleDetectObjects() {
        val turningOn = !_uiState.value.detectObjectsEnabled
        if (!turningOn) {
            deepVisionJob?.cancel()
            pendingDeepVision = false
            _uiState.update {
                it.copy(
                    detectObjectsEnabled = false,
                    isRunningDeepVision = false,
                    statusNotice = "Object detection OFF — capturing pure 3D TSDF mesh"
                )
            }
        } else {
            _uiState.update { current ->
                val seeded = if (
                    current.captureMode == CaptureMode.SIMULATION_FALLBACK &&
                    current.detectedObjects.isEmpty()
                ) {
                    ArProjectionUtils.simulatedSemanticObjects()
                } else {
                    current.detectedObjects
                }
                current.copy(
                    detectObjectsEnabled = true,
                    detectedObjects = seeded,
                    statusNotice = "Detect Objects ON — tap Identify to tag desks, items & exit"
                )
            }
        }
    }

    fun triggerDeepVisionIdentify() {
        if (!_uiState.value.detectObjectsEnabled) {
            _uiState.update { it.copy(detectObjectsEnabled = true) }
        }
        if (_uiState.value.captureMode == CaptureMode.SIMULATION_FALLBACK) {
            _uiState.update {
                it.copy(
                    detectedObjects = ArProjectionUtils.mergeSemanticObjects(
                        it.detectedObjects,
                        ArProjectionUtils.simulatedSemanticObjects()
                    ),
                    statusNotice = "Tagged desk, monitor, pencil box & room exit"
                )
            }
            return
        }
        if (_uiState.value.isRunningDeepVision) return
        pendingDeepVision = true
        _uiState.update {
            it.copy(
                isRunningDeepVision = true,
                statusNotice = "Identifying desk items, furniture & exit (Free Gemini Vision)…"
            )
        }
    }

    /**
     * Real-Room ARCore Front-End -> Mobile3DRecon TSDF + SurfaceMeshGenerator Back-End Bridge:
     * 1. Extracts live 6DoF ARCore view & projection matrices every frame so the translucent
     *    OpenGL ES 3.0 mesh overlay locks tightly onto physical furniture and walls.
     * 2. Periodically reinforces ARCore horizontal/vertical planes into the TSDF volume.
     * 3. Seeds sparse ARCore feature points on early keyframes when dense depth is still warming up.
     * 4. Dispatches keyframes (~4–5 Hz) to background threads for Hybrid Depth
     *    (ARCore 16-bit Depth + Mobile3DRecon Multi-View SGM fallback + Edge-Guided Refinement)
     *    -> Boundary-Safe 4 cm Scalable Hash TSDF -> SurfaceMeshGenerator Incremental Marching Cubes!
     */
    fun onArCoreFrame(
        session: Session,
        frame: Frame,
        viewportWidth: Float,
        viewportHeight: Float
    ) {
        if (_uiState.value.captureMode != CaptureMode.ARCORE_DEPTH) return

        val camera = frame.camera
        val health = when (camera.trackingState) {
            TrackingState.TRACKING -> TrackingHealth.OPTIMAL
            TrackingState.PAUSED -> when (camera.trackingFailureReason) {
                TrackingFailureReason.EXCESSIVE_MOTION -> TrackingHealth.MOVE_SLOWLY
                TrackingFailureReason.INSUFFICIENT_LIGHT -> TrackingHealth.LOW_LIGHT
                TrackingFailureReason.INSUFFICIENT_FEATURES -> TrackingHealth.INSUFFICIENT_FEATURES
                else -> TrackingHealth.INITIALIZING
            }
            TrackingState.STOPPED -> TrackingHealth.INITIALIZING
        }

        val viewMatrix = FloatArray(16)
        val projMatrix = FloatArray(16)
        camera.getViewMatrix(viewMatrix, 0)
        camera.getProjectionMatrix(projMatrix, 0, 0.08f, 30f)

        val pose = camera.pose
        val camToWorld = FloatArray(16)
        pose.toMatrix(camToWorld, 0)
        latestCamToWorld = camToWorld
        val camPos = Vec3(pose.tx(), pose.ty(), pose.tz())
        val camRight = Vec3(pose.xAxis[0], pose.xAxis[1], pose.xAxis[2]).normalized()
        val camUp = Vec3(pose.yAxis[0], pose.yAxis[1], pose.yAxis[2]).normalized()
        val camForward = Vec3(-pose.zAxis[0], -pose.zAxis[1], -pose.zAxis[2]).normalized()

        val nowMs = System.currentTimeMillis()
        val isScanning = _uiState.value.capturePhase == CapturePhase.SCANNING

        // Reinforce ARCore planes at ~2.5 Hz so flat floors, tabletops, and white walls are hole-free
        val updatedPlanes = if (camera.trackingState == TrackingState.TRACKING && nowMs - lastPlaneSyncMs >= 400L) {
            lastPlaneSyncMs = nowMs
            try {
                val trackedPlanes = session.getAllTrackables(Plane::class.java)
                accumulator.ingestArCorePlanes(
                    planes = trackedPlanes,
                    recordIntoMesh = isScanning
                )
            } catch (_: Throwable) {
                _uiState.value.detectedPlanes
            }
        } else {
            _uiState.value.detectedPlanes
        }

        val baseCoverage = accumulator.snapshotCoverage()
        val displayCoverage = if (camera.trackingState != TrackingState.TRACKING && baseCoverage.coveragePercent == 0) {
            val trackingHint = when (health) {
                TrackingHealth.LOW_LIGHT -> "Too dark — turn on room lights for ARCore tracking"
                TrackingHealth.MOVE_SLOWLY -> "Move slower so ARCore locks onto the room"
                TrackingHealth.INSUFFICIENT_FEATURES -> "Aim at textured floor, desk, or wall corners"
                else -> "Pan phone gently left & right to lock ARCore tracking…"
            }
            baseCoverage.copy(guidanceHint = trackingHint)
        } else {
            baseCoverage
        }

        _uiState.update {
            it.copy(
                trackingHealth = health,
                arSessionError = null,
                detectedPlanes = updatedPlanes,
                roomCoverage = displayCoverage,
                cameraViewMatrix = viewMatrix,
                cameraProjMatrix = projMatrix,
                cameraPos = camPos,
                liveMesh = accumulator.snapshotLiveMesh(),
                pointCount = accumulator.pointCount(),
                triangleCount = accumulator.triangleCount(),
                keyframeCount = accumulator.keyframeCount()
            )
        }

        if (camera.trackingState != TrackingState.TRACKING) return

        // Opt-in computer vision (strictly OFF by default)
        if (_uiState.value.detectObjectsEnabled) {
            handleOptInVision(
                frame = frame,
                planes = updatedPlanes,
                camPos = camPos,
                camForward = camForward,
                camRight = camRight,
                camUp = camUp,
                viewportWidth = viewportWidth,
                viewportHeight = viewportHeight,
                nowMs = nowMs
            )
        }

        if (!isScanning) return

        // Continuous ARCore 3D PointCloud seeding when Depth API is unavailable or warming up
        val needsFeatureSeeding = accumulator.pointCount() < 12_000 ||
            accumulator.activeDepthSource() != DepthSourceMode.ARCORE_DEPTH
        if (needsFeatureSeeding && nowMs - lastFeatureSeedMs >= 320L) {
            lastFeatureSeedMs = nowMs
            try {
                frame.acquirePointCloud().use { pc ->
                    val buf = pc.points
                    val totalPts = buf.remaining() / 4
                    if (totalPts > 0) {
                        val cap = totalPts.coerceAtMost(320)
                        val xyz = FloatArray(cap * 3)
                        var out = 0
                        for (i in 0 until cap) {
                            val x = buf.get(i * 4)
                            val y = buf.get(i * 4 + 1)
                            val z = buf.get(i * 4 + 2)
                            val conf = buf.get(i * 4 + 3)
                            if (conf >= 0.25f) {
                                xyz[out * 3] = x
                                xyz[out * 3 + 1] = y
                                xyz[out * 3 + 2] = z
                                out++
                            }
                        }
                        if (out > 0) {
                            val camOriginCopy = camPos
                            viewModelScope.launch(Dispatchers.Default) {
                                val cov = accumulator.ingestArCoreFeaturePoints(xyz, out, camOriginCopy)
                                _uiState.update { cur ->
                                    cur.copy(
                                        roomCoverage = cov,
                                        pointCount = accumulator.pointCount(),
                                        triangleCount = accumulator.triangleCount(),
                                        liveMesh = accumulator.snapshotLiveMesh()
                                    )
                                }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }

        // Target Mobile3DRecon back-end cadence (~5 keyframes/sec) without blocking AR render loop
        if (nowMs - lastFrameIngestMs < 190L) return
        if (!ingestBusy.compareAndSet(false, true)) return
        lastFrameIngestMs = nowMs

        // CRITICAL: Copy native ARCore depth + camera buffers & intrinsics SYNCHRONOUSLY on the
        // ARCore frame thread and close native Images IMMEDIATELY so background threads NEVER
        // access expired/closed ARCore handles!
        val capturePhoto = nowMs - lastPhotoCaptureMs >= 500L
        var depthImg: android.media.Image? = null
        var camImg: android.media.Image? = null
        val capturedPacket = try {
            depthImg = try {
                frame.acquireDepthImage16Bits()
            } catch (_: Throwable) {
                try {
                    frame.acquireRawDepthImage16Bits()
                } catch (_: Throwable) {
                    null
                }
            }
            camImg = try {
                frame.acquireCameraImage()
            } catch (_: Throwable) {
                null
            }
            com.example.spatial.MonocularMvsDepthEstimator.capturePacketOnArThread(
                depthImage = depthImg,
                cameraImage = camImg,
                cameraPose = camera.pose,
                intrinsics = camera.imageIntrinsics,
                timestampNs = frame.timestamp,
                capturePhoto = capturePhoto
            )
        } catch (t: Throwable) {
            Log.w(SCANNER_TAG, "ARCore packet capture skipped", t)
            null
        } finally {
            try { depthImg?.close() } catch (_: Throwable) {}
            try { camImg?.close() } catch (_: Throwable) {}
        }

        if (capturedPacket == null) {
            ingestBusy.set(false)
            return
        }

        if (capturedPacket.photo != null) lastPhotoCaptureMs = nowMs
        frameIngestJob = viewModelScope.launch(Dispatchers.Default) {
            try {
                val res = accumulator.ingestCapturedArPacket(capturedPacket)
                val updatedHealth = if (res.meanLuma != null && res.meanLuma < 28f) {
                    TrackingHealth.LOW_LIGHT
                } else {
                    health
                }
                _uiState.update {
                    it.copy(
                        trackingHealth = updatedHealth,
                        depthSourceMode = res.depthSource,
                        roomCoverage = res.coverage,
                        pointCount = accumulator.pointCount(),
                        triangleCount = accumulator.triangleCount(),
                        keyframeCount = accumulator.keyframeCount(),
                        photoCount = accumulator.photoCount(),
                        poseCount = accumulator.poseCount(),
                        liveMesh = accumulator.snapshotLiveMesh()
                    )
                }
            } catch (e: Throwable) {
                Log.w(SCANNER_TAG, "Hybrid TSDF packet ingest skipped", e)
            } finally {
                ingestBusy.set(false)
            }
        }
    }

    /**
     * Live CameraX + Gyro/IMU real-room frame handler (used automatically on Android devices
     * without Google Play Services for AR). Feeds real camera frames & high-res [RoomPhoto]s
     * straight into Multi-View SGM + TSDF + Marching Cubes + [RoomPhotoBaker].
     */
    fun onCameraXImuFrame(
        packet: com.example.spatial.CapturedArFramePacket,
        pose: CameraXImuTracker.LivePoseSnapshot,
        viewportWidth: Float,
        viewportHeight: Float
    ) {
        if (_uiState.value.captureMode != CaptureMode.CAMERAX_IMU_MVS) return
        val nowMs = System.currentTimeMillis()
        latestCamToWorld = pose.camToWorld
        val camPos = Vec3(pose.tx, pose.ty, pose.tz)

        val health = when {
            !pose.sensorReady -> TrackingHealth.INITIALIZING
            packet.meanLuma < 26f -> TrackingHealth.LOW_LIGHT
            pose.angularSpeedRadPerSec > 1.75f -> TrackingHealth.MOVE_SLOWLY
            else -> TrackingHealth.OPTIMAL
        }

        _uiState.update {
            it.copy(
                trackingHealth = health,
                depthSourceMode = DepthSourceMode.CAMERAX_IMU_MVS,
                cameraViewMatrix = pose.worldToCam,
                cameraProjMatrix = pose.projMatrix,
                cameraPos = camPos
            )
        }

        // Opt-in object detection on CameraX frames if user explicitly turned Detect ON
        if (_uiState.value.detectObjectsEnabled && (pendingDeepVision || nowMs - lastMlKitMs >= 1300L)) {
            val photoSrc = packet.photo
            if (photoSrc != null) {
                val bmp = Bitmap.createBitmap(photoSrc.pixels, photoSrc.width, photoSrc.height, Bitmap.Config.ARGB_8888)
                handleOptInVisionBitmap(
                    bmp = bmp,
                    planes = _uiState.value.detectedPlanes,
                    camPos = camPos,
                    camForward = pose.forward,
                    camRight = pose.right,
                    camUp = pose.up,
                    viewportWidth = viewportWidth,
                    viewportHeight = viewportHeight,
                    nowMs = nowMs
                )
            }
        }

        if (_uiState.value.capturePhase != CapturePhase.SCANNING) return
        if (nowMs - lastFrameIngestMs < 180L) return
        if (!ingestBusy.compareAndSet(false, true)) return
        lastFrameIngestMs = nowMs
        if (packet.photo != null) lastPhotoCaptureMs = nowMs

        frameIngestJob = viewModelScope.launch(Dispatchers.Default) {
            try {
                val res = accumulator.ingestCameraXImuPacket(packet)
                _uiState.update {
                    it.copy(
                        trackingHealth = if (res.meanLuma != null && res.meanLuma < 26f) TrackingHealth.LOW_LIGHT else health,
                        depthSourceMode = DepthSourceMode.CAMERAX_IMU_MVS,
                        roomCoverage = res.coverage,
                        pointCount = accumulator.pointCount(),
                        triangleCount = accumulator.triangleCount(),
                        keyframeCount = accumulator.keyframeCount(),
                        photoCount = accumulator.photoCount(),
                        poseCount = accumulator.poseCount(),
                        liveMesh = accumulator.snapshotLiveMesh()
                    )
                }
            } catch (e: Throwable) {
                Log.w(SCANNER_TAG, "CameraX+IMU TSDF packet ingest skipped", e)
            } finally {
                ingestBusy.set(false)
            }
        }
    }

    fun shouldCaptureCameraXPhoto(): Boolean {
        return System.currentTimeMillis() - lastPhotoCaptureMs >= 300L
    }

    private fun handleOptInVisionBitmap(
        bmp: Bitmap,
        planes: List<DetectedPlane3D>,
        camPos: Vec3,
        camForward: Vec3,
        camRight: Vec3,
        camUp: Vec3,
        viewportWidth: Float,
        viewportHeight: Float,
        nowMs: Long
    ) {
        if (pendingDeepVision) {
            pendingDeepVision = false
            deepVisionJob?.cancel()
            deepVisionJob = viewModelScope.launch {
                try {
                    val result = withContext(Dispatchers.IO) {
                        hybridVisionPipeline.identifyDeepSemanticObjects(bmp)
                    }
                    result.onSuccess { boxes ->
                        val mapped = boxes.map { b ->
                            ArProjectionUtils.unprojectBoxTo3D(
                                box = b,
                                frame = null,
                                viewportWidth = viewportWidth,
                                viewportHeight = viewportHeight,
                                detectedPlanes = planes,
                                cameraPos = camPos,
                                cameraForward = camForward,
                                cameraRight = camRight,
                                cameraUp = camUp
                            )
                        }
                        _uiState.update { cur ->
                            cur.copy(
                                isRunningDeepVision = false,
                                detectedObjects = ArProjectionUtils.mergeSemanticObjects(cur.detectedObjects, mapped),
                                statusNotice = if (mapped.isEmpty()) "No objects recognized — aim at desk or door"
                                else "Tagged ${mapped.size} objects"
                            )
                        }
                    }.onFailure { err ->
                        _uiState.update {
                            it.copy(
                                isRunningDeepVision = false,
                                statusNotice = err.localizedMessage ?: "Vision pass failed"
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } finally {
                    bmp.recycle()
                }
            }
            return
        }

        if (nowMs - lastMlKitMs >= 1300L && mlKitBusy.compareAndSet(false, true)) {
            lastMlKitMs = nowMs
            viewModelScope.launch {
                try {
                    val boxes = withContext(Dispatchers.Default) {
                        hybridVisionPipeline.detectFastOnDevice(bmp)
                    }
                    if (boxes.isNotEmpty() && _uiState.value.detectObjectsEnabled) {
                        val objs = boxes.map { b ->
                            ArProjectionUtils.unprojectBoxTo3D(
                                box = b,
                                frame = null,
                                viewportWidth = viewportWidth,
                                viewportHeight = viewportHeight,
                                detectedPlanes = planes,
                                cameraPos = camPos,
                                cameraForward = camForward,
                                cameraRight = camRight,
                                cameraUp = camUp
                            )
                        }
                        _uiState.update { cur ->
                            cur.copy(
                                detectedObjects = ArProjectionUtils.mergeSemanticObjects(cur.detectedObjects, objs)
                            )
                        }
                    }
                } finally {
                    bmp.recycle()
                    mlKitBusy.set(false)
                }
            }
        } else {
            bmp.recycle()
        }
    }

    private fun handleOptInVision(
        frame: Frame,
        planes: List<DetectedPlane3D>,
        camPos: Vec3,
        camForward: Vec3,
        camRight: Vec3,
        camUp: Vec3,
        viewportWidth: Float,
        viewportHeight: Float,
        nowMs: Long
    ) {
        if (pendingDeepVision) {
            pendingDeepVision = false
            val bmp = acquireBitmap(frame, maxDim = 640)
            if (bmp == null) {
                _uiState.update {
                    it.copy(isRunningDeepVision = false, statusNotice = "Frame busy — tap Identify again")
                }
            } else {
                deepVisionJob?.cancel()
                deepVisionJob = viewModelScope.launch {
                    try {
                        val result = withContext(Dispatchers.IO) {
                            hybridVisionPipeline.identifyDeepSemanticObjects(bmp)
                        }
                        result.onSuccess { boxes ->
                            val mapped = boxes.map { b ->
                                ArProjectionUtils.unprojectBoxTo3D(
                                    box = b,
                                    frame = null,
                                    viewportWidth = viewportWidth,
                                    viewportHeight = viewportHeight,
                                    detectedPlanes = planes,
                                    cameraPos = camPos,
                                    cameraForward = camForward,
                                    cameraRight = camRight,
                                    cameraUp = camUp
                                )
                            }
                            _uiState.update { cur ->
                                cur.copy(
                                    isRunningDeepVision = false,
                                    detectedObjects = ArProjectionUtils.mergeSemanticObjects(cur.detectedObjects, mapped),
                                    statusNotice = if (mapped.isEmpty()) "No objects recognized — aim at desk or door"
                                    else "Tagged ${mapped.size} objects"
                                )
                            }
                        }.onFailure { err ->
                            Log.w(SCANNER_TAG, "Gemini Vision failed", err)
                            _uiState.update {
                                it.copy(
                                    isRunningDeepVision = false,
                                    statusNotice = err.localizedMessage ?: "Vision pass failed"
                                )
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } finally {
                        bmp.recycle()
                    }
                }
            }
            return
        }

        if (nowMs - lastMlKitMs >= 1100L && mlKitBusy.compareAndSet(false, true)) {
            lastMlKitMs = nowMs
            val bmp = acquireBitmap(frame, maxDim = 440)
            if (bmp == null) {
                mlKitBusy.set(false)
                return
            }
            viewModelScope.launch {
                try {
                    val boxes = withContext(Dispatchers.Default) {
                        hybridVisionPipeline.detectFastOnDevice(bmp)
                    }
                    if (boxes.isNotEmpty() && _uiState.value.detectObjectsEnabled) {
                        val objs = boxes.map { b ->
                            ArProjectionUtils.unprojectBoxTo3D(
                                box = b,
                                frame = null,
                                viewportWidth = viewportWidth,
                                viewportHeight = viewportHeight,
                                detectedPlanes = planes,
                                cameraPos = camPos,
                                cameraForward = camForward,
                                cameraRight = camRight,
                                cameraUp = camUp
                            )
                        }
                        _uiState.update { cur ->
                            cur.copy(
                                detectedObjects = ArProjectionUtils.mergeSemanticObjects(cur.detectedObjects, objs)
                            )
                        }
                    }
                } finally {
                    bmp.recycle()
                    mlKitBusy.set(false)
                }
            }
        }
    }

    private fun acquireBitmap(frame: Frame, maxDim: Int): Bitmap? {
        var img: android.media.Image? = null
        return try {
            img = frame.acquireCameraImage()
            ArProjectionUtils.yuvImageToBitmap(img, maxDim = maxDim, rotationDegrees = 90)
        } catch (_: Throwable) {
            null
        } finally {
            img?.close()
        }
    }

    fun finishAndBuild3D(roomTitle: String) {
        timerJob?.cancel()
        simulatorJob?.cancel()
        deepVisionJob?.cancel()

        val cleanTitle = roomTitle.trim().ifBlank { "Room Scan" }.take(120)
        _uiState.update {
            it.copy(
                capturePhase = CapturePhase.BUILDING,
                buildProgressLabel = "Preparing TSDF volume…",
                errorMessage = null
            )
        }

        viewModelScope.launch {
            try {
                frameIngestJob?.join()
                if (accumulator.triangleCount() < 120 && _uiState.value.captureMode == CaptureMode.SIMULATION_FALLBACK) {
                    withContext(Dispatchers.Default) {
                        for (s in 0 until 32) {
                            accumulator.ingestSimulatedRoomSweep(simStepIndex++, roomVariant)
                        }
                    }
                }

                if (accumulator.pointCount() < 16) {
                    _uiState.update {
                        it.copy(
                            capturePhase = CapturePhase.PAUSED,
                            errorMessage = "Not enough surface geometry captured yet — pan slowly over your floor and walls before tapping Build 3D."
                        )
                    }
                    return@launch
                }

                val scanId = "scan_${UUID.randomUUID().toString().replace("-", "").take(12)}"
                val buildResult = withContext(Dispatchers.Default) {
                    accumulator.buildModelAndExport(
                        outputDir = scanRepository.getScansDirectory(),
                        scanId = scanId,
                        // Complete floor/wall seams cleanly for Demo Room and CameraX+IMU scans;
                        // preserve exact ARCore boundaries when full ARCore depth/planes exist.
                        completeRoom = _uiState.value.captureMode != CaptureMode.ARCORE_DEPTH,
                        onProgress = { stage ->
                            _uiState.update { it.copy(buildProgressLabel = stage) }
                        }
                    )
                }

                val nowMs = System.currentTimeMillis()
                val entity = ScanEntity(
                    id = scanId,
                    userId = userId,
                    title = cleanTitle,
                    createdAtEpochMs = nowMs,
                    updatedAtEpochMs = nowMs,
                    pointCount = buildResult.pointCount,
                    triangleCount = buildResult.triangleCount,
                    voxelSizeMeters = accumulator.voxelSizeMeters,
                    widthMeters = buildResult.bounds.width,
                    depthMeters = buildResult.bounds.depth,
                    heightMeters = buildResult.bounds.height,
                    plyFilePath = buildResult.plyFile.absolutePath,
                    glbFilePath = buildResult.glbFile?.absolutePath,
                    posesJsonPath = buildResult.posesFile.absolutePath,
                    thumbnailPath = buildResult.thumbnailFile.absolutePath,
                    captureMode = _uiState.value.captureMode.name,
                    aiSummary = _uiState.value.geminiAudit?.verdictSummary,
                    cloudSynced = false
                )

                scanRepository.saveNewScan(entity)

                val taggedObjects = _uiState.value.detectedObjects
                if (_uiState.value.detectObjectsEnabled && taggedObjects.isNotEmpty()) {
                    scanRepository.saveSemanticObjects(scanId, taggedObjects)
                }

                // Persist any live CameraX/ARCore Distance & Height measurements onto the 3D scan!
                val recordedMeasures = _uiState.value.liveMeasurements
                for (m in recordedMeasures) {
                    val savedLabel = if (m.isHeight) "${m.label} (H)" else m.label
                    scanRepository.saveMeasurement(
                        scanId = scanId,
                        label = savedLabel,
                        start = m.start,
                        end = m.end
                    )
                }

                _uiState.update {
                    it.copy(
                        capturePhase = CapturePhase.SAVED,
                        pointCount = buildResult.pointCount,
                        triangleCount = buildResult.triangleCount,
                        savedScanId = scanId
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        capturePhase = CapturePhase.ERROR,
                        errorMessage = e.localizedMessage ?: "Failed to build watertight 3D mesh."
                    )
                }
            }
        }
    }

    private fun startTimerLoop() {
        timerJob?.cancel()
        timerJob = viewModelScope.launch {
            while (isActive) {
                delay(1000L)
                _uiState.update { it.copy(elapsedSeconds = it.elapsedSeconds + 1) }
            }
        }
    }

    private fun startSimulationSweepLoop() {
        simulatorJob?.cancel()
        simulatorJob = viewModelScope.launch {
            while (isActive) {
                val cov = withContext(Dispatchers.Default) {
                    accumulator.ingestSimulatedRoomSweep(simStepIndex++, roomVariant)
                }
                val angleRad = ((simStepIndex * 8.0f) % 360f) * (PI.toFloat() / 180f)
                _uiState.update {
                    it.copy(
                        trackingHealth = TrackingHealth.SIMULATION_FALLBACK,
                        depthSourceMode = DepthSourceMode.SIMULATION,
                        roomCoverage = cov,
                        pointCount = accumulator.pointCount(),
                        triangleCount = accumulator.triangleCount(),
                        keyframeCount = simStepIndex,
                        photoCount = accumulator.photoCount(),
                        poseCount = accumulator.poseCount(),
                        sweepAngleRad = angleRad,
                        liveMesh = accumulator.snapshotLiveMesh()
                    )
                }
                delay(160L)
            }
        }
    }

    override fun onCleared() {
        timerJob?.cancel()
        simulatorJob?.cancel()
        deepVisionJob?.cancel()
        geminiAuditJob?.cancel()
        hybridVisionPipeline.close()
        super.onCleared()
    }
}
