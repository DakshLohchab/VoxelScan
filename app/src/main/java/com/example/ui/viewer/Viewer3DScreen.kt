package com.example.ui.viewer

import android.content.Context
import android.content.Intent
import android.opengl.GLSurfaceView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.DirectionsWalk
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CameraEnhance
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DoorFront
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.IosShare
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.MovieCreation
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Straighten
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.mcp.ColabMcpBridgeManager
import com.example.render.GpuMeshGlRenderer
import com.example.render.MeshRayPicker
import com.example.render.StudioCameraMatrices
import com.example.render.StudioCameraState
import com.example.render.createGpuMeshSurfaceView
import com.example.spatial.ArCoreAvailabilityHelper
import com.example.spatial.CameraControlMode
import com.example.spatial.GpuMeshSnapshot
import com.example.spatial.MeasurementPointPair
import com.example.spatial.RenderMode
import com.example.spatial.SemanticCategory
import com.example.spatial.SemanticObject3D
import com.example.spatial.Vec3
import com.example.ui.mcp.ColabMcpBridgeSheet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Viewer3DScreen(
    viewModel: Viewer3DViewModel,
    colabMcpManager: ColabMcpBridgeManager? = null,
    onBack: () -> Unit,
    onOpenArViewer: (scanId: String, arCoreSupported: Boolean) -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val haptics = LocalHapticFeedback.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var rig by remember { mutableStateOf(StudioCameraState()) }
    var viewportSize by remember { mutableStateOf(IntSize(1, 1)) }
    var showAiSheet by remember { mutableStateOf(false) }
    var showExportSheet by remember { mutableStateOf(false) }
    var showColabBridgeSheet by remember { mutableStateOf(false) }
    var pendingSaveFile by remember { mutableStateOf<File?>(null) }

    var joyX by remember { mutableFloatStateOf(0f) }
    var joyY by remember { mutableFloatStateOf(0f) }

    // Auto-frame the camera nicely when the reconstructed mesh loads
    LaunchedEffect(state.gpuMesh.version) {
        if (!state.gpuMesh.isEmpty) {
            val b = state.gpuMesh.bounds
            val diag = max(max(b.width, b.depth), b.height).coerceIn(1.2f, 12f)
            rig = rig.copy(
                orbitDistance = (diag * 1.45f).coerceIn(2.0f, 14.0f),
                fpEyeY = (b.minY + 1.42f).coerceIn(b.minY + 0.5f, b.maxY + 0.5f)
            )
        }
    }

    // Zero-permission Storage Access Framework (SAF) file saver for Blender exports
    val saveDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*")
    ) { uri ->
        val src = pendingSaveFile
        pendingSaveFile = null
        if (uri != null && src != null && src.exists()) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    try {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            src.inputStream().use { input -> input.copyTo(out) }
                        }
                        true
                    } catch (_: Throwable) {
                        false
                    }
                }
                viewModel.setStatusBanner(
                    if (ok) "Saved ${src.name} — ready to import in Blender"
                    else "Could not save file to selected location"
                )
            }
        }
    }

    // Focus 3D Orbit camera smoothly on any selected Table / Pencil Box / Room Exit
    LaunchedEffect(state.focusedObjectId, state.gpuMesh.version) {
        val targetId = state.focusedObjectId ?: return@LaunchedEffect
        if (state.gpuMesh.isEmpty) return@LaunchedEffect
        val modelCenter = state.gpuMesh.bounds.center
        val targetObj = state.semanticObjects.firstOrNull { it.id == targetId } ?: return@LaunchedEffect
        rig = rig.copy(
            panX = targetObj.center.x - modelCenter.x,
            panY = targetObj.center.y - modelCenter.y,
            panZ = targetObj.center.z - modelCenter.z,
            orbitDistance = if (targetObj.category == SemanticCategory.DESK_ITEM) 2.0f else 3.6f,
            orbitPitch = 0.40f
        )
    }

    LaunchedEffect(state.cameraMode, joyX, joyY) {
        if (state.cameraMode == CameraControlMode.WALKTHROUGH && (joyX != 0f || joyY != 0f)) {
            while (true) {
                val speed = 0.055f
                val forwardX = sin(rig.fpYaw)
                val forwardZ = -cos(rig.fpYaw)
                val rightX = cos(rig.fpYaw)
                val rightZ = sin(rig.fpYaw)
                rig = rig.copy(
                    fpEyeX = rig.fpEyeX + (rightX * joyX + forwardX * (-joyY)) * speed,
                    fpEyeZ = rig.fpEyeZ + (rightZ * joyX + forwardZ * (-joyY)) * speed
                )
                delay(16L)
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(
                        MaterialTheme.colorScheme.surfaceContainer,
                        MaterialTheme.colorScheme.background
                    )
                )
            )
    ) {
        // 1. Hardware-Accelerated OpenGL ES 3.0 3D GPU Mesh Viewport (Zero dropped triangles!)
        if (!state.gpuMesh.isEmpty) {
            val gpuMesh = state.gpuMesh
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .onSizeChanged { viewportSize = it }
                    .pointerInput(state.cameraMode, state.isMeasureMode) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            if (state.cameraMode == CameraControlMode.ORBIT) {
                                if (zoom != 1f) {
                                    rig = rig.copy(
                                        orbitDistance = (rig.orbitDistance / zoom).coerceIn(0.8f, 24f)
                                    )
                                } else {
                                    rig = rig.copy(
                                        orbitYaw = rig.orbitYaw - pan.x * 0.0085f,
                                        orbitPitch = (rig.orbitPitch + pan.y * 0.0065f).coerceIn(-1.32f, 1.48f)
                                    )
                                }
                            } else {
                                rig = rig.copy(
                                    fpYaw = rig.fpYaw - pan.x * 0.0065f,
                                    fpPitch = (rig.fpPitch - pan.y * 0.0055f).coerceIn(-1.1f, 1.1f)
                                )
                            }
                        }
                    }
                    .pointerInput(state.isMeasureMode, rig, state.cameraMode, gpuMesh.version) {
                        detectTapGestures { tapOffset ->
                            if (state.isMeasureMode) {
                                val picked = MeshRayPicker.pickSurfacePoint(
                                    tap = tapOffset,
                                    viewportWidth = viewportSize.width.toFloat(),
                                    viewportHeight = viewportSize.height.toFloat(),
                                    mesh = gpuMesh,
                                    rig = rig,
                                    cameraMode = state.cameraMode
                                )
                                if (picked != null) {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    viewModel.onMeasurePointPicked(picked)
                                }
                            }
                        }
                    }
            ) {
                OpenGlStudioMeshViewport(
                    mesh = gpuMesh,
                    rig = rig,
                    cameraMode = state.cameraMode,
                    renderMode = state.renderMode,
                    photoShadingEnabled = state.photoShadingEnabled,
                    modifier = Modifier.fillMaxSize()
                )

                // Synchronized 2D HUD Overlay for 3D Measurements & Opt-In Semantic Boxes/Labels
                StudioHudAnnotationOverlay(
                    mesh = gpuMesh,
                    rig = rig,
                    cameraMode = state.cameraMode,
                    measurements = state.measurements,
                    semanticObjects = state.semanticObjects,
                    showSemanticOverlays = state.showSemanticOverlays,
                    focusedObjectId = state.focusedObjectId,
                    pendingMeasureStart = state.pendingMeasureStart,
                    modifier = Modifier.fillMaxSize()
                )
            }
        } else if (state.isLoadingModel) {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                Text(
                    text = "Uploading smooth 3D mesh to GPU…",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            Text(
                text = state.errorMessage ?: "No 3D mesh geometry available.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(32.dp)
            )
        }

        // 2. Top Floating HUD Bar (Back + Title + AR + Export + Reset + AI Inspector)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 10.dp, vertical = 10.dp)
                .align(Alignment.TopCenter),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("viewer_back_button")
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                            shape = CircleShape,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.size(40.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = "Back to library",
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.86f),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.weight(1f)
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)) {
                            Text(
                                text = state.scan?.title ?: "3D Scan",
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            state.scan?.let { s ->
                                val tris = state.gpuMesh.triangleCount.takeIf { it > 0 } ?: s.triangleCount
                                val trisStr = if (tris >= 1000) String.format(Locale.US, "%.1fk", tris / 1000f) else "$tris"
                                Text(
                                    text = String.format(
                                        Locale.US,
                                        "%.1f×%.1f×%.1fm · %s",
                                        s.widthMeters,
                                        s.depthMeters,
                                        s.heightMeters,
                                        trisStr
                                    ),
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                    color = MaterialTheme.colorScheme.primary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(0.dp)) {
                    // Export for Blender (.glb / .obj / .ply)
                    IconButton(
                        onClick = { showExportSheet = true },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("viewer_export_button")
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f),
                            shape = CircleShape,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)),
                            modifier = Modifier.size(40.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Filled.IosShare,
                                    contentDescription = stringResource(R.string.export_mesh_cta),
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(19.dp)
                                )
                            }
                        }
                    }

                    // View in AR button launching ArViewerScreen
                    state.scan?.let { scan ->
                        IconButton(
                            onClick = {
                                onOpenArViewer(scan.id, isArCoreAvailable(context))
                            },
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("viewer_open_ar_button")
                        ) {
                            Surface(
                                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.94f),
                                shape = CircleShape,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.7f)),
                                modifier = Modifier.size(40.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Filled.CameraEnhance,
                                        contentDescription = stringResource(R.string.view_in_ar_cta),
                                        tint = MaterialTheme.colorScheme.secondary,
                                        modifier = Modifier.size(19.dp)
                                    )
                                }
                            }
                        }
                    }

                    IconButton(
                        onClick = {
                            viewModel.focusOnObject(null)
                            val b = state.gpuMesh.bounds
                            val diag = max(max(b.width, b.depth), b.height).coerceIn(1.5f, 12f)
                            rig = StudioCameraState(orbitDistance = (diag * 1.45f).coerceIn(2.2f, 14f))
                        },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("viewer_reset_camera_button")
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                            shape = CircleShape,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.size(40.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Filled.MyLocation,
                                    contentDescription = "Reset 3D camera",
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(19.dp)
                                )
                            }
                        }
                    }

                    IconButton(
                        onClick = { showAiSheet = true },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("open_ai_inspector_button")
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.94f),
                            shape = CircleShape,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)),
                            modifier = Modifier.size(40.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Filled.AutoAwesome,
                                    contentDescription = "Open AI Spatial Inspector",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(19.dp)
                                )
                            }
                        }
                    }
                }
            }

            if (colabMcpManager != null) {
                Surface(
                    onClick = { showColabBridgeSheet = true },
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                    shape = CircleShape,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)),
                    modifier = Modifier
                        .align(Alignment.End)
                        .minimumInteractiveComponentSize()
                        .testTag("viewer_colab_gpu_button")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.MovieCreation,
                            contentDescription = stringResource(R.string.colab_mcp_title),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = "Colab GPU Video",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            // Status banner / measurement hint
            val bannerText = state.statusBanner
                ?: if (state.isMeasureMode) {
                    if (state.pendingMeasureStart == null) "Tap Point A on the 3D mesh to measure"
                    else "Tap Point B on the 3D mesh to complete span"
                } else null

            if (bannerText != null) {
                Surface(
                    color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.92f),
                    shape = CircleShape,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.7f)),
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                ) {
                    Text(
                        text = bannerText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                    )
                }
            }
        }

        // 3. First-Person Virtual Walkthrough Joystick
        if (state.cameraMode == CameraControlMode.WALKTHROUGH) {
            VirtualWalkthroughJoystick(
                onMove = { dx, dy ->
                    joyX = dx
                    joyY = dy
                },
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .navigationBarsPadding()
                    .padding(start = 18.dp, bottom = 164.dp)
                    .testTag("walkthrough_joystick")
            )
        }

        // 4. Bottom Floating Studio Control Dock (clean non-truncating labels!)
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 12.dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (state.semanticObjects.isNotEmpty()) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("viewer_semantic_objects_row")
                ) {
                    item(key = "toggle_labels_chip") {
                        FilterChip(
                            selected = state.showSemanticOverlays,
                            onClick = viewModel::toggleSemanticOverlays,
                            label = {
                                Text(
                                    text = stringResource(R.string.show_labels_surfaces),
                                    style = MaterialTheme.typography.labelSmall
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = if (state.showSemanticOverlays)
                                        Icons.Filled.Visibility else Icons.Filled.VisibilityOff,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp)
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f),
                                selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                selectedLabelColor = MaterialTheme.colorScheme.primary,
                                selectedLeadingIconColor = MaterialTheme.colorScheme.primary
                            ),
                            modifier = Modifier.testTag("viewer_toggle_labels_chip")
                        )
                    }

                    items(state.semanticObjects, key = { it.id }) { obj ->
                        val accent = when {
                            obj.isExit -> MaterialTheme.colorScheme.secondary
                            obj.category == SemanticCategory.DESK_ITEM -> MaterialTheme.colorScheme.tertiary
                            else -> MaterialTheme.colorScheme.primary
                        }
                        FilterChip(
                            selected = state.focusedObjectId == obj.id,
                            onClick = { viewModel.focusOnObject(obj.id) },
                            label = {
                                Text(obj.label, style = MaterialTheme.typography.labelSmall)
                            },
                            leadingIcon = if (obj.isExit) {
                                {
                                    Icon(
                                        imageVector = Icons.Filled.DoorFront,
                                        contentDescription = null,
                                        modifier = Modifier.size(15.dp)
                                    )
                                }
                            } else null,
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f),
                                selectedContainerColor = accent.copy(alpha = 0.25f),
                                selectedLabelColor = accent,
                                selectedLeadingIconColor = accent
                            )
                        )
                    }
                }
            }

            if (state.measurements.isNotEmpty()) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    items(state.measurements, key = { it.id }) { m ->
                        Surface(
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.6f))
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = String.format(
                                        Locale.US,
                                        "%s: %.2f m (%.0f cm)",
                                        m.label,
                                        m.distanceMeters,
                                        m.distanceMeters * 100f
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.tertiary
                                )
                                IconButton(
                                    onClick = { viewModel.deleteMeasurement(m.id) },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Close,
                                        contentDescription = "Delete measurement",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(15.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                shape = RoundedCornerShape(20.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // Optional Smooth Shading toggle when viewing baked RoomPhotoBaker textures
                    if (state.gpuMesh.photoTexture != null && state.renderMode == RenderMode.PHOTO_TEXTURED) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Room Photo Texture",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            FilterChip(
                                selected = state.photoShadingEnabled,
                                onClick = viewModel::togglePhotoShading,
                                label = {
                                    Text(
                                        text = stringResource(
                                            if (state.photoShadingEnabled) R.string.photo_shading_on else R.string.photo_shading_off
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.secondary
                                ),
                                modifier = Modifier.testTag("photo_shading_toggle")
                            )
                        }
                    }

                    // Row 1: GPU Shader Modes (Photo / Shaded / Clay / Wire / Height) — crisp single-line pills
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        if (state.gpuMesh.photoTexture != null) {
                            RenderModeChip(
                                label = stringResource(R.string.render_photo),
                                selected = state.renderMode == RenderMode.PHOTO_TEXTURED,
                                onClick = { viewModel.setRenderMode(RenderMode.PHOTO_TEXTURED) },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("render_mode_photo")
                            )
                        }
                        RenderModeChip(
                            label = stringResource(R.string.render_shaded),
                            selected = state.renderMode == RenderMode.SHADED_SURFACE,
                            onClick = { viewModel.setRenderMode(RenderMode.SHADED_SURFACE) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("render_mode_shaded")
                        )
                        RenderModeChip(
                            label = stringResource(R.string.render_clay),
                            selected = state.renderMode == RenderMode.CLAY_SURFACE,
                            onClick = { viewModel.setRenderMode(RenderMode.CLAY_SURFACE) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("render_mode_clay")
                        )
                        RenderModeChip(
                            label = stringResource(R.string.render_wireframe),
                            selected = state.renderMode == RenderMode.WIREFRAME,
                            onClick = { viewModel.setRenderMode(RenderMode.WIREFRAME) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("render_mode_wireframe")
                        )
                        RenderModeChip(
                            label = stringResource(R.string.render_heatmap),
                            selected = state.renderMode == RenderMode.HEIGHT_HEATMAP,
                            onClick = { viewModel.setRenderMode(RenderMode.HEIGHT_HEATMAP) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("render_mode_heatmap")
                        )
                    }

                    // Row 2: Camera Mode & 3D Measurement Tool (Orbit / Walk / Measure) — never wraps!
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        FilterChip(
                            selected = state.cameraMode == CameraControlMode.ORBIT,
                            onClick = { viewModel.setCameraMode(CameraControlMode.ORBIT) },
                            label = {
                                Text(
                                    text = stringResource(R.string.mode_orbit),
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    Icons.Filled.ViewInAr,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                selectedLabelColor = MaterialTheme.colorScheme.primary,
                                selectedLeadingIconColor = MaterialTheme.colorScheme.primary
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("camera_mode_orbit")
                        )
                        FilterChip(
                            selected = state.cameraMode == CameraControlMode.WALKTHROUGH,
                            onClick = { viewModel.setCameraMode(CameraControlMode.WALKTHROUGH) },
                            label = {
                                Text(
                                    text = stringResource(R.string.mode_walkthrough),
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    Icons.AutoMirrored.Filled.DirectionsWalk,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                                selectedLabelColor = MaterialTheme.colorScheme.secondary,
                                selectedLeadingIconColor = MaterialTheme.colorScheme.secondary
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("camera_mode_walkthrough")
                        )
                        FilterChip(
                            selected = state.isMeasureMode,
                            onClick = viewModel::toggleMeasureMode,
                            label = {
                                Text(
                                    text = stringResource(R.string.tool_measure),
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    Icons.Filled.Straighten,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                selectedLabelColor = MaterialTheme.colorScheme.tertiary,
                                selectedLeadingIconColor = MaterialTheme.colorScheme.tertiary
                            ),
                            modifier = Modifier
                                .weight(1.1f)
                                .testTag("measure_tool_toggle")
                        )
                    }
                }
            }
        }
    }

    if (showAiSheet && state.scan != null) {
        AiSpatialInspectorSheet(
            scan = state.scan!!,
            measurements = state.measurements,
            aiState = state.aiState,
            onSubmitQuestion = viewModel::runAiSpatialInspection,
            onDismiss = { showAiSheet = false }
        )
    }

    if (showExportSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showExportSheet = false },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Export 3D Model for Blender",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Choose GLB to export the model with its camera textures when available. OBJ and PLY carry vertex colors.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (colabMcpManager != null) {
                    Button(
                        onClick = {
                            showExportSheet = false
                            showColabBridgeSheet = true
                        },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("export_sheet_colab_gpu_button")
                    ) {
                        Icon(Icons.Filled.Memory, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Render GPU Video on Google Colab (MCP)", style = MaterialTheme.typography.labelLarge)
                    }
                }

                if (state.isExporting) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(modifier = Modifier.width(10.dp))
                        Text("Generating 3D file…", style = MaterialTheme.typography.labelMedium)
                    }
                }

                ExportFormatRow(
                    title = "Blender / glTF 2.0 (.glb)",
                    subtitle = "Carries room photos when available",
                    enabled = !state.isExporting,
                    onShare = {
                        viewModel.prepareExportFile(ExportFormat.GLB) { file ->
                            showExportSheet = false
                            shareExportedFile(context, file, ExportFormat.GLB.mimeType)
                        }
                    },
                    onSave = {
                        viewModel.prepareExportFile(ExportFormat.GLB) { file ->
                            showExportSheet = false
                            pendingSaveFile = file
                            saveDocumentLauncher.launch("${safeFileStem(state.scan?.title)}.glb")
                        }
                    }
                )

                ExportFormatRow(
                    title = "Wavefront Mesh (.obj)",
                    subtitle = "Blender / Maya / CAD mesh with RGB vertices & normals",
                    enabled = !state.isExporting,
                    onShare = {
                        viewModel.prepareExportFile(ExportFormat.OBJ) { file ->
                            showExportSheet = false
                            shareExportedFile(context, file, ExportFormat.OBJ.mimeType)
                        }
                    },
                    onSave = {
                        viewModel.prepareExportFile(ExportFormat.OBJ) { file ->
                            showExportSheet = false
                            pendingSaveFile = file
                            saveDocumentLauncher.launch("${safeFileStem(state.scan?.title)}.obj")
                        }
                    }
                )

                ExportFormatRow(
                    title = "Stanford Mesh (.ply)",
                    subtitle = "MeshLab / CloudCompare full normal-colored mesh",
                    enabled = !state.isExporting,
                    onShare = {
                        viewModel.prepareExportFile(ExportFormat.PLY) { file ->
                            showExportSheet = false
                            shareExportedFile(context, file, ExportFormat.PLY.mimeType)
                        }
                    },
                    onSave = {
                        viewModel.prepareExportFile(ExportFormat.PLY) { file ->
                            showExportSheet = false
                            pendingSaveFile = file
                            saveDocumentLauncher.launch("${safeFileStem(state.scan?.title)}.ply")
                        }
                    }
                )

                Spacer(modifier = Modifier.height(6.dp))
            }
        }
    }

    if (showColabBridgeSheet && colabMcpManager != null) {
        ColabMcpBridgeSheet(
            bridgeManager = colabMcpManager,
            targetScan = state.scan,
            targetMesh = state.gpuMesh,
            onDismiss = { showColabBridgeSheet = false }
        )
    }
}

