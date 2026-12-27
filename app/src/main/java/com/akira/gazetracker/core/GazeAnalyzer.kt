package com.akira.gazetracker.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/** Kalibrasi pribadi. offset null = dikalibrasi otomatis dari isi video. */
data class Calibration(
    val offsetYaw: Double? = null,
    val offsetPitch: Double? = null,
    val distanceScale: Double = 1.0
)

enum class GazeState { NONE, BLINK, SACCADE, FIXATION }

class FrameGaze(val timeMs: Long) {
    var face: FaceSample? = null
    var state = GazeState.NONE
    var fixationId = -1
    var primary = EyeSide.RIGHT
    var gaze: Vec3? = null       // arah pandang, koordinat kamera
    var eye: Vec3? = null        // posisi mata utama (cm)
    var origin: Vec3? = null     // titik tengah dua mata: pangkal arah pandang gabungan
    var distanceCm = 0.0         // jarak sepanjang sumbu optik kamera -> mata
    var openRight = 0.0
    var openLeft = 0.0
    var confidence = 0.0
    var blink = false
    var headYaw: Double? = null  // sudut mata relatif kepala, sebelum offset netral
    var headPitch: Double? = null
}

class AnalysisResult(
    val frames: List<FrameGaze>,
    val eyeParams: EyeParams,
    val ipdCm: Double,
    val neutralYaw: Double,
    val neutralPitch: Double,
    val vorWindows: Int,
    val fixationThresholdDeg: Double
)

fun median(values: List<Double>): Double? {
    if (values.isEmpty()) return null
    val s = values.sorted()
    val n = s.size
    return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2
}

private fun percentile(values: List<Double>, q: Double): Double? {
    if (values.isEmpty()) return null
    val s = values.sorted()
    return s[((s.size - 1) * q).toInt()]
}

private fun correlation(a: List<Double>, b: List<Double>): Double {
    val ma = a.average()
    val mb = b.average()
    var ab = 0.0
    var aa = 0.0
    var bb = 0.0
    for (i in a.indices) {
        val x = a[i] - ma
        val y = b[i] - mb
        ab += x * y; aa += x * x; bb += y * y
    }
    return if (aa < 1e-9 || bb < 1e-9) 0.0 else ab / sqrt(aa * bb)
}

private fun range(v: List<Double>) = v.maxOf { it } - v.minOf { it }

private inline fun forWindow(frames: List<FrameGaze>, i: Int, halfMs: Long, action: (Int) -> Unit) {
    var j = i
    while (j >= 0 && frames[i].timeMs - frames[j].timeMs <= halfMs) { action(j); j-- }
    j = i + 1
    while (j < frames.size && frames[j].timeMs - frames[i].timeMs <= halfMs) { action(j); j++ }
}

object GazeAnalyzer {

    fun analyze(
        observations: List<FrameObservation>,
        cam: PinholeCamera,
        calib: Calibration = Calibration()
    ): AnalysisResult {
        val frames = observations.map { FrameGaze(it.timeMs) }
        var last: Vec2? = null
        observations.forEachIndexed { i, o ->
            val face = pickSubject(o.faces, last) ?: return@forEachIndexed
            val sample = EyeExtractor.extract(face, cam)
            frames[i].face = sample
            last = Vec2(sample.bounds.cx, sample.bounds.cy)
        }
        detectBlinks(frames)
        val ipd = estimateDistance(frames, cam, calib.distanceScale)
        val (params, windows) = fitEyeParams(frames)
        val (neutralYaw, neutralPitch) = combineEyes(frames, params, calib)
        val directions = worldGaze(frames, neutralYaw, neutralPitch)
        val threshold = segmentFixations(frames, directions)
        selectPrimaryEye(frames)
        locateEyes(frames, cam)
        return AnalysisResult(frames, params, ipd, neutralYaw, neutralPitch, windows, threshold)
    }

