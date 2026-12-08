package com.example.ui.viewer

import android.content.Context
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
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Straighten
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Fill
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.spatial.CameraControlMode
import com.example.spatial.MeasurementPointPair
import com.example.spatial.ReconstructedModel
import com.example.spatial.RenderMode
import com.example.spatial.SemanticCategory
import com.example.spatial.SemanticObject3D
import com.example.spatial.Vec3
import com.google.ar.core.ArCoreApk
import io.github.sceneview.Scene
import io.github.sceneview.math.Position
import io.github.sceneview.node.ModelNode
import io.github.sceneview.rememberCameraNode
import io.github.sceneview.rememberEngine
import io.github.sceneview.rememberModelLoader
import io.github.sceneview.rememberNodes
import kotlinx.coroutines.delay
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

private data class CameraRigState(
    val orbitYaw: Float = 0.65f,
    val orbitPitch: Float = 0.48f,
    val orbitDistance: Float = 6.2f,
    val panX: Float = 0f,
    val panY: Float = 0f,
    val panZ: Float = 0f,
    val fpEyeX: Float = 0f,
    val fpEyeY: Float = 1.48f,
    val fpEyeZ: Float = 1.6f,
    val fpYaw: Float = 0f,
    val fpPitch: Float = -0.06f
)

private data class ProjectedTriangle(
    val a: Offset,
    val b: Offset,
    val c: Offset,
    val depth: Float,
    val color: Color
)

