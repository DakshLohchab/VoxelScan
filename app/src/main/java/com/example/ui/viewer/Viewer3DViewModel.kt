package com.example.ui.viewer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.SpatialAiInspectorRepository
import com.example.data.ScanRepository
import com.example.data.local.ScanEntity
import com.example.spatial.CameraControlMode
import com.example.spatial.GpuMeshSnapshot
import com.example.spatial.MeasurementPointPair
import com.example.spatial.MeshExporters
import com.example.spatial.PlyParser
import com.example.spatial.ReconstructedModel
import com.example.spatial.RenderMode
import com.example.spatial.SemanticObject3D
import com.example.spatial.Vec3
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private const val TAG = "Viewer3DViewModel"

enum class ExportFormat(val extension: String, val mimeType: String, val displayName: String) {
    GLB("glb", "model/gltf-binary", "Blender / glTF 2.0 (.glb)"),
    OBJ("obj", "text/plain", "Wavefront Mesh (.obj)"),
    PLY("ply", "application/octet-stream", "Stanford Mesh (.ply)")
}

sealed interface AiInspectorState {
    data object Idle : AiInspectorState
    data object Loading : AiInspectorState
    data class Streaming(val text: String) : AiInspectorState
    data class Success(val text: String) : AiInspectorState
    data class Error(val message: String) : AiInspectorState
}

data class Viewer3DUiState(
    val isLoadingModel: Boolean = true,
    val scan: ScanEntity? = null,
    val model: ReconstructedModel? = null,
    val gpuMesh: GpuMeshSnapshot = GpuMeshSnapshot.EMPTY,
    val renderMode: RenderMode = RenderMode.SHADED_SURFACE,
    val photoShadingEnabled: Boolean = true,
    val cameraMode: CameraControlMode = CameraControlMode.ORBIT,
    val isMeasureMode: Boolean = false,
    val pendingMeasureStart: Vec3? = null,
    val measurements: List<MeasurementPointPair> = emptyList(),
    val semanticObjects: List<SemanticObject3D> = emptyList(),
    val showSemanticOverlays: Boolean = false,
    val focusedObjectId: String? = null,
    val isExporting: Boolean = false,
    val aiState: AiInspectorState = AiInspectorState.Idle,
    val statusBanner: String? = null,
    val errorMessage: String? = null
)