@Composable
private fun ExportFormatRow(
    title: String,
    subtitle: String,
    enabled: Boolean,
    onShare: () -> Unit,
    onSave: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(text = title, style = MaterialTheme.typography.titleSmall)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onShare,
                    enabled = enabled,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Share", style = MaterialTheme.typography.labelMedium)
                }
                OutlinedButton(
                    onClick = onSave,
                    enabled = enabled,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Save", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun OpenGlStudioMeshViewport(
    mesh: GpuMeshSnapshot,
    rig: StudioCameraState,
    cameraMode: CameraControlMode,
    renderMode: RenderMode,
    photoShadingEnabled: Boolean,
    modifier: Modifier = Modifier
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val renderer = remember { GpuMeshGlRenderer(isTranslucentArOverlay = false) }
    var glViewRef by remember { mutableStateOf<GLSurfaceView?>(null) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> glViewRef?.onResume()
                Lifecycle.Event.ON_PAUSE -> glViewRef?.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            glViewRef?.onPause()
            glViewRef = null
        }
    }

    LaunchedEffect(mesh.version) {
        renderer.updateMesh(mesh)
    }
    LaunchedEffect(rig, cameraMode, renderMode, photoShadingEnabled) {
        renderer.updateStudioState(
            rig = rig,
            camMode = cameraMode,
            mode = renderMode,
            photoShading = photoShadingEnabled
        )
    }

    AndroidView(
        modifier = modifier.testTag("gpu_3d_mesh_viewport"),
        factory = { ctx ->
            createGpuMeshSurfaceView(
                context = ctx,
                renderer = renderer,
                translucentOverlay = false
            ).also { view ->
                glViewRef = view
            }
        },
        update = {
            renderer.updateMesh(mesh)
            renderer.updateStudioState(
                rig = rig,
                camMode = cameraMode,
                mode = renderMode,
                photoShading = photoShadingEnabled
            )
        }
    )
}

