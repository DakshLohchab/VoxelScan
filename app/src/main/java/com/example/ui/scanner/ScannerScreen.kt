package com.example.ui.scanner

import android.Manifest
import android.content.pm.PackageManager
import android.opengl.GLSurfaceView
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import com.example.spatial.CameraXImuTracker
import com.example.spatial.CapturedArFramePacket
import java.util.concurrent.Executors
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
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.LayersClear
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Straighten
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.WarningAmber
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
import androidx.compose.runtime.key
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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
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
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.render.GpuMeshGlRenderer
import com.example.render.createGpuMeshSurfaceView
import com.example.spatial.ArCoreAvailabilityHelper
import com.example.spatial.CaptureMode
import com.example.spatial.DepthSourceMode
import com.example.spatial.GpuMeshSnapshot
import com.example.spatial.LiveMeasureToolMode
import com.example.spatial.LiveMeshOverlayMode
import com.example.spatial.ReadinessVerdict
import com.example.spatial.RoomCoverageState
import com.example.spatial.SemanticCategory
import com.example.spatial.SemanticObject3D
import com.example.spatial.TrackingHealth
import com.example.spatial.Vec3
import com.example.vision.ArProjectionUtils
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
    val activity = remember(context) { ArCoreAvailabilityHelper.findActivity(context) }
    val numFmt = remember { NumberFormat.getIntegerInstance(Locale.US) }

    var viewportSize by remember { mutableStateOf(IntSize(1, 1)) }
    var showFinishDialog by remember { mutableStateOf(false) }
    var showAiAuditDialog by remember { mutableStateOf(false) }
    var arInstallReady by remember(context) {
        mutableStateOf(ArCoreAvailabilityHelper.isInstalledNow(context))
    }
    var requestedInstallOnce by remember { mutableStateOf(false) }
    var resumeTrigger by remember { mutableStateOf(0) }
    var roomTitleDraft by remember {
        mutableStateOf(
            "Room Scan ${SimpleDateFormat("HH:mm", Locale.US).format(Date())}"
        )
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeTrigger++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(state.capturePhase, state.savedScanId) {
        if (state.capturePhase == CapturePhase.SAVED && state.savedScanId != null) {
            onScanBuilt(state.savedScanId!!)
        }
    }

    val hasCameraPermission = remember(context, resumeTrigger) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    }

    // Verify Google Play Services for AR install/update cleanly before mounting ARScene
    LaunchedEffect(state.captureMode, state.arRetryCounter, hasCameraPermission, resumeTrigger) {
        if (state.captureMode == CaptureMode.ARCORE_DEPTH && hasCameraPermission) {
            val check = ArCoreAvailabilityHelper.ensureArCoreInstalled(
                activity = activity,
                userRequestedInstall = !requestedInstallOnce
            )
            when (check) {
                ArCoreAvailabilityHelper.InstallCheckResult.Ready -> {
                    arInstallReady = true
                }
                ArCoreAvailabilityHelper.InstallCheckResult.InstallRequested -> {
                    requestedInstallOnce = true
                    arInstallReady = false
                }
                is ArCoreAvailabilityHelper.InstallCheckResult.Unavailable -> {
                    arInstallReady = false
                    viewModel.onArSessionFailed(check.reason)
                }
            }
        } else {
            arInstallReady = false
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .onSizeChanged { viewportSize = it }
    ) {
        // 1. Live Real-Room ARCore ARScene OR Automatic CameraX+IMU Real-Room Scanner OR Opt-In Demo Room
        when (state.captureMode) {
            CaptureMode.ARCORE_DEPTH -> {
                if (hasCameraPermission && arInstallReady && state.arSessionError == null) {
                    key(state.arRetryCounter) {
                        ArCoreLiveViewport(
                            onFrame = { session, frame ->
                                viewModel.onArCoreFrame(
                                    session = session,
                                    frame = frame,
                                    viewportWidth = viewportSize.width.toFloat().coerceAtLeast(1f),
                                    viewportHeight = viewportSize.height.toFloat().coerceAtLeast(1f)
                                )
                            },
                            onArSessionFailed = { reason ->
                                viewModel.onArSessionFailed(reason)
                            }
                        )
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                    )
                }
            }
            CaptureMode.CAMERAX_IMU_MVS -> {
                if (hasCameraPermission) {
                    CameraXImuLiveViewport(
                        calibratedWidthMeters = state.calibratedRoomWidthMeters,
                        calibratedDepthMeters = state.calibratedRoomDepthMeters,
                        calibratedHeightMeters = state.calibratedRoomHeightMeters,
                        shouldCapturePhoto = viewModel::shouldCaptureCameraXPhoto,
                        onPacketAndPose = { packet, pose ->
                            viewModel.onCameraXImuFrame(
                                packet = packet,
                                pose = pose,
                                viewportWidth = viewportSize.width.toFloat().coerceAtLeast(1f),
                                viewportHeight = viewportSize.height.toFloat().coerceAtLeast(1f)
                            )
                        }
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                    )
                }
            }
            CaptureMode.SIMULATION_FALLBACK -> {
                // Explicit opt-in Realistic Colorful Demo Room showcase
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background)
                )
            }
        }

        // 2. Live Translucent OpenGL ES 3.0 Growing Marching Cubes Mesh Overlay
        // Mounted ONLY once real geometry exists so ARScene/CameraX owns the display surface cleanly at startup
        if (!state.liveMesh.isEmpty && state.liveMeshOverlayMode != LiveMeshOverlayMode.OFF) {
            LiveGpuMeshArOverlay(
                mesh = state.liveMesh,
                overlayMode = state.liveMeshOverlayMode,
                viewMatrix = state.cameraViewMatrix,
                projMatrix = state.cameraProjMatrix,
                fallbackSweepAngleRad = state.sweepAngleRad,
                modifier = Modifier.fillMaxSize()
            )
        }

        // 3. Lightweight LiDAR Reticle & Opt-In Semantic Labels Overlay
        ScannerReticleAndLabelsOverlay(
            detectedObjects = state.detectedObjects,
            detectObjectsEnabled = state.detectObjectsEnabled,
            viewMatrix = state.cameraViewMatrix,
            projMatrix = state.cameraProjMatrix,
            cameraPos = state.cameraPos,
            isArCoreMode = state.captureMode != CaptureMode.SIMULATION_FALLBACK,
            isScanning = state.capturePhase == CapturePhase.SCANNING,
            modifier = Modifier.fillMaxSize()
        )

        // 3b. Live Tap-to-Measure Distance & Height 3D Overlay (CameraX + IMU & ARCore)
        if (state.captureMode != CaptureMode.SIMULATION_FALLBACK &&
            (state.measureToolMode != LiveMeasureToolMode.OFF || state.liveMeasurements.isNotEmpty())
        ) {
            LiveCameraMeasureOverlay(
                measureToolMode = state.measureToolMode,
                pendingStart = state.pendingMeasureStart,
                measurements = state.liveMeasurements,
                viewMatrix = state.cameraViewMatrix,
                projMatrix = state.cameraProjMatrix,
                onTapNormalized = viewModel::onViewportTapMeasure,
                modifier = Modifier.fillMaxSize()
            )
        }

        // 4. Transparent ARCore Recovery Card (NEVER silently falls into fake room!)
        if (state.arSessionError != null) {
            ArCoreRecoveryOverlayCard(
                reason = state.arSessionError.orEmpty(),
                onRetryArCore = {
                    requestedInstallOnce = false
                    viewModel.retryArSession()
                },
                onUseDemoRoom = viewModel::switchToExplicitDemoRoom,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 24.dp)
            )
        }

        // 5. Top Floating Telemetry HUD + Live Room Coverage Checklist & 360° Gap Radar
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
                            label = "PHOTOS",
                            value = "${state.photoCount}/${state.maxPhotoCount}",
                            accent = MaterialTheme.colorScheme.primary
                        )
                        TelemetryStat(
                            label = "TIME",
                            value = formatDuration(state.elapsedSeconds),
                            accent = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }

                Spacer(modifier = Modifier.width(6.dp))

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

                Spacer(modifier = Modifier.width(6.dp))

                // Quick switch between Real Camera Scanner and Realistic Colorful Demo Room showcase
                val isDemo = state.captureMode == CaptureMode.SIMULATION_FALLBACK
                FilterChip(
                    selected = isDemo,
                    onClick = {
                        if (isDemo) {
                            if (ArCoreAvailabilityHelper.isArCoreLikelySupported(context)) {
                                viewModel.retryArSession()
                            } else {
                                viewModel.switchToCameraXRealScanner()
                            }
                        } else {
                            viewModel.switchToExplicitDemoRoom()
                        }
                    },
                    label = {
                        Text(
                            text = stringResource(
                                if (isDemo) R.string.scanner_real_camera_chip else R.string.scanner_demo_chip
                            ),
                            style = MaterialTheme.typography.labelSmall
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                        labelColor = MaterialTheme.colorScheme.onSurface,
                        selectedContainerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.tertiary
                    ),
                    modifier = Modifier.testTag("scanner_mode_switch_chip")
                )
            }

            // Live CameraX Measure (Distance / Height) + Free Gemini AI Readiness Check Chips
            if (state.captureMode != CaptureMode.SIMULATION_FALLBACK) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val measureActive = state.measureToolMode != LiveMeasureToolMode.OFF
                    FilterChip(
                        selected = measureActive,
                        onClick = viewModel::toggleMeasureTool,
                        label = {
                            val countSuffix = if (state.liveMeasurements.isNotEmpty()) " (${state.liveMeasurements.size})" else ""
                            Text(
                                text = when (state.measureToolMode) {
                                    LiveMeasureToolMode.DISTANCE -> "Distance$countSuffix"
                                    LiveMeasureToolMode.HEIGHT -> "Height$countSuffix"
                                    LiveMeasureToolMode.OFF -> "${stringResource(R.string.tool_measure)}$countSuffix"
                                },
                                style = MaterialTheme.typography.labelSmall
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Filled.Straighten,
                                contentDescription = "Toggle live distance and height tool",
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
                        modifier = Modifier.testTag("scanner_measure_toggle")
                    )

                    FilterChip(
                        selected = state.geminiAudit != null || state.isRunningGeminiAudit,
                        onClick = {
                            showAiAuditDialog = true
                            if (state.geminiAudit == null && !state.isRunningGeminiAudit && state.photoCount > 0) {
                                viewModel.runGeminiRoomAudit()
                            }
                        },
                        label = {
                            Text(
                                text = when {
                                    state.isRunningGeminiAudit -> "AI Checking…"
                                    state.geminiAudit != null -> "AI ${state.geminiAudit!!.aiReadinessPercent}%"
                                    else -> stringResource(R.string.scanner_ai_check_chip)
                                },
                                style = MaterialTheme.typography.labelSmall
                            )
                        },
                        leadingIcon = {
                            if (state.isRunningGeminiAudit) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(13.dp),
                                    strokeWidth = 1.8.dp,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Filled.AutoAwesome,
                                    contentDescription = "Run free Gemini 3D readiness check",
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                            labelColor = MaterialTheme.colorScheme.onSurface,
                            selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.secondary,
                            selectedLeadingIconColor = MaterialTheme.colorScheme.secondary
                        ),
                        modifier = Modifier.testTag("scanner_ai_audit_button")
                    )
                }
            }

            // Live Room Coverage Checklist + 360° Gap Radar Ring (shown during scanning / paused)
            if (state.capturePhase == CapturePhase.SCANNING || state.capturePhase == CapturePhase.PAUSED) {
                LiveRoomCoverageCard(
                    coverage = state.roomCoverage,
                    onClickAudit = { showAiAuditDialog = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("scanner_coverage_card")
                )
            } else if (state.statusNotice != null && state.arSessionError == null) {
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

        // 6. Bottom Floating Capture Dock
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

                // Live Distance / Height Tap-to-Measure Controls (directly inside CameraX dock)
                if (state.measureToolMode != LiveMeasureToolMode.OFF && state.capturePhase != CapturePhase.BUILDING) {
                    MeasureToolbarStrip(
                        mode = state.measureToolMode,
                        pendingStart = state.pendingMeasureStart,
                        measurements = state.liveMeasurements,
                        onSelectMode = viewModel::setMeasureToolMode,
                        onUndo = viewModel::undoLastMeasurement,
                        onClear = viewModel::clearMeasurements,
                        onCalibrateScale = viewModel::applyMeasurementToRoomScale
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
                            enabled = state.arSessionError == null,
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
                                text = state.buildProgressLabel,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }

    if (showFinishDialog) {
        val cov = state.roomCoverage
        val emerald = MaterialTheme.colorScheme.secondary
        val amber = MaterialTheme.colorScheme.tertiary
        val errRed = MaterialTheme.colorScheme.error
        val (verdictTitle, verdictColor) = when (cov.verdict) {
            ReadinessVerdict.READY_FULL_3D -> "Ready for Full 3D Room · ${cov.coveragePercent}%" to emerald
            ReadinessVerdict.PARTIAL -> "Partial Coverage · ${cov.coveragePercent}%" to amber
            ReadinessVerdict.INSUFFICIENT -> "Low Coverage · ${cov.coveragePercent}%" to errRed
        }

        AlertDialog(
            onDismissRequest = { showFinishDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Build 3D Room Check") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state.captureMode != CaptureMode.SIMULATION_FALLBACK) {
                        Surface(
                            color = verdictColor.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, verdictColor.copy(alpha = 0.55f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = verdictTitle,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = verdictColor
                                )
                                Text(
                                    text = "Photos: ${state.photoCount}/${state.maxPhotoCount} (${cov.photoSectorsCovered}/8 views) · Walls: ${cov.wallSectorsCovered}/8 · Floor: ${cov.floorCoveragePercent}%",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                if (cov.missingSummary.isNotBlank() && cov.verdict != ReadinessVerdict.READY_FULL_3D) {
                                    Text(
                                        text = "Missing for full 3D: ${cov.missingSummary}. Unscanned walls will be auto-completed from neighboring views.",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = amber
                                    )
                                }
                                if (state.geminiAudit != null) {
                                    val ai = state.geminiAudit!!
                                    Text(
                                        text = "Gemini AI (${ai.aiReadinessPercent}%): ${ai.verdictSummary}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }

                        OutlinedButton(
                            onClick = {
                                showFinishDialog = false
                                showAiAuditDialog = true
                                viewModel.runGeminiRoomAudit()
                            },
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(42.dp)
                                .testTag("finish_dialog_ai_check_button")
                        ) {
                            Icon(Icons.Filled.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (state.geminiAudit == null) "Verify with Free Gemini AI First" else "Re-Run Gemini AI Check",
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    } else {
                        Text(
                            text = "Builds a colorful photo-textured 3D Demo Room exported to GLB, OBJ, and PLY.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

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
                    Text(
                        text = if (cov.verdict == ReadinessVerdict.READY_FULL_3D || state.captureMode == CaptureMode.SIMULATION_FALLBACK)
                            "Build Full 3D" else "Build Anyway",
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showFinishDialog = false }) {
                    Text("Keep Scanning")
                }
            }
        )
    }

    if (showAiAuditDialog) {
        GeminiRoomAuditDialog(
            coverage = state.roomCoverage,
            photoCount = state.photoCount,
            maxPhotoCount = state.maxPhotoCount,
            calibratedWidth = state.calibratedRoomWidthMeters,
            calibratedDepth = state.calibratedRoomDepthMeters,
            calibratedHeight = state.calibratedRoomHeightMeters,
            audit = state.geminiAudit,
            isRunning = state.isRunningGeminiAudit,
            error = state.geminiAuditError,
            onRunAudit = viewModel::runGeminiRoomAudit,
            onDismiss = {
                viewModel.clearGeminiAuditError()
                showAiAuditDialog = false
            }
        )
    }
}

@Composable
private fun LiveRoomCoverageCard(
    coverage: RoomCoverageState,
    onClickAudit: () -> Unit,
    modifier: Modifier = Modifier
) {
    val emerald = MaterialTheme.colorScheme.secondary
    val amber = MaterialTheme.colorScheme.tertiary
    val errRed = MaterialTheme.colorScheme.error
    val statusColor = when (coverage.verdict) {
        ReadinessVerdict.READY_FULL_3D -> emerald
        ReadinessVerdict.PARTIAL -> amber
        ReadinessVerdict.INSUFFICIENT -> errRed
    }
    val borderAccent = if (coverage.isCompleteEnough) emerald.copy(alpha = 0.65f)
    else MaterialTheme.colorScheme.outlineVariant

    Surface(
        onClick = onClickAudit,
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, borderAccent),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 360° 8-Sector Wall Coverage Radar Ring (Emerald = scanned, Amber = gap)
            Box(
                modifier = Modifier.size(44.dp),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val strokeW = 4.5.dp.toPx()
                    val pad = strokeW * 0.6f
                    val arcSize = Size(size.width - pad * 2, size.height - pad * 2)
                    val topLeft = Offset(pad, pad)
                    for (sector in 0 until 8) {
                        val covered = (coverage.sectorMask and (1 shl sector)) != 0
                        val startDeg = sector * 45f - 90f + 4f
                        drawArc(
                            color = if (covered) emerald else amber.copy(alpha = 0.42f),
                            startAngle = startDeg,
                            sweepAngle = 37f,
                            useCenter = false,
                            topLeft = topLeft,
                            size = arcSize,
                            style = Stroke(width = strokeW, cap = StrokeCap.Round)
                        )
                    }
                }
                Text(
                    text = "${coverage.coveragePercent}%",
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                    color = statusColor
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    CoverageCheckPill("Floor", coverage.floorReady, Modifier.weight(0.9f))
                    CoverageCheckPill("Walls ${coverage.wallSectorsCovered}/8", coverage.wallsReady, Modifier.weight(1.2f))
                    CoverageCheckPill("Views ${coverage.photoSectorsCovered}/8", coverage.photoCoverageReady, Modifier.weight(1.2f))
                    CoverageCheckPill(
                        label = when (coverage.verdict) {
                            ReadinessVerdict.READY_FULL_3D -> "Ready"
                            ReadinessVerdict.PARTIAL -> "Partial"
                            ReadinessVerdict.INSUFFICIENT -> "Low"
                        },
                        done = coverage.verdict == ReadinessVerdict.READY_FULL_3D,
                        modifier = Modifier.weight(0.9f)
                    )
                }
                Text(
                    text = coverage.guidanceHint,
                    style = MaterialTheme.typography.labelSmall,
                    color = statusColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun CoverageCheckPill(
    label: String,
    done: Boolean,
    modifier: Modifier = Modifier
) {
    val accent = if (done) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant
    val bg = if (done) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
    else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)

    Surface(
        color = bg,
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(
            0.8.dp,
            if (done) MaterialTheme.colorScheme.secondary.copy(alpha = 0.65f)
            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
        ),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            if (done) {
                Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(11.dp)
                )
                Spacer(modifier = Modifier.width(3.dp))
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = accent,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Clip
            )
        }
    }
}

@Composable
private fun ArCoreRecoveryOverlayCard(
    reason: String,
    onRetryArCore: () -> Unit,
    onUseDemoRoom: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f),
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.7f)),
        modifier = modifier.testTag("arcore_recovery_card")
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(
                imageVector = Icons.Filled.WarningAmber,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.size(32.dp)
            )
            Text(
                text = "ARCore Camera Needs Attention",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = reason,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Button(
                onClick = onRetryArCore,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("retry_arcore_button")
            ) {
                Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Retry Real-Room ARCore")
            }
            OutlinedButton(
                onClick = onUseDemoRoom,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp)
                    .testTag("opt_in_demo_room_button")
            ) {
                Text("Preview Demo Room Instead")
            }
        }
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
        }
    )
}

@Composable
private fun ArCoreLiveViewport(
    onFrame: (Session, Frame) -> Unit,
    onArSessionFailed: (String) -> Unit
) {
    val engine = rememberEngine()
    ARScene(
        modifier = Modifier.fillMaxSize(),
        engine = engine,
        planeRenderer = false, // Live SurfaceMeshGenerator GPU mesh replaces noisy dot planes
        sessionConfiguration = { session, config ->
            ArCoreAvailabilityHelper.configureSafeArSession(session, config)
        },
        onSessionFailed = { exception ->
            val msg = exception.localizedMessage?.takeIf { it.isNotBlank() }
                ?: "ARCore session could not start (${exception.javaClass.simpleName}). Make sure Google Play Services for AR is updated and camera access is allowed."
            onArSessionFailed(msg)
        },
        onSessionUpdated = { session, frame ->
            onFrame(session, frame)
        }
    )
}

@Composable
private fun CameraXImuLiveViewport(
    calibratedWidthMeters: Float,
    calibratedDepthMeters: Float,
    calibratedHeightMeters: Float,
    shouldCapturePhoto: () -> Boolean,
    onPacketAndPose: (CapturedArFramePacket, CameraXImuTracker.LivePoseSnapshot) -> Unit
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val tracker = remember(context) { CameraXImuTracker(context) }
    val analyzerExecutor = remember { Executors.newSingleThreadExecutor() }
    var boundProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    val isDisposed = remember { java.util.concurrent.atomic.AtomicBoolean(false) }

    LaunchedEffect(calibratedWidthMeters, calibratedDepthMeters, calibratedHeightMeters) {
        tracker.calibrateRoomDimensions(
            widthMeters = calibratedWidthMeters,
            depthMeters = calibratedDepthMeters,
            heightMeters = calibratedHeightMeters
        )
    }

    DisposableEffect(tracker) {
        isDisposed.set(false)
        tracker.start()
        onDispose {
            isDisposed.set(true)
            tracker.stop()
            try {
                boundProvider?.unbindAll()
            } catch (_: Throwable) {
            }
            boundProvider = null
            try {
                analyzerExecutor.shutdown()
            } catch (_: Throwable) {
            }
        }
    }

    AndroidView(
        modifier = Modifier
            .fillMaxSize()
            .testTag("camerax_imu_viewport"),
        factory = { ctx ->
            val previewView = PreviewView(ctx).apply {
                scaleType = PreviewView.ScaleType.FILL_CENTER
            }
            val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
            cameraProviderFuture.addListener({
                try {
                    val provider = cameraProviderFuture.get()
                    if (isDisposed.get()) {
                        provider.unbindAll()
                        return@addListener
                    }
                    boundProvider = provider
                    val preview = Preview.Builder().build().also {
                        it.surfaceProvider = previewView.surfaceProvider
                    }
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                        .build()
                    analysis.setAnalyzer(analyzerExecutor) { imageProxy ->
                        try {
                            val pair = tracker.capturePacketFromImageProxy(
                                imageProxy = imageProxy,
                                capturePhoto = shouldCapturePhoto()
                            )
                            if (pair != null) {
                                onPacketAndPose(pair.first, pair.second)
                            }
                        } catch (_: Throwable) {
                        } finally {
                            imageProxy.close()
                        }
                    }
                    provider.unbindAll()
                    provider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        analysis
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

        drawCircle(
            color = cyan.copy(alpha = if (isScanning) pulse * 0.35f else 0.16f),
            radius = reticleRadius,
            center = Offset(cx, cy),
            style = Stroke(width = 1.5.dp.toPx())
        )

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
        DepthSourceMode.ARCORE_DEPTH -> "AR Depth"
        DepthSourceMode.MONOCULAR_SGM -> "MVS SGM"
        DepthSourceMode.CAMERAX_IMU_MVS -> "Camera+IMU"
        DepthSourceMode.SIMULATION -> "Demo"
    }
    val (label, dotColor) = when (health) {
        TrackingHealth.OPTIMAL -> "Live · $depthTag" to MaterialTheme.colorScheme.secondary
        TrackingHealth.MOVE_SLOWLY -> stringResource(R.string.tracking_move_slowly) to MaterialTheme.colorScheme.tertiary
        TrackingHealth.LOW_LIGHT -> stringResource(R.string.tracking_low_light) to MaterialTheme.colorScheme.error
        TrackingHealth.INSUFFICIENT_FEATURES -> "Aim at room surfaces" to MaterialTheme.colorScheme.tertiary
        TrackingHealth.INITIALIZING -> "Tracking…" to MaterialTheme.colorScheme.primary
        TrackingHealth.SIMULATION_FALLBACK -> "Demo Room" to MaterialTheme.colorScheme.tertiary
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
