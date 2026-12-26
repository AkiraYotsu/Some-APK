package com.akira.gazetracker

import android.graphics.Bitmap
import android.graphics.PointF
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.ImageView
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

class MainActivity : AppCompatActivity() {

    private lateinit var ivVideoFrame: ImageView
    private lateinit var ivEyeCrop: ImageView
    private lateinit var gazeOverlay: GazeOverlayView
    private lateinit var eyeGraph: EyeGraphView
    private lateinit var tvStatus: TextView

    private var faceLandmarker: FaceLandmarker? = null
    private var processJob: Job? = null

    private val pickVideo = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) analyzeVideo(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        ivVideoFrame = findViewById(R.id.ivVideoFrame)
        ivEyeCrop = findViewById(R.id.ivEyeCrop)
        gazeOverlay = findViewById(R.id.gazeOverlay)
        eyeGraph = findViewById(R.id.eyeGraph)
        tvStatus = findViewById(R.id.tvStatus)

        findViewById<Button>(R.id.btnPickVideo).setOnClickListener {
            pickVideo.launch("video/*")
        }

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

    private fun analyzeVideo(uri: Uri) {
        processJob?.cancel()
        eyeGraph.clear()
        tvStatus.text = "Memproses video..."

        processJob = lifecycleScope.launch(Dispatchers.Default) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(this@MainActivity, uri)
                val durationMs = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION
                )?.toLongOrNull() ?: 0L

                val stepMs = 100L
                var timeMs = 0L
                var smoothH = 0f
                var smoothV = 0f

                while (timeMs < durationMs) {
                    val raw = retriever.getFrameAtTime(
                        timeMs * 1000L,
                        MediaMetadataRetriever.OPTION_CLOSEST
                    )
                    if (raw != null) {
                        val mpImage = BitmapImageBuilder(raw).build()
                        val result = faceLandmarker?.detect(mpImage)
                        val gazes = mutableListOf<GazeOverlayView.GazeData>()
                        var cropBmp: Bitmap? = null

                        if (result != null && result.faceLandmarks().isNotEmpty()) {
                            for ((idx, lm) in result.faceLandmarks().withIndex()) {
                                if (lm.size <= 468) continue
                                val outer = lm[33]
                                val inner = lm[133]
                                val top = lm[159]
                                val bottom = lm[145]
                                val iris = lm[468]

                                val eyeW = (inner.x() - outer.x()).coerceAtLeast(0.001f)
                                val eyeH = (bottom.y() - top.y()).coerceAtLeast(0.001f)
                                val hRatio = ((iris.x() - outer.x()) / eyeW - 0.5f) * 2f
                                val vRatio = ((iris.y() - top.y()) / eyeH - 0.5f) * 2f

                                if (idx == 0) {
                                    smoothH = smoothH * 0.6f + hRatio * 0.4f
                                    smoothV = smoothV * 0.6f + vRatio * 0.4f
                                    cropBmp = cropEye(raw, iris.x(), iris.y())
                                }

                                val eyeCenter = PointF(iris.x(), iris.y())
                                val target = PointF(
                                    (iris.x() + hRatio * 0.25f).coerceIn(0f, 1f),
                                    (iris.y() + vRatio * 0.15f).coerceIn(0f, 1f)
                                )
                                gazes.add(GazeOverlayView.GazeData(eyeCenter, target, hRatio, vRatio))
                            }
                        }

                        withContext(Dispatchers.Main) {
                            ivVideoFrame.setImageBitmap(raw)
                            gazeOverlay.updateGazes(gazes, raw.width, raw.height)
                            if (cropBmp != null) ivEyeCrop.setImageBitmap(cropBmp)
                            eyeGraph.pushSample(smoothH, smoothV)
                            tvStatus.text = "${timeMs / 1000.0}s / ${durationMs / 1000.0}s"
                        }
                    }
                    timeMs += stepMs
                }

                withContext(Dispatchers.Main) {
                    tvStatus.text = "Selesai"
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    tvStatus.text = "Error: ${e.message}"
                }
            } finally {
                retriever.release()
            }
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
        processJob?.cancel()
        faceLandmarker?.close()
    }
}
