package cokacremote.viewer

import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.res.Configuration
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.PowerManager
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.InputDevice
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.Button
import android.widget.CheckBox
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import java.net.URI
import java.security.cert.X509Certificate
import java.time.Instant
import javax.crypto.Cipher
import kotlin.concurrent.thread

/** Asks for the host's address, then shows the host's page full screen. */
class MainActivity : Activity(), HostPage.Listener {
    internal var page: HostPage? = null
        private set
    internal var leaveDialog: AlertDialog? = null
        private set
    internal var certificateDialog: AlertDialog? = null
        private set

    private var pageUrl = ""
    private var pageDesktop = false
    private var lastCrash: Long? = null
    private var formIsOld = false
    private var inFront = false
    private var onceInFront: (() -> Unit)? = null
    private var confirming: CancellationSignal? = null

    /** Whether a host is being asked for its certificates, to ask the user about them. */
    private var lookingUp = false

    /** The host whose certificate was refused last. */
    private var refused = ""

    private val preferences by lazy { getSharedPreferences("viewer", MODE_PRIVATE) }
    private val form by lazy { findViewById<View>(R.id.form) }
    private val container by lazy { findViewById<ViewGroup>(R.id.page_container) }
    private val address by lazy { findViewById<AutoCompleteTextView>(R.id.address) }
    private val message by lazy { findViewById<TextView>(R.id.message) }
    private val layoutChoice by lazy { findViewById<RadioGroup>(R.id.layout_choice) }
    private val captureKeys by lazy { findViewById<CheckBox>(R.id.capture_keys) }
    private val savePassword by lazy { findViewById<CheckBox>(R.id.save_password) }
    private val forgetCertificate by lazy { findViewById<Button>(R.id.forget_certificate) }
    private val passwords by lazy { SavedPasswords(this) }
    private val knownHosts by lazy { KnownHosts(this) }

    /** A stray back gesture must not end the session. */
    private val askToLeave = OnBackInvokedCallback {
        leaveDialog = AlertDialog.Builder(this)
            .setMessage(R.string.leave_question)
            .setPositiveButton(R.string.leave) { _, _ -> disconnect() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.main)

        address.setText(hosts().firstOrNull().orEmpty())
        address.setOnClickListener { address.showDropDown() }
        address.setOnEditorActionListener { _, _, _ -> submit(); true }
        findViewById<Button>(R.id.connect).setOnClickListener { submit() }
        showHosts()
        address.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(typed: Editable) = offerToForget()
            override fun beforeTextChanged(old: CharSequence, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(new: CharSequence, start: Int, before: Int, count: Int) = Unit
        })
        offerToForget()
        forgetCertificate.setOnClickListener {
            knownHosts.forget(typedOrigin())
            refused = ""
            offerToForget()
            say("")
        }

        layoutChoice.check(LAYOUTS[preferences.getInt("layout", 0).coerceIn(LAYOUTS.indices)])
        captureKeys.isChecked = preferences.getBoolean("captureKeys", true)
        captureKeys.isEnabled = CAN_CAPTURE_KEYS
        findViewById<TextView>(R.id.capture_keys_note)
            .setText(if (CAN_CAPTURE_KEYS) R.string.capture_keys_note else R.string.capture_keys_unavailable)
        savePassword.setOnClickListener {
            preferences.edit().putBoolean("savePassword", savePassword.isChecked).apply()
            if (!savePassword.isChecked) passwords.clear()
        }

        // Full screen leaves only the on-screen keyboard to make room for. In a window or a
        // split screen Android keeps its bars, which would cover the edges of the page.
        container.setOnApplyWindowInsetsListener { view, insets ->
            val taken = insets.getInsets(
                WindowInsets.Type.ime() or WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            view.setPadding(taken.left, taken.top, taken.right, taken.bottom)
            WindowInsets.CONSUMED
        }
    }

    override fun onResume() {
        super.onResume()
        // The user may have come from the settings, with or without a screen lock now.
        val locked = getSystemService(KeyguardManager::class.java).isDeviceSecure
        if (!locked) passwords.clear()
        savePassword.isEnabled = locked
        savePassword.isChecked = locked && preferences.getBoolean("savePassword", false)
        findViewById<TextView>(R.id.save_password_note)
            .setText(if (locked) R.string.save_password_note else R.string.save_password_unavailable)
    }

