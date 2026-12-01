package io.github.seko121.oktobot.backend

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import android.view.Surface
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Records the phone's screen to an MP4 file by drawing each captured frame
 * onto a hardware video encoder's input surface. One recorder serves one
 * recording at a time; frames are fed by the display engine (virtual display
 * frames, or a screencap loop for the main display). Frames are timestamped
 * in real time, so irregular frame rates still play back at the right speed.
 */
internal class ScreenRecorder {
    data class Result(val path: String, val durationMs: Long, val sizeBytes: Long)

    private val lock = Any()
    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var surface: Surface? = null
    private var trackIndex = -1
    private var muxerStarted = false
    private var drainThread: Thread? = null
    private val draining = AtomicBoolean(false)
    private var startRealtime = 0L
    private var lastFeedRealtime = 0L
    private var outputPath: String? = null
    private var encodeWidth = 0
    private var encodeHeight = 0
    private var stopped = false

    val isRecording: Boolean get() = synchronized(lock) { codec != null && !stopped }
    /** A file exists that still needs stop() to finalize it (including after the duration cap hit). */
    val hasRecording: Boolean get() = synchronized(lock) { codec != null }
    val startedAtRealtime: Long get() = startRealtime

    companion object {
        const val MAX_DURATION_MS = 5 * 60 * 1000L
        private const val MAX_FPS = 15L
        private const val MIN_FRAME_INTERVAL_MS = 1000L / MAX_FPS
        private const val BITRATE = 4_000_000
        private const val MAX_SIDE = 1280
    }

    /** Start recording. Returns the output file path. Throws on failure. */
    fun start(path: String, displayWidth: Int, displayHeight: Int): String {
        synchronized(lock) {
            check(codec == null) { "RECORDING_ACTIVE" }
            val (w, h) = scaledSize(displayWidth, displayHeight)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            format.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
            format.setInteger(MediaFormat.KEY_FRAME_RATE, MAX_FPS.toInt())
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val file = File(path)
            file.parentFile?.mkdirs()
            val mux = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = encoder.createInputSurface()
            encoder.start()
            codec = encoder
            muxer = mux
            surface = inputSurface
            trackIndex = -1
            muxerStarted = false
            stopped = false
            startRealtime = SystemClock.elapsedRealtime()
            lastFeedRealtime = 0L
            outputPath = file.absolutePath
            encodeWidth = w
            encodeHeight = h
            draining.set(true)
            drainThread = Thread({ drainLoop(encoder) }, "screen-record-drain").apply { isDaemon = true; start() }
            return file.absolutePath
        }
    }

    /** Draw one upright frame onto the encoder. Safe to call from any thread; throttled to MAX_FPS. */
    fun feed(bitmap: Bitmap) {
        val surf: Surface
        val w: Int
        val h: Int
        synchronized(lock) {
            if (codec == null || stopped) return
            if (SystemClock.elapsedRealtime() - startRealtime > MAX_DURATION_MS) {
                // Auto-stop at the cap: signal end-of-stream so the drain thread
                // flushes, and stop() (called by the next stop action) finalizes.
                try { codec?.signalEndOfInputStream() } catch (_: Exception) { }
                stopped = true
                return
            }
            if (SystemClock.elapsedRealtime() - lastFeedRealtime < MIN_FRAME_INTERVAL_MS) return
            lastFeedRealtime = SystemClock.elapsedRealtime()
            surf = surface ?: return
            w = encodeWidth
            h = encodeHeight
        }
        try {
            val canvas: Canvas = surf.lockCanvas(null) ?: return
            try {
                canvas.drawColor(android.graphics.Color.BLACK)
                canvas.drawBitmap(bitmap, null, Rect(0, 0, w, h), null)
            } finally {
                surf.unlockCanvasAndPost(canvas)
            }
        } catch (_: Exception) {
            // A lost surface ends the recording; the next stop() reports it.
            synchronized(lock) { stopped = true }
        }
    }

    /** Stop recording and finalize the file. Returns path, duration and size. Throws if nothing was recorded. */
    fun stop(): Result {
        val path: String
        val duration: Long
        synchronized(lock) {
            val encoder = codec ?: error("NOT_RECORDING")
            path = outputPath ?: error("NOT_RECORDING")
            duration = SystemClock.elapsedRealtime() - startRealtime
            stopped = true
            draining.set(false)
            try { encoder.signalEndOfInputStream() } catch (_: Exception) { }
        }
        drainThread?.join(5000)
        synchronized(lock) {
            try { codec?.stop() } catch (_: Exception) { }
            try { codec?.release() } catch (_: Exception) { }
            codec = null
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) { }
            try { muxer?.release() } catch (_: Exception) { }
            muxer = null
            try { surface?.release() } catch (_: Exception) { }
            surface = null
            trackIndex = -1
            muxerStarted = false
            val size = File(path).length()
            check(size > 0) { "RECORDING_EMPTY" }
            return Result(path, duration, size)
        }
    }

    fun cancel() {
        synchronized(lock) {
            if (codec == null) return
            stopped = true
            draining.set(false)
        }
        drainThread?.join(2000)
        synchronized(lock) {
            try { codec?.stop() } catch (_: Exception) { }
            try { codec?.release() } catch (_: Exception) { }
            codec = null
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) { }
            try { muxer?.release() } catch (_: Exception) { }
            muxer = null
            try { surface?.release() } catch (_: Exception) { }
            surface = null
            outputPath?.let { File(it).delete() }
            outputPath = null
        }
    }

    private fun drainLoop(encoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (draining.get()) {
            val index = try { encoder.dequeueOutputBuffer(info, 100_000) } catch (_: Exception) { break }
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(lock) {
                        val mux = muxer ?: return
                        if (trackIndex < 0) {
                            trackIndex = mux.addTrack(encoder.outputFormat)
                            mux.start()
                            muxerStarted = true
                        }
                    }
                }
                index >= 0 -> {
                    val buffer = encoder.getOutputBuffer(index)
                    if (buffer != null && info.size > 0) {
                        synchronized(lock) {
                            if (muxerStarted && trackIndex >= 0) {
                                muxer?.writeSampleData(trackIndex, buffer, info)
                            }
                        }
                    }
                    encoder.releaseOutputBuffer(index, false)
                }
            }
        }
        // Flush any buffers that arrived with the end-of-stream marker.
        while (true) {
            val index = try { encoder.dequeueOutputBuffer(info, 100_000) } catch (_: Exception) { break }
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) break
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(lock) {
                    if (trackIndex < 0) {
                        trackIndex = muxer?.addTrack(encoder.outputFormat) ?: -1
                        muxer?.start()
                        muxerStarted = true
                    }
                }
                continue
            }
            if (index >= 0) {
                val buffer = encoder.getOutputBuffer(index)
                if (buffer != null && info.size > 0) {
                    synchronized(lock) {
                        if (muxerStarted && trackIndex >= 0) muxer?.writeSampleData(trackIndex, buffer, info)
                    }
                }
                encoder.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        }
    }

    private fun scaledSize(width: Int, height: Int): Pair<Int, Int> {
        val longest = maxOf(width, height)
        if (longest <= MAX_SIDE) return width to height
        val scale = MAX_SIDE.toDouble() / longest
        val w = (width * scale).toInt().coerceAtLeast(2) / 2 * 2
        val h = (height * scale).toInt().coerceAtLeast(2) / 2 * 2
        return w to h
    }
}
