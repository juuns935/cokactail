package cokacremote.host

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Process
import java.io.Closeable
import kotlin.concurrent.thread

private const val RATE = 48_000
private const val FRAMES = 960

/**
 * What apps play, never the microphone. Android gives out only media, games and what an app did not
 * describe, and leaves out apps that do not allow it. The permission to record has to be granted.
 */
@SuppressLint("MissingPermission")
internal class AudioCapture(projection: MediaProjection, private val onSound: (pcm: ShortArray, frames: Int, timeNs: Long) -> Unit) : Closeable {
    private val record = AudioRecord.Builder()
        .setAudioFormat(
            AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build(),
        )
        .setBufferSizeInBytes(FRAMES * 4 * 4)
        .setAudioPlaybackCaptureConfig(
            AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build(),
        )
        .build()

    @Volatile private var closed = false

    private val reader = thread(name = "sound", isDaemon = true) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val pcm = ShortArray(FRAMES * 2)
        try {
            record.startRecording()
        } catch (_: IllegalStateException) {
            return@thread // Another app has the sound. The picture goes on without it.
        }
        while (!closed) {
            val count = record.read(pcm, 0, pcm.size)
            if (count <= 0) break
            // ponytail: the time it was read, less its length. AudioRecord.getTimestamp() if sound and picture drift apart.
            onSound(pcm, count / 2, System.nanoTime() - count / 2 * 1_000_000_000L / RATE)
        }
    }

    override fun close() {
        closed = true
        try {
            record.stop() // Wakes up the read.
        } catch (_: IllegalStateException) {
            // It never started.
        }
        reader.join()
        record.release()
    }
}