    /**
     * Several apps can be resumed side by side or on other screens, but only one is in front.
     * The focus of the window does not tell: it stays when the user goes to an app on another screen.
     */
    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        inFront = isTopResumedActivity
        page?.inUse = inFront
        if (inFront) onceInFront?.let { onceInFront = null; it() }
    }

    /**
     * Android leaves the activity as it is, for the page to go on. The form was laid out for the
     * window, the screen and the settings of before, so it is made again, now or after the page.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        formIsOld = true
        renewForm()
    }

    /** Not while there is, or will be, a fingerprint to compare: the question would be gone. */
    private fun renewForm() {
        if (formIsOld && page == null && !lookingUp && certificateDialog?.isShowing != true) recreate()
    }

    override fun onDestroy() {
        page?.close()
        certificateDialog?.dismiss()
        super.onDestroy()
    }

    private fun hosts(): List<String> = preferences.getString("hosts", "").orEmpty().lines().filter { it.isNotEmpty() }

    private fun showHosts() =
        address.setAdapter(ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, hosts()))

    internal fun submit() {
        val url = normalizeHost(address.text.toString()) ?: return say(getString(R.string.error_address))
        if (!HostPage.isSupported()) return say(getString(R.string.error_webview))
        preferences.edit()
            .putString("hosts", withRecent(hosts(), url).joinToString("\n"))
            .putInt("layout", LAYOUTS.indexOf(layoutChoice.checkedRadioButtonId))
            .putBoolean("captureKeys", captureKeys.isChecked)
            .apply()
        passwords.keepOnly(hosts().map(::originOf))
        showHosts()
        connect(url, wantsDesktop())
    }

    private fun wantsDesktop(): Boolean = when (layoutChoice.checkedRadioButtonId) {
        R.id.layout_touch -> false
        R.id.layout_desktop -> true
        else -> {
            // The desktop layout has no on-screen keyboard, so a mouse alone is not enough. Some
            // tablets list a built-in mouse that is not there, so a mouse has to be external.
            val devices = InputDevice.getDeviceIds().toList().mapNotNull(InputDevice::getDevice).filterNot { it.isVirtual }
            devices.any { it.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC } && devices.any {
                it.supportsSource(InputDevice.SOURCE_TOUCHPAD) || it.isExternal && it.supportsSource(InputDevice.SOURCE_MOUSE)
            }
        }
    }

    internal fun connect(url: String, desktop: Boolean) {
        disconnect()
        pageUrl = url
        pageDesktop = desktop
        page = HostPage(this, url, desktop, savePassword.isChecked, this).also {
            container.addView(it)
            it.requestFocus()
        }
        showPage(true)
        page?.inUse = inFront
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, askToLeave)
    }

    private fun disconnect(reason: String = "", crashed: Boolean = false) {
        say(reason)
        val closing = page ?: return
        page = null
        leaveDialog?.dismiss()
        onceInFront = null
        confirming?.cancel()
        onBackInvokedDispatcher.unregisterOnBackInvokedCallback(askToLeave)
        closing.close(crashed)
        onRemoteShown(false)
        showPage(false)
        // Not at once: a page that crashed is opened again right after this.
        container.post(::renewForm)
    }

    private fun showPage(shown: Boolean) {
        container.visibility = if (shown) View.VISIBLE else View.GONE
        form.visibility = if (shown) View.GONE else View.VISIBLE
        window.insetsController?.run {
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (shown) hide(WindowInsets.Type.systemBars()) else show(WindowInsets.Type.systemBars())
        }
    }

    private fun say(text: String) {
        message.text = text
    }

    override fun onRemoteShown(shown: Boolean) {
        container.keepScreenOn = shown
        if (CAN_CAPTURE_KEYS) {
            window.attributes = window.attributes.apply {
                setKeyboardCaptureEnabled(shown && captureKeys.isChecked)
            }
        }
    }

    override fun onFailed(reason: String) = disconnect(getString(R.string.error_unreachable, reason))

    override fun onUnknownHost() {
        val url = pageUrl
        val origin = originOf(url)
        val reason = when {
            knownHosts.authority(origin) != null -> R.string.error_certificate_changed
            knownHosts.wasVerified(origin) -> R.string.error_certificate_unverified
            else -> null
        }
        if (reason != null) {
            disconnect(getString(reason))
            refused = origin
            return offerToForget()
        }
        disconnect(getString(R.string.error_unreachable, getString(R.string.error_certificate)))
        lookingUp = true
        thread(name = "certificates") {
            val uri = URI(url)
            // Whatever goes wrong with what the host shows, there is nothing to ask about then.
            val authority = runCatching { authorityOf(certificatesOf(uri.host, if (uri.port < 0) 443 else uri.port), uri.host, Instant.now()) }
                .getOrNull()
            runOnUiThread {
                lookingUp = false
                if (authority != null && !isDestroyed && page == null && pageUrl == url) askAbout(url, authority) else renewForm()
            }
        }
    }

    /** Only the user can tell whether the host that vouches for itself is theirs. */
    private fun askAbout(url: String, authority: List<X509Certificate>) {
        certificateDialog?.dismiss()
        certificateDialog = AlertDialog.Builder(this)
            .setMessage(getString(R.string.certificate_question, URI(url).host, fingerprint(authority.last())))
            .setPositiveButton(R.string.certificate_same) { _, _ ->
                knownHosts.accept(originOf(url), authority)
                offerToForget()
                connect(url, pageDesktop)
            }
            .setNegativeButton(R.string.certificate_differs, null)
            .setOnDismissListener { container.post(::renewForm) }
            .show()
    }

    private fun typedOrigin(): String = normalizeHost(address.text.toString())?.let(::originOf).orEmpty()

    private fun offerToForget() {
        val origin = typedOrigin()
        val offered = origin.isNotEmpty() && (origin == refused || knownHosts.authority(origin) != null)
        forgetCertificate.visibility = if (offered) View.VISIBLE else View.GONE
    }

    override fun onCrashed() {
        val now = SystemClock.elapsedRealtime()
        val again = lastCrash?.let { now - it < CRASH_LOOP_MS } == true
        lastCrash = now
        disconnect(if (again) getString(R.string.error_crashed) else "", crashed = true)
        if (again) return
        connect(pageUrl, pageDesktop)
        // The page has lost its session, so it asks for the password as if for no reason.
        Toast.makeText(this, R.string.page_reopened, Toast.LENGTH_LONG).show()
    }

    override fun onPasswordWanted(answer: (String?) -> Unit) {
        val origin = originOf(pageUrl)
        // A password that waits to be saved must not give way to a question with no answer.
        if (!passwords.has(origin)) return answer(null)
        confirm(R.string.password_use, { passwords.cipherToRead(origin) }) { cipher ->
            answer(cipher?.let { passwords.read(origin, it) })
        }
    }

    override fun onPasswordAccepted(password: String) {
        val origin = originOf(pageUrl)
        confirm(R.string.password_save, passwords::cipherToSave) { cipher ->
            cipher?.let { passwords.save(origin, password, it) }
        }
    }

    override fun onSavedPasswordRefused() = passwords.forget(originOf(pageUrl))

    /**
     * Has the user confirm with a fingerprint or the screen lock, which makes the cipher work once.
     * Android asks only for the app in front, so the question waits until this is it.
     */
    private fun confirm(title: Int, cipher: () -> Cipher?, done: (Cipher?) -> Unit) {
        confirming?.cancel()
        onceInFront = null
        val ask = { confirm(title, cipher, done) }
        if (!inFront) {
            onceInFront = ask
            return
        }
        val locked = cipher() ?: return done(null)
        val question = CancellationSignal().also { confirming = it }
        BiometricPrompt.Builder(this)
            .setTitle(getString(title))
            .setSubtitle(URI(pageUrl).host)
            .setAllowedAuthenticators(Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL)
            .build()
            .authenticate(
                BiometricPrompt.CryptoObject(locked), question, mainExecutor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) =
                        done(result.cryptoObject.cipher)

                    override fun onAuthenticationError(code: Int, reason: CharSequence?) {
                        if (question.isCanceled) return done(null)
                        // Android gives the same code when the user says no and when the screen goes
                        // off or another app comes up. Only the last two take the front from this app,
                        // and then the question is asked again once it is back. That is a moment
                        // later, or up to seconds when the screen goes off.
                        onceInFront = ask
                        container.postDelayed({
                            val screenIsOn = getSystemService(PowerManager::class.java).isInteractive
                            if (inFront && screenIsOn && onceInFront === ask) {
                                onceInFront = null
                                done(null)
                            }
                        }, LEAVING_MS)
                    }
                },
            )
    }

    private companion object {
        const val CRASH_LOOP_MS = 15_000L
        const val LEAVING_MS = 2_000L
        val LAYOUTS = listOf(R.id.layout_auto, R.id.layout_touch, R.id.layout_desktop)

        /** Android 16 gained keyboard capture in its first minor release, 36.1. */
        val CAN_CAPTURE_KEYS = Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
            Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1
    }
}
