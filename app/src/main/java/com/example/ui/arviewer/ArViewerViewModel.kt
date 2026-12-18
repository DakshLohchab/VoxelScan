package com.example.ui.arviewer

import android.graphics.Bitmap
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.ScanRepository
import com.example.data.local.ScanEntity
import com.example.spatial.CaptureMode
import com.example.spatial.DetectedPlane3D
import com.example.spatial.PlaneRole
import com.example.spatial.PlyParser
import com.example.spatial.ReconstructedModel
import com.example.spatial.SemanticObject3D
import com.example.spatial.TrackingHealth
import com.example.spatial.Vec3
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

private const val AR_TAG = "ArViewerViewModel"

data class ArViewerUiState(
    val captureMode: CaptureMode = CaptureMode.ARCORE_DEPTH,
    val trackingHealth: TrackingHealth = TrackingHealth.INITIALIZING,
    // Strictly opt-in: OFF by default per user preference
    val detectObjectsEnabled: Boolean = false,
    val isRunningDeepVision: Boolean = false,
    val detectedPlanes: List<DetectedPlane3D> = emptyList(),
    val semanticObjects: List<SemanticObject3D> = emptyList(),
    val activeWayfindingTargetId: String? = null,
    val placedAnchorLabels: List<String> = emptyList(),
    val loadedScan: ScanEntity? = null,
    val loadedModel: ReconstructedModel? = null,
    val cameraViewMatrix: FloatArray? = null,
    val cameraProjMatrix: FloatArray? = null,
    val cameraPos: Vec3 = Vec3(0f, 1.35f, 1.8f),
    val cameraForward: Vec3 = Vec3(0f, 0f, -1f),
    val cameraRight: Vec3 = Vec3(1f, 0f, 0f),
    val cameraUp: Vec3 = Vec3(0f, 1f, 0f),
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val arSessionError: String? = null,
    val arRetryCounter: Int = 0
)