@Composable
fun Viewer3DScreen(
    viewModel: Viewer3DViewModel,
    onBack: () -> Unit,
    onOpenArViewer: (scanId: String, arCoreSupported: Boolean) -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val haptics = LocalHapticFeedback.current
    val context = LocalContext.current

    var rig by remember { mutableStateOf(CameraRigState()) }
    var viewportSize by remember { mutableStateOf(IntSize(1, 1)) }
    var showAiSheet by remember { mutableStateOf(false) }

    var joyX by remember { mutableFloatStateOf(0f) }
    var joyY by remember { mutableFloatStateOf(0f) }

    // Focus 3D Orbit camera smoothly on any selected Table / Pencil Box / Room Exit
    LaunchedEffect(state.focusedObjectId, state.model) {
        val targetId = state.focusedObjectId ?: return@LaunchedEffect
        val modelCenter = state.model?.bounds?.center ?: return@LaunchedEffect
        val targetObj = state.semanticObjects.firstOrNull { it.id == targetId } ?: return@LaunchedEffect
        rig = rig.copy(
            panX = targetObj.center.x - modelCenter.x,
            panY = targetObj.center.y - modelCenter.y,
            panZ = targetObj.center.z - modelCenter.z,
            orbitDistance = if (targetObj.category == SemanticCategory.DESK_ITEM) 2.2f else 3.8f,
            orbitPitch = 0.42f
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

    val glbFile = remember(state.scan?.glbFilePath) {
        state.scan?.glbFilePath?.let(::File)?.takeIf(File::exists)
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
        // 1. Primary 3D Viewport (Filament GLB or Shaded 3D Mesh / Point Cloud Engine)
        if (glbFile != null) {
            FilamentGlbViewport(
                glbFile = glbFile,
                modifier = Modifier.fillMaxSize()
            )
        } else if (state.model != null && state.model!!.points.isNotEmpty()) {
            val model = state.model!!
            Studio3DPointCloudViewport(
                model = model,
                renderMode = state.renderMode,
                cameraMode = state.cameraMode,
                rig = rig,
                measurements = state.measurements,
                semanticObjects = state.semanticObjects,
                showSemanticOverlays = state.showSemanticOverlays,
                focusedObjectId = state.focusedObjectId,
                pendingMeasureStart = state.pendingMeasureStart,
                isMeasureMode = state.isMeasureMode,
                modifier = Modifier
                    .fillMaxSize()
                    .onSizeChanged { viewportSize = it }
                    .pointerInput(state.cameraMode, state.isMeasureMode) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            if (state.cameraMode == CameraControlMode.ORBIT) {
                                if (zoom != 1f) {
                                    rig = rig.copy(
                                        orbitDistance = (rig.orbitDistance / zoom).coerceIn(1.1f, 22f)
                                    )
                                } else {
                                    rig = rig.copy(
                                        orbitYaw = rig.orbitYaw + pan.x * 0.0085f,
                                        orbitPitch = (rig.orbitPitch + pan.y * 0.0065f).coerceIn(-1.25f, 1.45f)
                                    )
                                }
                            } else {
                                rig = rig.copy(
                                    fpYaw = rig.fpYaw + pan.x * 0.0065f,
                                    fpPitch = (rig.fpPitch - pan.y * 0.0055f).coerceIn(-1.1f, 1.1f)
                                )
                            }
                        }
                    }
                    .pointerInput(state.isMeasureMode, rig, state.cameraMode, model) {
                        detectTapGestures { tapOffset ->
                            if (state.isMeasureMode) {
                                val picked = pickNearestWorldPoint(
                                    tap = tapOffset,
                                    width = viewportSize.width.toFloat(),
                                    height = viewportSize.height.toFloat(),
                                    model = model,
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
            )
        } else if (state.isLoadingModel) {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                Text(
                    text = "Loading shaded 3D geometry…",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            Text(
                text = state.errorMessage ?: "No 3D geometry available.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(32.dp)
            )
        }

        // 2. Top Floating HUD Bar (Back + Title + Reset + View in AR + AI Inspector)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 10.dp)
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
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                        shape = CircleShape,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        IconButton(
                            onClick = onBack,
                            modifier = Modifier.testTag("viewer_back_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back to library",
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.86f),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.weight(1f, fill = false)
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                            Text(
                                text = state.scan?.title ?: "3D Scan",
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            state.scan?.let { s ->
                                Text(
                                    text = String.format(
                                        Locale.US,
                                        "%.1f×%.1f×%.1fm · %d tris",
                                        s.widthMeters,
                                        s.depthMeters,
                                        s.heightMeters,
                                        s.triangleCount
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.width(6.dp))

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    // View in AR button launching ArViewerScreen
                    state.scan?.let { scan ->
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.94f),
                            shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.7f)),
                            onClick = {
                                onOpenArViewer(scan.id, isArCoreAvailable(context))
                            },
                            modifier = Modifier.testTag("viewer_open_ar_button")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.CameraEnhance,
                                    contentDescription = stringResource(R.string.view_in_ar_cta),
                                    tint = MaterialTheme.colorScheme.secondary,
                                    modifier = Modifier.size(17.dp)
                                )
                                Text(
                                    text = "AR",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }
                        }
                    }

                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                        shape = CircleShape,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        IconButton(
                            onClick = {
                                viewModel.focusOnObject(null)
                                rig = CameraRigState()
                            },
                            modifier = Modifier.testTag("viewer_reset_camera_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.MyLocation,
                                contentDescription = "Reset 3D camera",
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }

                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.94f),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)),
                        onClick = { showAiSheet = true },
                        modifier = Modifier.testTag("open_ai_inspector_button")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.AutoAwesome,
                                contentDescription = "Open AI Spatial Inspector",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(17.dp)
                            )
                            Text(
                                text = "AI",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }

            // Status banner / measurement hint
            val bannerText = state.statusBanner
                ?: if (state.isMeasureMode) {
                    if (state.pendingMeasureStart == null) "Tap Point A on the 3D surface to measure"
                    else "Tap Point B on the 3D surface to complete span"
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
                    .padding(start = 18.dp, bottom = 168.dp)
                    .testTag("walkthrough_joystick")
            )
        }

        // 4. Bottom Floating Studio Control Dock
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 12.dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Quick "Find Object" & Opt-In Labels Row (only shown when scan has saved semantic objects)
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
                    // 4 Render Modes: Shaded Mesh (default) + Color Cloud + Wireframe + Height Map
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        RenderModeChip(
                            label = stringResource(R.string.render_shaded),
                            selected = state.renderMode == RenderMode.SHADED_SURFACE,
                            onClick = { viewModel.setRenderMode(RenderMode.SHADED_SURFACE) },
                            modifier = Modifier
                                .weight(1.1f)
                                .testTag("render_mode_shaded")
                        )
                        RenderModeChip(
                            label = stringResource(R.string.render_color),
                            selected = state.renderMode == RenderMode.COLOR_CLOUD,
                            onClick = { viewModel.setRenderMode(RenderMode.COLOR_CLOUD) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("render_mode_color")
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

                    // Camera Mode & 3D Measurement Tool row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = state.cameraMode == CameraControlMode.ORBIT,
                            onClick = { viewModel.setCameraMode(CameraControlMode.ORBIT) },
                            label = { Text(stringResource(R.string.mode_orbit)) },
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
                            label = { Text(stringResource(R.string.mode_walkthrough), maxLines = 1, overflow = TextOverflow.Ellipsis) },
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
                                .weight(1.15f)
                                .testTag("camera_mode_walkthrough")
                        )
                        FilterChip(
                            selected = state.isMeasureMode,
                            onClick = viewModel::toggleMeasureMode,
                            label = { Text(stringResource(R.string.tool_measure)) },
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
                                .weight(1f)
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
}

@Composable
private fun FilamentGlbViewport(
    glbFile: File,
    modifier: Modifier = Modifier
) {
    val engine = rememberEngine()
    val modelLoader = rememberModelLoader(engine)
    val cameraNode = rememberCameraNode(engine) {
        position = Position(0f, 1.4f, 4.5f)
    }
    val childNodes = rememberNodes {
        val instance = modelLoader.createModelInstance(glbFile)
        add(
            ModelNode(
                modelInstance = instance,
                scaleToUnits = 2.5f
            )
        )
    }
    Scene(
        modifier = modifier,
        engine = engine,
        modelLoader = modelLoader,
        cameraNode = cameraNode,
        childNodes = childNodes
    )
}

@Composable
private fun Studio3DPointCloudViewport(
    model: ReconstructedModel,
    renderMode: RenderMode,
    cameraMode: CameraControlMode,
    rig: CameraRigState,
    measurements: List<MeasurementPointPair>,
    semanticObjects: List<SemanticObject3D>,
    showSemanticOverlays: Boolean,
    focusedObjectId: String?,
    pendingMeasureStart: Vec3?,
    isMeasureMode: Boolean,
    modifier: Modifier = Modifier
) {
    val textMeasurer = rememberTextMeasurer()
    val gridColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
    val wireColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
    val measureColor = MaterialTheme.colorScheme.tertiary
    val cyan = MaterialTheme.colorScheme.primary
    val emerald = MaterialTheme.colorScheme.secondary
    val amber = MaterialTheme.colorScheme.tertiary

    Canvas(modifier = modifier) {
        val width = size.width
        val height = size.height
        val focal = max(width, height) * 0.85f
        val center = model.bounds.center

        fun project(wx: Float, wy: Float, wz: Float): Pair<Offset, Float>? {
            return projectWorldToScreen(
                wx = wx,
                wy = wy,
                wz = wz,
                modelCenter = center,
                rig = rig,
                cameraMode = cameraMode,
                width = width,
                height = height,
                focal = focal
            )
        }

        // 1. Metric Studio Ground Grid (Y = bounds.minY)
        val floorY = model.bounds.minY
        val gridHalf = 5
        for (i in -gridHalf..gridHalf) {
            val g = i.toFloat()
            val p1 = project(center.x + g, floorY, center.z - gridHalf)
            val p2 = project(center.x + g, floorY, center.z + gridHalf)
            if (p1 != null && p2 != null) {
                drawLine(gridColor, p1.first, p2.first, strokeWidth = if (i == 0) 2.2f else 1f)
            }
            val q1 = project(center.x - gridHalf, floorY, center.z + g)
            val q2 = project(center.x + gridHalf, floorY, center.z + g)
            if (q1 != null && q2 != null) {
                drawLine(gridColor, q1.first, q2.first, strokeWidth = if (i == 0) 2.2f else 1f)
            }
        }

        // 2. Reconstructed 3D Geometry
        val minY = model.bounds.minY
        val spanY = (model.bounds.maxY - minY).coerceAtLeast(0.1f)
        val points = model.points
        val lightDir = Vec3(0.45f, 0.78f, 0.42f).normalized()

        if (renderMode == RenderMode.SHADED_SURFACE && model.faces.isNotEmpty()) {
            // Back-to-front depth-sorted Lambertian-shaded solid triangle surfaces
            val faceStride = (model.faces.size / 6500).coerceAtLeast(1)
            val projectedTris = ArrayList<ProjectedTriangle>((model.faces.size / faceStride) + 1)

            for (i in model.faces.indices step faceStride) {
                val f = model.faces[i]
                if (f.i0 >= points.size || f.i1 >= points.size || f.i2 >= points.size) continue
                val p0 = points[f.i0]
                val p1 = points[f.i1]
                val p2 = points[f.i2]

                val s0 = project(p0.x, p0.y, p0.z) ?: continue
                val s1 = project(p1.x, p1.y, p1.z) ?: continue
                val s2 = project(p2.x, p2.y, p2.z) ?: continue

                val avgDepth = (s0.second + s1.second + s2.second) / 3f
                val e1 = Vec3(p1.x - p0.x, p1.y - p0.y, p1.z - p0.z)
                val e2 = Vec3(p2.x - p0.x, p2.y - p0.y, p2.z - p0.z)
                val normal = e1.cross(e2).normalized()
                val diffuse = 0.44f + 0.56f * abs(normal.dot(lightDir))

                val avgR = (((p0.r + p1.r + p2.r) / 3f) * diffuse).toInt().coerceIn(0, 255)
                val avgG = (((p0.g + p1.g + p2.g) / 3f) * diffuse).toInt().coerceIn(0, 255)
                val avgB = (((p0.b + p1.b + p2.b) / 3f) * diffuse).toInt().coerceIn(0, 255)

                projectedTris.add(
                    ProjectedTriangle(
                        a = s0.first,
                        b = s1.first,
                        c = s2.first,
                        depth = avgDepth,
                        color = Color(avgR, avgG, avgB, 245)
                    )
                )
            }

            projectedTris.sortByDescending { it.depth }
            val triPath = Path()
            for (tri in projectedTris) {
                triPath.reset()
                triPath.moveTo(tri.a.x, tri.a.y)
                triPath.lineTo(tri.b.x, tri.b.y)
                triPath.lineTo(tri.c.x, tri.c.y)
                triPath.close()
                drawPath(path = triPath, color = tri.color, style = Fill)
            }
        } else {
            if (renderMode == RenderMode.WIREFRAME && model.faces.isNotEmpty()) {
                val faceStride = (model.faces.size / 4200).coerceAtLeast(1)
                for (i in model.faces.indices step faceStride) {
                    val f = model.faces[i]
                    if (f.i0 >= points.size || f.i1 >= points.size || f.i2 >= points.size) continue
                    val a = project(points[f.i0].x, points[f.i0].y, points[f.i0].z) ?: continue
                    val b = project(points[f.i1].x, points[f.i1].y, points[f.i1].z) ?: continue
                    val c = project(points[f.i2].x, points[f.i2].y, points[f.i2].z) ?: continue
                    drawLine(wireColor, a.first, b.first, strokeWidth = 1.2f)
                    drawLine(wireColor, b.first, c.first, strokeWidth = 1.2f)
                    drawLine(wireColor, c.first, a.first, strokeWidth = 1.2f)
                }
            }

            val pointStride = (points.size / 9500).coerceAtLeast(1)
            for (i in points.indices step pointStride) {
                val pt = points[i]
                val projected = project(pt.x, pt.y, pt.z) ?: continue
                val (screenPos, depth) = projected
                if (screenPos.x < -12f || screenPos.x > width + 12f || screenPos.y < -12f || screenPos.y > height + 12f) {
                    continue
                }
                val color = when (renderMode) {
                    RenderMode.SHADED_SURFACE -> Color(pt.r, pt.g, pt.b, 245)
                    RenderMode.COLOR_CLOUD -> Color(pt.r, pt.g, pt.b, 240)
                    RenderMode.WIREFRAME -> wireColor.copy(alpha = 0.8f)
                    RenderMode.HEIGHT_HEATMAP -> heightHeatmapColor(((pt.y - minY) / spanY).coerceIn(0f, 1f))
                }
                val baseSize = when (renderMode) {
                    RenderMode.SHADED_SURFACE -> 6.4f
                    RenderMode.WIREFRAME -> 2.4f
                    else -> 4.2f
                }
                val radius = (baseSize * (3.8f / depth.coerceAtLeast(0.6f))).coerceIn(1.5f, 9.5f)
                drawCircle(color = color, radius = radius, center = screenPos)
            }
        }

        // 3. Opt-in Shaded 3D Semantic Bounding Volumes & Floating Labels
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
                ).map { project(it.x, it.y, it.z)?.first }

                val valid = corners.filterNotNull()
                if (valid.size >= 4) {
                    val minX = valid.minOf { it.x }
                    val maxX = valid.maxOf { it.x }
                    val minYBox = valid.minOf { it.y }
                    val maxYBox = valid.maxOf { it.y }

                    // Subtle shaded surface tint over object volume
                    drawRoundRect(
                        color = accent.copy(alpha = if (isFocused) 0.24f else 0.12f),
                        topLeft = Offset(minX, minYBox),
                        size = Size((maxX - minX).coerceAtLeast(10f), (maxYBox - minYBox).coerceAtLeast(10f)),
                        cornerRadius = CornerRadius(6.dp.toPx())
                    )

                    val edges = listOf(
                        0 to 1, 1 to 2, 2 to 3, 3 to 0,
                        4 to 5, 5 to 6, 6 to 7, 7 to 4,
                        0 to 4, 1 to 5, 2 to 6, 3 to 7
                    )
                    val sw = if (isFocused) 2.5.dp.toPx() else 1.4.dp.toPx()
                    for ((a, b) in edges) {
                        val pa = corners[a] ?: continue
                        val pb = corners[b] ?: continue
                        drawLine(accent.copy(alpha = if (isFocused) 0.95f else 0.72f), pa, pb, strokeWidth = sw)
                    }

                    // Floating tag pill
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

        // 4. Saved 3D Measurement Pins & Laser Lines
        for (m in measurements) {
            val sProj = project(m.start.x, m.start.y, m.start.z)
            val eProj = project(m.end.x, m.end.y, m.end.z)
            if (sProj != null && eProj != null) {
                drawLine(
                    color = measureColor,
                    start = sProj.first,
                    end = eProj.first,
                    strokeWidth = 3.2.dp.toPx(),
                    cap = StrokeCap.Round
                )
                drawCircle(color = measureColor, radius = 7.dp.toPx(), center = sProj.first)
                drawCircle(color = Color.White, radius = 3.dp.toPx(), center = sProj.first)
                drawCircle(color = measureColor, radius = 7.dp.toPx(), center = eProj.first)
                drawCircle(color = Color.White, radius = 3.dp.toPx(), center = eProj.first)
            }
        }

        // 5. Pending Pin A marker when in Measure Mode
        if (isMeasureMode && pendingMeasureStart != null) {
            val pProj = project(pendingMeasureStart.x, pendingMeasureStart.y, pendingMeasureStart.z)
            if (pProj != null) {
                drawCircle(
                    color = measureColor.copy(alpha = 0.35f),
                    radius = 16.dp.toPx(),
                    center = pProj.first
                )
                drawCircle(
                    color = measureColor,
                    radius = 7.dp.toPx(),
                    center = pProj.first
                )
            }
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
    val surfaceColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)

    Box(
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
                        val raw = knobOffset + dragAmount
                        val dist = hypot(raw.x, raw.y)
                        val clamped = if (dist > maxRadius && dist > 0f) {
                            Offset(raw.x / dist * maxRadius, raw.y / dist * maxRadius)
                        } else raw
                        knobOffset = clamped
                        onMove(clamped.x / maxRadius, clamped.y / maxRadius)
                    }
                )
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val c = Offset(size.width * 0.5f, size.height * 0.5f)
            drawCircle(color = surfaceColor, radius = size.minDimension * 0.48f, center = c)
            drawCircle(
                color = cyan.copy(alpha = 0.5f),
                radius = size.minDimension * 0.48f,
                center = c,
                style = Stroke(width = 2.dp.toPx())
            )
            drawCircle(
                color = cyan,
                radius = 18.dp.toPx(),
                center = c + knobOffset
            )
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
        modifier = modifier,
        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(
            1.dp,
            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
        ),
        onClick = onClick
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(vertical = 10.dp, horizontal = 4.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun isArCoreAvailable(context: Context): Boolean {
    return try {
        ArCoreApk.getInstance().checkAvailability(context) == ArCoreApk.Availability.SUPPORTED_INSTALLED
    } catch (_: Throwable) {
        false
    }
}

private fun projectWorldToScreen(
    wx: Float,
    wy: Float,
    wz: Float,
    modelCenter: Vec3,
    rig: CameraRigState,
    cameraMode: CameraControlMode,
    width: Float,
    height: Float,
    focal: Float
): Pair<Offset, Float>? {
    val camX: Float
    val camY: Float
    val camZ: Float

    if (cameraMode == CameraControlMode.ORBIT) {
        val rx = wx - (modelCenter.x + rig.panX)
        val ry = wy - (modelCenter.y + rig.panY)
        val rz = wz - (modelCenter.z + rig.panZ)

        val cosY = cos(rig.orbitYaw)
        val sinY = sin(rig.orbitYaw)
        val x1 = rx * cosY - rz * sinY
        val z1 = rx * sinY + rz * cosY

        val cosP = cos(rig.orbitPitch)
        val sinP = sin(rig.orbitPitch)
        val y2 = ry * cosP - z1 * sinP
        val z2 = ry * sinP + z1 * cosP

        camX = x1
        camY = y2
        camZ = z2 + rig.orbitDistance
    } else {
        val dx = wx - (modelCenter.x + rig.fpEyeX)
        val dy = wy - rig.fpEyeY
        val dz = wz - (modelCenter.z + rig.fpEyeZ)

        val cosY = cos(-rig.fpYaw)
        val sinY = sin(-rig.fpYaw)
        val x1 = dx * cosY - dz * sinY
        val z1 = dx * sinY + dz * cosY

        val cosP = cos(-rig.fpPitch)
        val sinP = sin(-rig.fpPitch)
        val y2 = dy * cosP - z1 * sinP
        val z2 = dy * sinP + z1 * cosP

        camX = x1
        camY = y2
        camZ = -z2
    }

    if (camZ <= 0.18f) return null
    val sx = width * 0.5f + (camX * focal) / camZ
    val sy = height * 0.5f - (camY * focal) / camZ
    return Offset(sx, sy) to camZ
}

private fun pickNearestWorldPoint(
    tap: Offset,
    width: Float,
    height: Float,
    model: ReconstructedModel,
    rig: CameraRigState,
    cameraMode: CameraControlMode
): Vec3? {
    val focal = max(width, height) * 0.85f
    val center = model.bounds.center
    var bestPoint: Vec3? = null
    var bestScore = Float.POSITIVE_INFINITY
    val maxTapRadiusPx = 72f

    for (pt in model.points) {
        val proj = projectWorldToScreen(
            wx = pt.x,
            wy = pt.y,
            wz = pt.z,
            modelCenter = center,
            rig = rig,
            cameraMode = cameraMode,
            width = width,
            height = height,
            focal = focal
        ) ?: continue
        val distPx = hypot(proj.first.x - tap.x, proj.first.y - tap.y)
        if (distPx <= maxTapRadiusPx) {
            val score = distPx + proj.second * 1.5f
            if (score < bestScore) {
                bestScore = score
                bestPoint = pt.toVec3()
            }
        }
    }
    return bestPoint
}

private fun heightHeatmapColor(t: Float): Color {
    return when {
        t < 0.33f -> {
            val k = t / 0.33f
            Color(
                red = 0f,
                green = 0.55f + 0.35f * k,
                blue = 1.0f - 0.15f * k,
                alpha = 0.96f
            )
        }
        t < 0.66f -> {
            val k = (t - 0.33f) / 0.33f
            Color(
                red = 0.13f + 0.78f * k,
                green = 0.90f - 0.12f * k,
                blue = 0.85f - 0.70f * k,
                alpha = 0.96f
            )
        }
        else -> {
            val k = (t - 0.66f) / 0.34f
            Color(
                red = 0.91f + 0.09f * k,
                green = 0.78f - 0.48f * k,
                blue = 0.15f + 0.25f * k,
                alpha = 0.96f
            )
        }
    }
}
