package com.akira.gazetracker

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PointF
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {

    private data class ProcessedFrame(
        val timeMs: Long,
        val framePath: String,
        val cropPath: String?,
        val width: Int,
        val height: Int,
        val gazes: List<GazeOverlayView.GazeData>,
        val hSmooth: Float,
        val vSmooth: Float
    )

    private lateinit var ivVideoFrame: ImageView
    private lateinit var ivEyeCrop: ImageView
    private lateinit var gazeOverlay: GazeOverlayView
    private lateinit var eyeGraph: EyeGraphView
    private lateinit var tvStatus: TextView
    private lateinit var tvTime: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var btnPlayPause: Button
    private lateinit var btnReplay: Button
    private lateinit var layoutProcessing: LinearLayout
    private lateinit var progressBar: ProgressBar
    private lateinit var tvProgressDetail: TextView

    private var faceLandmarker: FaceLandmarker? = null
    private var processJob: Job? = null

    private val frames = mutableListOf<ProcessedFrame>()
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
            .setNumFaces(2)
            .build()

        faceLandmarker = FaceLandmarker.createFromOptions(this, options)
    }

    private fun preprocessVideo(uri: Uri) {
        processJob?.cancel()
        pausePlayback()
        frames.clear()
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

                while (timeMs <= durationMs) {
                    val rawFull = retriever.getFrameAtTime(
                        timeMs * 1000L,
                        MediaMetadataRetriever.OPTION_CLOSEST
                    )
                    if (rawFull != null) {
                        val raw = scaleDownIfNeeded(rawFull, 720)
                        val mpImage = BitmapImageBuilder(raw).build()
                        val result = faceLandmarker?.detect(mpImage)
                        val gazes = mutableListOf<GazeOverlayView.GazeData>()
                        var cropBmp: Bitmap? = null

                        if (result != null && result.faceLandmarks().isNotEmpty()) {
                            for ((idx, lm) in result.faceLandmarks().withIndex()) {
                                if (lm.size <= 477) continue

                                val rOuter = lm[33]; val rInner = lm[133]
                                val rTop = lm[159]; val rBottom = lm[145]; val rIris = lm[468]

                                val lOuter = lm[362]; val lInner = lm[263]
                                val lTop = lm[386]; val lBottom = lm[374]; val lIris = lm[473]

                                val rW = (rInner.x() - rOuter.x()).coerceAtLeast(0.001f)
                                val rH = (rBottom.y() - rTop.y()).coerceAtLeast(0.001f)
                                val rHRatio = ((rIris.x() - rOuter.x()) / rW - 0.5f) * 2f
                                val rVRatio = ((rIris.y() - rTop.y()) / rH - 0.5f) * 2f

                                val lW = (lInner.x() - lOuter.x()).coerceAtLeast(0.001f)
                                val lH = (lBottom.y() - lTop.y()).coerceAtLeast(0.001f)
                                val lHRatio = ((lIris.x() - lOuter.x()) / lW - 0.5f) * 2f
                                val lVRatio = ((lIris.y() - lTop.y()) / lH - 0.5f) * 2f

                                val hRatio = ((rHRatio + lHRatio) / 2f).coerceIn(-1f, 1f)
                                val vRatio = ((rVRatio + lVRatio) / 2f).coerceIn(-1f, 1f)

                                if (idx == 0) {
                                    smoothH = smoothH * 0.72f + hRatio * 0.28f
                                    smoothV = smoothV * 0.72f + vRatio * 0.28f
                                    cropBmp = cropEye(raw, rIris.x(), rIris.y())
                                }

                                val eyeCenter = PointF((rIris.x() + lIris.x()) / 2f, (rIris.y() + lIris.y()) / 2f)
                                val target = PointF(
                                    (eyeCenter.x + (if (idx == 0) smoothH else hRatio) * 0.28f).coerceIn(0f, 1f),
                                    (eyeCenter.y + (if (idx == 0) smoothV else vRatio) * 0.18f).coerceIn(0f, 1f)
                                )
                                gazes.add(GazeOverlayView.GazeData(eyeCenter, target, hRatio, vRatio))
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
                                gazes = gazes,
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

    private fun renderFrame(index: Int) {
        if (index !in frames.indices) return
        val f = frames[index]
        BitmapFactory.decodeFile(f.framePath)?.let { ivVideoFrame.setImageBitmap(it) }
        if (f.cropPath != null) {
            BitmapFactory.decodeFile(f.cropPath)?.let { ivEyeCrop.setImageBitmap(it) }
        }
        gazeOverlay.updateGazes(f.gazes, f.width, f.height)
        eyeGraph.setCurrentIndex(index)
        seekBar.progress = index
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
        faceLandmarker?.close()
    }
}