    /** Offset netral bila pengguna menyatakan "pada waktu ini aku menatap kamera". */
    fun cameraCalibration(result: AnalysisResult, timeMs: Long): Pair<Double, Double>? {
        val samples = result.frames.filter {
            abs(it.timeMs - timeMs) <= 250 && !it.blink && it.headYaw != null && it.origin != null
        }
        if (samples.isEmpty()) return null
        val limit = 25.0.toRad()
        val yaws = ArrayList<Double>()
        val pitches = ArrayList<Double>()
        for (f in samples) {
            val toCamera = f.face!!.head.transposeTimes((-f.origin!!).normalized())
            yaws.add(f.headYaw!! - yawOf(toCamera))
            pitches.add(f.headPitch!! - pitchOf(toCamera))
        }
        return median(yaws)!!.coerceIn(-limit, limit) to median(pitches)!!.coerceIn(-limit, limit)
    }

    private fun pickSubject(faces: List<FaceData>, last: Vec2?): FaceData? {
        val sized = faces.filter { it.isComplete }.map { it to it.bounds() }
        if (sized.isEmpty()) return null
        val largest = sized.maxOf { it.second.area }
        val candidates = sized.filter { it.second.area >= 0.5 * largest }
        return if (last == null) candidates.maxByOrNull { it.second.area }?.first
        else candidates.minByOrNull { (Vec2(it.second.cx, it.second.cy) - last).length() }?.first
    }

    private fun detectBlinks(frames: List<FrameGaze>) {
        val withFace = frames.filter { it.face != null }
        val baseRight = max(0.35, percentile(withFace.map { it.face!!.right.apertureCm }, 0.8) ?: 0.9)
        val baseLeft = max(0.35, percentile(withFace.map { it.face!!.left.apertureCm }, 0.8) ?: 0.9)
        for (f in withFace) {
            val s = f.face!!
            f.openRight = (s.right.apertureCm / baseRight).coerceIn(0.0, 1.3)
            f.openLeft = (s.left.apertureCm / baseLeft).coerceIn(0.0, 1.3)
            val wr = s.visibility(EyeSide.RIGHT)
            val wl = s.visibility(EyeSide.LEFT)
            val open = if (wr + wl > 1e-6) (wr * f.openRight + wl * f.openLeft) / (wr + wl)
            else max(f.openRight, f.openLeft)
            // Melirik ke bawah juga menurunkan kelopak, jadi setengah tertutup saja belum cukup.
            f.blink = open < 0.3 || s.blinkScore > 0.65 || (open < 0.45 && s.blinkScore > 0.4)
        }
    }

    /** Jarak dari ukuran iris (11.7 mm) yang dihaluskan lewat jarak antar pupil milik orang itu. */
    private fun estimateDistance(frames: List<FrameGaze>, cam: PinholeCamera, scale: Double): Double {
        val frontal = frames.filter { it.face != null && !it.blink && abs(it.face!!.head.yawDeg) < 20 }
        val ipd = median(frontal.map {
            val s = it.face!!
            IRIS_DIAMETER_CM * s.ipdPx / ((s.right.irisPx + s.left.irisPx) / 2)
        })?.coerceIn(5.2, 7.4) ?: 6.3
        val raw = frames.map { f ->
            f.face?.let { s ->
                if (abs(s.head.yawDeg) < 35 && s.ipdPx > 1) cam.focalPx * ipd / s.ipdPx
                else cam.focalPx * IRIS_DIAMETER_CM /
                    (if (s.right.facing >= s.left.facing) s.right else s.left).irisPx
            }
        }
        for (i in frames.indices) {
            val own = raw[i] ?: continue
            val window = ArrayList<Double>()
            forWindow(frames, i, 250) { k -> raw[k]?.let { window.add(it) } }
            frames[i].distanceCm = (median(window) ?: own) * scale
        }
        return ipd
    }

    private fun mix(a: Double?, b: Double?, weightA: Double): Double? = when {
        a != null && b != null -> a * weightA + b * (1 - weightA)
        else -> a ?: b
    }

