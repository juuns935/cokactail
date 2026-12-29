package cokacremote.host

import android.app.Instrumentation
import android.app.NotificationManager
import android.app.UiAutomation
import android.content.Intent
import android.net.Uri
import android.net.http.SslError
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.OpenableColumns
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.SslErrorHandler
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * The host as it is installed, reached through a VPN interface with addresses of Tailscale. What
 * runs here is what runs on a tablet: nothing in the app knows about these tests.
 */
@RunWith(AndroidJUnit4::class)
class HostTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val log = File(context.filesDir, "access.log")
    private var activity: ActivityScenario<HostActivity>? = null

    @Before fun begin() {
        shell("appops set ${context.packageName} PROJECT_MEDIA allow")
        HostSettings(context).run {
            password = hash
            origins = listOf("https://$NAME:$PORT")
        }
        Identity.forget()
        vpn()
    }

    @After fun end() {
        activity?.close()
        context.stopService(Intent(context, HostService::class.java))
        waitFor("the host to stop") { HostService.running == null && !answers(TestVpn.V4) }
        shell("input keyevent KEYCODE_WAKEUP")
    }

    // The network

    @Test fun nothingListensBeforeAPasswordIsSet() {
        HostSettings(context).password = null
        open().onActivity { it.findViewById<Button>(R.id.toggle).performClick() }
        SystemClock.sleep(2000)
        assertNull(HostService.running)
        assertFalse(answers(TestVpn.V4))
    }

    @Test fun onlyTheInterfaceOfTailscaleLeadsToTheHost() {
        start()
        assertTrue(answers(TestVpn.V4))
        val others = NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
            .filterNot { it.hostAddress == TestVpn.V4 || it.isLinkLocalAddress }
        assertTrue("$others", others.any { it.isLoopbackAddress } && others.any { it is Inet4Address && !it.isLoopbackAddress })
        for (other in others) assertFalse("$other", answers(other.hostAddress!!))
    }

    @Test fun anAddressLikeTailscalesIsNotEnough() {
        vpn("carrier")
        start("Waiting for Tailscale")
        assertFalse(answers(TestVpn.V4))
    }

    @Test fun theHostFollowsTailscale() {
        start()
        vpn("off")
        waitFor("no network") { "Waiting for Tailscale" in state() }
        vpn()
        waitFor("the network again") { "Ready at" in state() }
        assertEquals(200, ask("GET", "/").status)

        // Tailscale does this when its settings change: the interface is another one of the same name.
        vpn()
        waitFor("the host on the new interface", ::state) { runCatching { ask("GET", "/").status }.getOrNull() == 200 }
    }

    @Test fun noSocketWithoutTheInterface() {
        assertTrue(Native.listen("nosuch0", TestVpn.V4, PORT) < 0)
        val nowhere = Link("tun9", InetAddress.getByName("100.64.0.1"), InetAddress.getByName("fd7a:115c:a1e0::9"))
        val error = runCatching { Rtc({ _, _ -> }, nowhere, false, 0, 1_000_000) }.exceptionOrNull()
        assertTrue("$error", error is IllegalStateException)
    }

    // The password, with the code that a Mac uses

    @Test fun thePasswordOpensAndItsRulesHold() {
        start()
        assertEquals("password-required", ask("GET", "/api/status").json.getString("code"))
        assertEquals("password-invalid", signIn("not the password").json.getString("code"))
        val session = session()
        val status = ask("GET", "/api/status", session)
        assertEquals(200, status.status)
        assertEquals(listOf("android", true, false, true), listOf("platform", "viewOnly", "displayModes", "screenRecording").map { status.json.get(it) })
        assertEquals(200, ask("POST", "/api/auth/ping", session).status)
        assertEquals(200, ask("POST", "/api/auth/logout", session).status)
        assertEquals(401, ask("GET", "/api/status", session).status)

        val another = session()
        HostSettings(context).password = Native.hashPassword("another password".toByteArray())
        HostService.running!!.passwordChanged()
        assertEquals("a new password ends every sign-in", 401, ask("GET", "/api/status", another).status)
        assertEquals(401, signIn(PASSWORD).status)
        // Failures are written once a minute only, so which of them are here depends on the other tests.
        val events = log.readLines().map { it.substringAfter(' ').substringBefore(' ') }.takeLastWhile { it != "host-started" }
        assertEquals(listOf("login-ok", "logout", "login-ok", "password-changed"), events.filterNot { it == "login-failed" })
        assertFalse(log.readText().contains(PASSWORD))
    }

    @Test fun guessingMakesOneWait() {
        start()
        repeat(5) { assertEquals(401, signIn("wrong password $it").status) }
        val refused = signIn(PASSWORD)
        assertEquals(429, refused.status)
        assertTrue(refused.headers["retry-after"]!!.toInt() in 1..64)
        SystemClock.sleep((refused.headers["retry-after"]!!.toInt() + 1) * 1000L)
        assertEquals(200, signIn(PASSWORD).status)
    }

    @Test fun aSignInEndsWhenNobodyUsesIt() {
        start()
        val silent = Socket(TestVpn.V4, PORT).apply { soTimeout = 1000 }
        val session = session()
        SystemClock.sleep(100_000)
        silent.use { while (it.inputStream.read() >= 0) { } } // It ends: who says nothing is not kept.
        assertEquals("used within two minutes", 200, ask("GET", "/api/status", session).status)
        SystemClock.sleep(122_000)
        assertEquals(401, ask("GET", "/api/status", session).status)
    }

    // Who may ask

    @Test fun otherHostsAndOriginsAreRefused() {
        start()
        val session = session()
        for (host in listOf("evil.example", "$NAME", "localhost:$PORT")) assertEquals(host, 403, ask("GET", "/api/status", session, host = host).status)
        assertEquals(200, ask("GET", "/api/status", session, host = "$NAME:$PORT").status)
        for (origin in listOf(null, "https://evil.example", "https://$NAME:$PORT"))
            assertEquals(origin, 403, ask("POST", "/api/offer", session, origin = origin, body = "{}").status)
        assertEquals("the address and the origin agree", 400, ask("POST", "/api/offer", session, body = "{}").status)
    }

    // The certificate

    @Test fun whoeverInstalledTheCertificateTrustsTheHostEveryYearAgain() {
        start()
        val root = installed()
        val first = trusted(root, TestVpn.V4, NAME)
        assertEquals("one certificate for all who connect", first, trusted(root))
        assertEquals(listOf(first, Identity.root), shown().run { listOf(first(), last()) })

        val nextYear = Instant.now().plus(Duration.ofDays(370))
        Identity.tls(nextYear) { listOf(TestVpn.V4, NAME) }
        val renewed = keys.getCertificate("host") as X509Certificate
        assertNotEquals(first, renewed)
        renewed.checkValidity(Date.from(nextYear))
        renewed.verify(shown()[1].publicKey)
        assertEquals(first.publicKey, renewed.publicKey)
        assertEquals("nothing to install again", root, installed())
        trusted(root, TestVpn.V4, NAME)

        // As after a restart, when it has to come from the keystore.
        Identity::class.java.getDeclaredField("known").apply { isAccessible = true }.set(Identity, null)
        assertEquals(root, Identity.root)
        trusted(root, TestVpn.V4, NAME)
    }

    @Test fun noKeyCanBeTakenOutAndNoneIsLeftToVouchForOthers() {
        start()
        assertEquals(setOf("host", "authority"), keys.aliases().toList().toSet())
        for (alias in keys.aliases()) assertNull(alias, keys.getKey(alias, null).encoded)
        val issuer = shown()[1]
        assertTrue("2.5.29.30" in issuer.criticalExtensionOIDs)
        assertEquals("signs no other authority", 0, issuer.basicConstraints)
    }

    @Test fun theUserIsToldBeforeAnAddressEndsTheCertificate() {
        start()
        val root = installed()
        fun save(typed: String): String {
            open().onActivity {
                it.findViewById<TextView>(R.id.addresses).text = typed
                it.findViewById<Button>(R.id.save).performClick()
            }
            waitFor("the question") { text("android:id/message") != null }
            return text("android:id/message")!!
        }
        assertEquals(context.getString(R.string.certificate_goes, OTHER), save("$NAME\n$OTHER"))
        assertTrue(press("android:id/button2")) // Cancel
        waitFor("the form") { text("android:id/message") == null }
        assertEquals(listOf("https://$NAME:$PORT"), HostSettings(context).origins)
        assertEquals(root, installed())

        assertEquals(context.getString(R.string.certificate_stays), save(""))
        assertTrue(press("android:id/button1"))
        waitFor("the change") { HostSettings(context).origins.isEmpty() }
        assertEquals(root, installed())
        assertEquals(listOf(TestVpn.V4), names(trusted(root, TestVpn.V4)))

        assertEquals(context.getString(R.string.certificate_goes, OTHER), save("$NAME\n$OTHER"))
        assertTrue(press("android:id/button1"))
        waitFor("another certificate") { Identity.root != null && Identity.root != root }
        assertNotEquals(root, installed())
        trusted(installed(), TestVpn.V4, NAME, OTHER)
        assertTrue("the old one is worth nothing now", runCatching { trusted(root) }.exceptionOrNull() is SSLHandshakeException)
    }

    @Test fun anAddressTheCertificateIsNotForLeavesTheOthersAlone() {
        start()
        val root = installed()
        HostSettings(context).origins += "https://$OTHER:$PORT"
        assertEquals(setOf(TestVpn.V4, NAME), names(trusted(root, TestVpn.V4, NAME)).toSet())
        assertEquals("only the user can give it up", root, installed())
        activity?.close()
        activity = null
        open().onActivity {
            val note = it.findViewById<TextView>(R.id.not_covered)
            assertEquals(View.VISIBLE, note.visibility)
            assertEquals(context.getString(R.string.not_covered, OTHER), note.text)
            assertTrue(fingerprint(root) in it.findViewById<TextView>(R.id.fingerprint).text)
            it.findViewById<Button>(R.id.new_certificate).performClick()
        }
        waitFor("the question") { press("android:id/button1") }
        waitFor("another certificate") { Identity.root != null && Identity.root != root }
        trusted(installed(), TestVpn.V4, NAME, OTHER)
    }

    /** What the app of before left behind: its key, the certificate that vouched for itself, and the settings. */
    @Test fun anUpdateKeepsTheSettingsAndTheKeyOfTheServer() {
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").run {
            initialize(
                KeyGenParameterSpec.Builder("host", KeyProperties.PURPOSE_SIGN)
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256).build(),
            )
            generateKeyPair()
        }
        val key = keys.getCertificate("host").publicKey
        val old = File(context.filesDir, "certificate.der").apply { writeBytes(keys.getCertificate("host").encoded) }
        val settings = HostSettings(context).run { password to origins }

        start()
        assertEquals(key, trusted(installed(), TestVpn.V4, NAME).publicKey)
        assertEquals(settings, HostSettings(context).run { password to origins })
        assertEquals(200, signIn(PASSWORD).status)
        assertFalse(old.exists())
    }

    @Test fun onlyWhoIsSentTheCertificateCanReadIt() {
        open().onActivity { assertEquals("there is none yet", View.GONE, it.findViewById<View>(R.id.certificate).visibility) }
        start()
        installed()
        val provider = context.packageManager.resolveContentProvider("${context.packageName}.certificate", 0)!!
        assertFalse(provider.exported)
        // The shell stands for an app that was not picked.
        val (out, input, error) = InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommandRwe("content read --uri content://${context.packageName}.certificate/CokacRemote.crt")
        input.close() // Android waits for this before it ends the others.
        val refusal = ParcelFileDescriptor.AutoCloseInputStream(error).use { String(it.readBytes()) }
        assertTrue(refusal, "Permission Denial" in refusal)
        assertEquals(0, ParcelFileDescriptor.AutoCloseInputStream(out).use { it.readBytes() }.size)
    }

    // The screen

    @Test fun theScreenIsWatchedInABrowser() {
        start()
        val page = page()
        waitFor("the password form", { page.js("document.getElementById('connectionTitle').textContent") }) {
            page.js("!document.getElementById('passwordForm').hidden") == "true"
        }
        page.js("(window.RTCPeerConnection = class extends RTCPeerConnection { constructor(...a) { super(...a); window.pc = this; } }, 1)")
        page.js("document.getElementById('passwordInput').value = '$PASSWORD'")
        page.js("document.getElementById('passwordForm').requestSubmit()")
        waitFor("a picture that moves", { page.js(ABOUT) + "\n" + page.received() + "\n" + log.readLines().takeLast(5) }) { page.frames() > 5 }
        // The page connects again when a slow emulator takes too long for the first picture.
        val sessions = sessions()
        assertEquals("true", page.js("!document.getElementById('viewOnly').hidden"))
        assertEquals("true", page.js("document.getElementById('screenOff').hidden"))
        waitFor("sound", { page.received() }) { page.received().let { "audio" in it && "audio 0" !in it } }

        for (turned in listOf(UiAutomation.ROTATION_FREEZE_90, UiAutomation.ROTATION_FREEZE_0)) {
            val wide = !page.isWide()
            assertTrue(InstrumentationRegistry.getInstrumentation().uiAutomation.setRotation(turned))
            waitFor("the device to turn") { context.resources.displayMetrics.run { widthPixels > heightPixels } == wide }
            waitFor("the picture to turn", { page.received() }) { page.isWide() == wide }
        }

        // A page that comes back to the front asks for a picture, also when nothing moves.
        SystemClock.sleep(3000)
        val still = page.frames()
        SystemClock.sleep(1500)
        page.js("document.dispatchEvent(new Event('visibilitychange'))")
        waitFor("a picture of a screen that stands still") { page.frames() > still }

        shell("input keyevent KEYCODE_SLEEP")
        waitFor("the note that the screen is off") { page.js("document.getElementById('screenOff').hidden") == "false" }
        shell("input keyevent KEYCODE_WAKEUP")
        waitFor("the note to go") { page.js("document.getElementById('screenOff').hidden") == "true" }
        assertEquals("one session all the time\n${log.readLines().takeLast(8)}\n${page.received()}", sessions, sessions())

        // The page goes on asking for pictures while the session ends.
        page.js("setInterval(() => document.dispatchEvent(new Event('visibilitychange')), 20)")
        HostSettings(context).password = Native.hashPassword("another password".toByteArray())
        HostService.running!!.passwordChanged()
        waitFor("the end of the session") { log.readLines().last().endsWith("reason=\"sign-in ended\"") }
    }

    @Test fun theAnswerNamesNoAddressButTailscales() {
        start()
        val answer = ask("POST", "/api/offer", session(), body = JSONObject().put("sdp", offer("video", "audio")).put("fps", 60).put("displayID", "main").toString())
        assertEquals(answer.text, 200, answer.status)
        val sdp = answer.json.getString("sdp")
        assertTrue(sdp, "H264/90000" in sdp && "opus/48000" in sdp)
        val addresses = Regex("""a=candidate:\S+ \d+ udp \d+ (\S+)""", RegexOption.IGNORE_CASE).findAll(sdp).map { it.groupValues[1] }.toSet()
        assertEquals(sdp, setOf(TestVpn.V4, TestVpn.V6), addresses)
    }

    // What Android asks the user

    @Test fun sharingStartsWithTheQuestionOfAndroid() {
        shell("appops set ${context.packageName} PROJECT_MEDIA default")
        open().onActivity { it.findViewById<Button>(R.id.toggle).performClick() }
        waitFor("the question of Android") { press("android:id/button1") }
        waitFor("the host") { "Ready at" in state() }
        assertEquals(200, ask("GET", "/").status)
    }

    @Test fun theNoteStopsTheHost() {
        start()
        val note = context.getSystemService(NotificationManager::class.java).activeNotifications.single().notification
        note.actions.single().actionIntent.send()
        waitFor("the end") { HostService.running == null && !answers(TestVpn.V4) }
    }

    // How the tests do things

    private fun open(): ActivityScenario<HostActivity> = activity ?: ActivityScenario.launch(HostActivity::class.java).also { activity = it }

    private fun start(expected: String = "Ready at") {
        open().onActivity { it.findViewById<Button>(R.id.toggle).performClick() }
        waitFor("\"$expected\"", ::state) { expected in state() }
    }

    private fun state() = HostService.running?.state ?: "off"

    private fun find(id: String): AccessibilityNodeInfo? =
        InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByViewId(id)?.firstOrNull { it.isEnabled }

    private fun press(id: String): Boolean = find(id)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false

    private fun text(id: String): String? = find(id)?.text?.toString()

    private fun answers(address: String) = try {
        Socket().use { it.connect(InetSocketAddress(address, PORT), 2000) }
        true
    } catch (_: IOException) {
        false
    }

    private class Reply(val status: Int, val headers: Map<String, String>, val text: String) {
        val json get() = JSONObject(text)
    }

    private fun connect(trust: SSLContext = trusting): SSLSocket = (trust.socketFactory.createSocket() as SSLSocket).apply {
        soTimeout = 20_000
        connect(InetSocketAddress(TestVpn.V4, PORT), 5000)
        startHandshake()
    }

    private fun shown() = connect().use { socket -> socket.session.peerCertificates.map { it as X509Certificate } }

    private fun names(certificate: X509Certificate) = certificate.subjectAlternativeNames.map { it[1] }

    /** What the user gets who sends the certificate to another device and installs it there. */
    private fun installed(): X509Certificate {
        var sent: Intent? = null
        val picker = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent) = if (intent.action != Intent.ACTION_CHOOSER) null else {
                sent = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                Instrumentation.ActivityResult(0, null)
            }
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.addMonitor(picker)
        open().onActivity { it.findViewById<Button>(R.id.send_certificate).performClick() }
        waitFor("the choice of an app") { sent != null }
        instrumentation.removeMonitor(picker)
        assertEquals(Intent.ACTION_SEND, sent!!.action)
        assertTrue(sent!!.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        val file = sent!!.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)!!
        val bytes = context.contentResolver.openInputStream(file)!!.use { it.readBytes() }
        context.contentResolver.query(file, null, null, null, null)!!.use {
            assertTrue(it.moveToFirst())
            assertEquals("CokacRemote.crt", it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)))
            assertEquals(bytes.size, it.getInt(it.getColumnIndexOrThrow(OpenableColumns.SIZE)))
        }
        return CertificateFactory.getInstance("X.509").generateCertificate(bytes.inputStream()) as X509Certificate
    }

    /** Connects as a device on which nothing but this is installed, and gives the certificate of the server. */
    private fun trusted(root: X509Certificate, vararg names: String): X509Certificate {
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null); setCertificateEntry("root", root) }
        val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }.trustManagers
        return connect(SSLContext.getInstance("TLS").apply { init(null, managers, null) }).use { socket ->
            for (name in names) assertTrue(name, HttpsURLConnection.getDefaultHostnameVerifier().verify(name, socket.session))
            socket.session.peerCertificates[0] as X509Certificate
        }
    }

    private fun ask(
        method: String, path: String, session: String? = null, body: String = "",
        host: String = "${TestVpn.V4}:$PORT", origin: String? = "https://$host",
    ): Reply = connect().use { socket ->
        val lines = listOfNotNull(
            "$method $path HTTP/1.1", "Host: $host", "Connection: close", "Content-Length: ${body.toByteArray().size}",
            origin?.let { "Origin: $it" }, session?.let { "X-CokacRemote-Session: $it" },
        )
        socket.outputStream.write((lines.joinToString("\r\n") + "\r\n\r\n" + body).toByteArray())
        val all = String(socket.inputStream.readBytes())
        val head = all.substringBefore("\r\n\r\n").lines()
        Reply(head[0].split(' ')[1].toInt(), head.drop(1).associate { it.substringBefore(": ") to it.substringAfter(": ").trim() }, all.substringAfter("\r\n\r\n"))
    }

    private fun signIn(password: String) = ask("POST", "/api/auth/password", body = password)

    private fun session(): String = signIn(PASSWORD).run {
        assertEquals(text, 200, status)
        json.getString("session")
    }

    /** What a browser offers, as short as tailrtc takes it. Nobody is behind it. */
    private fun offer(vararg media: String): String = buildString {
        append("v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\na=group:BUNDLE ${media.indices.joinToString(" ")}\r\n")
        media.forEachIndexed { index, kind ->
            append(if (kind == "video") "m=video 9 UDP/TLS/RTP/SAVPF 102\r\n" else "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n")
            append("c=IN IP4 0.0.0.0\r\na=rtcp:9 IN IP4 0.0.0.0\r\na=ice-ufrag:abcd\r\na=ice-pwd:abcdefghijklmnopqrstuvwx\r\n")
            append("a=fingerprint:sha-256 ${List(32) { "AB" }.joinToString(":")}\r\na=setup:actpass\r\na=mid:$index\r\na=recvonly\r\na=rtcp-mux\r\n")
            if (kind == "video") append("a=rtpmap:102 H264/90000\r\na=rtcp-fb:102 nack\r\na=rtcp-fb:102 nack pli\r\na=fmtp:102 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=640033\r\n")
            else append("a=rtpmap:111 opus/48000/2\r\na=fmtp:111 minptime=10;useinbandfec=1\r\n")
        }
    }

    private fun page(): WebView {
        lateinit var view: WebView
        open().onActivity { activity ->
            view = WebView(activity).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                webViewClient = object : WebViewClient() {
                    @android.annotation.SuppressLint("WebViewClientOnReceivedSslError") // As the user does who knows the fingerprint.
                    override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler, error: SslError?) = handler.proceed()
                }
                activity.addContentView(this, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                loadUrl("https://${TestVpn.V4}:$PORT/")
            }
        }
        waitFor("the page") { view.js("document.readyState") == "\"complete\"" }
        return view
    }

    private fun WebView.isWide() = js("video.videoWidth > video.videoHeight", "const video = document.querySelector('video');") == "true"

    private fun WebView.js(expression: String, before: String = ""): String {
        var value = ""
        val done = CountDownLatch(1)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            evaluateJavascript("(() => { $before return $expression })()") { value = it; done.countDown() }
        }
        assertTrue("the page does not answer", done.await(20, TimeUnit.SECONDS))
        return value
    }

    /** What came in, as "video 120 packets, ..." and so on. */
    private fun WebView.received(): String {
        js("(window.pc?.getStats().then((all) => { window.received = [...all.values()].filter((s) => s.type === 'inbound-rtp').map((s) => s.kind + ' ' + s.packetsReceived + ' packets, lost ' + s.packetsLost + (s.kind === 'video' ? ', frames ' + [s.framesReceived, s.framesDecoded, s.keyFramesDecoded] + ', asked ' + [s.pliCount, s.nackCount] : '')).join('; '); }), 1)")
        SystemClock.sleep(200)
        return js("window.received")
    }

    private fun sessions() = log.readLines().count { "session-start" in it }

    private fun WebView.frames() = js("document.querySelector('video').getVideoPlaybackQuality().totalVideoFrames").toDouble().toInt()

    companion object {
        private const val PASSWORD = "correct horse battery"
        private const val NAME = "tablet.tailnet.ts.net"
        private const val OTHER = "other.tailnet.ts.net"
        private const val ABOUT = "JSON.stringify({title: document.getElementById('connectionTitle').textContent, detail: document.getElementById('connectionSub')?.textContent, " +
            "codecs: RTCRtpReceiver.getCapabilities('video').codecs.map((c) => c.mimeType + ' ' + (c.sdpFmtpLine || ''))})"

        private val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

        private val hash by lazy { Native.hashPassword(PASSWORD.toByteArray()) }

        private val trusting: SSLContext by lazy {
            @android.annotation.SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
            val all = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, type: String) = Unit
                override fun checkServerTrusted(chain: Array<X509Certificate>, type: String) = Unit
                override fun getAcceptedIssuers() = arrayOf<X509Certificate>()
            }
            SSLContext.getInstance("TLS").apply { init(null, arrayOf(all), null) }
        }

        private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command),
        ).use { String(it.readBytes()) }

        /** Starts the VPN of [TestVpn] anew, "off" or as a "carrier". */
        private fun vpn(how: String? = null) {
            val test = InstrumentationRegistry.getInstrumentation().context.packageName
            val said = shell("am start -W -n $test/cokacremote.host.TestVpnActivity" + how?.let { " --es $it yes" }.orEmpty())
            assertFalse(said, "Error" in said)
            waitFor("the VPN") { NetworkInterface.getNetworkInterfaces().toList().any { it.inetAddresses.toList().any { own -> own.hostAddress == TestVpn.V4 } } == (how != "off") }
        }

        private fun waitFor(what: String, more: () -> String = { "" }, done: () -> Boolean) {
            val end = SystemClock.elapsedRealtime() + 30_000
            while (!done()) {
                if (SystemClock.elapsedRealtime() > end) throw AssertionError("Waited in vain for $what. ${more()}")
                SystemClock.sleep(100)
            }
        }

        @JvmStatic @BeforeClass fun prepare() {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            shell("appops set ${instrumentation.context.packageName} ACTIVATE_VPN allow")
            for (permission in listOf("RECORD_AUDIO", "POST_NOTIFICATIONS")) shell("pm grant ${instrumentation.targetContext.packageName} android.permission.$permission")
            shell("svc power stayon true")
            shell("wm dismiss-keyguard")
            // An emulator draws, encodes and decodes with the CPU, and has little of it for 2560x1600.
            shell("wm size 960x600")
            shell("wm density 120")
        }

        @JvmStatic @AfterClass fun finish() {
            vpn("off")
            InstrumentationRegistry.getInstrumentation().uiAutomation.setRotation(UiAutomation.ROTATION_UNFREEZE)
            shell("wm size reset")
            shell("wm density reset")
        }
    }
}