@Composable
private fun StudioHudAnnotationOverlay(
    mesh: GpuMeshSnapshot,
    rig: StudioCameraState,
    cameraMode: CameraControlMode,
    measurements: List<MeasurementPointPair>,
    semanticObjects: List<SemanticObject3D>,
    showSemanticOverlays: Boolean,
    focusedObjectId: String?,
    pendingMeasureStart: Vec3?,
    modifier: Modifier = Modifier
) {
    val textMeasurer = rememberTextMeasurer()
    val measureColor = MaterialTheme.colorScheme.tertiary
    val cyan = MaterialTheme.colorScheme.primary
    val emerald = MaterialTheme.colorScheme.secondary
    val amber = MaterialTheme.colorScheme.tertiary

    Canvas(modifier = modifier) {
        val width = size.width
        val height = size.height
        if (width <= 1f || height <= 1f) return@Canvas

        val view = FloatArray(16)
        val proj = FloatArray(16)
        StudioCameraMatrices.buildViewAndProj(
            boundsCenter = mesh.bounds.center,
            rig = rig,
            cameraMode = cameraMode,
            viewportWidth = width.toInt(),
            viewportHeight = height.toInt(),
            outView = view,
            outProj = proj
        )

        fun project(v: Vec3): Offset? = MeshRayPicker.projectWorldToScreen(v, view, proj, width, height)

        // 1. Opt-in 3D Semantic Bounding Boxes & Labels
        if (showSemanticOverlays && semanticObjects.isNotEmpty()) {
            for (obj in semanticObjects) {
                val accent = when {
                    obj.isExit -> emerald
                    obj.category == SemanticCategory.DESK_ITEM -> amber
                    else -> cyan
                }
                val isFocused = focusedObjectId == obj.id
                val hx = obj.size.x * 0.5f
                val hy = obj.size.y * 0.5f
                val hz = obj.size.z * 0.5f
                val c = obj.center

                val corners = listOf(
                    Vec3(c.x - hx, c.y - hy, c.z - hz),
                    Vec3(c.x + hx, c.y - hy, c.z - hz),
                    Vec3(c.x + hx, c.y - hy, c.z + hz),
                    Vec3(c.x - hx, c.y - hy, c.z + hz),
                    Vec3(c.x - hx, c.y + hy, c.z - hz),
                    Vec3(c.x + hx, c.y + hy, c.z - hz),
                    Vec3(c.x + hx, c.y + hy, c.z + hz),
                    Vec3(c.x - hx, c.y + hy, c.z + hz)
                ).map { project(it) }

                val valid = corners.filterNotNull()
                if (valid.size >= 4) {
                    val minX = valid.minOf { it.x }
                    val maxX = valid.maxOf { it.x }
                    val minYBox = valid.minOf { it.y }
                    val maxYBox = valid.maxOf { it.y }

                    drawRoundRect(
                        color = accent.copy(alpha = if (isFocused) 0.22f else 0.10f),
                        topLeft = Offset(minX, minYBox),
                        size = Size((maxX - minX).coerceAtLeast(10f), (maxYBox - minYBox).coerceAtLeast(10f)),
                        cornerRadius = CornerRadius(6.dp.toPx())
                    )

                    val edges = listOf(
                        0 to 1, 1 to 2, 2 to 3, 3 to 0,
                        4 to 5, 5 to 6, 6 to 7, 7 to 4,
                        0 to 4, 1 to 5, 2 to 6, 3 to 7
                    )
                    val sw = if (isFocused) 2.4.dp.toPx() else 1.4.dp.toPx()
                    for ((a, b) in edges) {
                        val pa = corners[a] ?: continue
                        val pb = corners[b] ?: continue
                        drawLine(accent.copy(alpha = if (isFocused) 0.95f else 0.72f), pa, pb, strokeWidth = sw)
                    }

                    val measured = textMeasurer.measure(
                        text = obj.label,
                        style = TextStyle(color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    )
                    val padH = 7.dp.toPx()
                    val padV = 3.5.dp.toPx()
                    val pillW = measured.size.width + padH * 2
                    val pillH = measured.size.height + padV * 2
                    val pillX = ((minX + maxX) * 0.5f - pillW * 0.5f).coerceIn(8f, (width - pillW - 8f).coerceAtLeast(8f))
                    val pillY = (minYBox - pillH - 4.dp.toPx()).coerceIn(88.dp.toPx(), (height - pillH - 140.dp.toPx()).coerceAtLeast(88.dp.toPx()))

                    drawRoundRect(
                        color = Color(0xDD080F19),
                        topLeft = Offset(pillX, pillY),
                        size = Size(pillW, pillH),
                        cornerRadius = CornerRadius(9.dp.toPx())
                    )
                    drawRoundRect(
                        color = accent,
                        topLeft = Offset(pillX, pillY),
                        size = Size(pillW, pillH),
                        cornerRadius = CornerRadius(9.dp.toPx()),
                        style = Stroke(width = 1.2.dp.toPx())
                    )
                    drawText(measured, topLeft = Offset(pillX + padH, pillY + padV))
                }
            }
        }

        // 2. 3D Measurement Spans & Pins
        for (m in measurements) {
            val a = project(m.start)
            val b = project(m.end)
            if (a != null && b != null) {
                drawLine(
                    color = measureColor,
                    start = a,
                    end = b,
                    strokeWidth = 3.dp.toPx(),
                    cap = StrokeCap.Round
                )
                drawCircle(color = measureColor, radius = 6.dp.toPx(), center = a)
                drawCircle(color = measureColor, radius = 6.dp.toPx(), center = b)

                val mid = Offset((a.x + b.x) * 0.5f, (a.y + b.y) * 0.5f)
                val label = String.format(Locale.US, "%.2f m", m.distanceMeters)
                val measured = textMeasurer.measure(
                    text = label,
                    style = TextStyle(color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                )
                val padH = 6.dp.toPx()
                val padV = 3.dp.toPx()
                val pw = measured.size.width + padH * 2
                val ph = measured.size.height + padV * 2
                drawRoundRect(
                    color = Color(0xE6080F19),
                    topLeft = Offset(mid.x - pw * 0.5f, mid.y - ph - 6.dp.toPx()),
                    size = Size(pw, ph),
                    cornerRadius = CornerRadius(8.dp.toPx())
                )
                drawRoundRect(
                    color = measureColor,
                    topLeft = Offset(mid.x - pw * 0.5f, mid.y - ph - 6.dp.toPx()),
                    size = Size(pw, ph),
                    cornerRadius = CornerRadius(8.dp.toPx()),
                    style = Stroke(width = 1.2.dp.toPx())
                )
                drawText(measured, topLeft = Offset(mid.x - pw * 0.5f + padH, mid.y - ph - 6.dp.toPx() + padV))
            }
        }

        if (pendingMeasureStart != null) {
            val p = project(pendingMeasureStart)
            if (p != null) {
                drawCircle(color = measureColor.copy(alpha = 0.28f), radius = 14.dp.toPx(), center = p)
                drawCircle(color = measureColor, radius = 6.dp.toPx(), center = p)
            }
        }
    }
}

@Composable
private fun RenderModeChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(
            1.dp,
            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = modifier.height(38.dp)
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 6.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Clip
            )
        }
    }
}