    private fun eyeAngles(e: EyeSample, params: EyeParams, headYawDeg: Double): DoubleArray? {
        val geo = e.geo?.solve(params)
        // Saat kepala sangat miring, geometri kurang andal: beri porsi lebih ke blendshape.
        val large = ((abs(headYawDeg) - 25.0) / 30.0).coerceIn(0.0, 1.0)
        val yaw = mix(geo?.get(0), e.blendYaw, 0.55 * (1 - 0.7 * large)) ?: return null
        val pitch = mix(geo?.get(1), e.blendPitch, 0.2) ?: return null
        return doubleArrayOf(yaw * params.gain, pitch * params.gain)
    }

    /** Gabungan kedua mata, dibobot keterlihatan x keterbukaan. */
    private fun fuse(f: FrameGaze, params: EyeParams, biasYaw: Double, biasPitch: Double): DoubleArray? {
        val s = f.face ?: return null
        var total = 0.0
        var yaw = 0.0
        var pitch = 0.0
        eyeAngles(s.right, params, s.head.yawDeg)?.let {
            val w = s.visibility(EyeSide.RIGHT) * f.openRight.coerceIn(0.05, 1.0)
            total += w; yaw += w * (it[0] + biasYaw / 2); pitch += w * (it[1] + biasPitch / 2)
        }
        eyeAngles(s.left, params, s.head.yawDeg)?.let {
            val w = s.visibility(EyeSide.LEFT) * f.openLeft.coerceIn(0.05, 1.0)
            total += w; yaw += w * (it[0] - biasYaw / 2); pitch += w * (it[1] - biasPitch / 2)
        }
        return if (total > 1e-6) doubleArrayOf(yaw / total, pitch / total) else null
    }

    /**
     * Kalibrasi dari refleks VOR: saat mata menahan satu titik sementara kepala berputar,
     * arah pandang di ruang harus konstan. Cari parameter bola mata yang paling memenuhinya.
     */
    private fun fitEyeParams(frames: List<FrameGaze>): Pair<EyeParams, Int> {
        val default = EyeParams()
        val base = frames.map { fuse(it, default, 0.0, 0.0) }
        val windows = ArrayList<List<Int>>()
        var i = 0
        while (i < frames.size) {
            val idx = ArrayList<Int>()
            var k = i
            while (k < frames.size && frames[k].timeMs - frames[i].timeMs <= 600) {
                if (base[k] != null && !frames[k].blink) idx.add(k)
                k++
            }
            if (idx.size >= 8) {
                val headYaw = idx.map { frames[it].face!!.head.yawDeg }
                val headPitch = idx.map { frames[it].face!!.head.pitchDeg }
                val counterYaw = range(headYaw) >= 8 && correlation(headYaw, idx.map { base[it]!![0] }) <= -0.8
                val counterPitch = range(headPitch) >= 8 && correlation(headPitch, idx.map { base[it]!![1] }) <= -0.8
                if (counterYaw || counterPitch) windows.add(idx)
            }
            var next = i + 1
            while (next < frames.size && frames[next].timeMs - frames[i].timeMs < 200) next++
            i = next
        }
        if (windows.size < 3) return default to windows.size

        var best = default
        var bestCost = Double.MAX_VALUE
        for (depth in doubleArrayOf(0.5, 0.65, 0.8, 0.95, 1.1)) {
            for (gain in doubleArrayOf(0.85, 1.0, 1.15, 1.3, 1.45)) {
                val p = EyeParams(depthCm = depth, gain = gain)
                var cost = 0.0
                for (w in windows) {
                    val dirs = w.mapNotNull { k ->
                        fuse(frames[k], p, 0.0, 0.0)?.let { a ->
                            frames[k].face!!.head * directionFromAngles(a[0], a[1])
                        }
                    }
                    if (dirs.size < 3) continue
                    val mean = dirs.reduce { acc, v -> acc + v }.normalized()
                    cost += dirs.sumOf { val d = it.angleDegTo(mean); d * d } / dirs.size
                }
                val dp = (depth - 0.8) / 0.3
                val dg = (gain - 1.0) / 0.25
                cost = cost / windows.size + 4.0 * (dp * dp + dg * dg)
                if (cost < bestCost) { bestCost = cost; best = p }
            }
        }
        return best to windows.size
    }

