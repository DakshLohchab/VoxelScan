package com.example.spatial

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.util.Log
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Session

private const val AR_HELPER_TAG = "ArCoreHelper"

/**
 * Reliable real-device ARCore availability, Play Services for AR install/update check,
 * and defensive session configuration helper.
 *
 * Prevents physical Android phones (e.g., Xiaomi/HyperOS/MIUI/Samsung/Pixel) from ever being
 * silently diverted into Demo/Simulator mode due to transient `UNKNOWN_CHECKING` availability
 * responses or unsupported optional config flags like `ENVIRONMENTAL_HDR`.
 */
object ArCoreAvailabilityHelper {

    sealed class InstallCheckResult {
        data object Ready : InstallCheckResult()
        data object InstallRequested : InstallCheckResult()
        data class Unavailable(val reason: String) : InstallCheckResult()
    }

    /**
     * Returns `true` unless the device is explicitly known to be `UNSUPPORTED_DEVICE_NOT_CAPABLE`.
     * Crucially returns `true` for `UNKNOWN_CHECKING`, `SUPPORTED_INSTALLED`,
     * `SUPPORTED_APK_TOO_OLD`, and `SUPPORTED_NOT_INSTALLED` so physical phones ALWAYS attempt
     * real-room ARCore first instead of falling into Simulator Mode!
     */
    fun isArCoreLikelySupported(context: Context): Boolean {
        return try {
            val availability = ArCoreApk.getInstance().checkAvailability(context)
            when (availability) {
                ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE -> false
                else -> true
            }
        } catch (t: Throwable) {
            Log.w(AR_HELPER_TAG, "checkAvailability threw; defaulting to attempt real ARCore", t)
            true
        }
    }

    /**
     * Quick non-blocking check whether Google Play Services for AR is already installed right now.
     */
    fun isInstalledNow(context: Context): Boolean {
        return try {
            ArCoreApk.getInstance().checkAvailability(context) == ArCoreApk.Availability.SUPPORTED_INSTALLED
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Asynchronously refreshes ARCore availability via the official callback API.
     */
    fun checkAvailabilityAsync(context: Context, onResult: (ArCoreApk.Availability) -> Unit) {
        try {
            ArCoreApk.getInstance().checkAvailabilityAsync(context) { availability ->
                onResult(availability)
            }
        } catch (_: Throwable) {
            onResult(ArCoreApk.Availability.UNKNOWN_ERROR)
        }
    }

    /**
     * Ensures Google Play Services for AR is installed & up-to-date before mounting `ARScene`.
     */
    fun ensureArCoreInstalled(
        activity: Activity?,
        userRequestedInstall: Boolean
    ): InstallCheckResult {
        if (activity == null) return InstallCheckResult.Ready
        return try {
            val status = ArCoreApk.getInstance().requestInstall(activity, userRequestedInstall)
            when (status) {
                ArCoreApk.InstallStatus.INSTALLED -> InstallCheckResult.Ready
                ArCoreApk.InstallStatus.INSTALL_REQUESTED -> InstallCheckResult.InstallRequested
            }
        } catch (t: Throwable) {
            val msg = t.localizedMessage ?: t.javaClass.simpleName
            Log.w(AR_HELPER_TAG, "requestInstall failed: $msg", t)
            InstallCheckResult.Unavailable(
                "Google Play Services for AR is required for real-room scanning ($msg)."
            )
        }
    }

    /**
     * Configures an ARCore [Session] defensively with per-option fallbacks so mid-range ARCore
     * devices without Depth API or Environmental HDR never fail session startup.
     */
    fun configureSafeArSession(session: Session, config: Config) {
        // 1. Depth mode: AUTOMATIC -> RAW_DEPTH_ONLY -> DISABLED (Mobile3DRecon MVS SGM takes over!)
        try {
            config.depthMode = when {
                session.isDepthModeSupported(Config.DepthMode.AUTOMATIC) -> Config.DepthMode.AUTOMATIC
                session.isDepthModeSupported(Config.DepthMode.RAW_DEPTH_ONLY) -> Config.DepthMode.RAW_DEPTH_ONLY
                else -> Config.DepthMode.DISABLED
            }
        } catch (t: Throwable) {
            Log.w(AR_HELPER_TAG, "DepthMode fallback to DISABLED", t)
            try {
                config.depthMode = Config.DepthMode.DISABLED
            } catch (_: Throwable) {
            }
        }

        // 2. Plane finding: horizontal + vertical for floors, desks, and walls
        try {
            config.planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
        } catch (_: Throwable) {
            try {
                config.planeFindingMode = Config.PlaneFindingMode.HORIZONTAL
            } catch (_: Throwable) {
            }
        }

        // 3. Light estimation: ENVIRONMENTAL_HDR -> AMBIENT_INTENSITY -> DISABLED
        try {
            config.lightEstimationMode = Config.LightEstimationMode.ENVIRONMENTAL_HDR
        } catch (_: Throwable) {
            try {
                config.lightEstimationMode = Config.LightEstimationMode.AMBIENT_INTENSITY
            } catch (_: Throwable) {
            }
        }

        // 4. Auto-focus & latest camera image for crisp monocular MVS stereo matching
        try {
            config.focusMode = Config.FocusMode.AUTO
        } catch (_: Throwable) {
        }
        try {
            config.updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
        } catch (_: Throwable) {
        }
    }

    fun findActivity(context: Context): Activity? {
        var cur: Context? = context
        while (cur is ContextWrapper) {
            if (cur is Activity) return cur
            cur = cur.baseContext
        }
        return null
    }
}
