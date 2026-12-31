package cokacremote.host

import java.io.Closeable
import java.nio.ByteBuffer

/** The C code of the repository, through `cpp/jni.cpp`. */
internal object Native {
    init {
        System.loadLibrary("cokachost")
    }

    /** Called on a thread of tailrtc, which must not wait: hand the event over and return. */
    interface Listener {
        fun onEvent(event: Int, value: Int)

        /** What the page sent, whatever it is. */
        fun onInput(message: ByteArray)
    }

    const val CONNECTED = 0
    const val DISCONNECTED = 1
    const val KEY_FRAME = 2
    const val BITRATE = 3
    const val CHANNEL_OPEN = 4

    /** A TCP socket that is reached through this network interface only, or the negative errno. */
    external fun listen(network: String, address: String, port: Int): Int

    /** What is kept in place of the password, or null if its length is not allowed. */
    external fun hashPassword(password: ByteArray): String?

    external fun authOpen(): Long
    external fun authReplace(auth: Long, record: String?)
    external fun authLive(auth: Long, grant: Long): Boolean
    external fun authRoute(auth: Long, peer: String, method: String, path: String, session: String?, body: ByteArray): AuthReply

    external fun rtcOpen(listener: Listener, v4: String, v6: String, h265: Boolean, maxDeltaBytes: Int, maxBitrate: Int): Long
    external fun rtcAnswer(rtc: Long, offer: String, again: Boolean): String
    external fun rtcLimitBitrate(rtc: Long, maxBitrate: Int)
    external fun rtcFit(rtc: Long, width: Int, height: Int, fps: Int, h265Level: Int, maxWidth: Int, maxHeight: Int): Long
    external fun rtcVideo(rtc: Long, frame: ByteBuffer, offset: Int, size: Int, timeUs: Long, h265: Boolean, key: Boolean): Int
    external fun rtcAudio(rtc: Long, pcm: ShortArray, frames: Int, timeNs: Long)
    external fun rtcText(rtc: Long, message: String)
    external fun rtcStats(rtc: Long): LongArray
    external fun rtcClose(rtc: Long)
}

/** The remote password and who has signed in with it: the same code as on a Mac or Windows. */
internal object Password : Auth {
    // Never freed: a request may still be asking.
    private val auth = Native.authOpen()

    /** Ends every sign-in. Without a record nobody can sign in. */
    fun replace(record: String?) = Native.authReplace(auth, record)

    override fun route(peer: String, method: String, path: String, session: String?, body: ByteArray): AuthReply =
        Native.authRoute(auth, peer, method, path, session, body)

    override fun live(grant: Long): Boolean = Native.authLive(auth, grant)
}

/**
 * One WebRTC session, tied to the interface of Tailscale or not opened at all. Used on one thread,
 * but for [audio], whose thread has to end before [close].
 */
internal class Rtc(listener: Native.Listener, link: Link, h265: Boolean, maxDeltaBytes: Int, maxBitrate: Int) : Closeable {
    private val handle = Native.rtcOpen(listener, link.v4.hostAddress!!, link.v6.hostAddress!!, h265, maxDeltaBytes, maxBitrate)

    class Stats(values: LongArray) {
        val h265 = values[0] == 1L
        val h264Profile = values[1].toInt()
        val sound = values[2] == 1L
        val frames = values[3]
        val soundPackets = values[4]

        /** What the viewer says about the picture, about once a second. */
        val reports = values[5]
    }

    val stats get() = Stats(Native.rtcStats(handle))

    fun answer(offer: String, again: Boolean = false) = Native.rtcAnswer(handle, offer, again)
    fun limitBitrate(max: Int) = Native.rtcLimitBitrate(handle, max)

    /** The largest size of these proportions that the viewer's decoder takes. */
    fun fit(size: Size, fps: Int, h265Level: Int, most: Size): Size =
        Native.rtcFit(handle, size.width, size.height, fps, h265Level, most.width, most.height).let { Size((it shr 32).toInt(), it.toInt()) }

    /** 0 asks for a key frame, less means that the frame was dropped. */
    fun video(frame: ByteBuffer, offset: Int, size: Int, timeUs: Long, h265: Boolean, key: Boolean) =
        Native.rtcVideo(handle, frame, offset, size, timeUs, h265, key)

    fun audio(pcm: ShortArray, frames: Int, timeNs: Long) = Native.rtcAudio(handle, pcm, frames, timeNs)
    fun text(message: String) = Native.rtcText(handle, message)
    override fun close() = Native.rtcClose(handle)
}

internal data class Size(val width: Int, val height: Int)
