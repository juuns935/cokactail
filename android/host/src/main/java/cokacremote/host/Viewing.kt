package cokacremote.host

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.math.abs

private const val DISPLAY_ID = "main"
private const val MBIT = 1_000_000
private const val DEFAULT_MBIT = 25
private const val FIRST_BITRATE = 4 * MBIT
private const val KEY_GAP_MS = 300L
private const val CONNECT_MS = 15_000L
private const val SILENT_MS = 4000L
private const val LONGEST_MS = 12 * 3600 * 1000L // A sign-in ends then at the latest.

/**
 * The screen and the one viewer that watches it. Everything here runs on [handler]; requests wait
 * for their turn. ponytail: one viewer, a new one takes its place. More need an encoder each.
 */
internal class Viewing(
    private val context: Context,
    private val handler: Handler,
    private val auth: Auth,
    private val log: AccessLog,
    private val link: () -> Link?,
    private val mayControl: () -> Boolean,
    private val onChange: () -> Unit,
) : Screen {
    private val displays = context.getSystemService(DisplayManager::class.java)
    private val display: Display = displays.getDisplay(Display.DEFAULT_DISPLAY)
    private val awake = context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "cokacremote:viewer")
    private var capture: ScreenCapture? = null
    private var viewer: Viewer? = null
    private var screenOn = isOn()
    private var controls = mayControl()

    /** The address of who watches now. */
    @Volatile var watchedBy: String? = null
        private set

    @Volatile var sharing = false
        private set

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = Unit
        override fun onDisplayRemoved(id: Int) = Unit
        override fun onDisplayChanged(id: Int) {
            if (id != Display.DEFAULT_DISPLAY) return
            if (screenOn != isOn()) {
                screenOn = !screenOn
                viewer?.tellScreen()
            }
            viewer?.turn()
        }
    }

    private val watch = object : Runnable {
        override fun run() {
            check()
            log.flush()
            handler.postDelayed(this, 1000)
        }
    }

    init {
        displays.registerDisplayListener(displayListener, handler)
        handler.post(watch)
    }

    /** Begins to share the screen, as the user has just allowed. */
    fun share(consent: () -> MediaProjection?) {
        leave("sharing stopped")
        capture?.end()
        capture = try {
            ScreenCapture(checkNotNull(consent()), handler, screenSize(), density()) { unshare("sharing stopped") }
        } catch (e: RuntimeException) { // Android has several for a consent that it no longer takes.
            log.add("sharing-failed", "error" to e.javaClass.simpleName)
            null
        }
        sharing = capture != null
        onChange()
    }

    /** The user has to start the sharing again: the app and whoever wants to watch say so. */
    private fun unshare(reason: String) {
        capture = null
        sharing = false
        leave(reason)
        onChange()
    }

    /** Ends the session if the sign-in no longer holds. */
    fun check() {
        viewer?.check()
    }

    /** After the user has allowed viewers to control the device, or no longer does. */
    fun controlChanged() {
        if (controls == mayControl()) return
        controls = !controls
        log.add(if (controls) "control-on" else "control-off")
        viewer?.controlChanged()
    }

    /** Ends the session, if there is one. */
    fun leave(reason: String) {
        viewer?.end(reason)
    }

    fun close() {
        leave("host stopped")
        displays.unregisterDisplayListener(displayListener)
        handler.removeCallbacks(watch)
        capture?.end()
        capture = null
        sharing = false
    }

    override fun status(): JSONObject = inTurn {
        val size = screenSize()
        JSONObject()
            .put("name", Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL)
            .put("platform", "android")
            .put("viewOnly", !mayControl())
            .put("sameDevice", false)
            .put("screenRecording", sharing)
            .put("audio", mayHear())
            .put("displayModes", false)
            .put("virtualDisplays", false)
            .put("codecs", JSONArray(VideoEncoder.codecs))
            .put("connections", if (viewer == null) 0 else 1)
            .put("update", JSONObject().put("current", context.packageManager.getPackageInfo(context.packageName, 0).versionName).put("state", "idle"))
            .put(
                "displays",
                JSONArray().put(
                    JSONObject().put("id", DISPLAY_ID).put("name", display.name)
                        .put("width", size.width).put("height", size.height).put("pixelWidth", size.width).put("pixelHeight", size.height)
                        .put("refreshRate", Math.round(display.refreshRate)).put("primary", true)
                        .put("isVirtual", false).put("canRestore", false).put("hdr", false),
                ),
            )
    }

    override fun offer(grant: Long, peer: String, request: JSONObject): JSONObject = inTurn {
        val sdp = request.optString("sdp").ifEmpty { throw Refusal(400, "Invalid offer payload.") }
        val wish = Wish(request.optInt("fps"), Size(0, 0), DEFAULT_MBIT * MBIT).changed(request)
        if (request.optString("displayID", DISPLAY_ID) != DISPLAY_ID) throw Refusal(404, "This display is unavailable.")
        val screen = capture ?: throw Refusal(409, "The screen is not shared. Open CokacRemote Host on the device and start sharing again.", "not-shared")
        val tailscale = link() ?: throw Refusal(503, "Tailscale is reconnecting...")
        val codec = request.optString("codec").ifEmpty { "auto" }.let { if (it == "auto") request.optString("preferredCodec") else it }
        val next = try {
            Viewer(grant, peer, screen, tailscale, wish, "H265" in VideoEncoder.codecs && codec.uppercase() in setOf("H265", "HEVC"), request)
        } catch (e: IllegalStateException) {
            log.add("session-failed", "peer" to peer, "error" to "${e.message}")
            throw Refusal(503, "The session could not be tied to Tailscale.")
        }
        val answer = try {
            next.rtc.answer(sdp)
        } catch (e: IllegalStateException) {
            next.rtc.close()
            log.add("session-failed", "peer" to peer, "error" to "${e.message}")
            throw Refusal(400, "Invalid offer payload.")
        }
        viewer?.run {
            // So that the page there does not connect again by itself. Closing does not wait for it.
            rtc.text("session-replaced")
            SystemClock.sleep(40)
            end("replaced")
        }
        next.begin()
        JSONObject().put("sessionID", next.id).put("sdp", answer)
    }

    override fun end(grant: Long, id: String) = inTurn {
        viewer?.takeIf { it.id == id && it.grant == grant }?.end("closed") ?: Unit
    }

    override fun stats(grant: Long, id: String): JSONObject = inTurn { of(grant, id).stats() }

    override fun stream(grant: Long, id: String, request: JSONObject): JSONObject = inTurn {
        of(grant, id).run {
            wish = wish.changed(request)
            rtc.limitBitrate(wish.bitrate)
            fit()
        }
        JSONObject().apply { if (request.optBoolean("updateMaxSize")) put("maxSizeApplied", true) }
    }

    override fun sound(grant: Long, id: String, request: JSONObject): JSONObject = inTurn {
        val session = of(grant, id)
        val answer = try {
            session.rtc.answer(request.optString("sdp"), again = true)
        } catch (_: IllegalStateException) {
            throw Refusal(400, "Invalid offer payload.")
        }
        session.hear()
        JSONObject().put("sdp", answer)
    }

    private fun of(grant: Long, id: String): Viewer {
        val session = viewer?.takeIf { it.id == id } ?: throw Refusal(404, "Session closed.")
        if (session.grant != grant) throw Refusal(403, "Session access denied.")
        return session
    }

    private fun <T> inTurn(work: () -> T): T {
        val task = FutureTask(work)
        handler.post(task)
        try {
            return task.get(10, TimeUnit.SECONDS)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    private fun isOn() = display.state == Display.STATE_ON

    private fun mayHear() = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    @Suppress("DEPRECATION") // What takes its place wants a window, and there is none.
    private fun screenSize() = Point().also(display::getRealSize).let { Size(it.x, it.y) }

    private fun density() = context.resources.configuration.densityDpi

    /** What the viewer asked for. */
    private class Wish(val fps: Int, val most: Size, val bitrate: Int) {
        fun changed(request: JSONObject): Wish {
            val frames = if (request.has("fps")) request.optInt("fps") else fps
            if (frames !in setOf(30, 60, 90, 120)) throw Refusal(400, "Unsupported frame rate.")
            val size = if (request.has("maxWidth") || request.has("maxHeight")) Size(request.optInt("maxWidth"), request.optInt("maxHeight")) else most
            if (listOf(size.width, size.height).any { it != 0 && it !in 320..16384 }) throw Refusal(400, "Invalid size.")
            val rate = if (!request.has("maxBitrateMbps") && !request.optBoolean("updateBitrate")) bitrate
                else request.optInt("maxBitrateMbps", DEFAULT_MBIT).coerceIn(1, 50) * MBIT
            return Wish(frames, size, rate)
        }
    }

    private inner class Viewer(
        val grant: Long, val peer: String, private val screen: ScreenCapture, tailscale: Link,
        var wish: Wish, h265: Boolean, request: JSONObject,
    ) : Native.Listener {
        val id = UUID.randomUUID().toString()
        private val control = Control(context, handler, screenSize()) { viewer === this && !ended && mayControl() && auth.live(grant) }
        val rtc = Rtc(this, tailscale, h265, request.optInt("hevcMaxDeltaBytes").coerceAtLeast(0), wish.bitrate)
        private val h265Level = request.optInt("hevcLevel")
        private val since = SystemClock.elapsedRealtime()
        private var encoder: VideoEncoder? = null
        private var size = Size(0, 0)
        private var h265 = false
        private var sound: AudioCapture? = null
        private var bitrate = FIRST_BITRATE
        private var connected = false
        @Volatile private var ended = false
        private var encoded = 0

        // When the viewer last said anything.
        private var heard = 0L
        private var heardAt = 0L

        // When a picture was drawn last, and what is still to be drawn.
        private var drawnAt = 0L
        private var drawSoon = false
        private var again = 0
        private var keyAt = 0L
        private var keySoon = false

        fun begin() {
            viewer = this
            watchedBy = peer
            awake.acquire(LONGEST_MS)
            log.add("session-start", "id" to id.take(8), "peer" to peer, "control" to mayControl())
            onChange()
        }

        fun end(reason: String) {
            if (ended) return
            ended = true
            control.letGo()
            handler.removeCallbacks(settle)
            sound?.close()
            encoder?.close()
            encoder = null // What is still to be drawn finds nothing to draw on.
            screen.hide()
            rtc.close()
            viewer = null
            watchedBy = null
            if (awake.isHeld) awake.release()
            log.add("session-end", "id" to id.take(8), "peer" to peer, "seconds" to (SystemClock.elapsedRealtime() - since) / 1000, "reason" to reason)
            onChange()
        }

        fun check() {
            val now = SystemClock.elapsedRealtime()
            if (!auth.live(grant)) return end("sign-in ended")
            if (!connected && now - since > CONNECT_MS) return end("never connected")
            val all = rtc.stats.reports + control.taken
            if (all != heard) {
                heard = all
                heardAt = now
            } else if (now - heardAt > SILENT_MS) {
                control.letGo() // The session may come back, but nobody knows when a finger that is down would be lifted.
            }
        }

        fun controlChanged() {
            if (!mayControl()) control.letGo()
            rtc.text("status-changed")
        }

        /** The screen has another size, or may have. */
        fun turn() {
            control.resize(screenSize())
            fit()
        }

        override fun onInput(message: ByteArray) = control.take(message)

        // Comes from a thread of tailrtc, which end() waits for: so it is only handed on.
        override fun onEvent(event: Int, value: Int) {
            handler.post {
                if (ended) return@post
                when (event) {
                    Native.CONNECTED -> {
                        connected = true
                        fit()
                        hear()
                    }
                    Native.DISCONNECTED -> end("disconnected")
                    Native.KEY_FRAME -> key()
                    Native.CHANNEL_OPEN -> {
                        tellScreen()
                        rtc.text("status-changed") // It may have, since the page asked.
                    }
                    Native.BITRATE -> {
                        // Room for the bursts of the encoder, as on a Mac.
                        bitrate = maxOf(value / 5 * 4, MBIT / 4)
                        encoder?.setBitrate(bitrate)
                    }
                }
            }
        }

        fun tellScreen() = rtc.text(if (screenOn) "screen-on" else "screen-off")

        /** Starts the encoder, and again when the screen turns or the viewer wants another size. */
        fun fit() {
            if (!connected) return
            val now = screenSize()
            // The page may not know yet that the device was turned: what counts is the long side.
            val most = wish.most.run { if ((now.width >= now.height) == (width >= height)) this else Size(height, width) }
            val next = rtc.fit(now, wish.fps, h265Level, most)
            if (next == size && encoder != null) return
            size = next
            encoder?.close()
            encoder = null
            val stats = rtc.stats
            h265 = stats.h265
            try {
                encoder = VideoEncoder(h265, stats.h264Profile, next, wish.fps, bitrate, handler, ::onFrame) { end("encoder failed") }
            } catch (e: Exception) { // MediaCodec has several for a size or a rate it cannot do, and one when it is not there.
                return end("encoder failed: ${e.javaClass.simpleName}")
            }
            try {
                screen.show(next, density()) {
                    again = 0
                    due()
                }
            } catch (e: RuntimeException) {
                screen.end()
                return unshare("sharing failed: ${e.javaClass.simpleName}")
            }
            key()
        }

        fun hear() {
            if (ended) return // fit() does that when there is no encoder for the screen.
            val wanted = connected && mayHear() && rtc.stats.sound
            if (wanted == (sound != null)) return
            sound?.close()
            sound = if (!wanted) null else try {
                AudioCapture(screen.projection, rtc::audio)
            } catch (_: RuntimeException) {
                null // The device refuses such a recording. The picture goes on without it.
            }
        }

        /** Draws no more often than was asked for, but always the last picture. */
        private fun due() {
            if (drawSoon) return
            val fps = minOf(wish.fps, encoder?.mostFps ?: return)
            val wait = drawnAt + 1000 / fps - SystemClock.uptimeMillis()
            if (wait <= 0) return draw()
            drawSoon = true
            handler.postDelayed({
                drawSoon = false
                draw()
            }, wait)
        }

        private fun draw() {
            val to = encoder ?: return
            // The first picture is on its way, unless the screen is off.
            if (!screen.hasPicture && screenOn) return
            drawnAt = SystemClock.uptimeMillis()
            try {
                to.draw(screen::draw)
            } catch (e: RuntimeException) {
                return end("encoder failed: ${e.javaClass.simpleName}")
            }
            // A picture that stands still is sent a few times more, which makes it sharp.
            handler.removeCallbacks(settle)
            if (again++ < 8) handler.postDelayed(settle, 100)
        }

        private val settle = Runnable(::draw)

        /** Sends the screen as a key frame, even if nothing on it changes. */
        private fun key() {
            if (keySoon) return
            keySoon = true
            handler.postDelayed({
                keySoon = false
                keyAt = SystemClock.uptimeMillis()
                encoder?.requestKey()
                again = 0
                draw()
            }, maxOf(0, keyAt + KEY_GAP_MS - SystemClock.uptimeMillis()))
        }

        private fun onFrame(frame: ByteBuffer, offset: Int, length: Int, timeUs: Long, key: Boolean) {
            encoded++
            // The surface stamps a picture with the clock that tailrtc uses. Should a device do otherwise, now is close enough.
            val now = System.nanoTime() / 1000
            val at = if (abs(now - timeUs) < 1_000_000) timeUs else now
            if (rtc.video(frame, offset, length, at, h265, key) == 0) key()
        }

        fun stats(): JSONObject = JSONObject()
            .put("encoderImplementation", encoder?.name ?: "")
            .put("powerEfficientEncoder", true)
            .put("hdr", false)
            .put("frameWidth", encoder?.size?.width ?: 0)
            .put("frameHeight", encoder?.size?.height ?: 0)
            .put("framesEncoded", encoded)
            .put("qualityLimitationReason", "none")
    }
}
