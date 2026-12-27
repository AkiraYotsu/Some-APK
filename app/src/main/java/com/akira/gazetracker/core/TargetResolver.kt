package com.akira.gazetracker.core

import kotlin.math.atan
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/** Dimensi terpanjang yang lazim (cm) per label, dipakai memperkirakan kedalaman objek. */
object SizePriors {
    private val cm = mapOf(
        "face" to 18.0, "person" to 100.0, "bicycle" to 170.0, "car" to 420.0, "motorcycle" to 200.0,
        "bus" to 1000.0, "truck" to 700.0, "traffic light" to 90.0, "fire hydrant" to 70.0,
        "stop sign" to 75.0, "parking meter" to 130.0, "bench" to 150.0, "bird" to 20.0, "cat" to 45.0,
        "dog" to 60.0, "backpack" to 45.0, "umbrella" to 90.0, "handbag" to 32.0, "tie" to 55.0,
        "suitcase" to 60.0, "frisbee" to 25.0, "sports ball" to 22.0, "baseball bat" to 85.0,
        "baseball glove" to 30.0, "skateboard" to 80.0, "tennis racket" to 68.0, "bottle" to 24.0,
        "wine glass" to 20.0, "cup" to 11.0, "fork" to 19.0, "knife" to 22.0, "spoon" to 17.0,
        "bowl" to 16.0, "banana" to 19.0, "apple" to 8.0, "sandwich" to 13.0, "orange" to 8.0,
        "broccoli" to 14.0, "carrot" to 17.0, "hot dog" to 16.0, "pizza" to 30.0, "donut" to 10.0,
        "cake" to 22.0, "chair" to 90.0, "couch" to 190.0, "potted plant" to 40.0, "bed" to 200.0,
        "dining table" to 140.0, "toilet" to 70.0, "tv" to 100.0, "laptop" to 34.0, "mouse" to 11.0,
        "remote" to 18.0, "keyboard" to 44.0, "cell phone" to 15.0, "microwave" to 50.0, "oven" to 70.0,
        "toaster" to 28.0, "sink" to 55.0, "refrigerator" to 175.0, "book" to 23.0, "clock" to 30.0,
        "vase" to 25.0, "scissors" to 18.0, "teddy bear" to 35.0, "hair drier" to 25.0, "toothbrush" to 19.0,
        "airplane" to 3000.0, "train" to 2000.0, "boat" to 500.0, "horse" to 220.0, "sheep" to 120.0,
        "cow" to 240.0, "elephant" to 500.0, "bear" to 180.0, "zebra" to 230.0, "giraffe" to 500.0,
        "skis" to 170.0, "snowboard" to 150.0, "kite" to 100.0, "surfboard" to 210.0
    )

    fun of(label: String) = cm[label] ?: 25.0
}

class TrackedBox(val id: Int, val label: String, val score: Float, val box: Box)

class GazeTarget(
    val trackId: Int,          // -1 = kamera
    val label: String,
    val distanceCm: Double,    // mata -> objek
    val score: Double
) {
    val isCamera get() = trackId < 0
}

class SceneResult(val targets: List<GazeTarget?>, val boxes: List<List<TrackedBox>>)

class RayPoint(val pos: Vec2, val cm: Double)

/** Titik-titik tiap stepCm di sepanjang sinar pandang, diproyeksikan ke gambar. */
fun projectRay(cam: PinholeCamera, eye: Vec3, gaze: Vec3, lengthCm: Double, stepCm: Double = 10.0): List<RayPoint> {
    val out = ArrayList<RayPoint>()
    var s = stepCm
    while (s < lengthCm - 2.0) {
        val p = cam.project(eye + gaze * s, 8.0) ?: return out
        out.add(RayPoint(p, s))
        s += stepCm
    }
    cam.project(eye + gaze * lengthCm, 8.0)?.let { out.add(RayPoint(it, lengthCm)) }
    return out
}

object TargetResolver {
    const val CAMERA_CONE_DEG = 8.0
    private val DEPTH_FACTORS = doubleArrayOf(0.65, 0.8, 1.0, 1.25, 1.55)
    private const val MIN_SCORE = 0.4

    private class Track(val id: Int, val label: String) {
        val frames = ArrayList<Int>()
        val items = ArrayList<SeenObject>()
    }

    fun resolve(
        observations: List<FrameObservation>,
        analysis: AnalysisResult,
        cam: PinholeCamera,
        depthScale: Double = 1.0
    ): SceneResult {
        val frames = analysis.frames
        val tracks = buildTracks(observations, frames)
        val boxes = frames.indices.map { i -> tracks.mapNotNull { boxAt(it, observations, i) } }
        val targets = arrayOfNulls<GazeTarget>(frames.size)
        frames.indices.filter { frames[it].fixationId >= 0 }
            .groupBy { frames[it].fixationId }
            .values.forEach { members ->
                val best = bestTarget(members, frames, boxes, cam, depthScale)
                if (best != null) for (k in members) targets[k] = best
            }
        return SceneResult(targets.toList(), boxes)
    }

