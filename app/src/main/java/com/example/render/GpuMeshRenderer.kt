package com.example.render

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import com.example.spatial.CameraControlMode
import com.example.spatial.GpuMeshSnapshot
import com.example.spatial.LiveMeshOverlayMode
import com.example.spatial.RenderMode
import com.example.spatial.Vec3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * Camera parameters for the 3D Studio OpenGL ES 3.0 GPU viewport.
 */
data class StudioCameraState(
    val orbitYaw: Float = 0.65f,
    val orbitPitch: Float = 0.46f,
    val orbitDistance: Float = 5.4f,
    val panX: Float = 0f,
    val panY: Float = 0f,
    val panZ: Float = 0f,
    val fpEyeX: Float = 0f,
    val fpEyeY: Float = 1.45f,
    val fpEyeZ: Float = 1.4f,
    val fpYaw: Float = 0f,
    val fpPitch: Float = -0.05f
)

/**
 * Computes exact OpenGL column-major View and Projection matrices shared identically between
 * the OpenGL ES 3.0 GPU renderer, 2D Compose HUD overlays (semantic labels & measurement spans),
 * and Möller-Trumbore ray-triangle picking.
 */
object StudioCameraMatrices {
    fun buildViewAndProj(
        boundsCenter: Vec3,
        rig: StudioCameraState,
        cameraMode: CameraControlMode,
        viewportWidth: Int,
        viewportHeight: Int,
        outView: FloatArray,
        outProj: FloatArray
    ) {
        val aspect = viewportWidth.coerceAtLeast(1).toFloat() / viewportHeight.coerceAtLeast(1).toFloat()
        Matrix.perspectiveM(outProj, 0, 52f, aspect, 0.06f, 60f)

        if (cameraMode == CameraControlMode.ORBIT) {
            val targetX = boundsCenter.x + rig.panX
            val targetY = boundsCenter.y + rig.panY
            val targetZ = boundsCenter.z + rig.panZ
            val cosP = cos(rig.orbitPitch)
            val sinP = sin(rig.orbitPitch)
            val cosY = cos(rig.orbitYaw)
            val sinY = sin(rig.orbitYaw)
            val eyeX = targetX + rig.orbitDistance * cosP * sinY
            val eyeY = targetY + rig.orbitDistance * sinP
            val eyeZ = targetZ + rig.orbitDistance * cosP * cosY
            Matrix.setLookAtM(
                outView, 0,
                eyeX, eyeY, eyeZ,
                targetX, targetY, targetZ,
                0f, 1f, 0f
            )
        } else {
            val eyeX = boundsCenter.x + rig.fpEyeX
            val eyeY = rig.fpEyeY
            val eyeZ = boundsCenter.z + rig.fpEyeZ
            val cosP = cos(rig.fpPitch)
            val lookX = eyeX + sin(rig.fpYaw) * cosP
            val lookY = eyeY + sin(rig.fpPitch)
            val lookZ = eyeZ - cos(rig.fpYaw) * cosP
            Matrix.setLookAtM(
                outView, 0,
                eyeX, eyeY, eyeZ,
                lookX, lookY, lookZ,
                0f, 1f, 0f
            )
        }
    }
}

/**
 * Hardware-accelerated OpenGL ES 3.0 3D Mesh Renderer.
 *
 * Renders 100% of reconstructed Marching Cubes triangles with:
 * - True 24-bit hardware Z-buffer depth testing (zero skipped triangles, zero Swiss-cheese holes).
 * - Interleaved VBO (pos + smooth normal + RGB color) & 32-bit uint IBO (supports >65k vertices).
 * - Studio hemisphere + directional key + headlamp fill + double-sided smooth Phong lighting.
 * - Instant shader switching: Shaded Surface, Studio Clay, Wireframe (`GL_LINES`), Elevation Heatmap.
 * - Optional translucent AR camera overlay mode driven directly by ARCore view/projection matrices.
 */
