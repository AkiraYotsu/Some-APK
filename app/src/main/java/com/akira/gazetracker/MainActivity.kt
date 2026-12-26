package com.akira.gazetracker

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PointF
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.hypot

class MainActivity : AppCompatActivity() {

    private data class CandidateTarget(
        val point: PointF,
        val kind: String, // "FACE" atau "OBJECT"
        val weight: Float
    )

    private data class ProcessedFrame(
        val timeMs: Long,
        val framePath: String,
        val cropPath: String?,
        val width: Int,
        val height: Int,
        val primaryEyeLabel: String,
        val assistEyeLabel: String,
        val rays: List<GazeOverlayView.GazeRay>,
        val hSmooth: Float,
        val vSmooth: Float
    )

    // State pelacakan target persisten (VOR fixation lock) agar tidak mudah terdistract
    private class FixationLock {
        var anchor: PointF? = null
        var kind: String = "OBJECT"
        var strength: Float = 0f // 0..1
        var missCount: Int = 0

        fun reset() {
            anchor = null
            strength = 0f
            missCount = 0
        }
    }

    private lateinit var ivVideoFrame: ImageView
    private lateinit var ivEyeCrop: ImageView
    private lateinit var gazeOverlay: GazeOverlayView
    private lateinit var eyeGraph: EyeGraphView
    private lateinit var tvStatus: TextView
    private lateinit var tvTime: TextView
    private lateinit var tvEyeDetailTitle: TextView
    private lateinit var tvModeBadge: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var btnPlayPause: Button
    private lateinit var btnReplay: Button
    private lateinit var layoutProcessing: LinearLayout
    private lateinit var progressBar: ProgressBar
    private lateinit var tvProgressDetail: TextView

    private var faceLandmarker: FaceLandmarker? = null
    private var processJob: Job? = null

    private val frames = mutableListOf<ProcessedFrame>()
    private val bitmapCache = object : LruCache<String, Bitmap>(24) {}
    private var currentIdx = 0
    private var isPlaying = false
    private val stepMs = 80L

    private val handler = Handler(Looper.getMainLooper())
    private val playbackRunnable = object : Runnable {
        override fun run() {
            if (!isPlaying || frames.isEmpty()) return
            renderFrame(currentIdx)
            if (currentIdx < frames.lastIndex) {
                currentIdx++
                handler.postDelayed(this, stepMs)
            } else {
                isPlaying = false
                btnPlayPause.text = "Play"
            }
        }
    }

