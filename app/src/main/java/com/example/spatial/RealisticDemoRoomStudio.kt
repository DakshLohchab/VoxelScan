package com.example.spatial

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Generates realistic, richly colored procedural interior studio surfaces and high-resolution
 * synthetic [CameraColorImage] photographs for the opt-in Demo Room showcase so it exercises
 * the full [ScalableTsdfVolume] -> [SurfaceMeshGenerator] -> [RoomPhotoBaker] photo-textured
 * 3D reconstruction pipeline end-to-end.
 */
internal object RealisticDemoRoomStudio {

    data class HitSurface(
        val point: Point3D,
        val distance: Float
    )

    /**
     * Synthesizes a crisp high-resolution procedural room photograph (`photoW x photoH`) aligned
     * identically with [camToWorld] and [fx]/[fy]/[cx]/[cy] so [RoomPhotoBaker] bakes vivid,
     * detailed textures (wood plank grain, woven rug, framed wall art, sunlit window, colorful
     * bookshelves, glowing workspace monitor, throw pillows, and foliage) onto the 3D mesh.
     */
    fun renderHighResDemoPhoto(
        camX: Float,
        camY: Float,
        camZ: Float,
        right: Vec3,
        up: Vec3,
        back: Vec3,
        halfW: Float,
        halfD: Float,
        ceilingH: Float,
        photoW: Int = 240,
        photoH: Int = 180,
        depthW: Int,
        depthH: Int,
        depthFx: Float,
        depthFy: Float
    ): CameraColorImage {
        val sx = photoW.toFloat() / depthW.coerceAtLeast(1)
        val sy = photoH.toFloat() / depthH.coerceAtLeast(1)
        val fx = depthFx * sx
        val fy = depthFy * sy
        val cx = photoW * 0.5f
        val cy = photoH * 0.5f
        val pixels = IntArray(photoW * photoH)

        for (py in 0 until photoH) {
            val ny = -(py - cy) / fy
            val rowOff = py * photoW
            for (px in 0 until photoW) {
                val nx = (px - cx) / fx
                val dx = right.x * nx + up.x * ny - back.x
                val dy = right.y * nx + up.y * ny - back.y
                val dz = right.z * nx + up.z * ny - back.z
                val invLen = 1f / sqrt(dx * dx + dy * dy + dz * dz).coerceAtLeast(1e-5f)
                val hit = raycastStudio(
                    ox = camX, oy = camY, oz = camZ,
                    dx = dx * invLen, dy = dy * invLen, dz = dz * invLen,
                    halfW = halfW, halfD = halfD, ceilingH = ceilingH
                )
                if (hit != null) {
                    val p = hit.point
                    pixels[rowOff + px] = (p.r shl 16) or (p.g shl 8) or p.b
                } else {
                    pixels[rowOff + px] = 0xD8CFC2
                }
            }
        }
        return CameraColorImage(photoW, photoH, pixels)
    }

