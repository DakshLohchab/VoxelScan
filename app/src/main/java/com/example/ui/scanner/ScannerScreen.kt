package com.example.ui.scanner

import android.Manifest
import android.content.pm.PackageManager
import android.opengl.GLSurfaceView
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.LayersClear
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.render.GpuMeshGlRenderer
import com.example.render.createGpuMeshSurfaceView
import com.example.spatial.CaptureMode
import com.example.spatial.DepthSourceMode
import com.example.spatial.GpuMeshSnapshot
import com.example.spatial.LiveMeshOverlayMode
import com.example.spatial.SemanticCategory
import com.example.spatial.SemanticObject3D
import com.example.spatial.TrackingHealth
import com.example.spatial.Vec3
import com.example.vision.ArProjectionUtils
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.Session
import io.github.sceneview.ar.ARScene
import io.github.sceneview.rememberEngine
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ScannerScreen(
    viewModel: SpatialScannerViewModel,
    onBack: () -> Unit,
    onScanBuilt: (scanId: String) -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val numFmt = remember { NumberFormat.getIntegerInstance(Locale.US) }

    var viewportSize by remember { mutableStateOf(IntSize(1, 1)) }
    var showFinishDialog by remember { mutableStateOf(false) }
    var roomTitleDraft by remember {
        mutableStateOf(
            "Studio Scan ${SimpleDateFormat("HH:mm", Locale.US).format(Date())}"
        )
    }

    LaunchedEffect(state.capturePhase, state.savedScanId) {
        if (state.capturePhase == CapturePhase.SAVED && state.savedScanId != null) {
            onScanBuilt(state.savedScanId!!)
        }
    }

    val hasCameraPermission = remember(context) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .onSizeChanged { viewportSize = it }
    ) {
        // 1. Live ARCore ARScene OR CameraX Preview + Fallback Backdrop
        if (state.captureMode == CaptureMode.ARCORE_DEPTH && hasCameraPermission) {
            ArCoreLiveViewport(
                onFrame = { session, frame ->
                    viewModel.onArCoreFrame(
                        session = session,
                        frame = frame,
                        viewportWidth = viewportSize.width.toFloat().coerceAtLeast(1f),
                        viewportHeight = viewportSize.height.toFloat().coerceAtLeast(1f)
                    )
                },
                onArUnavailable = viewModel::switchToSimulationFallback
            )
        } else {
            if (hasCameraPermission) {
                CameraXPreviewBackdrop()
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background.copy(alpha = if (hasCameraPermission) 0.56f else 1f))
            )
        }

        // 2. Live Translucent OpenGL ES 3.0 Growing Marching Cubes Mesh Overlay (Mobile3DRecon Fig. 1 & 8)
        LiveGpuMeshArOverlay(
            mesh = state.liveMesh,
            overlayMode = state.liveMeshOverlayMode,
            viewMatrix = state.cameraViewMatrix,
            projMatrix = state.cameraProjMatrix,
            fallbackSweepAngleRad = state.sweepAngleRad,
            modifier = Modifier.fillMaxSize()
        )

        // 3. Lightweight LiDAR Reticle & Opt-In Semantic Labels Overlay
        ScannerReticleAndLabelsOverlay(
            detectedObjects = state.detectedObjects,
            detectObjectsEnabled = state.detectObjectsEnabled,
            viewMatrix = state.cameraViewMatrix,
            projMatrix = state.cameraProjMatrix,
            cameraPos = state.cameraPos,
            isArCoreMode = state.captureMode == CaptureMode.ARCORE_DEPTH,
            isScanning = state.capturePhase == CapturePhase.SCANNING,
            modifier = Modifier.fillMaxSize()
        )

        // 4. Top Floating Telemetry HUD (Back + Tracking Status + Live Mesh Toggle + Detect Toggle)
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
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.86f),
                    shape = CircleShape,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("scanner_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back to library",
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }

                TrackingStatusPill(
                    health = state.trackingHealth,
                    depthSource = state.depthSourceMode,
                    isScanning = state.capturePhase == CapturePhase.SCANNING
                )

                // Strictly Opt-in Detect Objects Toggle (OFF by default)
                FilterChip(
                    selected = state.detectObjectsEnabled,
                    onClick = viewModel::toggleDetectObjects,
                    label = {
                        Text(
                            text = if (state.detectObjectsEnabled) "Detect ON" else "Detect",
                            style = MaterialTheme.typography.labelSmall
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = if (state.detectObjectsEnabled)
                                Icons.Filled.Visibility else Icons.Filled.VisibilityOff,
                            contentDescription = "Toggle object detection",
                            modifier = Modifier.size(15.dp)
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                        labelColor = MaterialTheme.colorScheme.onSurface,
                        selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.secondary,
                        selectedLeadingIconColor = MaterialTheme.colorScheme.secondary
                    ),
                    modifier = Modifier.testTag("scanner_detect_objects_toggle")
                )
            }

            // Live Marching Cubes Mesh Telemetry Strip + Mesh Overlay Mode Toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.86f),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TelemetryStat(
                            label = "TRIS",
                            value = numFmt.format(state.triangleCount),
                            accent = MaterialTheme.colorScheme.secondary
                        )
                        TelemetryStat(
                            label = "VOXELS",
                            value = numFmt.format(state.pointCount),
                            accent = MaterialTheme.colorScheme.primary
                        )
                        TelemetryStat(
                            label = "KF",
                            value = state.keyframeCount.toString(),
                            accent = MaterialTheme.colorScheme.tertiary
                        )
                        TelemetryStat(
                            label = "TIME",
                            value = formatDuration(state.elapsedSeconds),
                            accent = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))

                FilterChip(
                    selected = state.liveMeshOverlayMode != LiveMeshOverlayMode.OFF,
                    onClick = viewModel::cycleLiveMeshOverlayMode,
                    label = {
                        Text(
                            text = when (state.liveMeshOverlayMode) {
                                LiveMeshOverlayMode.SHADED -> "Mesh"
                                LiveMeshOverlayMode.WIREFRAME -> "Wire"
                                LiveMeshOverlayMode.OFF -> "Hidden"
                            },
                            style = MaterialTheme.typography.labelSmall
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = when (state.liveMeshOverlayMode) {
                                LiveMeshOverlayMode.SHADED -> Icons.Filled.Layers
                                LiveMeshOverlayMode.WIREFRAME -> Icons.Filled.GridOn
                                LiveMeshOverlayMode.OFF -> Icons.Filled.LayersClear
                            },
                            contentDescription = "Cycle live 3D mesh overlay mode",
                            modifier = Modifier.size(15.dp)
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                        labelColor = MaterialTheme.colorScheme.onSurface,
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.primary,
                        selectedLeadingIconColor = MaterialTheme.colorScheme.primary
                    ),
                    modifier = Modifier.testTag("scanner_live_mesh_toggle")
                )
            }

            if (state.statusNotice != null) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                    shape = CircleShape,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                ) {
                    Text(
                        text = state.statusNotice.orEmpty(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                    )
                }
            }
        }

        // 5. Bottom Floating Capture Dock
        Surface(
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
            shape = RoundedCornerShape(24.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 14.dp)
                .fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (state.errorMessage != null) {
                    Text(
                        text = state.errorMessage.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                // Opt-in Gemini Vision deep identification button (only shown when user turns Detect ON)
                if (state.detectObjectsEnabled && state.capturePhase != CapturePhase.BUILDING) {
                    OutlinedButton(
                        onClick = viewModel::triggerDeepVisionIdentify,
                        enabled = !state.isRunningDeepVision,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.7f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp)
                            .testTag("scanner_identify_objects_button")
                    ) {
                        if (state.isRunningDeepVision) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.secondary
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Identifying Objects & Exit…", style = MaterialTheme.typography.labelMedium)
                        } else {
                            Icon(
                                imageVector = Icons.Filled.AutoAwesome,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.size(17.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "${stringResource(R.string.identify_objects_action)} (${state.detectedObjects.size})",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.secondary
                            )
                        }
                    }
                }

                when (state.capturePhase) {
                    CapturePhase.IDLE, CapturePhase.ERROR -> {
                        Button(
                            onClick = viewModel::startScan,
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(54.dp)
                                .testTag("start_scan_button")
                        ) {
                            Icon(Icons.Filled.FiberManualRecord, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.start_scan),
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    }

                    CapturePhase.SCANNING, CapturePhase.PAUSED -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    if (state.capturePhase == CapturePhase.SCANNING) {
                                        viewModel.pauseScan()
                                    } else {
                                        viewModel.resumeScan()
                                    }
                                },
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(52.dp)
                                    .testTag("pause_resume_scan_button")
                            ) {
                                Icon(
                                    imageVector = if (state.capturePhase == CapturePhase.SCANNING)
                                        Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                    contentDescription = null
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = if (state.capturePhase == CapturePhase.SCANNING)
                                        stringResource(R.string.pause_scan)
                                    else stringResource(R.string.resume_scan),
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }

                            Button(
                                onClick = {
                                    viewModel.pauseScan()
                                    showFinishDialog = true
                                },
                                shape = RoundedCornerShape(14.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.secondary,
                                    contentColor = MaterialTheme.colorScheme.onSecondary
                                ),
                                modifier = Modifier
                                    .weight(1.35f)
                                    .height(52.dp)
                                    .testTag("finish_build_3d_button")
                            ) {
                                Icon(Icons.Filled.Check, contentDescription = null)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = stringResource(R.string.finish_build_3d),
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        }
                    }

                    CapturePhase.BUILDING, CapturePhase.SAVED -> {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(22.dp),
                                color = MaterialTheme.colorScheme.primary,
                                strokeWidth = 2.5.dp
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(
                                text = "Smoothing TSDF mesh & exporting GLB / OBJ / PLY…",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        }
    }

    if (showFinishDialog) {
        AlertDialog(
            onDismissRequest = { showFinishDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Build & Export 3D Mesh") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "${numFmt.format(state.triangleCount)} Marching Cubes triangles from ${numFmt.format(state.pointCount)} TSDF voxels ready for GPU viewing and Blender (.glb / .obj) export.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = roomTitleDraft,
                        onValueChange = { roomTitleDraft = it.take(120) },
                        singleLine = true,
                        label = { Text("Room / Space Title") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("scan_title_input")
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showFinishDialog = false
                        viewModel.finishAndBuild3D(roomTitleDraft)
                    },
                    modifier = Modifier.testTag("confirm_build_3d_button")
                ) {
                    Text("Build 3D", color = MaterialTheme.colorScheme.primary)
                }
            },
            dismissButton = {
                TextButton(onClick = { showFinishDialog = false }) {
                    Text("Keep Scanning")
                }
            }
        )
    }
}

