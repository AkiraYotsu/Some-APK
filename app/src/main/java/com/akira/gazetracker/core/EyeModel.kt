package com.akira.gazetracker.core

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.sqrt

/** Sisi mata menurut anatomi subjek (video selfie cermin dikoreksi saat ditampilkan). */
enum class EyeSide { RIGHT, LEFT }

/** Parameter bola mata; bisa dikalibrasi per orang dari data VOR. */
data class EyeParams(
    val depthCm: Double = 0.8,   // pusat rotasi di belakang garis sudut mata
    val radiusCm: Double = 1.05, // pusat rotasi -> bidang iris
    val gain: Double = 1.0
)

private class EyeDef(
    val xNeg: Int, val xPos: Int, val top: Int, val bottom: Int,
    val iris: Int, val ring: Int,
    val cornerCanonical: Vec3,           // xNeg -> xPos pada wajah kanonik (cm)
    val centerX: Double, val centerY: Double, // posisi netral relatif titik tengah sudut (cm)
    val normal: Vec3
)

private val RIGHT_EYE = EyeDef(
    33, 133, 159, 145, 468, 469,
    Vec3(2.589, -0.079, 0.585), -0.07, 0.15, Vec3(-0.25, 0.0, 1.0).normalized()
)
private val LEFT_EYE = EyeDef(
    362, 263, 386, 374, 473, 474,
    Vec3(2.589, 0.079, -0.585), 0.07, 0.15, Vec3(0.25, 0.0, 1.0).normalized()
)

const val IRIS_DIAMETER_CM = 1.17
private const val BLEND_YAW_DEG = 38.0
private const val BLEND_PITCH_DEG = 40.0

/**
 * Proyeksi linier bola mata ke gambar. Model: offsetIris = B * (pusat + radius * g),
 * dengan B = proyeksi perspektif (orde 1) dari sumbu kepala, g = arah mata di koordinat kepala.
 */
class GeoInput(
    private val b1: Vec2, private val b2: Vec2, private val b3: Vec2,
    private val offsetCm: Vec2, private val centerX: Double, private val centerY: Double
) {
    /** @return [yaw, pitch] mata relatif kepala. */
    fun solve(p: EyeParams): DoubleArray? {
        val det = b1.x * b2.y - b2.x * b1.y
        if (abs(det) < 0.2) return null // hampir profil: tidak bisa dipercaya
        val rest = offsetCm - (b1 * centerX + b2 * centerY + b3 * (-p.depthCm))
        var gx = 0.0
        var gy = 0.0
        var gz = 1.0
        repeat(8) {
            val rx = rest.x / p.radiusCm - b3.x * gz
            val ry = rest.y / p.radiusCm - b3.y * gz
            gx = (rx * b2.y - b2.x * ry) / det
            gy = (b1.x * ry - rx * b1.y) / det
            val n2 = gx * gx + gy * gy
            if (n2 > 0.75) {
                val k = sqrt(0.75 / n2); gx *= k; gy *= k
            }
            gz = sqrt(1.0 - gx * gx - gy * gy)
        }
        return doubleArrayOf(atan2(gx, gz), asin(gy))
    }
}

class EyeSample(
    val iris: Vec2,
    val widthPx: Double,
    val irisPx: Double,
    val apertureCm: Double,
    val facing: Double,      // cos sudut antara muka mata dan arah ke kamera
    val geo: GeoInput?,
    val blendYaw: Double?,
    val blendPitch: Double?
)

class FaceSample(
    val head: Mat3,
    val right: EyeSample,
    val left: EyeSample,
    val ipdPx: Double,
    val center: Vec2,
    val bounds: Box,
    val blinkScore: Double
) {
    fun eye(side: EyeSide) = if (side == EyeSide.RIGHT) right else left

    /** Bobot keterlihatan 0..1: orientasi mata terhadap kamera dan lebar relatifnya. */
    fun visibility(side: EyeSide): Double {
        val e = eye(side)
        val size = (e.widthPx / max(1.0, max(right.widthPx, left.widthPx))).coerceIn(0.2, 1.0)
        val f = e.facing * e.facing
        return f * f * size
    }
}

object EyeExtractor {
    fun extract(face: FaceData, cam: PinholeCamera): FaceSample {
        val head = face.headMatrix?.let { Mat3.fromColumnMajor4x4(it) }
            ?: Mat3.orthonormal(face.p3(263) - face.p3(33), face.p3(10) - face.p3(152))
        val bl = face.blend
        val right = eye(face, cam, head, RIGHT_EYE,
            bl?.let { (it.inRight - it.outRight).toDouble() },
            bl?.let { (it.upRight - it.downRight).toDouble() })
        val left = eye(face, cam, head, LEFT_EYE,
            bl?.let { (it.outLeft - it.inLeft).toDouble() },
            bl?.let { (it.upLeft - it.downLeft).toDouble() })
        return FaceSample(
            head, right, left,
            ipdPx = (face.p3(RIGHT_EYE.iris) - face.p3(LEFT_EYE.iris)).length(),
            center = face.px(1),
            bounds = face.bounds(),
            blinkScore = bl?.let { (it.blinkLeft + it.blinkRight) / 2.0 } ?: 0.0
        )
    }

    private fun eye(
        face: FaceData, cam: PinholeCamera, head: Mat3, def: EyeDef,
        blendH: Double?, blendV: Double?
    ): EyeSample {
        val n = face.px(def.xNeg)
        val p = face.px(def.xPos)
        val mid = (n + p) * 0.5
        val a = (mid.x - cam.cx) / cam.focalPx
        val b = -(mid.y - cam.cy) / cam.focalPx
        fun proj(v: Vec3) = Vec2(v.x + a * v.z, v.y + b * v.z)
        val b1 = proj(head.c0)
        val b2 = proj(head.c1)
        val b3 = proj(head.c2)

        val corner = Vec2(p.x - n.x, -(p.y - n.y))
        val c = def.cornerCanonical
        val predicted = (b1 * c.x + b2 * c.y + b3 * c.z).length()
        val pxPerCm = corner.length() / max(predicted, 0.9)

        val iris = face.px(def.iris)
        val geo = if (predicted >= 0.9 && pxPerCm > 1e-6) {
            val offset = Vec2(iris.x - mid.x, -(iris.y - mid.y)) * (1.0 / pxPerCm)
            GeoInput(b1, b2, b3, offset, def.centerX, def.centerY)
        } else null

        val lidTop = face.px(def.top)
        val lidBottom = face.px(def.bottom)
        val lid = Vec2(lidTop.x - lidBottom.x, -(lidTop.y - lidBottom.y))
        val upLen = max(b2.length(), 0.5)
        val aperture = abs(lid.dot(b2)) / upLen / upLen / max(pxPerCm, 1e-6)

        val d1 = (face.px(def.ring) - face.px(def.ring + 2)).length()
        val d2 = (face.px(def.ring + 1) - face.px(def.ring + 3)).length()

        val toCamera = Vec3(-a, -b, 1.0).normalized()
        return EyeSample(
            iris = iris,
            widthPx = corner.length(),
            irisPx = max(1.0, max(d1, d2)),
            apertureCm = aperture,
            facing = max(0.0, (head * def.normal).dot(toCamera)),
            geo = geo,
            blendYaw = blendH?.let { (it * BLEND_YAW_DEG).toRad() },
            blendPitch = blendV?.let { (it * BLEND_PITCH_DEG).toRad() }
        )
    }
}
