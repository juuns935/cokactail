package cokacremote.h0

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlin.math.hypot

/** Results go to the log. They hold counts, sizes and times, never what is on the screen. */
fun say(text: String) = Log.i("H0", text).let { }

class TestActivity : Activity() {
    private lateinit var pad: Pad
    private var askedAt = 0L

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        pad = Pad(this)
        setContentView(pad)
        run(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        run(intent)
    }

    private fun run(intent: Intent) {
        val locked = intent.getBooleanExtra("locked", false)
        setShowWhenLocked(locked)
        setTurnScreenOn(locked)
        when (intent.getStringExtra("do")) {
            "capture" -> {
                askedAt = SystemClock.elapsedRealtime()
                CaptureService.whileLocked = locked
                CaptureService.mime = "video/" + (intent.getStringExtra("codec") ?: "hevc")
                val manager = getSystemService(MediaProjectionManager::class.java)
                @Suppress("DEPRECATION")
                startActivityForResult(
                    if (Build.VERSION.SDK_INT >= 34) {
                        manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                    } else {
                        manager.createScreenCaptureIntent()
                    },
                    1,
                )
            }
            "stop" -> stopService(Intent(this, CaptureService::class.java))
            // Shows the PIN pad. Nothing here types into it.
            "bouncer" -> getSystemService(KeyguardManager::class.java).requestDismissKeyguard(this, null)
            "finish" -> finishAndRemoveTask()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val waited = SystemClock.elapsedRealtime() - askedAt
        say("consent ${if (result == RESULT_OK) "given" else "refused"} after $waited ms")
        if (result != RESULT_OK || data == null) return
        startForegroundService(Intent(this, CaptureService::class.java).putExtra("code", result).putExtra("data", data))
    }

    override fun onResume() {
        super.onResume()
        inFront = true
        say("screen of the test app in front, locked=${getSystemService(KeyguardManager::class.java).isKeyguardLocked}")
        CaptureService.live?.show(true)
    }

    override fun onPause() {
        inFront = false
        CaptureService.live?.show(false)
        super.onPause()
    }

    companion object {
        @Volatile var inFront = false
        /** Where the pad is on the screen, kept away from the edges where the system takes gestures. */
        @Volatile var area = Rect()
        /** When a gesture was sent, to see how long it takes to arrive. */
        @Volatile var sentAt = 0L
    }
}

/** Always moving, so that every frame differs. Measures the touches that arrive. */
private class Pad(context: Context) : View(context) {
    private val paint = Paint()
    private var tick = 0
    private var downAt = 0L
    private var lastAt = 0L
    private var lastX = 0f
    private var lastY = 0f
    private var events = 0
    private var samples = 0
    private var maxGap = 0L
    private var maxJump = 0f
    private var delay = 0L

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val at = IntArray(2)
        getLocationOnScreen(at)
        TestActivity.area = Rect(at[0] + width / 5, at[1] + height / 5, at[0] + width * 4 / 5, at[1] + height * 4 / 5)
    }

    override fun onDraw(canvas: Canvas) {
        tick++
        canvas.drawColor(Color.DKGRAY)
        for (i in 0 until 40) {
            paint.color = Color.HSVToColor(floatArrayOf((i * 9 + tick) % 360f, 0.7f, 0.9f))
            val x = ((i * 131 + tick * 12) % (width + 200) - 200).toFloat()
            canvas.drawRect(x, i * height / 40f, x + 200, (i + 1) * height / 40f, paint)
        }
        postInvalidateOnAnimation()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val now = event.eventTime
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            downAt = now
            lastAt = now
            events = 0
            samples = 0
            maxGap = 0
            maxJump = 0f
            lastX = event.x
            lastY = event.y
            delay = if (TestActivity.sentAt > 0) SystemClock.uptimeMillis() - TestActivity.sentAt else -1
        }
        events++
        samples += event.historySize + 1
        maxGap = maxOf(maxGap, now - lastAt)
        maxJump = maxOf(maxJump, hypot(event.x - lastX, event.y - lastY))
        lastAt = now
        lastX = event.x
        lastY = event.y
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            val end = if (event.actionMasked == MotionEvent.ACTION_UP) "up" else "CANCELLED"
            say("touch $end: ${now - downAt} ms, $events events, $samples samples, longest gap $maxGap ms, longest step ${maxJump.toInt()} px, first after $delay ms")
        }
        return true
    }
}
