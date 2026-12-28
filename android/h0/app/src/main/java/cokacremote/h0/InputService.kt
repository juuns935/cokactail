package cokacremote.h0

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Touches only this app's own pad. The one exception is the test of the PIN pad, see [pinPad]. */
class InputService : AccessibilityService() {
    private val main = Handler(Looper.getMainLooper())

    private val commands = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = when (intent.getStringExtra("do")) {
            "tap" -> gesture("tap") { x, y -> StrokeDescription(Path().apply { moveTo(x, y) }, 0, 40) }
            "stroke" -> gesture("stroke") { _, _ -> StrokeDescription(circle(0.0, 1.0), 0, 2000) }
            "live" -> live(intent.getIntExtra("ms", 33).toLong())
            "lock" -> say("lock screen: ${performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)}")
            // As a host would when someone connects while the screen is off.
            "wake" -> {
                say("wake: asked, screen on=${getSystemService(PowerManager::class.java).isInteractive}")
                startActivity(Intent(this@InputService, TestActivity::class.java).putExtra("locked", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            "pin" -> pinPad()
            else -> Unit
        }
    }

    override fun onServiceConnected() {
        registerReceiver(commands, IntentFilter("cokacremote.h0.RUN"), "android.permission.DUMP", main, RECEIVER_EXPORTED)
        say("input service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) = Unit
    override fun onInterrupt() = Unit

    override fun onDestroy() {
        runCatching { unregisterReceiver(commands) }
        super.onDestroy()
    }

    private fun padInFront() = TestActivity.inFront && rootInActiveWindow?.packageName == packageName

    /** A part of a circle on the pad, from one share of it to another. */
    private fun circle(from: Double, to: Double) = Path().apply {
        val area = TestActivity.area
        val r = minOf(area.width(), area.height()) / 2.2
        val steps = maxOf(1, ((to - from) * 200).toInt())
        for (i in 0..steps) {
            val a = 2 * PI * (from + (to - from) * i / steps)
            val x = (area.exactCenterX() + r * cos(a)).toFloat()
            val y = (area.exactCenterY() + r * sin(a)).toFloat()
            if (i == 0) moveTo(x, y) else lineTo(x, y)
        }
    }

    private fun send(stroke: StrokeDescription, done: (Boolean) -> Unit) {
        val sent = dispatchGesture(
            GestureDescription.Builder().addStroke(stroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription) = done(true)
                override fun onCancelled(g: GestureDescription) = done(false)
            },
            main,
        )
        if (!sent) done(false)
    }

    private fun gesture(name: String, make: (Float, Float) -> StrokeDescription) {
        if (!padInFront()) return say("$name: pad not in front, nothing sent")
        TestActivity.sentAt = SystemClock.uptimeMillis()
        send(make(TestActivity.area.exactCenterX(), TestActivity.area.exactCenterY())) { say("$name: ${if (it) "completed" else "CANCELLED"}") }
    }

    /** As a remote pointer would do it: where the drag goes next is known only [ms] ahead. */
    private fun live(ms: Long) {
        if (!padInFront()) return say("live: pad not in front, nothing sent")
        val parts = (3000 / ms).toInt()
        var stroke: StrokeDescription? = null
        fun part(i: Int) {
            if (!padInFront()) return say("live: pad left the front, stopped")
            val path = circle(i.toDouble() / parts, (i + 1.0) / parts)
            val more = i + 1 < parts
            val next = stroke?.continueStroke(path, 0, ms, more) ?: StrokeDescription(path, 0, ms, more)
            stroke = next
            send(next) {
                if (!it) say("live $ms ms: part $i CANCELLED") else if (more) part(i + 1) else say("live $ms ms: completed $parts parts")
            }
        }
        TestActivity.sentAt = SystemClock.uptimeMillis()
        part(0)
    }

    /**
     * Whether a key of the PIN pad can be pressed: one digit, then the delete key, never enter.
     * Some pads show the delete key only after a digit. Without one, turning the screen off
     * empties the entry. Reports lengths and names of keys, no digits.
     */
    private fun pinPad() {
        if (!getSystemService(KeyguardManager::class.java).isKeyguardLocked) return say("pin: not locked, nothing pressed")
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        fun walk(node: AccessibilityNodeInfo?) {
            node ?: return
            nodes += node
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        fun look() {
            nodes.clear()
            windows.mapNotNull { it.root }.filter { it.packageName == "com.android.systemui" }.forEach(::walk)
        }
        fun byId(id: String) = nodes.firstOrNull { it.viewIdResourceName?.endsWith("/$id") == true }
        fun bounds(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)
        // Only among the digits: "clear all" of the notifications is on the same screen.
        fun pad() = (0..9).mapNotNull { byId("key$it") }.map(::bounds).reduceOrNull { a, b -> a.apply { union(b) } } ?: Rect()
        fun others() = nodes.filter { it.isVisibleToUser && pad().contains(bounds(it)) && it.viewIdResourceName?.contains(Regex("/key[0-9]")) != true }
        fun delete() = others().firstOrNull {
            it.viewIdResourceName?.contains("delete") == true || it.contentDescription?.contains(Regex("delete|backspace|삭제|지우", RegexOption.IGNORE_CASE)) == true
        }
        fun entry() = byId("pinEntry") ?: nodes.firstOrNull { it.isPassword }
        fun length() = entry()?.let { it.refresh(); it.text?.length ?: 0 } ?: -1
        fun press(node: AccessibilityNodeInfo, then: (Boolean) -> Unit) {
            val r = bounds(node)
            send(StrokeDescription(Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }, 0, 60)) { ok -> main.postDelayed({ then(ok) }, 700) }
        }
        look()
        val one = byId("key1") ?: nodes.firstOrNull { it.isClickable && (it.text ?: it.contentDescription)?.trim() == "1" }
        val names = nodes.filter { it.isClickable }.map { it.viewIdResourceName?.substringAfter('/') ?: "unnamed" }.distinct()
        say("pin: ${nodes.size} nodes, digit key ${one != null}, delete key ${delete() != null}, entry ${entry() != null}, keys $names")
        if (one == null || entry() == null) return
        val before = length()
        press(one) { pressed ->
            look()
            val after = length()
            val key = delete()
            say("pin: touch on digit $pressed, length $before -> $after, delete key ${key != null}, other parts of the pad ${others().map { it.viewIdResourceName?.substringAfter('/') ?: "unnamed" }.distinct()}")
            if (key == null) {
                say("pin: screen turned off to empty the entry: ${performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)}")
            } else {
                press(key) { deleted -> look(); say("pin: touch on delete $deleted, length ${length()}") }
            }
        }
    }
}
