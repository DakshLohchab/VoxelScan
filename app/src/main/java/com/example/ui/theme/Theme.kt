package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val VoxelScanDarkColorScheme = darkColorScheme(
    primary = LidarCyan,
    onPrimary = OnLidarCyan,
    primaryContainer = LidarCyanContainer,
    onPrimaryContainer = OnLidarCyanContainer,
    secondary = TrackingEmerald,
    onSecondary = OnTrackingEmerald,
    secondaryContainer = TrackingEmeraldContainer,
    onSecondaryContainer = OnTrackingEmeraldContainer,
    tertiary = MeasureAmber,
    onTertiary = OnMeasureAmber,
    tertiaryContainer = MeasureAmberContainer,
    onTertiaryContainer = OnMeasureAmberContainer,
    error = AlertCrimson,
    onError = OnAlertCrimson,
    errorContainer = AlertCrimsonContainer,
    onErrorContainer = OnAlertCrimsonContainer,
    background = VoidObsidian,
    onBackground = InkPrimary,
    surface = SurfaceObsidian,
    onSurface = InkPrimary,
    surfaceVariant = SurfaceElevated,
    onSurfaceVariant = InkSecondary,
    surfaceContainerLowest = SurfaceDim,
    surfaceContainerLow = SurfaceObsidian,
    surfaceContainer = SurfaceElevated,
    surfaceContainerHigh = SurfaceHighest,
    surfaceContainerHighest = SurfaceHighest,
    outline = HudOutline,
    outlineVariant = HudOutlineSubtle
)

val VoxelScanShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun VoxelScanTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = VoxelScanDarkColorScheme,
        typography = VoxelScanTypography,
        shapes = VoxelScanShapes,
        content = content
    )
}
