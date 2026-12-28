package cokacremote.viewer

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import android.webkit.CookieManager
import android.widget.Toast
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLDecoder
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread

/** The name the host gives the file. It is only a name: a path in it is dropped. */
internal fun downloadName(contentDisposition: String?): String {
    val encoded = Regex("filename\\*=UTF-8''([^;]+)", RegexOption.IGNORE_CASE)
        .find(contentDisposition.orEmpty())?.groupValues?.get(1).orEmpty()
    // URLDecoder is for form data, where a plus sign means a space.
    val name = runCatching { URLDecoder.decode(encoded.replace("+", "%2B"), "UTF-8") }.getOrDefault("")
    return name.substringAfterLast('/').takeUnless { it.isBlank() || it == "." || it == ".." } ?: "download"
}

/**
 * Saves a file of the host to the Downloads folder. The host lets a download through by a
 * cookie that is good for 30 seconds, so it starts here at once instead of being queued with
 * the system's DownloadManager.
 */
// ponytail: runs only while the app does; a foreground service if large files get cut off.
internal fun saveDownload(context: Context, url: String, contentDisposition: String?, authority: List<X509Certificate>?) {
    val app = context.applicationContext
    val name = downloadName(contentDisposition)
    val cookie = CookieManager.getInstance().getCookie(url)
    fun say(text: Int) = app.mainExecutor.execute {
        Toast.makeText(app, app.getString(text, name), Toast.LENGTH_LONG).show()
    }
    say(R.string.download_started)
    thread {
        try {
            download(app, url, cookie, name, authority)
            say(R.string.download_done)
        } catch (_: Exception) {
            // Not only IOException: the media store throws others, for one when it runs out
            // of numbers to put after a name. Uncaught, it would take the session down.
            say(R.string.download_failed)
        }
    }
}

private fun download(context: Context, url: String, cookie: String?, name: String, authority: List<X509Certificate>?) {
    val connection = URI(url).toURL().openConnection() as HttpURLConnection
    if (authority != null) (connection as HttpsURLConnection).sslSocketFactory = socketsFor(authority)
    connection.instanceFollowRedirects = false
    connection.connectTimeout = 15_000
    connection.readTimeout = 30_000
    if (cookie != null) connection.setRequestProperty("Cookie", cookie)
    try {
        if (connection.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${connection.responseCode}")
        val resolver = context.contentResolver
        val pending = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val file = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, pending) ?: throw IOException("No file")
        try {
            val output = resolver.openOutputStream(file) ?: throw IOException("No file")
            output.use { connection.inputStream.copyTo(it) }
            resolver.update(file, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(file, null, null)
            throw e
        }
    } finally {
        connection.disconnect()
    }
}
