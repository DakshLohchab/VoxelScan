package com.example.ui.scanner

import android.Manifest
import android.content.pm.PackageManager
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
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Fill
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
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.spatial.CaptureMode
import com.example.spatial.DetectedPlane3D
import com.example.spatial.PlaneRole
import com.example.spatial.Point3D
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
import kotlin.math.cos
import kotlin.math.sin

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
        // 1. Live ARCore ARScene OR CameraX Preview + Fallback Depth Radar Backdrop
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
                    .background(MaterialTheme.colorScheme.background.copy(alpha = if (hasCameraPermission) 0.52f else 1f))
            )
        }

        // 2. AR-Matrix-Aligned Shaded Plane + Surface Vertex + Opt-In Semantic Overlay
        LiveSpatialSurfaceOverlay(
            points = state.overlayPoints,
            detectedPlanes = state.detectedPlanes,
            detectedObjects = state.detectedObjects,
            detectObjectsEnabled = state.detectObjectsEnabled,
            viewMatrix = state.cameraViewMatrix,
            projMatrix = state.cameraProjMatrix,
            cameraPos = state.cameraPos,
            isArCoreMode = state.captureMode == CaptureMode.ARCORE_DEPTH,
            sweepAngleRad = state.sweepAngleRad,
            isScanning = state.capturePhase == CapturePhase.SCANNING,
            modifier = Modifier.fillMaxSize()
        )

        // 3. Top Floating Telemetry HUD (Back + Health + Opt-in Detect Objects Toggle + Stats)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp)
                .align(Alignment.TopCenter),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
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
                    isScanning = state.capturePhase == CapturePhase.SCANNING
                )

                // Strictly Opt-in Detect Objects Toggle (OFF by default)
                FilterChip(
                    selected = state.detectObjectsEnabled,
                    onClick = viewModel::toggleDetectObjects,
                    label = {
                        Text(
                            text = if (state.detectObjectsEnabled) "Detect ON" else "Detect OFF",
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

            // Live Surface Triangles, Vertices & Pose Telemetry Strip
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.align(Alignment.CenterHorizontally)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TelemetryStat(
                        label = "SURFACES",
                        value = numFmt.format(state.triangleCount),
                        accent = MaterialTheme.colorScheme.secondary
                    )
                    TelemetryStat(
                        label = "POINTS",
                        value = numFmt.format(state.pointCount),
                        accent = MaterialTheme.colorScheme.primary
                    )
                    TelemetryStat(
                        label = "PLANES",
                        value = state.detectedPlanes.size.toString(),
                        accent = MaterialTheme.colorScheme.tertiary
                    )
                    TelemetryStat(
                        label = "TIME",
                        value = formatDuration(state.elapsedSeconds),
                        accent = MaterialTheme.colorScheme.onSurface
                    )
                }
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

        // 4. Bottom Floating Capture Dock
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
                                text = "Building shaded 3D surfaces & exporting PLY…",
                                style = MaterialTheme.typography.labelLarge,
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
            title = { Text("Build & Save 3D Scan") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "${numFmt.format(state.triangleCount)} surface triangles & ${numFmt.format(state.pointCount)} voxels ready for shaded 3D export.",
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
private fun ArCoreLiveViewport(
    onFrame: (Session, Frame) -> Unit,
    onArUnavailable: () -> Unit
) {
    val engine = rememberEngine()
    ARScene(
        modifier = Modifier.fillMaxSize(),
        engine = engine,
        planeRenderer = true,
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
private fun LiveSpatialSurfaceOverlay(
    points: List<Point3D>,
    detectedPlanes: List<DetectedPlane3D>,
    detectedObjects: List<SemanticObject3D>,
    detectObjectsEnabled: Boolean,
    viewMatrix: FloatArray?,
    projMatrix: FloatArray?,
    cameraPos: Vec3,
    isArCoreMode: Boolean,
    sweepAngleRad: Float,
    isScanning: Boolean,
    modifier: Modifier = Modifier
) {
    val textMeasurer = rememberTextMeasurer()
    val infiniteTransition = rememberInfiniteTransition(label = "lidar_pulse")
    val pulse by infiniteTransition.animateFloat(
        initialValue = 0.25f,
        targetValue = 0.9f,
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
        val reticleRadius = size.minDimension * 0.22f

        val useRealArMatrix = isArCoreMode && viewMatrix != null && projMatrix != null

        fun projectWorld(v: Vec3): Offset? {
            return if (useRealArMatrix) {
                ArProjectionUtils.projectWorldPointWithArMatrix(
                    world = v,
                    viewMatrix = viewMatrix!!,
                    projMatrix = projMatrix!!,
                    viewportWidth = size.width,
                    viewportHeight = size.height
                )
            } else {
                val scale = size.minDimension * 0.18f
                val cosY = cos(sweepAngleRad * 0.35f + 0.55f)
                val sinY = sin(sweepAngleRad * 0.35f + 0.55f)
                val cosP = cos(0.42f)
                val sinP = sin(0.42f)
                val x1 = v.x * cosY - v.z * sinY
                val z1 = v.x * sinY + v.z * cosY
                val y2 = (v.y - 1.2f) * cosP - z1 * sinP
                val depth = (z1 * cosP + (v.y - 1.2f) * sinP + 5.2f).coerceAtLeast(1.2f)
                val perspective = 4.6f / depth
                Offset(cx + x1 * scale * perspective, cy - y2 * scale * perspective)
            }
        }

        // 1. Shaded ARCore Plane Polygons (Floor, Tabletops, Walls) locked directly to physical room
        if (useRealArMatrix) {
            for (plane in detectedPlanes) {
                if (plane.polygonWorld.size < 3) continue
                val verts = plane.polygonWorld.mapNotNull { projectWorld(it) }
                if (verts.size < 3) continue
                val path = Path().apply {
                    moveTo(verts.first().x, verts.first().y)
                    for (i in 1 until verts.size) lineTo(verts[i].x, verts[i].y)
                    close()
                }
                val (fill, stroke) = when (plane.role) {
                    PlaneRole.TABLE_SURFACE -> cyan.copy(alpha = 0.22f) to cyan.copy(alpha = 0.78f)
                    PlaneRole.FLOOR -> emerald.copy(alpha = 0.14f) to emerald.copy(alpha = 0.55f)
                    PlaneRole.WALL -> Color(0xFF5490FF).copy(alpha = 0.15f) to Color(0xFF5490FF).copy(alpha = 0.55f)
                    PlaneRole.CEILING -> Color(0xFF8AA4C8).copy(alpha = 0.08f) to Color(0xFF8AA4C8).copy(alpha = 0.3f)
                }
                drawPath(path = path, color = fill, style = Fill)
                drawPath(path = path, color = stroke, style = Stroke(width = 1.6.dp.toPx()))
            }
        }

        // 2. Subtle LiDAR Scanning Reticle
        drawCircle(
            color = cyan.copy(alpha = if (isScanning) pulse * 0.40f else 0.18f),
            radius = reticleRadius,
            center = Offset(cx, cy),
            style = Stroke(width = 1.8.dp.toPx())
        )
        if (isScanning && !useRealArMatrix) {
            val laserEndX = cx + cos(sweepAngleRad) * reticleRadius * 1.12f
            val laserEndY = cy + sin(sweepAngleRad) * reticleRadius * 1.12f
            drawLine(
                color = emerald.copy(alpha = 0.65f),
                start = Offset(cx, cy),
                end = Offset(laserEndX, laserEndY),
                strokeWidth = 2.dp.toPx()
            )
        }

        // 3. Camera-locked Depth Surface Samples
        if (points.isNotEmpty()) {
            for (p in points) {
                val screen = projectWorld(p.toVec3()) ?: continue
                if (screen.x in 0f..size.width && screen.y in 0f..size.height) {
                    val ptColor = Color(
                        red = (p.r * 0.72f + 0f * 0.28f).toInt().coerceIn(0, 255),
                        green = (p.g * 0.72f + 229f * 0.28f).toInt().coerceIn(0, 255),
                        blue = (p.b * 0.72f + 255f * 0.28f).toInt().coerceIn(0, 255),
                        alpha = 200
                    )
                    drawCircle(
                        color = ptColor,
                        radius = if (useRealArMatrix) 3.2f else 3.0f,
                        center = screen
                    )
                }
            }
        }

        // 4. Opt-in Shaded Object Bounding Labels (ONLY when Detect Objects is toggled ON)
        if (detectObjectsEnabled) {
            for (obj in detectedObjects) {
                val screenCenter = projectWorld(obj.center) ?: continue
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

                drawCircle(color = accent.copy(alpha = 0.26f), radius = 14.dp.toPx(), center = screenCenter)
                drawCircle(color = accent, radius = 5.dp.toPx(), center = screenCenter)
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
    isScanning: Boolean
) {
    val (label, dotColor) = when (health) {
        TrackingHealth.OPTIMAL -> stringResource(R.string.tracking_optimal) to MaterialTheme.colorScheme.secondary
        TrackingHealth.MOVE_SLOWLY -> stringResource(R.string.tracking_move_slowly) to MaterialTheme.colorScheme.tertiary
        TrackingHealth.LOW_LIGHT -> stringResource(R.string.tracking_low_light) to MaterialTheme.colorScheme.error
        TrackingHealth.INSUFFICIENT_FEATURES -> "Aim at textured surfaces" to MaterialTheme.colorScheme.tertiary
        TrackingHealth.INITIALIZING -> stringResource(R.string.tracking_initializing) to MaterialTheme.colorScheme.primary
        TrackingHealth.SIMULATION_FALLBACK -> stringResource(R.string.tracking_simulation_fallback) to MaterialTheme.colorScheme.tertiary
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
