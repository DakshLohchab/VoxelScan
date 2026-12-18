package com.example.ui.scanner

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Height
import androidx.compose.material.icons.filled.Straighten
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.spatial.GeminiRoomAudit
import com.example.spatial.LiveMeasureToolMode
import com.example.spatial.LiveScannerMeasurement
import com.example.spatial.ReadinessVerdict
import com.example.spatial.RoomCoverageState
import com.example.spatial.Vec3
import com.example.vision.ArProjectionUtils
import java.util.Locale

/**
 * Interactive 3D Tap-to-Measure overlay rendered directly over the live CameraX / ARCore viewport.
 * Projects placed 3D Distance spans and vertical Height plumb-lines onto the live camera feed and
 * intercepts screen taps whenever [measureToolMode] is active.
 */
@Composable
fun LiveCameraMeasureOverlay(
    measureToolMode: LiveMeasureToolMode,
    pendingStart: Vec3?,
    measurements: List<LiveScannerMeasurement>,
    viewMatrix: FloatArray?,
    projMatrix: FloatArray?,
    onTapNormalized: (normX: Float, normY: Float, width: Float, height: Float) -> Unit,
    modifier: Modifier = Modifier
) {
    val textMeasurer = rememberTextMeasurer()
    val distanceColor = MaterialTheme.colorScheme.primary
    val heightColor = MaterialTheme.colorScheme.tertiary
    val activeAccent = if (measureToolMode == LiveMeasureToolMode.HEIGHT) heightColor else distanceColor
    val badgeBg = MaterialTheme.colorScheme.surface.copy(alpha = 0.90f)
    val badgeText = MaterialTheme.colorScheme.onSurface

    val tapModifier = if (measureToolMode != LiveMeasureToolMode.OFF) {
        modifier
            .pointerInput(measureToolMode) {
                detectTapGestures { offset ->
                    val w = size.width.toFloat().coerceAtLeast(1f)
                    val h = size.height.toFloat().coerceAtLeast(1f)
                    onTapNormalized(
                        (offset.x / w).coerceIn(0f, 1f),
                        (offset.y / h).coerceIn(0f, 1f),
                        w,
                        h
                    )
                }
            }
            .testTag("scanner_live_measure_canvas")
    } else {
        modifier
    }

    Canvas(modifier = tapModifier) {
        // Aim precision crosshair when measure mode is active
        if (measureToolMode != LiveMeasureToolMode.OFF) {
            val cx = size.width * 0.5f
            val cy = size.height * 0.5f
            val arm = 12.dp.toPx()
            val gap = 4.dp.toPx()
            val sw = 2.dp.toPx()
            drawLine(activeAccent, Offset(cx - arm, cy), Offset(cx - gap, cy), strokeWidth = sw, cap = StrokeCap.Round)
            drawLine(activeAccent, Offset(cx + gap, cy), Offset(cx + arm, cy), strokeWidth = sw, cap = StrokeCap.Round)
            drawLine(activeAccent, Offset(cx, cy - arm), Offset(cx, cy - gap), strokeWidth = sw, cap = StrokeCap.Round)
            drawLine(activeAccent, Offset(cx, cy + gap), Offset(cx, cy + arm), strokeWidth = sw, cap = StrokeCap.Round)
            drawCircle(activeAccent.copy(alpha = 0.25f), radius = 16.dp.toPx(), center = Offset(cx, cy), style = Stroke(width = 1.2.dp.toPx()))
        }

        if (viewMatrix == null || projMatrix == null) return@Canvas

        // Draw pending start pin + vertical plumb laser guide if in HEIGHT mode
        if (pendingStart != null) {
            val pStart = ArProjectionUtils.projectWorldPointWithArMatrix(
                world = pendingStart,
                viewMatrix = viewMatrix,
                projMatrix = projMatrix,
                viewportWidth = size.width,
                viewportHeight = size.height
            )
            if (pStart != null) {
                drawCircle(color = activeAccent.copy(alpha = 0.28f), radius = 14.dp.toPx(), center = pStart)
                drawCircle(color = activeAccent, radius = 5.5.dp.toPx(), center = pStart)

                if (measureToolMode == LiveMeasureToolMode.HEIGHT) {
                    val plumbTop = Vec3(pendingStart.x, pendingStart.y + 2.5f, pendingStart.z)
                    val pTop = ArProjectionUtils.projectWorldPointWithArMatrix(
                        world = plumbTop,
                        viewMatrix = viewMatrix,
                        projMatrix = projMatrix,
                        viewportWidth = size.width,
                        viewportHeight = size.height
                    )
                    if (pTop != null) {
                        drawLine(
                            color = heightColor.copy(alpha = 0.78f),
                            start = pStart,
                            end = pTop,
                            strokeWidth = 2.2.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f),
                            cap = StrokeCap.Round
                        )
                    }
                }
            }
        }

        // Draw every recorded 3D Distance / Height measurement with floating metric + ft/in badge
        for (m in measurements) {
            val p1 = ArProjectionUtils.projectWorldPointWithArMatrix(
                world = m.start,
                viewMatrix = viewMatrix,
                projMatrix = projMatrix,
                viewportWidth = size.width,
                viewportHeight = size.height
            )
            val p2 = ArProjectionUtils.projectWorldPointWithArMatrix(
                world = m.end,
                viewMatrix = viewMatrix,
                projMatrix = projMatrix,
                viewportWidth = size.width,
                viewportHeight = size.height
            )
            if (p1 == null || p2 == null) continue

            val color = if (m.isHeight) heightColor else distanceColor
            drawLine(
                color = color,
                start = p1,
                end = p2,
                strokeWidth = 3.dp.toPx(),
                cap = StrokeCap.Round
            )
            drawCircle(color = color.copy(alpha = 0.26f), radius = 10.dp.toPx(), center = p1)
            drawCircle(color = color, radius = 4.5.dp.toPx(), center = p1)
            drawCircle(color = color.copy(alpha = 0.26f), radius = 10.dp.toPx(), center = p2)
            drawCircle(color = color, radius = 4.5.dp.toPx(), center = p2)

            val totalIn = (m.valueMeters * 39.3701f).toInt().coerceAtLeast(1)
            val ft = totalIn / 12
            val inch = totalIn % 12
            val prefix = if (m.isHeight) "H" else "D"
            val labelText = String.format(Locale.US, "%s %.2fm · %d'%d\"", prefix, m.valueMeters, ft, inch)
            val measured = textMeasurer.measure(
                text = labelText,
                style = TextStyle(color = badgeText, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            )
            val padH = 8.dp.toPx()
            val padV = 4.dp.toPx()
            val pillW = measured.size.width + padH * 2
            val pillH = measured.size.height + padV * 2
            val midX = (p1.x + p2.x) * 0.5f
            val midY = (p1.y + p2.y) * 0.5f
            val bx = (midX - pillW * 0.5f).coerceIn(8f, (size.width - pillW - 8f).coerceAtLeast(8f))
            val by = (midY - pillH * 0.5f).coerceIn(80.dp.toPx(), (size.height - pillH - 130.dp.toPx()).coerceAtLeast(80.dp.toPx()))

            drawRoundRect(
                color = badgeBg,
                topLeft = Offset(bx, by),
                size = Size(pillW, pillH),
                cornerRadius = CornerRadius(10.dp.toPx())
            )
            drawRoundRect(
                color = color,
                topLeft = Offset(bx, by),
                size = Size(pillW, pillH),
                cornerRadius = CornerRadius(10.dp.toPx()),
                style = Stroke(width = 1.4.dp.toPx())
            )
            drawText(measured, topLeft = Offset(bx + padH, by + padV))
        }
    }
}