@Composable
private fun LiveGpuMeshArOverlay(
    mesh: GpuMeshSnapshot,
    overlayMode: LiveMeshOverlayMode,
    viewMatrix: FloatArray?,
    projMatrix: FloatArray?,
    fallbackSweepAngleRad: Float,
    modifier: Modifier = Modifier
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val renderer = remember { GpuMeshGlRenderer(isTranslucentArOverlay = true) }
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
    LaunchedEffect(viewMatrix, projMatrix, overlayMode, fallbackSweepAngleRad) {
        renderer.updateArOverlayState(
            viewMatrix = viewMatrix,
            projMatrix = projMatrix,
            overlayMode = overlayMode,
            fallbackSweepAngleRad = fallbackSweepAngleRad
        )
    }

    AndroidView(
        modifier = modifier.testTag("live_gpu_mesh_overlay"),
        factory = { ctx ->
            createGpuMeshSurfaceView(
                context = ctx,
                renderer = renderer,
                translucentOverlay = true
            ).also { view ->
                glViewRef = view
            }
        },
        update = {
            renderer.updateMesh(mesh)
            renderer.updateArOverlayState(
                viewMatrix = viewMatrix,
                projMatrix = projMatrix,
                overlayMode = overlayMode,
                fallbackSweepAngleRad = fallbackSweepAngleRad
            )
        }
    )
}

