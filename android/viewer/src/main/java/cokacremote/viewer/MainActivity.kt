package cokacremote.viewer

import android.app.Activity
import android.app.AlertDialog
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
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

/** Asks for the host's address, then shows the host's page full screen. */
class MainActivity : Activity(), HostPage.Listener {
    internal var page: HostPage? = null
        private set
    internal var leaveDialog: AlertDialog? = null
        private set

    private var pageUrl = ""
    private var pageDesktop = false
    private var inUse = false
    private var lastCrash: Long? = null
    private var formIsOld = false

    private val preferences by lazy { getSharedPreferences("viewer", MODE_PRIVATE) }
    private val form by lazy { findViewById<View>(R.id.form) }
    private val container by lazy { findViewById<ViewGroup>(R.id.page_container) }
    private val address by lazy { findViewById<AutoCompleteTextView>(R.id.address) }
    private val message by lazy { findViewById<TextView>(R.id.message) }
    private val layoutChoice by lazy { findViewById<RadioGroup>(R.id.layout_choice) }
    private val captureKeys by lazy { findViewById<CheckBox>(R.id.capture_keys) }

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

        layoutChoice.check(LAYOUTS[preferences.getInt("layout", 0).coerceIn(LAYOUTS.indices)])
        captureKeys.isChecked = preferences.getBoolean("captureKeys", true)
        captureKeys.isEnabled = CAN_CAPTURE_KEYS
        findViewById<TextView>(R.id.capture_keys_note)
            .setText(if (CAN_CAPTURE_KEYS) R.string.capture_keys_note else R.string.capture_keys_unavailable)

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

    /**
     * Android leaves the activity as it is, for the page to go on. The form was laid out for the
     * window, the screen and the settings of before, so it is made again, now or after the page.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (page == null) recreate() else formIsOld = true
    }

    /** Unlike the focus of the window, this is lost when the user goes to an app on another screen. */
    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        inUse = isTopResumedActivity
        page?.inUse = inUse
    }

    override fun onDestroy() {
        page?.close()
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
        page = HostPage(this, url, desktop, this).also {
            container.addView(it)
            it.requestFocus()
        }
        showPage(true)
        page?.inUse = inUse
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, askToLeave)
    }

    private fun disconnect(reason: String = "", crashed: Boolean = false) {
        say(reason)
        val closing = page ?: return
        page = null
        leaveDialog?.dismiss()
        onBackInvokedDispatcher.unregisterOnBackInvokedCallback(askToLeave)
        closing.close(crashed)
        onRemoteShown(false)
        showPage(false)
        // Not at once: a page that crashed is opened again right after this.
        if (formIsOld) container.post { if (page == null) recreate() }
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

    private companion object {
        const val CRASH_LOOP_MS = 15_000L
        val LAYOUTS = listOf(R.id.layout_auto, R.id.layout_touch, R.id.layout_desktop)

        /** Android 16 gained keyboard capture in its first minor release, 36.1. */
        val CAN_CAPTURE_KEYS = Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
            Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1
    }
}
