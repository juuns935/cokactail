package cokacremote.host

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import android.view.ViewConfiguration
import java.util.concurrent.ArrayBlockingQueue
import kotlin.math.roundToInt

private const val MOST_WAITING = 512
private const val MOST_SCROLL = 5000f
private const val WHEEL_RESTS_MS = 100L

/**
 * What one viewer does to the device, for as long as it is [allowed]. Runs on [handler], but for [take].
 * Nothing of it is written down anywhere.
 */
internal class Control(context: Context, private val handler: Handler, private var size: Size, private val allowed: () -> Boolean) {
    private val density = context.resources.displayMetrics.density
    private val gestures = GestureMapper(Touch(handler), size, ViewConfiguration.get(context).scaledTouchSlop, (48 * density).toInt(), SystemClock::uptimeMillis)
    private val rest = Runnable(gestures::rest)
    private val waiting = ArrayBlockingQueue<InputMessage>(MOST_WAITING)
    @Volatile private var flooded = false
    private var holds = false

    /** How many messages there were. */
    @Volatile var taken = 0L
        private set
    private var order = 0

    /** Comes from the thread of tailrtc, which must not wait. */
    fun take(bytes: ByteArray) {
        if (!allowed()) return
        val message = InputMessage.read(bytes) ?: return
        taken++
        if (message is InputMessage.Button && message.button == 0) holds = message.down
        if (message is InputMessage.Move && !holds) return // Android has no pointer that only points.
        if (waiting.offer(message)) handler.post(::work) else flooded = true
    }

    private fun work() {
        if (flooded) { // Something is lost, which may be the end of a touch.
            flooded = false
            return letGo()
        }
        // Text goes where the touch before it has put the cursor.
        if (waiting.peek().let { it is InputMessage.Key || it is InputMessage.Text } && !gestures.isDone) return handler.postDelayed(::work, 20).let { }
        val message = waiting.poll() ?: return
        if (!allowed()) return letGo()
        when (message) {
            is InputMessage.Button -> if (message.button == 0) {
                order = message.order
                if (message.down) gestures.press(spot(message.x, message.y)) else gestures.release(spot(message.x, message.y))
            }
            // The last moves before a press take another way and can come after it.
            is InputMessage.Move -> if (message.order - order > 0) gestures.move(spot(message.x, message.y))
            is InputMessage.Wheel -> {
                fun far(pixels: Float) = pixels.coerceIn(-MOST_SCROLL, MOST_SCROLL) * density
                gestures.scroll(spot(message.x, message.y), far(message.dx), far(message.dy))
                handler.removeCallbacks(rest)
                handler.postDelayed(rest, WHEEL_RESTS_MS)
            }
            is InputMessage.Key -> InputService.running?.press(message)
            is InputMessage.Text -> InputService.running?.type(message.text)
        }
    }

    /** Ends what is under way and forgets what waits. */
    fun letGo() {
        waiting.clear()
        handler.removeCallbacks(rest)
        gestures.letGo()
    }

    fun resize(to: Size) {
        size = to
        gestures.resize(to)
    }

    private fun spot(x: Int, y: Int) = Spot((x / 65535f * (size.width - 1)).roundToInt(), (y / 65535f * (size.height - 1)).roundToInt())
}
