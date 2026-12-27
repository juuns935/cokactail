package cokacremote.viewer

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.ViewStructure
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

internal data class Key(val code: Int, val scanCode: Int)

/**
 * The key to send in place of one the host would not understand, or null to pass it on.
 * Scan codes are Linux's; Chromium names a key in the page by them.
 */
internal fun replacementKey(keyCode: Int, platform: String?): Key? = when {
    keyCode != KeyEvent.KEYCODE_LANGUAGE_SWITCH && keyCode != KeyEvent.KEYCODE_KANA -> null
    // A Mac has no Korean/English key. Its host switches the input source on Caps Lock.
    platform == "macos" -> Key(KeyEvent.KEYCODE_CAPS_LOCK, 58)
    else -> Key(KeyEvent.KEYCODE_KANA, 122)
}

/** What Chrome on Android sends for "Desktop site". */
internal fun desktopUserAgent(userAgent: String): String = userAgent
    .replace(Regex("\\(Linux; Android [^)]*\\)"), "(X11; Linux x86_64)")
    .replace(Regex(" Version/[\\d.]+"), "")
    .replace(" Mobile ", " ")

/**
 * The web viewer that a host serves, kept to that host. The page does the work (sign-in,
 * picture, input, files); this adds what a page cannot do for itself on a tablet.
 * Check [isSupported] before making one.
 */
@SuppressLint("SetJavaScriptEnabled", "ViewConstructor", "RequiresFeature")
internal class HostPage(
    context: Context,
    private val url: String,
    desktop: Boolean,
    savePassword: Boolean,
    private var listener: Listener?,
) : WebView(context) {
    interface Listener {
        /** The remote screen came to the front, or left it for the sign-in or an error. */
        fun onRemoteShown(shown: Boolean)
        fun onFailed(reason: String)
        fun onCrashed()

        /** The page wants the password: [answer] with the saved one, or with null to have it typed. */
        fun onPasswordWanted(answer: (String?) -> Unit)

        /** The host accepted a password that the user typed. */
        fun onPasswordAccepted(password: String)
        fun onSavedPasswordRefused()
    }

    private val origin = originOf(url)
    private val keepsPassword = savePassword && origin.startsWith("https://")
    private val clipboard = context.getSystemService(ClipboardManager::class.java)
    private var remote = false

    /** The kind of host, such as "macos". Known once signed in. */
    var platform: String? = null
        private set

    init {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        if (desktop) settings.userAgentString = desktopUserAgent(settings.userAgentString)
        webViewClient = Client()
        setDownloadListener { link, _, contentDisposition, _, _ ->
            if (originOf(link) == origin) saveDownload(context, link, contentDisposition)
        }
        WebViewCompat.addWebMessageListener(this, "cokacAndroid", setOf(origin)) { _, message, _, isMainFrame, reply ->
            if (isMainFrame) onMessage(JSONObject(message.data.orEmpty()), reply)
        }
        val script = context.assets.open("bridge.js").bufferedReader().use { it.readText() }
        WebViewCompat.addDocumentStartJavaScript(this, "($script)($desktop, $keepsPassword)", setOf(origin))
        loadUrl(url)
    }

    private fun onMessage(message: JSONObject, reply: JavaScriptReplyProxy) {
        when (message.getString("type")) {
            "state" -> {
                platform = if (message.isNull("platform")) null else message.getString("platform")
                remote = message.getBoolean("remote")
                listener?.onRemoteShown(remote)
            }
            "clipboardWrite" -> answer(message, reply, if (copy(message.getString("text"))) "" else null)
            "clipboardRead" -> answer(message, reply, clipboardText())
            "savedPassword" -> if (keepsPassword) {
                listener?.onPasswordWanted { if (listener != null) answer(message, reply, it) }
            }
            "signedIn" -> if (keepsPassword) listener?.onPasswordAccepted(message.getString("password"))
            "savedPasswordRefused" -> if (keepsPassword) listener?.onSavedPasswordRefused()
        }
    }

    private fun answer(request: JSONObject, reply: JavaScriptReplyProxy, text: String?) =
        reply.postMessage(JSONObject().put("id", request.getInt("id")).put("text", text ?: JSONObject.NULL).toString())

    private fun copy(text: String): Boolean = try {
        clipboard.setPrimaryClip(ClipData.newPlainText(null, text))
        true
    } catch (_: RuntimeException) {
        // Android passes the clipboard between processes, about 1 MB at most.
        Toast.makeText(context, R.string.clipboard_too_large, Toast.LENGTH_LONG).show()
        false
    }

    /** What was copied in other apps stays on the tablet while the remote screen is not in front. */
    private fun clipboardText(): String? =
        if (remote && hasWindowFocus()) clipboard.primaryClip?.getItemAt(0)?.text?.toString().orEmpty() else null

    /** The tablet's password manager would offer to save the password too, even one the host refused. */
    override fun onProvideAutofillVirtualStructure(structure: ViewStructure, flags: Int) {
        if (!keepsPassword) super.onProvideAutofillVirtualStructure(structure, flags)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val key = (if (remote) replacementKey(event.keyCode, platform) else null) ?: return super.dispatchKeyEvent(event)
        return super.dispatchKeyEvent(
            KeyEvent(
                event.downTime, event.eventTime, event.action, key.code, event.repeatCount, event.metaState,
                event.deviceId, key.scanCode, event.flags, event.source,
            ),
        )
    }

    fun close(crashed: Boolean = false) {
        listener = null
        remote = false
        (parent as? ViewGroup)?.removeView(this)
        if (crashed) return destroy()
        // Leaving the page is what makes it sign out of the host; that needs a moment.
        loadUrl("about:blank")
        Handler(Looper.getMainLooper()).postDelayed(::destroy, 1_000)
    }

    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val link = request.url
            if (originOf(link.toString()) == origin) return false
            if (request.isForMainFrame && (link.scheme == "https" || link.scheme == "http")) {
                try {
                    context.startActivity(Intent(Intent.ACTION_VIEW, link))
                } catch (_: ActivityNotFoundException) {
                    // No browser: the remote screen stays as it is.
                }
            }
            return true
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) listener?.onFailed(error.description.toString())
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (request.isForMainFrame) listener?.onFailed("HTTP ${response.statusCode}")
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            handler.cancel()
            if (originOf(error.url) == origin) listener?.onFailed(context.getString(R.string.error_certificate))
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            listener?.onCrashed()
            return true
        }
    }

    companion object {
        /** False only with an Android System WebView from before 2021. */
        fun isSupported(): Boolean =
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) &&
                WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
    }
}
