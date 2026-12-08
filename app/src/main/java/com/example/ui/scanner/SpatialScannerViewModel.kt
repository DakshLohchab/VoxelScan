package com.example.ui.scanner

import android.graphics.Bitmap
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.ScanRepository
import com.example.data.local.ScanEntity
import com.example.spatial.CaptureMode
import com.example.spatial.DepthSourceMode
import com.example.spatial.DetectedPlane3D
import com.example.spatial.GpuMeshSnapshot
import com.example.spatial.LiveMeshOverlayMode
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
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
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
    val poseCount: Int = 0,
    val elapsedSeconds: Int = 0,
    val voxelSizeCm: Int = 4,
    val sweepAngleRad: Float = 0f,
    val liveMesh: GpuMeshSnapshot = GpuMeshSnapshot.EMPTY,
    val liveMeshOverlayMode: LiveMeshOverlayMode = LiveMeshOverlayMode.SHADED,
    val detectedPlanes: List<DetectedPlane3D> = emptyList(),
    val cameraViewMatrix: FloatArray? = null,
    val cameraProjMatrix: FloatArray? = null,
    val cameraPos: Vec3 = Vec3(0f, 1.35f, 1.8f),
    // Strictly opt-in: OFF by default per user preference
    val detectObjectsEnabled: Boolean = false,
    val isRunningDeepVision: Boolean = false,
    val detectedObjects: List<SemanticObject3D> = emptyList(),
    val statusNotice: String? = null,
    val savedScanId: String? = null,
    val errorMessage: String? = null
)

