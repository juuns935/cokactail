package cokacremote.host

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

private const val MAX_HEAD = 32 * 1024
private const val MAX_DISCARD = 1024 * 1024
private const val HEAD_TIME_MS = 30_000
private val TOKEN = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")

/** Header names are in lower case. The body is read only when it is asked for. */
internal class Request(
    val method: String,
    val path: String,
    val headers: Map<String, String>,
    val peer: InetAddress,
    val length: Int,
    private val read: () -> ByteArray,
) {
    var bodyRead = length == 0
        private set

    fun body(): ByteArray = if (length == 0) ByteArray(0) else read().also { bodyRead = true }
}

internal class Response(val status: Int, val type: String, val body: ByteArray, val headers: Map<String, String> = emptyMap())

/** A request that is not answered any further. The connection ends with it. */
private class Malformed(val status: Int) : IOException()

/** Answers the requests of one connection until it ends. */
internal fun serve(input: InputStream, output: OutputStream, peer: InetAddress, answer: (Request) -> Response) {
    val source = BufferedInputStream(input)
    while (true) {
        val request = try {
            readRequest(source, output, peer) ?: return
        } catch (e: Malformed) {
            return write(output, Response(e.status, "text/plain", "Invalid HTTP request.".toByteArray()), head = false, close = true)
        }
        val response = try {
            answer(request)
        } catch (e: IOException) {
            throw e // The body did not arrive: nobody is left to answer.
        } catch (_: Exception) {
            Response(500, "application/json", """{"error":"Internal error."}""".toByteArray())
        }
        val close = !request.bodyRead || request.headers["connection"].equals("close", ignoreCase = true)
        write(output, response, request.method == "HEAD", close)
        // Closing on data that nobody has read resets the connection, and takes the answer with it.
        if (!request.bodyRead) discard(source, minOf(request.length, MAX_DISCARD))
        if (close) return
    }
}

private fun discard(input: InputStream, length: Int) {
    var left = length
    while (left > 0 && input.read() >= 0) left--
}

/** Null at the end of the connection. */
private fun readRequest(input: InputStream, output: OutputStream, peer: InetAddress): Request? {
    val lines = readHead(input) ?: return null
    val (method, target) = Regex("([A-Z]{1,16}) (/[!-~]*) HTTP/1\\.1").matchEntire(lines[0])?.destructured ?: throw Malformed(400)
    val headers = HashMap<String, String>()
    for (line in lines.drop(1)) {
        val name = line.substringBefore(':', "")
        if (!TOKEN.matches(name)) throw Malformed(400)
        // Two answers to one question could mean different things to a proxy and to us.
        if (headers.put(name.lowercase(), line.substringAfter(':').trim(' ', '\t')) != null) throw Malformed(400)
    }
    if ("transfer-encoding" in headers) throw Malformed(411)
    val length = headers["content-length"]?.let {
        if (!Regex("[0-9]{1,9}").matches(it)) throw Malformed(400)
        it.toInt()
    } ?: 0
    return Request(method, unescape(target.substringBefore('?')), headers, peer, length) {
        if (headers["expect"].equals("100-continue", ignoreCase = true)) {
            output.write("HTTP/1.1 100 \r\n\r\n".toByteArray())
            output.flush()
        }
        val body = ByteArray(length)
        var at = 0
        while (at < length) {
            val count = input.read(body, at, length - at)
            if (count < 0) throw EOFException()
            at += count
        }
        body
    }
}

private fun readHead(input: InputStream): List<String>? {
    val head = ByteArrayOutputStream()
    var ended = 0 // How much of the CR LF CR LF at the end has come.
    var started = 0L
    while (ended < 4) {
        val byte = input.read()
        if (byte < 0) return null
        if (started == 0L) started = System.nanoTime()
        if (System.nanoTime() - started > HEAD_TIME_MS * 1_000_000L) throw SocketTimeoutException()
        if (head.size() >= MAX_HEAD) throw Malformed(431)
        head.write(byte)
        ended = if (byte == (if (ended % 2 == 0) '\r' else '\n').code) ended + 1 else if (byte == '\r'.code) 1 else 0
    }
    return String(head.toByteArray(), Charsets.ISO_8859_1).dropLast(4).split("\r\n")
}

private fun unescape(path: String): String {
    val bytes = ByteArrayOutputStream()
    var at = 0
    while (at < path.length) {
        if (path[at] == '%') {
            val hex = path.drop(at + 1).take(2)
            if (!Regex("[0-9A-Fa-f]{2}").matches(hex)) throw Malformed(400)
            bytes.write(hex.toInt(16))
            at += 3
        } else {
            bytes.write(path[at++].code)
        }
    }
    val text = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
    } catch (_: CharacterCodingException) {
        throw Malformed(400)
    }
    if (text.any { it.isISOControl() }) throw Malformed(400)
    return text
}

private fun write(output: OutputStream, response: Response, head: Boolean, close: Boolean) {
    val lines = mutableListOf(
        "HTTP/1.1 ${response.status} ",
        "content-type: ${response.type}",
        "content-length: ${response.body.size}",
        "cache-control: no-store",
        "x-frame-options: DENY",
        "x-content-type-options: nosniff",
    )
    response.headers.mapTo(lines) { (name, value) -> "$name: $value" }
    if (close) lines += "connection: close"
    output.write((lines.joinToString("\r\n") + "\r\n\r\n").toByteArray() + if (head) ByteArray(0) else response.body)
    output.flush()
}
