package cokacremote.host

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.content.Intent
import android.graphics.Path
import android.os.Handler
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * Touches and types for a viewer. It is there while the user has it switched on in Android's
 * accessibility settings. Whether a viewer may use it is not decided here, but by [Viewing].
 */
class InputService : AccessibilityService() {
    override fun onServiceConnected() {
        running = this
        HostService.controlChanged()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        running = null
        HostService.controlChanged()
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    private var pressed = false

    /** Goes where the cursor is, or nowhere. */
    internal fun type(text: String) {
        val editor = inputMethod?.currentInputConnection ?: return
        // A key takes a longer way through the other app, where the text would overtake it. An answer means that
        // the key is ahead. ponytail: waits up to two seconds for an app that hangs, and the picture with it.
        if (pressed) editor.getCursorCapsMode(0)
        pressed = false
        editor.commitText(text, 1, null)
    }

    /** Presses a key and lets go of it, so that none can stay down. */
    internal fun press(key: InputMessage.Key) {
        actions[key.code]?.let { return performGlobalAction(it).let { } }
        val code = keys[key.code] ?: return
        val editor = inputMethod?.currentInputConnection
            ?: return moves[code]?.let(::performGlobalAction).let { } // Without a cursor the arrows go from one thing to the next.
        fun has(bits: Int, meta: Int) = if (key.modifiers and bits != 0) meta else 0
        // What is Command on a Mac is Control on Android.
        val meta = has(1, KeyEvent.META_SHIFT_ON) or has(2 or 8, KeyEvent.META_CTRL_ON) or has(4, KeyEvent.META_ALT_ON) or has(16, KeyEvent.META_CAPS_LOCK_ON)
        val now = SystemClock.uptimeMillis()
        pressed = true
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            editor.sendKeyEvent(
                KeyEvent(
                    now, now, action, code, 0, KeyEvent.normalizeMetaState(meta), KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
                    KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE,
                ),
            )
        }
    }

    internal companion object {
        @Volatile var running: InputService? = null
            private set

        private val actions = mapOf(
            "Escape" to GLOBAL_ACTION_BACK, "BrowserBack" to GLOBAL_ACTION_BACK, "BrowserHome" to GLOBAL_ACTION_HOME, "AppSwitch" to GLOBAL_ACTION_RECENTS,
        )

        private val moves = mapOf(
            KeyEvent.KEYCODE_DPAD_UP to GLOBAL_ACTION_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN to GLOBAL_ACTION_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT to GLOBAL_ACTION_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT to GLOBAL_ACTION_DPAD_RIGHT,
            KeyEvent.KEYCODE_ENTER to GLOBAL_ACTION_DPAD_CENTER,
        )

        private val keys = mapOf(
            "Enter" to KeyEvent.KEYCODE_ENTER, "NumpadEnter" to KeyEvent.KEYCODE_ENTER, "Tab" to KeyEvent.KEYCODE_TAB, "Space" to KeyEvent.KEYCODE_SPACE,
            "Backspace" to KeyEvent.KEYCODE_DEL, "Delete" to KeyEvent.KEYCODE_FORWARD_DEL,
            "ArrowUp" to KeyEvent.KEYCODE_DPAD_UP, "ArrowDown" to KeyEvent.KEYCODE_DPAD_DOWN,
            "ArrowLeft" to KeyEvent.KEYCODE_DPAD_LEFT, "ArrowRight" to KeyEvent.KEYCODE_DPAD_RIGHT,
            "Home" to KeyEvent.KEYCODE_MOVE_HOME, "End" to KeyEvent.KEYCODE_MOVE_END,
            "PageUp" to KeyEvent.KEYCODE_PAGE_UP, "PageDown" to KeyEvent.KEYCODE_PAGE_DOWN,
            "Minus" to KeyEvent.KEYCODE_MINUS, "Equal" to KeyEvent.KEYCODE_EQUALS, "Backquote" to KeyEvent.KEYCODE_GRAVE,
            "BracketLeft" to KeyEvent.KEYCODE_LEFT_BRACKET, "BracketRight" to KeyEvent.KEYCODE_RIGHT_BRACKET, "Backslash" to KeyEvent.KEYCODE_BACKSLASH,
            "Semicolon" to KeyEvent.KEYCODE_SEMICOLON, "Quote" to KeyEvent.KEYCODE_APOSTROPHE,
            "Comma" to KeyEvent.KEYCODE_COMMA, "Period" to KeyEvent.KEYCODE_PERIOD, "Slash" to KeyEvent.KEYCODE_SLASH,
        ) + ('A'..'Z').associate { "Key$it" to KeyEvent.KEYCODE_A + (it - 'A') } + ('0'..'9').associate { "Digit$it" to KeyEvent.KEYCODE_0 + (it - '0') }
    }
}

/** The one finger that Android moves for this app, if it lets it. */
internal class Touch(private val handler: Handler) : Finger {
    private var last: StrokeDescription? = null

    override fun play(stroke: Stroke, done: (Boolean) -> Unit) {
        val way = path(stroke.way)
        val next = if (stroke.first) StrokeDescription(way, stroke.wait, stroke.ms, true) else last!!.continueStroke(way, 0, stroke.ms, !stroke.last)
        last = next
        val sent = InputService.running?.dispatchGesture(
            GestureDescription.Builder().addStroke(next).build(),
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gesture: GestureDescription) = done(true)
                override fun onCancelled(gesture: GestureDescription) = done(false)
            },
            handler,
        )
        if (sent != true) handler.post { done(false) }
    }

    override fun cancel() {
        // Goes on from a finger that was never there. Android then takes the one away that is, and plays nothing.
        val nowhere = path(listOf(Spot(0, 0)))
        val stray = StrokeDescription(nowhere, 0, 1, true).continueStroke(nowhere, 0, 1, false)
        InputService.running?.dispatchGesture(GestureDescription.Builder().addStroke(stray).build(), null, null)
    }

    private fun path(way: List<Spot>) = Path().apply {
        way.forEachIndexed { index, spot -> if (index == 0) moveTo(spot.x.toFloat(), spot.y.toFloat()) else lineTo(spot.x.toFloat(), spot.y.toFloat()) }
    }
}
