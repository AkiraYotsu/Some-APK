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
        val estDistCm: Float,
        val rays: List<GazeOverlayView.GazeRay>,
        val hSmooth: Float,
        val vSmooth: Float
    )

    // State fixation lock dengan gating ketat agar tidak halu saat mata melirik kanan/kiri
    private class FixationLock {
        var anchor: PointF? = null
        var kind: String = "OBJECT"
        var strength: Float = 0f
        var stableHits: Int = 0
        var missCount: Int = 0

        fun reset() {
            anchor = null
            strength = 0f
            stableHits = 0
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
                var smoothDistCm = 0f
                var prevYaw = 0f
                var prevPitch = 0f
                var prevRawH = 0f
                var prevRawV = 0f
                var dominantIsLeft = false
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
                        var framePrimaryEye = if (dominantIsLeft) "L" else "R"
                        var frameAssistEye = if (dominantIsLeft) "R" else "L"
                        var frameDistCm = smoothDistCm

                        if (result != null && result.faceLandmarks().isNotEmpty()) {
                            val faceTargets = buildFaceTargets(result)
                            val faces = result.faceLandmarks()

                            for ((idx, lm) in faces.withIndex()) {
                                if (lm.size <= 477) continue

                                val nose = lm[1]
                                val cheekL = lm[234] // sisi kanan subjek / kiri gambar jika tidak mirror
                                val cheekR = lm[454]
                                val fore = lm[10]
                                val chin = lm[152]

                                val faceW = (cheekR.x() - cheekL.x()).coerceAtLeast(0.001f)
                                val faceH = (chin.y() - fore.y()).coerceAtLeast(0.001f)
                                val yawApprox = (((nose.x() - cheekL.x()) / faceW) - 0.5f) * 2.2f
                                val pitchApprox = (((nose.y() - fore.y()) / faceH) - 0.52f) * 2.2f

                                // Hitung jarak wajah ke kamera dalam cm memakai IPD/lebar wajah rata-rata (~14.5 cm)
                                val estimatedFaceDistCm = (14.5f * 0.85f / faceW).coerceIn(22f, 180f)

                                // Landmark kedua mata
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

                                // PERBAIKAN PERTUKARAN PRIMARY/ASSIST:
                                // Saat POV di sebelah kiri wajah (hidung bergeser menjauhi cheekR, yaw < -0.10),
                                // mata di sisi kiri wajah subjek / yang lebih dekat ke kamera punya kedalaman z lebih kecil & lebar piksel lebih besar.
                                val rMidX = (rOuter.x() + rInner.x()) / 2f
                                val lMidX = (lOuter.x() + lInner.x()) / 2f
                                val rMidZ = (rOuter.z() + rInner.z()) / 2f
                                val lMidZ = (lOuter.z() + lInner.z()) / 2f

                                // Semakin negatif Z = semakin dekat ke kamera!
                                val zAdvantageLeft = (rMidZ - lMidZ) * 8.0f
                                val widthAdvantageLeft = (lW - rW) * 14.0f
                                val noseDistAdvantageLeft = (abs(lMidX - cheekL.x()) - abs(rMidX - cheekR.x())) * 1.5f
                                val openAdvantageLeft = (lOpen - rOpen) * 1.2f

                                val leftDominanceScore = zAdvantageLeft + widthAdvantageLeft + noseDistAdvantageLeft + openAdvantageLeft

                                val useLeftPrimary = if (idx == 0) {
                                    if (eyeSwitchCooldown > 0) eyeSwitchCooldown--
                                    val wantLeft = leftDominanceScore > 0f
                                    // Hysteresis tipis agar cepat ganti saat POV pindah ke kiri tapi tidak blink
                                    if (wantLeft != dominantIsLeft && abs(leftDominanceScore) > 0.12f && eyeSwitchCooldown == 0) {
                                        dominantIsLeft = wantLeft
                                        eyeSwitchCooldown = 2
                                    }
                                    dominantIsLeft
                                } else {
                                    leftDominanceScore > 0f
                                }

                                val pLabel = if (useLeftPrimary) "L" else "R"
                                val aLabel = if (useLeftPrimary) "R" else "L"

                                val pOrigin = if (useLeftPrimary) PointF(lIris.x(), lIris.y()) else PointF(rIris.x(), rIris.y())
                                val aOrigin = if (useLeftPrimary) PointF(rIris.x(), rIris.y()) else PointF(lIris.x(), lIris.y())
                                val pOpen = if (useLeftPrimary) lOpen else rOpen
                                val aOpen = if (useLeftPrimary) rOpen else lOpen

                                val rawH = (if (useLeftPrimary) lHRatio else rHRatio).coerceIn(-1.2f, 1.2f)
                                val rawV = (if (useLeftPrimary) lVRatio else rVRatio).coerceIn(-1.2f, 1.2f)

                                val dYaw = yawApprox - prevYaw
                                val dPitch = pitchApprox - prevPitch
                                val dRawH = rawH - prevRawH
                                val dRawV = rawV - prevRawV

                                // Deteksi saccade (melirik cepat kanan/kiri) untuk memutus lock palsu!
                                val isSaccade = abs(dRawH) > 0.16f || abs(dRawV) > 0.16f

                                val vorHorizontal = (abs(dYaw) > 0.025f && dYaw * dRawH < -0.0008f)
                                val vorVertical = (abs(dPitch) > 0.025f && dPitch * dRawV < -0.0008f)
                                val isVorLocking = !isSaccade && (vorHorizontal || vorVertical)

                                val lidFactor = ((pOpen - 0.07f) / 0.14f).coerceIn(0.18f, 1.0f)
                                val sideFactor = (1f - (abs(yawApprox) * 0.45f)).coerceIn(0.4f, 1.0f)

                                val headWeightH = if (isVorLocking) 0.30f else (1f - 0.40f * sideFactor)
                                val hEst = (rawH * 0.78f + yawApprox * headWeightH).coerceIn(-1f, 1f)
                                val vEst = (rawV * lidFactor + pitchApprox * (1f - lidFactor * 0.5f) - (if (pOpen < 0.11f) 0.22f else 0f))
                                    .coerceIn(-1f, 1f)

                                val confidence = (lidFactor * 0.6f + sideFactor * 0.4f).coerceIn(0.2f, 1.0f)
                                val reach = (0.16f + 0.28f * confidence).coerceIn(0.14f, 0.44f)
                                val projPoint = PointF(
                                    (pOrigin.x + hEst * reach * 1.38f).coerceIn(0.02f, 0.98f),
                                    (pOrigin.y + vEst * reach * 1.0f).coerceIn(0.02f, 0.98f)
                                )

                                // Hanya cari objek di sepanjang koridor ray yang benar-benar searah mata
                                val objectTargets = detectDirectionalObjectTargets(raw, pOrigin, projPoint, result)
                                val otherCandidates = (faceTargets + objectTargets).filterNot {
                                    hypot(it.point.x - nose.x(), it.point.y - nose.y()) < 0.08f
                                }

                                val snapped = if (idx == 0) {
                                    updateFixationLockStrict(fixationLock, pOrigin, projPoint, otherCandidates, isVorLocking, isSaccade)
                                } else {
                                    snapSimple(pOrigin, projPoint, otherCandidates)
                                }

                                val finalTarget = snapped.first
                                val snappedKind = snapped.second
                                val isSnapped = snappedKind != null
                                val lockStrength = if (idx == 0) fixationLock.strength else 0f

                                // Estimasi jarak interval dari mata ke objek target dalam satuan CM
                                // Menggunakan skala wajah-ke-kamera (cm per unit koordinat frame) + faktor perspektif vertikal (meja/depan)
                                val rayLenNorm = hypot(finalTarget.x - pOrigin.x, finalTarget.y - pOrigin.y)
                                val cmPerUnit = 14.5f / faceW
                                val planarCm = rayLenNorm * cmPerUnit
                                val depthFactor = (1.0f + (1.0f - abs(hEst)) * 0.35f + (if (vEst > 0.2f) 0.15f else 0.05f))
                                val rawDistCm = (planarCm * depthFactor + estimatedFaceDistCm * 0.18f).coerceIn(10f, 250f)

                                val assistTarget = if (aOpen > 0.06f) {
                                    PointF(
                                        (finalTarget.x * 0.88f + (aOrigin.x + hEst * reach) * 0.12f).coerceIn(0.02f, 0.98f),
                                        (finalTarget.y * 0.88f + (aOrigin.y + vEst * reach * 0.85f) * 0.12f).coerceIn(0.02f, 0.98f)
                                    )
                                } else null

                                if (idx == 0) {
                                    framePrimaryEye = pLabel
                                    frameAssistEye = aLabel
                                    val emaAlpha = if (isSaccade) 0.55f else if (lockStrength > 0.5f) 0.20f else 0.32f
                                    smoothH = smoothH * (1f - emaAlpha) + hEst * emaAlpha
                                    smoothV = smoothV * (1f - emaAlpha) + vEst * emaAlpha
                                    smoothDistCm = if (smoothDistCm == 0f) rawDistCm else smoothDistCm * 0.72f + rawDistCm * 0.28f
                                    frameDistCm = smoothDistCm
                                    prevYaw = yawApprox
                                    prevPitch = pitchApprox
                                    prevRawH = rawH
                                    prevRawV = rawV
                                    cropBmp = cropEye(raw, pOrigin.x, pOrigin.y)
                                }

                                val label = when {
                                    isSaccade -> "SCAN"
                                    lockStrength > 0.55f -> "LOCKED"
                                    snappedKind == "FACE" -> "FACE"
                                    snappedKind == "OBJECT" -> "OBJECT"
                                    abs(yawApprox) > 0.55f -> "SIDE"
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
                                        estimatedDistCm = frameDistCm,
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
                                estDistCm = frameDistCm,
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
                if (vLen < 0.08f || vLen > 0.60f) continue

                val dot = (vx * dirX + vy * dirY) / vLen
                if (dot < 0.80f) continue // Lebih ketat (~36 derajat) agar tidak halu ke objek samping

                val c = lum(small.getPixel(x, y))
                val grad = (
                    abs(c - lum(small.getPixel(x - 1, y))) +
                    abs(c - lum(small.getPixel(x + 1, y))) +
                    abs(c - lum(small.getPixel(x, y - 1))) +
                    abs(c - lum(small.getPixel(x, y + 1)))
                ) / 4f

                val weighted = grad * (dot * dot)
                if (weighted > bestScore) {
                    bestScore = weighted
                    bestPt = PointF(nx, ny)
                }
            }
        }
        small.recycle()

        if (bestPt != null && bestScore > 14f) {
            list.add(CandidateTarget(bestPt, "OBJECT", 0.82f))
        }
        return list
    }

    // Perbaikan anti-halu:
    // - Butuh 3 frame stabil berturut-turut sebelum masuk status LOCKED
    // - Langsung lepas lock jika terdeteksi saccade (melirik cepat kanan/kiri)
    // - Radius pelepasan diperketat dari 0.28 -> 0.18 agar tidak salah ngunci objek lain
    private fun updateFixationLockStrict(
        lock: FixationLock,
        origin: PointF,
        proj: PointF,
        candidates: List<CandidateTarget>,
        isVorLocking: Boolean,
        isSaccade: Boolean
    ): Pair<PointF, String?> {
        if (isSaccade) {
            lock.reset()
            return proj to null
        }

        val currentAnchor = lock.anchor
        if (currentAnchor != null) {
            val anchorDistToProj = hypot(currentAnchor.x - proj.x, currentAnchor.y - proj.y)
            val nearAnchor = candidates.minByOrNull { hypot(it.point.x - currentAnchor.x, it.point.y - currentAnchor.y) }
            val nearDist = nearAnchor?.let { hypot(it.point.x - currentAnchor.x, it.point.y - currentAnchor.y) } ?: Float.MAX_VALUE

            if (anchorDistToProj < 0.18f || (isVorLocking && anchorDistToProj < 0.24f)) {
                lock.stableHits++
                lock.missCount = 0
                if (nearAnchor != null && nearDist < 0.10f) {
                    lock.anchor = PointF(
                        currentAnchor.x * 0.72f + nearAnchor.point.x * 0.28f,
                        currentAnchor.y * 0.72f + nearAnchor.point.y * 0.28f
                    )
                    lock.kind = nearAnchor.kind
                }
                if (lock.stableHits >= 3) {
                    lock.strength = (lock.strength + 0.16f).coerceAtMost(1.0f)
                } else {
                    lock.strength = 0.20f
                }
                return lock.anchor!! to (if (lock.stableHits >= 3) lock.kind else null)
            } else {
                lock.missCount++
                lock.strength = (lock.strength - 0.35f).coerceAtLeast(0f)
                if (lock.missCount >= 2 || lock.strength <= 0.1f) {
                    lock.reset()
                } else {
                    return currentAnchor to lock.kind
                }
            }
        }

        val best = snapSimple(origin, proj, candidates)
        if (best.second != null) {
            lock.anchor = best.first
            lock.kind = best.second!!
            lock.stableHits = 1
            lock.strength = 0.15f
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
            if (dProj < 0.20f && score < bestScore) {
                bestScore = score
                best = c
            }
        }
        return if (best != null) {
            val blend = if (best.kind == "FACE") 0.65f else 0.55f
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
        tvModeBadge.text = "PRIMARY: ${f.primaryEyeLabel} | ASSIST: ${f.assistEyeLabel} | EST: ~${f.estDistCm.toInt()} cm"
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
