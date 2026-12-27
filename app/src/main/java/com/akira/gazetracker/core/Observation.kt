package com.akira.gazetracker.core

import kotlin.math.max
import kotlin.math.min

/**
 * Satu wajah hasil FaceLandmarker: 478 titik x (xPx, yPx, zPx).
 * xPx = x*lebar, yPx = y*tinggi, zPx = z*lebar (negatif = lebih dekat ke kamera).
 */
class FaceData(val points: FloatArray, val headMatrix: FloatArray?, val blend: Blendshapes?) {
    fun px(i: Int) = Vec2(points[3 * i].toDouble(), points[3 * i + 1].toDouble())

    /** Titik 3D searah sumbu kamera (y atas, z ke penonton), satuan piksel. */
    fun p3(i: Int) = Vec3(
        points[3 * i].toDouble(), -points[3 * i + 1].toDouble(), -points[3 * i + 2].toDouble()
    )

    val isComplete: Boolean get() = points.size >= 478 * 3

    fun bounds(): Box {
        var l = Double.MAX_VALUE; var t = Double.MAX_VALUE
        var r = -Double.MAX_VALUE; var b = -Double.MAX_VALUE
        for (i in 0 until points.size / 3) {
            val x = points[3 * i].toDouble(); val y = points[3 * i + 1].toDouble()
            l = min(l, x); r = max(r, x); t = min(t, y); b = max(b, y)
        }
        return Box(l, t, r, b)
    }
}

/** Skor blendshape mata. Left/Right = mata kiri/kanan subjek; In = ke arah hidung. */
data class Blendshapes(
    val inRight: Float, val outRight: Float, val upRight: Float, val downRight: Float,
    val inLeft: Float, val outLeft: Float, val upLeft: Float, val downLeft: Float,
    val blinkRight: Float, val blinkLeft: Float
) {
    companion object {
        fun fromMap(m: Map<String, Float>): Blendshapes {
            fun v(k: String) = m[k] ?: 0f
            return Blendshapes(
                v("eyeLookInRight"), v("eyeLookOutRight"), v("eyeLookUpRight"), v("eyeLookDownRight"),
                v("eyeLookInLeft"), v("eyeLookOutLeft"), v("eyeLookUpLeft"), v("eyeLookDownLeft"),
                v("eyeBlinkRight"), v("eyeBlinkLeft")
            )
        }
    }
}

data class Box(val left: Double, val top: Double, val right: Double, val bottom: Double) {
    val width get() = max(0.0, right - left)
    val height get() = max(0.0, bottom - top)
    val cx get() = (left + right) / 2
    val cy get() = (top + bottom) / 2
    val area get() = width * height
    fun contains(p: Vec2) = p.x in left..right && p.y in top..bottom
    fun iou(o: Box): Double {
        val w = max(0.0, min(right, o.right) - max(left, o.left))
        val h = max(0.0, min(bottom, o.bottom) - max(top, o.top))
        val inter = w * h
        val union = area + o.area - inter
        return if (union <= 0.0) 0.0 else inter / union
    }
}

data class SeenObject(val label: String, val score: Float, val box: Box)

/** objects == null berarti detektor objek tidak dijalankan pada frame ini. */
class FrameObservation(val timeMs: Long, val faces: List<FaceData>, val objects: List<SeenObject>?)
