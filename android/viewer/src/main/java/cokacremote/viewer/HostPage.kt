package cokacremote.viewer

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.net.http.SslCertificate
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
import java.net.URI
import java.time.Instant
import java.util.Locale

internal data class Key(val code: Int, val scanCode: Int)

private val KOREAN_ENGLISH = Key(KeyEvent.KEYCODE_KANA, 122)

/**
 * The key to send in place of one the host would not understand, or null to pass it on.
 * Scan codes are Linux's; Chromium names a key in the page by them.
 * [koreanEnglishKey]: a Mac that switches between Korean and English on that key.
 */
internal fun replacementKey(keyCode: Int, platform: String?, koreanEnglishKey: Boolean, koreanTablet: Boolean): Key? = when (keyCode) {
    // Korean keyboards have the Korean/English key in its place. Windows makes that key out of it itself.
    KeyEvent.KEYCODE_ALT_RIGHT -> if (koreanEnglishKey && koreanTablet) KOREAN_ENGLISH else null
    // Another Mac has no such key, but can switch on Caps Lock.
    KeyEvent.KEYCODE_LANGUAGE_SWITCH, KeyEvent.KEYCODE_KANA ->
        if (platform == "macos" && !koreanEnglishKey) Key(KeyEvent.KEYCODE_CAPS_LOCK, 58) else KOREAN_ENGLISH
    else -> null
}

internal fun withoutRightAlt(metaState: Int): Int {
    val others = metaState and KeyEvent.META_ALT_RIGHT_ON.inv()
    return if (others and KeyEvent.META_ALT_LEFT_ON != 0) others else others and KeyEvent.META_ALT_ON.inv()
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

        /** Neither Android nor what the user accepted vouches for the host. It got nothing. */
        fun onUnknownHost()
        fun onCrashed()

        /** The page wants the password: [answer] with the saved one, or with null to have it typed. */
        fun onPasswordWanted(answer: (String?) -> Unit)

        /** The host accepted a password that the user typed. */
        fun onPasswordAccepted(password: String)
        fun onSavedPasswordRefused()
    }

    private val origin = originOf(url)
    private val hosts = KnownHosts(context)
    private val authority = hosts.authority(origin)
    private val keepsPassword = savePassword && origin.startsWith("https://")
    private val clipboard = context.getSystemService(ClipboardManager::class.java)
    private var remote = false

    /** In the desktop layout the host does the typing, not the tablet's keyboard app. */
    private val hostTypes = desktop

    /**
     * Whether the user is in this app, and not in one next to it or on another screen. A WebView
     * does not tell its page, which would take the tablet's clipboard for unchanged and put what
     * the host copies in place of what the user has just copied there.
     */
    var inUse = false
        set(value) {
            field = value
            onFocusChanged(isFocused, FOCUS_DOWN, null)
        }

    /** The kind of host, such as "macos". Known once signed in. */
    var platform: String? = null
        private set
    private var koreanEnglishKey = false

    init {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        if (desktop) settings.userAgentString = desktopUserAgent(settings.userAgentString)
        webViewClient = Client()
        setDownloadListener { link, _, contentDisposition, _, _ ->
            if (originOf(link) == origin) saveDownload(context, link, contentDisposition, authority)
        }
        WebViewCompat.addWebMessageListener(this, "cokacAndroid", setOf(origin)) { _, message, _, isMainFrame, reply ->
            if (isMainFrame && isFromTheHost()) onMessage(JSONObject(message.data.orEmpty()), reply)
        }
        val script = context.assets.open("bridge.js").bufferedReader().use { it.readText() }
        WebViewCompat.addDocumentStartJavaScript(this, "($script)($desktop, $keepsPassword)", setOf(origin))
        clearSslPreferences() // WebView would let pass by itself what passed before.
        loadUrl(url)
    }

    private fun isAccepted(shown: SslCertificate?): Boolean {
        val certificate = shown?.x509Certificate ?: return false
        return authority != null && vouches(authority, certificate, URI(url).host, Instant.now())
    }

    /**
     * WebView opens a page without a word if Android verifies its certificate. That is as it should
     * be, except for a host that the user knows by authorities of its own.
     */
    private fun isFromTheHost(): Boolean {
        if (authority == null) {
            if (origin.startsWith("https://")) hosts.rememberVerified(origin)
            return true
        }
        return isAccepted(certificate).also { if (!it) listener?.onUnknownHost() }
    }

    private fun onMessage(message: JSONObject, reply: JavaScriptReplyProxy) {
        when (message.getString("type")) {
            "state" -> {
                platform = if (message.isNull("platform")) null else message.getString("platform")
                koreanEnglishKey = message.optBoolean("koreanEnglishKey")
                remote = message.getBoolean("remote")
                listener?.onRemoteShown(remote)
            }
            "clipboardWrite" -> answer(message, reply, if (inUse && copy(message.getString("text"))) "" else null)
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
        if (remote && inUse && hasWindowFocus()) clipboard.primaryClip?.getItemAt(0)?.text?.toString().orEmpty() else null

    override fun onFocusChanged(focused: Boolean, direction: Int, previouslyFocusedRect: Rect?) =
        super.onFocusChanged(focused && inUse, direction, previouslyFocusedRect)

    private fun replacement(keyCode: Int): Key? =
        if (remote) replacementKey(keyCode, platform, koreanEnglishKey, Locale.getDefault().language == "ko") else null

    /** The tablet's keyboard app gets a key before the page, and would switch its own language. */
    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
        if (!hostTypes || replacement(event.keyCode) == null) return super.dispatchKeyEventPreIme(event)
        dispatchKeyEvent(event)
        return true
    }

    /** The tablet's password manager would offer to save the password too, even one the host refused. */
    override fun onProvideAutofillVirtualStructure(structure: ViewStructure, flags: Int) {
        if (!keepsPassword) super.onProvideAutofillVirtualStructure(structure, flags)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val key = replacement(event.keyCode)
        val rightAltIsReplaced = replacement(KeyEvent.KEYCODE_ALT_RIGHT) != null
        val metaState = if (rightAltIsReplaced) withoutRightAlt(event.metaState) else event.metaState
        if (key == null && metaState == event.metaState) return super.dispatchKeyEvent(event)
        return super.dispatchKeyEvent(
            KeyEvent(
                event.downTime, event.eventTime, event.action, key?.code ?: event.keyCode, event.repeatCount, metaState,
                event.deviceId, key?.scanCode ?: event.scanCode, event.flags, event.source,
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

        /** The page tells the app about itself, but one of somebody else need not. */
        override fun onPageCommitVisible(view: WebView, url: String) {
            if (authority != null && originOf(url) == origin) isFromTheHost()
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) listener?.onFailed(error.description.toString())
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (request.isForMainFrame) listener?.onFailed("HTTP ${response.statusCode}")
        }

        @SuppressLint("WebViewClientOnReceivedSslError") // Goes on only with what the user accepted for this very host.
        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            val ofHost = originOf(error.url) == origin
            if (ofHost && isAccepted(error.certificate)) return handler.proceed()
            handler.cancel()
            if (ofHost) listener?.onUnknownHost()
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
