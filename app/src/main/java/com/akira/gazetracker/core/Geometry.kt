package com.akira.gazetracker.core

import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/*
 * Koordinat kamera (sama dengan MediaPipe face geometry):
 * x ke kanan gambar, y ke ATAS, z menuju penonton. Kamera di titik nol, melihat ke -z.
 * Satuan panjang: cm. Sudut: radian kecuali diberi akhiran Deg.
 */

fun Double.toRad() = this * PI / 180.0
fun Double.toDeg() = this * 180.0 / PI

data class Vec2(val x: Double, val y: Double) {
    operator fun plus(o: Vec2) = Vec2(x + o.x, y + o.y)
    operator fun minus(o: Vec2) = Vec2(x - o.x, y - o.y)
    operator fun times(s: Double) = Vec2(x * s, y * s)
    fun dot(o: Vec2) = x * o.x + y * o.y
    fun length() = sqrt(x * x + y * y)
}

data class Vec3(val x: Double, val y: Double, val z: Double) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Double) = Vec3(x * s, y * s, z * s)
    operator fun unaryMinus() = Vec3(-x, -y, -z)
    fun dot(o: Vec3) = x * o.x + y * o.y + z * o.z
    fun cross(o: Vec3) = Vec3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    fun length() = sqrt(dot(this))
    fun normalized(): Vec3 {
        val l = length()
        return if (l < 1e-9) Vec3(0.0, 0.0, 1.0) else this * (1.0 / l)
    }
    fun angleDegTo(o: Vec3): Double =
        acos(normalized().dot(o.normalized()).coerceIn(-1.0, 1.0)).toDeg()
}

/** Rotasi kepala -> kamera. Kolom: sumbu kiri-subjek, atas, depan-wajah. */
data class Mat3(val c0: Vec3, val c1: Vec3, val c2: Vec3) {
    operator fun times(v: Vec3) = c0 * v.x + c1 * v.y + c2 * v.z
    fun transposeTimes(v: Vec3) = Vec3(c0.dot(v), c1.dot(v), c2.dot(v))

    /** + = wajah menghadap ke kanan gambar (kamera berada di sisi KANAN subjek). */
    val yawDeg: Double get() = atan2(c2.x, c2.z).toDeg()
    val pitchDeg: Double get() = asin(c2.y.coerceIn(-1.0, 1.0)).toDeg()

    companion object {
        fun orthonormal(xAxis: Vec3, upHint: Vec3): Mat3 {
            val x = xAxis.normalized()
            val y = (upHint - x * upHint.dot(x)).normalized()
            return Mat3(x, y, x.cross(y))
        }

        /** Matriks 4x4 column-major dari FaceLandmarker (wajah kanonik -> kamera). */
        fun fromColumnMajor4x4(m: FloatArray): Mat3? {
            if (m.size < 16) return null
            val x = Vec3(m[0].toDouble(), m[1].toDouble(), m[2].toDouble())
            val y = Vec3(m[4].toDouble(), m[5].toDouble(), m[6].toDouble())
            if (x.length() < 1e-6 || y.length() < 1e-6) return null
            return orthonormal(x, y)
        }
    }
}

fun directionFromAngles(yaw: Double, pitch: Double) =
    Vec3(sin(yaw) * cos(pitch), sin(pitch), cos(yaw) * cos(pitch))

fun yawOf(d: Vec3) = atan2(d.x, d.z)
fun pitchOf(d: Vec3) = asin(d.normalized().y.coerceIn(-1.0, 1.0))

class PinholeCamera(val width: Int, val height: Int, val focalPx: Double) {
    val cx = width / 2.0
    val cy = height / 2.0

    /** depth = jarak sepanjang sumbu optik (positif). */
    fun unproject(u: Double, v: Double, depth: Double) =
        Vec3((u - cx) / focalPx * depth, -(v - cy) / focalPx * depth, -depth)

    fun project(p: Vec3, minDepth: Double = 1.0): Vec2? {
        val depth = -p.z
        if (depth < minDepth) return null
        return Vec2(cx + focalPx * p.x / depth, cy - focalPx * p.y / depth)
    }

    companion object {
        /** fovDeg = sudut pandang sisi PANJANG frame. */
        fun fromLongSideFov(width: Int, height: Int, fovDeg: Double) =
            PinholeCamera(width, height, max(width, height) / 2.0 / tan(fovDeg.toRad() / 2))
    }
}
