package cokacremote.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class InputMessageTest {
    /** Bytes as `web/input-sender.js` writes them: B for a byte, S for 16 bits, I for 32, F for a float. */
    private fun bytes(kinds: String, vararg values: Number): ByteArray {
        val buffer = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        kinds.forEachIndexed { index, kind ->
            when (kind) {
                'B' -> buffer.put(values[index].toByte())
                'S' -> buffer.putShort(values[index].toShort())
                'I' -> buffer.putInt(values[index].toInt())
                'F' -> buffer.putFloat(values[index].toFloat())
            }
        }
        return buffer.array().copyOf(buffer.position())
    }

    private fun key(code: String, op: Int = 5, mods: Int = 0) = bytes("BBBB", op, mods, 0, code.length) + code.toByteArray()
    private fun text(text: ByteArray) = bytes("BS", 7, text.size) + text
    private fun read(message: ByteArray) = InputMessage.read(message)

    @Test fun `what a page sends is understood`() {
        assertEquals(InputMessage.Move(0, 65535, 7), read(bytes("BBSSI", 1, 0, 0, 65535, 7)))
        assertEquals(InputMessage.Button(true, 0, 1, 40000, 8), read(bytes("BBBSSI", 2, 0, 0, 1, 40000, 8)))
        assertEquals(InputMessage.Button(false, 2, 1, 2, -1), read(bytes("BBBSSI", 3, 0, 2, 1, 2, 0xffffffffL)))
        assertEquals(InputMessage.Wheel(3, 4, -1.5f, 120f), read(bytes("BBBSSFF", 4, 0, 3, 3, 4, -1.5, 120)))
        assertEquals(InputMessage.Key("ArrowUp", 1), read(key("ArrowUp", mods = 1)))
        assertEquals(InputMessage.Text("한글 a😀\n"), read(text("한글 a😀\n".toByteArray())))
    }

    @Test fun `a key that is let go does nothing, as a press is whole by itself`() = assertNull(read(key("KeyA", op = 6)))

    @Test fun `what is not exactly right is not taken`() {
        val good = listOf(
            bytes("BBSSI", 1, 0, 1, 1, 1), bytes("BBBSSI", 2, 0, 0, 1, 1, 1), bytes("BBBSSFF", 4, 0, 3, 1, 1, 1, 1),
            key("KeyA"), text("abc".toByteArray()),
        )
        for (message in good) {
            for (size in message.indices) assertNull("$size of ${message.toList()}", read(message.copyOf(size)))
            assertNull("one more than ${message.toList()}", read(message.copyOf(message.size + 1)))
        }
        for (op in listOf(0, 8, 9, 0x10, 0xff)) assertNull("$op", read(bytes("BBSSI", op, 0, 1, 1, 1)))
        assertNull(read(ByteArray(0)))
        assertNull(read("sas".toByteArray()))
        for (wrong in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            assertNull(read(bytes("BBBSSFF", 4, 0, 3, 1, 1, wrong, 0)))
            assertNull(read(bytes("BBBSSFF", 4, 0, 3, 1, 1, 0, wrong)))
        }
        assertNull("a wheel that is nowhere", read(bytes("BBBSSFF", 4, 0, 1, 1, 1, 1, 1)))
        assertNull("no UTF-8", read(text(byteArrayOf(0x61, 0xc3.toByte()))))
        assertNull("half of a pair", read(text(byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte()))))
        assertNull("too long", read(text(ByteArray(4097) { 0x61 })))
    }

    @Test fun `a text brings no control characters but new lines`() {
        assertEquals(InputMessage.Text("ab\nc"), read(text("a\u0000\u001bb\n\u007f\u0085c".toByteArray())))
        assertNull(read(text("\u0000".toByteArray())))
        assertNull(read(text(ByteArray(0))))
    }
}
