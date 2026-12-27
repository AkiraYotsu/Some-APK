package com.akira.gazetracker.core

import java.util.Random
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/** Pose dan arah mata "sebenarnya" untuk satu frame (derajat). */
data class Pose(
    val headYaw: Double = 0.0, val headPitch: Double = 0.0, val headRoll: Double = 0.0,
    val eyeYaw: Double = 0.0, val eyePitch: Double = 0.0, val closed: Boolean = false
)

/**
 * Wajah sintetis dari titik model kanonik MediaPipe (cm) + bola mata 3D + derau landmark.
 * Anatomi mata sengaja dibuat berbeda dari asumsi estimator agar ujinya tidak "menyontek".
 */
class SyntheticScene(
    val distanceCm: Double = 45.0,
    seed: Long = 7,
    private val noisePx: Double = 0.5
) {
    val cam = PinholeCamera.fromLongSideFov(960, 540, 65.0)
    private val rnd = Random(seed)

    private val points = mapOf(
        1 to Vec3(0.0, -1.127, 7.476), 10 to Vec3(0.0, 8.262, 4.482), 152 to Vec3(0.0, -9.403, 4.264),
        234 to Vec3(-7.664, 0.673, -2.436), 454 to Vec3(7.664, 0.673, -2.436),
        33 to Vec3(-4.446, 2.664, 3.173), 133 to Vec3(-1.856, 2.585, 3.758),
        362 to Vec3(1.856, 2.585, 3.758), 263 to Vec3(4.446, 2.664, 3.173),
        159 to Vec3(-3.177, 3.12, 3.877), 145 to Vec3(-3.177, 2.14, 3.776),
        386 to Vec3(3.177, 3.12, 3.877), 374 to Vec3(3.177, 2.14, 3.776)
    )
    private val eyeMid = Vec3(0.0, 2.62, 3.47)

    fun rotation(p: Pose): Mat3 {
        fun rot(v: Vec3): Vec3 {
            val r = p.headRoll.toRad(); val t = p.headPitch.toRad(); val s = p.headYaw.toRad()
            val a = Vec3(cos(r) * v.x - sin(r) * v.y, sin(r) * v.x + cos(r) * v.y, v.z)
            val b = Vec3(a.x, cos(t) * a.y + sin(t) * a.z, -sin(t) * a.y + cos(t) * a.z)
            return Vec3(cos(s) * b.x + sin(s) * b.z, b.y, -sin(s) * b.x + cos(s) * b.z)
        }
        return Mat3(rot(Vec3(1.0, 0.0, 0.0)), rot(Vec3(0.0, 1.0, 0.0)), rot(Vec3(0.0, 0.0, 1.0)))
    }

    private fun translation(p: Pose) = Vec3(0.0, 0.0, -distanceCm) - rotation(p) * eyeMid

    /** Arah pandang sebenarnya di koordinat kamera. */
    fun trueGaze(p: Pose): Vec3 = rotation(p) * directionFromAngles(p.eyeYaw.toRad(), p.eyePitch.toRad())

    /** Sudut mata (relatif kepala) agar menatap arah dunia [world]. */
    fun eyeFor(head: Pose, world: Vec3): Pose {
        val local = rotation(head).transposeTimes(world.normalized())
        return head.copy(eyeYaw = yawOf(local).toDeg(), eyePitch = pitchOf(local).toDeg())
    }

    fun face(p: Pose): FaceData {
        val r = rotation(p)
        val t = translation(p)
        val local = HashMap<Int, Vec3>(points)
        if (p.closed) {
            local[159] = Vec3(-3.177, 2.6, 3.877); local[145] = Vec3(-3.177, 2.55, 3.776)
            local[386] = Vec3(3.177, 2.6, 3.877); local[374] = Vec3(3.177, 2.55, 3.776)
        }
        val g = directionFromAngles(p.eyeYaw.toRad(), p.eyePitch.toRad())
        val right = Vec3(0.0, 1.0, 0.0).cross(g).normalized()
        val up = g.cross(right).normalized()
        for ((iris, ring, corners) in listOf(Triple(468, 469, 33 to 133), Triple(473, 474, 362 to 263))) {
            val mid = (points[corners.first]!! + points[corners.second]!!) * 0.5
            val outward = if (iris == 468) -0.09 else 0.09
            val center = mid + Vec3(outward, 0.17, -0.95)
            val c = center + g * 1.12
            local[iris] = c
            local[ring] = c + right * 0.585
            local[ring + 1] = c + up * 0.585
            local[ring + 2] = c - right * 0.585
            local[ring + 3] = c - up * 0.585
        }

        val out = FloatArray(478 * 3)
        val depthRef = -t.z
        for (i in 0 until 478) {
            val v = r * (local[i] ?: local[1]!!) + t
            val px = cam.project(v)!!
            val zPx = (-v.z - depthRef) * cam.focalPx / depthRef
            out[3 * i] = (px.x + rnd.nextGaussian() * noisePx).toFloat()
            out[3 * i + 1] = (px.y + rnd.nextGaussian() * noisePx).toFloat()
            out[3 * i + 2] = (zPx + rnd.nextGaussian() * noisePx * 2).toFloat()
        }

        // Matriks pose MediaPipe (column-major) dengan derau kecil.
        val wobble = rotation(Pose(rnd.nextGaussian() * 0.8, rnd.nextGaussian() * 0.8, rnd.nextGaussian() * 0.8))
        val m = FloatArray(16)
        listOf(r.c0, r.c1, r.c2).forEachIndexed { col, axis ->
            val w = wobble * axis
            m[col * 4] = w.x.toFloat(); m[col * 4 + 1] = w.y.toFloat(); m[col * 4 + 2] = w.z.toFloat()
        }
        m[12] = t.x.toFloat(); m[13] = t.y.toFloat(); m[14] = t.z.toFloat(); m[15] = 1f

        val h = (p.eyeYaw / 45.0 + 0.04 + rnd.nextGaussian() * 0.06).toFloat()
        val v = (p.eyePitch / 35.0 - 0.08 + rnd.nextGaussian() * 0.06).toFloat()
        val blink = if (p.closed) 0.8f else 0.05f
        val blend = Blendshapes(
            max(h, 0f), max(-h, 0f), max(v, 0f), max(-v, 0f),
            max(-h, 0f), max(h, 0f), max(v, 0f), max(-v, 0f),
            blink, blink
        )
        return FaceData(out, m, blend)
    }

    /** Kotak deteksi sintetis untuk objek berdiameter [sizeCm] di posisi [at]. */
    fun objectAt(label: String, at: Vec3, sizeCm: Double): SeenObject {
        val c = cam.project(at)!!
        val half = cam.focalPx * sizeCm / 2 / -at.z
        return SeenObject(label, 0.8f, Box(c.x - half, c.y - half, c.x + half, c.y + half))
    }

    fun observations(poses: List<Pose>, objects: List<SeenObject> = emptyList()): List<FrameObservation> =
        poses.mapIndexed { i, p ->
            FrameObservation(i * 33L, listOf(face(p)), if (i % 5 == 0) objects else null)
        }
}