    /**
     * Raycasts a richly detailed sunlit modern studio room with realistic material patterns,
     * warm ambient occlusion, and vivid interior accents.
     */
    fun raycastStudio(
        ox: Float, oy: Float, oz: Float,
        dx: Float, dy: Float, dz: Float,
        halfW: Float, halfD: Float, ceilingH: Float
    ): HitSurface? {
        var bestT = 12f
        var hitPoint: Point3D? = null

        fun testHit(t: Float, r: Int, g: Int, b: Int) {
            if (t in 0.22f..bestT) {
                bestT = t
                hitPoint = Point3D(
                    ox + dx * t,
                    oy + dy * t,
                    oz + dz * t,
                    r.coerceIn(0, 255),
                    g.coerceIn(0, 255),
                    b.coerceIn(0, 255)
                )
            }
        }

        // 1. Honey Oak Hardwood Plank Floor + Colorful Woven Geometric Area Rug
        if (dy < -1e-4f) {
            val t = -oy / dy
            if (t in 0.22f..bestT) {
                val hx = ox + dx * t
                val hz = oz + dz * t
                if (hx in -halfW..halfW && hz in -halfD..halfD) {
                    val (r, g, b) = sampleFloorAndRugColor(hx, hz, halfW, halfD)
                    testHit(t, r, g, b)
                }
            }
        }

        // 2. Left (-X) & Right (+X) Walls: Warm sunlit ivory, white baseboards, oak exit door & framed sunset print
        if (abs(dx) > 1e-4f) {
            for (wallX in floatArrayOf(-halfW, halfW)) {
                val t = (wallX - ox) / dx
                if (t in 0.22f..bestT) {
                    val hy = oy + dy * t
                    val hz = oz + dz * t
                    if (hy in 0f..ceilingH && hz in -halfD..halfD) {
                        val (r, g, b) = sampleSideWallColor(wallX > 0f, hy, hz, halfD, ceilingH)
                        testHit(t, r, g, b)
                    }
                }
            }
        }

        // 3. Back (-Z) Sage-Teal Accent Wall with Botanical Art & Front (+Z) Sunlit Window Wall
        if (abs(dz) > 1e-4f) {
            for (wallZ in floatArrayOf(-halfD, halfD)) {
                val t = (wallZ - oz) / dz
                if (t in 0.22f..bestT) {
                    val hy = oy + dy * t
                    val hx = ox + dx * t
                    if (hy in 0f..ceilingH && hx in -halfW..halfW) {
                        val (r, g, b) = sampleEndWallColor(wallZ < 0f, hx, hy, halfW, ceilingH)
                        testHit(t, r, g, b)
                    }
                }
            }
        }

        fun testTexturedBox(
            minX: Float, minY: Float, minZ: Float,
            maxX: Float, maxY: Float, maxZ: Float,
            shader: (hx: Float, hy: Float, hz: Float, faceAxis: Int) -> Triple<Int, Int, Int>
        ) {
            val invX = if (abs(dx) > 1e-6f) 1f / dx else 1e6f
            val invY = if (abs(dy) > 1e-6f) 1f / dy else 1e6f
            val invZ = if (abs(dz) > 1e-6f) 1f / dz else 1e6f
            val tx1 = (minX - ox) * invX; val tx2 = (maxX - ox) * invX
            val ty1 = (minY - oy) * invY; val ty2 = (maxY - oy) * invY
            val tz1 = (minZ - oz) * invZ; val tz2 = (maxZ - oz) * invZ
            val tMinX = min(tx1, tx2); val tMaxX = max(tx1, tx2)
            val tMinY = min(ty1, ty2); val tMaxY = max(ty1, ty2)
            val tMinZ = min(tz1, tz2); val tMaxZ = max(tz1, tz2)

            val tMin = max(max(tMinX, tMinY), tMinZ)
            val tMax = min(min(tMaxX, tMaxY), tMaxZ)
            if (tMax >= 0f && tMin <= tMax && tMin in 0.22f..bestT) {
                val hx = ox + dx * tMin
                val hy = oy + dy * tMin
                val hz = oz + dz * tMin
                val axis = when {
                    tMin == tMinY -> 1 // top/bottom
                    tMin == tMinX -> 0 // X side
                    else -> 2          // Z side
                }
                val (r, g, b) = shader(hx, hy, hz, axis)
                testHit(tMin, r, g, b)
            }
        }

        // 4. Natural Walnut Workstation Desk with Drawers (along -X wall)
        testTexturedBox(-2.06f, 0.0f, -0.78f, -1.14f, 0.76f, 0.92f) { hx, hy, hz, axis ->
            val grain = (sin(hz * 26f + sin(hx * 11f)) * 10f).toInt()
            if (axis == 1 && hy > 0.72f) {
                // Rich walnut tabletop with desk mat
                val onMat = hx in -1.78f..-1.24f && hz in -0.35f..0.44f
                if (onMat) Triple(44, 62, 74) else Triple(158 + grain, 108 + grain / 2, 68 + grain / 3)
            } else {
                // Front drawer lines & brass pulls
                val drawerSeam = abs(hy - 0.50f) < 0.015f || abs(hy - 0.25f) < 0.015f
                val isHandle = hz in 0.48f..0.76f && (abs(hy - 0.62f) < 0.025f || abs(hy - 0.37f) < 0.025f)
                when {
                    isHandle -> Triple(224, 184, 92)
                    drawerSeam -> Triple(84, 54, 34)
                    else -> Triple(132 + grain / 2, 88 + grain / 3, 54)
                }
            }
        }

        // 5. Ultrawide Creative Monitor on Desk (vibrant colorful sunrise/UI display)
        testTexturedBox(-1.95f, 0.76f, -0.34f, -1.80f, 1.30f, 0.44f) { _, hy, hz, axis ->
            val inScreen = axis == 0 && hy in 0.84f..1.25f && hz in -0.29f..0.39f
            if (inScreen) {
                val u = ((hz + 0.29f) / 0.68f).coerceIn(0f, 1f)
                val v = ((hy - 0.84f) / 0.41f).coerceIn(0f, 1f)
                // Vibrant sunset-to-cyan creative wallpaper + UI accent card
                val r = (36 + (1f - v) * 195 + u * 30).toInt().coerceIn(0, 255)
                val g = (84 + v * 125 + (1f - abs(u - 0.5f)) * 42).toInt().coerceIn(0, 255)
                val b = (182 + v * 68 - (1f - v) * 55).toInt().coerceIn(0, 255)
                Triple(r, g, b)
            } else {
                Triple(32, 36, 44) // sleek matte charcoal bezel & stand
            }
        }

        // 6. Warm Brass & Amber Glowing Desk Lamp + Colorful Stationery Caddy
        testTexturedBox(-1.72f, 0.76f, 0.52f, -1.44f, 1.18f, 0.80f) { _, hy, _, _ ->
            if (hy > 0.96f) Triple(252, 214, 124) // warm glowing linen lampshade
            else Triple(198, 152, 68)             // brushed brass base
        }
        testTexturedBox(-1.44f, 0.76f, -0.68f, -1.24f, 0.94f, -0.44f) { _, hy, hz, _ ->
            if (hy > 0.88f) Triple(236, 108, 76) // coral notebook cover
            else if (hz < -0.56f) Triple(68, 174, 158)
            else Triple(240, 192, 68)
        }

        // 7. Upholstered Teal Ergonomic Desk Chair
        testTexturedBox(-1.04f, 0.0f, -0.28f, -0.52f, 0.96f, 0.30f) { hx, hy, _, _ ->
            when {
                hy < 0.40f -> Triple(48, 52, 58) // dark caster base
                hx > -0.62f || hy > 0.50f -> Triple(42, 136, 146) // vibrant teal fabric cushion
                else -> Triple(54, 152, 162)
            }
        }

        // 8. Plush Terracotta Sofa with Colorful Throw Pillows (along -Z accent wall)
        testTexturedBox(-0.68f, 0.0f, -1.68f, 1.30f, 0.86f, -0.82f) { hx, hy, hz, axis ->
            val cushionSeam = abs(hx - 0.31f) < 0.025f
            val onLeftPillow = hx in -0.54f..-0.14f && hy in 0.44f..0.82f && hz < -1.16f
            val onRightPillow = hx in 0.74f..1.14f && hy in 0.44f..0.82f && hz < -1.16f
            val weave = (((sin(hx * 45f) * cos(hz * 45f)) * 7f).toInt())
            when {
                hy < 0.14f -> Triple(96, 66, 44) // warm oak sofa feet
                onLeftPillow -> Triple(238, 182, 58) // mustard gold throw pillow
                onRightPillow -> Triple(54, 162, 152) // sage-teal throw pillow
                cushionSeam -> Triple(142, 62, 46)
                axis == 1 -> Triple(208 + weave, 104 + weave, 78 + weave) // sunlit terracotta seat
                else -> Triple(192 + weave, 92 + weave, 68 + weave)
            }
        }

        // 9. Warm Oak Bookshelf Stocked with Multi-Colored Books (along +X corner near -Z)
        testTexturedBox(1.56f, 0.0f, -1.68f, 2.08f, 1.88f, -0.78f) { hx, hy, hz, axis ->
            val shelfY = hy - floor(hy / 0.42f) * 0.42f
            val isShelfBoard = shelfY < 0.045f || hy > 1.82f || hz < -1.62f || hz > -0.84f
            if (isShelfBoard || axis != 0 || hx > 1.66f) {
                Triple(154, 110, 70) // warm oak frame
            } else {
                // Colorful vertical book spines per shelf!
                val bookIdx = (floor((hz + 1.65f) * 14f).toInt() + floor(hy / 0.42f).toInt() * 5) and 7
                when (bookIdx) {
                    0 -> Triple(206, 72, 66)   // crimson
                    1 -> Triple(56, 118, 186)  // cobalt blue
                    2 -> Triple(234, 182, 62)  // ochre yellow
                    3 -> Triple(58, 158, 116)  // emerald green
                    4 -> Triple(232, 220, 198) // warm cream
                    5 -> Triple(162, 88, 156)  // plum
                    6 -> Triple(226, 128, 58)  // burnt orange
                    else -> Triple(64, 164, 174) // turquoise
                }
            }
        }

        // 10. Low Oak Coffee Table with Ceramic Bowl in Center
        testTexturedBox(-0.22f, 0.0f, -0.46f, 0.76f, 0.42f, 0.24f) { hx, hy, hz, axis ->
            if (hy > 0.36f && axis == 1) {
                val distBowl = sqrt((hx - 0.26f) * (hx - 0.26f) + (hz + 0.10f) * (hz + 0.10f))
                if (distBowl < 0.16f) Triple(242, 164, 72) // warm glazed tangerine bowl
                else Triple(176, 134, 90)
            } else {
                Triple(142, 104, 68)
            }
        }

        // 11. Ceramic Planter & Leafy Green Houseplant in Corner (-X, +Z)
        testTexturedBox(-1.92f, 0.0f, 1.16f, -1.42f, 0.48f, 1.64f) { _, hy, _, _ ->
            val stripe = abs(hy - 0.26f) < 0.04f
            if (stripe) Triple(214, 112, 82) else Triple(238, 234, 224) // white terracotta-banded pot
        }
        testTexturedBox(-1.96f, 0.48f, 1.12f, -1.36f, 1.34f, 1.68f) { hx, hy, hz, _ ->
            val leafNoise = sin(hx * 24f + hy * 19f) * cos(hz * 22f - hy * 15f)
            val g = (132 + (leafNoise * 38f).toInt()).coerceIn(82, 186)
            val r = (46 + (leafNoise * 18f).toInt()).coerceIn(28, 76)
            val b = (58 + (leafNoise * 14f).toInt()).coerceIn(36, 82)
            Triple(r, g, b)
        }

        return hitPoint?.let { HitSurface(it, bestT) }
    }

