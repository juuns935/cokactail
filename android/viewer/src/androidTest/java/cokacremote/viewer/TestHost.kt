package cokacremote.viewer

import android.content.res.AssetManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import cokacremote.host.issue
import cokacremote.host.makeAuthority
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.security.auth.x500.X500Principal
import kotlin.concurrent.thread

/**
 * Stands in for a host: serves the repository's web viewer from the test's assets. The page signs
 * in only over https; for that the hosts share a certificate, which nobody trusts.
 */
class TestHost(private val assets: AssetManager, https: Boolean = false) : Closeable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val url = "${if (https) "https" else "http"}://localhost:${server.localPort}/"

    /** How long it lets one wait for its certificate. */
    @Volatile var delayMs = 0L

    /** Whose certificate it shows, if any. */
    @Volatile var tls: SSLContext? = if (https) certified else null

    /** The answer to /api/status: a host that waits for its password, or a signed-in one. */
    @Volatile var platform: String? = null
    @Volatile var koreanEnglishKey = false

    /** The one password that signs in. */
    @Volatile var password = "correct horse"

    /** Where to send a browser that asks for the page, if anywhere. */
    @Volatile var redirect: String? = null

    /** Every password that arrived. */
    val signIns = CopyOnWriteArrayList<String>()

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: IOException) { return@thread }
                thread(isDaemon = true) { try { secured(socket).use(::answer) } catch (_: IOException) { } }
            }
        }
    }

    override fun close() = server.close()

    private fun secured(socket: Socket): Socket {
        Thread.sleep(delayMs)
        val sockets = tls?.socketFactory ?: return socket
        return (sockets.createSocket(socket, "localhost", socket.port, true) as SSLSocket).apply { useClientMode = false }
    }

    private fun answer(socket: Socket) {
        // One character for each byte: a body is as long as its header says, in bytes.
        val request = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        val path = request.readLine()?.split(' ')?.getOrNull(1)?.substringBefore('?') ?: return
        val headers = generateSequence { request.readLine() }.takeWhile { it.isNotEmpty() }.toList()
        val file = if (path == "/") "index.html" else path.drop(1)
        when {
            path == "/" && redirect != null -> socket.reply(302, "text/plain", ByteArray(0), "Location: $redirect")
            // Keeps from the app that it is there: what the app put into the page never gets to say so.
            path == "/silent.html" -> socket.reply(200, "text/html", "<script>addEventListener('DOMContentLoaded', (e) => e.stopImmediatePropagation(), true)</script>Password?".toByteArray())
            path == "/api/auth/password" -> {
                val length = headers.first { it.startsWith("Content-Length:", true) }.substringAfter(':').trim().toInt()
                val body = CharArray(length).also { var at = 0; while (at < length) at += request.read(it, at, length - at) }
                val typed = String(body).toByteArray(Charsets.ISO_8859_1).decodeToString()
                signIns += typed
                if (typed == password) socket.reply(200, "application/json", """{"session":"$SESSION"}""".toByteArray())
                else socket.reply(401, "application/json", """{"code":"password-invalid"}""".toByteArray())
            }
            path == "/api/status" && platform == null && headers.none { it.endsWith(SESSION) } ->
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
        private val SESSION = "ab".repeat(32)

        /** Made once: a new key takes the place of the one that a host still uses. */
        val certified: SSLContext by lazy {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").run {
                initialize(
                    KeyGenParameterSpec.Builder("test host", KeyProperties.PURPOSE_SIGN)
                        .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                        .setCertificateSubject(X500Principal("CN=localhost"))
                        .build(),
                )
                generateKeyPair()
            }
            val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, null) }
            SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
        }

        private val TYPES = mapOf(
            "html" to "text/html; charset=utf-8", "js" to "text/javascript", "css" to "text/css",
            "svg" to "image/svg+xml", "json" to "application/json", "webmanifest" to "application/manifest+json",
        )
    }
}

/** An authority as CokacRemote Host makes it for itself. */
class TestAuthority {
    private val signer = newPair()
    private val server = newPair()

    /** The root, which has the fingerprint, comes last. */
    val chain = makeAuthority(listOf("localhost", "127.0.0.1"), newPair(), signer.public, Instant.now())

    /** A certificate from it, another one each time, as after a renewal. */
    fun tls(name: String = "localhost"): SSLContext {
        val certificate = issue(listOf(name), server.public, chain[0], signer.private, Instant.now())
        val keys = KeyStore.getInstance("PKCS12").apply {
            load(null)
            setKeyEntry("server", server.private, CharArray(0), (listOf(certificate) + chain).toTypedArray())
        }
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, CharArray(0)) }
        return SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
    }

    private fun newPair() = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
}
