package cokacremote.host

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import java.text.DateFormat
import kotlin.concurrent.thread

private const val ASK_SCREEN = 1
private const val ASK_PERMISSIONS = 2

/** Sets the password and the addresses, and starts and stops the sharing. */
class HostActivity : Activity() {
    private lateinit var settings: HostSettings
    private lateinit var password: EditText
    private lateinit var addresses: EditText
    private lateinit var message: TextView
    private lateinit var toggle: Button
    private lateinit var log: TextView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.main)
        settings = HostSettings(this)
        password = findViewById(R.id.password)
        addresses = findViewById(R.id.addresses)
        message = findViewById(R.id.message)
        toggle = findViewById(R.id.toggle)
        log = findViewById(R.id.log)
        if (state == null) addresses.setText(settings.origins.joinToString("\n"))
        findViewById<Button>(R.id.save).setOnClickListener { save() }
        findViewById<Button>(R.id.send_certificate).setOnClickListener { CertificateFile.send(this) }
        findViewById<Button>(R.id.new_certificate).setOnClickListener {
            ask(getString(R.string.new_certificate_question), R.string.new_certificate) { forgetCertificate() }
        }
        toggle.setOnClickListener { if (HostService.running == null) start() else stopService(Intent(this, HostService::class.java)) }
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
        val root = Identity.root
        findViewById<View>(R.id.certificate).visibility = if (root == null) View.GONE else View.VISIBLE
        if (root != null) {
            val until = DateFormat.getDateInstance().format(root.notAfter)
            findViewById<TextView>(R.id.fingerprint).text = getString(R.string.fingerprint, fingerprint(root), until)
            val missing = Identity.missing(host?.names ?: settings.origins.map(::hostOf))
            findViewById<TextView>(R.id.not_covered).run {
                text = getString(R.string.not_covered, missing.joinToString())
                visibility = if (missing.isEmpty()) View.GONE else View.VISIBLE
            }
        }
        password.setHint(if (settings.password == null) R.string.password_hint else R.string.password_hint_set)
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
        val next = origins.filterNotNull().distinct()
        if (Identity.root == null || next == settings.origins) return save(next)
        // Before anything changes: what this means for the devices that have the certificate.
        val missing = Identity.missing(next.map(::hostOf))
        if (missing.isEmpty()) ask(getString(R.string.certificate_stays), R.string.save) { save(next) }
        else ask(getString(R.string.certificate_goes, missing.joinToString()), R.string.save) {
            save(next)
            forgetCertificate()
        }
    }

    private fun ask(question: String, yes: Int, then: () -> Unit) {
        AlertDialog.Builder(this).setMessage(question)
            .setPositiveButton(yes) { _, _ -> then() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun forgetCertificate() {
        Identity.forget()
        HostService.running?.certificateForgotten()
        show()
    }

    private fun save(origins: List<String>) {
        settings.origins = origins
        addresses.setText(origins.joinToString("\n"))
        show()

        val secret = password.text.toString().toByteArray()
        if (secret.isEmpty()) return say(getString(R.string.saved))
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
                password.text.clear()
                say(getString(R.string.saved))
                show()
            }
        }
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