    private fun sampleFloorAndRugColor(hx: Float, hz: Float, halfW: Float, halfD: Float): Triple<Int, Int, Int> {
        // Woven colorful geometric area rug in center of room
        if (hx in -0.96f..1.04f && hz in -0.78f..0.76f) {
            val edgeDist = min(
                min(hx + 0.96f, 1.04f - hx),
                min(hz + 0.78f, 0.76f - hz)
            )
            val weave = ((sin(hx * 72f) * sin(hz * 72f)) * 7f).toInt()
            return when {
                edgeDist < 0.08f -> Triple(226 + weave, 214 + weave, 192 + weave) // cream fringe border
                edgeDist < 0.16f -> Triple(198 + weave, 96 + weave, 72 + weave)  // terracotta border
                else -> {
                    // Geometric diamond kilim motif in teal, warm sand, and saffron
                    val dx = abs(((hx * 2.2f) % 1f + 1f) % 1f - 0.5f)
                    val dz = abs(((hz * 2.2f) % 1f + 1f) % 1f - 0.5f)
                    val diamond = dx + dz
                    when {
                        diamond < 0.22f -> Triple(236 + weave, 182 + weave, 72 + weave) // golden saffron diamond
                        diamond < 0.36f -> Triple(232 + weave, 222 + weave, 202 + weave) // ivory inner frame
                        else -> Triple(54 + weave, 126 + weave, 144 + weave) // rich Moroccan teal base
                    }
                }
            }
        }

        // Honey Oak Hardwood Planks with plank seams and subtle wood grain
        val plankRow = floor((hz + halfD) / 0.22f).toInt()
        val seamZ = abs(((hz + halfD) % 0.22f) - 0.11f) > 0.103f
        val stagger = (plankRow % 2) * 0.45f
        val seamX = abs(((hx + halfW + stagger) % 0.95f) - 0.475f) > 0.468f
        val toneOffset = ((plankRow * 37) % 19) - 9
        val grain = (sin(hx * 18f + plankRow * 2.1f) * 8f).toInt()
        val ao = if (abs(hx) > halfW - 0.18f || abs(hz) > halfD - 0.18f) -18 else 0
        return if (seamZ || seamX) {
            Triple(108 + ao, 76 + ao, 48 + ao)
        } else {
            Triple(
                (176 + toneOffset + grain + ao).coerceIn(60, 240),
                (134 + toneOffset / 2 + grain / 2 + ao).coerceIn(45, 210),
                (92 + toneOffset / 3 + ao).coerceIn(30, 170)
            )
        }
    }