@Composable
private fun ArCoreLiveViewport(
    onFrame: (Session, Frame) -> Unit,
    onArUnavailable: () -> Unit
) {
    val engine = rememberEngine()
    ARScene(
        modifier = Modifier.fillMaxSize(),
        engine = engine,
        planeRenderer = false, // Live Marching Cubes GPU mesh replaces noisy dot planes
        sessionConfiguration = { session, config ->
            config.depthMode = if (session.isDepthModeSupported(Config.DepthMode.AUTOMATIC)) {
                Config.DepthMode.AUTOMATIC
            } else {
                Config.DepthMode.DISABLED
            }
            config.lightEstimationMode = Config.LightEstimationMode.ENVIRONMENTAL_HDR
            config.planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
        },
        onSessionFailed = {
            onArUnavailable()
        },
        onSessionUpdated = { session, frame ->
            onFrame(session, frame)
        }
    )
}

@Composable
private fun CameraXPreviewBackdrop() {
    val lifecycleOwner = LocalLifecycleOwner.current
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            val previewView = PreviewView(ctx).apply {
                scaleType = PreviewView.ScaleType.FILL_CENTER
            }
            val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
            cameraProviderFuture.addListener({
                try {
                    val provider = cameraProviderFuture.get()
                    val preview = Preview.Builder().build().also {
                        it.surfaceProvider = previewView.surfaceProvider
                    }
                    provider.unbindAll()
                    provider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview
                    )
                } catch (_: Throwable) {
                }
            }, ContextCompat.getMainExecutor(ctx))
            previewView
        }
    )
}

