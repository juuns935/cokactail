package cokacremote.host

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import kotlin.concurrent.thread

private const val ASK_SCREEN = 1
private const val ASK_PERMISSIONS = 2

/** Sets the password and the addresses, and starts and stops the sharing. */
class HostActivity : Activity() {
    private lateinit var settings: HostSettings
    private lateinit var password: EditText
    private lateinit var changePassword: Button
    private lateinit var addresses: EditText
    private lateinit var message: TextView
    private lateinit var toggle: Button
    private lateinit var control: Switch
    private lateinit var log: TextView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.main)
        settings = HostSettings(this)
        password = findViewById(R.id.password)
        changePassword = findViewById(R.id.change_password)
        addresses = findViewById(R.id.addresses)
        message = findViewById(R.id.message)
        toggle = findViewById(R.id.toggle)
        control = findViewById(R.id.control)
        log = findViewById(R.id.log)
        if (state == null) addresses.setText(settings.origins.joinToString("\n"))
        changePassword.setOnClickListener {
            password.text.clear()
            password.visibility = if (password.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            password.requestFocus()
        }
        findViewById<Button>(R.id.save).setOnClickListener { save() }
        toggle.setOnClickListener { if (HostService.running == null) start() else stopService(Intent(this, HostService::class.java)) }
        control.setOnCheckedChangeListener { _, on ->
            if (on == settings.control) return@setOnCheckedChangeListener
            settings.control = on
            HostService.controlChanged()
            show()
        }
        findViewById<Button>(R.id.control_settings).setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        findViewById<Button>(R.id.show_log).setOnClickListener {
            log.visibility = if (log.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            show()
        }
        show()
    }

    override fun onStart() {
        super.onStart()
        HostService.onChange = { runOnUiThread(::show) }
        show()
    }

    override fun onStop() {
        HostService.onChange = null
        super.onStop()
    }

    private fun show() {
        val host = HostService.running
        findViewById<TextView>(R.id.state).text = host?.state ?: getString(R.string.state_off)
        findViewById<TextView>(R.id.fingerprint).run {
            val print = host?.fingerprint
            text = print?.let { getString(R.string.fingerprint, it) }
            visibility = if (print == null) View.GONE else View.VISIBLE
        }
        control.isChecked = settings.control
        val lacks = settings.control && InputService.running == null
        findViewById<TextView>(R.id.control_note).setText(if (lacks) R.string.control_lacks else if (settings.control) R.string.control_on else R.string.control_off)
        findViewById<View>(R.id.control_settings).visibility = if (lacks) View.VISIBLE else View.GONE
        val isSet = settings.password != null
        password.setHint(if (isSet) R.string.password_hint_set else R.string.password_hint)
        if (!isSet) password.visibility = View.VISIBLE
        changePassword.visibility = if (isSet) View.VISIBLE else View.GONE
        toggle.setText(if (host == null) R.string.start else R.string.stop)
        if (log.visibility == View.VISIBLE) {
            log.text = HostService.accessLog(this).last(50).reversed().joinToString("\n").ifEmpty { getString(R.string.log_empty) }
        }
    }

    private fun save() {
        val typed = addresses.text.lines().filter { it.isNotBlank() }
        val origins = typed.map(::webOrigin)
        val wrong = origins.indexOf(null)
        if (wrong >= 0) return say(getString(R.string.error_address, typed[wrong].trim()))
        settings.origins = origins.filterNotNull().distinct()
        addresses.setText(settings.origins.joinToString("\n"))

        val secret = password.text.toString().toByteArray()
        if (secret.isEmpty()) return saved(R.string.saved)
        findViewById<Button>(R.id.save).isEnabled = false
        // Takes a moment on purpose, as it does for whoever tries to guess it.
        thread(name = "password") {
            val record = Native.hashPassword(secret)
            secret.fill(0)
            runOnUiThread {
                findViewById<Button>(R.id.save).isEnabled = true
                if (record == null) return@runOnUiThread say(getString(R.string.error_password))
                settings.password = record
                HostService.running?.passwordChanged()
                saved(R.string.saved_password)
            }
        }
    }

    private fun saved(what: Int) {
        password.text.clear()
        password.visibility = View.GONE
        window.insetsController?.hide(WindowInsets.Type.ime())
        show()
        say(getString(what))
    }

    private fun say(text: String) {
        message.text = text
    }

    private fun start() {
        if (settings.password == null) return say(getString(R.string.error_no_password))
        say("")
        // Both can be refused: then there is no sound, or no note while the screen is shared.
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS), ASK_PERMISSIONS)
    }

    override fun onRequestPermissionsResult(request: Int, permissions: Array<out String>, results: IntArray) {
        if (request != ASK_PERMISSIONS) return
        val manager = getSystemService(MediaProjectionManager::class.java)
        // Returns at once, without a question, where "appops set ... PROJECT_MEDIA allow" was used.
        @Suppress("DEPRECATION") // What takes its place is in a library.
        startActivityForResult(
            if (Build.VERSION.SDK_INT >= 34) manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else manager.createScreenCaptureIntent(),
            ASK_SCREEN,
        )
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        if (request != ASK_SCREEN) return
        if (result != RESULT_OK || data == null) return say(getString(R.string.error_refused))
        startForegroundService(Intent(this, HostService::class.java).putExtra(HostService.CONSENT, data))
    }
}
