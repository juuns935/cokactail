package cokacremote.viewer

import android.content.res.AssetManager
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** Stands in for a host: serves the repository's web viewer from the test's assets. */
class TestHost(private val assets: AssetManager) : Closeable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val url = "http://localhost:${server.localPort}/"

    /** The answer to /api/status: a host that waits for its password, or a signed-in one. */
    @Volatile var platform: String? = null
    @Volatile var koreanEnglishKey = false

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: IOException) { return@thread }
                thread(isDaemon = true) { try { socket.use(::answer) } catch (_: IOException) { } }
            }
        }
    }

    override fun close() = server.close()

    private fun answer(socket: Socket) {
        val request = socket.getInputStream().bufferedReader()
        val path = request.readLine()?.split(' ')?.getOrNull(1)?.substringBefore('?') ?: return
        val headers = generateSequence { request.readLine() }.takeWhile { it.isNotEmpty() }.toList()
        val file = if (path == "/") "index.html" else path.drop(1)
        when {
            path == "/api/status" && platform == null ->
                socket.reply(401, "application/json", """{"code":"password-required","error":"Password required"}""".toByteArray())
            path == "/api/status" ->
                socket.reply(200, "application/json", """{"platform":"$platform","koreanEnglishKey":$koreanEnglishKey}""".toByteArray())
            path == "/api/files/download" && headers.none { it.startsWith("Cookie:", true) && "grant=yes" in it } ->
                socket.reply(401, "application/json", "{}".toByteArray())
            path == "/api/files/download" -> socket.reply(
                200, "application/octet-stream", FILE.toByteArray(),
                "Content-Disposition: attachment; filename=\"__.txt\"; filename*=UTF-8''%EC%8B%9C%ED%97%98.txt",
            )
            else -> {
                val body = try { assets.open(file).use { it.readBytes() } } catch (_: IOException) { null }
                if (body == null) socket.reply(404, "text/plain", ByteArray(0))
                else socket.reply(200, TYPES[file.substringAfterLast('.')] ?: "application/octet-stream", body,
                    "Set-Cookie: grant=yes; Path=/api/files/download; HttpOnly; SameSite=Strict")
            }
        }
    }

    private fun Socket.reply(status: Int, type: String, body: ByteArray, vararg more: String) {
        val head = listOf("HTTP/1.1 $status Test", "Content-Type: $type", "Content-Length: ${body.size}", "Connection: close") + more
        getOutputStream().run {
            write((head.joinToString("\r\n") + "\r\n\r\n").toByteArray())
            write(body)
            flush()
        }
    }

    companion object {
        const val FILE = "from the host"
        private val TYPES = mapOf(
            "html" to "text/html; charset=utf-8", "js" to "text/javascript", "css" to "text/css",
            "svg" to "image/svg+xml", "json" to "application/json", "webmanifest" to "application/manifest+json",
        )
    }
}