class Viewer3DViewModel(
    private val userId: String,
    private val scanId: String,
    private val scanRepository: ScanRepository,
    private val aiInspectorRepository: SpatialAiInspectorRepository = SpatialAiInspectorRepository()
) : ViewModel() {

    private val _uiState = MutableStateFlow(Viewer3DUiState())
    val uiState: StateFlow<Viewer3DUiState> = _uiState.asStateFlow()

    private var userToggledSemanticOverlays = false

    init {
        observeScanAndModel()
        observeMeasurements()
        syncCloudMeasurements()
        observeSemanticObjects()
        syncCloudSemanticObjects()
    }

    private fun observeScanAndModel() {
        viewModelScope.launch {
            scanRepository.observeLocalScanById(scanId, userId).collect { entity ->
                if (entity == null) {
                    _uiState.update {
                        it.copy(
                            isLoadingModel = false,
                            errorMessage = "Scan record not found on this device."
                        )
                    }
                    return@collect
                }
                val alreadyLoaded = _uiState.value.model != null && _uiState.value.scan?.plyFilePath == entity.plyFilePath
                _uiState.update {
                    it.copy(
                        scan = entity,
                        aiState = if (it.aiState is AiInspectorState.Idle && !entity.aiSummary.isNullOrBlank()) {
                            AiInspectorState.Success(entity.aiSummary)
                        } else {
                            it.aiState
                        }
                    )
                }
                if (!alreadyLoaded) {
                    loadMeshFromDisk(entity.plyFilePath, entity.glbFilePath)
                }
            }
        }
    }

    private fun loadMeshFromDisk(plyPath: String, glbPath: String?) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingModel = true, errorMessage = null) }
            try {
                val (parsed, gpuMesh) = withContext(Dispatchers.Default) {
                    val model = PlyParser.parseFile(File(plyPath))
                    val snapshot = model.toGpuMeshSnapshot(version = System.nanoTime())
                    val glb = glbPath?.let(::File)?.takeIf(File::isFile)
                        ?: File(plyPath).resolveSibling("$scanId.glb").takeIf(File::isFile)
                    val photo = glb?.let { file ->
                        try {
                            MeshExporters.readGlbPhotoTexture(file, snapshot.indices.size)
                        } catch (e: Exception) {
                            Log.w(TAG, "Could not read camera texture from GLB", e)
                            null
                        }
                    }
                    model to snapshot.copy(photoTexture = photo)
                }
                _uiState.update {
                    it.copy(
                        isLoadingModel = false,
                        model = parsed,
                        gpuMesh = gpuMesh,
                        renderMode = if (gpuMesh.photoTexture != null) RenderMode.PHOTO_TEXTURED else RenderMode.SHADED_SURFACE,
                        errorMessage = if (parsed.points.isEmpty()) {
                            "Local .ply file not present on this device (cloud metadata only)."
                        } else null
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoadingModel = false,
                        errorMessage = e.localizedMessage ?: "Failed to load 3D mesh."
                    )
                }
            }
        }
    }

    /**
     * Generates (or reuses) a Blender-compatible `.glb`, `.obj`, or `.ply` file in the app's
     * FileProvider-backed scans directory so the user can share or save it with zero storage permissions.
     */
    fun prepareExportFile(
        format: ExportFormat,
        onReady: (File) -> Unit
    ) {
        val currentMesh = _uiState.value.gpuMesh
        val currentScan = _uiState.value.scan
        if (currentMesh.isEmpty || currentScan == null) {
            _uiState.update { it.copy(statusBanner = "No 3D mesh available to export.") }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isExporting = true, statusBanner = "Preparing ${format.displayName}…") }
            try {
                val outFile = withContext(Dispatchers.IO) {
                    val dir = scanRepository.getScansDirectory()
                    val target = File(dir, "${currentScan.id}.${format.extension}")
                    if (!target.exists() || target.length() == 0L) {
                        when (format) {
                            ExportFormat.GLB -> MeshExporters.writeGlb(target, currentMesh)
                            ExportFormat.OBJ -> MeshExporters.writeObj(target, currentMesh)
                            ExportFormat.PLY -> MeshExporters.writePly(target, currentMesh)
                        }
                    }
                    target
                }
                _uiState.update {
                    it.copy(
                        isExporting = false,
                        statusBanner = "${format.extension.uppercase()} ready (${outFile.length() / 1024} KB)"
                    )
                }
                onReady(outFile)
            } catch (e: Exception) {
                Log.e(TAG, "Export failed", e)
                _uiState.update {
                    it.copy(
                        isExporting = false,
                        statusBanner = "Export failed: ${e.localizedMessage}"
                    )
                }
            }
        }
    }

    fun setStatusBanner(message: String?) {
        _uiState.update { it.copy(statusBanner = message) }
    }

    private fun observeMeasurements() {
        viewModelScope.launch {
            scanRepository.observeLocalMeasurements(scanId, userId).collect { list ->
                _uiState.update { it.copy(measurements = list) }
            }
        }
    }

    private fun syncCloudMeasurements() {
        viewModelScope.launch {
            scanRepository.observeAndSyncCloudMeasurements(userId, scanId)
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    Log.w(TAG, "Cloud measurements sync error: ${firestoreError?.message ?: error.message}")
                }
                .collect { }
        }
    }

    private fun observeSemanticObjects() {
        viewModelScope.launch {
            scanRepository.observeLocalSemanticObjects(scanId, userId).collect { objs ->
                _uiState.update { current ->
                    current.copy(
                        semanticObjects = objs,
                        showSemanticOverlays = if (userToggledSemanticOverlays) {
                            current.showSemanticOverlays
                        } else {
                            current.showSemanticOverlays || objs.isNotEmpty()
                        }
                    )
                }
            }
        }
    }

    private fun syncCloudSemanticObjects() {
        viewModelScope.launch {
            scanRepository.observeAndSyncCloudSemanticObjects(userId, scanId)
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    Log.w(TAG, "Cloud semantic objects sync error: ${firestoreError?.message ?: error.message}")
                }
                .collect { }
        }
    }

    fun setRenderMode(mode: RenderMode) {
        _uiState.update { it.copy(renderMode = mode) }
    }

    fun togglePhotoShading() {
        _uiState.update { it.copy(photoShadingEnabled = !it.photoShadingEnabled) }
    }

    fun setCameraMode(mode: CameraControlMode) {
        _uiState.update { it.copy(cameraMode = mode) }
    }

    fun toggleSemanticOverlays() {
        userToggledSemanticOverlays = true
        _uiState.update {
            it.copy(
                showSemanticOverlays = !it.showSemanticOverlays,
                focusedObjectId = if (it.showSemanticOverlays) null else it.focusedObjectId
            )
        }
    }

    fun focusOnObject(objectId: String?) {
        userToggledSemanticOverlays = true
        _uiState.update {
            it.copy(
                focusedObjectId = if (it.focusedObjectId == objectId) null else objectId,
                showSemanticOverlays = true
            )
        }
    }

    fun toggleMeasureMode() {
        _uiState.update {
            it.copy(
                isMeasureMode = !it.isMeasureMode,
                pendingMeasureStart = null
            )
        }
    }

    fun onMeasurePointPicked(worldPoint: Vec3) {
        val start = _uiState.value.pendingMeasureStart
        if (start == null) {
            _uiState.update {
                it.copy(
                    pendingMeasureStart = worldPoint,
                    statusBanner = "Pin A placed — tap second point on mesh"
                )
            }
        } else {
            val nextIndex = _uiState.value.measurements.size + 1
            val label = "Span $nextIndex"
            _uiState.update { it.copy(pendingMeasureStart = null) }
            viewModelScope.launch {
                val res = scanRepository.saveMeasurement(
                    scanId = scanId,
                    label = label,
                    start = start,
                    end = worldPoint
                )
                res.onSuccess { pair ->
                    val cm = (pair.distanceMeters * 100f).toInt()
                    _uiState.update {
                        it.copy(
                            statusBanner = String.format(
                                java.util.Locale.US,
                                "%s: %.2f m (%d cm)",
                                pair.label,
                                pair.distanceMeters,
                                cm
                            )
                        )
                    }
                }.onFailure { err ->
                    _uiState.update {
                        it.copy(
                            statusBanner = "Saved locally; cloud sync failed: ${err.localizedMessage}"
                        )
                    }
                }
            }
        }
    }

    fun deleteMeasurement(measurementId: String) {
        viewModelScope.launch {
            scanRepository.deleteMeasurement(scanId, measurementId)
        }
    }

    fun runAiSpatialInspection(question: String) {
        val currentScan = _uiState.value.scan ?: return
        if (question.isBlank()) return

        viewModelScope.launch {
            _uiState.update { it.copy(aiState = AiInspectorState.Loading) }
            var bitmap: Bitmap? = null
            try {
                bitmap = withContext(Dispatchers.IO) {
                    currentScan.thumbnailPath?.let(::File)
                        ?.takeIf(File::exists)
                        ?.let { BitmapFactory.decodeFile(it.absolutePath) }
                }

                val finalResponse = aiInspectorRepository.streamSpatialAnalysis(
                    scan = currentScan,
                    measurements = _uiState.value.measurements,
                    userQuestion = question,
                    previewBitmap = bitmap,
                    onChunk = { partialText ->
                        _uiState.update { it.copy(aiState = AiInspectorState.Streaming(partialText)) }
                    }
                )

                if (finalResponse.isNotBlank()) {
                    _uiState.update { it.copy(aiState = AiInspectorState.Success(finalResponse)) }
                    scanRepository.saveAiSpatialSummary(scanId, finalResponse)
                } else {
                    _uiState.update {
                        it.copy(aiState = AiInspectorState.Error("Spatial model returned an empty response."))
                    }
                }
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "AI Spatial Inspector timed out", e)
                _uiState.update {
                    it.copy(aiState = AiInspectorState.Error("Analysis timed out. Please try again."))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "AI Spatial Inspector failed", e)
                _uiState.update {
                    it.copy(
                        aiState = AiInspectorState.Error(
                            e.localizedMessage ?: "Failed to analyze spatial scan."
                        )
                    )
                }
            } finally {
                bitmap?.recycle()
            }
        }
    }

    fun clearStatusBanner() {
        _uiState.update { it.copy(statusBanner = null) }
    }
}