    private fun sampleSideWallColor(isRightWall: Boolean, hy: Float, hz: Float, halfD: Float, ceilingH: Float): Triple<Int, Int, Int> {
        // Crisp white baseboard & ceiling trim
        if (hy < 0.12f || hy > ceilingH - 0.08f) return Triple(236, 234, 228)

        if (isRightWall) {
            // Warm oak interior exit door with decorative panels & brass handle
            if (hz in -0.46f..0.46f && hy in 0.0f..2.12f) {
                val frame = abs(hz) > 0.41f || hy > 2.06f
                val handle = hz in 0.28f..0.38f && hy in 0.96f..1.06f
                val panelInset = abs(hz) in 0.06f..0.32f && (hy in 0.22f..0.88f || hy in 1.14f..1.88f)
                return when {
                    handle -> Triple(228, 190, 88) // polished brass handle
                    frame -> Triple(238, 236, 230) // crisp white door casing
                    panelInset -> Triple(162, 114, 72)
                    else -> Triple(182, 132, 86) // warm honey-oak door
                }
            }
        } else {
            // Framed Sunset Abstract Art Print above the workstation desk (-X wall)
            if (hz in -0.52f..0.48f && hy in 1.44f..2.12f) {
                val border = hz < -0.47f || hz > 0.43f || hy < 1.49f || hy > 2.07f
                val mat = hz < -0.41f || hz > 0.37f || hy < 1.55f || hy > 2.01f
                return when {
                    border -> Triple(84, 58, 38) // walnut frame
                    mat -> Triple(244, 240, 232) // gallery white mat
                    else -> {
                        val u = (hz + 0.41f) / 0.78f
                        val v = (hy - 1.55f) / 0.46f
                        val sunDist = sqrt((u - 0.52f) * (u - 0.52f) + (v - 0.62f) * (v - 0.62f))
                        when {
                            sunDist < 0.20f -> Triple(248, 196, 78) // golden sun
                            v < 0.35f + sin(u * PI.toFloat() * 2f) * 0.08f -> Triple(48, 114, 134) // teal hills
                            else -> Triple(226, 118, 86) // warm coral sky
                        }
                    }
                }
            }
        }

        // Warm sunlit cream plaster wall with soft vertical daylight gradient
        val light = ((hy / ceilingH) * 18f).toInt()
        val cornerAo = if (abs(hz) > halfD - 0.22f) -14 else 0
        return Triple(
            (226 + light + cornerAo).coerceIn(140, 248),
            (220 + light + cornerAo).coerceIn(135, 244),
            (208 + light + cornerAo).coerceIn(125, 236)
        )
    }

