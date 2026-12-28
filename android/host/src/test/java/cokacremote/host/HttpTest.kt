package cokacremote.host

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.net.InetAddress

class HttpTest {
    private val asked = mutableListOf<String>()

    private fun talk(sent: String, answer: (Request) -> Response = { Response(200, "text/plain", "ok".toByteArray()) }): String {
        asked.clear()
        val out = ByteArrayOutputStream()
        serve(ByteArrayInputStream(sent.toByteArray(Charsets.ISO_8859_1)), out, InetAddress.getByName("100.64.0.9")) {
            asked += "${it.method} ${it.path}"
            answer(it)
        }
        return out.toString("ISO-8859-1")
    }

    private fun get(target: String = "/", more: String = "") = "GET $target HTTP/1.1\r\nHost: a\r\n$more\r\n"
    private fun status(reply: String) = reply.substringAfter(' ').substringBefore(' ')

    @Test fun `one connection carries several requests`() {
        val reply = talk(get("/a") + get("/b?x=1"))
        assertEquals(listOf("GET /a", "GET /b"), asked)
        assertEquals(2, Regex("HTTP/1.1 200").findAll(reply).count())
        assertTrue(reply.contains("content-length: 2\r\n"))
    }

    @Test fun `a client can end the connection itself`() {
        assertTrue(talk(get("/a", "Connection: close\r\n") + get("/b")).contains("connection: close"))
        assertEquals(listOf("GET /a"), asked)
    }

    @Test fun `every answer tells the browser not to keep, frame or guess it`() {
        val reply = talk(get())
        for (line in listOf("cache-control: no-store", "x-frame-options: DENY", "x-content-type-options: nosniff"))
            assertTrue(line, reply.contains("\r\n$line\r\n"))
    }

    @Test fun `a body is read as long as its header says`() {
        var got = ByteArray(0)
        talk("POST /x HTTP/1.1\r\nHost: a\r\nContent-Length: 3\r\n\r\nabc" + get("/next")) {
            if (it.method == "POST") got = it.body()
            Response(200, "text/plain", ByteArray(0))
        }
        assertArrayEquals("abc".toByteArray(), got)
        assertEquals(listOf("POST /x", "GET /next"), asked)
    }

    @Test fun `a body that was refused unread ends the connection`() {
        val reply = talk("POST /x HTTP/1.1\r\nHost: a\r\nContent-Length: 3\r\n\r\nabc" + get("/next"))
        assertEquals(listOf("POST /x"), asked)
        assertTrue(reply.contains("connection: close"))
    }

    @Test fun `a body that ends early reaches nobody`() {
        var finished = false
        assertThrows(EOFException::class.java) {
            talk("POST /x HTTP/1.1\r\nHost: a\r\nContent-Length: 9\r\n\r\nabc") { it.body(); finished = true; Response(200, "", ByteArray(0)) }
        }
        assertFalse(finished)
    }

    @Test fun `the head of a request is answered without its body`() {
        val reply = talk("HEAD / HTTP/1.1\r\nHost: a\r\n\r\n")
        assertTrue(reply.contains("content-length: 2"))
        assertTrue(reply.endsWith("\r\n\r\n"))
    }

    @Test fun `an escaped path is the path`() {
        talk(get("/%61pi/status") + get("/%EA%B0%80"))
        assertEquals(listOf("GET /api/status", "GET /가"), asked)
    }

    @Test fun `what is not a plain request is refused and ends the connection`() {
        val bad = mapOf(
            "GARBAGE\r\n\r\n" to "400",
            "GET http://a/ HTTP/1.1\r\nHost: a\r\n\r\n" to "400",
            "GET / HTTP/2\r\nHost: a\r\n\r\n" to "400",
            get("/%zz") to "400",
            get("/%00") to "400",
            get("/a b") to "400",
            get(more = "Host: b\r\n") to "400",
            get(more = "Origin: x\r\nOrigin: y\r\n") to "400",
            get(more = " folded\r\n") to "400",
            get(more = "Bad Name: x\r\n") to "400",
            get(more = "No-Colon\r\n") to "400",
            get(more = "Content-Length: 1\r\nContent-Length: 2\r\n") to "400",
            get(more = "Content-Length: -1\r\n") to "400",
            get(more = "Content-Length: 99999999999\r\n") to "400",
            get(more = "Transfer-Encoding: chunked\r\n") to "411",
            get(more = "X: ${"y".repeat(33000)}\r\n") to "431",
        )
        for ((sent, wanted) in bad) {
            val reply = talk(sent + get("/next"))
            assertEquals(sent.take(60), wanted, status(reply))
            assertEquals(sent.take(60), emptyList<String>(), asked)
        }
    }

    @Test fun `a client that waits for leave to send its body gets it only when the body is wanted`() {
        val post = "POST /x HTTP/1.1\r\nHost: a\r\nExpect: 100-continue\r\nContent-Length: 1\r\n\r\nz"
        assertTrue(talk(post) { it.body(); Response(200, "", ByteArray(0)) }.startsWith("HTTP/1.1 100 "))
        assertFalse(talk(post).contains(" 100 "))
    }

    @Test fun `a mistake of ours is a server error and tells nothing`() {
        val reply = talk(get()) { error("secret detail") }
        assertEquals("500", status(reply))
        assertFalse(reply.contains("secret"))
    }
}
