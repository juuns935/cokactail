package cokacremote.host

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.Closeable
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketImpl
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

private const val MAX_CONNECTIONS = 64
private const val IDLE_MS = 30_000

/**
 * HTTPS on the interface of Tailscale and on no other; it throws if that cannot be had. Only
 * IPv4: a sign-in belongs to the address it came from, and a browser that knows both kinds of
 * address of this device could change between them.
 */
internal class HostServer(link: Link, private val tls: () -> SSLContext, private val answer: (Request) -> Response) : Closeable {
    private val listener = Native.listen(link.name, link.v4.hostAddress!!, PORT).let {
        if (it < 0) throw IOException("${link.name}: ${Os.strerror(-it)}")
        ParcelFileDescriptor.adoptFd(it)
    }
    private val open = ConcurrentHashMap.newKeySet<Accepted>()
    @Volatile private var closed = false

    init {
        thread(name = "accept", isDaemon = true) {
            while (!closed) {
                try {
                    val from = InetSocketAddress(0)
                    take(Accepted(Os.accept(listener.fileDescriptor, from), from))
                } catch (_: Exception) {
                    // An ErrnoException, or a SocketException when it was closed meanwhile.
                    if (!closed) Thread.sleep(100) // Out of descriptors, for one: do not spin.
                }
            }
        }
    }

    private fun take(socket: Accepted) {
        if (open.size >= MAX_CONNECTIONS) return socket.close()
        open += socket
        if (closed) socket.end() // close() may have gone through the open ones just before.
        thread(name = "request", isDaemon = true) {
            try {
                val secure = tls().socketFactory.createSocket(socket, socket.inetAddress.hostAddress, socket.port, true) as SSLSocket
                secure.use {
                    it.useClientMode = false
                    it.startHandshake()
                    serve(it.inputStream, it.outputStream, socket.inetAddress, answer)
                }
            } catch (_: Exception) {
                // The other side went away, or never spoke TLS. No request may take the app down.
            } finally {
                socket.close()
                open -= socket
            }
        }
    }

    override fun close() {
        closed = true
        // Closing alone does not wake up a thread that waits in accept or read.
        shutDown(listener.fileDescriptor)
        listener.close()
        open.forEach { it.end() }
    }
}

/** A connection that was accepted without Java's ServerSocket, which cannot be tied to an interface. */
private class Accepted(private val descriptor: FileDescriptor, from: InetSocketAddress) : Socket(Descriptor(descriptor, from)) {
    private val peer = from.address
    private val peerPort = from.port
    private var ended = false

    override fun isConnected() = true
    override fun getInetAddress(): InetAddress = peer
    override fun getPort() = peerPort

    // Android's TLS either reads the descriptor itself, for as long as this says, or reads this stream.
    override fun getSoTimeout() = IDLE_MS
    override fun getInputStream() = object : FileInputStream(descriptor) {
        override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
            val wait = StructPollfd().apply { fd = descriptor; events = OsConstants.POLLIN.toShort() }
            if (Os.poll(arrayOf(wait), IDLE_MS) == 0) throw SocketTimeoutException()
            return super.read(bytes, offset, count)
        }
    }

    override fun getOutputStream() = FileOutputStream(descriptor)
    @Synchronized override fun isClosed() = ended

    @Synchronized override fun close() {
        if (ended) return
        ended = true
        Os.close(descriptor)
    }

    /** Makes the thread that has this connection stop; that one closes it. */
    @Synchronized fun end() {
        if (!ended) shutDown(descriptor)
    }
}

private fun shutDown(descriptor: FileDescriptor) = try {
    Os.shutdown(descriptor, OsConstants.SHUT_RDWR)
} catch (_: ErrnoException) {
    // The other side was faster.
}

/** Android's TLS takes the descriptor out of this and reads and writes it by itself. */
private class Descriptor(from: FileDescriptor, peer: InetSocketAddress) : SocketImpl() {
    init {
        fd = from
        address = peer.address
        port = peer.port
    }

    override fun create(stream: Boolean) = Unit
    override fun close() = Unit
    override fun setOption(option: Int, value: Any?) = Unit
    override fun getOption(option: Int): Any = 0
    override fun available() = 0
    override fun connect(host: String?, port: Int) = unused()
    override fun connect(address: InetAddress?, port: Int) = unused()
    override fun connect(address: SocketAddress?, timeout: Int) = unused()
    override fun bind(host: InetAddress?, port: Int) = unused()
    override fun listen(backlog: Int) = unused()
    override fun accept(s: SocketImpl?) = unused()
    override fun getInputStream() = unused()
    override fun getOutputStream() = unused()
    override fun sendUrgentData(data: Int) = unused()

    private fun unused(): Nothing = throw UnsupportedOperationException()
}