    private fun buildTracks(obs: List<FrameObservation>, frames: List<FrameGaze>): List<Track> {
        val tracks = ArrayList<Track>()
        for (i in obs.indices) {
            val detected = obs[i].objects ?: continue
            val subject = frames[i].face
            val candidates = ArrayList<SeenObject>()
            for (o in detected) {
                if (subject != null) {
                    if (o.label == "person" && o.box.contains(subject.center)) continue // diri sendiri
                    if (o.box.iou(subject.bounds) > 0.35) continue
                }
                candidates.add(o)
            }
            if (subject != null) {
                for (face in obs[i].faces) {
                    val b = face.bounds()
                    if (b.iou(subject.bounds) < 0.2) candidates.add(SeenObject("face", 0.9f, b))
                }
            }
            val used = HashSet<Int>()
            for (o in candidates) {
                val match = tracks
                    .filter { it.label == o.label && it.id !in used && obs[i].timeMs - obs[it.frames.last()].timeMs <= 1500 }
                    .maxByOrNull { it.items.last().box.iou(o.box) }
                val track = if (match != null && match.items.last().box.iou(o.box) >= 0.25) match
                else Track(tracks.size, o.label).also { tracks.add(it) }
                track.frames.add(i)
                track.items.add(o)
                used.add(track.id)
            }
        }
        return tracks
    }

    private fun boxAt(t: Track, obs: List<FrameObservation>, i: Int): TrackedBox? {
        fun at(k: Int) = TrackedBox(t.id, t.label, t.items[k].score, t.items[k].box)
        val pos = t.frames.binarySearch(i)
        if (pos >= 0) return at(pos)
        val after = -pos - 1
        val before = after - 1
        val now = obs[i].timeMs
        val tb = if (before >= 0) obs[t.frames[before]].timeMs else null
        val ta = if (after < t.frames.size) obs[t.frames[after]].timeMs else null
        if (tb != null && ta != null && ta - tb <= 700) {
            val f = (now - tb).toDouble() / (ta - tb)
            val a = t.items[before].box
            val b = t.items[after].box
            fun lerp(x: Double, y: Double) = x + (y - x) * f
            return TrackedBox(
                t.id, t.label, t.items[before].score,
                Box(lerp(a.left, b.left), lerp(a.top, b.top), lerp(a.right, b.right), lerp(a.bottom, b.bottom))
            )
        }
        if (tb != null && now - tb <= 300) return at(before)
        if (ta != null && ta - now <= 300) return at(after)
        return null
    }

    private fun bestTarget(
        members: List<Int>, frames: List<FrameGaze>, boxes: List<List<TrackedBox>>,
        cam: PinholeCamera, depthScale: Double
    ): GazeTarget? {
        val gaze = frames[members.first()].gaze ?: return null
        val eyes = members.mapNotNull { frames[it].origin }
        if (eyes.isEmpty()) return null
        val eye = Vec3(median(eyes.map { it.x })!!, median(eyes.map { it.y })!!, median(eyes.map { it.z })!!)

        val offCamera = gaze.angleDegTo((-eye).normalized())
        if (offCamera <= CAMERA_CONE_DEG) {
            return GazeTarget(-1, "kamera", eye.length(), 1.0 - offCamera / (2 * CAMERA_CONE_DEG))
        }

        var best: GazeTarget? = null
        members.flatMap { boxes[it] }.groupBy { it.id }.forEach { (id, seen) ->
            if (seen.size < 0.3 * members.size) return@forEach
            val box = Box(
                median(seen.map { it.box.left })!!, median(seen.map { it.box.top })!!,
                median(seen.map { it.box.right })!!, median(seen.map { it.box.bottom })!!
            )
            val label = seen.first().label
            val longest = max(1.0, max(box.width, box.height))
            val z0 = (cam.focalPx * SizePriors.of(label) / longest * depthScale).coerceIn(10.0, 1000.0)
            val truncated = box.left <= 2 || box.top <= 2 || box.right >= cam.width - 2 || box.bottom >= cam.height - 2

            var minCost = Double.MAX_VALUE
            var distance = 0.0
            for (k in DEPTH_FACTORS) {
                val z = z0 * k
                val v = cam.unproject(box.cx, box.cy, z) - eye
                val d = v.length()
                val radius = 0.5 * min(box.width, box.height) * z / cam.focalPx
                val rho = atan(radius / max(d, 1.0)).toDeg()      // jari-jari sudut objek dilihat dari mata
                val miss = max(0.0, gaze.angleDegTo(v) - rho)
                val lk = ln(k) / 0.35
                val cost = (miss / 7.0) * (miss / 7.0) +
                    0.5 * lk * lk * (if (truncated) 0.25 else 1.0) +
                    0.3 * (rho / 25.0) * (rho / 25.0)             // objek raksasa jangan menelan semua
                if (cost < minCost) { minCost = cost; distance = d }
            }
            val score = exp(-0.5 * minCost) * (0.6 + 0.4 * seen.map { it.score.toDouble() }.average())
            if (score >= MIN_SCORE && score > (best?.score ?: 0.0)) {
                best = GazeTarget(id, label, distance, score)
            }
        }
        return best
    }
}
