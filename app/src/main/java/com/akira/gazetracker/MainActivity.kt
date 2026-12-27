package com.akira.gazetracker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PointF
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.util.LruCache
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.akira.gazetracker.core.AnalysisResult
import com.akira.gazetracker.core.Box
import com.akira.gazetracker.core.Calibration
import com.akira.gazetracker.core.EyeSide
import com.akira.gazetracker.core.FrameGaze
import com.akira.gazetracker.core.GazeAnalyzer
import com.akira.gazetracker.core.GazeState
import com.akira.gazetracker.core.GazeTarget
import com.akira.gazetracker.core.PinholeCamera
import com.akira.gazetracker.core.SceneResult
import com.akira.gazetracker.core.TargetResolver
import com.akira.gazetracker.core.TrackedBox
import com.akira.gazetracker.core.Vec2
import com.akira.gazetracker.core.pitchOf
import com.akira.gazetracker.core.projectRay
import com.akira.gazetracker.core.toDeg
import com.akira.gazetracker.core.yawOf
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private class Result(val camera: PinholeCamera, val analysis: AnalysisResult, val scene: SceneResult)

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
    private lateinit var cbMirror: CheckBox
    private lateinit var cbFront: CheckBox
    private lateinit var layoutProcessing: LinearLayout
    private lateinit var progressBar: ProgressBar
    private lateinit var tvProgressDetail: TextView
    private lateinit var resultControls: List<View>

    private val prefs by lazy { getSharedPreferences("gaze", Context.MODE_PRIVATE) }
    private var session: VideoAnalyzer.Session? = null
    private var result: Result? = null
    private var processJob: Job? = null
    private var analysisJob: Job? = null
    private val bitmapCache = object : LruCache<String, Bitmap>(24) {}
    private var currentIdx = 0
    private var isPlaying = false
    private var playStartWall = 0L
    private var playStartMedia = 0L
    private val handler = Handler(Looper.getMainLooper())

    private val playbackRunnable: Runnable = object : Runnable {
        override fun run() {
            val frames = result?.analysis?.frames ?: return
            if (!isPlaying) return
            // Ikuti waktu asli video; frame dilewati bila render tertinggal.
            val media = playStartMedia + (SystemClock.uptimeMillis() - playStartWall)
            while (currentIdx < frames.lastIndex && frames[currentIdx + 1].timeMs <= media) currentIdx++
            renderFrame(currentIdx)
            if (currentIdx < frames.lastIndex) {
                handler.postDelayed(this, (frames[currentIdx + 1].timeMs - media).coerceIn(1L, 250L))
            } else {
                isPlaying = false
                btnPlayPause.text = "Play"
            }
        }
    }

    private val pickVideo = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) processVideo(uri)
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
        cbMirror = findViewById(R.id.cbMirror)
        cbFront = findViewById(R.id.cbFront)
        layoutProcessing = findViewById(R.id.layoutProcessing)
        progressBar = findViewById(R.id.progressBar)
        tvProgressDetail = findViewById(R.id.tvProgressDetail)

        val btnReplay: Button = findViewById(R.id.btnReplay)
        val btnPrev: Button = findViewById(R.id.btnPrev)
        val btnNext: Button = findViewById(R.id.btnNext)
        val btnCalibGaze: Button = findViewById(R.id.btnCalibGaze)
        val btnCalibDist: Button = findViewById(R.id.btnCalibDist)
        val btnReset: Button = findViewById(R.id.btnResetCalib)
        resultControls = listOf(btnPlayPause, btnReplay, btnPrev, btnNext, seekBar, btnCalibGaze, btnCalibDist)

        findViewById<Button>(R.id.btnPickVideo).setOnClickListener {
            pausePlayback()
            pickVideo.launch("video/*")
        }
        btnPlayPause.setOnClickListener { if (isPlaying) pausePlayback() else startPlayback() }
        btnReplay.setOnClickListener {
            currentIdx = 0
            startPlayback()
        }
        btnPrev.setOnClickListener { step(-1) }
        btnNext.setOnClickListener { step(1) }
        btnCalibGaze.setOnClickListener { calibrateGaze() }
        btnCalibDist.setOnClickListener { calibrateDistance() }
        btnReset.setOnClickListener {
            prefs.edit().remove("offYaw").remove("offPitch").remove("distScale").apply()
            toast("Kalibrasi dihapus")
            reanalyze()
        }

        cbMirror.isChecked = prefs.getBoolean("mirror", false)
        cbFront.isChecked = prefs.getBoolean("front", false)
        cbMirror.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("mirror", checked).apply()
            renderFrame(currentIdx)
        }
        cbFront.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("front", checked).apply()
            reanalyze()
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    currentIdx = progress
                    renderFrame(currentIdx)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {
                pausePlayback()
            }
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        setControlsEnabled(false)
    }

    private fun setControlsEnabled(enabled: Boolean) {
        resultControls.forEach { it.isEnabled = enabled }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun processVideo(uri: Uri) {
        processJob?.cancel()
        analysisJob?.cancel()
        pausePlayback()
        session = null
        result = null
        currentIdx = 0
        bitmapCache.evictAll()
        eyeGraph.clear()
        gazeOverlay.show(null, 1, 1)
        setControlsEnabled(false)
        layoutProcessing.visibility = View.VISIBLE
        progressBar.progress = 0
        tvProgressDetail.text = "Menyiapkan video..."
        tvStatus.text = "Memproses..."

        processJob = lifecycleScope.launch {
            try {
                val done = withContext(Dispatchers.Default) {
                    VideoAnalyzer(applicationContext).process(uri, { isActive }) { progress, count ->
                        if (count % 5 == 0) runOnUiThread {
                            progressBar.progress = (progress * 100).toInt()
                            tvProgressDetail.text = "Memproses frame $count (${(progress * 100).toInt()}%)"
                        }
                    }
                }
                session = done
                layoutProcessing.visibility = View.GONE
                reanalyze(autoPlay = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isActive) return@launch
                layoutProcessing.visibility = View.GONE
                tvStatus.text = "Error: ${e.javaClass.simpleName}: ${e.message}"
            }
        }
    }

    private fun loadCalibration() = Calibration(
        offsetYaw = if (prefs.contains("offYaw")) prefs.getFloat("offYaw", 0f).toDouble() else null,
        offsetPitch = if (prefs.contains("offPitch")) prefs.getFloat("offPitch", 0f).toDouble() else null,
        distanceScale = prefs.getFloat("distScale", 1f).toDouble()
    )

    /** Tahap 2 (ringan): analisis ulang dari data yang sudah diekstrak. */
    private fun reanalyze(autoPlay: Boolean = false) {
        val s = session ?: return
        if (s.observations.isEmpty()) {
            tvStatus.text = "Tidak ada frame yang terbaca"
            return
        }
        val calibration = loadCalibration()
        val fov = if (cbFront.isChecked) 72.0 else 65.0
        analysisJob?.cancel()
        analysisJob = lifecycleScope.launch {
            try {
                val r = withContext(Dispatchers.Default) {
                    val camera = PinholeCamera.fromLongSideFov(s.width, s.height, fov)
                    val analysis = GazeAnalyzer.analyze(s.observations, camera, calibration)
                    Result(camera, analysis, TargetResolver.resolve(s.observations, analysis, camera, calibration.distanceScale))
                }
                result = r
                showTimeline(r.analysis)
                setControlsEnabled(true)
                seekBar.max = r.analysis.frames.lastIndex
                currentIdx = currentIdx.coerceIn(0, r.analysis.frames.lastIndex)
                val objects = if (s.objectDetection) "deteksi objek aktif" else "model objek tidak ada"
                val mode = if (calibration.offsetYaw != null) "kalibrasi manual" else "kalibrasi otomatis"
                tvStatus.text = "Siap: ${r.analysis.frames.size} frame, $objects, $mode"
                if (autoPlay) {
                    currentIdx = 0
                    startPlayback()
                } else {
                    renderFrame(currentIdx)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                tvStatus.text = "Error analisis: ${e.javaClass.simpleName}: ${e.message}"
            }
        }
    }

    private fun showTimeline(analysis: AnalysisResult) {
        val frames = analysis.frames
        val h = FloatArray(frames.size) { i -> frames[i].gaze?.let { (yawOf(it).toDeg() / 45.0).toFloat() } ?: Float.NaN }
        val v = FloatArray(frames.size) { i -> frames[i].gaze?.let { (pitchOf(it).toDeg() / 45.0).toFloat() } ?: Float.NaN }
        eyeGraph.setTimeline(h, v, BooleanArray(frames.size) { frames[it].state == GazeState.FIXATION })
    }

    private fun other(side: EyeSide) = if (side == EyeSide.LEFT) EyeSide.RIGHT else EyeSide.LEFT

    /** "L" = mata kiri subjek. Video selfie yang tersimpan sebagai cermin perlu dibalik. */
    private fun eyeName(side: EyeSide): String {
        val anatomical = if (cbMirror.isChecked) other(side) else side
        return if (anatomical == EyeSide.LEFT) "L" else "R"
    }

    private fun decode(path: String): Bitmap? =
        bitmapCache.get(path) ?: BitmapFactory.decodeFile(path)?.also { bitmapCache.put(path, it) }

    private fun renderFrame(index: Int) {
        val s = session ?: return
        val r = result ?: return
        val f = r.analysis.frames.getOrNull(index) ?: return
        val bitmap = decode(s.framePaths[index]) ?: return
        ivVideoFrame.setImageBitmap(bitmap)
        gazeOverlay.show(
            buildOverlay(f, r.scene.targets[index], r.scene.boxes[index], r.camera),
            bitmap.width, bitmap.height
        )
        showEyeCrop(f, bitmap, s.width)
        eyeGraph.setCurrentIndex(index)
        seekBar.progress = index

        val primary = eyeName(f.primary)
        val assist = eyeName(other(f.primary))
        tvEyeDetailTitle.text = "Eye detail [$primary]"
        val distance = if (f.face != null) "MATA-KAMERA ~${f.distanceCm.roundToInt()} cm" else "-"
        tvModeBadge.text = "PRIMARY: $primary | ASSIST: $assist | $distance"
        tvTime.text = String.format(
            Locale.US, "%.2fs / %.2fs", f.timeMs / 1000.0, r.analysis.frames.last().timeMs / 1000.0
        )
    }

    private fun buildOverlay(
        f: FrameGaze, target: GazeTarget?, boxes: List<TrackedBox>, camera: PinholeCamera
    ): GazeOverlayView.Frame {
        fun norm(p: Vec2) = PointF((p.x / camera.width).toFloat(), (p.y / camera.height).toFloat())
        fun rect(b: Box) = RectF(
            (b.left / camera.width).toFloat(), (b.top / camera.height).toFloat(),
            (b.right / camera.width).toFloat(), (b.bottom / camera.height).toFloat()
        )
        val targetBox = boxes.firstOrNull { target != null && it.id == target.trackId }
        val others = boxes.filter { it !== targetBox }.map { GazeOverlayView.LabeledBox(rect(it.box), it.label) }
        val marked = if (targetBox != null && target != null) GazeOverlayView.LabeledBox(
            rect(targetBox.box), "${target.label} ~${target.distanceCm.roundToInt()} cm"
        ) else null

        val face = f.face
        val eye = f.eye
        val origin = f.origin
        if (face == null || eye == null || origin == null) {
            return GazeOverlayView.Frame(
                null, null, null, emptyList(), marked, others,
                "Wajah tidak terdeteksi", GazeState.NONE, false, false
            )
        }
        val assistSide = other(f.primary)
        val assistOpen = if (assistSide == EyeSide.LEFT) f.openLeft else f.openRight
        val assist = if (face.visibility(assistSide) > 0.3 && assistOpen > 0.45) {
            norm(face.eye(assistSide).iris)
        } else null

        val gaze = f.gaze
        var ticks = emptyList<GazeOverlayView.Tick>()
        var toCamera = false
        if (gaze != null && f.state != GazeState.BLINK) {
            toCamera = target?.isCamera
                ?: (gaze.angleDegTo((-origin).normalized()) <= TargetResolver.CAMERA_CONE_DEG)
            if (!toCamera) {
                // Sinar berakhir di objek yang dikenali; tanpa objek, panjang tetap 60 cm.
                val end = origin + gaze * (target?.distanceCm ?: 60.0)
                val line = end - eye
                ticks = projectRay(camera, eye, line.normalized(), line.length())
                    .map { GazeOverlayView.Tick(norm(it.pos), it.cm.roundToInt()) }
            }
        }

        val state = when (f.state) {
            GazeState.FIXATION -> "FIKSASI"
            GazeState.SACCADE -> "SCAN"
            GazeState.BLINK -> "KEDIP"
            GazeState.NONE -> "-"
        }
        val what = when {
            f.state == GazeState.BLINK -> ""
            toCamera -> "menatap kamera ~${origin.length().roundToInt()} cm"
            target != null -> "${target.label} ~${target.distanceCm.roundToInt()} cm"
            f.state == GazeState.FIXATION -> "tak ada objek dikenali"
            else -> ""
        }
        val tag = "[${eyeName(f.primary)}] $state ${(f.confidence * 100).roundToInt()}% $what"
        return GazeOverlayView.Frame(
            norm(face.eye(f.primary).iris), assist, ticks.lastOrNull()?.pos, ticks,
            marked, others, tag, f.state, toCamera, target != null
        )
    }

    private fun showEyeCrop(f: FrameGaze, bitmap: Bitmap, analysisWidth: Int) {
        val face = f.face ?: return
        val eye = face.eye(f.primary)
        val k = bitmap.width.toDouble() / analysisWidth
        val w = (eye.widthPx * k * 1.8).toInt().coerceIn(16, bitmap.width)
        val h = (w * 0.6).toInt().coerceIn(10, bitmap.height)
        val x = (eye.iris.x * k - w / 2).toInt().coerceIn(0, bitmap.width - w)
        val y = (eye.iris.y * k - h / 2).toInt().coerceIn(0, bitmap.height - h)
        ivEyeCrop.setImageBitmap(Bitmap.createBitmap(bitmap, x, y, w, h))
    }

    private fun calibrateGaze() {
        val r = result ?: return
        val f = r.analysis.frames.getOrNull(currentIdx) ?: return
        pausePlayback()
        val offset = GazeAnalyzer.cameraCalibration(r.analysis, f.timeMs)
        if (offset == null) {
            toast("Frame ini kedip atau tanpa wajah. Pilih frame saat mata terbuka menatap kamera.")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Kalibrasi tatapan")
            .setMessage("Simpan hanya bila pada detik ini orang di video benar-benar menatap lensa kamera.")
            .setPositiveButton("Simpan") { _, _ ->
                prefs.edit()
                    .putFloat("offYaw", offset.first.toFloat())
                    .putFloat("offPitch", offset.second.toFloat())
                    .apply()
                reanalyze()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun calibrateDistance() {
        val f = result?.analysis?.frames?.getOrNull(currentIdx)
        if (f == null || f.face == null || f.distanceCm <= 0) {
            toast("Pilih frame yang wajahnya terdeteksi.")
            return
        }
        pausePlayback()
        val input = EditText(this)
        input.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        input.hint = "cm"
        AlertDialog.Builder(this)
            .setTitle("Jarak asli kamera ke mata di frame ini (cm)")
            .setView(input)
            .setPositiveButton("Simpan") { _, _ ->
                val real = input.text.toString().replace(',', '.').toDoubleOrNull()
                if (real != null && real >= 10 && real <= 500) {
                    val scale = (prefs.getFloat("distScale", 1f) * real / f.distanceCm).coerceIn(0.5, 2.0)
                    prefs.edit().putFloat("distScale", scale.toFloat()).apply()
                    reanalyze()
                } else {
                    toast("Isi angka antara 10 dan 500 cm.")
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun step(delta: Int) {
        val count = result?.analysis?.frames?.size ?: return
        pausePlayback()
        currentIdx = (currentIdx + delta).coerceIn(0, count - 1)
        renderFrame(currentIdx)
    }

    private fun startPlayback() {
        val frames = result?.analysis?.frames ?: return
        if (frames.isEmpty()) return
        if (currentIdx >= frames.lastIndex) currentIdx = 0
        isPlaying = true
        btnPlayPause.text = "Pause"
        playStartWall = SystemClock.uptimeMillis()
        playStartMedia = frames[currentIdx].timeMs
        handler.removeCallbacks(playbackRunnable)
        handler.post(playbackRunnable)
    }

    private fun pausePlayback() {
        isPlaying = false
        btnPlayPause.text = "Play"
        handler.removeCallbacks(playbackRunnable)
    }

    override fun onDestroy() {
        super.onDestroy()
        pausePlayback()
        processJob?.cancel()
        analysisJob?.cancel()
        bitmapCache.evictAll()
    }
}