@Composable
private fun VirtualWalkthroughJoystick(
    onMove: (dx: Float, dy: Float) -> Unit,
    modifier: Modifier = Modifier
) {
    var knobOffset by remember { mutableStateOf(Offset.Zero) }
    val cyan = MaterialTheme.colorScheme.primary
    val surfaceColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.78f)
    val borderColor = MaterialTheme.colorScheme.outlineVariant

    Canvas(
        modifier = modifier
            .size(116.dp)
            .pointerInput(Unit) {
                val maxRadius = size.width * 0.36f
                detectDragGestures(
                    onDragEnd = {
                        knobOffset = Offset.Zero
                        onMove(0f, 0f)
                    },
                    onDragCancel = {
                        knobOffset = Offset.Zero
                        onMove(0f, 0f)
                    },
                    onDrag = { change, dragAmount ->
                        change.consume()
                        val next = knobOffset + dragAmount
                        val dist = hypot(next.x, next.y)
                        knobOffset = if (dist > maxRadius && dist > 1e-4f) {
                            Offset(next.x / dist * maxRadius, next.y / dist * maxRadius)
                        } else {
                            next
                        }
                        onMove(
                            (knobOffset.x / maxRadius).coerceIn(-1f, 1f),
                            (knobOffset.y / maxRadius).coerceIn(-1f, 1f)
                        )
                    }
                )
            }
    ) {
        val center = Offset(size.width * 0.5f, size.height * 0.5f)
        val outerR = size.minDimension * 0.48f
        drawCircle(color = surfaceColor, radius = outerR, center = center)
        drawCircle(color = borderColor, radius = outerR, center = center, style = Stroke(width = 2.dp.toPx()))
        drawCircle(color = cyan.copy(alpha = 0.22f), radius = outerR * 0.44f, center = center + knobOffset)
        drawCircle(color = cyan, radius = outerR * 0.25f, center = center + knobOffset)
    }
}

private fun shareExportedFile(context: Context, file: File, mimeType: String) {
    val uri = FileProvider.getUriForFile(
        context,
        "${context.packageName}.fileprovider",
        file
    )
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, "VoxelScan 3D Model: ${file.name}")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, "Share 3D Model"))
}

private fun safeFileStem(title: String?): String {
    val clean = (title ?: "voxelscan_model")
        .replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
        .trim('_')
    return clean.ifBlank { "voxelscan_model" }.take(40)
}

private fun isArCoreAvailable(context: Context): Boolean {
    return ArCoreAvailabilityHelper.isArCoreLikelySupported(context)
}