    private fun combineEyes(frames: List<FrameGaze>, params: EyeParams, calib: Calibration): Pair<Double, Double> {
        // Selisih tetap antar mata (bias landmark per orang): samakan supaya ganti mata tidak meloncat.
        val yawDiff = ArrayList<Double>()
        val pitchDiff = ArrayList<Double>()
        for (f in frames) {
            val s = f.face ?: continue
            if (f.blink || s.right.facing < 0.75 || s.left.facing < 0.75) continue
            val r = eyeAngles(s.right, params, s.head.yawDeg) ?: continue
            val l = eyeAngles(s.left, params, s.head.yawDeg) ?: continue
            yawDiff.add(l[0] - r[0])
            pitchDiff.add(l[1] - r[1])
        }
        val limit = 12.0.toRad()
        val biasYaw = (median(yawDiff) ?: 0.0).coerceIn(-limit, limit)
        val biasPitch = (median(pitchDiff) ?: 0.0).coerceIn(-limit, limit)
        for (f in frames) {
            val a = fuse(f, params, biasYaw, biasPitch) ?: continue
            f.headYaw = a[0]
            f.headPitch = a[1]
        }

        val userYaw = calib.offsetYaw
        val userPitch = calib.offsetPitch
        if (userYaw != null && userPitch != null) return userYaw to userPitch

        // Otomatis (konservatif): rata-rata posisi mata saat kepala menghadap depan ~ posisi netral.
        val straight = frames.filter {
            !it.blink && it.headYaw != null &&
                abs(it.face!!.head.yawDeg) < 15 && abs(it.face!!.head.pitchDeg) < 20
        }
        val maxNeutral = 8.0.toRad()
        val yaw = (median(straight.map { it.headYaw!! }) ?: 0.0).coerceIn(-maxNeutral, maxNeutral) * 0.5
        val pitch = (median(straight.map { it.headPitch!! }) ?: 0.0).coerceIn(-maxNeutral, maxNeutral) * 0.5
        return yaw to pitch
    }

    private fun worldGaze(frames: List<FrameGaze>, neutralYaw: Double, neutralPitch: Double): Array<Vec3?> {
        val n = frames.size
        val raw = arrayOfNulls<Vec3>(n)
        for (i in 0 until n) {
            val f = frames[i]
            val yaw = f.headYaw ?: continue
            if (f.blink) continue
            raw[i] = f.face!!.head * directionFromAngles(yaw - neutralYaw, f.headPitch!! - neutralPitch)
        }
        // Isi celah kedipan pendek dengan interpolasi.
        var i = 0
        while (i < n) {
            if (raw[i] != null) { i++; continue }
            var j = i
            while (j < n && raw[j] == null && frames[j].face != null) j++
            if (i > 0 && j > i && j < n && raw[i - 1] != null && raw[j] != null) {
                val t0 = frames[i - 1].timeMs
                val span = frames[j].timeMs - t0
                if (span <= 450) {
                    val a = raw[i - 1]!!
                    val b = raw[j]!!
                    for (k in i until j) {
                        val t = (frames[k].timeMs - t0).toDouble() / span
                        raw[k] = (a * (1 - t) + b * t).normalized()
                    }
                }
            }
            i = max(j, i + 1)
        }
        // Median 3 sampel untuk membuang lonjakan satu frame.
        return Array(n) { k ->
            if (raw[k] == null) null else {
                val w = (k - 1..k + 1).mapNotNull { raw.getOrNull(it) }
                Vec3(median(w.map { it.x })!!, median(w.map { it.y })!!, median(w.map { it.z })!!).normalized()
            }
        }
    }