@Composable
private fun ScannerReticleAndLabelsOverlay(
    detectedObjects: List<SemanticObject3D>,
    detectObjectsEnabled: Boolean,
    viewMatrix: FloatArray?,
    projMatrix: FloatArray?,
    cameraPos: Vec3,
    isArCoreMode: Boolean,
    isScanning: Boolean,
    modifier: Modifier = Modifier
) {
    val textMeasurer = rememberTextMeasurer()
    val infiniteTransition = rememberInfiniteTransition(label = "lidar_pulse")
    val pulse by infiniteTransition.animateFloat(
        initialValue = 0.25f,
        targetValue = 0.85f,
        animationSpec = infiniteRepeatable(
            animation = tween(1100),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse_alpha"
    )
    val cyan = MaterialTheme.colorScheme.primary
    val emerald = MaterialTheme.colorScheme.secondary
    val amber = MaterialTheme.colorScheme.tertiary

    Canvas(modifier = modifier) {
        val cx = size.width * 0.5f
        val cy = size.height * 0.5f
        val reticleRadius = size.minDimension * 0.16f

        // Subtle center LiDAR alignment reticle
        drawCircle(
            color = cyan.copy(alpha = if (isScanning) pulse * 0.35f else 0.16f),
            radius = reticleRadius,
            center = Offset(cx, cy),
            style = Stroke(width = 1.5.dp.toPx())
        )

        // Opt-in semantic object labels ONLY when Detect Objects is toggled ON
        if (detectObjectsEnabled && isArCoreMode && viewMatrix != null && projMatrix != null) {
            for (obj in detectedObjects) {
                val screenCenter = ArProjectionUtils.projectWorldPointWithArMatrix(
                    world = obj.center,
                    viewMatrix = viewMatrix,
                    projMatrix = projMatrix,
                    viewportWidth = size.width,
                    viewportHeight = size.height
                ) ?: continue
                if (screenCenter.x !in 0f..size.width || screenCenter.y !in 0f..size.height) continue

                val accent = when {
                    obj.isExit -> emerald
                    obj.category == SemanticCategory.DESK_ITEM -> amber
                    else -> cyan
                }
                val dist = cameraPos.distanceTo(obj.center)
                val label = String.format(Locale.US, "%s · %.1fm", obj.label, dist)
                val measured = textMeasurer.measure(
                    text = label,
                    style = TextStyle(color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                )
                val padH = 8.dp.toPx()
                val padV = 4.dp.toPx()
                val pillW = measured.size.width + padH * 2
                val pillH = measured.size.height + padV * 2
                val px = (screenCenter.x - pillW * 0.5f).coerceIn(8f, (size.width - pillW - 8f).coerceAtLeast(8f))
                val py = (screenCenter.y - pillH - 12.dp.toPx()).coerceIn(96.dp.toPx(), (size.height - pillH - 120.dp.toPx()).coerceAtLeast(96.dp.toPx()))

                drawCircle(color = accent.copy(alpha = 0.25f), radius = 12.dp.toPx(), center = screenCenter)
                drawCircle(color = accent, radius = 4.5.dp.toPx(), center = screenCenter)
                drawRoundRect(
                    color = Color(0xDD080F19),
                    topLeft = Offset(px, py),
                    size = Size(pillW, pillH),
                    cornerRadius = CornerRadius(10.dp.toPx())
                )
                drawRoundRect(
                    color = accent,
                    topLeft = Offset(px, py),
                    size = Size(pillW, pillH),
                    cornerRadius = CornerRadius(10.dp.toPx()),
                    style = Stroke(width = 1.2.dp.toPx())
                )
                drawText(measured, topLeft = Offset(px + padH, py + padV))
            }
        }
    }
}

@Composable
private fun TrackingStatusPill(
    health: TrackingHealth,
    depthSource: DepthSourceMode,
    isScanning: Boolean
) {
    val depthTag = when (depthSource) {
        DepthSourceMode.ARCORE_DEPTH -> "Depth"
        DepthSourceMode.MONOCULAR_SGM -> "MVS SGM"
        DepthSourceMode.SIMULATION -> "Sim TSDF"
    }
    val (label, dotColor) = when (health) {
        TrackingHealth.OPTIMAL -> "TSDF · $depthTag" to MaterialTheme.colorScheme.secondary
        TrackingHealth.MOVE_SLOWLY -> stringResource(R.string.tracking_move_slowly) to MaterialTheme.colorScheme.tertiary
        TrackingHealth.LOW_LIGHT -> stringResource(R.string.tracking_low_light) to MaterialTheme.colorScheme.error
        TrackingHealth.INSUFFICIENT_FEATURES -> "Aim at surfaces" to MaterialTheme.colorScheme.tertiary
        TrackingHealth.INITIALIZING -> "Tracking…" to MaterialTheme.colorScheme.primary
        TrackingHealth.SIMULATION_FALLBACK -> "TSDF Sim Mode" to MaterialTheme.colorScheme.tertiary
    }

    Surface(
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
        shape = CircleShape,
        border = BorderStroke(1.dp, dotColor.copy(alpha = 0.65f)),
        modifier = Modifier.testTag("tracking_status_pill")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(9.dp)
                    .clip(CircleShape)
                    .background(if (isScanning) dotColor else dotColor.copy(alpha = 0.55f))
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun TelemetryStat(
    label: String,
    value: String,
    accent: Color
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = accent
        )
    }
}

private fun formatDuration(totalSeconds: Int): String {
    val mins = totalSeconds / 60
    val secs = totalSeconds % 60
    return String.format(Locale.US, "%02d:%02d", mins, secs)
}