    private val pickVideo = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) preprocessVideo(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        ivVideoFrame = findViewById(R.id.ivVideoFrame)
        ivEyeCrop = findViewById(R.id.ivEyeCrop)
        gazeOverlay = findViewById(R.id.gazeOverlay)
        eyeGraph = findViewById(R.id.eyeGraph)
        tvStatus = findViewById(R.id.tvStatus)
        tvTime = findViewById(R.id.tvTime)
        tvEyeDetailTitle = findViewById(R.id.tvEyeDetailTitle)
        tvModeBadge = findViewById(R.id.tvModeBadge)
        seekBar = findViewById(R.id.seekBar)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        btnReplay = findViewById(R.id.btnReplay)
        layoutProcessing = findViewById(R.id.layoutProcessing)
        progressBar = findViewById(R.id.progressBar)
        tvProgressDetail = findViewById(R.id.tvProgressDetail)

        findViewById<Button>(R.id.btnPickVideo).setOnClickListener {
            pausePlayback()
            pickVideo.launch("video/*")
        }

        btnPlayPause.setOnClickListener {
            if (isPlaying) pausePlayback() else startPlayback()
        }

        btnReplay.setOnClickListener {
            if (frames.isNotEmpty()) {
                currentIdx = 0
                startPlayback()
            }
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && frames.isNotEmpty()) {
                    currentIdx = progress.coerceIn(0, frames.lastIndex)
                    renderFrame(currentIdx)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {
                pausePlayback()
            }
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        initLandmarker()
    }

    private fun initLandmarker() {
        val baseOptions = BaseOptions.builder()
            .setModelAssetPath("face_landmarker.task")
            .build()

        val options = FaceLandmarker.FaceLandmarkerOptions.builder()
            .setBaseOptions(baseOptions)
            .setRunningMode(RunningMode.IMAGE)
            .setNumFaces(4)
            .build()

        faceLandmarker = FaceLandmarker.createFromOptions(this, options)
    }

    private fun preprocessVideo(uri: Uri) {
        processJob?.cancel()
        pausePlayback()
        frames.clear()
        bitmapCache.evictAll()
        eyeGraph.clear()

        btnPlayPause.isEnabled = false
        btnReplay.isEnabled = false
        seekBar.isEnabled = false
        layoutProcessing.visibility = View.VISIBLE
        progressBar.progress = 0
        tvProgressDetail.text = "Menyiapkan video..."
        tvStatus.text = "Pre-processing..."

        processJob = lifecycleScope.launch(Dispatchers.Default) {
            val cacheDir = File(cacheDir, "gaze_frames")
            if (cacheDir.exists()) cacheDir.deleteRecursively()
            cacheDir.mkdirs()

            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(this@MainActivity, uri)
                val durationMs = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION
                )?.toLongOrNull() ?: 0L

                val totalSteps = (durationMs / stepMs).coerceAtLeast(1L)
                var timeMs = 0L
                var stepIdx = 0L

                var smoothH = 0f
                var smoothV = 0f
                var prevYaw = 0f
                var prevPitch = 0f
                var prevRawH = 0f
                var prevRawV = 0f
                var dominantIsRight = true
                var eyeSwitchCooldown = 0
                val fixationLock = FixationLock()

                while (timeMs <= durationMs) {
                    val rawFull = retriever.getFrameAtTime(
                        timeMs * 1000L,
                        MediaMetadataRetriever.OPTION_CLOSEST
                    )
                    if (rawFull != null) {
                        val raw = scaleDownIfNeeded(rawFull, 720)
                        val mpImage = BitmapImageBuilder(raw).build()
                        val result = faceLandmarker?.detect(mpImage)
                        val rays = mutableListOf<GazeOverlayView.GazeRay>()
                        var cropBmp: Bitmap? = null
                        var framePrimaryEye = if (dominantIsRight) "R" else "L"
                        var frameAssistEye = if (dominantIsRight) "L" else "R"

                        if (result != null && result.faceLandmarks().isNotEmpty()) {
                            val faceTargets = buildFaceTargets(result)
                            val faces = result.faceLandmarks()

                            for ((idx, lm) in faces.withIndex()) {
                                if (lm.size <= 477) continue

                                val nose = lm[1]
                                val cheekL = lm[234]
                                val cheekR = lm[454]
                                val fore = lm[10]
                                val chin = lm[152]

                                val faceW = (cheekR.x() - cheekL.x()).coerceAtLeast(0.001f)
                                val faceH = (chin.y() - fore.y()).coerceAtLeast(0.001f)
                                val yawApprox = (((nose.x() - cheekL.x()) / faceW) - 0.5f) * 2.2f
                                val pitchApprox = (((nose.y() - fore.y()) / faceH) - 0.52f) * 2.2f

                                // Hitung geometri & keterbukaan kedua mata (R = kanan pada frame/landmark 33..133, L = 362..263)
                                val rOuter = lm[33]; val rInner = lm[133]
                                val rTop = lm[159]; val rBottom = lm[145]; val rIris = lm[468]

                                val lOuter = lm[362]; val lInner = lm[263]
                                val lTop = lm[386]; val lBottom = lm[374]; val lIris = lm[473]

                                val rW = hypot(rInner.x() - rOuter.x(), rInner.y() - rOuter.y()).coerceAtLeast(0.001f)
                                val rH = hypot(rBottom.x() - rTop.x(), rBottom.y() - rTop.y()).coerceAtLeast(0.001f)
                                val rOpen = (rH / rW).coerceIn(0f, 0.5f)
                                val rHRatio = ((rIris.x() - rOuter.x()) / ((rInner.x() - rOuter.x()).takeIf { abs(it) > 0.001f } ?: 0.001f) - 0.5f) * 2f
                                val rVRatio = ((rIris.y() - rTop.y()) / ((rBottom.y() - rTop.y()).takeIf { abs(it) > 0.001f } ?: 0.001f) - 0.5f) * 2f

                                val lW = hypot(lInner.x() - lOuter.x(), lInner.y() - lOuter.y()).coerceAtLeast(0.001f)
                                val lH = hypot(lBottom.x() - lTop.x(), lBottom.y() - lTop.y()).coerceAtLeast(0.001f)
                                val lOpen = (lH / lW).coerceIn(0f, 0.5f)
                                val lHRatio = ((lIris.x() - lOuter.x()) / ((lInner.x() - lOuter.x()).takeIf { abs(it) > 0.001f } ?: 0.001f) - 0.5f) * 2f
                                val lVRatio = ((lIris.y() - lTop.y()) / ((lBottom.y() - lTop.y()).takeIf { abs(it) > 0.001f } ?: 0.001f) - 0.5f) * 2f

                                // Dinamis ganti mata utama (R/L) berdasarkan sudut wajah (yaw) & visibilitas retina (rW/lW + rOpen/lOpen)
                                // Hysteresis + cooldown supaya tidak kedip bolak-balik saat wajah menghadap depan
                                val rScore = rOpen * 1.4f + (rW / faceW) * 2.2f + (if (yawApprox < -0.15f) 0.25f else 0f)
                                val lScore = lOpen * 1.4f + (lW / faceW) * 2.2f + (if (yawApprox > 0.15f) 0.25f else 0f)

                                val useRightPrimary = if (idx == 0) {
                                    if (eyeSwitchCooldown > 0) eyeSwitchCooldown--
                                    val wantRight = rScore >= lScore
                                    if (wantRight != dominantIsRight && abs(rScore - lScore) > 0.08f && eyeSwitchCooldown == 0) {
                                        dominantIsRight = wantRight
                                        eyeSwitchCooldown = 3
                                    }
                                    dominantIsRight
                                } else {
                                    rScore >= lScore
                                }

                                val pLabel = if (useRightPrimary) "R" else "L"
                                val aLabel = if (useRightPrimary) "L" else "R"

                                val pOrigin = if (useRightPrimary) PointF(rIris.x(), rIris.y()) else PointF(lIris.x(), lIris.y())
                                val aOrigin = if (useRightPrimary) PointF(lIris.x(), lIris.y()) else PointF(rIris.x(), rIris.y())
                                val pOpen = if (useRightPrimary) rOpen else lOpen
                                val aOpen = if (useRightPrimary) lOpen else rOpen

                                val rawH = (if (useRightPrimary) rHRatio else lHRatio).coerceIn(-1.2f, 1.2f)
                                val rawV = (if (useRightPrimary) rVRatio else lVRatio).coerceIn(-1.2f, 1.2f)

                                // Deteksi VOR (Vestibulo-Ocular Reflex): saat kepala bergerak ke satu arah (dYaw),
                                // tetapi mata mengkompensasi berlawanan arah (dRawH) -> mata sedang mengunci objek!
                                val dYaw = yawApprox - prevYaw
                                val dPitch = pitchApprox - prevPitch
                                val dRawH = rawH - prevRawH
                                val dRawV = rawV - prevRawV

                                val vorHorizontal = (abs(dYaw) > 0.02f && dYaw * dRawH < -0.0005f)
                                val vorVertical = (abs(dPitch) > 0.02f && dPitch * dRawV < -0.0005f)
                                val isVorLocking = (vorHorizontal || vorVertical)

                                val lidFactor = ((pOpen - 0.07f) / 0.14f).coerceIn(0.18f, 1.0f)
                                val sideFactor = (1f - (abs(yawApprox) * 0.45f)).coerceIn(0.4f, 1.0f)

                                // World-space gaze estimation (mengurangi efek putaran kepala berlebih saat mata mengunci)
                                val headWeightH = if (isVorLocking) 0.35f else (1f - 0.42f * sideFactor)
                                val hEst = (rawH * 0.72f + yawApprox * headWeightH).coerceIn(-1f, 1f)
                                val vEst = (rawV * lidFactor + pitchApprox * (1f - lidFactor * 0.5f) - (if (pOpen < 0.11f) 0.22f else 0f))
                                    .coerceIn(-1f, 1f)

                                val confidence = (lidFactor * 0.6f + sideFactor * 0.4f).coerceIn(0.2f, 1.0f)
                                val reach = (0.16f + 0.28f * confidence).coerceIn(0.14f, 0.44f)
                                val projPoint = PointF(
                                    (pOrigin.x + hEst * reach * 1.38f).coerceIn(0.02f, 0.98f),
                                    (pOrigin.y + vEst * reach * 1.0f).coerceIn(0.02f, 0.98f)
                                )

                                // Deteksi kandidat objek di sepanjang koridor ray (termasuk objek di atas meja)
                                val objectTargets = detectDirectionalObjectTargets(raw, pOrigin, projPoint, result)
                                val otherCandidates = (faceTargets + objectTargets).filterNot {
                                    hypot(it.point.x - nose.x(), it.point.y - nose.y()) < 0.08f
                                }

                                val snapped = if (idx == 0) {
                                    updateFixationLock(fixationLock, pOrigin, projPoint, otherCandidates, isVorLocking)
                                } else {
                                    snapSimple(pOrigin, projPoint, otherCandidates)
                                }

                                val finalTarget = snapped.first
                                val snappedKind = snapped.second
                                val isSnapped = snappedKind != null
                                val lockStrength = if (idx == 0) fixationLock.strength else 0f

                                val assistTarget = if (aOpen > 0.06f) {
                                    PointF(
                                        (finalTarget.x * 0.88f + (aOrigin.x + hEst * reach) * 0.12f).coerceIn(0.02f, 0.98f),
                                        (finalTarget.y * 0.88f + (aOrigin.y + vEst * reach * 0.85f) * 0.12f).coerceIn(0.02f, 0.98f)
                                    )
                                } else null

                                if (idx == 0) {
                                    framePrimaryEye = pLabel
                                    frameAssistEye = aLabel
                                    val emaAlpha = if (lockStrength > 0.45f) 0.18f else 0.30f
                                    smoothH = smoothH * (1f - emaAlpha) + hEst * emaAlpha
                                    smoothV = smoothV * (1f - emaAlpha) + vEst * emaAlpha
                                    prevYaw = yawApprox
                                    prevPitch = pitchApprox
                                    prevRawH = rawH
                                    prevRawV = rawV
                                    cropBmp = cropEye(raw, pOrigin.x, pOrigin.y)
                                }

                                val label = when {
                                    lockStrength > 0.55f -> "LOCKED"
                                    snappedKind == "FACE" -> "FACE"
                                    snappedKind == "OBJECT" -> "OBJECT"
                                    abs(yawApprox) > 0.55f -> "SIDE"
                                    vEst > 0.32f -> "DOWN"
                                    vEst < -0.35f -> "UP"
                                    else -> "GAZE"
                                }

                                rays.add(
                                    GazeOverlayView.GazeRay(
                                        primaryOrigin = pOrigin,
                                        primaryTarget = finalTarget,
                                        assistOrigin = if (aOpen > 0.06f) aOrigin else null,
                                        assistTarget = assistTarget,
                                        primaryEyeLabel = pLabel,
                                        confidence = confidence,
                                        lockStrength = lockStrength,
                                        label = label,
                                        isSnappedToTarget = isSnapped
                                    )
                                )
                            }
                        }

                        val frameFile = File(cacheDir, "f_${stepIdx}.jpg")
                        saveJpeg(raw, frameFile, 82)
                        var cropPath: String? = null
                        if (cropBmp != null) {
                            val cropFile = File(cacheDir, "c_${stepIdx}.jpg")
                            saveJpeg(cropBmp, cropFile, 88)
                            cropPath = cropFile.absolutePath
                        }

                        frames.add(
                            ProcessedFrame(
                                timeMs = timeMs,
                                framePath = frameFile.absolutePath,
                                cropPath = cropPath,
                                width = raw.width,
                                height = raw.height,
                                primaryEyeLabel = framePrimaryEye,
                                assistEyeLabel = frameAssistEye,
                                rays = rays,
                                hSmooth = smoothH,
                                vSmooth = smoothV
                            )
                        )
                    }

                    stepIdx++
                    val pct = ((stepIdx * 100) / totalSteps).toInt().coerceIn(0, 100)
                    withContext(Dispatchers.Main) {
                        progressBar.progress = pct
                        tvProgressDetail.text = "Memproses frame... $pct% (${timeMs / 1000.0}s)"
                    }
                    timeMs += stepMs
                }

                withContext(Dispatchers.Main) {
                    layoutProcessing.visibility = View.GONE
                    if (frames.isNotEmpty()) {
                        eyeGraph.setTimeline(frames.map { it.hSmooth }, frames.map { it.vSmooth })
                        seekBar.max = frames.lastIndex
                        seekBar.progress = 0
                        seekBar.isEnabled = true
                        btnPlayPause.isEnabled = true
                        btnReplay.isEnabled = true
                        currentIdx = 0
                        renderFrame(0)
                        tvStatus.text = "Siap (${frames.size} frame)"
                        startPlayback()
                    } else {
                        tvStatus.text = "Tidak ada frame yang terbaca"
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    layoutProcessing.visibility = View.GONE
                    tvStatus.text = "Error: ${e.message}"
                }
            } finally {
                retriever.release()
            }
        }
    }

    private fun buildFaceTargets(result: FaceLandmarkerResult): List<CandidateTarget> {
        val list = mutableListOf<CandidateTarget>()
        for (lm in result.faceLandmarks()) {
            if (lm.size <= 152) continue
            list.add(CandidateTarget(PointF(lm[1].x(), lm[1].y()), "FACE", 1.0f))
            list.add(CandidateTarget(PointF(lm[13].x(), lm[13].y()), "FACE", 0.72f))
        }
        return list
    }

    // Deteksi objek terarah (di sepanjang koridor gaze ray & area meja/bawah) berbasis kontras gradien lokal
    private fun detectDirectionalObjectTargets(
        frame: Bitmap,
        origin: PointF,
        proj: PointF,
        result: FaceLandmarkerResult
    ): List<CandidateTarget> {
        val gridX = 20
        val gridY = 14
        val small = Bitmap.createScaledBitmap(frame, gridX, gridY, true)
        val faceCenters = result.faceLandmarks().mapNotNull { lm ->
            if (lm.size > 1) PointF(lm[1].x(), lm[1].y()) else null
        }

        val rayDx = proj.x - origin.x
        val rayDy = proj.y - origin.y
        val rayLen = hypot(rayDx, rayDy).coerceAtLeast(0.001f)
        val dirX = rayDx / rayLen
        val dirY = rayDy / rayLen

        val list = mutableListOf<CandidateTarget>()
        var bestScore = 0f
        var bestPt: PointF? = null

        for (y in 1 until gridY - 1) {
            for (x in 1 until gridX - 1) {
                val nx = x.toFloat() / (gridX - 1)
                val ny = y.toFloat() / (gridY - 1)
                if (faceCenters.any { hypot(it.x - nx, it.y - ny) < 0.14f }) continue

                val vx = nx - origin.x
                val vy = ny - origin.y
                val vLen = hypot(vx, vy)
                if (vLen < 0.08f || vLen > 0.65f) continue

                // Cosinus sudut terhadap arah pandang mata
                val dot = (vx * dirX + vy * dirY) / vLen
                if (dot < 0.70f) continue // hanya objek yang searah mata (~45 derajat)

                val c = lum(small.getPixel(x, y))
                val grad = (
                    abs(c - lum(small.getPixel(x - 1, y))) +
                    abs(c - lum(small.getPixel(x + 1, y))) +
                    abs(c - lum(small.getPixel(x, y - 1))) +
                    abs(c - lum(small.getPixel(x, y + 1)))
                ) / 4f

                // Prioritaskan objek kontras tinggi yang tepat segaris dengan ray
                val weighted = grad * (dot * dot)
                if (weighted > bestScore) {
                    bestScore = weighted
                    bestPt = PointF(nx, ny)
                }
            }
        }
        small.recycle()

        if (bestPt != null && bestScore > 10f) {
            list.add(CandidateTarget(bestPt, "OBJECT", 0.85f))
        }
        return list
    }

    private fun updateFixationLock(
        lock: FixationLock,
        origin: PointF,
        proj: PointF,
        candidates: List<CandidateTarget>,
        isVorLocking: Boolean
    ): Pair<PointF, String?> {
        // 1. Cek apakah kandidat baru berada di dekat anchor yang sudah terkunci
        val currentAnchor = lock.anchor
        if (currentAnchor != null && lock.strength > 0.15f) {
            val anchorDistToProj = hypot(currentAnchor.x - proj.x, currentAnchor.y - proj.y)
            val nearAnchor = candidates.minByOrNull { hypot(it.point.x - currentAnchor.x, it.point.y - currentAnchor.y) }
            val nearDist = nearAnchor?.let { hypot(it.point.x - currentAnchor.x, it.point.y - currentAnchor.y) } ?: Float.MAX_VALUE

            // Jika VOR aktif (kepala gerak tapi mata mengunci) atau proyeksi masih di sekitar objek
            if (isVorLocking || anchorDistToProj < 0.28f) {
                if (nearAnchor != null && nearDist < 0.12f) {
                    lock.anchor = PointF(
                        currentAnchor.x * 0.72f + nearAnchor.point.x * 0.28f,
                        currentAnchor.y * 0.72f + nearAnchor.point.y * 0.28f
                    )
                    lock.kind = nearAnchor.kind
                }
                lock.strength = (lock.strength + (if (isVorLocking) 0.14f else 0.08f)).coerceAtMost(1.0f)
                lock.missCount = 0
                return lock.anchor!! to lock.kind
            } else {
                lock.missCount++
                lock.strength = (lock.strength - 0.18f).coerceAtLeast(0f)
                if (lock.missCount <= 3) {
                    // Tahan sebentar agar tidak gampang loncat saat melirik singkat
                    return currentAnchor to lock.kind
                } else {
                    lock.reset()
                }
            }
        }

        // 2. Cari kandidat target baru untuk mulai mengunci
        val best = snapSimple(origin, proj, candidates)
        if (best.second != null) {
            lock.anchor = best.first
            lock.kind = best.second!!
            lock.strength = 0.40f
            lock.missCount = 0
        }
        return best
    }

    private fun snapSimple(
        origin: PointF,
        proj: PointF,
        candidates: List<CandidateTarget>
    ): Pair<PointF, String?> {
        var best: CandidateTarget? = null
        var bestScore = Float.MAX_VALUE
        for (c in candidates) {
            val dProj = hypot(c.point.x - proj.x, c.point.y - proj.y)
            val dOrig = hypot(c.point.x - origin.x, c.point.y - origin.y)
            if (dOrig < 0.06f) continue
            val score = dProj / c.weight
            if (dProj < 0.25f && score < bestScore) {
                bestScore = score
                best = c
            }
        }
        return if (best != null) {
            val blend = if (best.kind == "FACE") 0.7f else 0.65f
            PointF(
                (proj.x * (1f - blend) + best.point.x * blend).coerceIn(0.02f, 0.98f),
                (proj.y * (1f - blend) + best.point.y * blend).coerceIn(0.02f, 0.98f)
            ) to best.kind
        } else {
            proj to null
        }
    }

    private fun lum(pixel: Int): Float {
        return 0.299f * Color.red(pixel) + 0.587f * Color.green(pixel) + 0.114f * Color.blue(pixel)
    }

    private fun startPlayback() {
        if (frames.isEmpty()) return
        if (currentIdx >= frames.lastIndex) currentIdx = 0
        isPlaying = true
        btnPlayPause.text = "Pause"
        handler.removeCallbacks(playbackRunnable)
        handler.post(playbackRunnable)
    }

    private fun pausePlayback() {
        isPlaying = false
        btnPlayPause.text = "Play"
        handler.removeCallbacks(playbackRunnable)
    }

    private fun decodeCached(path: String): Bitmap? {
        bitmapCache.get(path)?.let { return it }
        return BitmapFactory.decodeFile(path)?.also { bitmapCache.put(path, it) }
    }

    private fun renderFrame(index: Int) {
        if (index !in frames.indices) return
        val f = frames[index]
        decodeCached(f.framePath)?.let { ivVideoFrame.setImageBitmap(it) }
        if (f.cropPath != null) {
            decodeCached(f.cropPath)?.let { ivEyeCrop.setImageBitmap(it) }
        }
        gazeOverlay.updateRays(f.rays, f.width, f.height)
        eyeGraph.setCurrentIndex(index)
        seekBar.progress = index
        tvEyeDetailTitle.text = "Eye detail [${f.primaryEyeLabel}]"
        tvModeBadge.text = "PRIMARY: ${f.primaryEyeLabel} | ASSIST: ${f.assistEyeLabel}"
        val dur = frames.last().timeMs / 1000.0
        tvTime.text = "${"%.1f".format(f.timeMs / 1000.0)}s / ${"%.1f".format(dur)}s"
    }

    private fun scaleDownIfNeeded(src: Bitmap, maxDim: Int): Bitmap {
        val largest = maxOf(src.width, src.height)
        if (largest <= maxDim) return src
        val ratio = maxDim.toFloat() / largest.toFloat()
        return Bitmap.createScaledBitmap(
            src,
            (src.width * ratio).toInt().coerceAtLeast(1),
            (src.height * ratio).toInt().coerceAtLeast(1),
            true
        )
    }

    private fun saveJpeg(bmp: Bitmap, file: File, quality: Int) {
        FileOutputStream(file).use { out ->
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
        }
    }

    private fun cropEye(src: Bitmap, normX: Float, normY: Float): Bitmap? {
        val boxW = (src.width * 0.14f).toInt().coerceAtLeast(32)
        val boxH = (src.height * 0.08f).toInt().coerceAtLeast(24)
        val cx = (normX * src.width).toInt()
        val cy = (normY * src.height).toInt()
        val left = (cx - boxW / 2).coerceIn(0, src.width - 1)
        val top = (cy - boxH / 2).coerceIn(0, src.height - 1)
        val w = boxW.coerceAtMost(src.width - left)
        val h = boxH.coerceAtMost(src.height - top)
        return if (w > 0 && h > 0) Bitmap.createBitmap(src, left, top, w, h) else null
    }

    override fun onDestroy() {
        super.onDestroy()
        pausePlayback()
        processJob?.cancel()
        bitmapCache.evictAll()
        faceLandmarker?.close()
    }
}
