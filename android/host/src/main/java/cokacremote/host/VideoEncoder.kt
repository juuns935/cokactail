package cokacremote.host

import android.graphics.Canvas
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import java.io.Closeable
import java.nio.ByteBuffer

/**
 * Turns what is drawn into H.264 or H.265. Frames arrive on [handler], each key frame with the
 * parameter sets that a decoder starts from.
 */
internal class VideoEncoder(
    h265: Boolean, h264Profile: Int, wanted: Size, fps: Int, bitrate: Int, handler: Handler,
    private val onFrame: (frame: ByteBuffer, offset: Int, size: Int, timeUs: Long, key: Boolean) -> Unit,
    private val onError: () -> Unit,
) : Closeable {
    private val info = encoderFor(mime(h265))!!
    private val can = info.getCapabilitiesForType(mime(h265))
    val size = sizeFor(can.videoCapabilities!!, wanted)

    /** At this size. The viewer asks for what its own screen does, which can be more. */
    val mostFps = can.videoCapabilities!!.getSupportedFrameRatesFor(size.width, size.height).upper.toInt().coerceAtLeast(1)
    val name get() = info.name

    private val codec = MediaCodec.createByCodecName(info.name)
    private var closed = false
    private var parameterSets = ByteArray(0)

    private val surface = try {
        codec.setCallback(Output(), handler)
        codec.configure(format(h265, h264Profile, minOf(fps, mostFps), bitrate), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.createInputSurface().also { codec.start() }
    } catch (e: RuntimeException) {
        codec.release()
        throw e
    }

    private fun format(h265: Boolean, h264Profile: Int, fps: Int, bitrate: Int) =
        MediaFormat.createVideoFormat(mime(h265), size.width, size.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 240) // The viewer asks for one when it needs it.
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_LATENCY, 1)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            val constant = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            if (can.encoderCapabilities!!.isBitrateModeSupported(constant)) setInteger(MediaFormat.KEY_BITRATE_MODE, constant)
            val profile = when {
                h265 -> CodecProfileLevel.HEVCProfileMain
                h264Profile == 0x64 -> CodecProfileLevel.AVCProfileHigh
                h264Profile == 0x4d -> CodecProfileLevel.AVCProfileMain
                else -> CodecProfileLevel.AVCProfileBaseline
            }
            if (can.profileLevels.any { it.profile == profile }) setInteger(MediaFormat.KEY_PROFILE, profile)
        }

    fun draw(paint: (Canvas) -> Unit) {
        // MediaCodec takes what a GPU has drawn, so not lockCanvas().
        val canvas = surface.lockHardwareCanvas()
        try {
            paint(canvas)
        } finally {
            surface.unlockCanvasAndPost(canvas)
        }
    }

    /** Makes the next frame a key frame. */
    fun requestKey() = set(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)

    fun setBitrate(bitrate: Int) = set(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrate)

    private fun set(key: String, value: Int) { alive { codec.setParameters(Bundle().apply { putInt(key, value) }) } }

    /** A codec that has failed, as when its process ends, refuses everything before it says so to [Output]. */
    private inline fun <T> alive(use: () -> T): T? = try {
        use()
    } catch (_: IllegalStateException) {
        if (!closed) onError()
        null
    }

    override fun close() {
        closed = true
        surface.release() // First: this waits until the last picture is drawn, which needs the encoder.
        codec.release()
    }

    private inner class Output : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit
        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = Unit

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (closed) return // It was on its way when the encoder was closed.
            val buffer = alive { codec.getOutputBuffer(index) } ?: return
            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
            buffer.position(info.offset).limit(info.offset + info.size)
            when {
                info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 -> parameterSets = ByteArray(info.size).also(buffer::get)
                key -> {
                    val whole = ByteBuffer.allocateDirect(parameterSets.size + info.size).put(parameterSets).put(buffer)
                    onFrame(whole, 0, whole.capacity(), info.presentationTimeUs, true)
                }
                info.size > 0 -> onFrame(buffer, info.offset, info.size, info.presentationTimeUs, false)
            }
            if (!closed) alive { codec.releaseOutputBuffer(index, false) }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            if (!closed) onError()
        }
    }

    companion object {
        private fun mime(h265: Boolean) = if (h265) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC

        private fun encoderFor(mime: String): MediaCodecInfo? = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder && !it.isAlias && mime in it.supportedTypes }
            .run { find { it.isHardwareAccelerated } ?: firstOrNull() }

        /** H.265 only where the device has hardware for it. */
        val codecs: List<String> by lazy {
            if (encoderFor(mime(true))?.isHardwareAccelerated == true) listOf("H265", "H264") else listOf("H264")
        }

        /** The largest size of these proportions, to within a few pixels, that the encoder takes. */
        private fun sizeFor(can: MediaCodecInfo.VideoCapabilities, wanted: Size): Size {
            fun align(length: Int, step: Int) = length / maxOf(2, step) * maxOf(2, step)
            return (16 downTo 1).map { Size(align(wanted.width * it / 16, can.widthAlignment), align(wanted.height * it / 16, can.heightAlignment)) }
                .first { it.width > 0 && it.height > 0 && can.isSizeSupported(it.width, it.height) }
        }
    }
}