/**
 * Compact floating Distance / Height measurement control bar inside the live CameraX scanner dock.
 */
@Composable
fun MeasureToolbarStrip(
    mode: LiveMeasureToolMode,
    pendingStart: Vec3?,
    measurements: List<LiveScannerMeasurement>,
    onSelectMode: (LiveMeasureToolMode) -> Unit,
    onUndo: () -> Unit,
    onClear: () -> Unit,
    onCalibrateScale: (LiveScannerMeasurement) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterChip(
                    selected = mode == LiveMeasureToolMode.DISTANCE,
                    onClick = { onSelectMode(LiveMeasureToolMode.DISTANCE) },
                    label = { Text(stringResource(R.string.measure_distance), style = MaterialTheme.typography.labelSmall) },
                    leadingIcon = {
                        Icon(Icons.Filled.Straighten, contentDescription = null, modifier = Modifier.size(15.dp))
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.primary,
                        selectedLeadingIconColor = MaterialTheme.colorScheme.primary
                    ),
                    modifier = Modifier.testTag("measure_mode_distance_chip")
                )

                FilterChip(
                    selected = mode == LiveMeasureToolMode.HEIGHT,
                    onClick = { onSelectMode(LiveMeasureToolMode.HEIGHT) },
                    label = { Text(stringResource(R.string.measure_height), style = MaterialTheme.typography.labelSmall) },
                    leadingIcon = {
                        Icon(Icons.Filled.Height, contentDescription = null, modifier = Modifier.size(15.dp))
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.tertiary,
                        selectedLeadingIconColor = MaterialTheme.colorScheme.tertiary
                    ),
                    modifier = Modifier.testTag("measure_mode_height_chip")
                )

                Spacer(modifier = Modifier.weight(1f))

                if (pendingStart != null || measurements.isNotEmpty()) {
                    IconButton(
                        onClick = onUndo,
                        modifier = Modifier
                            .size(40.dp)
                            .testTag("measure_undo_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Undo,
                            contentDescription = "Undo measurement",
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    IconButton(
                        onClick = onClear,
                        modifier = Modifier
                            .size(40.dp)
                            .testTag("measure_clear_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.DeleteOutline,
                            contentDescription = "Clear measurements",
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                }

                IconButton(
                    onClick = { onSelectMode(LiveMeasureToolMode.OFF) },
                    modifier = Modifier
                        .size(40.dp)
                        .testTag("measure_close_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = "Close measure tool",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            val latest = measurements.lastOrNull()
            if (latest != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    val kind = if (latest.isHeight) "Height" else "Distance"
                    Text(
                        text = String.format(
                            Locale.US,
                            "%s (%s): %.2f m · %d saved",
                            latest.label,
                            kind,
                            latest.valueMeters,
                            measurements.size
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    TextButton(
                        onClick = { onCalibrateScale(latest) },
                        modifier = Modifier.testTag("measure_calibrate_scale_button")
                    ) {
                        Icon(Icons.Filled.Tune, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.calibrate_room_scale),
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            } else {
                Text(
                    text = when {
                        pendingStart != null && mode == LiveMeasureToolMode.HEIGHT ->
                            "Tap the top edge directly above the pinned base point."
                        pendingStart != null ->
                            "Tap Point B anywhere on the floor, wall, or furniture."
                        mode == LiveMeasureToolMode.HEIGHT ->
                            "Tap the bottom base on the floor, then tap the top edge above it."
                        else ->
                            "Tap two points in the live camera view to measure 3D distance."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * Dialog displaying both the honest geometric 3D readiness metrics AND the free on-phone
 * Gemini Room Intelligence multimodal photo audit.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GeminiRoomAuditDialog(
    coverage: RoomCoverageState,
    photoCount: Int,
    maxPhotoCount: Int,
    calibratedWidth: Float,
    calibratedDepth: Float,
    calibratedHeight: Float,
    audit: GeminiRoomAudit?,
    isRunning: Boolean,
    error: String?,
    onRunAudit: () -> Unit,
    onDismiss: () -> Unit
) {
    val emerald = MaterialTheme.colorScheme.secondary
    val amber = MaterialTheme.colorScheme.tertiary
    val errorRed = MaterialTheme.colorScheme.error

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.AutoAwesome,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(stringResource(R.string.ai_readiness_dialog_title))
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // 1. Honest Geometric Readiness Card
                val (verdictLabel, verdictColor) = when (coverage.verdict) {
                    ReadinessVerdict.READY_FULL_3D -> "Ready for Full 3D Room" to emerald
                    ReadinessVerdict.PARTIAL -> "Partial 3D — Gaps Remaining" to amber
                    ReadinessVerdict.INSUFFICIENT -> "Not Enough Data Yet" to errorRed
                }

                Surface(
                    color = verdictColor.copy(alpha = 0.14f),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, verdictColor.copy(alpha = 0.6f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = if (coverage.verdict == ReadinessVerdict.READY_FULL_3D)
                                    Icons.Filled.CheckCircle else Icons.Filled.WarningAmber,
                                contentDescription = null,
                                tint = verdictColor,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = "$verdictLabel · ${coverage.coveragePercent}%",
                                style = MaterialTheme.typography.titleSmall,
                                color = verdictColor
                            )
                        }
                        Text(
                            text = "Walls ${coverage.wallSectorsCovered}/8 · Photos $photoCount/$maxPhotoCount (${coverage.photoSectorsCovered}/8 views) · Floor ${coverage.floorCoveragePercent}% · Scale ${String.format(Locale.US, "%.1f×%.1f×%.1fm", calibratedWidth, calibratedDepth, calibratedHeight)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (coverage.missingSummary.isNotBlank()) {
                            Text(
                                text = "Missing: ${coverage.missingSummary}",
                                style = MaterialTheme.typography.labelSmall,
                                color = amber
                            )
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                // 2. Free On-Phone Gemini AI Vision Audit
                if (isRunning) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 12.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = "Gemini is inspecting your captured room photos…",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                } else if (error != null) {
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                } else if (audit != null) {
                    val aiColor = if (audit.canBuildFull3D) emerald else amber
                    Text(
                        text = "Gemini AI Audit (${audit.roomType}): ${audit.aiReadinessPercent}% — ${if (audit.canBuildFull3D) "Can Build Full 3D" else "Keep Scanning"}",
                        style = MaterialTheme.typography.titleSmall,
                        color = aiColor
                    )
                    Text(
                        text = audit.verdictSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = String.format(
                            Locale.US,
                            "Auto-calibrated room size: %.1f m × %.1f m × %.1f m",
                            audit.estimatedWidthMeters,
                            audit.estimatedDepthMeters,
                            audit.estimatedHeightMeters
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    if (audit.missingAreas.isNotEmpty()) {
                        Text(
                            text = "Blind spots: ${audit.missingAreas.joinToString(", ")}",
                            style = MaterialTheme.typography.bodySmall,
                            color = amber
                        )
                    }
                    if (audit.detectedFixtures.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            audit.detectedFixtures.forEach { fixture ->
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Text(
                                        text = fixture,
                                        style = MaterialTheme.typography.labelSmall,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }
                    if (audit.nextScanTip.isNotBlank()) {
                        Text(
                            text = "Next tip: ${audit.nextScanTip}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                } else {
                    Text(
                        text = "Run a free on-phone Gemini vision check on your real captured room photos to verify 3D completeness, find blind spots, and auto-calibrate your room's physical dimensions.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(modifier = Modifier.height(2.dp))
                Button(
                    onClick = onRunAudit,
                    enabled = !isRunning,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("run_gemini_audit_button")
                ) {
                    Icon(Icons.Filled.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(if (audit == null) "Run Free Gemini AI Check" else "Re-Run Gemini AI Check")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Done")
            }
        }
    )
}
