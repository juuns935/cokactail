package cokacremote.host

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler

/**
 * The screen as pictures. The last one is kept: Android makes a new one only when something on the
 * screen changes, but a viewer can need it at any time. Everything here runs on [handler].
 */
internal class ScreenCapture(val projection: MediaProjection, private val handler: Handler, private val onEnd: () -> Unit) {
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var image: Image? = null
    private var picture: Bitmap? = null
    private var onPicture = {}

    val hasPicture get() = picture != null

    private val callback = object : MediaProjection.Callback() {
        override fun onStop() {
            release()
            onEnd()
        }
    }

    init {
        projection.registerCallback(callback, handler)
    }

    /** Takes pictures of this size from now on, starting with the screen as it is. */
    fun show(size: Size, density: Int, onPicture: () -> Unit) {
        forget()
        this.onPicture = onPicture
        val before = reader
        // The one kept, and the two that acquireLatestImage() wants.
        val next = ImageReader.newInstance(size.width, size.height, PixelFormat.RGBA_8888, 3, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
        next.setOnImageAvailableListener(::take, handler)
        reader = next
        // There is one display for each consent, so it stays when a viewer leaves.
        val there = display
        if (there == null) {
            display = projection.createVirtualDisplay(
                "CokacRemote", size.width, size.height, density, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, next.surface, null, handler,
            )
        } else {
            there.resize(size.width, size.height, density)
            there.surface = next.surface
        }
        before?.close()
    }

    /** Takes no pictures while nobody watches. */
    fun hide() {
        display?.surface = null
        forget()
        reader?.close()
        reader = null
        onPicture = {}
    }

    /** Black until there has been a picture. */
    fun draw(canvas: Canvas) {
        val shown = picture
        if (shown == null) canvas.drawColor(Color.BLACK) else canvas.drawBitmap(shown, null, Rect(0, 0, canvas.width, canvas.height), null)
    }

    fun end() {
        projection.unregisterCallback(callback)
        release()
        projection.stop()
    }

    private fun take(from: ImageReader) {
        if (from !== reader) return
        val next = from.acquireLatestImage() ?: return
        forget()
        image = next
        picture = next.hardwareBuffer?.use { Bitmap.wrapHardwareBuffer(it, ColorSpace.get(ColorSpace.Named.SRGB)) }
        onPicture()
    }

    private fun forget() {
        picture = null
        image?.close()
        image = null
    }

    private fun release() {
        hide()
        display?.release()
        display = null
    }
}
