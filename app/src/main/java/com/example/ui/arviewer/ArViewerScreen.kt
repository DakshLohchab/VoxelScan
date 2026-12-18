package com.example.ui.arviewer

import android.Manifest
import android.content.pm.PackageManager
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.DoorFront
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.Navigation
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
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
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.spatial.ArCoreAvailabilityHelper
import com.example.spatial.CaptureMode
import com.example.spatial.DetectedPlane3D
import com.example.spatial.PlaneRole
import com.example.spatial.SemanticCategory
import com.example.spatial.SemanticObject3D
import com.example.spatial.TrackingHealth
import com.example.spatial.Vec3
import com.example.vision.ArProjectionUtils
import com.google.ar.core.Plane
import io.github.sceneview.ar.ARSceneView
import io.github.sceneview.ar.node.AnchorNode
import io.github.sceneview.math.Position
import io.github.sceneview.node.CubeNode
import java.util.Locale

@Composable
fun ArViewerScreen(
    viewModel: ArViewerViewModel,
    onBack: () -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var viewportSize by remember { mutableStateOf(IntSize(1, 1)) }
    var arSceneViewRef by remember { mutableStateOf<ARSceneView?>(null) }
    val activeAnchorNodes = remember { mutableStateListOf<AnchorNode>() }

    val activity = remember(context) { ArCoreAvailabilityHelper.findActivity(context) }
    var arInstallReady by remember(context) {
        mutableStateOf(ArCoreAvailabilityHelper.isInstalledNow(context))
    }
    var requestedInstallOnce by remember { mutableStateOf(false) }
    var resumeTrigger by remember { mutableStateOf(0) }

    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                resumeTrigger++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val hasCameraPermission = remember(context, resumeTrigger) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    }

    LaunchedEffect(state.captureMode, state.arRetryCounter, hasCameraPermission, resumeTrigger) {
        if (state.captureMode == CaptureMode.ARCORE_DEPTH && hasCameraPermission) {
            when (val res = ArCoreAvailabilityHelper.ensureArCoreInstalled(activity, !requestedInstallOnce)) {
                ArCoreAvailabilityHelper.InstallCheckResult.Ready -> arInstallReady = true
                ArCoreAvailabilityHelper.InstallCheckResult.InstallRequested -> {
                    requestedInstallOnce = true
                    arInstallReady = false
                }
                is ArCoreAvailabilityHelper.InstallCheckResult.Unavailable -> {
                    arInstallReady = false
                    viewModel.onArSessionFailed(res.reason)
                }
            }
        } else {
            arInstallReady = false
        }
    }

    // Cleanup Filament ARSceneView resources on leave
    DisposableEffect(Unit) {
        onDispose {
            activeAnchorNodes.forEach { node ->
                try {
                    arSceneViewRef?.removeChildNode(node)
                    node.destroy()
                } catch (_: Throwable) {
                }
            }
            activeAnchorNodes.clear()
            try {
                arSceneViewRef?.destroy()
            } catch (_: Throwable) {
            }
            arSceneViewRef = null
        }
    }

    val activeTarget = remember(state.semanticObjects, state.activeWayfindingTargetId) {
        state.semanticObjects.firstOrNull { it.id == state.activeWayfindingTargetId }
    }
    val wayfinding = remember(
        activeTarget,
        state.cameraPos,
        state.cameraForward,
        state.cameraRight
    ) {
        activeTarget?.let { target ->
            ArProjectionUtils.computeWayfindingTelemetry(
                cameraPos = state.cameraPos,
                cameraForward = state.cameraForward,
                cameraRight = state.cameraRight,
                target = target.center
            )
        }
    }

    // When running in CameraX + Gyro AR mode (no Play Services for AR), drive live orientation from IMU
    DisposableEffect(state.captureMode) {
        if (state.captureMode != CaptureMode.CAMERAX_IMU_MVS) {
            onDispose { }
        } else {
            val tracker = com.example.spatial.CameraXImuTracker(context)
            tracker.start()
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            val ticker = object : Runnable {
                override fun run() {
                    val pose = tracker.snapshotPose(
                        viewportWidth = viewportSize.width.coerceAtLeast(1),
                        viewportHeight = viewportSize.height.coerceAtLeast(1)
                    )
                    viewModel.onImuPoseUpdate(pose)
                    handler.postDelayed(this, 33L)
                }
            }
            handler.post(ticker)
            onDispose {
                handler.removeCallbacks(ticker)
                tracker.stop()
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .onSizeChanged { viewportSize = it }
    ) {
        // 1. Live ARSceneView (Filament + ARCore) — NEVER bind CameraX in ARCORE_DEPTH mode!
        if (state.captureMode == CaptureMode.ARCORE_DEPTH) {
            if (hasCameraPermission && arInstallReady && state.arSessionError == null) {
                key(state.arRetryCounter) {
                    AndroidView(
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("ar_scene_view"),
                        factory = { ctx ->
                            ARSceneView(ctx).apply {
                                lifecycle = lifecycleOwner.lifecycle
                                planeRenderer.isEnabled = true
                                configureSession { session, config ->
                                    ArCoreAvailabilityHelper.configureSafeArSession(session, config)
                                }
                                onSessionFailed = { ex ->
                                    viewModel.onArSessionFailed(
                                        ex.localizedMessage?.takeIf { it.isNotBlank() }
                                            ?: "ARCore failed to initialize (${ex.javaClass.simpleName})."
                                    )
                                }
                                onSessionUpdated = { session, frame ->
                                    viewModel.onArFrame(
                                        session = session,
                                        frame = frame,
                                        viewportWidth = width.toFloat().coerceAtLeast(1f),
                                        viewportHeight = height.toFloat().coerceAtLeast(1f)
                                    )
                                }
                                arSceneViewRef = this
                            }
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
        } else {
            if (hasCameraPermission) {
                ArFallbackCameraPreview()
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        MaterialTheme.colorScheme.background.copy(
                            alpha = if (hasCameraPermission) 0.50f else 1f
                        )
                    )
            )
        }

        if (state.arSessionError != null) {
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f),
                shape = RoundedCornerShape(20.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.7f)),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 24.dp)
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        imageVector = Icons.Filled.WarningAmber,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.size(30.dp)
                    )
                    Text("ARCore Needs Attention", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = state.arSessionError.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = {
                            requestedInstallOnce = false
                            viewModel.retryArSession()
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().height(46.dp)
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Retry ARCore")
                    }
                    OutlinedButton(
                        onClick = viewModel::switchToSimulationFallback,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().height(44.dp)
                    ) {
                        Text("Open Demo Preview")
                    }
                }
            }
        }

        // 2. Tap-to-Place AR 3D Anchor & Shaded Plane / Semantic / Wayfinding Overlay
        ArSpatialCanvasOverlay(
            detectedPlanes = state.detectedPlanes,
            semanticObjects = state.semanticObjects,
            detectObjectsEnabled = state.detectObjectsEnabled,
            activeTarget = activeTarget,
            viewMatrix = state.cameraViewMatrix,
            projMatrix = state.cameraProjMatrix,
            cameraPos = state.cameraPos,
            isSimulation = state.captureMode == CaptureMode.SIMULATION_FALLBACK,
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(arSceneViewRef, state.loadedScan, state.captureMode) {
                    detectTapGestures { tapOffset ->
                        val arView = arSceneViewRef
                        if (arView != null && state.captureMode == CaptureMode.ARCORE_DEPTH) {
                            val placed = place3DAnchorInArSceneView(
                                arView = arView,
                                tapX = tapOffset.x,
                                tapY = tapOffset.y,
                                scan = state.loadedScan,
                                activeNodes = activeAnchorNodes
                            )
                            if (placed != null) {
                                viewModel.recordPlacedAnchor(placed)
                            }
                        } else if (state.captureMode == CaptureMode.SIMULATION_FALLBACK) {
                            val label = state.loadedScan?.title ?: "3D Marker #${state.placedAnchorLabels.size + 1}"
                            viewModel.recordPlacedAnchor(label)
                        }
                    }
                }
        )

        // 3. Top Floating Precision LiDAR HUD (Back + Title + Detect Objects Toggle + Wayfinding Banner)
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
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                        shape = CircleShape,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        IconButton(
                            onClick = onBack,
                            modifier = Modifier.testTag("ar_viewer_back_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back",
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
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)) {
                            Text(
                                text = state.loadedScan?.title ?: stringResource(R.string.ar_viewer_title),
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = arHealthLabel(state.trackingHealth, state.detectedPlanes.size),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (state.trackingHealth == TrackingHealth.OPTIMAL)
                                    MaterialTheme.colorScheme.secondary
                                else MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))

                // Strictly Opt-In Detect Objects Toggle Pill (OFF by default)
                FilterChip(
                    selected = state.detectObjectsEnabled,
                    onClick = viewModel::toggleDetectObjects,
                    label = {
                        Text(
                            text = if (state.detectObjectsEnabled) "Detect: ON" else "Detect: OFF",
                            style = MaterialTheme.typography.labelMedium
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = if (state.detectObjectsEnabled)
                                Icons.Filled.Visibility else Icons.Filled.VisibilityOff,
                            contentDescription = "Toggle object detection",
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f),
                        labelColor = MaterialTheme.colorScheme.onSurface,
                        selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.secondary,
                        selectedLeadingIconColor = MaterialTheme.colorScheme.secondary
                    ),
                    modifier = Modifier.testTag("ar_detect_objects_toggle")
                )
            }

            // Active Wayfinding Directional Compass Banner (shows turn angle & distance to Exit / Table / Pencil Box)
            if (state.detectObjectsEnabled && activeTarget != null && wayfinding != null) {
                val accent = if (activeTarget.isExit) {
                    MaterialTheme.colorScheme.secondary
                } else {
                    MaterialTheme.colorScheme.primary
                }
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.5.dp, accent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("ar_wayfinding_banner")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(accent.copy(alpha = 0.18f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Navigation,
                                contentDescription = "Wayfinding direction",
                                tint = accent,
                                modifier = Modifier
                                    .size(22.dp)
                                    .rotate(wayfinding.bearingDegrees)
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = activeTarget.label.uppercase(Locale.US),
                                style = MaterialTheme.typography.labelLarge,
                                color = accent,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = wayfinding.directionHint,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        IconButton(
                            onClick = { viewModel.selectWayfindingTarget(null) }
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Explore,
                                contentDescription = "Clear wayfinding lock",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // Status / Feedback Pill
            val banner = state.errorMessage ?: state.statusMessage
            if (banner != null) {
                Surface(
                    color = if (state.errorMessage != null)
                        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.92f)
                    else MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                    shape = CircleShape,
                    border = BorderStroke(
                        1.dp,
                        if (state.errorMessage != null)
                            MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.outlineVariant
                    ),
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                ) {
                    Text(
                        text = banner,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (state.errorMessage != null)
                            MaterialTheme.colorScheme.onErrorContainer
                        else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                    )
                }
            }
        }

        // 4. Bottom Floating AR Controls (Opt-in Object Wayfinding Chips + Gemini Vision Identify + Anchor Controls)
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 14.dp, vertical = 14.dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (state.detectObjectsEnabled && state.semanticObjects.isNotEmpty()) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("ar_detected_objects_row")
                ) {
                    items(state.semanticObjects, key = { it.id }) { obj ->
                        val isSelected = state.activeWayfindingTargetId == obj.id
                        val dist = state.cameraPos.distanceTo(obj.center)
                        val chipColor = when {
                            obj.isExit -> MaterialTheme.colorScheme.secondary
                            obj.category == SemanticCategory.DESK_ITEM -> MaterialTheme.colorScheme.tertiary
                            else -> MaterialTheme.colorScheme.primary
                        }
                        FilterChip(
                            selected = isSelected,
                            onClick = { viewModel.selectWayfindingTarget(obj.id) },
                            label = {
                                Text(
                                    text = String.format(Locale.US, "%s · %.1fm", obj.label, dist),
                                    style = MaterialTheme.typography.labelSmall
                                )
                            },
                            leadingIcon = if (obj.isExit) {
                                {
                                    Icon(
                                        imageVector = Icons.Filled.DoorFront,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            } else null,
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f),
                                labelColor = MaterialTheme.colorScheme.onSurface,
                                selectedContainerColor = chipColor.copy(alpha = 0.24f),
                                selectedLabelColor = chipColor,
                                selectedLeadingIconColor = chipColor
                            )
                        )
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
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (state.detectObjectsEnabled) {
                        Button(
                            onClick = viewModel::triggerDeepVisionIdentify,
                            enabled = !state.isRunningDeepVision,
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("ar_identify_objects_button")
                        ) {
                            if (state.isRunningDeepVision) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Identifying Desk, Items & Exit…")
                            } else {
                                Icon(
                                    imageVector = Icons.Filled.AutoAwesome,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.identify_objects_action),
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Tap any detected surface to anchor 3D model",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "${state.detectedPlanes.size} AR planes · ${state.placedAnchorLabels.size} placed anchors",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        if (state.placedAnchorLabels.isNotEmpty()) {
                            OutlinedButton(
                                onClick = {
                                    activeAnchorNodes.forEach { node ->
                                        try {
                                            arSceneViewRef?.removeChildNode(node)
                                            node.destroy()
                                        } catch (_: Throwable) {
                                        }
                                    }
                                    activeAnchorNodes.clear()
                                    viewModel.clearPlacedAnchors()
                                },
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.testTag("ar_clear_anchors_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.DeleteSweep,
                                    contentDescription = "Clear anchors",
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Clear", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Spawns a real 6DoF Filament AnchorNode directly inside ARSceneView where the user tapped on
 * a tracked ARCore Plane, loading the actual reconstructed `.glb` 3D mesh when present on disk.
 */
private fun place3DAnchorInArSceneView(
    arView: ARSceneView,
    tapX: Float,
    tapY: Float,
    scan: com.example.data.local.ScanEntity?,
    activeNodes: MutableList<AnchorNode>
): String? {
    val frame = arView.frame ?: return null
    val hits = try {
        frame.hitTest(tapX, tapY)
    } catch (_: Throwable) {
        return null
    }
    val planeHit = hits.firstOrNull { hit ->
        val trackable = hit.trackable
        trackable is Plane && trackable.isPoseInPolygon(hit.hitPose)
    } ?: hits.firstOrNull() ?: return null

    return try {
        val anchor = planeHit.createAnchor()
        val anchorNode = AnchorNode(engine = arView.engine, anchor = anchor)

        val glbFile = scan?.glbFilePath?.let { java.io.File(it) }?.takeIf { it.exists() && it.length() > 64L }
        var placedGlb = false
        if (glbFile != null) {
            try {
                val modelInstance = arView.modelLoader.createModelInstance(glbFile)
                val modelNode = io.github.sceneview.node.ModelNode(
                    modelInstance = modelInstance,
                    scaleToUnits = 0.55f
                )
                anchorNode.addChildNode(modelNode)
                placedGlb = true
            } catch (_: Throwable) {
                placedGlb = false
            }
        }

        if (!placedGlb) {
            val boxW = scan?.widthMeters?.let { (it * 0.12f).coerceIn(0.18f, 0.55f) } ?: 0.24f
            val boxH = scan?.heightMeters?.let { (it * 0.12f).coerceIn(0.14f, 0.42f) } ?: 0.22f
            val boxD = scan?.depthMeters?.let { (it * 0.12f).coerceIn(0.18f, 0.55f) } ?: 0.24f

            val cubeMaterial = arView.materialLoader.createColorInstance(
                color = Color(0xCC00E5FF),
                metallic = 0.2f,
                roughness = 0.35f,
                reflectance = 0.5f
            )
            val cubeNode = CubeNode(
                engine = arView.engine,
                size = io.github.sceneview.math.Size(boxW, boxH, boxD),
                center = Position(0f, boxH * 0.5f, 0f),
                materialInstance = cubeMaterial
            )
            anchorNode.addChildNode(cubeNode)
        }

        arView.addChildNode(anchorNode)
        activeNodes.add(anchorNode)
        scan?.title ?: "3D Spatial Anchor #${activeNodes.size}"
    } catch (_: Throwable) {
        null
    }
}

@Composable
private fun ArSpatialCanvasOverlay(
    detectedPlanes: List<DetectedPlane3D>,
    semanticObjects: List<SemanticObject3D>,
    detectObjectsEnabled: Boolean,
    activeTarget: SemanticObject3D?,
    viewMatrix: FloatArray?,
    projMatrix: FloatArray?,
    cameraPos: Vec3,
    isSimulation: Boolean,
    modifier: Modifier = Modifier
) {
    val textMeasurer = rememberTextMeasurer()
    val cyan = MaterialTheme.colorScheme.primary
    val emerald = MaterialTheme.colorScheme.secondary
    val amber = MaterialTheme.colorScheme.tertiary

    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height

        fun project(world: Vec3): Offset? {
            if (viewMatrix != null && projMatrix != null && !isSimulation) {
                return ArProjectionUtils.projectWorldPointWithArMatrix(world, viewMatrix, projMatrix, w, h)
            }
            // Simulation fallback perspective projection
            val rel = world - cameraPos
            val depth = -rel.z
            if (depth <= 0.25f) return null
            val focal = size.minDimension * 0.95f
            val sx = w * 0.5f + (rel.x * focal) / depth
            val sy = h * 0.5f - (rel.y * focal) / depth
            return Offset(sx, sy)
        }

        // 1. Shaded AR Surface Polygons (Floors, Tabletops, Walls) — always visible so surfaces look solid
        for (plane in detectedPlanes) {
            if (plane.polygonWorld.size < 3) continue
            val projectedVerts = plane.polygonWorld.mapNotNull { project(it) }
            if (projectedVerts.size < 3) continue

            val path = Path().apply {
                moveTo(projectedVerts.first().x, projectedVerts.first().y)
                for (i in 1 until projectedVerts.size) {
                    lineTo(projectedVerts[i].x, projectedVerts[i].y)
                }
                close()
            }
            val (fillCol, strokeCol) = when (plane.role) {
                PlaneRole.TABLE_SURFACE -> cyan.copy(alpha = 0.20f) to cyan.copy(alpha = 0.75f)
                PlaneRole.FLOOR -> emerald.copy(alpha = 0.14f) to emerald.copy(alpha = 0.55f)
                PlaneRole.WALL -> Color(0xFF4F8FFF).copy(alpha = 0.14f) to Color(0xFF4F8FFF).copy(alpha = 0.50f)
                PlaneRole.CEILING -> Color(0xFF8AA4C8).copy(alpha = 0.08f) to Color(0xFF8AA4C8).copy(alpha = 0.30f)
            }
            drawPath(path = path, color = fillCol, style = Fill)
            drawPath(path = path, color = strokeCol, style = Stroke(width = 1.6.dp.toPx()))
        }

        // 2. Opt-in Shaded 3D Semantic Surfaces + Floating Labels (strictly OFF unless user enables Detect Objects)
        if (detectObjectsEnabled) {
            for (obj in semanticObjects) {
                val accent = when {
                    obj.isExit -> emerald
                    obj.category == SemanticCategory.DESK_ITEM -> amber
                    else -> cyan
                }
                val isLocked = activeTarget?.id == obj.id
                val hx = obj.size.x * 0.5f
                val hy = obj.size.y * 0.5f
                val hz = obj.size.z * 0.5f
                val c = obj.center

                val corners3D = listOf(
                    Vec3(c.x - hx, c.y - hy, c.z - hz),
                    Vec3(c.x + hx, c.y - hy, c.z - hz),
                    Vec3(c.x + hx, c.y - hy, c.z + hz),
                    Vec3(c.x - hx, c.y - hy, c.z + hz),
                    Vec3(c.x - hx, c.y + hy, c.z - hz),
                    Vec3(c.x + hx, c.y + hy, c.z - hz),
                    Vec3(c.x + hx, c.y + hy, c.z + hz),
                    Vec3(c.x - hx, c.y + hy, c.z + hz)
                )
                val projected = corners3D.map { project(it) }
                val validPts = projected.filterNotNull()
                if (validPts.size >= 4) {
                    // Draw shaded bounding envelope using projected hull rectangle + wireframe edges
                    val minX = validPts.minOf { it.x }.coerceIn(-40f, w + 40f)
                    val maxX = validPts.maxOf { it.x }.coerceIn(-40f, w + 40f)
                    val minY = validPts.minOf { it.y }.coerceIn(-40f, h + 40f)
                    val maxY = validPts.maxOf { it.y }.coerceIn(-40f, h + 40f)

                    if (maxX > 0f && minX < w && maxY > 0f && minY < h) {
                        // Shaded translucent front/volume surface
                        drawRoundRect(
                            color = accent.copy(alpha = if (isLocked) 0.24f else 0.14f),
                            topLeft = Offset(minX, minY),
                            size = Size((maxX - minX).coerceAtLeast(16f), (maxY - minY).coerceAtLeast(16f)),
                            cornerRadius = CornerRadius(8.dp.toPx())
                        )
                        // Draw 3D wireframe box edges
                        val edges = listOf(
                            0 to 1, 1 to 2, 2 to 3, 3 to 0,
                            4 to 5, 5 to 6, 6 to 7, 7 to 4,
                            0 to 4, 1 to 5, 2 to 6, 3 to 7
                        )
                        val strokeW = if (isLocked) 2.6.dp.toPx() else 1.5.dp.toPx()
                        for ((a, b) in edges) {
                            val pa = projected[a] ?: continue
                            val pb = projected[b] ?: continue
                            drawLine(
                                color = accent.copy(alpha = if (isLocked) 0.95f else 0.75f),
                                start = pa,
                                end = pb,
                                strokeWidth = strokeW,
                                cap = StrokeCap.Round
                            )
                        }

                        // Floating precision tag above object
                        val dist = cameraPos.distanceTo(c)
                        val tagText = String.format(Locale.US, "%s · %.1fm", obj.label, dist)
                        val measured = textMeasurer.measure(
                            text = tagText,
                            style = TextStyle(
                                color = Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        )
                        val padH = 8.dp.toPx()
                        val padV = 4.dp.toPx()
                        val pillW = measured.size.width + padH * 2
                        val pillH = measured.size.height + padV * 2
                        val pillX = ((minX + maxX) * 0.5f - pillW * 0.5f).coerceIn(8f, (w - pillW - 8f).coerceAtLeast(8f))
                        val pillY = (minY - pillH - 6.dp.toPx()).coerceIn(96.dp.toPx(), (h - pillH - 120.dp.toPx()).coerceAtLeast(96.dp.toPx()))

                        drawRoundRect(
                            color = Color(0xDD080F19),
                            topLeft = Offset(pillX, pillY),
                            size = Size(pillW, pillH),
                            cornerRadius = CornerRadius(10.dp.toPx())
                        )
                        drawRoundRect(
                            color = accent,
                            topLeft = Offset(pillX, pillY),
                            size = Size(pillW, pillH),
                            cornerRadius = CornerRadius(10.dp.toPx()),
                            style = Stroke(width = 1.2.dp.toPx())
                        )
                        drawText(
                            textLayoutResult = measured,
                            topLeft = Offset(pillX + padH, pillY + padV)
                        )
                    }
                }
            }

            // 3. Wayfinding Glowing Floor Ribbon to Active Target (e.g., Room Exit or Pencil Box)
            if (activeTarget != null) {
                val targetScreen = project(activeTarget.center)
                if (targetScreen != null) {
                    val accent = if (activeTarget.isExit) emerald else cyan
                    val startOrigin = Offset(w * 0.5f, h * 0.80f)
                    drawLine(
                        color = accent.copy(alpha = 0.28f),
                        start = startOrigin,
                        end = targetScreen,
                        strokeWidth = 10.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                    drawLine(
                        color = accent,
                        start = startOrigin,
                        end = targetScreen,
                        strokeWidth = 3.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                    drawCircle(
                        color = accent.copy(alpha = 0.32f),
                        radius = 18.dp.toPx(),
                        center = targetScreen
                    )
                    drawCircle(
                        color = accent,
                        radius = 7.dp.toPx(),
                        center = targetScreen
                    )
                }
            }
        }
    }
}

@Composable
private fun ArFallbackCameraPreview() {
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    var boundProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    val isDisposed = remember { java.util.concurrent.atomic.AtomicBoolean(false) }

    DisposableEffect(Unit) {
        isDisposed.set(false)
        onDispose {
            isDisposed.set(true)
            try {
                boundProvider?.unbindAll()
            } catch (_: Throwable) {
            }
            boundProvider = null
        }
    }

    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            val previewView = PreviewView(ctx).apply {
                scaleType = PreviewView.ScaleType.FILL_CENTER
            }
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener({
                try {
                    val provider = future.get()
                    if (isDisposed.get()) {
                        provider.unbindAll()
                        return@addListener
                    }
                    boundProvider = provider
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

private fun arHealthLabel(health: TrackingHealth, planeCount: Int): String {
    return when (health) {
        TrackingHealth.OPTIMAL -> "AR Locked · $planeCount surfaces tracked"
        TrackingHealth.MOVE_SLOWLY -> "Move slowly to lock AR planes"
        TrackingHealth.LOW_LIGHT -> "Low light — improve room lighting"
        TrackingHealth.INSUFFICIENT_FEATURES -> "Pan across desk, floor & doorway"
        TrackingHealth.INITIALIZING -> "Initializing ARSceneView…"
        TrackingHealth.SIMULATION_FALLBACK -> "AR Simulator Mode"
    }
}
