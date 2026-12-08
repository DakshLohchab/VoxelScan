package com.example.render

import android.opengl.Matrix
import androidx.compose.ui.geometry.Offset
import com.example.spatial.CameraControlMode
import com.example.spatial.GpuMeshSnapshot
import com.example.spatial.Vec3
import kotlin.math.abs

/**
 * Exact 3D projection and Möller-Trumbore ray-triangle surface picking synchronized with
 * [StudioCameraMatrices] so 3D measurement pins snap accurately onto the GPU-rendered mesh.
 */
object MeshRayPicker {

    fun projectWorldToScreen(
        world: Vec3,
        viewMatrix: FloatArray,
        projMatrix: FloatArray,
        viewportWidth: Float,
        viewportHeight: Float
    ): Offset? {
        val vp = FloatArray(16)
        Matrix.multiplyMM(vp, 0, projMatrix, 0, viewMatrix, 0)
        val clip = FloatArray(4)
        Matrix.multiplyMV(clip, 0, vp, 0, floatArrayOf(world.x, world.y, world.z, 1f), 0)
        val w = clip[3]
        if (w <= 0.05f) return null
        val ndcX = clip[0] / w
        val ndcY = clip[1] / w
        val sx = (ndcX * 0.5f + 0.5f) * viewportWidth
        val sy = (0.5f - ndcY * 0.5f) * viewportHeight
        return Offset(sx, sy)
    }

    /**
     * Casts a ray through the tapped pixel and intersects all triangles of [mesh] using the
     * Möller-Trumbore algorithm, returning the closest 3D surface intersection point.
     */
    fun pickSurfacePoint(
        tap: Offset,
        viewportWidth: Float,
        viewportHeight: Float,
        mesh: GpuMeshSnapshot,
        rig: StudioCameraState,
        cameraMode: CameraControlMode
    ): Vec3? {
        if (mesh.isEmpty || viewportWidth <= 1f || viewportHeight <= 1f) return null

        val view = FloatArray(16)
        val proj = FloatArray(16)
        StudioCameraMatrices.buildViewAndProj(
            boundsCenter = mesh.bounds.center,
            rig = rig,
            cameraMode = cameraMode,
            viewportWidth = viewportWidth.toInt(),
            viewportHeight = viewportHeight.toInt(),
            outView = view,
            outProj = proj
        )

        val vp = FloatArray(16)
        val invVp = FloatArray(16)
        Matrix.multiplyMM(vp, 0, proj, 0, view, 0)
        if (!Matrix.invertM(invVp, 0, vp, 0)) return null

        val ndcX = (tap.x / viewportWidth) * 2f - 1f
        val ndcY = 1f - (tap.y / viewportHeight) * 2f

        val nearWorld = FloatArray(4)
        val farWorld = FloatArray(4)
        Matrix.multiplyMV(nearWorld, 0, invVp, 0, floatArrayOf(ndcX, ndcY, -1f, 1f), 0)
        Matrix.multiplyMV(farWorld, 0, invVp, 0, floatArrayOf(ndcX, ndcY, 1f, 1f), 0)
        if (abs(nearWorld[3]) < 1e-6f || abs(farWorld[3]) < 1e-6f) return null

        val ox = nearWorld[0] / nearWorld[3]
        val oy = nearWorld[1] / nearWorld[3]
        val oz = nearWorld[2] / nearWorld[3]
        val fx = farWorld[0] / farWorld[3]
        val fy = farWorld[1] / farWorld[3]
        val fz = farWorld[2] / farWorld[3]

        val dir = Vec3(fx - ox, fy - oy, fz - oz).normalized()
        val pos = mesh.positions
        val idx = mesh.indices

        var bestT = Float.POSITIVE_INFINITY
        var hitPoint: Vec3? = null
        val eps = 1e-6f

        var i = 0
        while (i + 2 < idx.size) {
            val o0 = idx[i] * 3
            val o1 = idx[i + 1] * 3
            val o2 = idx[i + 2] * 3

            val v0x = pos[o0]; val v0y = pos[o0 + 1]; val v0z = pos[o0 + 2]
            val e1x = pos[o1] - v0x; val e1y = pos[o1 + 1] - v0y; val e1z = pos[o1 + 2] - v0z
            val e2x = pos[o2] - v0x; val e2y = pos[o2 + 1] - v0y; val e2z = pos[o2 + 2] - v0z

            val hx = dir.y * e2z - dir.z * e2y
            val hy = dir.z * e2x - dir.x * e2z
            val hz = dir.x * e2y - dir.y * e2x
            val a = e1x * hx + e1y * hy + e1z * hz

            if (abs(a) > eps) {
                val f = 1f / a
                val sx = ox - v0x; val sy = oy - v0y; val sz = oz - v0z
                val u = f * (sx * hx + sy * hy + sz * hz)
                if (u in 0f..1f) {
                    val qx = sy * e1z - sz * e1y
                    val qy = sz * e1x - sx * e1z
                    val qz = sx * e1y - sy * e1x
                    val v = f * (dir.x * qx + dir.y * qy + dir.z * qz)
                    if (v >= 0f && u + v <= 1f) {
                        val t = f * (e2x * qx + e2y * qy + e2z * qz)
                        if (t > 0.05f && t < bestT) {
                            bestT = t
                            hitPoint = Vec3(ox + dir.x * t, oy + dir.y * t, oz + dir.z * t)
                        }
                    }
                }
            }
            i += 3
        }

        return hitPoint
    }
}