    /**
     * Segmentasi fiksasi (I-DT). Kunci hanya berlaku di dalam satu fiksasi: begitu mata
     * melompat (saccade) kunci lama langsung gugur, tidak ada "magnet" yang terbawa.
     */
    private fun segmentFixations(frames: List<FrameGaze>, dirs: Array<Vec3?>): Double {
        val steps = ArrayList<Double>()
        for (i in 1 until dirs.size) {
            val a = dirs[i - 1]
            val b = dirs[i]
            if (a != null && b != null) steps.add(a.angleDegTo(b))
        }
        val threshold = (2.5 * (median(steps) ?: 1.0)).coerceIn(4.5, 9.0)

        var i = 0
        var id = 0
        while (i < frames.size) {
            val start = dirs[i]
            if (start == null) { i++; continue }
            var sum: Vec3 = start
            var last = i
            var count = 1
            var j = i + 1
            while (j < frames.size) {
                val g = dirs[j] ?: break
                if (g.angleDegTo(sum) <= threshold) {
                    sum += g; last = j; count++; j++
                    continue
                }
                val next = dirs.getOrNull(j + 1)
                if (next != null && next.angleDegTo(sum) <= threshold) { j++; continue }
                break
            }
            if (frames[last].timeMs - frames[i].timeMs >= 150 && count >= 3) {
                val center = sum.normalized()
                for (k in i until j) {
                    frames[k].fixationId = id
                    frames[k].gaze = center
                    frames[k].state = GazeState.FIXATION
                }
                id++
                i = j
            } else {
                frames[i].state = GazeState.SACCADE
                frames[i].gaze = start
                i++
            }
        }
        for (f in frames) if (f.blink && f.face != null) f.state = GazeState.BLINK
        return threshold
    }

    /** Mata utama = yang paling terlihat kamera; dengan histeresis dan konfirmasi ke depan. */
    private fun selectPrimaryEye(frames: List<FrameGaze>) {
        val diff = frames.map { f ->
            val s = f.face
            if (s == null || f.blink) null
            else s.visibility(EyeSide.LEFT) * f.openLeft.coerceIn(0.0, 1.0) -
                s.visibility(EyeSide.RIGHT) * f.openRight.coerceIn(0.0, 1.0)
        }
        val smooth = frames.indices.map { i ->
            val w = ArrayList<Double>()
            forWindow(frames, i, 150) { k -> diff[k]?.let { w.add(it) } }
            median(w)
        }
        var current = if ((median(smooth.filterNotNull().take(30)) ?: 0.0) > 0.03) EyeSide.LEFT
        else EyeSide.RIGHT
        for (i in frames.indices) {
            val d = smooth[i]
            if (d != null && abs(d) > 0.12) {
                val want = if (d > 0) EyeSide.LEFT else EyeSide.RIGHT
                if (want != current) {
                    var sum = 0.0
                    var count = 0
                    var k = i
                    while (k < frames.size && frames[k].timeMs - frames[i].timeMs <= 200) {
                        smooth[k]?.let { sum += it; count++ }
                        k++
                    }
                    val mean = if (count > 0) sum / count else d
                    if (if (want == EyeSide.LEFT) mean > 0.1 else mean < -0.1) current = want
                }
            }
            frames[i].primary = current
        }
    }

    private fun locateEyes(frames: List<FrameGaze>, cam: PinholeCamera) {
        for (f in frames) {
            val s = f.face ?: continue
            val e = s.eye(f.primary)
            f.eye = cam.unproject(e.iris.x, e.iris.y, f.distanceCm)
            val between = (s.right.iris + s.left.iris) * 0.5
            f.origin = cam.unproject(between.x, between.y, f.distanceCm)
            val open = if (f.primary == EyeSide.LEFT) f.openLeft else f.openRight
            val size = (e.irisPx / 12.0).coerceIn(0.25, 1.0)
            val steady = if (f.state == GazeState.FIXATION) 1.0 else 0.6
            f.confidence = (size * open.coerceIn(0.0, 1.0) * e.facing * steady).coerceIn(0.0, 1.0)
        }
    }
}