class GpuMeshGlRenderer(
    private val isTranslucentArOverlay: Boolean = false
) : GLSurfaceView.Renderer {

    private val stateLock = Any()

    // Pending mesh snapshot waiting for GL thread VBO upload
    private var pendingMesh: GpuMeshSnapshot? = null
    private var uploadedVersion: Long = -1L

    // Studio camera & mode state
    private var studioRig = StudioCameraState()
    private var cameraMode = CameraControlMode.ORBIT
    private var renderMode = RenderMode.SHADED_SURFACE
    private var photoShadingEnabled = true
    private var liveOverlayMode = LiveMeshOverlayMode.SHADED
    private var boundsCenter = Vec3(0f, 0f, 0f)
    private var boundsMinY = 0f
    private var boundsMaxY = 2.4f

    // External ARCore camera matrices (used when isTranslucentArOverlay = true)
    private var arViewMatrix: FloatArray? = null
    private var arProjMatrix: FloatArray? = null
    private var simOrbitAngleRad = 0f

    // GL handles
    private var meshProgram = 0
    private var gridProgram = 0
    private var vboId = 0
    private var triIboId = 0
    private var wireIboId = 0
    private var gridVboId = 0
    private var photoTextureId = 0
    private var meshStrideFloats = 9

    private var triIndexCount = 0
    private var wireIndexCount = 0
    private var gridVertexCount = 0
    private var viewportW = 1
    private var viewportH = 1

    private val viewMat = FloatArray(16)
    private val projMat = FloatArray(16)
    private val mvpMat = FloatArray(16)

    fun updateMesh(mesh: GpuMeshSnapshot) {
        synchronized(stateLock) {
            if (mesh.version != uploadedVersion || mesh.vertexCount != 0) {
                pendingMesh = mesh
                boundsCenter = mesh.bounds.center
                boundsMinY = mesh.bounds.minY
                boundsMaxY = mesh.bounds.maxY
            }
        }
    }

    fun updateStudioState(
        rig: StudioCameraState,
        camMode: CameraControlMode,
        mode: RenderMode,
        photoShading: Boolean = true
    ) {
        synchronized(stateLock) {
            studioRig = rig
            cameraMode = camMode
            renderMode = mode
            photoShadingEnabled = photoShading
        }
    }

    fun updateArOverlayState(
        viewMatrix: FloatArray?,
        projMatrix: FloatArray?,
        overlayMode: LiveMeshOverlayMode,
        fallbackSweepAngleRad: Float
    ) {
        synchronized(stateLock) {
            arViewMatrix = viewMatrix?.copyOf()
            arProjMatrix = projMatrix?.copyOf()
            liveOverlayMode = overlayMode
            simOrbitAngleRad = fallbackSweepAngleRad
        }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        if (isTranslucentArOverlay) {
            GLES30.glClearColor(0f, 0f, 0f, 0f)
        } else {
            GLES30.glClearColor(0.031f, 0.047f, 0.075f, 1.0f) // Void Obsidian studio backdrop
        }
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)
        GLES30.glDisable(GLES30.GL_CULL_FACE) // Double-sided rendering lets users view rooms from inside & outside
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)

        photoTextureId = 0
        meshProgram = buildProgram(MESH_VERTEX_SHADER, MESH_FRAGMENT_SHADER)
        gridProgram = buildProgram(GRID_VERTEX_SHADER, GRID_FRAGMENT_SHADER)

        val bufs = IntArray(4)
        GLES30.glGenBuffers(4, bufs, 0)
        vboId = bufs[0]
        triIboId = bufs[1]
        wireIboId = bufs[2]
        gridVboId = bufs[3]

        if (!isTranslucentArOverlay) {
            uploadStudioGrid(0f, 0f, 0f)
        }

        // Force re-upload if mesh arrived before GL context initialized
        synchronized(stateLock) {
            uploadedVersion = -1L
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportW = max(1, width)
        viewportH = max(1, height)
        GLES30.glViewport(0, 0, viewportW, viewportH)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

        val meshToUpload: GpuMeshSnapshot?
        val curRig: StudioCameraState
        val curCamMode: CameraControlMode
        val curRenderMode: RenderMode
        val curPhotoLit: Boolean
        val curLiveMode: LiveMeshOverlayMode
        val curCenter: Vec3
        val curMinY: Float
        val curMaxY: Float
        val curArView: FloatArray?
        val curArProj: FloatArray?
        val curSweep: Float

        synchronized(stateLock) {
            meshToUpload = if (pendingMesh != null && pendingMesh!!.version != uploadedVersion) pendingMesh else null
            curRig = studioRig
            curCamMode = cameraMode
            curRenderMode = renderMode
            curPhotoLit = photoShadingEnabled
            curLiveMode = liveOverlayMode
            curCenter = boundsCenter
            curMinY = boundsMinY
            curMaxY = boundsMaxY
            curArView = arViewMatrix
            curArProj = arProjMatrix
            curSweep = simOrbitAngleRad
        }

        if (meshToUpload != null) {
            uploadMeshBuffers(meshToUpload)
            if (!isTranslucentArOverlay) {
                uploadStudioGrid(curCenter.x, curMinY, curCenter.z)
            }
            synchronized(stateLock) {
                uploadedVersion = meshToUpload.version
            }
        }

        if (isTranslucentArOverlay && curLiveMode == LiveMeshOverlayMode.OFF) {
            return
        }

        // Build MVP matrix
        if (isTranslucentArOverlay) {
            if (curArView != null && curArProj != null) {
                System.arraycopy(curArView, 0, viewMat, 0, 16)
                System.arraycopy(curArProj, 0, projMat, 0, 16)
            } else {
                // Simulator fallback live preview orbit camera
                val aspect = viewportW.toFloat() / viewportH.toFloat()
                Matrix.perspectiveM(projMat, 0, 52f, aspect, 0.08f, 40f)
                val dist = 5.6f
                val yaw = curSweep * 0.45f + 0.65f
                val pitch = 0.48f
                Matrix.setLookAtM(
                    viewMat, 0,
                    curCenter.x + dist * cos(pitch) * sin(yaw),
                    curCenter.y + dist * sin(pitch),
                    curCenter.z + dist * cos(pitch) * cos(yaw),
                    curCenter.x, curCenter.y, curCenter.z,
                    0f, 1f, 0f
                )
            }
        } else {
            StudioCameraMatrices.buildViewAndProj(
                boundsCenter = curCenter,
                rig = curRig,
                cameraMode = curCamMode,
                viewportWidth = viewportW,
                viewportHeight = viewportH,
                outView = viewMat,
                outProj = projMat
            )
        }

        Matrix.multiplyMM(mvpMat, 0, projMat, 0, viewMat, 0)

        // 1. Draw subtle metric studio floor grid (3D viewer only)
        if (!isTranslucentArOverlay && gridVertexCount > 0) {
            drawStudioGrid()
        }

        if (triIndexCount <= 0) return

        // 2. Draw reconstructed 3D surface mesh
        GLES30.glUseProgram(meshProgram)

        val uMvp = GLES30.glGetUniformLocation(meshProgram, "uMvp")
        val uView = GLES30.glGetUniformLocation(meshProgram, "uView")
        val uMode = GLES30.glGetUniformLocation(meshProgram, "uRenderMode")
        val uAlpha = GLES30.glGetUniformLocation(meshProgram, "uAlpha")
        val uMinY = GLES30.glGetUniformLocation(meshProgram, "uMinY")
        val uSpanY = GLES30.glGetUniformLocation(meshProgram, "uSpanY")

        GLES30.glUniformMatrix4fv(uMvp, 1, false, mvpMat, 0)
        GLES30.glUniformMatrix4fv(uView, 1, false, viewMat, 0)
        GLES30.glUniform1f(uMinY, curMinY)
        GLES30.glUniform1f(uSpanY, (curMaxY - curMinY).coerceAtLeast(0.15f))

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboId)
        val stride = meshStrideFloats * Float.SIZE_BYTES
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, stride, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, stride, 3 * 4)
        GLES30.glEnableVertexAttribArray(2)
        GLES30.glVertexAttribPointer(2, 3, GLES30.GL_FLOAT, false, stride, 6 * 4)

        val showPhotos = !isTranslucentArOverlay &&
            curRenderMode == RenderMode.PHOTO_TEXTURED &&
            photoTextureId != 0
        GLES30.glUniform1i(GLES30.glGetUniformLocation(meshProgram, "uShowPhotos"), if (showPhotos) 1 else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(meshProgram, "uPhotoLit"), if (curPhotoLit) 1 else 0)
        if (showPhotos) {
            GLES30.glEnableVertexAttribArray(3)
            GLES30.glVertexAttribPointer(3, 2, GLES30.GL_FLOAT, false, stride, 9 * Float.SIZE_BYTES)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, photoTextureId)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(meshProgram, "uPhotoAtlas"), 0)
        }

        if (isTranslucentArOverlay) {
            if (curLiveMode == LiveMeshOverlayMode.SHADED) {
                // Translucent shaded AR surface (mode 4 = live AR cyan-tinted smooth shading)
                GLES30.glUniform1i(uMode, 4)
                GLES30.glUniform1f(uAlpha, 0.58f)
                GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, triIboId)
                GLES30.glDrawElements(GLES30.GL_TRIANGLES, triIndexCount, GLES30.GL_UNSIGNED_INT, 0)

                // Subtle LiDAR wireframe edge accent on top of live shaded mesh
                GLES30.glEnable(GLES30.GL_POLYGON_OFFSET_FILL)
                GLES30.glUniform1i(uMode, 2)
                GLES30.glUniform1f(uAlpha, 0.22f)
                GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, wireIboId)
                GLES30.glDrawElements(GLES30.GL_LINES, wireIndexCount, GLES30.GL_UNSIGNED_INT, 0)
                GLES30.glDisable(GLES30.GL_POLYGON_OFFSET_FILL)
            } else if (curLiveMode == LiveMeshOverlayMode.WIREFRAME) {
                GLES30.glUniform1i(uMode, 2)
                GLES30.glUniform1f(uAlpha, 0.72f)
                GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, wireIboId)
                GLES30.glDrawElements(GLES30.GL_LINES, wireIndexCount, GLES30.GL_UNSIGNED_INT, 0)
            }
        } else {
            val shaderMode = when (curRenderMode) {
                RenderMode.PHOTO_TEXTURED -> 0
                RenderMode.SHADED_SURFACE -> 0
                RenderMode.CLAY_SURFACE -> 1
                RenderMode.WIREFRAME -> 2
                RenderMode.HEIGHT_HEATMAP -> 3
            }

            if (curRenderMode == RenderMode.WIREFRAME) {
                // Draw faint dark solid core behind wireframe so back-facing edges don't clutter view
                GLES30.glEnable(GLES30.GL_POLYGON_OFFSET_FILL)
                GLES30.glPolygonOffset(1.0f, 1.0f)
                GLES30.glUniform1i(uMode, 5) // dark occlusion silhouette
                GLES30.glUniform1f(uAlpha, 0.85f)
                GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, triIboId)
                GLES30.glDrawElements(GLES30.GL_TRIANGLES, triIndexCount, GLES30.GL_UNSIGNED_INT, 0)
                GLES30.glDisable(GLES30.GL_POLYGON_OFFSET_FILL)

                GLES30.glUniform1i(uMode, 2)
                GLES30.glUniform1f(uAlpha, 0.88f)
                GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, wireIboId)
                GLES30.glDrawElements(GLES30.GL_LINES, wireIndexCount, GLES30.GL_UNSIGNED_INT, 0)
            } else {
                GLES30.glUniform1i(uMode, shaderMode)
                GLES30.glUniform1f(uAlpha, 1.0f)
                GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, triIboId)
                GLES30.glDrawElements(GLES30.GL_TRIANGLES, triIndexCount, GLES30.GL_UNSIGNED_INT, 0)
            }
        }

        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
        GLES30.glDisableVertexAttribArray(2)
        if (showPhotos) {
            GLES30.glDisableVertexAttribArray(3)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        }
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0)
    }

    private fun uploadMeshBuffers(mesh: GpuMeshSnapshot) {
        if (photoTextureId != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(photoTextureId), 0)
            photoTextureId = 0
        }
        if (mesh.isEmpty) {
            triIndexCount = 0
            wireIndexCount = 0
            return
        }

        val photo = mesh.photoTexture?.takeIf { !isTranslucentArOverlay && it.cornerUv.size == mesh.indices.size * 2 }
        photoTextureId = photo?.let { uploadPhotoAtlas(it.png) } ?: 0
        val cornerUv = if (photoTextureId != 0) photo?.cornerUv else null
        meshStrideFloats = if (cornerUv == null) 9 else 11
        val vertexCount = if (cornerUv == null) mesh.vertexCount else mesh.indices.size
        val vertexBytes = vertexCount * meshStrideFloats * Float.SIZE_BYTES
        val vboBuf = ByteBuffer.allocateDirect(vertexBytes).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (v in 0 until vertexCount) {
            val source = (if (cornerUv == null) v else mesh.indices[v]) * 3
            vboBuf.put(mesh.positions, source, 3)
            vboBuf.put(mesh.normals, source, 3)
            vboBuf.put(mesh.colors, source, 3)
            if (cornerUv != null) vboBuf.put(cornerUv, v * 2, 2)
        }
        vboBuf.position(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboId)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, vertexBytes, vboBuf, GLES30.GL_DYNAMIC_DRAW)

        val triIndices = if (cornerUv == null) mesh.indices else IntArray(mesh.indices.size) { it }
        val triBuf = ByteBuffer.allocateDirect(triIndices.size * 4)
            .order(ByteOrder.nativeOrder())
            .asIntBuffer()
            .apply {
                put(triIndices)
                position(0)
            }
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, triIboId)
        GLES30.glBufferData(
            GLES30.GL_ELEMENT_ARRAY_BUFFER,
            triIndices.size * 4,
            triBuf,
            GLES30.GL_DYNAMIC_DRAW
        )
        triIndexCount = triIndices.size

        // Build edge-line index buffer for crisp OpenGL ES 3.0 wireframe mode
        val triCount = triIndices.size / 3
        val wireIndices = IntArray(triCount * 6)
        var wi = 0
        var ti = 0
        while (ti + 2 < triIndices.size) {
            val a = triIndices[ti]
            val b = triIndices[ti + 1]
            val c = triIndices[ti + 2]
            wireIndices[wi++] = a; wireIndices[wi++] = b
            wireIndices[wi++] = b; wireIndices[wi++] = c
            wireIndices[wi++] = c; wireIndices[wi++] = a
            ti += 3
        }
        val wireBuf = ByteBuffer.allocateDirect(wireIndices.size * 4)
            .order(ByteOrder.nativeOrder())
            .asIntBuffer()
            .apply {
                put(wireIndices)
                position(0)
            }
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, wireIboId)
        GLES30.glBufferData(
            GLES30.GL_ELEMENT_ARRAY_BUFFER,
            wireIndices.size * 4,
            wireBuf,
            GLES30.GL_DYNAMIC_DRAW
        )
        wireIndexCount = wireIndices.size

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0)
    }

    private fun uploadPhotoAtlas(png: ByteArray): Int {
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(png, 0, png.size, size)
        if (size.outWidth <= 0 || size.outHeight <= 0) return 0
        val maxSize = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxSize, 0)
        val deviceMax = maxSize[0]
        if (deviceMax <= 0) return 0
        val targetMax = minOf(4096, deviceMax)
        var sampleSize = 1
        while ((size.outWidth / sampleSize) > targetMax || (size.outHeight / sampleSize) > targetMax) {
            sampleSize *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size, decodeOpts) ?: return 0
        if (bitmap.width > deviceMax || bitmap.height > deviceMax) {
            bitmap.recycle()
            return 0
        }
        val texture = IntArray(1)
        GLES30.glGenTextures(1, texture, 0)
        try {
            if (texture[0] == 0) return 0
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture[0])
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
            if (GLES30.glGetError() != GLES30.GL_NO_ERROR) {
                GLES30.glDeleteTextures(1, texture, 0)
                return 0
            }
            return texture[0]
        } finally {
            bitmap.recycle()
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        }
    }

    private fun uploadStudioGrid(centerX: Float, floorY: Float, centerZ: Float) {
        val half = 6
        val lineCount = (half * 2 + 1) * 2
        val verts = FloatArray(lineCount * 2 * 3)
        var k = 0
        val y = floorY - 0.005f
        for (i in -half..half) {
            val g = i.toFloat()
            verts[k++] = centerX + g; verts[k++] = y; verts[k++] = centerZ - half
            verts[k++] = centerX + g; verts[k++] = y; verts[k++] = centerZ + half
            verts[k++] = centerX - half; verts[k++] = y; verts[k++] = centerZ + g
            verts[k++] = centerX + half; verts[k++] = y; verts[k++] = centerZ + g
        }
        gridVertexCount = lineCount * 2
        val buf = ByteBuffer.allocateDirect(verts.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(verts)
                position(0)
            }
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, gridVboId)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, verts.size * 4, buf, GLES30.GL_STATIC_DRAW)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    private fun drawStudioGrid() {
        GLES30.glUseProgram(gridProgram)
        val uMvp = GLES30.glGetUniformLocation(gridProgram, "uMvp")
        val uColor = GLES30.glGetUniformLocation(gridProgram, "uColor")
        GLES30.glUniformMatrix4fv(uMvp, 1, false, mvpMat, 0)
        GLES30.glUniform4f(uColor, 0.0f, 0.89f, 1.0f, 0.16f)

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, gridVboId)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 3 * 4, 0)
        GLES30.glDrawArrays(GLES30.GL_LINES, 0, gridVertexCount)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    private fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertexSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        return shader
    }

    companion object {
        private const val MESH_VERTEX_SHADER = """#version 300 es
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec3 aNormal;
            layout(location = 2) in vec3 aColor;
            layout(location = 3) in vec2 aPhotoUv;

            uniform mat4 uMvp;
            uniform mat4 uView;

            out vec3 vNormal;
            out vec3 vColor;
            out vec3 vWorldPos;
            out vec3 vViewNormal;
            out vec2 vPhotoUv;

            void main() {
                vNormal = normalize(aNormal);
                vColor = aColor;
                vWorldPos = aPos;
                vViewNormal = normalize(mat3(uView) * aNormal);
                vPhotoUv = aPhotoUv;
                gl_Position = uMvp * vec4(aPos, 1.0);
            }
        """

        private const val MESH_FRAGMENT_SHADER = """#version 300 es
            precision highp float;

            in vec3 vNormal;
            in vec3 vColor;
            in vec3 vWorldPos;
            in vec3 vViewNormal;
            in vec2 vPhotoUv;

            uniform int uRenderMode; // 0=Shaded, 1=Clay, 2=Wireframe, 3=Height, 4=Live AR, 5=DarkCore
            uniform float uAlpha;
            uniform float uMinY;
            uniform float uSpanY;
            uniform bool uShowPhotos;
            uniform bool uPhotoLit;
            uniform sampler2D uPhotoAtlas;

            out vec4 fragColor;

            vec3 heightRamp(float t) {
                t = clamp(t, 0.0, 1.0);
                vec3 c0 = vec3(0.06, 0.30, 0.68);
                vec3 c1 = vec3(0.00, 0.88, 0.96);
                vec3 c2 = vec3(0.18, 0.88, 0.54);
                vec3 c3 = vec3(1.00, 0.76, 0.22);
                if (t < 0.33) return mix(c0, c1, t / 0.33);
                if (t < 0.66) return mix(c1, c2, (t - 0.33) / 0.33);
                return mix(c2, c3, (t - 0.66) / 0.34);
            }

            void main() {
                if (uShowPhotos && !uPhotoLit) {
                    fragColor = vec4(texture(uPhotoAtlas, vPhotoUv).rgb, uAlpha);
                    return;
                }
                if (uRenderMode == 2) {
                    fragColor = vec4(0.0, 0.90, 1.0, uAlpha);
                    return;
                }
                if (uRenderMode == 5) {
                    fragColor = vec4(0.04, 0.07, 0.11, uAlpha);
                    return;
                }

                // Double-sided smooth normal so both room exterior and interior walls shade accurately
                vec3 N = normalize(vNormal);
                vec3 Vn = normalize(vViewNormal);
                if (!gl_FrontFacing) {
                    N = -N;
                    Vn = -Vn;
                }

                // Three-point + hemisphere studio lighting (Blender workbench style)
                vec3 keyDir = normalize(vec3(0.45, 0.82, 0.36));
                vec3 fillDir = normalize(vec3(-0.62, 0.35, -0.58));
                float keyDiff = max(dot(N, keyDir), 0.0);
                float fillDiff = max(dot(N, fillDir), 0.0);
                float headlamp = max(Vn.z, 0.0);
                float hemi = 0.5 + 0.5 * N.y;

                vec3 hemiAmbient = mix(vec3(0.22, 0.25, 0.30), vec3(0.44, 0.48, 0.54), hemi);
                float spec = pow(max(Vn.z, 0.0), 22.0) * 0.14;

                if (uShowPhotos && uPhotoLit) {
                    vec3 texColor = texture(uPhotoAtlas, vPhotoUv).rgb;
                    float softLight = 0.64 + 0.22 * keyDiff + 0.10 * fillDiff + 0.10 * headlamp;
                    vec3 litPhoto = texColor * softLight + vec3(spec * 0.35);
                    fragColor = vec4(clamp(litPhoto, 0.0, 1.0), uAlpha);
                    return;
                }

                vec3 baseColor;
                if (uRenderMode == 1) {
                    // Clean sculptural clay shader (highlights 3D geometry contours clearly)
                    baseColor = vec3(0.84, 0.87, 0.91);
                } else if (uRenderMode == 3) {
                    float hNorm = (vWorldPos.y - uMinY) / uSpanY;
                    baseColor = heightRamp(hNorm);
                } else if (uRenderMode == 4) {
                    // Live AR scanning overlay: blend scanned color with subtle LiDAR cyan rim
                    float fresnel = pow(1.0 - abs(Vn.z), 2.2);
                    baseColor = mix(vColor, vec3(0.0, 0.90, 1.0), 0.28 + 0.42 * fresnel);
                } else {
                    baseColor = vColor;
                }

                vec3 lit = baseColor * (hemiAmbient + 0.52 * keyDiff + 0.22 * fillDiff + 0.24 * headlamp)
                         + vec3(spec);
                fragColor = vec4(clamp(lit, 0.0, 1.0), uAlpha);
            }
        """

        private const val GRID_VERTEX_SHADER = """#version 300 es
            layout(location = 0) in vec3 aPos;
            uniform mat4 uMvp;
            void main() {
                gl_Position = uMvp * vec4(aPos, 1.0);
            }
        """

        private const val GRID_FRAGMENT_SHADER = """#version 300 es
            precision mediump float;
            uniform vec4 uColor;
            out vec4 fragColor;
            void main() {
                fragColor = uColor;
            }
        """
    }
}

/**
 * Factory helper creating a properly configured OpenGL ES 3.0 [GLSurfaceView]
 * (either opaque 24-bit Z-buffer studio view or translucent AR overlay above ARScene).
 */
fun createGpuMeshSurfaceView(
    context: Context,
    renderer: GpuMeshGlRenderer,
    translucentOverlay: Boolean = false
): GLSurfaceView {
    return GLSurfaceView(context).apply {
        setEGLContextClientVersion(3)
        if (translucentOverlay) {
            setEGLConfigChooser(8, 8, 8, 8, 16, 0)
            holder.setFormat(PixelFormat.TRANSLUCENT)
            setZOrderMediaOverlay(true)
        } else {
            setEGLConfigChooser(8, 8, 8, 8, 24, 0)
        }
        setRenderer(renderer)
        renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
    }
}
