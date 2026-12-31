package cokacremote.host

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException

private const val LONGEST_TEXT = 4096

/**
 * What the viewer does, as `web/input-sender.js` writes it. Places are shares of the picture, from
 * 0 to 65535. The numbers say in which order things were done, as moves can come late.
 */
internal sealed interface InputMessage {
    data class Move(val x: Int, val y: Int, val order: Int) : InputMessage
    data class Button(val down: Boolean, val button: Int, val x: Int, val y: Int, val order: Int) : InputMessage
    data class Wheel(val x: Int, val y: Int, val dx: Float, val dy: Float) : InputMessage

    /** A key that was pressed, by its place on the keyboard: "KeyA" is one. */
    data class Key(val code: String, val modifiers: Int) : InputMessage
    data class Text(val text: String) : InputMessage

    companion object {
        /** Null for all that this host does not do, and for all that is not exactly as it should be. */
        fun read(message: ByteArray): InputMessage? {
            if (message.isEmpty()) return null
            val from = ByteBuffer.wrap(message).order(ByteOrder.LITTLE_ENDIAN)
            fun byte() = from.get().toInt() and 0xff
            fun share() = from.short.toInt() and 0xffff
            return when (val kind = byte()) {
                1 -> if (message.size != 10) null else {
                    byte()
                    Move(share(), share(), from.int)
                }
                2, 3 -> if (message.size != 11) null else {
                    byte()
                    Button(kind == 2, byte(), share(), share(), from.int)
                }
                4 -> if (message.size != 15) null else {
                    byte()
                    val isWhole = byte() and 3 == 3 // In pixels, and with the place.
                    Wheel(share(), share(), from.float, from.float).takeIf { isWhole && it.dx.isFinite() && it.dy.isFinite() }
                }
                5 -> if (message.size < 5) null else {
                    val modifiers = byte()
                    byte()
                    if (byte() != from.remaining()) null else Key(String(message, 4, from.remaining(), Charsets.US_ASCII), modifiers)
                }
                7 -> if (message.size < 4) null else {
                    if (share() != from.remaining() || from.remaining() > LONGEST_TEXT) null else text(from)
                }
                else -> null
            }
        }

        private fun text(from: ByteBuffer): Text? = try {
            Charsets.UTF_8.newDecoder().decode(from).filter { it == '\n' || !it.isISOControl() }.ifEmpty { null }?.let { Text("$it") }
        } catch (_: CharacterCodingException) {
            null
        }
    }
}
