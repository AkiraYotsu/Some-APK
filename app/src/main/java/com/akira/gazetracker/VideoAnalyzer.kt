package com.akira.gazetracker

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.akira.gazetracker.core.Blendshapes
import com.akira.gazetracker.core.Box
import com.akira.gazetracker.core.FaceData
import com.akira.gazetracker.core.FrameObservation
import com.akira.gazetracker.core.SeenObject
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetectorResult
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min

/** Tahap 1 (berat, sekali per video): ambil landmark, blendshape, pose kepala, dan objek. */
class VideoAnalyzer(private val context: Context) {

    class Session(
        val observations: List<FrameObservation>,
        val framePaths: List<String>,
        val width: Int,
        val height: Int,
        val objectDetection: Boolean
    )

    fun process(uri: Uri, isActive: () -> Boolean, onProgress: (Float, Int) -> Unit): Session {
        context.cacheDir.listFiles { f -> f.name.startsWith("gaze_frames") }?.forEach { it.deleteRecursively() }
        val dir = File(context.cacheDir, "gaze_frames_${System.currentTimeMillis()}")
        dir.mkdirs()

        val landmarker = createLandmarker()
        val detector = createDetector()
        val observations = ArrayList<FrameObservation>()
        val paths = ArrayList<String>()
        var width = 0
        var height = 0
        var lastStamp = -1L
        try {
            VideoFrameReader(context, uri).read(
                isActive,
                onRestart = { observations.clear(); paths.clear() }
            ) { timeMs, bitmap, progress ->
                lastStamp = max(timeMs, lastStamp + 1) // mode VIDEO butuh waktu yang selalu naik
                width = bitmap.width
                height = bitmap.height
                val image = BitmapImageBuilder(bitmap).build()
                val faces = toFaces(landmarker.detectForVideo(image, lastStamp), width, height)
                val objects = if (observations.size % DETECT_EVERY == 0) {
                    detector?.let { toObjects(it.detect(image)) } ?: emptyList()
                } else null
                paths.add(save(bitmap, File(dir, "f_${observations.size}.jpg")))
                observations.add(FrameObservation(timeMs, faces, objects))
                onProgress(progress, observations.size)
            }
        } finally {
            landmarker.close()
            detector?.close()
        }
        return Session(observations, paths, width, height, detector != null)
    }

    private fun createLandmarker(): FaceLandmarker = FaceLandmarker.createFromOptions(
        context,
        FaceLandmarker.FaceLandmarkerOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath("face_landmarker.task").build())
            .setRunningMode(RunningMode.VIDEO)
            .setNumFaces(2) // >1 wajah juga mematikan smoothing bawaan yang meredam gerak mata cepat
            .setOutputFaceBlendshapes(true)
            .setOutputFacialTransformationMatrixes(true)
            .build()
    )

    private fun createDetector(): ObjectDetector? = try {
        ObjectDetector.createFromOptions(
            context,
            ObjectDetector.ObjectDetectorOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath("object_detector.tflite").build())
                .setRunningMode(RunningMode.IMAGE)
                .setScoreThreshold(0.35f)
                .setMaxResults(8)
                .build()
        )
    } catch (e: Exception) {
        null
    }

    private fun toFaces(result: FaceLandmarkerResult, width: Int, height: Int): List<FaceData> {
        val matrices = result.facialTransformationMatrixes().orElse(null)
        val blends = result.faceBlendshapes().orElse(null)
        return result.faceLandmarks().mapIndexed { i, landmarks ->
            val points = FloatArray(landmarks.size * 3)
            landmarks.forEachIndexed { k, p ->
                points[3 * k] = p.x() * width
                points[3 * k + 1] = p.y() * height
                points[3 * k + 2] = p.z() * width
            }
            val blend = blends?.getOrNull(i)?.let { list ->
                Blendshapes.fromMap(list.associate { it.categoryName() to it.score() })
            }
            FaceData(points, matrices?.getOrNull(i), blend)
        }.filter { it.isComplete }
    }

    private fun toObjects(result: ObjectDetectorResult): List<SeenObject> = result.detections().mapNotNull { d ->
        val category = d.categories().firstOrNull() ?: return@mapNotNull null
        val r = d.boundingBox()
        SeenObject(
            category.categoryName(), category.score(),
            Box(r.left.toDouble(), r.top.toDouble(), r.right.toDouble(), r.bottom.toDouble())
        )
    }

    private fun save(bitmap: Bitmap, file: File): String {
        val scale = min(1f, 720f / max(bitmap.width, bitmap.height))
        val display = if (scale < 1f) Bitmap.createScaledBitmap(
            bitmap, (bitmap.width * scale).toInt(), (bitmap.height * scale).toInt(), true
        ) else bitmap
        FileOutputStream(file).use { display.compress(Bitmap.CompressFormat.JPEG, 80, it) }
        if (display !== bitmap) display.recycle()
        return file.absolutePath
    }

    private companion object {
        const val DETECT_EVERY = 6
    }
}