class SpatialScannerViewModel(
    private val userId: String,
    private val arCoreSupported: Boolean,
    private val scanRepository: ScanRepository,
    private val hybridVisionPipeline: HybridVisionPipeline = HybridVisionPipeline()
) : ViewModel() {

    // Balanced 4 cm TSDF + Incremental Marching Cubes engine (confirmed by user)
    private val accumulator = VoxelPointCloudAccumulator(
        voxelSizeMeters = 0.04f,
        truncationMeters = 0.12f
    )

    private val _uiState = MutableStateFlow(
        ScannerUiState(
            captureMode = if (arCoreSupported) CaptureMode.ARCORE_DEPTH else CaptureMode.SIMULATION_FALLBACK,
            depthSourceMode = if (arCoreSupported) DepthSourceMode.ARCORE_DEPTH else DepthSourceMode.SIMULATION,
            trackingHealth = if (arCoreSupported) TrackingHealth.INITIALIZING else TrackingHealth.SIMULATION_FALLBACK
        )
    )
    val uiState: StateFlow<ScannerUiState> = _uiState.asStateFlow()

    private var lastFrameIngestMs = 0L
    private var lastPlaneSyncMs = 0L
    private var lastMlKitMs = 0L
    private val ingestBusy = AtomicBoolean(false)
    private val mlKitBusy = AtomicBoolean(false)

    @Volatile
    private var pendingDeepVision = false

    private var timerJob: Job? = null
    private var simulatorJob: Job? = null
    private var deepVisionJob: Job? = null
    private var simStepIndex = 0
    private val roomVariant = Random.nextInt(0, 4)

    fun startScan() {
        val current = _uiState.value
        if (current.capturePhase == CapturePhase.BUILDING || current.capturePhase == CapturePhase.SAVED) return

        if (current.capturePhase == CapturePhase.IDLE) {
            accumulator.clear()
            simStepIndex = 0
        }

        _uiState.update {
            it.copy(
                capturePhase = CapturePhase.SCANNING,
                liveMesh = accumulator.snapshotLiveMesh(),
                errorMessage = null,
                statusNotice = "4 cm TSDF Marching Cubes active — pan smoothly across surfaces"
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

    fun switchToSimulationFallback() {
        if (_uiState.value.captureMode == CaptureMode.SIMULATION_FALLBACK) return
        _uiState.update {
            it.copy(
                captureMode = CaptureMode.SIMULATION_FALLBACK,
                depthSourceMode = DepthSourceMode.SIMULATION,
                trackingHealth = TrackingHealth.SIMULATION_FALLBACK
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
     * Mobile3DRecon Real-Time Front-End -> Back-End Bridge:
     * 1. Extracts live 6DoF ARCore view & projection matrices every frame so the translucent
     *    OpenGL ES 3.0 mesh overlay locks tightly onto physical furniture and walls.
     * 2. Periodically reinforces ARCore horizontal/vertical planes into the TSDF volume.
     * 3. Dispatches keyframes (~4–5 Hz) to the background thread for Hybrid Depth
     *    (ARCore 16-bit Depth + Mobile3DRecon Multi-View SGM fallback + Edge-Guided Refinement)
     *    -> Scalable Hash TSDF + Dynamic Object Removal -> Incremental Marching Cubes!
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

        _uiState.update {
            it.copy(
                trackingHealth = health,
                detectedPlanes = updatedPlanes,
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
        // Target Mobile3DRecon back-end cadence (~4–5 keyframes/sec) without blocking AR render loop
        if (nowMs - lastFrameIngestMs < 200L) return
        if (!ingestBusy.compareAndSet(false, true)) return
        lastFrameIngestMs = nowMs

        val depthImg = try {
            frame.acquireDepthImage16Bits()
        } catch (_: Throwable) {
            try {
                frame.acquireRawDepthImage16Bits()
            } catch (_: Throwable) {
                null
            }
        }
        val camImg = try {
            frame.acquireCameraImage()
        } catch (_: Throwable) {
            null
        }

        if (depthImg == null && camImg == null) {
            ingestBusy.set(false)
            return
        }

        val framePose = camera.pose
        val intrinsics = camera.imageIntrinsics
        val frameTimestamp = frame.timestamp

        viewModelScope.launch(Dispatchers.Default) {
            try {
                val res = accumulator.ingestArCoreHybridFrame(
                    depthImage = depthImg,
                    cameraImage = camImg,
                    cameraPose = framePose,
                    intrinsics = intrinsics,
                    timestampNs = frameTimestamp
                )
                val updatedHealth = if (res.meanLuma != null && res.meanLuma < 30f) {
                    TrackingHealth.LOW_LIGHT
                } else {
                    health
                }
                _uiState.update {
                    it.copy(
                        trackingHealth = updatedHealth,
                        depthSourceMode = res.depthSource,
                        pointCount = accumulator.pointCount(),
                        triangleCount = accumulator.triangleCount(),
                        keyframeCount = accumulator.keyframeCount(),
                        poseCount = accumulator.poseCount(),
                        liveMesh = accumulator.snapshotLiveMesh()
                    )
                }
            } catch (e: Throwable) {
                Log.w(SCANNER_TAG, "Hybrid TSDF frame ingest skipped", e)
            } finally {
                try { depthImg?.close() } catch (_: Throwable) {}
                try { camImg?.close() } catch (_: Throwable) {}
                ingestBusy.set(false)
            }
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
        _uiState.update { it.copy(capturePhase = CapturePhase.BUILDING, errorMessage = null) }

        viewModelScope.launch {
            try {
                if (accumulator.triangleCount() < 120 && _uiState.value.captureMode == CaptureMode.SIMULATION_FALLBACK) {
                    withContext(Dispatchers.Default) {
                        for (s in 0 until 24) {
                            accumulator.ingestSimulatedRoomSweep(simStepIndex++, roomVariant)
                        }
                    }
                }

                val scanId = "scan_${UUID.randomUUID().toString().replace("-", "").take(12)}"
                val buildResult = withContext(Dispatchers.Default) {
                    accumulator.buildModelAndExport(
                        outputDir = scanRepository.getScansDirectory(),
                        scanId = scanId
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
                    aiSummary = null,
                    cloudSynced = false
                )

                scanRepository.saveNewScan(entity)

                val taggedObjects = _uiState.value.detectedObjects
                if (_uiState.value.detectObjectsEnabled && taggedObjects.isNotEmpty()) {
                    scanRepository.saveSemanticObjects(scanId, taggedObjects)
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
                withContext(Dispatchers.Default) {
                    accumulator.ingestSimulatedRoomSweep(simStepIndex++, roomVariant)
                }
                val angleRad = ((simStepIndex * 8.0f) % 360f) * (PI.toFloat() / 180f)
                _uiState.update {
                    it.copy(
                        trackingHealth = TrackingHealth.SIMULATION_FALLBACK,
                        depthSourceMode = DepthSourceMode.SIMULATION,
                        pointCount = accumulator.pointCount(),
                        triangleCount = accumulator.triangleCount(),
                        keyframeCount = simStepIndex,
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
        hybridVisionPipeline.close()
        super.onCleared()
    }
}