class ArViewerViewModel(
    private val userId: String,
    private val scanId: String?,
    private val arCoreSupported: Boolean,
    private val scanRepository: ScanRepository,
    private val hybridVisionPipeline: HybridVisionPipeline = HybridVisionPipeline()
) : ViewModel() {

    private val effectiveScanId: String? = scanId?.takeIf { it.isNotBlank() && it != "live" }

    private val _uiState = MutableStateFlow(
        ArViewerUiState(
            captureMode = if (arCoreSupported) CaptureMode.ARCORE_DEPTH else CaptureMode.CAMERAX_IMU_MVS,
            trackingHealth = if (arCoreSupported) TrackingHealth.INITIALIZING else TrackingHealth.OPTIMAL,
            arSessionError = null,
            statusMessage = if (arCoreSupported) null else "Live Camera + Gyro AR mode active"
        )
    )
    val uiState: StateFlow<ArViewerUiState> = _uiState.asStateFlow()

    private val mlKitBusy = AtomicBoolean(false)
    private var lastMlKitRunMs = 0L
    private var lastPlaneExtractMs = 0L
    private var deepVisionJob: Job? = null

    @Volatile
    private var pendingDeepVisionCapture = false

    init {
        if (effectiveScanId != null) {
            loadSavedScanContext(effectiveScanId)
        }
    }

    private fun loadSavedScanContext(targetScanId: String) {
        viewModelScope.launch {
            scanRepository.observeLocalScanById(targetScanId, userId).collect { entity ->
                _uiState.update { it.copy(loadedScan = entity) }
                if (entity != null && _uiState.value.loadedModel == null) {
                    val plyFile = File(entity.plyFilePath)
                    if (plyFile.exists()) {
                        val parsed = withContext(Dispatchers.Default) {
                            PlyParser.parseFile(plyFile)
                        }
                        _uiState.update { it.copy(loadedModel = parsed) }
                    }
                }
            }
        }
        viewModelScope.launch {
            scanRepository.observeLocalSemanticObjects(targetScanId, userId).collect { savedObjs ->
                if (savedObjs.isNotEmpty()) {
                    _uiState.update { current ->
                        current.copy(
                            semanticObjects = ArProjectionUtils.mergeSemanticObjects(
                                current.semanticObjects,
                                savedObjs
                            )
                        )
                    }
                }
            }
        }
        viewModelScope.launch {
            scanRepository.observeAndSyncCloudSemanticObjects(userId, targetScanId)
                .catch { /* logged in repo */ }
                .collect { }
        }
    }

    fun onArSessionFailed(reason: String) {
        Log.w(AR_TAG, "ARSceneView unavailable ($reason) — switching to CameraX + Gyro AR preview")
        _uiState.update {
            it.copy(
                captureMode = CaptureMode.CAMERAX_IMU_MVS,
                arSessionError = null,
                trackingHealth = TrackingHealth.OPTIMAL,
                statusMessage = "Using Camera + Gyro AR preview (ARCore not required)"
            )
        }
    }

    fun onImuPoseUpdate(pose: com.example.spatial.CameraXImuTracker.LivePoseSnapshot) {
        if (_uiState.value.captureMode != CaptureMode.CAMERAX_IMU_MVS) return
        _uiState.update {
            it.copy(
                trackingHealth = if (pose.sensorReady) TrackingHealth.OPTIMAL else TrackingHealth.INITIALIZING,
                cameraViewMatrix = pose.worldToCam,
                cameraProjMatrix = pose.projMatrix,
                cameraPos = Vec3(pose.tx, pose.ty, pose.tz),
                cameraForward = pose.forward,
                cameraRight = pose.right,
                cameraUp = pose.up
            )
        }
    }

    fun retryArSession() {
        _uiState.update {
            it.copy(
                captureMode = CaptureMode.ARCORE_DEPTH,
                trackingHealth = TrackingHealth.INITIALIZING,
                arSessionError = null,
                errorMessage = null,
                arRetryCounter = it.arRetryCounter + 1,
                statusMessage = "Retrying ARCore camera session…"
            )
        }
    }

    fun switchToSimulationFallback() {
        _uiState.update {
            it.copy(
                captureMode = CaptureMode.SIMULATION_FALLBACK,
                trackingHealth = TrackingHealth.SIMULATION_FALLBACK,
                arSessionError = null
            )
        }
    }

    /**
     * Strictly opt-in object detection switch.
     * When OFF: zero CV runs and semantic labels/boxes are hidden.
     * When ON: activates on-device ML Kit tracking + enables free-tier Gemini Vision identify button.
     */
    fun toggleDetectObjects() {
        val turningOn = !_uiState.value.detectObjectsEnabled
        if (!turningOn) {
            deepVisionJob?.cancel()
            pendingDeepVisionCapture = false
            _uiState.update {
                it.copy(
                    detectObjectsEnabled = false,
                    isRunningDeepVision = false,
                    activeWayfindingTargetId = null,
                    statusMessage = "Object detection off — showing clean AR surfaces"
                )
            }
        } else {
            _uiState.update { current ->
                val seededObjects = if (
                    current.captureMode == CaptureMode.SIMULATION_FALLBACK &&
                    current.semanticObjects.isEmpty()
                ) {
                    ArProjectionUtils.simulatedSemanticObjects()
                } else {
                    current.semanticObjects
                }
                current.copy(
                    detectObjectsEnabled = true,
                    semanticObjects = seededObjects,
                    statusMessage = when (current.captureMode) {
                        CaptureMode.ARCORE_DEPTH ->
                            "Live ML Kit tracking ON — tap Identify for desks, items & exit"
                        CaptureMode.CAMERAX_IMU_MVS ->
                            "Camera + Gyro overlay ON — switch to ARCore or Demo to identify live objects"
                        CaptureMode.SIMULATION_FALLBACK ->
                            "Simulation objects enabled — select any item or Room Exit to wayfind"
                    }
                )
            }
        }
    }

    /**
     * Triggers an on-demand free-tier Gemini Vision semantic pass on the next live AR camera frame
     * (or populates studio objects in simulation fallback mode).
     */
    fun triggerDeepVisionIdentify() {
        if (!_uiState.value.detectObjectsEnabled) {
            _uiState.update { it.copy(detectObjectsEnabled = true) }
        }
        if (_uiState.value.captureMode == CaptureMode.SIMULATION_FALLBACK) {
            val simObjs = ArProjectionUtils.simulatedSemanticObjects()
            _uiState.update {
                it.copy(
                    semanticObjects = ArProjectionUtils.mergeSemanticObjects(it.semanticObjects, simObjs),
                    statusMessage = "Identified desk, monitor, pencil box & room exit (Simulation)"
                )
            }
            persistObjectsIfBound()
            return
        }
        if (_uiState.value.captureMode == CaptureMode.CAMERAX_IMU_MVS) {
            _uiState.update {
                it.copy(
                    isRunningDeepVision = false,
                    errorMessage = null,
                    statusMessage = "Deep Gemini Vision identify requires ARCore camera frames or Demo mode."
                )
            }
            return
        }
        if (_uiState.value.isRunningDeepVision) return
        pendingDeepVisionCapture = true
        _uiState.update {
            it.copy(
                isRunningDeepVision = true,
                errorMessage = null,
                statusMessage = "Analyzing room surfaces, desk items & exit (Free Gemini Vision)…"
            )
        }
    }

    fun selectWayfindingTarget(objectId: String?) {
        _uiState.update { current ->
            val nextId = if (current.activeWayfindingTargetId == objectId) null else objectId
            val targetName = current.semanticObjects.firstOrNull { it.id == nextId }?.label
            current.copy(
                activeWayfindingTargetId = nextId,
                statusMessage = if (targetName != null) "Wayfinding locked: $targetName" else null
            )
        }
    }

    fun recordPlacedAnchor(label: String) {
        _uiState.update {
            it.copy(
                placedAnchorLabels = it.placedAnchorLabels + label,
                statusMessage = "Placed in AR: $label"
            )
        }
    }

    fun clearPlacedAnchors() {
        _uiState.update {
            it.copy(
                placedAnchorLabels = emptyList(),
                statusMessage = "Cleared placed AR objects"
            )
        }
    }

    fun clearStatusMessage() {
        _uiState.update { it.copy(statusMessage = null, errorMessage = null) }
    }

    /**
     * Called on each ARCore frame from ARSceneView.
     * Extracts real camera projection matrices, tracked Plane polygons, and (only when opted-in)
     * feeds throttled frames to ML Kit and on-demand free-tier Gemini Vision.
     */
    fun onArFrame(
        session: Session,
        frame: Frame,
        viewportWidth: Float,
        viewportHeight: Float
    ) {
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
        val xAxis = pose.xAxis
        val yAxis = pose.yAxis
        val zAxis = pose.zAxis
        val camRight = Vec3(xAxis[0], xAxis[1], xAxis[2]).normalized()
        val camUp = Vec3(yAxis[0], yAxis[1], yAxis[2]).normalized()
        val camForward = Vec3(-zAxis[0], -zAxis[1], -zAxis[2]).normalized()

        val nowMs = System.currentTimeMillis()
        val planes = if (camera.trackingState == TrackingState.TRACKING && nowMs - lastPlaneExtractMs >= 220L) {
            lastPlaneExtractMs = nowMs
            extractDetectedPlanes(session, camPos.y)
        } else {
            _uiState.value.detectedPlanes
        }

        _uiState.update {
            it.copy(
                trackingHealth = health,
                detectedPlanes = planes,
                cameraViewMatrix = viewMatrix,
                cameraProjMatrix = projMatrix,
                cameraPos = camPos,
                cameraForward = camForward,
                cameraRight = camRight,
                cameraUp = camUp
            )
        }

        if (camera.trackingState != TrackingState.TRACKING) return

        // Strictly opt-in CV execution
        if (!_uiState.value.detectObjectsEnabled) return

        // 1. On-demand free-tier Gemini Vision deep identification
        if (pendingDeepVisionCapture) {
            pendingDeepVisionCapture = false
            val bitmap = acquireScaledCameraBitmap(frame, maxDim = 640)
            if (bitmap == null) {
                _uiState.update {
                    it.copy(
                        isRunningDeepVision = false,
                        errorMessage = "Camera frame busy — tap Identify again"
                    )
                }
            } else {
                runDeepVisionAsync(
                    bitmap = bitmap,
                    planesSnapshot = planes,
                    camPos = camPos,
                    camForward = camForward,
                    camRight = camRight,
                    camUp = camUp,
                    viewportWidth = viewportWidth,
                    viewportHeight = viewportHeight
                )
            }
            return
        }

        // 2. Throttled on-device free ML Kit Object Detection (~1.1 Hz)
        if (nowMs - lastMlKitRunMs >= 900L && mlKitBusy.compareAndSet(false, true)) {
            lastMlKitRunMs = nowMs
            val bitmap = acquireScaledCameraBitmap(frame, maxDim = 480)
            if (bitmap == null) {
                mlKitBusy.set(false)
                return
            }
            viewModelScope.launch {
                try {
                    val boxes = withContext(Dispatchers.Default) {
                        hybridVisionPipeline.detectFastOnDevice(bitmap)
                    }
                    if (boxes.isNotEmpty() && _uiState.value.detectObjectsEnabled) {
                        val objs3D = boxes.map { box ->
                            ArProjectionUtils.unprojectBoxTo3D(
                                box = box,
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
                        _uiState.update { current ->
                            current.copy(
                                semanticObjects = ArProjectionUtils.mergeSemanticObjects(
                                    current.semanticObjects,
                                    objs3D
                                )
                            )
                        }
                    }
                } finally {
                    bitmap.recycle()
                    mlKitBusy.set(false)
                }
            }
        }
    }

    private fun runDeepVisionAsync(
        bitmap: Bitmap,
        planesSnapshot: List<DetectedPlane3D>,
        camPos: Vec3,
        camForward: Vec3,
        camRight: Vec3,
        camUp: Vec3,
        viewportWidth: Float,
        viewportHeight: Float
    ) {
        deepVisionJob?.cancel()
        deepVisionJob = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    hybridVisionPipeline.identifyDeepSemanticObjects(bitmap)
                }
                result.onSuccess { boxes ->
                    val mapped = boxes.map { box ->
                        ArProjectionUtils.unprojectBoxTo3D(
                            box = box,
                            frame = null,
                            viewportWidth = viewportWidth,
                            viewportHeight = viewportHeight,
                            detectedPlanes = planesSnapshot,
                            cameraPos = camPos,
                            cameraForward = camForward,
                            cameraRight = camRight,
                            cameraUp = camUp
                        )
                    }
                    val exitFound = mapped.firstOrNull { it.isExit }
                    _uiState.update { current ->
                        val merged = ArProjectionUtils.mergeSemanticObjects(current.semanticObjects, mapped)
                        current.copy(
                            isRunningDeepVision = false,
                            semanticObjects = merged,
                            activeWayfindingTargetId = current.activeWayfindingTargetId ?: exitFound?.id,
                            statusMessage = if (mapped.isEmpty()) {
                                "No distinct objects found — aim steadily at desk or doorway & retry"
                            } else {
                                val exitTag = if (exitFound != null) " (Exit found!)" else ""
                                "Identified ${mapped.size} objects$exitTag"
                            }
                        )
                    }
                    persistObjectsIfBound()
                }.onFailure { err ->
                    Log.e(AR_TAG, "Deep vision failed", err)
                    _uiState.update {
                        it.copy(
                            isRunningDeepVision = false,
                            errorMessage = err.localizedMessage ?: "Vision identification failed"
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                bitmap.recycle()
            }
        }
    }

    private fun persistObjectsIfBound() {
        val targetScanId = effectiveScanId ?: return
        val objects = _uiState.value.semanticObjects
        if (objects.isEmpty()) return
        viewModelScope.launch {
            scanRepository.saveSemanticObjects(targetScanId, objects)
        }
    }

    private fun acquireScaledCameraBitmap(frame: Frame, maxDim: Int): Bitmap? {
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

    private fun extractDetectedPlanes(session: Session, cameraY: Float): List<DetectedPlane3D> {
        val tracked = try {
            session.getAllTrackables(Plane::class.java)
                .filter { it.trackingState == TrackingState.TRACKING && it.subsumedBy == null }
        } catch (_: Throwable) {
            return emptyList()
        }

        val lowestHorizontalY = tracked
            .filter { it.type == Plane.Type.HORIZONTAL_UPWARD_FACING }
            .minOfOrNull { it.centerPose.ty() } ?: (cameraY - 1.3f)

        val result = ArrayList<DetectedPlane3D>(tracked.size)
        for (plane in tracked) {
            val pose = plane.centerPose
            val role = when (plane.type) {
                Plane.Type.VERTICAL -> PlaneRole.WALL
                Plane.Type.HORIZONTAL_DOWNWARD_FACING -> PlaneRole.CEILING
                Plane.Type.HORIZONTAL_UPWARD_FACING -> {
                    if (pose.ty() - lowestHorizontalY > 0.32f) PlaneRole.TABLE_SURFACE else PlaneRole.FLOOR
                }
            }
            val polyBuf = plane.polygon ?: continue
            polyBuf.rewind()
            val vertexCount = polyBuf.limit() / 2
            if (vertexCount < 3) continue

            val worldPoly = ArrayList<Vec3>(vertexCount)
            val localPt = FloatArray(3)
            val worldPt = FloatArray(3)
            for (i in 0 until vertexCount) {
                localPt[0] = polyBuf.get(i * 2)
                localPt[1] = 0f
                localPt[2] = polyBuf.get(i * 2 + 1)
                pose.transformPoint(localPt, 0, worldPt, 0)
                worldPoly.add(Vec3(worldPt[0], worldPt[1], worldPt[2]))
            }
            result.add(
                DetectedPlane3D(
                    id = "plane_${plane.hashCode()}",
                    role = role,
                    center = Vec3(pose.tx(), pose.ty(), pose.tz()),
                    extentX = plane.extentX,
                    extentZ = plane.extentZ,
                    polygonWorld = worldPoly
                )
            )
        }
        return result
    }

    override fun onCleared() {
        deepVisionJob?.cancel()
        hybridVisionPipeline.close()
        super.onCleared()
    }
}