    private fun sampleEndWallColor(isBackWall: Boolean, hx: Float, hy: Float, halfW: Float, ceilingH: Float): Triple<Int, Int, Int> {
        if (hy < 0.12f || hy > ceilingH - 0.08f) return Triple(236, 234, 228)

        if (isBackWall) {
            // Two framed botanical prints above the terracotta sofa
            for (centerX in floatArrayOf(-0.22f, 0.72f)) {
                if (hx in (centerX - 0.34f)..(centerX + 0.34f) && hy in 1.24f..2.02f) {
                    val border = abs(hx - centerX) > 0.30f || hy < 1.28f || hy > 1.98f
                    val mat = abs(hx - centerX) > 0.24f || hy < 1.34f || hy > 1.92f
                    return when {
                        border -> Triple(192, 148, 82) // gold/oak frame
                        mat -> Triple(244, 240, 232)
                        else -> {
                            val u = (hx - (centerX - 0.24f)) / 0.48f
                            val v = (hy - 1.34f) / 0.58f
                            val leaf = abs(u - 0.5f - sin(v * 5f) * 0.14f) < 0.16f && v in 0.15f..0.85f
                            if (leaf) Triple(52, 134, 96) else Triple(236, 224, 196)
                        }
                    }
                }
            }
            // Deep Sage-Teal Designer Accent Wall
            val grad = ((hy / ceilingH) * 16f).toInt()
            val ao = if (abs(hx) > halfW - 0.22f) -14 else 0
            return Triple(
                (82 + grad + ao).coerceIn(45, 135),
                (126 + grad + ao).coerceIn(80, 175),
                (132 + grad + ao).coerceIn(85, 180)
            )
        } else {
            // Front (+Z) Wall with Large Sunlit Mullioned Window & Soft Cream Curtains
            if (hx in -1.25f..1.25f && hy in 0.85f..2.22f) {
                val curtain = abs(hx) > 0.96f
                val mullion = abs(hx) < 0.04f || abs(hy - 1.54f) < 0.04f ||
                    abs(hx) > 0.90f || hy < 0.91f || hy > 2.16f
                return when {
                    curtain -> {
                        val fold = (sin(hx * 48f) * 14f).toInt()
                        Triple(238 + fold, 230 + fold, 212 + fold)
                    }
                    mullion -> Triple(244, 244, 242)
                    else -> {
                        // Bright sunlit morning sky + distant horizon glow outside window
                        val t = ((hy - 0.91f) / 1.25f).coerceIn(0f, 1f)
                        Triple(
                            (162 + (1f - t) * 76).toInt().coerceIn(0, 255),
                            (212 + (1f - t) * 32).toInt().coerceIn(0, 255),
                            (246).coerceIn(0, 255)
                        )
                    }
                }
            }
            val grad = ((hy / ceilingH) * 16f).toInt()
            return Triple((228 + grad).coerceIn(150, 248), (222 + grad).coerceIn(145, 244), (212 + grad).coerceIn(135, 236))
        }
    }
}
