package com.akira.gazetracker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * Membaca frame video berurutan lewat MediaCodec (jauh lebih cepat daripada getFrameAtTime per frame).
 * Bila decoder perangkat tidak cocok (mis. HDR 10-bit), jatuh ke MediaMetadataRetriever.
 */
class VideoFrameReader(
    private val context: Context,
    private val uri: Uri,
    private val targetFps: Int = 30,
    private val maxDim: Int = 960
) {
    private class Meta(val durationMs: Long, val rotation: Int)
    private class ConsumerFailure(cause: Throwable) : RuntimeException(cause)

    private var yData = ByteArray(0)
    private var uData = ByteArray(0)
    private var vData = ByteArray(0)
    private var argb = IntArray(0)

    /** onRestart dipanggil bila hasil sebagian harus dibuang sebelum membaca ulang. */
    fun read(
        isActive: () -> Boolean,
        onRestart: () -> Unit,
        onFrame: (timeMs: Long, frame: Bitmap, progress: Float) -> Unit
    ) {
        val meta = readMetadata()
        var emitted = 0
        val emit: (Long, Bitmap, Float) -> Unit = { t, b, p ->
            try {
                onFrame(t, b, p)
            } catch (e: Throwable) {
                throw ConsumerFailure(e)
            }
            emitted++
        }
        try {
            readWithCodec(meta, isActive, emit)
            if (emitted > 0 || !isActive()) return
        } catch (e: ConsumerFailure) {
            throw e.cause ?: e
        } catch (e: Exception) {
            if (emitted >= 30) return // pakai yang sudah terbaca
        }
        if (emitted > 0) onRestart()
        try {
            readWithRetriever(meta, isActive, emit)
        } catch (e: ConsumerFailure) {
            throw e.cause ?: e
        }
    }

    private fun readMetadata(): Meta {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(context, uri)
            val duration = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val rotation = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            return Meta(duration, rotation)
        } finally {
            r.release()
        }
    }

    private fun readWithCodec(meta: Meta, isActive: () -> Boolean, emit: (Long, Bitmap, Float) -> Unit) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: throw IllegalStateException("Tidak ada trek video")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            val decoder = MediaCodec.createDecoderByType(mime)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()

            val info = MediaCodec.BufferInfo()
            val intervalUs = 1_000_000L / targetFps
            var inputDone = false
            var startUs = -1L
            var nextUs = 0L
            var idle = 0
            while (isActive()) {
                if (!inputDone) {
                    val index = decoder.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val buffer = decoder.getInputBuffer(index)!!
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val out = decoder.dequeueOutputBuffer(info, 10_000)
                if (out >= 0) {
                    idle = 0
                    val end = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    if (info.size > 0) {
                        if (startUs < 0) {
                            startUs = info.presentationTimeUs
                            nextUs = startUs
                        }
                        if (info.presentationTimeUs >= nextUs - 2_000) {
                            val image = decoder.getOutputImage(out)
                                ?: throw IllegalStateException("Decoder tidak memberi Image")
                            val bitmap = try {
                                toBitmap(image, meta.rotation)
                            } finally {
                                image.close()
                            }
                            val timeMs = (info.presentationTimeUs - startUs) / 1000
                            val progress = timeMs.toFloat() / max(1L, meta.durationMs)
                            emit(timeMs, bitmap, progress.coerceIn(0f, 1f))
                            while (nextUs <= info.presentationTimeUs + 2_000) nextUs += intervalUs
                        }
                    }
                    decoder.releaseOutputBuffer(out, false)
                    if (end) break
                } else if (inputDone && ++idle > 200) {
                    break
                }
            }
        } finally {
            try {
                codec?.stop()
            } catch (_: Exception) {
            }
            codec?.release()
            extractor.release()
        }
    }

    private fun copy(buffer: ByteBuffer, reuse: ByteArray): ByteArray {
        val n = buffer.remaining()
        val out = if (reuse.size >= n) reuse else ByteArray(n)
        buffer.get(out, 0, n)
        return out
    }

    /** YUV420 (BT.601) -> ARGB sekaligus diperkecil dan diputar. */
    private fun toBitmap(image: Image, rotation: Int): Bitmap {
        check(image.format == ImageFormat.YUV_420_888) { "Format ${image.format} tidak didukung" }
        val crop = image.cropRect
        val srcW = crop.width()
        val srcH = crop.height()
        val scale = min(1f, maxDim.toFloat() / max(srcW, srcH))
        val w = (srcW * scale).toInt() and 1.inv()
        val h = (srcH * scale).toInt() and 1.inv()
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        yData = copy(yPlane.buffer, yData)
        uData = copy(uPlane.buffer, uData)
        vData = copy(vPlane.buffer, vData)
        if (argb.size < w * h) argb = IntArray(w * h)
        val yRow = yPlane.rowStride
        val yPix = yPlane.pixelStride
        val uRow = uPlane.rowStride
        val uPix = uPlane.pixelStride
        val vRow = vPlane.rowStride
        val vPix = vPlane.pixelStride
        val average = scale <= 0.7f
        val lastX = crop.right - 1
        val lastY = crop.bottom - 1
        var out = 0
        for (j in 0 until h) {
            val sy = crop.top + j * srcH / h
            val sy2 = min(sy + 1, lastY)
            for (i in 0 until w) {
                val sx = crop.left + i * srcW / w
                var luma = yData[sy * yRow + sx * yPix].toInt() and 255
                if (average) {
                    val sx2 = min(sx + 1, lastX)
                    luma = (luma + (yData[sy * yRow + sx2 * yPix].toInt() and 255) +
                        (yData[sy2 * yRow + sx * yPix].toInt() and 255) +
                        (yData[sy2 * yRow + sx2 * yPix].toInt() and 255) + 2) shr 2
                }
                val u = (uData[(sy shr 1) * uRow + (sx shr 1) * uPix].toInt() and 255) - 128
                val v = (vData[(sy shr 1) * vRow + (sx shr 1) * vPix].toInt() and 255) - 128
                val c = 298 * max(0, luma - 16)
                val r = ((c + 409 * v + 128) shr 8).coerceIn(0, 255)
                val g = ((c - 100 * u - 208 * v + 128) shr 8).coerceIn(0, 255)
                val b = ((c + 516 * u + 128) shr 8).coerceIn(0, 255)
                argb[out++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        val bitmap = Bitmap.createBitmap(argb, 0, w, w, h, Bitmap.Config.ARGB_8888)
        if (rotation == 0) return bitmap
        val matrix = Matrix()
        matrix.postRotate(rotation.toFloat())
        return Bitmap.createBitmap(bitmap, 0, 0, w, h, matrix, true)
    }

    private fun readWithRetriever(meta: Meta, isActive: () -> Boolean, emit: (Long, Bitmap, Float) -> Unit) {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(context, uri)
            var t = 0L
            while (t <= meta.durationMs && isActive()) {
                val frame = r.getFrameAtTime(t * 1000, MediaMetadataRetriever.OPTION_CLOSEST)
                if (frame != null) emit(t, prepare(frame), t.toFloat() / max(1L, meta.durationMs))
                t += 66
            }
        } finally {
            r.release()
        }
    }

    private fun prepare(source: Bitmap): Bitmap {
        val scale = min(1f, maxDim.toFloat() / max(source.width, source.height))
        val sized = if (scale < 1f) Bitmap.createScaledBitmap(
            source, (source.width * scale).toInt(), (source.height * scale).toInt(), true
        ) else source
        return if (sized.config == Bitmap.Config.ARGB_8888) sized else sized.copy(Bitmap.Config.ARGB_8888, false)
    }
}
