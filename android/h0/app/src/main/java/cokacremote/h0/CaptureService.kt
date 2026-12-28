package cokacremote.h0

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.view.Surface
import android.view.WindowManager

/** Encodes the screen and throws the result away after counting it. */
class CaptureService : Service() {
    private val thread = HandlerThread("capture").apply { start() }
    private val handler = Handler(thread.looper)
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var surface: Surface? = null

    private var frames = 0
    private var bytes = 0L
    private var keyBytes = 0
    private var lastAt = 0L
    private var maxGap = 0L
    private var since = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent, flags: Int, id: Int): Int {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("h0", "H0", NotificationManager.IMPORTANCE_LOW))
        val note = Notification.Builder(this, "h0").setSmallIcon(android.R.drawable.ic_menu_camera).setContentTitle("H0 test").build()
        startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        live = this
        val data = intent.getParcelableExtra("data", Intent::class.java)!!
        val made = getSystemService(MediaProjectionManager::class.java).getMediaProjection(intent.getIntExtra("code", 0), data)!!
        projection = made
        made.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                say("projection STOPPED by the system, locked=${locked()}")
                stopSelf()
            }
            override fun onCapturedContentResize(width: Int, height: Int) = say("captured size ${width}x$height")
            override fun onCapturedContentVisibilityChanged(visible: Boolean) = say("captured content visible=$visible locked=${locked()}")
        }, handler)
        handler.post { runCatching { start(made) }.onFailure { say("capture failed: $it"); stopSelf() } }
        return START_NOT_STICKY
    }

    private fun locked() = getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private fun start(projection: MediaProjection) {
        val bounds = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        val codec = MediaCodec.createEncoderByType(mime)
        encoder = codec
        val can = codec.codecInfo.getCapabilitiesForType(mime).videoCapabilities!!
        var share = 8
        while (share > 1 && !can.isSizeSupported(bounds.width() * share / 8 and 15.inv(), bounds.height() * share / 8 and 15.inv())) share--
        val width = bounds.width() * share / 8 and 15.inv()
        val height = bounds.height() * share / 8 and 15.inv()
        codec.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit
            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                // Frames that were ready before the end still arrive after it.
                if (encoder == null) return
                count(info)
                codec.releaseOutputBuffer(index, false)
            }
            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = Unit
            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) = say("encoder error ${e.diagnosticInfo}")
        }, handler)
        codec.configure(
            MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 20_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 60)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3600)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger(MediaFormat.KEY_LATENCY, 1)
            },
            null, null, MediaCodec.CONFIGURE_FLAG_ENCODE,
        )
        surface = codec.createInputSurface()
        codec.start()
        say("capture ${codec.name} ${width}x$height of ${bounds.width()}x${bounds.height()}, hardware=${codec.codecInfo.isHardwareAccelerated}, 60/s supported=${can.areSizeAndRateSupported(width, height, 60.0)}")
        since = SystemClock.elapsedRealtime()
        display = projection.createVirtualDisplay(
            "h0", width, height, resources.configuration.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface.takeIf { TestActivity.inFront || whileLocked }, null, handler,
        )
        handler.postDelayed(::report, 5000)
    }

    /** Takes no picture while something else is in front, except in the test of the lock screen. */
    fun show(front: Boolean) = handler.post { display?.surface = surface.takeIf { front || whileLocked && locked() } }

    private fun count(info: MediaCodec.BufferInfo) {
        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) return
        val now = SystemClock.elapsedRealtime()
        if (frames > 0) maxGap = maxOf(maxGap, now - lastAt)
        lastAt = now
        frames++
        bytes += info.size
        if (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) keyBytes = info.size
    }

    /** A black picture makes a key frame of a few hundred bytes. */
    private fun report() {
        val time = SystemClock.elapsedRealtime() - since
        say("captured $frames frames in $time ms (${frames * 1000L / time}/s), ${bytes * 8 / time} kbit/s, last key frame $keyBytes bytes, longest gap $maxGap ms, locked=${locked()} front=${TestActivity.inFront}")
        frames = 0
        bytes = 0
        keyBytes = 0
        maxGap = 0
        since = SystemClock.elapsedRealtime()
        encoder?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        handler.postDelayed(::report, 5000)
    }

    override fun onDestroy() {
        live = null
        handler.post {
            handler.removeCallbacksAndMessages(null)
            display?.release()
            projection?.stop()
            encoder?.let { encoder = null; it.release() }
            thread.quitSafely()
            say("capture ended")
        }
    }

    companion object {
        @Volatile var live: CaptureService? = null
        var mime = MediaFormat.MIMETYPE_VIDEO_HEVC
        var whileLocked = false
    }
}
